package com.miningdim.marriage;

import java.util.UUID;

/**
 * 婚戒距离共鸣的纯数据客户端态持有者 (结婚系统 spec 第八章, quest-marriage-04)。
 *
 * 刻意不 import 任何 {@code net.minecraft.client.*} 类: 由客户端隔离类
 * {@code com.miningdim.marriage.client.RingResonanceClient} 在 {@code ClientTickEvent} 写入,
 * 由 {@link RingItem#isFoil} 只读读取。专用服务端永不写入, 字段恒为 {@code null}。
 */
public final class RingResonanceState {

    /** 触发婚戒距离共鸣的最大水平/欧氏距离 (格); 超出即熄灭为普通戒指。 */
    public static final double MAX_RESONANCE_DISTANCE = 48.0D;

    private static volatile UUID resonantSpouseId;

    private RingResonanceState() {
    }

    /** 记录当前正与本地玩家手持婚戒产生共鸣的配偶 UUID。 */
    public static void update(UUID spouseId) {
        resonantSpouseId = spouseId;
    }

    /** 熄灭共鸣 (未手持婚戒、伴侣离线/跨维/超距或登出服务器时调用)。 */
    public static void clear() {
        resonantSpouseId = null;
    }

    /** 指定配偶 UUID 对应的婚戒此刻是否应显示附魔微光。 */
    public static boolean isResonatingFor(UUID spouseId) {
        UUID active = resonantSpouseId;
        return active != null && active.equals(spouseId);
    }

    /**
     * 按与伴侣的欧氏距离计算心形粒子生成间隔 (ticks); 返回 {@code 0} 表示超出共鸣范围或非法距离 (熄灭)。
     * 伴侣越近间隔越短、粒子越密。
     */
    public static int particleIntervalTicks(double distance) {
        if (!Double.isFinite(distance) || distance < 0.0D || distance > MAX_RESONANCE_DISTANCE) {
            return 0;
        }
        if (distance <= 8.0D) {
            return 6;
        }
        if (distance <= 16.0D) {
            return 12;
        }
        if (distance <= 32.0D) {
            return 24;
        }
        return 40;
    }
}
