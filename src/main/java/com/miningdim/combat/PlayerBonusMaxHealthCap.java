package com.miningdim.combat;

import net.minecraft.server.level.ServerPlayer;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.DoubleSupplier;
import java.util.function.ToDoubleFunction;

/**
 * 跨职业额外最大生命全局帽登记表 (job-brewer-06, 对标 {@link PlayerDamageReduction})。
 *
 * <p>酿酒师金酒与塔罗师共享同一额外最大生命上限 ({@code base * capPct}, 默认 {@code 1.0}, 由
 * {@code BrewerSystem#register} 绑定 {@code BrewerConfig.GLOBAL_BONUS_MAX_HEALTH_CAP_PCT::get})。
 * 位于中立模块 {@code wok-combat-core}，供各职业双向查询其它来源的正向加成并在来源移除后
 * 通知其它职业重算回补，避免职业模块互相 import。
 */
public final class PlayerBonusMaxHealthCap {

    /** 未绑定配置提供方时的默认全局帽比例 (1.0 = base 的 100%)。 */
    public static final double DEFAULT_CAP_PCT = 1.0D;
    /** 酿酒师金酒来源标识。 */
    public static final String SOURCE_GIN = "brewer_gin";
    /** 塔罗师最大生命来源标识。 */
    public static final String SOURCE_TAROT = "tarot";

    private static volatile DoubleSupplier capPctSupplier = () -> DEFAULT_CAP_PCT;
    private static final Map<String, ToDoubleFunction<ServerPlayer>> READERS = new ConcurrentHashMap<>();
    private static final Map<String, BiConsumer<String, ServerPlayer>> LISTENERS = new ConcurrentHashMap<>();
    /** 同玩家重入守卫 (防止 A 通知 B 重算时反向递归通知 A)。 */
    private static final Set<UUID> NOTIFYING = ConcurrentHashMap.newKeySet();

    private PlayerBonusMaxHealthCap() {
    }

    /** 绑定全局帽比例配置读取器 (默认保留 {@code miningdim-brewer.toml} 的原配置键)。 */
    public static void bindCapPct(DoubleSupplier supplier) {
        if (supplier == null) {
            throw new IllegalArgumentException("capPct supplier must not be null");
        }
        capPctSupplier = supplier;
    }

    /** 当前生效的全局帽比例 (>= 0)。 */
    public static double capPct() {
        double raw = capPctSupplier.getAsDouble();
        return Double.isFinite(raw) && raw >= 0.0D ? raw : 0.0D;
    }

    /** 基于玩家属性 {@code baseValue} (不含瞬态修饰) 算出的全局额外最大生命上限。 */
    public static double globalCapFor(double baseMaxHealth) {
        if (!Double.isFinite(baseMaxHealth) || baseMaxHealth <= 0.0D) {
            return 0.0D;
        }
        return baseMaxHealth * capPct();
    }

    /** 登记命名额外最大生命读取器 (重复登记同名 id 覆盖旧值，支持重绑)。 */
    public static void registerSource(String sourceId, ToDoubleFunction<ServerPlayer> reader) {
        requireId(sourceId);
        if (reader == null) {
            throw new IllegalArgumentException("reader must not be null");
        }
        READERS.put(sourceId, reader);
    }

    /** 注销命名读取器 (测试清理用)。 */
    public static void unregisterSource(String sourceId) {
        if (sourceId != null) {
            READERS.remove(sourceId);
        }
    }

    /** 登记变更回补监听器 (某来源移除修饰后回调其它来源按需重算)。 */
    public static void registerChangeListener(String listenerId, BiConsumer<String, ServerPlayer> listener) {
        requireId(listenerId);
        if (listener == null) {
            throw new IllegalArgumentException("listener must not be null");
        }
        LISTENERS.put(listenerId, listener);
    }

    /** 注销变更回补监听器 (测试清理用)。 */
    public static void unregisterChangeListener(String listenerId) {
        if (listenerId != null) {
            LISTENERS.remove(listenerId);
        }
    }

    /** 汇总除 {@code selfSourceId} 之外所有已登记来源的正向额外最大生命贡献之和。 */
    public static double otherBonus(String selfSourceId, ServerPlayer player) {
        if (player == null) {
            return 0.0D;
        }
        double sum = 0.0D;
        for (Map.Entry<String, ToDoubleFunction<ServerPlayer>> entry : READERS.entrySet()) {
            if (entry.getKey().equals(selfSourceId)) {
                continue;
            }
            double bonus = entry.getValue().applyAsDouble(player);
            if (Double.isFinite(bonus) && bonus > 0.0D) {
                sum += bonus;
            }
        }
        return sum;
    }

    /**
     * 把拟增正量钳到全局帽剩余额度内 (纯函数, 金酒与塔罗共用单一权威公式):
     * {@code max(0, min(desired, base * capPct - max(0, otherBonus) - max(0, currentSelfBonus)))}。
     * {@code currentSelfBonus} 取 {@code max(0, ...)} 确保负向减益到期移除后不会把总加成抬穿全局帽。
     */
    public static double clampRemaining(double desired, double baseMaxHealth,
                                        double otherBonus, double currentSelfBonus) {
        if (!Double.isFinite(desired) || desired <= 0.0D) {
            return 0.0D;
        }
        double cap = globalCapFor(baseMaxHealth);
        double used = Math.max(0.0D, otherBonus) + Math.max(0.0D, currentSelfBonus);
        double remaining = cap - used;
        if (remaining <= 0.0D) {
            return 0.0D;
        }
        return Math.min(desired, remaining);
    }

    /** 通知除变更发起方之外的监听者重算最大生命加成 (同玩家防重入)。 */
    public static void notifyChanged(String changedSourceId, ServerPlayer player) {
        if (player == null || LISTENERS.isEmpty()) {
            return;
        }
        UUID id = player.getUUID();
        if (!NOTIFYING.add(id)) {
            return;
        }
        try {
            for (Map.Entry<String, BiConsumer<String, ServerPlayer>> entry : LISTENERS.entrySet()) {
                if (entry.getKey().equals(changedSourceId)) {
                    continue;
                }
                entry.getValue().accept(changedSourceId, player);
            }
        } finally {
            NOTIFYING.remove(id);
        }
    }

    private static void requireId(String id) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("source/listener id must not be blank");
        }
    }
}
