package com.miningdim.reset;

import com.miningdim.core.Difficulty;
import com.miningdim.core.IMiningConfig;
import com.miningdim.core.IResetService;
import com.miningdim.core.InstanceState;
import com.miningdim.core.MiningConstants;
import com.miningdim.core.MiningServices;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.lang.reflect.Proxy;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * C-73 (S5-003) 回归锁: {@link AutoResetScheduler} 的首次检查必须真的进到每个难度的到期判定。
 *
 * 原缺陷是 lastCheckTick 以 Long.MIN_VALUE 作哨兵却直接参与 {@code now - lastCheckTick} 相减:
 * 任何非负 gameTime 相减都按补码回绕成大负数, 恒 &lt; 检查周期, 于是 tickDifficulty 一次都执行不到,
 * 三个难度的到期、预警、自动撤离与刷新整体静默失效。
 *
 * 两条用例都<b>驱动真实的 {@code AutoResetScheduler.tick()}</b> 而不是去测某个纯函数 —— 独立复核明确
 * 指出过同根因的 trap 侧红队用例只喂纯函数、从不驱动外层入口, 属结构性假绿, 本文件不重蹈。
 *
 * 全部改动都在一次方法调用内完成并在 finally 里还原 (门面配置、AutoResetData 基准), 中间不跨 tick,
 * 故运行服上那个真实的调度器既看不到临时配置也看不到临时基准, 不会被诱发一次真实重置。
 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class AutoResetFirstTickGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "auto_reset_first_tick";

    /** 与 AutoResetScheduler.TICKS_PER_HOUR 同值, 此处独立写死: 期望值不得与被测实现同源。 */
    private static final long TICKS_PER_HOUR = 3600L * 20L;
    /** 与 AutoResetScheduler.ANCHOR_STAGGER_TICKS 同值 (5 分钟), 同样独立写死。 */
    private static final long ANCHOR_STAGGER_TICKS = 5L * 60L * 20L;

    // ============================================================
    // 用例一: 构造后的第一次 tick 必须为每个难度各跑一次到期判定, 且同一游戏时刻的第二次 tick 仍被降频门挡住。
    // 把 checkIntervalElapsed 的哨兵判去掉 (退回 now - lastCheckTick < CHECK_INTERVAL_TICKS), 首次 tick 直接
    // 早退, 三个难度的 autoResetHours 一次都读不到, 本用例必挂。
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void firstTickChecksEveryDifficultyDespiteNeverCheckedSentinel(GameTestHelper helper) {
        ServerLevel miningLevel = requireMiningLevel(helper);
        MinecraftServer server = miningLevel.getServer();
        AutoResetData data = AutoResetData.get(miningLevel);

        Map<Difficulty, AtomicInteger> hoursReads = new EnumMap<>(Difficulty.class);
        for (Difficulty d : Difficulty.values()) {
            hoursReads.put(d, new AtomicInteger(0));
        }
        RecordingResetService resetService = new RecordingResetService();

        // 本用例的 hours=0 让积压分支不可达, 但存档里若还留着 NEVER, 构造函数仍会写一次开服基准。
        // 一律先存后还, 让"临时状态绝不外泄"这条对两条用例同样成立。
        Map<Difficulty, Long> savedAnchors = saveAnchors(data);
        IMiningConfig realConfig = MiningServices.config();
        try {
            // 三档一律回 0 小时 = 该难度关闭: 到期判定照跑, 但绝不会真的 arm 出一次重置。
            MiningServices.registerConfig(countingDisabledConfig(realConfig, hoursReads));

            AutoResetScheduler scheduler = new AutoResetScheduler(server, miningLevel, resetService);
            // 构造函数自己也会读 autoResetHours (积压重锚判据), 故断言取构造之后的增量。
            Map<Difficulty, Integer> afterConstruction = snapshot(hoursReads);

            scheduler.tick();
            for (Difficulty d : Difficulty.values()) {
                int delta = hoursReads.get(d).get() - afterConstruction.get(d);
                helper.assertTrue(delta == 1,
                        "first tick must reach maybeArm for " + d.configName() + " exactly once (the sentinel"
                                + " lastCheckTick must not be fed into a subtraction); observed " + delta
                                + " autoResetHours read(s)");
            }
            helper.assertTrue(resetService.resets.get() == 0,
                    "autoResetHours=0 disables that difficulty; no reset may be requested, observed "
                            + resetService.resets.get());
            helper.assertTrue(resetService.evacuations.get() == 0,
                    "no evacuation may happen while every difficulty is disabled, observed "
                            + resetService.evacuations.get());

            // 同一 gameTime 的第二次 tick: 降频门必须仍然生效 (修复不得退化成"把降频判据删掉")。
            Map<Difficulty, Integer> afterFirstTick = snapshot(hoursReads);
            scheduler.tick();
            for (Difficulty d : Difficulty.values()) {
                int delta = hoursReads.get(d).get() - afterFirstTick.get(d);
                helper.assertTrue(delta == 0,
                        "a second tick within the same game time must stay throttled for " + d.configName()
                                + " (CHECK_INTERVAL_TICKS=20), observed " + delta + " extra read(s)");
            }
        } finally {
            restoreAnchors(data, savedAnchors);
            MiningServices.registerConfig(realConfig);
        }
        helper.succeed();
    }

    // ============================================================
    // 用例二: 老档基准重锚。三个难度共用一个早已陈旧的 lastReset 时, 构造后必须被错峰重锚成依次到期,
    // 而不是在同一个检查周期里一起判到期、三个区同时撤人同时重置。
    // 把构造函数里的积压重锚分支删掉, 三个 due 全部落在 now 之前且完全重合, 本用例必挂。
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void staleAnchorsAreRestaggeredInsteadOfExpiringTogether(GameTestHelper helper) {
        ServerLevel miningLevel = requireMiningLevel(helper);
        MinecraftServer server = miningLevel.getServer();
        AutoResetData data = AutoResetData.get(miningLevel);

        Map<Difficulty, Long> savedAnchors = saveAnchors(data);
        IMiningConfig realConfig = MiningServices.config();
        try {
            MiningServices.registerConfig(fixedHoursConfig(realConfig, 1));

            long now = miningLevel.getGameTime();
            // 复刻老档: 调度器停摆期间基准一直停在很久以前的同一点上, 三档积压量完全相同。
            long staleAnchor = now - 10L * TICKS_PER_HOUR;
            if (staleAnchor == AutoResetData.NEVER) {
                // gameTime 恰为 719999 时算出的基准会等于 -1 哨兵, 构造函数改走首次开服分支导致伪失败。
                staleAnchor -= 1L;
            }
            for (Difficulty d : Difficulty.values()) {
                data.setLastReset(d, staleAnchor);
            }

            new AutoResetScheduler(server, miningLevel, new RecordingResetService());

            long previousDue = now;
            Difficulty[] order = Difficulty.values();
            for (int i = 0; i < order.length; i++) {
                Difficulty d = order[i];
                long due = data.lastReset(d) + TICKS_PER_HOUR;
                long expectedDue = now + (i + 1L) * ANCHOR_STAGGER_TICKS;
                helper.assertTrue(due == expectedDue,
                        "backlogged " + d.configName() + " must be re-anchored to come due at "
                                + expectedDue + " (now + " + ((i + 1L) * ANCHOR_STAGGER_TICKS)
                                + "), got " + due);
                helper.assertTrue(due - previousDue >= ANCHOR_STAGGER_TICKS,
                        "consecutive due times must stay at least " + ANCHOR_STAGGER_TICKS
                                + " ticks apart so the regions are evacuated one after another; "
                                + d.configName() + " due=" + due + " previous=" + previousDue);
                previousDue = due;
            }
        } finally {
            restoreAnchors(data, savedAnchors);
            MiningServices.registerConfig(realConfig);
        }
        helper.succeed();
    }

    // ============================================================
    // 测试替身
    // ============================================================

    /** 记录被请求过几次重置/撤离; 不做任何真实世界改动。 */
    private static final class RecordingResetService implements IResetService {
        private final AtomicInteger resets = new AtomicInteger(0);
        private final AtomicInteger evacuations = new AtomicInteger(0);

        @Override
        public CompletableFuture<Void> reset(long instanceId, ResetMode mode) {
            resets.incrementAndGet();
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void evacuate(InstanceState instance, MinecraftServer server) {
            evacuations.incrementAndGet();
        }
    }

    /**
     * 门面配置代理: 只拦 autoResetHours (计数并回 0 = 该难度关闭), 其余全部委派真实配置。
     * 走 MiningServices.registerConfig 而非改 ForgeConfigSpec —— 后者会被 NightConfig 自动保存刷进
     * world/serverconfig 的 toml, 污染后续所有运行 (MiningEntryFeeGameTests 已记录过这个坑)。
     */
    private static IMiningConfig countingDisabledConfig(IMiningConfig delegate, Map<Difficulty, AtomicInteger> reads) {
        return (IMiningConfig) Proxy.newProxyInstance(
                IMiningConfig.class.getClassLoader(),
                new Class<?>[] { IMiningConfig.class },
                (unusedProxy, method, args) -> {
                    if ("autoResetHours".equals(method.getName()) && args != null && args.length == 1) {
                        reads.get((Difficulty) args[0]).incrementAndGet();
                        return 0;
                    }
                    return method.invoke(delegate, args);
                });
    }

    /** 门面配置代理: autoResetHours 三档统一回 hours, 其余委派真实配置。 */
    private static IMiningConfig fixedHoursConfig(IMiningConfig delegate, int hours) {
        return (IMiningConfig) Proxy.newProxyInstance(
                IMiningConfig.class.getClassLoader(),
                new Class<?>[] { IMiningConfig.class },
                (unusedProxy, method, args) -> {
                    if ("autoResetHours".equals(method.getName()) && args != null && args.length == 1) {
                        return hours;
                    }
                    return method.invoke(delegate, args);
                });
    }

    private static Map<Difficulty, Long> saveAnchors(AutoResetData data) {
        Map<Difficulty, Long> saved = new EnumMap<>(Difficulty.class);
        for (Difficulty d : Difficulty.values()) {
            saved.put(d, data.lastReset(d));
        }
        return saved;
    }

    private static void restoreAnchors(AutoResetData data, Map<Difficulty, Long> saved) {
        for (Difficulty d : Difficulty.values()) {
            data.setLastReset(d, saved.get(d));
        }
    }

    private static Map<Difficulty, Integer> snapshot(Map<Difficulty, AtomicInteger> counters) {
        Map<Difficulty, Integer> copy = new EnumMap<>(Difficulty.class);
        for (Map.Entry<Difficulty, AtomicInteger> entry : counters.entrySet()) {
            copy.put(entry.getKey(), entry.getValue().get());
        }
        return copy;
    }

    /** 矿山维度未加载直接 helper.fail 报出来, 不静默跳过。 */
    private static ServerLevel requireMiningLevel(GameTestHelper helper) {
        ServerLevel miningLevel = helper.getLevel().getServer().getLevel(MiningConstants.MINING_LEVEL);
        if (miningLevel == null) {
            helper.fail("mining dimension " + MiningConstants.MINING_LEVEL.location() + " is not loaded");
        }
        return miningLevel;
    }
}
