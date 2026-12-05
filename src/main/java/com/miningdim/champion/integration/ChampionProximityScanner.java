package com.miningdim.champion.integration;

import com.miningdim.champion.MiningChampionData;
import com.miningdim.champion.MiningChampions;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.AABB;
import net.minecraftforge.event.entity.EntityJoinLevelEvent;
import net.minecraftforge.event.entity.EntityLeaveLevelEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;

import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 冠军近场扫描单次共享快照 (F020/F100 收口, ops-perf-07 改为已加载冠军事件追踪)。
 *
 * 维护已加载冠军实体集 ({@link #LOADED_CHAMPIONS}): 区块重载/换维度经 {@link EntityJoinLevelEvent} 登记,
 * 升格经 {@link #track} 登记 ({@code MobPressureSystem} 先入世后升格), 离场经 {@link EntityLeaveLevelEvent} 摘除。
 * 场上无冠军时 {@link #sightings} 直接返回空表, 零实体查询; 有冠军时仅遍历已追踪冠军并比对 {@code level.players()}
 * 的 {@value #VIEW_RANGE} 格 AABB 交集, 与旧实现判定等价且不再重复扫描普通生物。
 */
public final class ChampionProximityScanner {

    /** 冠军近场扫描半径 (格): 沿用被替换前 16 处独立扫描的统一半径 (公开, 供各 handler javadoc 引用)。 */
    public static final double VIEW_RANGE = 48.0D;

    /** 当前已加载的冠军实体表 (仅服务端主线程读写)。 */
    private static final Map<UUID, LivingEntity> LOADED_CHAMPIONS = new LinkedHashMap<>();

    private static MinecraftServer cachedServer;
    private static int cachedTick = -1;
    private static List<Sighting> cached = List.of();
    private static long entityScanCount = 0L;

    public ChampionProximityScanner() {
    }

    /** 区块重载/跨维度入世的已盖章冠军自动登记; 普通怪 (含先入世后升格的新刷怪) 直接跳过。 */
    @SubscribeEvent
    public void onEntityJoinLevel(EntityJoinLevelEvent event) {
        if (event.getLevel().isClientSide()) {
            return;
        }
        if (!(event.getEntity() instanceof LivingEntity living)) {
            return;
        }
        MiningChampionData data = MiningChampions.get(living).orElse(null);
        if (data != null && data.isChampion()) {
            track(living);
        }
    }

    /** 实体离场 (死亡/despawn/区块卸载/换维度) 时摘除追踪, 防强实体引用泄漏。 */
    @SubscribeEvent
    public void onEntityLeaveLevel(EntityLeaveLevelEvent event) {
        if (event.getLevel().isClientSide()) {
            return;
        }
        untrack(event.getEntity().getUUID());
    }

    /** 升格盖章后登记已加载冠军 (供 {@link ChampionPromoter#applyChampion} 与事件入口调用)。 */
    public static void track(LivingEntity entity) {
        if (entity == null || entity.level().isClientSide() || !entity.isAlive() || entity.isRemoved()) {
            return;
        }
        LOADED_CHAMPIONS.put(entity.getUUID(), entity);
        invalidateCache();
    }

    /** 按 UUID 摘除已追踪冠军。 */
    public static void untrack(UUID entityId) {
        if (entityId != null && LOADED_CHAMPIONS.remove(entityId) != null) {
            invalidateCache();
        }
    }

    /** 当前已追踪的已加载冠军数量 (诊断/测试用)。 */
    public static int trackedCount() {
        return LOADED_CHAMPIONS.size();
    }

    /** 累计扫描过的候选冠军实体次数; 无冠军时 {@link #sightings} 不递增 (诊断/测试用)。 */
    public static long debugEntityScanCount() {
        return entityScanCount;
    }

    /** 仅清 tick 级快照 memo, 保留已追踪的已加载冠军集合。 */
    public static void invalidateCache() {
        cachedServer = null;
        cachedTick = -1;
        cached = List.of();
    }

    /**
     * 取当前 tick 的冠军近场快照 (server + tickCount 命中则直接复用, 否则仅遍历已加载冠军集)。
     *
     * @param server 当前服务端
     * @return 本 tick 内可复用的冠军快照列表 (不可变)
     */
    public static List<Sighting> sightings(MinecraftServer server) {
        if (cachedServer == server && cachedTick == server.getTickCount()) {
            return cached;
        }
        if (LOADED_CHAMPIONS.isEmpty()) {
            cached = List.of();
            cachedServer = server;
            cachedTick = server.getTickCount();
            return cached;
        }
        Map<UUID, Sighting> byId = new LinkedHashMap<>();
        Iterator<Map.Entry<UUID, LivingEntity>> it = LOADED_CHAMPIONS.entrySet().iterator();
        while (it.hasNext()) {
            LivingEntity entity = it.next().getValue();
            if (entity == null || !entity.isAlive() || entity.isRemoved()
                    || !(entity.level() instanceof ServerLevel level)
                    || level.getServer() != server) {
                it.remove();
                continue;
            }
            entityScanCount++;
            MiningChampionData data = MiningChampions.get(entity).orElse(null);
            if (data == null || !data.isChampion()) {
                it.remove();
                continue;
            }
            List<ServerPlayer> players = level.players();
            if (players.isEmpty()) {
                continue;
            }
            AABB entityBox = entity.getBoundingBox();
            Set<ServerPlayer> viewers = null;
            for (ServerPlayer player : players) {
                if (player.getBoundingBox().inflate(VIEW_RANGE).intersects(entityBox)) {
                    if (viewers == null) {
                        viewers = new HashSet<>();
                    }
                    viewers.add(player);
                }
            }
            if (viewers != null) {
                byId.put(entity.getUUID(), new Sighting(level, entity, data, viewers));
            }
        }
        cached = byId.isEmpty() ? List.of() : List.copyOf(byId.values());
        cachedServer = server;
        cachedTick = server.getTickCount();
        return cached;
    }

    /** 清跨存档强实体引用 (供 {@code ChampionSystem#onServerStopping} 调用; 快照与追踪表均持强引用)。 */
    public static void reset() {
        invalidateCache();
        LOADED_CHAMPIONS.clear();
        entityScanCount = 0L;
    }

    /** 一只冠军本 tick 的只读快照: 所在层 + 实体 + 冠军数据 + 本次扫描中看见它的玩家集。 */
    public record Sighting(ServerLevel level, LivingEntity entity, MiningChampionData data, Set<ServerPlayer> viewers) {
    }
}
