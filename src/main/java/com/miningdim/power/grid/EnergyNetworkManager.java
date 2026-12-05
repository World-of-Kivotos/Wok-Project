package com.miningdim.power.grid;

import com.miningdim.power.GeneratorMultiblockBlock;
import com.miningdim.power.cable.CableProfile;
import com.miningdim.power.generator.GeneratorBlockEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.common.capabilities.ForgeCapabilities;
import net.minecraftforge.energy.IEnergyStorage;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.level.ChunkEvent;
import net.minecraftforge.event.level.LevelEvent;
import net.minecraftforge.eventbus.api.IEventBus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 每个 ServerLevel 一个实例, 维护该维度全部线缆网并每 tick 结算。抗掉刻的三条架构承诺:
 *  1. 线缆方块实体没有 ticker; 全部工作集中在本管理器的 settlement, 成本 O(活跃端点数) 而非 O(线缆块数)。
 *  2. 连通图只在放置(并网)/破坏(拆网)/邻居变化(端点脏)时增量更新, 结算路径里绝不 flood-fill。
 *  3. 端点集合缓存, 仅 endpointsDirty 时重算一次; 结算只遍历缓存端点; 网温/材料剖面仅重建时算并缓存。
 *
 * 反双计边界: 线缆对外只 receiveEnergy (见 EnergyCableBlockEntity), 故消费端一律由本管理器 push, 不会与
 * "端点自拉 + 管理器 push" 双计。端点分类: 只能发的是生产端(拉), 只能收的是消费端(推), 两者皆真的是储电。
 * 储电在拉、推两阶段各自单开一轮且排在后面 —— 即"先用发电机的电、先满足真实负载, 储电两头兜底";
 * 分轮是硬要求, 若与发电机同轮参与会在同一 settlement 内来回 churn(取出又充回), 白吃吞吐并推高网温。
 *
 * 热学: 有效吞吐 = 额定 × eff(网温)(见 {@link CableThermics}); 过载则本 settlement 送达量 > 75%额定, 网温升,
 * eff 降, 下 settlement 吞吐随之降 —— 自限于安全线附近。网温每张网一个值, 每 settlement O(1) 推进。
 */
public final class EnergyNetworkManager {

    private static final Logger LOGGER = LoggerFactory.getLogger("miningdim/power");
    private static final Map<ServerLevel, EnergyNetworkManager> INSTANCES = new HashMap<>();
    private static final Comparator<BlockPos> BLOCK_POS_ORDER = Comparator.<BlockPos>comparingInt(BlockPos::getX)
            .thenComparingInt(BlockPos::getY)
            .thenComparingInt(BlockPos::getZ);
    /** 冷却进入该观测精度后回写环境温，使无端点网络能从活跃调度集合收敛退出。 */
    private static final double COOLING_EPSILON_C = 0.01;

    /** 线缆坐标 -> 所属网 (O(1) 查网, 供 BE capability 读缓冲/网温用)。 */
    private final Map<BlockPos, EnergyNetwork> byCable = new HashMap<>();
    /** 本维度全部网。 */
    private final Set<EnergyNetwork> networks = Collections.newSetFromMap(new IdentityHashMap<>());
    /** 仅含端点脏、有缓存端点或仍需冷却的网络；稳态 tick 不遍历孤立线缆网。 */
    private final Set<EnergyNetwork> activeNetworks = Collections.newSetFromMap(new IdentityHashMap<>());
    /** 未加载邻格所在区块键 (ChunkPos.asLong) -> 等待该区块加载后重扫端点的网络集合 (power-05)。 */
    private final Map<Long, Set<EnergyNetwork>> pendingByChunk = new HashMap<>();
    /** 测试用精确面端点；生产路径恒空。 */
    private final Map<EnergyEndpointKey, IEnergyStorage> syntheticEndpoints = new HashMap<>();
    /** 旧测试兼容的任意面合成端点；新测试应使用精确面重载。 */
    private final Map<BlockPos, IEnergyStorage> syntheticAnySideEndpoints = new HashMap<>();
    /** 控制器坐标 -> 单根受控线缆及当前有效覆盖，控制器不会作为 FE 端点混入网络。 */
    private final Map<BlockPos, CoolingControllerState> coolingControllers = new HashMap<>();
    /** 受控线缆坐标 -> 所有控制器相加后的覆盖段数；控制器状态变化可 O(1) 更新所属网。 */
    private final Map<BlockPos, Integer> coolingCoverageByCable = new HashMap<>();
    private final ResourceKey<Level> dimension;
    /** 本维度累计随最后一根线缆一起消失的瞬态缓冲 (FE); 这条路径没有幸存网可挂账, 只能记在管理器上。 */
    private long discardedBufferFe;
    /** 待在下次 level tick END 按网批量摘除的区块卸载线缆坐标 (power-12 / ops-perf-08)。 */
    private final Set<BlockPos> pendingUnloads = new HashSet<>();
    /** 本维度累计随整网区块卸载释放的瞬态缓冲 (FE; 区分玩家拆除的 discardedBufferFe)。 */
    private long unloadedBufferFe;
    /** 本维度累计因区块卸载整网清空的次数。 */
    private long unloadedNetworkCount;
    /** 累计执行 reindexComponents 的次数 (ops-perf-08 批量防退化只读探针)。 */
    private long reindexCount;

    private EnergyNetworkManager(ResourceKey<Level> dimension) {
        this.dimension = dimension;
    }

    /** 取(或建)指定维度的管理器; 线缆 BE 在服务端 onLoad/setRemoved/邻居变化时调用。 */
    public static EnergyNetworkManager get(ServerLevel level) {
        return INSTANCES.computeIfAbsent(level, l -> new EnergyNetworkManager(l.dimension()));
    }

    /** 由 PowerSystem 接线: 每 level tick END 结算, 区块加载唤醒待扫网络, level 卸载时释放实例 (防内存泄漏)。 */
    public static void register(IEventBus forgeBus) {
        forgeBus.addListener(EnergyNetworkManager::onLevelTick);
        forgeBus.addListener(EnergyNetworkManager::onChunkLoad);
        forgeBus.addListener(EnergyNetworkManager::onLevelUnload);
    }

    private static void onChunkLoad(ChunkEvent.Load event) {
        if (event.getLevel() instanceof ServerLevel serverLevel) {
            EnergyNetworkManager manager = INSTANCES.get(serverLevel);
            if (manager != null) {
                manager.onChunkLoaded(event.getChunk().getPos());
            }
        }
    }

    private static void onLevelTick(TickEvent.LevelTickEvent event) {
        if (event.phase != TickEvent.Phase.END || event.level.isClientSide()) {
            return;
        }
        if (event.level instanceof ServerLevel serverLevel) {
            EnergyNetworkManager manager = INSTANCES.get(serverLevel);
            if (manager != null) {
                manager.settle(serverLevel);
            }
        }
    }

    private static void onLevelUnload(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel serverLevel) {
            INSTANCES.remove(serverLevel);
        }
    }

    // ---- 拓扑维护 (增量, 不在结算路径) ----------------------------------------------------------

    /** 线缆并入网: 无相邻线缆则建新网, 一个则加入, 多个则合并 (典型 add 为 O(1))。 */
    public void addCable(BlockPos pos, CableProfile material) {
        pendingUnloads.remove(pos);
        EnergyNetwork existing = byCable.get(pos);
        if (existing != null) {
            int previousCapacity = existing.bufferCap();
            int previousStored = existing.stored;
            existing.cables.put(pos, material);
            existing.recomputeProfile();
            refreshNetworkCooling(existing);
            noteBufferOverflow(existing, pos, List.of(previousStored), List.of(previousCapacity));
            existing.endpointsDirty = true;
            activeNetworks.add(existing);
            return;
        }

        Set<EnergyNetwork> neighbourNets = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Direction dir : Direction.values()) {
            EnergyNetwork nn = byCable.get(pos.relative(dir));
            if (nn != null) {
                neighbourNets.add(nn);
            }
        }

        List<EnergyNetwork> orderedNeighbours = new ArrayList<>(neighbourNets);
        orderedNeighbours.sort(Comparator.comparing(this::networkAnchor, BLOCK_POS_ORDER));
        List<Integer> previousStored = orderedNeighbours.stream().map(net -> net.stored).toList();
        List<Integer> previousCapacities = orderedNeighbours.stream().map(EnergyNetwork::bufferCap).toList();

        EnergyNetwork net;
        if (neighbourNets.isEmpty()) {
            net = new EnergyNetwork();
            networks.add(net);
        } else {
            net = orderedNeighbours.get(0);
            for (int i = 1; i < orderedNeighbours.size(); i++) {
                EnergyNetwork other = orderedNeighbours.get(i);
                for (Map.Entry<BlockPos, CableProfile> entry : other.cables.entrySet()) {
                    net.cables.put(entry.getKey(), entry.getValue());
                    byCable.put(entry.getKey(), net);
                }
                // 存量直接相加: 合网不改变系统里的电总量。新网木桶容量变小只意味着后面几 tick 走得慢,
                // 不构成销毁玩家电力的理由 (旧实现在此处硬裁, 一根线缆就蒸发一整个缓冲)。
                net.stored = Math.addExact(net.stored, other.stored);
                net.totalBufferOverflowFe = Math.addExact(net.totalBufferOverflowFe, other.totalBufferOverflowFe);
                net.totalDistanceLossFe = Math.addExact(net.totalDistanceLossFe, other.totalDistanceLossFe);
                net.lastDistanceLossFe = Math.max(net.lastDistanceLossFe, other.lastDistanceLossFe);
                net.faults.addAll(other.faults);
                // 合并两网时取较热者为并网后网温 (保守: 不因并网凭空散热)。
                net.temperatureC = Math.max(net.temperatureC, other.temperatureC);
                clearPendingChunks(other);
                networks.remove(other);
                activeNetworks.remove(other);
            }
        }

        net.cables.put(pos, material);
        byCable.put(pos, net);
        net.recomputeProfile();
        refreshNetworkCooling(net);
        noteBufferOverflow(net, pos, previousStored, previousCapacities);
        net.endpointsDirty = true;
        activeNetworks.add(net);
    }

    /** 线缆离网: 拆掉旧网并对剩余成员重新 flood-fill 分量 (可能一分为多)。开销限于该网自身, 不涉全局。 */
    public void removeCable(BlockPos pos) {
        pendingUnloads.remove(pos);
        EnergyNetwork net = byCable.get(pos);
        if (net == null) {
            return;
        }
        Map<BlockPos, CableProfile> survivors = new HashMap<>(net.cables);
        survivors.remove(pos);

        for (BlockPos member : net.cables.keySet()) {
            byCable.remove(member);
        }
        clearPendingChunks(net);
        networks.remove(net);
        activeNetworks.remove(net);

        reindexComponents(survivors, net);
    }

    /**
     * 登记因区块卸载离网的线缆 (power-12 / ops-perf-08): 推迟到同刻 LevelTick END 按网批量摘除，
     * 避免单区块卸载 K 根线缆触发 O(K * N log N) 逐根重索引；整网卸载仅计卸载账并按网合记 DEBUG，不刷 WARN。
     */
    public void markUnloaded(BlockPos pos) {
        if (byCable.containsKey(pos)) {
            pendingUnloads.add(pos.immutable());
        }
    }

    /** 将已登记的区块卸载线缆按所属网一次性批量摘除，每张有幸存成员的网络仅 reindex 一次。 */
    public void flushPendingUnloads() {
        if (pendingUnloads.isEmpty()) {
            return;
        }
        Map<EnergyNetwork, List<BlockPos>> grouped = new IdentityHashMap<>();
        for (BlockPos pos : pendingUnloads) {
            EnergyNetwork net = byCable.get(pos);
            if (net != null) {
                grouped.computeIfAbsent(net, ignored -> new ArrayList<>()).add(pos);
            }
        }
        pendingUnloads.clear();
        if (grouped.isEmpty()) {
            return;
        }
        List<EnergyNetwork> orderedNetworks = new ArrayList<>(grouped.keySet());
        orderedNetworks.sort(Comparator.comparing(this::networkAnchor, BLOCK_POS_ORDER));
        for (EnergyNetwork net : orderedNetworks) {
            List<BlockPos> unloaded = grouped.get(net);
            Map<BlockPos, CableProfile> survivors = new HashMap<>(net.cables);
            for (BlockPos pos : unloaded) {
                survivors.remove(pos);
            }
            for (BlockPos member : net.cables.keySet()) {
                byCable.remove(member);
            }
            clearPendingChunks(net);
            networks.remove(net);
            activeNetworks.remove(net);
            if (survivors.isEmpty()) {
                recordUnloadedNetworkBuffer(net, unloaded.size());
                continue;
            }
            reindexComponents(survivors, net);
        }
    }

    /** 邻居方块变化 (可能新增/移除能量端点): 只标脏, 端点在下次结算前惰性重算。 */
    public void markEndpointsDirty(BlockPos pos) {
        EnergyNetwork net = byCable.get(pos);
        if (net != null) {
            net.endpointsDirty = true;
            activeNetworks.add(net);
        }
    }

    /** 区块加载后唤醒等待该区块的所有网络: 仅标脏并加入活跃集，绝不在 ChunkEvent.Load 内触碰世界避免死锁。 */
    public void onChunkLoaded(ChunkPos chunkPos) {
        long key = chunkPos.toLong();
        Set<EnergyNetwork> waiting = pendingByChunk.remove(key);
        if (waiting == null) {
            return;
        }
        for (EnergyNetwork net : waiting) {
            net.pendingChunks.remove(key);
            if (networks.contains(net)) {
                net.endpointsDirty = true;
                activeNetworks.add(net);
            }
        }
    }

    private void trackPendingChunk(EnergyNetwork net, BlockPos unloadedNeighbour) {
        long key = ChunkPos.asLong(unloadedNeighbour);
        if (net.pendingChunks.add(key)) {
            pendingByChunk.computeIfAbsent(key,
                    k -> Collections.newSetFromMap(new IdentityHashMap<>())).add(net);
        }
    }

    private void clearPendingChunks(EnergyNetwork net) {
        if (net.pendingChunks.isEmpty()) {
            return;
        }
        for (long key : net.pendingChunks) {
            Set<EnergyNetwork> waiting = pendingByChunk.get(key);
            if (waiting != null) {
                waiting.remove(net);
                if (waiting.isEmpty()) {
                    pendingByChunk.remove(key);
                }
            }
        }
        net.pendingChunks.clear();
    }

    private void reindexComponents(Map<BlockPos, CableProfile> members, EnergyNetwork source) {
        reindexCount++;
        Set<BlockPos> remaining = new TreeSet<>(BLOCK_POS_ORDER);
        remaining.addAll(members.keySet());
        List<EnergyNetwork> components = new ArrayList<>();
        while (!remaining.isEmpty()) {
            BlockPos seed = remaining.iterator().next();
            remaining.remove(seed);

            EnergyNetwork net = new EnergyNetwork();
            net.temperatureC = source.temperatureC;
            Deque<BlockPos> queue = new ArrayDeque<>();
            queue.add(seed);
            while (!queue.isEmpty()) {
                BlockPos cable = queue.poll();
                net.cables.put(cable, members.get(cable));
                for (Direction dir : Direction.values()) {
                    BlockPos neighbour = cable.relative(dir);
                    if (remaining.remove(neighbour)) {
                        queue.add(neighbour);
                    }
                }
            }
            net.recomputeProfile();
            net.endpointsDirty = true;
            refreshNetworkCooling(net);
            components.add(net);
        }
        components.sort(Comparator.comparing(this::networkAnchor, BLOCK_POS_ORDER));
        if (components.isEmpty()) {
            discardLastCableBuffer(source);
            return;
        }

        // 存量可能仍高于各分量容量之和 (合网超额尚未被推阶段消化完就拆线)。按容量比例整体搬过去即可:
        // 比例分配对超额输入同样成立, 只是每个分量各自继续超编 —— 拆线一样不是销毁玩家电力的理由。
        long totalCapacity = components.stream().mapToLong(EnergyNetwork::bufferCap).sum();
        long[] storedAllocation = allocateByCapacity(source.stored, components, totalCapacity);
        long[] totalOverflowAllocation = allocateByCapacity(
                source.totalBufferOverflowFe, components, totalCapacity);
        long[] lastDistanceLossAllocation = allocateByCapacity(source.lastDistanceLossFe, components, totalCapacity);
        long[] totalDistanceLossAllocation = allocateByCapacity(source.totalDistanceLossFe, components, totalCapacity);
        for (int i = 0; i < components.size(); i++) {
            EnergyNetwork component = components.get(i);
            component.stored = Math.toIntExact(storedAllocation[i]);
            component.totalBufferOverflowFe = totalOverflowAllocation[i];
            component.lastDistanceLossFe = Math.toIntExact(lastDistanceLossAllocation[i]);
            component.totalDistanceLossFe = totalDistanceLossAllocation[i];
            // 故障按分量拆分后的实际状态重判, 不从旧网无条件继承: 拆开后不再超编的分量不该背着红字。
            if (component.bufferOverflowFe() > 0) {
                component.faults.add(EnergyNetworkFault.BUFFER_OVERFLOW);
                normalizeFaults(component);
            }
            for (BlockPos cable : component.cables.keySet()) {
                byCable.put(cable, component);
            }
            networks.add(component);
            activeNetworks.add(component);
        }
    }

    /**
     * 最后一根线缆被拆掉时没有任何幸存分量能承接瞬态缓冲。线缆不是电池, 缓冲随导体一起消失是设计内行为
     * (设计文档"绝不裁剪丢弃"那条的唯一例外), 但绝不能静默: 不记账就会出现"距离损耗 0 FE、超额账没变、
     * 电却少了"的无头账, 玩家与运维都无从复盘。
     */
    private void discardLastCableBuffer(EnergyNetwork source) {
        if (source.stored <= 0) {
            return;
        }
        discardedBufferFe = Math.addExact(discardedBufferFe, source.stored);
        LOGGER.warn("energy network transient buffer discarded with its last cable dimension={} lastCableAt={} "
                        + "discardedFe={} bufferCapacity={} pendingOverflowFe={} dimensionTotalDiscardedFe={}",
                dimension.location(), networkAnchor(source), source.stored, source.bufferCap(),
                source.bufferOverflowFe(), discardedBufferFe);
    }

    /** 整网随区块卸载清空时只累计卸载账并按网合记 DEBUG，不计入玩家拆除弃电也不刷 WARN。 */
    private void recordUnloadedNetworkBuffer(EnergyNetwork source, int unloadedCables) {
        unloadedNetworkCount++;
        if (source.stored > 0) {
            unloadedBufferFe = Math.addExact(unloadedBufferFe, source.stored);
        }
        if (LOGGER.isDebugEnabled()) {
            LOGGER.debug("energy network unloaded with chunk dimension={} anchor={} unloadedCables={} "
                            + "releasedBufferFe={} bufferCapacity={} dimensionUnloadedNetworks={} "
                            + "dimensionTotalUnloadedBufferFe={}",
                    dimension.location(), networkAnchor(source), unloadedCables, source.stored,
                    source.bufferCap(), unloadedNetworkCount, unloadedBufferFe);
        }
    }

    private long[] allocateByCapacity(long total, List<EnergyNetwork> components, long totalCapacity) {
        long[] allocation = new long[components.size()];
        List<Integer> remainderOrder = new ArrayList<>();
        long allocated = 0;
        for (int i = 0; i < components.size(); i++) {
            long weighted = Math.multiplyExact(total, components.get(i).bufferCap());
            allocation[i] = weighted / totalCapacity;
            allocated += allocation[i];
            remainderOrder.add(i);
        }
        remainderOrder.sort(Comparator
                .<Integer>comparingLong(i -> Math.multiplyExact(total, components.get(i).bufferCap()) % totalCapacity)
                .reversed()
                .thenComparing(i -> networkAnchor(components.get(i)), BLOCK_POS_ORDER));
        long undistributed = total - allocated;
        for (int i = 0; i < undistributed; i++) {
            allocation[remainderOrder.get(i)]++;
        }
        return allocation;
    }

    /**
     * 合网或换材料后存量可能高于新的木桶缓冲容量。此处只记账、只标故障, 绝不裁剪存量。
     *
     * 硬裁剪是真机上"接一根线缆蒸发一整个缓冲"的成因, 且后果不止丢电: stored 被摁平到 bufferCap 后
     * settleNetwork 拉阶段的 room 恒为 0, 上游发电机再也拉不走一分电, 自身缓冲灌满后积热直至熔毁。
     * 现在超额部分留在账上, 由推阶段 (按 stored 而非 bufferCap 计量) 在随后若干 tick 内自然送出去。
     */
    private void noteBufferOverflow(EnergyNetwork net, BlockPos changedAt,
                                    List<Integer> previousStored, List<Integer> previousCapacities) {
        int overflow = net.bufferOverflowFe();
        if (overflow <= 0) {
            normalizeFaults(net);
            return;
        }
        // 故障标记按当期实际超额状态设置, 与"是不是新事件"无关: 只要还超编, 红字就得挂着。
        net.faults.add(EnergyNetworkFault.BUFFER_OVERFLOW);
        normalizeFaults(net);
        // 本次拓扑变更之前就已经存在的超额不是新事件。只看 overflow > 0 会让"往一张仍在超编的网上再放
        // 一根线缆"把同一笔 FE 反复记进累计账 —— 跨区块的网每次重载时每根线缆各走一次 addCable, 一次
        // 重载就能把累计值抬高数百倍, 与 totalBufferOverflowFe 自己写的"只记一次事件量"契约直接打架。
        long carried = 0L;
        for (int i = 0; i < previousStored.size(); i++) {
            carried += Math.max(0, previousStored.get(i) - previousCapacities.get(i));
        }
        long fresh = Math.max(0L, overflow - carried);
        if (fresh <= 0L) {
            return;
        }
        net.totalBufferOverflowFe = Math.addExact(net.totalBufferOverflowFe, fresh);
        // 降为 info: 没有任何 FE 丢失, 这行只用于运维复盘"玩家接线后电网为何短暂超编"。
        LOGGER.info("energy network buffer over-subscribed dimension={} changedAt={} participatingNetworks={} "
                        + "priorStored={} priorCapacities={} stored={} newCapacity={} pendingOverflow={} "
                        + "carriedOverflow={} freshOverflow={} cableCount={} voltageLimit={}",
                dimension.location(), changedAt, previousStored.size(), previousStored, previousCapacities,
                net.stored, net.bufferCap(), overflow, carried, fresh, net.cables.size(), net.voltageLimit);
    }

    private BlockPos networkAnchor(EnergyNetwork net) {
        return net.cables.keySet().stream().min(BLOCK_POS_ORDER)
                .orElseThrow(() -> new IllegalStateException("energy network has no cables in " + dimension.location()));
    }

    private void normalizeFaults(EnergyNetwork net) {
        if (net.faults.size() > 1) {
            net.faults.remove(EnergyNetworkFault.NONE);
        } else if (net.faults.isEmpty()) {
            net.faults.add(EnergyNetworkFault.NONE);
        }
    }

    /**
     * 控制器活跃覆盖变更。一个控制器只可绑定 FACING 指向的一根线缆，最大覆盖契约固定为 64 段。
     */
    public void updateCoolingController(BlockPos controllerPos, BlockPos controlledCablePos, int activeCoverageSegments) {
        if (activeCoverageSegments < 0 || activeCoverageSegments > 64) {
            throw new IllegalArgumentException("cooling controller coverage must be in [0,64], got "
                    + activeCoverageSegments);
        }
        CoolingControllerState next = new CoolingControllerState(controlledCablePos, activeCoverageSegments);
        CoolingControllerState previous = coolingControllers.put(controllerPos.immutable(), next);
        if (previous != null) {
            changeCoolingCoverage(previous.controlledCablePos(), -previous.activeCoverageSegments());
        }
        changeCoolingCoverage(next.controlledCablePos(), next.activeCoverageSegments());
        refreshNetworkCoolingAt(previous == null ? null : previous.controlledCablePos());
        refreshNetworkCoolingAt(controlledCablePos);
    }

    /** 控制器移除时撤销它对所在线缆网的覆盖贡献。 */
    public void removeCoolingController(BlockPos controllerPos) {
        CoolingControllerState previous = coolingControllers.remove(controllerPos);
        if (previous == null) {
            return;
        }
        changeCoolingCoverage(previous.controlledCablePos(), -previous.activeCoverageSegments());
        refreshNetworkCoolingAt(previous.controlledCablePos());
    }

    private void changeCoolingCoverage(BlockPos controlledCablePos, int delta) {
        int previous = coolingCoverageByCable.getOrDefault(controlledCablePos, 0);
        int next = Math.addExact(previous, delta);
        if (next < 0) {
            throw new IllegalStateException("cooling coverage became negative at " + controlledCablePos
                    + " in " + dimension.location());
        }
        if (next == 0) {
            coolingCoverageByCable.remove(controlledCablePos);
        } else {
            coolingCoverageByCable.put(controlledCablePos.immutable(), next);
        }
    }

    private void refreshNetworkCoolingAt(BlockPos controlledCablePos) {
        if (controlledCablePos == null) {
            return;
        }
        EnergyNetwork net = byCable.get(controlledCablePos);
        if (net != null) {
            refreshNetworkCooling(net);
            activeNetworks.add(net);
        }
    }

    /** 仅在网络拓扑或控制器状态变化时汇总覆盖，稳态 settlement 不扫描线缆或控制器。 */
    private void refreshNetworkCooling(EnergyNetwork net) {
        int coverage = 0;
        for (BlockPos cable : net.cables.keySet()) {
            coverage = Math.addExact(coverage, coolingCoverageByCable.getOrDefault(cable, 0));
        }
        net.activeCoolingCoverageSegments = coverage;
        net.refreshCoolingState();
        normalizeFaults(net);
    }

    // ---- BE capability 读写瞬态缓冲 / 网温 (线缆只收不放, 见 EnergyCableBlockEntity) ----------------

    /** 推式发电机经线缆 receiveEnergy 把电推入本网缓冲。 */
    public int receiveIntoNetwork(BlockPos pos, int amount, boolean simulate) {
        EnergyNetwork net = byCable.get(pos);
        if (net == null || amount <= 0) {
            return 0;
        }
        // 合网后存量可短暂高于木桶容量 (见 noteBufferOverflow), 此时余量为负 = 一分都不再收。这里绝不能抛异常:
        // 推式发电机连 simulate 探测都走这条路径, 抛出去就是拿玩家的一次接线换服务端主线程崩溃。
        int room = net.bufferCap() - net.stored;
        if (room <= 0) {
            return 0;
        }
        int accepted = Math.min(room, amount);
        if (!simulate) {
            net.stored += accepted;
            if (accepted > 0) {
                activeNetworks.add(net);
            }
        }
        return accepted;
    }

    public int storedAt(BlockPos pos) {
        EnergyNetwork net = byCable.get(pos);
        return net == null ? 0 : net.stored;
    }

    public int capacityAt(BlockPos pos) {
        EnergyNetwork net = byCable.get(pos);
        return net == null ? 0 : net.bufferCap();
    }

    /** 本维度累计随最后一根线缆一起消失的瞬态缓冲 (FE); 见 {@link #discardLastCableBuffer}。 */
    public long discardedBufferFe() {
        return discardedBufferFe;
    }

    /** 本维度累计随整网区块卸载释放的瞬态缓冲 (FE; 不含玩家拆除弃电)。 */
    public long unloadedBufferFe() {
        return unloadedBufferFe;
    }

    /** 本维度累计因区块卸载整网清空的次数。 */
    public long unloadedNetworkCount() {
        return unloadedNetworkCount;
    }

    /** 累计执行 reindexComponents 的次数 (ops-perf-08 批量防退化探针)。 */
    public long debugReindexCount() {
        return reindexCount;
    }

    /** 该坐标所属网的网温 (°C); 无网返回环境温 (供 BE / Jade 读)。 */
    public double networkTemperatureAt(BlockPos pos) {
        EnergyNetwork net = byCable.get(pos);
        return net == null ? CableThermics.AMBIENT_C : net.temperatureC;
    }

    /** 该坐标所属网上一 settlement 的负载率 = 送达量 / 额定 (0..1+; 供 Jade 显示)。 */
    public double networkLoadRatioAt(BlockPos pos) {
        EnergyNetwork net = byCable.get(pos);
        if (net == null || net.ratedCap <= 0) {
            return 0.0;
        }
        return (double) net.lastLoad / net.ratedCap;
    }

    /** 复制该坐标所属网的完整只读状态；无网表示线缆尚未在服务端完成 onLoad。 */
    public Optional<EnergyNetworkSnapshot> snapshotAt(BlockPos pos) {
        EnergyNetwork net = byCable.get(pos);
        return net == null ? Optional.empty() : Optional.of(net.snapshot());
    }

    // ---- 测试用只读探针 / 合成端点 (GameTest 用; 不参与生产逻辑) --------------------------------------

    /** 该坐标所属网的线缆数; 无网返回 0。 */
    public int debugNetworkSize(BlockPos pos) {
        EnergyNetwork net = byCable.get(pos);
        return net == null ? 0 : net.cables.size();
    }

    /** 两坐标是否属于同一张网 (同一实例)。 */
    public boolean debugSameNetwork(BlockPos a, BlockPos b) {
        EnergyNetwork net = byCable.get(a);
        return net != null && net == byCable.get(b);
    }

    /** 该网上一 settlement 实际送达用电端的 FE (断言过载降效用)。 */
    public int debugLastLoadAt(BlockPos pos) {
        EnergyNetwork net = byCable.get(pos);
        return net == null ? 0 : net.lastLoad;
    }

    /** 该网额定吞吐帽 R (断言降效相对基准用)。 */
    public int debugRatedCapAt(BlockPos pos) {
        EnergyNetwork net = byCable.get(pos);
        return net == null ? 0 : net.ratedCap;
    }

    /** 该网当前缓存的精确面端点数；调用前需先经过一次结算完成惰性重建。 */
    public int debugEndpointCountAt(BlockPos pos) {
        EnergyNetwork net = byCable.get(pos);
        return net == null ? 0 : net.endpoints.size();
    }

    /** 该坐标所属网当前是否进入 tick 调度；用于守住孤立稳态网络不参与结算的性能契约。 */
    public boolean debugNetworkActiveAt(BlockPos pos) {
        EnergyNetwork net = byCable.get(pos);
        return net != null && activeNetworks.contains(net);
    }

    /** 该坐标所属网当前是否标记待重扫端点 (power-05 测试探针)。 */
    public boolean debugEndpointsDirtyAt(BlockPos pos) {
        EnergyNetwork net = byCable.get(pos);
        return net != null && net.endpointsDirty;
    }

    /** 指定线缆所属网当前是否登记等待该未加载区块 (power-05 测试探针)。 */
    public boolean debugIsPendingChunk(ChunkPos chunkPos, BlockPos cablePos) {
        EnergyNetwork net = byCable.get(cablePos);
        if (net == null) {
            return false;
        }
        Set<EnergyNetwork> waiting = pendingByChunk.get(chunkPos.toLong());
        return waiting != null && waiting.contains(net);
    }

    /** 当前登记等待该区块加载的网络数量 (power-05 合网/拆网防泄漏探针)。 */
    public int debugPendingNetworkCountForChunk(ChunkPos chunkPos) {
        Set<EnergyNetwork> waiting = pendingByChunk.get(chunkPos.toLong());
        return waiting == null ? 0 : waiting.size();
    }

    /** 注入一个合成端点 (仅 GameTest 用): 令真实 settle 循环像遇到真机器一样拉/推它, 无需注册测试方块。 */
    public void debugPutSyntheticEndpoint(BlockPos pos, IEnergyStorage storage) {
        syntheticAnySideEndpoints.put(pos, storage);
        markAllEndpointsDirty();
    }

    /** 注入一个带精确查询面的合成端点，用于验证同一方块的多面能力。 */
    public void debugPutSyntheticEndpoint(BlockPos pos, Direction side, IEnergyStorage storage) {
        syntheticEndpoints.put(new EnergyEndpointKey(pos, side), storage);
        markAllEndpointsDirty();
    }

    private void markAllEndpointsDirty() {
        for (EnergyNetwork net : networks) {
            net.endpointsDirty = true;
            activeNetworks.add(net);
        }
    }

    /** 清空合成端点 (GameTest 收尾)。 */
    public void debugClearSyntheticEndpoints() {
        syntheticEndpoints.clear();
        syntheticAnySideEndpoints.clear();
        markAllEndpointsDirty();
    }

    // ---- 结算 (每 tick END, O(端点)) -----------------------------------------------------------

    private void settle(ServerLevel level) {
        flushPendingUnloads();
        for (EnergyNetwork net : List.copyOf(activeNetworks)) {
            if (!networks.contains(net)) {
                activeNetworks.remove(net);
                continue;
            }
            settleNetwork(level, net);
            if (!needsSettlement(net)) {
                activeNetworks.remove(net);
            }
        }
    }

    private boolean needsSettlement(EnergyNetwork net) {
        return net.endpointsDirty
                || !net.endpoints.isEmpty()
                || net.temperatureC > CableThermics.AMBIENT_C + COOLING_EPSILON_C;
    }

    private void settleNetwork(ServerLevel level, EnergyNetwork net) {
        if (net.endpointsDirty) {
            recomputeEndpoints(level, net);
        }
        net.lastDistanceLossFe = 0;
        net.faults.remove(EnergyNetworkFault.OVER_VOLTAGE);
        if (net.bufferOverflowFe() == 0) {
            // 超额是瞬态的: 推阶段消化完就必须自行摘掉标记, 否则玩家会看到一条永远擦不掉的红字。
            net.faults.remove(EnergyNetworkFault.BUFFER_OVERFLOW);
        }
        normalizeFaults(net);
        int rated = net.ratedCap;
        if (rated <= 0 || net.endpoints.isEmpty()) {
            // 无吞吐则负载 0, 网温向环境回落。
            net.lastLoad = 0;
            net.temperatureC = CableThermics.advanceTemperature(net.temperatureC, 0, rated);
            convergeCoolingToAmbient(net);
            return;
        }

        // 有效吞吐帽 = 额定 × eff(网温): 过热则本 settlement 能搬的电变少。
        int effCap = net.effectiveCap();

        // 电压检查独立于缓冲余量；满缓冲时自研发电端仍必须收到过压回报。
        for (EnergyEndpointKey endpoint : net.endpoints) {
            IEnergyStorage storage = capAt(level, endpoint);
            if (storage instanceof VoltageAwareEnergyStorage voltageAware
                    && storage.canExtract()
                    && voltageAware.outputVoltage().isHigherThan(net.voltageLimit)) {
                voltageAware.reportOvervoltage(net.voltageLimit);
                net.faults.add(EnergyNetworkFault.OVER_VOLTAGE);
                normalizeFaults(net);
            }
        }

        // 拉: 先从纯发电端抽入缓冲, 再让储电兜底补足, 单 settlement 封顶 effCap。
        // 分两轮的原因: 储电既能收也能发, 若与发电机同轮参与, 同一 settlement 内会出现
        // "从储电取电又立刻充回去" 的来回 churn, 白白吃掉吞吐并把网温推高。
        // 超额期间 room 为负, 下面两轮 pass 的 room > 0 守卫会整体跳过拉阶段: 网上的电还没送完, 就一分都不再
        // 从发电端多拉。这条负值语义是修复合网超额后必须守住的行为, 不要"顺手"把它钳到 0 而丢掉这层表达。
        int room = Math.min(net.bufferCap() - net.stored, effCap);
        int endpointCount = net.endpoints.size();
        // 储电轮的额度独立于 room: 它只补足纯消费端本 settlement 的真实缺口, 绝不为了"填满线缆缓冲"而抽。
        // 分轮只挡住了发电机与储电同轮的 churn, 挡不住储电自己被抽出后在推阶段原样灌回 —— 那条往返会
        // 让空载电网每 tick 凭空跑满一趟假流水: 两侧各扣一次距离损耗(空载自放电), 且回灌量计入负载把网温
        // 顶进降效区, 稳态卡在 eff=0.75, 等于线缆常年白丢 25% 有效吞吐。缺口为 0 时储电一点都不该动。
        int storageDemand = consumerDemandGross(level, net, effCap);
        for (int pass = 0; pass < 2 && room > 0; pass++) {
            boolean storagePass = pass == 1;
            if (storagePass) {
                room = Math.min(room, Math.max(0, storageDemand - net.stored));
                if (room <= 0) {
                    break;
                }
            }
            int producerStart = Math.floorMod(net.producerCursor, endpointCount);
            int producerScanned = 0;
            while (producerScanned < endpointCount && room > 0) {
                EnergyEndpointKey endpoint = net.endpoints.get((producerStart + producerScanned) % endpointCount);
                producerScanned++;
                IEnergyStorage storage = capAt(level, endpoint);
                if (storage == null || !storage.canExtract() || isStorageEndpoint(storage) != storagePass) {
                    continue;
                }
                if (storage instanceof VoltageAwareEnergyStorage voltageAware
                        && voltageAware.outputVoltage().isHigherThan(net.voltageLimit)) {
                    continue;
                }
                int got = storage.extractEnergy(room, false);
                if (got < 0 || got > room) {
                    throw new IllegalStateException("energy producer returned invalid extract amount " + got
                            + " for request " + room + " at " + endpoint + " in " + dimension.location());
                }
                net.stored += got;
                int distanceLoss = distanceLossForGross(got, routeFor(net, endpoint));
                deductDistanceLoss(net, distanceLoss);
                room -= got;
            }
            if (producerScanned > 0) {
                net.producerCursor = (producerStart + producerScanned) % endpointCount;
            }
        }

        // 推: 先发给纯消费端, 余量再灌进储电, 封顶 effCap; 送达量即本 settlement 负载。
        // 储电排在消费端之后, 保证"先满足真实用电, 剩下的才存起来"这一优先级。
        int pushable = Math.min(net.stored, effCap);
        int delivered = 0;
        for (int pass = 0; pass < 2 && pushable > 0; pass++) {
            boolean storagePass = pass == 1;
            int consumerStart = Math.floorMod(net.consumerCursor, endpointCount);
            int consumerScanned = 0;
            while (consumerScanned < endpointCount && pushable > 0) {
                EnergyEndpointKey endpoint = net.endpoints.get((consumerStart + consumerScanned) % endpointCount);
                consumerScanned++;
                IEnergyStorage storage = capAt(level, endpoint);
                if (storage == null || !storage.canReceive() || isStorageEndpoint(storage) != storagePass) {
                    continue;
                }
                long routeUnits = routeFor(net, endpoint);
                int offer = CableThermics.netAfterDistanceLoss(pushable, routeUnits);
                if (offer == 0) {
                    continue;
                }
                int sent = storage.receiveEnergy(offer, false);
                if (sent < 0 || sent > offer) {
                    throw new IllegalStateException("energy consumer returned invalid receive amount " + sent
                            + " for request " + offer + " at " + endpoint + " in " + dimension.location());
                }
                int gross = CableThermics.grossForDelivered(sent, routeUnits);
                int distanceLoss = gross - sent;
                net.stored -= sent;
                pushable -= gross;
                deductDistanceLoss(net, distanceLoss);
                delivered += sent;
            }
            if (consumerScanned > 0) {
                net.consumerCursor = (consumerStart + consumerScanned) % endpointCount;
            }
        }

        // 依实际送达负载推进网温 (过载升、低载冷)。
        net.lastLoad = delivered;
        int thermalLoad = Math.addExact(delivered, net.lastDistanceLossFe);
        net.temperatureC = CableThermics.advanceTemperature(net.temperatureC, thermalLoad, rated);
        convergeCoolingToAmbient(net);
    }

    private void convergeCoolingToAmbient(EnergyNetwork net) {
        if (net.temperatureC - CableThermics.AMBIENT_C <= COOLING_EPSILON_C) {
            net.temperatureC = CableThermics.AMBIENT_C;
        }
    }

    private void recomputeEndpoints(ServerLevel level, EnergyNetwork net) {
        clearPendingChunks(net);
        Set<EnergyEndpointKey> rebuilt = new TreeSet<>();
        Map<EnergyEndpointKey, BlockPos> attachedCables = new TreeMap<>();
        for (BlockPos cable : net.cables.keySet()) {
            for (Direction dir : Direction.values()) {
                BlockPos neighbour = cable.relative(dir);
                if (byCable.containsKey(neighbour)) {
                    continue;
                }
                EnergyEndpointKey endpoint = new EnergyEndpointKey(neighbour, dir.getOpposite());
                if (!isSyntheticEndpoint(endpoint)) {
                    if (!level.hasChunkAt(neighbour)) {
                        trackPendingChunk(net, neighbour);
                        continue;
                    }
                    BlockState neighbourState = level.getBlockState(neighbour);
                    if (neighbourState.getBlock() instanceof EnergyProxyBlock proxy) {
                        BlockPos hostPos = proxy.energyHostPos(neighbourState, neighbour);
                        if (!hostPos.equals(neighbour) && !level.hasChunkAt(hostPos)) {
                            trackPendingChunk(net, hostPos);
                            continue;
                        }
                    }
                }
                if (capAt(level, endpoint) != null) {
                    rebuilt.add(endpoint);
                    attachedCables.put(endpoint, cable);
                }
            }
        }
        net.endpoints.clear();
        net.endpoints.addAll(rebuilt);
        if (net.topologyDirty) {
            rebuildCableRoutes(net);
            net.topologyDirty = false;
        }
        mapEndpointRoutes(net, attachedCables);
        net.endpointsDirty = false;
    }

    /**
     * 把已缓存的线缆路径投影到当前端点集合。端点增删只走这一步 (O(端点数) 查表), 不重跑 Dijkstra ——
     * 路径由线缆拓扑唯一决定, 端点方块换个 blockstate 并不改变任何一段线路的电阻。
     */
    private void mapEndpointRoutes(EnergyNetwork net, Map<EnergyEndpointKey, BlockPos> attachedCables) {
        net.endpointRoutes.clear();
        for (Map.Entry<EnergyEndpointKey, BlockPos> entry : attachedCables.entrySet()) {
            EnergyNetwork.EndpointRouteResistance route = net.routesByCable.get(entry.getValue());
            if (route == null) {
                throw new IllegalStateException("endpoint route missing for " + entry.getKey() + " in "
                        + dimension.location());
            }
            net.endpointRoutes.put(entry.getKey(), route);
        }
    }

    /**
     * 从稳定锚点重建全网每根线缆的代表线路。Dijkstra 仅在线缆成员增删时运行，settlement 与端点变化都不触发。
     */
    private void rebuildCableRoutes(EnergyNetwork net) {
        BlockPos anchor = networkAnchor(net);
        Map<BlockPos, EnergyNetwork.EndpointRouteResistance> routesByCable = net.routesByCable;
        routesByCable.clear();
        Map<BlockPos, BlockPos> predecessors = new HashMap<>();
        PriorityQueue<RouteVisit> queue = new PriorityQueue<>(Comparator
                .comparingLong((RouteVisit visit) -> visit.route().staticCost())
                .thenComparing(RouteVisit::pos, BLOCK_POS_ORDER));
        EnergyNetwork.EndpointRouteResistance anchorRoute = EnergyNetwork.EndpointRouteResistance.ZERO
                .add(net.cables.get(anchor));
        routesByCable.put(anchor, anchorRoute);
        queue.add(new RouteVisit(anchor, anchorRoute));

        while (!queue.isEmpty()) {
            RouteVisit visit = queue.poll();
            EnergyNetwork.EndpointRouteResistance known = routesByCable.get(visit.pos());
            if (!visit.route().equals(known)) {
                continue;
            }
            for (Direction direction : Direction.values()) {
                BlockPos neighbour = visit.pos().relative(direction);
                CableProfile neighbourProfile = net.cables.get(neighbour);
                if (neighbourProfile == null) {
                    continue;
                }
                EnergyNetwork.EndpointRouteResistance candidate = visit.route().add(neighbourProfile);
                EnergyNetwork.EndpointRouteResistance previous = routesByCable.get(neighbour);
                BlockPos previousPredecessor = predecessors.get(neighbour);
                boolean better = previous == null || candidate.staticCost() < previous.staticCost()
                        || candidate.staticCost() == previous.staticCost()
                        && BLOCK_POS_ORDER.compare(visit.pos(), previousPredecessor) < 0;
                if (better) {
                    routesByCable.put(neighbour, candidate);
                    predecessors.put(neighbour, visit.pos());
                    queue.add(new RouteVisit(neighbour, candidate));
                }
            }
        }
    }

    private long routeFor(EnergyNetwork net, EnergyEndpointKey endpoint) {
        EnergyNetwork.EndpointRouteResistance route = net.endpointRoutes.get(endpoint);
        if (route == null) {
            throw new IllegalStateException("endpoint route cache missing for " + endpoint + " in "
                    + dimension.location());
        }
        return route.effectiveUnits(net.temperatureC, net.coolingState);
    }

    /**
     * 双向端点(既能收又能发)即储电。它在拉阶段与推阶段都排在纯发电端/纯消费端之后,
     * 语义是"先用发电机的电、先满足真实负载, 储电两头兜底"。
     */
    private static boolean isStorageEndpoint(IEnergyStorage storage) {
        return storage.canExtract() && storage.canReceive();
    }

    /**
     * 本 settlement 全部纯消费端的缺口合计, 折算成缓冲侧毛额 (已含距离损耗)。全程 simulate, 无副作用。
     *
     * 储电轮据此决定放不放电: 没有真实负载就一点都不放。上限取 effCap 与推阶段一致 —— 一个 settlement
     * 本来也送不出超过这个量, 多算的部分只会让储电白白多放。
     */
    private int consumerDemandGross(ServerLevel level, EnergyNetwork net, int cap) {
        int demand = 0;
        for (EnergyEndpointKey endpoint : net.endpoints) {
            if (demand >= cap) {
                break;
            }
            IEnergyStorage storage = capAt(level, endpoint);
            if (storage == null || !storage.canReceive() || isStorageEndpoint(storage)) {
                continue;
            }
            long routeUnits = routeFor(net, endpoint);
            int offer = CableThermics.netAfterDistanceLoss(cap - demand, routeUnits);
            if (offer <= 0) {
                continue;
            }
            int accepted = storage.receiveEnergy(offer, true);
            if (accepted > 0) {
                demand = Math.min(cap, Math.addExact(demand,
                        CableThermics.grossForDelivered(Math.min(accepted, offer), routeUnits)));
            }
        }
        return demand;
    }

    private int distanceLossForGross(int gross, long routeUnits) {
        return gross - CableThermics.netAfterDistanceLoss(gross, routeUnits);
    }

    private void deductDistanceLoss(EnergyNetwork net, int distanceLoss) {
        if (distanceLoss == 0) {
            return;
        }
        if (distanceLoss < 0 || distanceLoss > net.stored) {
            throw new IllegalStateException("distance loss exceeds network buffer in " + dimension.location()
                    + ": loss=" + distanceLoss + ", stored=" + net.stored);
        }
        net.stored -= distanceLoss;
        net.lastDistanceLossFe = Math.addExact(net.lastDistanceLossFe, distanceLoss);
        net.totalDistanceLossFe = Math.addExact(net.totalDistanceLossFe, distanceLoss);
    }

    private boolean isSyntheticEndpoint(EnergyEndpointKey endpoint) {
        return syntheticEndpoints.containsKey(endpoint) || syntheticAnySideEndpoints.containsKey(endpoint.pos());
    }

    private IEnergyStorage capAt(ServerLevel level, EnergyEndpointKey endpoint) {
        IEnergyStorage synthetic = syntheticEndpoints.get(endpoint);
        if (synthetic != null) {
            return synthetic;
        }
        synthetic = syntheticAnySideEndpoints.get(endpoint.pos());
        if (synthetic != null) {
            return synthetic;
        }
        if (!level.hasChunkAt(endpoint.pos())) {
            return null;
        }
        BlockEntity be = level.getBlockEntity(endpoint.pos());
        if (be == null) {
            BlockState state = level.getBlockState(endpoint.pos());
            if (state.getBlock() instanceof EnergyProxyBlock proxy) {
                BlockPos hostPos = proxy.energyHostPos(state, endpoint.pos());
                if (!hostPos.equals(endpoint.pos()) && level.hasChunkAt(hostPos)) {
                    be = level.getBlockEntity(hostPos);
                }
            } else if (state.getBlock() instanceof GeneratorMultiblockBlock
                    && state.getValue(GeneratorMultiblockBlock.PART) == GeneratorMultiblockBlock.PORT_PART) {
                GeneratorBlockEntity.ensureLegacyEntities(level, endpoint.pos());
                be = level.getBlockEntity(endpoint.pos());
            }
            if (be == null) {
                return null;
            }
        }
        return be.getCapability(ForgeCapabilities.ENERGY, endpoint.direction()).resolve().orElse(null);
    }

    private record CoolingControllerState(BlockPos controlledCablePos, int activeCoverageSegments) {
        private CoolingControllerState {
            controlledCablePos = controlledCablePos.immutable();
        }
    }

    private record RouteVisit(BlockPos pos, EnergyNetwork.EndpointRouteResistance route) {
    }
}
