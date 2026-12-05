package com.miningdim.power.grid;

import com.miningdim.power.cable.CableProfile;
import net.minecraft.core.BlockPos;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 一张连通的线缆网 (一个连通分量) 的运行时状态。纯数据 + 缓存, 全部驻内存, 不进任何 NBT
 * (Powah #169 的死因就是把全网成员坐标写进单块 NBT 导致指数膨胀崩服; 本网成员由 EnergyNetworkManager
 * 在 onLoad 时 flood-fill 重建)。
 *
 * 拓扑与端点由 {@link EnergyNetworkManager} 维护, 本类只持状态; 故字段包级可见、由 manager 直写。
 * stored 是瞬态导体缓冲 (非电池): 每 settlement 由 manager 抽空再分配, 稳态上限 {@link #bufferCap}。
 * 合网是唯一例外 —— 两网存量相加而 bufferCap 取木桶最小值, stored 会短暂高于 bufferCap。那些电不是玩家的错
 * 也不该凭空销毁, 由随后 settlement 的推阶段 (按 stored 而非 bufferCap 计量) 逐 tick 消化回落。
 *
 * 热学 (设计文档第三章): 网温 temperatureC 是每张网一个值; 材料剖面 (额定 / 降效 floor / 绝缘耐温) 均取
 * 网内最弱一段 (木桶效应), 仅成员增删时由 {@link #recomputeProfile} 重算并缓存, 绝不每 tick 算。
 */
final class EnergyNetwork {

    /** 成员线缆坐标 -> 其物理剖面 (决定木桶额定/floor/绝缘)。 */
    final Map<BlockPos, CableProfile> cables = new HashMap<>();

    /** 相邻的非线缆能量端点，按 {@link EnergyEndpointKey} 的稳定顺序刷新。 */
    final List<EnergyEndpointKey> endpoints = new ArrayList<>();

    /**
     * 端点到稳定锚点的代表线路。仅端点或拓扑变化时由 manager 的 Dijkstra 重建；结算只读这份缓存。
     */
    final Map<EnergyEndpointKey, EndpointRouteResistance> endpointRoutes = new HashMap<>();

    /** 生产和消费端的稳定轮转游标，避免固定排序下首端长期独占吞吐。 */
    int producerCursor;
    int consumerCursor;

    /** 网内最低额定吞吐帽 R (木桶效应); 仅成员增删时由 manager 重算, 不每 tick 算。 */
    int ratedCap;

    /** 网内最弱导体的降效 floor (最先崩的那段主导整条网的最低效率)。仅成员增删时重算。 */
    double degradeFloor = 1.0;

    /** 网内最弱绝缘的耐温档 (°C); 降效起始点由它定 (最弱绝缘主导)。仅成员增删时重算。 */
    int insulationMaxTempC = Integer.MAX_VALUE;

    /** 是否存在受常规绝缘/地板约束的线缆；P3 特殊线自身不走常规热降容。 */
    boolean hasStandardThermalCable;

    /** 当前网内 NbTi 段数与有效控制器覆盖段数；均只在拓扑或控制器状态变更时更新。 */
    int nbtiSegmentCount;
    int activeCoolingCoverageSegments;

    /** 网内最弱线缆耐压等级。 */
    VoltageClass voltageLimit = VoltageClass.EXTREME;

    /** 网温 (°C), 每张网一个值; 每 settlement 由 manager 依实际负载推进一 tick。 */
    double temperatureC = CableThermics.AMBIENT_C;

    /** 上一 settlement 实际送达用电端的 FE (供热学推进与 Jade 负载率显示)。 */
    int lastLoad;

    /**
     * 全生命周期累计的合网超额量 (FE)。只在合网那一刻记一次事件量, 不是损耗账 —— 这些 FE 随后由推阶段
     * 原样送出去; 当期超额量是 {@link #bufferOverflowFe} 的实时导出值, 不再另存一份会过期的快照。
     */
    long totalBufferOverflowFe;

    /** P3 距离传输损耗独立记账，避免与拓扑合网的缓冲溢出混淆。 */
    int lastDistanceLossFe;
    long totalDistanceLossFe;

    /** 网侧故障与 P3 冷却状态。 */
    final Set<EnergyNetworkFault> faults = EnumSet.of(EnergyNetworkFault.NONE);
    EnergyNetworkSnapshot.CoolingState coolingState = EnergyNetworkSnapshot.CoolingState.NOT_REQUIRED;

    /** 瞬态缓冲当前存量 (FE)。 */
    int stored;

    /** 端点脏标记: 成员增删或邻居变化时置真, 下次 settlement 前惰性重算一次, 绝不每 tick 扫描。 */
    boolean endpointsDirty = true;

    /**
     * 拓扑脏标记, 与 {@link #endpointsDirty} 分级: 只有线缆成员增删才置真, 邻居方块变化不置。
     *
     * 分级的理由是代价差一个数量级 —— 端点重扫是 O(线缆数) 的邻接查表, 而路径重算是全网 Dijkstra。
     * 路径只取决于线缆拓扑, 与端点方块的 blockstate 无关; 合在一起会让任何一个邻居 blockstate 抖动
     * (机器 LIT 每 tick 翻转就是活例) 都拖着全网 Dijkstra 每 tick 跑一遍, 直接作废本类"仅成员增删时
     * 重算"的承诺。
     */
    boolean topologyDirty = true;

    /** Dijkstra 结果缓存: 线缆坐标 -> 到锚点的代表线路。仅 {@link #topologyDirty} 时重建。 */
    final Map<BlockPos, EndpointRouteResistance> routesByCable = new HashMap<>();

    /** 上次端点扫描时遇到未加载邻格的区块键 (ChunkPos.asLong), 仅由 manager 同步增删防泄漏。 */
    final Set<Long> pendingChunks = new HashSet<>();

    /** 瞬态缓冲容量 = 一次额定吞吐 (线缆不是电池)。 */
    int bufferCap() {
        return ratedCap;
    }

    /** 当期超出瞬态缓冲容量的存量 (FE); 合网瞬间为正, 被推阶段消化完即自然归零。 */
    int bufferOverflowFe() {
        return Math.max(0, stored - bufferCap());
    }

    /** 当前网温下可用吞吐帽，供 manager 结算和只读快照复用。 */
    int effectiveCap() {
        double efficiency = hasStandardThermalCable
                ? CableThermics.efficiency(temperatureC, insulationMaxTempC, degradeFloor)
                : 1.0;
        int thermalCap = (int) Math.floor(ratedCap * efficiency);
        return coolingState == EnergyNetworkSnapshot.CoolingState.INSUFFICIENT
                ? (int) Math.floor(thermalCap * 0.10)
                : thermalCap;
    }

    /** 当前状态的不可变读模型。 */
    EnergyNetworkSnapshot snapshot() {
        double loadRatio = ratedCap == 0 ? 0.0 : (double) lastLoad / ratedCap;
        return new EnergyNetworkSnapshot(
                ratedCap,
                effectiveCap(),
                bufferCap(),
                stored,
                temperatureC,
                lastLoad,
                loadRatio,
                bufferOverflowFe(),
                totalBufferOverflowFe,
                lastDistanceLossFe,
                totalDistanceLossFe,
                voltageLimit,
                faults,
                coolingState);
    }

    /** 依据当前成员材料重算木桶剖面 (额定 / floor / 绝缘)。成员增删后由 manager 调用一次。 */
    void recomputeProfile() {
        int cap = Integer.MAX_VALUE;
        double floor = 1.0;
        int insulation = Integer.MAX_VALUE;
        VoltageClass voltage = VoltageClass.EXTREME;
        boolean standardThermal = false;
        int nbtiSegments = 0;
        for (CableProfile material : cables.values()) {
            cap = Math.min(cap, material.ratedCapacityFe());
            if (material.thermalMode() == CableProfile.ThermalMode.STANDARD) {
                standardThermal = true;
                floor = Math.min(floor, material.degradeFloor());
                insulation = Math.min(insulation, material.maxContinuousTemperatureC());
            }
            if (material.thermalMode() == CableProfile.ThermalMode.NBTI) {
                nbtiSegments++;
            }
            if (voltage.isHigherThan(material.voltageClass())) {
                voltage = material.voltageClass();
            }
        }
        ratedCap = (cap == Integer.MAX_VALUE) ? 0 : cap;
        degradeFloor = floor;
        insulationMaxTempC = insulation;
        hasStandardThermalCable = standardThermal;
        nbtiSegmentCount = nbtiSegments;
        voltageLimit = voltage;
        // 拓扑脏标记绑定在此: manager 的每一条成员增删路径都必调本方法, 挂在这里就不存在漏标的路径。
        topologyDirty = true;
    }

    /** 根据已缓存的控制器覆盖刷新 NbTi 失超状态；调用方负责统一故障集合。 */
    void refreshCoolingState() {
        faults.remove(EnergyNetworkFault.SUPERCONDUCTOR_QUENCH);
        if (nbtiSegmentCount == 0) {
            coolingState = EnergyNetworkSnapshot.CoolingState.NOT_REQUIRED;
            return;
        }
        if (activeCoolingCoverageSegments >= nbtiSegmentCount) {
            coolingState = EnergyNetworkSnapshot.CoolingState.ACTIVE;
            return;
        }
        coolingState = EnergyNetworkSnapshot.CoolingState.INSUFFICIENT;
        faults.add(EnergyNetworkFault.SUPERCONDUCTOR_QUENCH);
    }

    /** 一条已选代表路径按材料模式拆分的电阻项；温度/冷却状态在结算时 O(1) 合成。 */
    record EndpointRouteResistance(long standardUnits, long grapheneUnits, long nbtiUnits, long ybcoUnits) {

        static final EndpointRouteResistance ZERO = new EndpointRouteResistance(0L, 0L, 0L, 0L);

        EndpointRouteResistance add(CableProfile profile) {
            long units = profile.baseLineResistanceUnits();
            return switch (profile.thermalMode()) {
                case STANDARD -> new EndpointRouteResistance(Math.addExact(standardUnits, units), grapheneUnits,
                        nbtiUnits, ybcoUnits);
                case GRAPHENE -> new EndpointRouteResistance(standardUnits, Math.addExact(grapheneUnits, units),
                        nbtiUnits, ybcoUnits);
                case NBTI -> new EndpointRouteResistance(standardUnits, grapheneUnits, Math.addExact(nbtiUnits, units),
                        ybcoUnits);
                case YBCO -> new EndpointRouteResistance(standardUnits, grapheneUnits, nbtiUnits,
                        Math.addExact(ybcoUnits, units));
            };
        }

        long staticCost() {
            return Math.addExact(Math.addExact(standardUnits, grapheneUnits), Math.addExact(nbtiUnits, ybcoUnits));
        }

        long effectiveUnits(double temperatureC, EnergyNetworkSnapshot.CoolingState cooling) {
            long graphene = Math.round(grapheneUnits * CableThermics.grapheneResistanceMultiplier(temperatureC));
            long nbti = cooling == EnergyNetworkSnapshot.CoolingState.ACTIVE ? 0L : nbtiUnits;
            return Math.addExact(Math.addExact(standardUnits, graphene), Math.addExact(nbti, ybcoUnits));
        }
    }
}
