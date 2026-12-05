package com.miningdim.job.fisher.ore;

import net.minecraftforge.common.ForgeConfigSpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.EnumMap;
import java.util.Map;

/** 获取概率与收购价为首测值，由服务器配置统一调整。 */
public final class OreFishingConfig {
    private static final Logger LOGGER = LoggerFactory.getLogger("miningdim/fishing");
    private static final int MAX_TOTAL_WEIGHT = 10_000;
    private static final int[] DEFAULT_WEIGHTS = {2000, 800, 200, 100, 20};

    public static final ForgeConfigSpec SPEC;
    static final Map<OreFishType, ForgeConfigSpec.IntValue> CATCH_WEIGHTS = new EnumMap<>(OreFishType.class);
    private static final Map<OreFishType, ForgeConfigSpec.LongValue> SELL_PRICES = new EnumMap<>(OreFishType.class);

    /** 最近一次通过总和校验 (<= 10000) 的只读权重快照，按 {@link OreFishType#ordinal()} 索引。 */
    private static volatile int[] validatedWeights = DEFAULT_WEIGHTS.clone();

    static {
        ForgeConfigSpec.Builder builder = new ForgeConfigSpec.Builder();
        builder.comment("每次矿洞水域成功钓获的万分权重；五鱼总和不得超过10000，余量沿用原掉落。")
                .push("catch_weights");
        for (OreFishType type : OreFishType.values()) {
            CATCH_WEIGHTS.put(type, builder.defineInRange(type.id(), DEFAULT_WEIGHTS[type.ordinal()], 0, MAX_TOTAL_WEIGHT));
        }
        builder.pop();
        builder.comment("原鱼每条基础收购价，实际收入经过统一每日信用点衰减。首测价格可调整。")
                .push("sell_prices");
        long[] prices = {20L, 80L, 400L, 600L, 2000L};
        for (OreFishType type : OreFishType.values()) {
            SELL_PRICES.put(type, builder.defineInRange(type.id(), prices[type.ordinal()], 1L, 1000000L));
        }
        builder.pop();
        SPEC = builder.build();
    }

    private OreFishingConfig() {
    }

    /** 返回最近一次通过校验的钓获权重快照值（运行期热重载失败时保持旧快照不变）。 */
    public static int catchWeight(OreFishType type) {
        return validatedWeights[type.ordinal()];
    }

    /** 单次 volatile 读取整张不可变权重快照，防止热重载并发撕裂分段。 */
    static int[] catchWeightsSnapshot() {
        return validatedWeights;
    }

    public static long sellPrice(OreFishType type) {
        return SELL_PRICES.get(type).get();
    }

    /** 开服加载校验 (ModConfigEvent.Loading): 合计超过 10000 时抛异常拒绝开服，通过则发布新快照。 */
    public static void validate() {
        int[] candidate = readSpecWeights();
        int total = sumWeights(candidate);
        if (total > MAX_TOTAL_WEIGHT) {
            throw new IllegalArgumentException("矿石鱼钓获权重之和超过" + MAX_TOTAL_WEIGHT + ": " + total);
        }
        validatedWeights = candidate;
    }

    /**
     * 运行期热重载校验 (ModConfigEvent.Reloading / job-fisher-04):
     * Forge 47.3.0 的 ConfigWatcher 先将新值写入 spec 再派发 Reloading，监听器抛异常无法回滚且只落在监视线程。
     * 故仅在合计 <= 10000 时原子替换快照；超限时记录 ERROR（含合计）并保留上次已校验快照，不抛异常。
     *
     * @return true=校验通过并已切换新快照; false=校验失败并沿用旧快照
     */
    public static boolean reload() {
        int[] candidate = readSpecWeights();
        int total = sumWeights(candidate);
        if (total > MAX_TOTAL_WEIGHT) {
            LOGGER.error("[miningdim] 矿石鱼钓获权重热重载被拒绝: 合计 {} 超过上限 {}，保留上次已校验快照",
                    total, MAX_TOTAL_WEIGHT);
            return false;
        }
        validatedWeights = candidate;
        return true;
    }

    private static int[] readSpecWeights() {
        OreFishType[] types = OreFishType.values();
        int[] snapshot = new int[types.length];
        for (OreFishType type : types) {
            snapshot[type.ordinal()] = CATCH_WEIGHTS.get(type).get();
        }
        return snapshot;
    }

    private static int sumWeights(int[] weights) {
        int total = 0;
        for (int weight : weights) {
            total += weight;
        }
        return total;
    }
}
