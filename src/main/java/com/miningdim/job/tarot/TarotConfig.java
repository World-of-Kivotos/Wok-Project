package com.miningdim.job.tarot;

import net.minecraftforge.common.ForgeConfigSpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 塔罗师全局旋钮 (TarotReader spec 第七/八/九/十/十三章 PENDING 推荐默认值)。独立 SERVER 级
 * ForgeConfigSpec, 由 {@link TarotSystem} 在 register 内 registerConfig("miningdim-tarot.toml")。
 *
 * 为何不塞进 com.miningdim.config.MiningServerConfig: 该类自述 "abuse 闸门配置不在 IMiningConfig 接口面内,
 * 由反滥用子系统在其引入对应门面时自带 spec 段, 此处不预置无读取方的死键" —— 即工程惯例是 "谁的旋钮谁带 spec
 * 段"。塔罗师照此自带本类, 不污染中央 config (任务铁律: 严禁改中央; 各子系统自持)。
 *
 * 读值纪律 (C6): 业务代码实时 *.get(), 严禁缓存或硬编码同义裸常量。所有牌效逐档数值不在此 (走 datapack JSON,
 * spec 第十一章), 此处只放系统级总闸门 (出率/合成四结果概率/CD/经济/经验/碎片/pity)。
 */
public final class TarotConfig {

    public static final ForgeConfigSpec SPEC;
    private static final Logger LOGGER = LoggerFactory.getLogger("miningdim/tarot");
    private static final double PROB_EPS = 1.0e-9D;

    /** 已通过跨键不变量校验的高级卡包与合成概率快照 (hot-reload-config-datapack-08)。 */
    public record ValidatedSnapshot(
            int advancedDrawCount,
            double advancedDerivedChance,
            double craftRSuccess, double craftRReverse, double craftRShatter,
            double craftSrSuccess, double craftSrReverse, double craftSrShatter,
            double craftSsrSuccess, double craftSsrReverse, double craftSsrShatter,
            double craftUrSuccess, double craftUrShatter) {
    }

    private static volatile ValidatedSnapshot validatedSnapshot = defaultSnapshot();

    // ---- 本地测试解锁 ----
    /**
     * 仅供测试环境使用。开启后用牌跳过 owner/等级/CD 三道闸门, 且不消耗卡牌、不结算经验；卡包购买免费且不计日限。
     * 正式环境默认 false, 避免测试便利改变生产平衡。
     */
    public static final ForgeConfigSpec.BooleanValue TEST_MODE;

    // ---- 图鉴 → 平板皮肤联动 ----
    /**
     * 图鉴里程碑是否解锁平板主题（星屑 / 闪耀星辰 / 星辰之主）。默认 true；置 false 时只记录图鉴、不解锁主题，
     * 方便单独验证图鉴或活动期临时关闭联动。
     */
    public static final ForgeConfigSpec.BooleanValue CODEX_UNLOCK_THEMES;

    // ---- 用牌冷却 (spec 9.5) ----
    /** 全局 GCD (ticks); 1.5s = 30 ticks。 */
    public static final ForgeConfigSpec.IntValue GCD_TICKS;
    /** 功能牌每卡 CD (ticks); ~10s。 */
    public static final ForgeConfigSpec.IntValue CD_UTILITY_TICKS;
    /** 增益牌每卡 CD (ticks); ~25s。 */
    public static final ForgeConfigSpec.IntValue CD_BUFF_TICKS;
    /** 强战斗牌每卡 CD (ticks); ~45s。 */
    public static final ForgeConfigSpec.IntValue CD_COMBAT_TICKS;

    // ---- 单牌原始经验 (spec 9.1) ----
    public static final ForgeConfigSpec.IntValue XP_R;
    public static final ForgeConfigSpec.IntValue XP_SR;
    public static final ForgeConfigSpec.IntValue XP_SSR;
    public static final ForgeConfigSpec.IntValue XP_UR;
    public static final ForgeConfigSpec.IntValue XP_SHINY;
    /** 合成成功额外小额经验 (spec 9.1)。 */
    public static final ForgeConfigSpec.IntValue XP_CRAFT_SUCCESS;

    // ---- 经济: 卡包售价 (spec 第十章; 信用点) ----
    public static final ForgeConfigSpec.IntValue PRICE_COMMON_PACK;
    public static final ForgeConfigSpec.IntValue PRICE_ADVANCED_PACK;
    /** 闪耀卡包青辉石售价 (spec 第七章: 不走信用点, 青辉石高价)。 */
    public static final ForgeConfigSpec.IntValue PRICE_SHINY_PACK_AZURE;
    /** 每日购包上限 (并入 economy UTC 翻日; spec 第十章)。 */
    public static final ForgeConfigSpec.IntValue DAILY_PACK_LIMIT;

    // ---- 卡包出率 (spec 第七章 PENDING 推荐) ----
    /** 高级卡包每张出 SSR 的概率 (其余为 SR)。 */
    public static final ForgeConfigSpec.DoubleValue ADVANCED_SSR_CHANCE;
    /** 高级卡包附带派生卡包的概率 (期望 E<1 几何收敛; spec 第七章)。 */
    public static final ForgeConfigSpec.DoubleValue ADVANCED_DERIVED_CHANCE;
    /** 高级卡包一次产出张数。 */
    public static final ForgeConfigSpec.IntValue ADVANCED_DRAW_COUNT;
    /** pity: 连续 N 个高级包未出 SSR 则下个包保底 SSR (spec 第七章)。 */
    public static final ForgeConfigSpec.IntValue PITY_SSR_PACKS;
    /** 重复牌转塔罗碎片的张数 (spec 第七章: 转化率)。 */
    public static final ForgeConfigSpec.IntValue DUPLICATE_SHARD_REFUND;
    /** 碎片兑换指定牌所需碎片数 (spec 第七/十三章 6: 攒够换指定牌, 给非洲玩家确定性毕业线)。 */
    public static final ForgeConfigSpec.IntValue SHARD_EXCHANGE_COST;
    /** Minimum champion star eligible for a rare shiny-pack drop. */
    public static final ForgeConfigSpec.IntValue SHINY_PACK_DROP_MIN_STAR;
    /** Drop chance per eligible star step (min star uses 1x, each higher star adds another 1x). */
    public static final ForgeConfigSpec.DoubleValue SHINY_PACK_DROP_CHANCE_PER_STAR;

    // ---- 合成四结果概率 (spec 第八章表; 进 config) ----
    // R->SR
    public static final ForgeConfigSpec.DoubleValue CRAFT_R_SUCCESS;
    public static final ForgeConfigSpec.DoubleValue CRAFT_R_REVERSE;
    public static final ForgeConfigSpec.DoubleValue CRAFT_R_SHATTER;
    // SR->SSR
    public static final ForgeConfigSpec.DoubleValue CRAFT_SR_SUCCESS;
    public static final ForgeConfigSpec.DoubleValue CRAFT_SR_REVERSE;
    public static final ForgeConfigSpec.DoubleValue CRAFT_SR_SHATTER;
    // SSR->UR
    public static final ForgeConfigSpec.DoubleValue CRAFT_SSR_SUCCESS;
    public static final ForgeConfigSpec.DoubleValue CRAFT_SSR_REVERSE;
    public static final ForgeConfigSpec.DoubleValue CRAFT_SSR_SHATTER;
    // UR->闪耀 (无逆转)
    public static final ForgeConfigSpec.DoubleValue CRAFT_UR_SUCCESS;
    public static final ForgeConfigSpec.DoubleValue CRAFT_UR_SHATTER;

    static {
        ForgeConfigSpec.Builder b = new ForgeConfigSpec.Builder();

        b.push("testing");
        TEST_MODE = b.comment("Testing only: bypass card gates/consumption/XP; tarot pack purchases are free and ignore the daily purchase limit")
                .define("testMode", false);
        b.pop();

        b.push("codex");
        CODEX_UNLOCK_THEMES = b.comment("Unlock tablet themes (stardust / shining / starmaster) from tarot codex milestones")
                .define("codexUnlockThemes", true);
        b.pop();

        b.push("cooldown");
        GCD_TICKS = b.comment("Global cooldown between any two card plays, in ticks (spec 9.5: 1.5s = 30)")
                .defineInRange("gcdTicks", 30, 1, 200);
        CD_UTILITY_TICKS = b.comment("Per-card CD for utility cards, in ticks (~10s)")
                .defineInRange("utilityCdTicks", 200, 20, 6000);
        CD_BUFF_TICKS = b.comment("Per-card CD for buff cards, in ticks (~25s)")
                .defineInRange("buffCdTicks", 500, 20, 6000);
        CD_COMBAT_TICKS = b.comment("Per-card CD for strong combat cards, in ticks (~45s)")
                .defineInRange("combatCdTicks", 900, 20, 6000);
        b.pop();

        b.push("experience");
        XP_R = b.comment("Raw xp for playing an R card (spec 9.1)")
                .defineInRange("rawXpR", 8, 0, 100000);
        XP_SR = b.defineInRange("rawXpSr", 16, 0, 100000);
        XP_SSR = b.defineInRange("rawXpSsr", 32, 0, 100000);
        XP_UR = b.defineInRange("rawXpUr", 60, 0, 100000);
        XP_SHINY = b.defineInRange("rawXpShiny", 120, 0, 100000);
        XP_CRAFT_SUCCESS = b.comment("Small bonus raw xp on a successful craft (spec 9.1)")
                .defineInRange("rawXpCraftSuccess", 10, 0, 100000);
        b.pop();

        b.push("economy");
        PRICE_COMMON_PACK = b.comment("Common pack price in CREDIT (spec 10)")
                .defineInRange("commonPackCredit", 200, 0, 10000000);
        PRICE_ADVANCED_PACK = b.comment("Advanced pack price in CREDIT (spec 10)")
                .defineInRange("advancedPackCredit", 1200, 0, 10000000);
        PRICE_SHINY_PACK_AZURE = b.comment("Shiny pack price in AZURE (spec 7: never CREDIT)")
                .defineInRange("shinyPackAzure", 64, 0, 10000000);
        DAILY_PACK_LIMIT = b.comment("Max packs purchasable per UTC day per player (spec 10)")
                .defineInRange("dailyPackLimit", 20, 0, 100000);
        b.pop();

        b.push("gacha");
        ADVANCED_SSR_CHANCE = b.comment("Per-card SSR chance in an advanced pack; remainder is SR (spec 7 PENDING)")
                .defineInRange("advancedSsrChance", 0.20D, 0.0D, 1.0D);
        ADVANCED_DERIVED_CHANCE = b.comment("Chance an advanced pack yields a derived advanced pack (drawCount*chance must stay < 1 for geometric convergence; spec 7; openAdvanced asserts E<1)")
                .defineInRange("advancedDerivedChance", 0.10D, 0.0D, 0.30D);
        ADVANCED_DRAW_COUNT = b.comment("Cards produced per advanced pack (spec 7; drawCount*derivedChance must stay < 1)")
                .defineInRange("advancedDrawCount", 3, 1, 6);
        PITY_SSR_PACKS = b.comment("After this many advanced packs with no SSR, the next pack guarantees one SSR (spec 7)")
                .defineInRange("pitySsrPacks", 10, 1, 1000);
        DUPLICATE_SHARD_REFUND = b.comment("Tarot shards refunded per duplicate card converted (spec 7)")
                .defineInRange("duplicateShardRefund", 1, 0, 64);
        SHARD_EXCHANGE_COST = b.comment("Tarot shards required to exchange for a chosen card (spec 7/13.6: deterministic graduation line)")
                .defineInRange("shardExchangeCost", 40, 1, 100000);
        SHINY_PACK_DROP_MIN_STAR = b.comment("Minimum champion star that can rarely award a shiny tarot pack")
                .defineInRange("shinyPackDropMinStar", 6, 1, 10);
        SHINY_PACK_DROP_CHANCE_PER_STAR = b.comment("Shiny-pack drop chance per eligible champion star step; 6-star=1x, 10-star=5x with default min=6")
                .defineInRange("shinyPackDropChancePerStar", 0.005D, 0.0D, 1.0D);
        b.pop();

        // 合成四结果: 大破碎概率 = 1 - 成功 - 逆转 - 破碎 (派生, 不单列, 保证四率和恒为 1)。
        b.push("craft");
        CRAFT_R_SUCCESS = b.comment("R->SR success (spec 8 table)")
                .defineInRange("rToSrSuccess", 0.50D, 0.0D, 1.0D);
        CRAFT_R_REVERSE = b.defineInRange("rToSrReverse", 0.12D, 0.0D, 1.0D);
        CRAFT_R_SHATTER = b.defineInRange("rToSrShatter", 0.28D, 0.0D, 1.0D);
        CRAFT_SR_SUCCESS = b.defineInRange("srToSsrSuccess", 0.40D, 0.0D, 1.0D);
        CRAFT_SR_REVERSE = b.defineInRange("srToSsrReverse", 0.12D, 0.0D, 1.0D);
        CRAFT_SR_SHATTER = b.defineInRange("srToSsrShatter", 0.36D, 0.0D, 1.0D);
        CRAFT_SSR_SUCCESS = b.defineInRange("ssrToUrSuccess", 0.28D, 0.0D, 1.0D);
        CRAFT_SSR_REVERSE = b.defineInRange("ssrToUrReverse", 0.12D, 0.0D, 1.0D);
        CRAFT_SSR_SHATTER = b.defineInRange("ssrToUrShatter", 0.45D, 0.0D, 1.0D);
        CRAFT_UR_SUCCESS = b.comment("UR->Shiny success (no reverse; hardest tier; needs L10)")
                .defineInRange("urToShinySuccess", 0.15D, 0.0D, 1.0D);
        CRAFT_UR_SHATTER = b.defineInRange("urToShinyShatter", 0.55D, 0.0D, 1.0D);
        b.pop();

        SPEC = b.build();
    }

    private TarotConfig() {
    }

    /** 取最近一次通过跨键校验的快照 (未加载或热重载被拒时保持上次合法值/默认值)。 */
    public static ValidatedSnapshot snapshot() {
        return validatedSnapshot;
    }

    /** 开服加载校验 (ModConfigEvent.Loading): 违背跨键不变量时抛异常拒绝加载, 通过则发布新快照。 */
    public static void validate() {
        ValidatedSnapshot candidate = readCandidateSnapshot();
        checkInvariants(candidate);
        validatedSnapshot = candidate;
    }

    /**
     * 运行期热重载校验 (ModConfigEvent.Reloading / hot-reload-config-datapack-08):
     * Forge 先将新值写入 spec 再派发 Reloading, 故违背不变量时记录 ERROR 并保留上次合法快照。
     *
     * @return true=校验通过并已切换新快照; false=校验失败并回退沿用旧快照
     */
    public static boolean reload() {
        ValidatedSnapshot candidate = readCandidateSnapshot();
        try {
            checkInvariants(candidate);
        } catch (IllegalArgumentException e) {
            LOGGER.error("[miningdim] 塔罗配置热重载被拒绝, 保留上次已校验快照: {}", e.getMessage());
            return false;
        }
        validatedSnapshot = candidate;
        return true;
    }

    /** 校验跨键不变量: 高级卡包派生期望 < 1.0 且四档合成概率和 <= 1.0。 */
    public static void checkInvariants(ValidatedSnapshot s) {
        double expectation = s.advancedDrawCount() * s.advancedDerivedChance();
        if (!Double.isFinite(expectation) || expectation >= 1.0D) {
            throw new IllegalArgumentException(
                    "advancedDrawCount * advancedDerivedChance must be < 1.0, got "
                            + s.advancedDrawCount() + " * " + s.advancedDerivedChance() + " = " + expectation);
        }
        checkCraftSum("R->SR", s.craftRSuccess(), s.craftRReverse(), s.craftRShatter());
        checkCraftSum("SR->SSR", s.craftSrSuccess(), s.craftSrReverse(), s.craftSrShatter());
        checkCraftSum("SSR->UR", s.craftSsrSuccess(), s.craftSsrReverse(), s.craftSsrShatter());
        checkCraftSum("UR->SHINY", s.craftUrSuccess(), 0.0D, s.craftUrShatter());
    }

    private static void checkCraftSum(String tier, double success, double reverse, double shatter) {
        double sum = success + reverse + shatter;
        if (!Double.isFinite(sum) || success < 0.0D || reverse < 0.0D || shatter < 0.0D || sum > 1.0D + PROB_EPS) {
            throw new IllegalArgumentException(
                    "tarot craft probability sum for " + tier + " must be in [0, 1], got " + sum);
        }
    }

    private static ValidatedSnapshot readCandidateSnapshot() {
        return new ValidatedSnapshot(
                ADVANCED_DRAW_COUNT.get(),
                ADVANCED_DERIVED_CHANCE.get(),
                CRAFT_R_SUCCESS.get(), CRAFT_R_REVERSE.get(), CRAFT_R_SHATTER.get(),
                CRAFT_SR_SUCCESS.get(), CRAFT_SR_REVERSE.get(), CRAFT_SR_SHATTER.get(),
                CRAFT_SSR_SUCCESS.get(), CRAFT_SSR_REVERSE.get(), CRAFT_SSR_SHATTER.get(),
                CRAFT_UR_SUCCESS.get(), CRAFT_UR_SHATTER.get());
    }

    private static ValidatedSnapshot defaultSnapshot() {
        return new ValidatedSnapshot(
                3, 0.10D,
                0.50D, 0.12D, 0.28D,
                0.40D, 0.12D, 0.36D,
                0.28D, 0.12D, 0.45D,
                0.15D, 0.55D);
    }
}
