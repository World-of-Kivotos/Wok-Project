package com.miningdim.champion;

import com.miningdim.champion.aggregate.PlayerControlAggregator;
import com.miningdim.champion.aggregate.PlayerDotAccumulator;
import com.miningdim.champion.aggregate.RetaliationAggregator;
import com.miningdim.champion.integration.ChampionPromoter;
import com.miningdim.core.Difficulty;
import com.miningdim.core.MiningConstants;
import com.miningdim.job.engineer.testutil.FixedDoubleRandom;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.util.UUID;

/**
 * 精英怪效果地基纯逻辑 GameTest (ChampionStarAffix spec 第十四章实现拆分 9; 本任务地基交付的两块共享基建)。
 *
 * 覆盖:
 *  - {@link ChampionAffixState} 品质读取器: 无 NBT 子表 (命令召唤冠军) 按 tier 兜底品质推导 + 抬到词条最低可用档;
 *    有 NBT 子表读回盖章 ordinal + 脏 NBT 越档钳回; writeQuality 往返一致; ordinal 越界拒。
 *  - {@link ChampionEffectRegistries} 三聚合器注册表: 按需创建复用同一实例 (保滚动窗状态) + clearAll 清三表 +
 *    reset 清全表 + 反伤构造给 attackerMaxHp。
 *  - {@link PlayerDotAccumulator} per-player DoT 秒窗缓冲: 逐源累加 + 跨秒 flush 经 DotAggregator 衰减到 15% maxHP
 *    合计封顶 + 同源刷新累加 + flush 后清缓冲。
 *
 * 严禁触 Champions 加载路径 (compileOnly 铁律): 只断言纯逻辑 (品质推导 / 注册表存取清理 / DoT 秒窗衰减), 不引用
 * top.theillusivec4.champions.*。断言均为具体业务结果 (删兜底/删钳制/删 flush 衰减/删清理后对应 test 立挂)。
 * template = "empty", batch = "champion_foundation"。
 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class ChampionFoundationGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "champion_foundation";
    private static final double EPS = 1e-6D;

    // ============================================================
    // 品质读取器: 命令召唤/无 NBT 冠军按 tier 兜底 (ChampionAffixState.defaultQualityFor)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void defaultQualityByTier(GameTestHelper helper) {
        // 普通词条 (复合装甲, 最低可用 = 普通): 兜底 = 该星最高品质。
        // 5star 最高品质 = 高级(RARE); 10star = 闪耀(LEGENDARY); 1star = 普通(COMMON)。
        helper.assertTrue(
                ChampionAffixState.defaultQualityFor(AffixDef.COMPOSITE_ARMOR, StarRank.ofStar(5)) == AffixQuality.RARE,
                "5star composite armor default = RARE (star max quality)");
        helper.assertTrue(
                ChampionAffixState.defaultQualityFor(AffixDef.COMPOSITE_ARMOR, StarRank.ofStar(10)) == AffixQuality.LEGENDARY,
                "10star composite armor default = LEGENDARY");
        helper.assertTrue(
                ChampionAffixState.defaultQualityFor(AffixDef.COMPOSITE_ARMOR, StarRank.ofStar(1)) == AffixQuality.COMMON,
                "1star composite armor default = COMMON");

        // 前导 0 占位词条 (重型护甲最低高级RARE): 7star 最高品质=超凡EPIC >= 最低可用RARE -> 默认 EPIC。
        helper.assertTrue(
                ChampionAffixState.defaultQualityFor(AffixDef.HEAVY_ARMOR, StarRank.ofStar(7)) == AffixQuality.EPIC,
                "7star heavy armor default = EPIC (>= min usable RARE)");
        // 小男孩最低超凡EPIC: 7star 最高=EPIC 恰等于最低可用 -> 默认 EPIC (兜底不低于最低可用档)。
        helper.assertTrue(
                ChampionAffixState.defaultQualityFor(AffixDef.LITTLE_BOY, StarRank.ofStar(7)) == AffixQuality.EPIC,
                "7star little boy default = EPIC (min usable raised)");
        helper.succeed();
    }

    // ============================================================
    // 品质读取器: NBT 子表读回盖章 ordinal + 脏 NBT 越档钳回 (ChampionAffixState.qualityOf)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void qualityFromNbtAndClamp(GameTestHelper helper) {
        StarRank s7 = StarRank.ofStar(7); // 最高品质 = 超凡 EPIC。
        CompoundTag sub = new CompoundTag();

        // writeQuality 往返: 盖章中级(UNCOMMON ordinal=1)的燃烧, 读回 UNCOMMON。
        ChampionAffixState.writeQuality(sub, new AffixSelection(AffixDef.BURNING, AffixQuality.UNCOMMON));
        helper.assertTrue(sub.getInt("BURNING") == AffixQuality.UNCOMMON.ordinal(),
                "writeQuality stores ordinal under enum-name key");
        helper.assertTrue(
                ChampionAffixState.qualityOf(sub, AffixDef.BURNING, s7) == AffixQuality.UNCOMMON,
                "qualityOf reads back stamped UNCOMMON");

        // 脏 NBT 越档: 手写一个超过该星上限的 ordinal (闪耀 LEGENDARY=4 > 7star EPIC=3), 读时钳回 EPIC。
        CompoundTag dirty = new CompoundTag();
        dirty.putInt(ChampionAffixState.nbtKeyOf(AffixDef.BURNING), AffixQuality.LEGENDARY.ordinal());
        helper.assertTrue(
                ChampionAffixState.qualityOf(dirty, AffixDef.BURNING, s7) == AffixQuality.EPIC,
                "dirty over-tier ordinal clamped to star max EPIC");

        // 无该词条条目 (NBT 子表存在但缺键): 走 tier 兜底 (= 该星最高品质, 复合装甲最低普通)。
        helper.assertTrue(
                ChampionAffixState.qualityOf(sub, AffixDef.COMPOSITE_ARMOR, s7) == AffixQuality.EPIC,
                "missing key falls back to tier default EPIC");
        // null 子表 (完全无品质表): 同样走兜底。
        helper.assertTrue(
                ChampionAffixState.qualityOf(null, AffixDef.COMPOSITE_ARMOR, s7) == AffixQuality.EPIC,
                "null tag falls back to tier default");

        // 前导 0 占位词条脏 NBT 抬底: 给重型护甲 (最低高级RARE) 存普通(COMMON=0), 读时抬到 RARE。
        CompoundTag belowMin = new CompoundTag();
        belowMin.putInt(ChampionAffixState.nbtKeyOf(AffixDef.HEAVY_ARMOR), AffixQuality.COMMON.ordinal());
        helper.assertTrue(
                ChampionAffixState.qualityOf(belowMin, AffixDef.HEAVY_ARMOR, s7) == AffixQuality.RARE,
                "stored below-min raised to min usable RARE");
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void qualityOrdinalBoundsRejected(GameTestHelper helper) {
        boolean rejected = false;
        try {
            ChampionAffixState.qualityFromOrdinal(5); // 仅 0-4 合法。
        } catch (IllegalArgumentException expected) {
            rejected = true;
        }
        helper.assertTrue(rejected, "ordinal 5 (out of [0,4]) rejected, not silently coerced");

        boolean negRejected = false;
        try {
            ChampionAffixState.qualityFromOrdinal(-1);
        } catch (IllegalArgumentException expected) {
            negRejected = true;
        }
        helper.assertTrue(negRejected, "negative ordinal rejected");
        helper.succeed();
    }

    // ============================================================
    // 聚合器注册表: 按需创建复用 + clearAll/reset (ChampionEffectRegistries)
    // ============================================================

    /*
     * 注册表是进程级全局表, 早于本批跑完的其它批次 (精英战斗、DoT 用例) 会在里面留下别的玩家的条目; GameTest 的批次
     * 执行顺序又会随批次集合变化而变。故两条用例只断言"本用例自己加进去的那几条"(相对进门时的基线), 不假设表是空的。
     */

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void registriesCreateReuseAndClear(GameTestHelper helper) {
        UUID player = UUID.randomUUID();
        UUID attacker = UUID.randomUUID();
        int baseline = ChampionEffectRegistries.totalSize();
        try {
            helper.assertTrue(!ChampionEffectRegistries.hasDot(player), "no dot accumulator before access");
            helper.assertTrue(!ChampionEffectRegistries.hasControl(player), "no control aggregator before access");
            helper.assertTrue(!ChampionEffectRegistries.hasRetaliation(attacker), "no retaliation before access");

            // 按需创建; 同 UUID 二次取回同一实例 (复用保滚动窗状态)。
            PlayerDotAccumulator dot1 = ChampionEffectRegistries.dotFor(player);
            PlayerDotAccumulator dot2 = ChampionEffectRegistries.dotFor(player);
            helper.assertTrue(dot1 == dot2, "dotFor reuses same instance per player");
            helper.assertTrue(ChampionEffectRegistries.hasDot(player), "dot registered after access");

            PlayerControlAggregator ctl1 = ChampionEffectRegistries.controlFor(player);
            PlayerControlAggregator ctl2 = ChampionEffectRegistries.controlFor(player);
            helper.assertTrue(ctl1 == ctl2, "controlFor reuses same instance per player");

            // 反伤构造须 attackerMaxHp = 80 -> perSecondCap 30% = 24, perWindowCap 40% = 32。
            RetaliationAggregator ret1 = ChampionEffectRegistries.retaliationFor(attacker, 80.0D);
            RetaliationAggregator ret2 = ChampionEffectRegistries.retaliationFor(attacker, 9999.0D);
            helper.assertTrue(ret1 == ret2, "retaliationFor reuses first instance (maxHp not re-applied)");
            helper.assertTrue(Math.abs(ret1.perSecondCap() - 24.0D) < EPS, "retaliation per-second cap = 30% of 80");
            helper.assertTrue(Math.abs(ret1.perWindowCap() - 32.0D) < EPS, "retaliation per-window cap = 40% of 80");

            helper.assertTrue(ChampionEffectRegistries.totalSize() == baseline + 3,
                    "three instances registered (dot+control+retaliation)");

            // clearAll 清该玩家三表 (player 占 dot+control, attacker 占 retaliation)。
            ChampionEffectRegistries.clearAll(player);
            helper.assertTrue(!ChampionEffectRegistries.hasDot(player), "dot cleared for player");
            helper.assertTrue(!ChampionEffectRegistries.hasControl(player), "control cleared for player");
            helper.assertTrue(ChampionEffectRegistries.hasRetaliation(attacker), "attacker retaliation untouched by player clear");

            ChampionEffectRegistries.clearAll(attacker);
            helper.assertTrue(!ChampionEffectRegistries.hasRetaliation(attacker), "attacker retaliation cleared");
            helper.assertTrue(ChampionEffectRegistries.totalSize() == baseline, "all of this test's entries cleared");
        } finally {
            ChampionEffectRegistries.reset();
        }
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void registriesResetClearsAll(GameTestHelper helper) {
        int baseline = ChampionEffectRegistries.totalSize();
        ChampionEffectRegistries.dotFor(UUID.randomUUID());
        ChampionEffectRegistries.controlFor(UUID.randomUUID());
        ChampionEffectRegistries.retaliationFor(UUID.randomUUID(), 80.0D);
        helper.assertTrue(ChampionEffectRegistries.totalSize() == baseline + 3, "three instances before reset");
        ChampionEffectRegistries.reset();
        helper.assertTrue(ChampionEffectRegistries.totalSize() == 0, "reset clears every table");
        helper.succeed();
    }

    // ============================================================
    // per-player DoT 秒窗缓冲: 逐源累加 + 跨秒 flush 经 DotAggregator 衰减 (PlayerDotAccumulator)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void dotAccumulatorSecondWindowFlush(GameTestHelper helper) {
        double maxHp = 1_000.0D; // 15% 合计封顶 = 150。
        PlayerDotAccumulator acc = new PlayerDotAccumulator();
        Object burning = "burning";
        Object frost = "frost";

        // tick 0 首次 shouldFlush 开窗返 false (未到秒边界)。
        helper.assertTrue(!acc.shouldFlush(0L), "first shouldFlush opens window, no flush yet");

        // 本秒逐源记入: 燃烧 100 (分两跳 60+40 同源累加) + 寒霜冻伤 90 = 名义合计 190 > 封顶 150。
        acc.record(burning, 60.0D);
        acc.record(burning, 40.0D);
        acc.record(frost, 90.0D);
        helper.assertTrue(acc.pendingSourceCount() == 2, "two distinct dot sources buffered (same source merged)");

        // tick 19 还没跨秒, 不 flush。
        helper.assertTrue(!acc.shouldFlush(19L), "19 ticks not yet a full second");
        // tick 20 跨秒, flush。
        helper.assertTrue(acc.shouldFlush(20L), "20 ticks = one second, flush due");

        PlayerDotAccumulator.FlushResult r = acc.flush(maxHp, 20L);
        // 名义 190 > 150 封顶: 按贡献比例衰减, 合计精确 = 150。
        helper.assertTrue(Math.abs(r.total() - 150.0D) < EPS, "dot total capped at 15% maxHP = 150");
        double[] per = r.perSource();
        helper.assertTrue(per.length == 2, "two sources in flush result");
        // 燃烧名义 100/190, 寒霜 90/190; 衰减后燃烧 ~ 100*150/190 ≈ 78.947; 末源吸收余数保合计。
        helper.assertTrue(Math.abs(per[0] - (100.0D * 150.0D / 190.0D)) < 1e-3D, "burning scaled by contribution");
        helper.assertTrue(Math.abs((per[0] + per[1]) - 150.0D) < EPS, "per-source sums to capped total");
        // flush 后缓冲清空, 进入下一秒窗。
        helper.assertTrue(acc.pendingSourceCount() == 0, "buffer cleared after flush");

        // 下一秒未超顶: 名义合计 50 < 150 原样下发。
        acc.record(burning, 50.0D);
        helper.assertTrue(acc.shouldFlush(40L), "next second flush due at tick 40");
        PlayerDotAccumulator.FlushResult r2 = acc.flush(maxHp, 40L);
        helper.assertTrue(Math.abs(r2.total() - 50.0D) < EPS, "under-cap dot passes through unscaled");
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void dotAccumulatorEmptyFlush(GameTestHelper helper) {
        PlayerDotAccumulator acc = new PlayerDotAccumulator();
        acc.shouldFlush(0L); // 开窗。
        PlayerDotAccumulator.FlushResult r = acc.flush(1_000.0D, 20L);
        helper.assertTrue(Math.abs(r.total()) < EPS, "empty flush total 0");
        helper.assertTrue(r.perSource().length == 0, "empty flush no per-source");
        helper.succeed();
    }

    // ============================================================
    // 生成策略: 升格概率硬值 + null 拒绝 (ChampionSpawnPolicy.promoteChance)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void spawnPolicyPromoteChanceValues(GameTestHelper helper) {
        // 难度档升格率硬值 (spec 第十章 EASY 低星点缀 / HARD 世界 BOSS 量级; 改值/删表必挂)。
        helper.assertTrue(Math.abs(ChampionSpawnPolicy.promoteChance(Difficulty.EASY) - 0.06D) < EPS,
                "EASY promote chance = 6%");
        helper.assertTrue(Math.abs(ChampionSpawnPolicy.promoteChance(Difficulty.MEDIUM) - 0.10D) < EPS,
                "MEDIUM promote chance = 10%");
        helper.assertTrue(Math.abs(ChampionSpawnPolicy.promoteChance(Difficulty.HARD) - 0.15D) < EPS,
                "HARD promote chance = 15%");

        // null 难度自然抛 IAE (不静默兜 0)。
        boolean rejected = false;
        try {
            ChampionSpawnPolicy.promoteChance(null);
        } catch (IllegalArgumentException expected) {
            rejected = true;
        }
        helper.assertTrue(rejected, "promoteChance(null) rejected with IAE");
        helper.succeed();
    }

    // ============================================================
    // 生成策略: 确定性 rng 下的升格判定 (ChampionSpawnPolicy.shouldPromote)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void spawnPolicyShouldPromoteDeterministic(GameTestHelper helper) {
        // rng < promoteChance 升格; == 边界 (严格 <) 不升格。EASY 阈值 6%。
        helper.assertTrue(ChampionSpawnPolicy.shouldPromote(Difficulty.EASY, new FixedDoubleRandom(0.05D)),
                "rng 0.05 < 6% -> promote");
        helper.assertTrue(!ChampionSpawnPolicy.shouldPromote(Difficulty.EASY, new FixedDoubleRandom(0.06D)),
                "rng == 6% -> no promote (strict <)");
        helper.assertTrue(!ChampionSpawnPolicy.shouldPromote(Difficulty.EASY, new FixedDoubleRandom(0.07D)),
                "rng 0.07 >= 6% -> no promote");

        // HARD 阈值 15%: 0.14 升格, 0.15 边界不升格。
        helper.assertTrue(ChampionSpawnPolicy.shouldPromote(Difficulty.HARD, new FixedDoubleRandom(0.14D)),
                "rng 0.14 < 15% -> promote on HARD");
        helper.assertTrue(!ChampionSpawnPolicy.shouldPromote(Difficulty.HARD, new FixedDoubleRandom(0.15D)),
                "rng == 15% -> no promote on HARD");

        // 难度敏感: 同一 rng 0.12 在 HARD (12%<15%) 升格, 在 EASY (12%>=6%) 不升格 (判定确用难度阈值)。
        helper.assertTrue(ChampionSpawnPolicy.shouldPromote(Difficulty.HARD, new FixedDoubleRandom(0.12D)),
                "rng 0.12 promotes on HARD");
        helper.assertTrue(!ChampionSpawnPolicy.shouldPromote(Difficulty.EASY, new FixedDoubleRandom(0.12D)),
                "rng 0.12 does not promote on EASY (per-difficulty threshold)");

        // null rng 先于难度被拒 (rng 校验在前)。
        boolean nullRng = false;
        try {
            ChampionSpawnPolicy.shouldPromote(Difficulty.EASY, null);
        } catch (IllegalArgumentException expected) {
            nullRng = true;
        }
        helper.assertTrue(nullRng, "shouldPromote null rng rejected with IAE");

        // null 难度经 promoteChance 抛 IAE。
        boolean nullDiff = false;
        try {
            ChampionSpawnPolicy.shouldPromote(null, new FixedDoubleRandom(0.01D));
        } catch (IllegalArgumentException expected) {
            nullDiff = true;
        }
        helper.assertTrue(nullDiff, "shouldPromote null difficulty rejected with IAE");
        helper.succeed();
    }

    // ============================================================
    // 装配接缝: 升格实现绑定/解绑状态机 + 短路守卫 (ChampionSpawnSeam)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void spawnSeamStateMachine(GameTestHelper helper) {
        // ChampionSystem 只在 mod 构造期绑一次真实升格实现, 进程内没有第二次绑定的时机: 这里解绑后不放回,
        // 排在本批之后的所有用例里压力刷出的怪都不再升格。ChampionPromoter 无状态, 重建一个等价于原实例。
        boolean wasBound = ChampionSpawnSeam.isBound();
        try {
            ChampionSpawnSeam.unbind(); // 清任何前序静态污染。
            helper.assertTrue(!ChampionSpawnSeam.isBound(), "seam unbound before any bind");

            // bind(null) 拒绝且不污染为已接态。
            boolean rejected = false;
            try {
                ChampionSpawnSeam.bind(null);
            } catch (IllegalArgumentException expected) {
                rejected = true;
            }
            helper.assertTrue(rejected, "bind(null) rejected with IAE");
            helper.assertTrue(!ChampionSpawnSeam.isBound(), "rejected null bind leaves seam unbound");

            Difficulty[] seenDifficulty = new Difficulty[1];
            Mob[] seenMob = new Mob[1];
            ChampionSpawnSeam.Promoter recorder = (mob, difficulty) -> {
                seenMob[0] = mob;
                seenDifficulty[0] = difficulty;
            };
            ChampionSpawnSeam.bind(recorder);
            helper.assertTrue(ChampionSpawnSeam.isBound(), "isBound true after bind");

            Mob pig = EntityType.PIG.create(helper.getLevel());
            helper.assertTrue(pig != null, "vanilla pig constructed as promote target");

            // 接线后 promote 把 mob + 难度透传给注入实现。
            ChampionSpawnSeam.promote(pig, Difficulty.HARD);
            helper.assertTrue(seenMob[0] == pig, "bound promoter received the mob");
            helper.assertTrue(seenDifficulty[0] == Difficulty.HARD, "bound promoter received difficulty HARD");

            // mob == null: 已接线但 mob 缺失 -> 短路, promoter 不得被调 (防 null 灌进实现)。
            seenMob[0] = null;
            seenDifficulty[0] = null;
            ChampionSpawnSeam.promote(null, Difficulty.EASY);
            helper.assertTrue(seenDifficulty[0] == null, "null mob short-circuits before promoter");

            // unbind 清引用 -> 未接线 promote 短路不抛且 promoter 不再触发 (防跨存档脏引用)。
            ChampionSpawnSeam.unbind();
            helper.assertTrue(!ChampionSpawnSeam.isBound(), "isBound false after unbind");
            seenDifficulty[0] = null;
            ChampionSpawnSeam.promote(pig, Difficulty.HARD);
            helper.assertTrue(seenDifficulty[0] == null, "unbound promote short-circuits, promoter not invoked");
        } finally {
            ChampionSpawnSeam.unbind();
            if (wasBound) {
                ChampionSpawnSeam.bind(new ChampionPromoter());
            }
        }
        helper.succeed();
    }

    // ============================================================
    // 品质配色: 5 档 displayColor 硬值 + 两两互异 (AffixQuality.displayColor, spec 9A.7)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void affixQualityDisplayColors(GameTestHelper helper) {
        // 5 档品质配色 RGB 硬值 (普通=灰白 / 中级=绿 / 高级=蓝 / 超凡=紫 / 闪耀=金; 改色/删色必挂)。
        helper.assertTrue(AffixQuality.COMMON.displayColor() == 0xC8C8C8, "COMMON = grey-white 0xC8C8C8");
        helper.assertTrue(AffixQuality.UNCOMMON.displayColor() == 0x55C040, "UNCOMMON = green 0x55C040");
        helper.assertTrue(AffixQuality.RARE.displayColor() == 0x3070E0, "RARE = blue 0x3070E0");
        helper.assertTrue(AffixQuality.EPIC.displayColor() == 0x9B30E0, "EPIC = purple 0x9B30E0");
        helper.assertTrue(AffixQuality.LEGENDARY.displayColor() == 0xE0B020, "LEGENDARY = gold 0xE0B020");

        // 5 色两两互异 (品质梯度可视区分, 防两档撞色)。
        int[] colors = {
                AffixQuality.COMMON.displayColor(),
                AffixQuality.UNCOMMON.displayColor(),
                AffixQuality.RARE.displayColor(),
                AffixQuality.EPIC.displayColor(),
                AffixQuality.LEGENDARY.displayColor()
        };
        for (int i = 0; i < colors.length; i++) {
            for (int j = i + 1; j < colors.length; j++) {
                helper.assertTrue(colors[i] != colors[j],
                        "quality colors distinct at " + i + "/" + j);
            }
        }
        helper.succeed();
    }

    /** server-lifecycle-statics-04: 停服清理仅清每存档静态账本, 保留 ChampionSpawnSeam 进程级绑定。 */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = "champion_lifecycle_statics")
    public static void onServerStoppingPreservesChampionSpawnSeamBinding(GameTestHelper helper) {
        boolean wasBound = ChampionSpawnSeam.isBound();
        try {
            if (!wasBound) {
                ChampionSpawnSeam.bind(new ChampionPromoter());
            }
            new ChampionSystem().onServerStopping(
                    new net.minecraftforge.event.server.ServerStoppingEvent(helper.getLevel().getServer()));
            helper.assertTrue(ChampionSpawnSeam.isBound(),
                    "onServerStopping 后 ChampionSpawnSeam.isBound() 必须仍为 true");
        } finally {
            if (wasBound) {
                if (!ChampionSpawnSeam.isBound()) {
                    ChampionSpawnSeam.bind(new ChampionPromoter());
                }
            } else {
                ChampionSpawnSeam.unbind();
            }
        }
        helper.succeed();
    }
}
