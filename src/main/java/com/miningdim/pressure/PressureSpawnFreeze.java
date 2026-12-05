package com.miningdim.pressure;

import java.util.UUID;

/**
 * 压力子系统的“刷怪冻结请求”接线点 (seam holder，仿 {@link DangerJobFactor} 与 {@link com.miningdim.core.MiningAbuseSeam})。
 *
 * <p>供矿工主动技能「声东击西」(L9, {@code MinerActions#tryDecoy}) 写入压力系统真实读取的
 * {@link PlayerMiningData#spawnFreezeUntil()}，同时保持 {@code pressure} 与 {@code job/miner} 解耦。
 * 由 {@link MobPressureSystem} 在 {@code ServerStartingEvent} 绑定、{@code ServerStoppingEvent} 解绑
 * (支持单人二次进档重绑)。未绑定时 {@link #request} 为安全空操作、不抛异常。
 */
public final class PressureSpawnFreeze {

    private PressureSpawnFreeze() {
    }

    @FunctionalInterface
    public interface Handler {
        void requestFreeze(UUID playerId, long untilTick);
    }

    private static volatile Handler handler;

    /** 服务端启动期绑定压力系统实现 (null 抛 IllegalArgumentException)。 */
    public static void bind(Handler impl) {
        if (impl == null) {
            throw new IllegalArgumentException("PressureSpawnFreeze.Handler must not be null");
        }
        handler = impl;
    }

    /** 服务端停止时解绑，防跨存档脏引用。 */
    public static void unbind() {
        handler = null;
    }

    /** 当前是否已绑定。 */
    public static boolean isBound() {
        return handler != null;
    }

    /** 读取当前已绑定 handler (供 GameTest 保存并在 finally 还原)。 */
    public static Handler current() {
        return handler;
    }

    /** 请求把玩家在压力系统中的刷怪冻结截止 tick 至少推进到 {@code untilTick} (取较大值)；未绑定时安全空操作。 */
    public static void request(UUID playerId, long untilTick) {
        Handler current = handler;
        if (current == null || playerId == null) {
            return;
        }
        current.requestFreeze(playerId, untilTick);
    }
}
