package com.miningdim.core;

import net.minecraft.server.level.ServerPlayer;

import java.util.Objects;

/**
 * 矿山压力系统与经济反滥用子系统之间的跨模块接缝 ({@code wok-core})。
 *
 * {@code wok-mining} 仅依赖 {@code wok-core}, 不得直接 import {@code wok-economy} 实现类
 * (模块边界规则)。由 {@code EconomySystem} 在 {@code ServerStartingEvent} 绑定、
 * {@code ServerStoppingEvent} 解绑 (确保单人二次进档时重新绑定); 未绑定时安全降级
 * (不冻结、不记录离区、原样返回 {@code decayedDanger})。
 */
public final class MiningAbuseSeam {

    /** 反滥用信号提供者 (由 {@code EconomySystem} 注入)。 */
    public interface Handler {
        /** 玩家当前是否处于 AFK 冻结态 (18.4)。 */
        boolean isAfkFrozen(ServerPlayer player);

        /** 记录玩家活体离开实例时的时间与 danger (18.5; 死亡路径不得调用, 以免覆盖清零值)。 */
        void recordInstanceLeave(ServerPlayer player, long instanceId, long nowTick, float danger);

        /** 计算重入目标实例时的初始 danger (18.5: 冷却内同实例保留至少 {@code lastLeaveDanger * retainRatio})。 */
        float computeReentryDanger(ServerPlayer player, long targetInstanceId,
                                   float decayedDanger, long nowTick);
    }

    private static volatile Handler handler;

    private MiningAbuseSeam() {
    }

    /** 绑定实现 (由 {@code EconomySystem#onServerStarting} 调用)。 */
    public static void bind(Handler target) {
        handler = Objects.requireNonNull(target, "handler");
    }

    /** 解除绑定 (由 {@code EconomySystem#onServerStopping} 调用, 防止跨存档脏引用)。 */
    public static void unbind() {
        handler = null;
    }

    /** 返回当前已绑定的实现 (供测试在 finally 中精确恢复原绑定; 未绑定时为 null)。 */
    public static Handler current() {
        return handler;
    }

    /** 是否已绑定实现。 */
    public static boolean isBound() {
        return handler != null;
    }

    public static boolean isAfkFrozen(ServerPlayer player) {
        Handler current = handler;
        return current != null && current.isAfkFrozen(player);
    }

    public static void recordInstanceLeave(ServerPlayer player, long instanceId, long nowTick, float danger) {
        Handler current = handler;
        if (current != null) {
            current.recordInstanceLeave(player, instanceId, nowTick, danger);
        }
    }

    public static float computeReentryDanger(ServerPlayer player, long targetInstanceId,
                                             float decayedDanger, long nowTick) {
        Handler current = handler;
        return current != null
                ? current.computeReentryDanger(player, targetInstanceId, decayedDanger, nowTick)
                : decayedDanger;
    }
}
