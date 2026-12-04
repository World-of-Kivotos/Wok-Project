package com.miningdim.pressure;

import com.miningdim.core.Difficulty;
import com.miningdim.core.GenState;
import com.miningdim.core.IInstanceManager;
import com.miningdim.core.IMiningConfig;
import com.miningdim.core.IMiningNetwork;
import com.miningdim.core.InstanceState;
import com.miningdim.core.MiningAbuseSeam;
import com.miningdim.core.MobInstanceTag;
import com.miningdim.core.RegionBox;
import com.miningdim.testutil.MockGameTestPlayers;
import com.miningdim.trap.DynamicTrapEngine;
import com.miningdim.trap.TrapParams;
import com.miningdim.trap.TrapSystem;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Mob;
import net.minecraftforge.eventbus.api.BusBuilder;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * 动态压力子系统 GameTest。聚焦 Major 缺陷四 (耐压 danger 时间项接线) 的回归断言:
 *  - {@link DangerJobFactor#factorFor} 的接线/降级/钳制不变量 (未接线=1.0, provider 生效, 钳 (0,1]);
 *  - {@link Danger#evaluate} 的 tWin 累积/衰减随时间项系数缩放 (系数 < 1 累积/衰减更慢)。
 *
 * 断言具体业务数额 (删被测核心逻辑测试必挂, 禁 is-not-null 弱校验): 累积量 = round(TWIN_ACCRUE_PER_EVAL * factor),
 * 系数 0.6 时单次累积 12 (= round(20*0.6)), 系数 1.0 时累积 20 —— 若移除 evaluate 的系数缩放, 两者必相等, 测试挂。
 *
 * 纯逻辑断言: Danger / PlayerMiningData 可在内存直接构造; config 用本测试的最小 spec 默认值替身 (未触达方法抛
 * UnsupportedOperationException, 异常痛纪律: 本测试不该读到的配置项一旦被读即编程错)。涉及 ServerPlayer 的 seam
 * 用 MockGameTestPlayers.makeMockServerPlayerWithChannel(helper) 取真实 ServerPlayer。template = "empty"。
 */
@GameTestHolder(com.miningdim.core.MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class PressureGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "pressure";

    // ============================================================
    // DangerJobFactor seam: 未接线降级 / provider 生效 / 钳制 (Major 缺陷四)
    // ============================================================

    @GameTest(templateNamespace = com.miningdim.core.MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void dangerJobFactorUnboundDefaultsToOne(GameTestHelper helper) {
        DangerJobFactor.unbind();
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        helper.assertTrue(DangerJobFactor.factorFor(player) == 1.0f,
                "unbound DangerJobFactor must default to 1.0 (no scaling)");
        helper.succeed();
    }

    @GameTest(templateNamespace = com.miningdim.core.MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void dangerJobFactorReflectsBoundProvider(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        try {
            DangerJobFactor.bind(p -> 0.6f);
            helper.assertTrue(DangerJobFactor.factorFor(player) == 0.6f,
                    "bound provider value (0.6) must be returned verbatim within (0,1]");

            // 钳制: provider 漂移到 >1 截到 1.0 (耐压本意减压不加压)。
            DangerJobFactor.bind(p -> 1.5f);
            helper.assertTrue(DangerJobFactor.factorFor(player) == 1.0f,
                    "provider value > 1 must clamp to 1.0");

            // 钳制: provider 漂移到 <=0 不钳 0 (不实质免疫压力系统), 返回最小正值。
            DangerJobFactor.bind(p -> 0.0f);
            helper.assertTrue(DangerJobFactor.factorFor(player) > 0.0f,
                    "provider value <= 0 must not clamp to 0 (never fully immune to pressure)");
        } finally {
            DangerJobFactor.unbind();
        }
        helper.succeed();
    }

    // ============================================================
    // Danger.evaluate: tWin 累积/衰减随时间项系数缩放 (Major 缺陷四)
    // ============================================================

    @GameTest(templateNamespace = com.miningdim.core.MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void evaluateAccrueScalesWithJobFactor(GameTestHelper helper) {
        IMiningConfig config = new DangerTestConfig();
        Danger danger = new Danger();

        // 系数 1.0: 在区作业单次评估累积 TWIN_ACCRUE_PER_EVAL (= 20)。
        PlayerMiningData full = new PlayerMiningData(1L, 0L);
        danger.evaluate(full, Difficulty.EASY, true, 0.0f, 1.0f, 100L, config);
        helper.assertTrue(full.tWin() == 20,
                "factor 1.0 must accrue full TWIN_ACCRUE_PER_EVAL=20, got " + full.tWin());

        // 系数 0.6 (满级矿工耐压封底): 单次累积 round(20*0.6)=12, 严格少于满累积 (耐压减压生效)。
        PlayerMiningData resisted = new PlayerMiningData(1L, 0L);
        danger.evaluate(resisted, Difficulty.EASY, true, 0.0f, 0.6f, 100L, config);
        helper.assertTrue(resisted.tWin() == 12,
                "factor 0.6 must accrue round(20*0.6)=12, got " + resisted.tWin());
        helper.assertTrue(resisted.tWin() < full.tWin(),
                "resisted accrual must be strictly less than full accrual (pressure resistance must reduce buildup)");

        helper.succeed();
    }

    @GameTest(templateNamespace = com.miningdim.core.MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void evaluateDecayScalesWithJobFactor(GameTestHelper helper) {
        IMiningConfig config = new DangerTestConfig();
        Danger danger = new Danger();

        // 离区衰减: decayTicks 在默认 decayPerEval=0.2 下为基准 8 tick。系数 1.0 衰减 8, 系数 0.6 衰减 round(8*0.6)=5。
        PlayerMiningData full = new PlayerMiningData(1L, 0L);
        full.setTWin(100);
        danger.evaluate(full, Difficulty.EASY, false, 0.0f, 1.0f, 100L, config);
        helper.assertTrue(full.tWin() == 92,
                "factor 1.0 off-region must decay base 8 (100->92), got " + full.tWin());

        PlayerMiningData resisted = new PlayerMiningData(1L, 0L);
        resisted.setTWin(100);
        danger.evaluate(resisted, Difficulty.EASY, false, 0.0f, 0.6f, 100L, config);
        helper.assertTrue(resisted.tWin() == 95,
                "factor 0.6 off-region must decay round(8*0.6)=5 (100->95), got " + resisted.tWin());

        helper.succeed();
    }

    // ============================================================
    // C3: PressureSystem.register 注入 DangerSource -> 复活动态陷阱
    // 回归锚点: 注入前 DynamicTrapEngine.dangerSource 恒 (p,i)->0f, danger 恒 0, 三类动态陷阱永不触发;
    // 注入后陷阱引擎经注入源读到真实 danger。把玩家压力态推到 HARD 区满 danger (>= 岩浆阈值 0.70, 最高门),
    // 断言 TrapSystem 注入源对该玩家返回值 = 该 danger (> 0 且 >= LAVA 阈值), 证明岩浆/坍塌/苦力怕三门都会过。
    // 删 PressureSystem.register 末尾的 setDangerSource 注入 -> 引擎保留 0f stub -> injectedDangerOf 恒 0 -> 本测试必挂。
    // ============================================================

    @GameTest(templateNamespace = com.miningdim.core.MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void registerInjectsDangerSourceRevivingDynamicTraps(GameTestHelper helper) {
        // 用全新 TrapSystem + PressureSystem 走真实 register 接线 (而非手搓 lambda), 测的是 register 这一行注入。
        // 事件订阅挂一条临时丢弃总线 (不污染运行服真实 forge 总线; 本测试只读注入源, 不依赖 tick)。
        IEventBus throwaway = BusBuilder.builder().build();
        TrapSystem originalTrap = TrapSystem.get();
        try {
            TrapSystem trap = new TrapSystem();
            trap.register(throwaway, throwaway); // 设 TrapSystem.instance = trap, dangerSource 仍是 0f stub
            ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);

            // 注入前: 引擎仍是恒 0f stub (此处经新 trap 直接验证 stub 起点)。
            helper.assertTrue(trap.injectedDangerOf(player, 1L) == 0.0f,
                    "before PressureSystem injection the trap engine reads the 0f stub (dynamic traps idle)");

            PressureSystem pressure = new PressureSystem();
            pressure.register(throwaway, throwaway); // register 末尾 setDangerSource: 接 mobPressure.danger()

            // F035 重配后 zone 常量不再让 Hard 出场即顶格 (zone(HARD)=0.50, 留满时间项 0.50 的余量),
            // 本测试要断的是"注入源接线"而不是"出场即满"。先验证正向断言: 出生 (tWin 仍低) 时 danger
            // 严格低于岩浆阈值; 再在同一压力态上持续爬坡, 证明时间项接线仍能把 danger 推过阈值。
            IMiningConfig config = new DangerTestConfig();
            long instanceId = 1L;
            PlayerMiningData data = pressure.mobPressure().danger().onEnter(player.getUUID(), instanceId, 0L);
            long tick = 100L;
            float danger = pressure.mobPressure().danger()
                    .evaluate(data, Difficulty.HARD, true, 0.0f, 1.0f, tick, config);
            helper.assertTrue(danger < TrapParams.DANGER_THRESH_LAVA,
                    "F035: HARD-zone danger on spawn (tWin still low) must NOT reach the lava gate; got " + danger);

            // 爬坡: tWin 每次 evaluate 累积 TWIN_ACCRUE_PER_EVAL (=20), timeSoftCap=60s=1200 tick 下
            // tWin~=620 (danger~=0.50+0.5*0.40=0.70) 即可越过岩浆阈值; 循环 200 次 (tWin 累积到 4000,
            // timeTerm=1-exp(-4000/1200)≈0.964, danger≈0.50+0.48=0.98) 留足冗余, 越线即提前退出。
            for (int i = 0; i < 200 && danger < TrapParams.DANGER_THRESH_LAVA; i++) {
                tick += 20L;
                danger = pressure.mobPressure().danger()
                        .evaluate(data, Difficulty.HARD, true, 0.0f, 1.0f, tick, config);
            }
            helper.assertTrue(danger >= TrapParams.DANGER_THRESH_LAVA,
                    "HARD-zone danger after sustained active mining must still reach the highest (lava) gate; got " + danger);

            // 注入后: 陷阱引擎门控所读的同一注入源对该玩家返回真实 danger (> 0 且 >= 岩浆阈值)。
            float injected = trap.injectedDangerOf(player, instanceId);
            helper.assertTrue(injected == danger,
                    "injected DangerSource must return the player's live danger (" + danger + "), got " + injected);
            helper.assertTrue(injected > 0.0f,
                    "injected danger must be > 0 (regression guard: not the 0f stub)");
            helper.assertTrue(injected >= TrapParams.DANGER_THRESH_LAVA,
                    "injected danger clears the lava danger-threshold (danger-gate side; 节流闸另由 trapCooldownAllowsFirstTriggerNoOverflow 验)");

            // 无压力态玩家 (未进矿洞 / 已离开): 注入源回退 0f, 与 stub 退化语义一致 (不臆造 danger)。
            ServerPlayer noData = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
            helper.assertTrue(trap.injectedDangerOf(noData, instanceId) == 0.0f,
                    "player with no pressure state reads 0f (graceful degrade, not fabricated danger)");
        } finally {
            // 还原运行服的真实 TrapSystem 单例 (本测试 register 期把 instance 改成了临时 trap)。
            originalTrap.register(throwaway, throwaway);
        }
        helper.succeed();
    }

    // ============================================================
    // 红队回归: 动态陷阱节流冷却判据不得 now - Long.MIN_VALUE 溢出致首次永不放行 (注入 danger 复活陷阱后此溢出
    // 使三类动态陷阱永久死锁; 用 cooldownAllows 的哨兵判修复)。
    // ============================================================

    @GameTest(templateNamespace = com.miningdim.core.MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void trapCooldownAllowsFirstTriggerNoOverflow(GameTestHelper helper) {
        // 哨兵 Long.MIN_VALUE = "从未触发" 必放行: 若写 now - Long.MIN_VALUE 会整数溢出成大负数, 恒 < 冷却 -> 首次 false -> 陷阱永久死锁。
        helper.assertTrue(DynamicTrapEngine.cooldownAllows(Long.MIN_VALUE, 24000L, 300L),
                "sentinel (never triggered) first call must pass at gameTime 24000 (no overflow)");
        helper.assertTrue(DynamicTrapEngine.cooldownAllows(Long.MIN_VALUE, 0L, 300L),
                "sentinel passes even at gameTime 0");
        helper.assertTrue(DynamicTrapEngine.cooldownAllows(Long.MIN_VALUE, 100_000_000L, 300L),
                "sentinel passes at large gameTime (no overflow)");
        // 已触发后冷却语义保持: 冷却未到不放行, 冷却到放行。
        helper.assertFalse(DynamicTrapEngine.cooldownAllows(24000L, 24000L + 299L, 300L),
                "within cooldown (299 < 300) must NOT pass");
        helper.assertTrue(DynamicTrapEngine.cooldownAllows(24000L, 24000L + 300L, 300L),
                "at cooldown boundary (300 >= 300) must pass");
        helper.succeed();
    }

    // ============================================================
    // 身后刷怪冷却: 从未刷过身后怪的玩家首次必放行 (9.7)
    //
    // 断的是 spawnWave 真正调用的那个判据本体 (InstanceSpawnState.behindAllows) 与它自己的冷却表, 不是
    // 旁边另写一份的纯函数 —— 调用方已无自己的减法, 判据与状态是同一处, 故不会重演"内层锁死外层门无人看"。
    // ============================================================

    /**
     * 冷却表里没有该玩家条目时哨兵为 Long.MIN_VALUE, 若判据写成 now - last < 冷却 会整数溢出成大负数,
     * 首次身后刷永远被跳过, 时间戳也就永远写不进表 -> 身后刷怪永久死锁, 苦力怕 (必走身后约束) 零产出。
     * 删掉 behindAllows 的 {@code last == Long.MIN_VALUE} 哨兵判等, 本条三个 gameTime 全挂。
     */
    @GameTest(templateNamespace = com.miningdim.core.MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void behindSpawnFirstAttemptNotBlockedByCooldown(GameTestHelper helper) {
        MobPressureSystem.InstanceSpawnState state = new MobPressureSystem.InstanceSpawnState();
        UUID player = UUID.randomUUID();

        helper.assertTrue(state.behindAllows(player, 0L),
                "从未刷过身后怪的玩家在 gameTime 0 必须放行");
        helper.assertTrue(state.behindAllows(player, 24_000L),
                "从未刷过身后怪的玩家在 gameTime 24000 必须放行 (哨兵不得参与减法)");
        helper.assertTrue(state.behindAllows(player, 100_000_000L),
                "从未刷过身后怪的玩家在大 gameTime 仍须放行 (now - Long.MIN_VALUE 溢出面)");

        helper.succeed();
    }

    /**
     * 首次放行不得把冷却本身放掉: 落地记账后 99 tick 内必须挡, 满 100 tick 放行; 且冷却按玩家分账,
     * 同实例另一名玩家不受牵连。删掉 recordBehind 的记账或把冷却判据改成恒真, 本条挂。
     */
    @GameTest(templateNamespace = com.miningdim.core.MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void behindSpawnCooldownHoldsPerPlayerAfterSpawn(GameTestHelper helper) {
        MobPressureSystem.InstanceSpawnState state = new MobPressureSystem.InstanceSpawnState();
        UUID spawned = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        long now = 24_000L;

        state.recordBehind(spawned, now);
        helper.assertFalse(state.behindAllows(spawned, now),
                "同 tick 再刷身后怪必须被冷却挡住");
        helper.assertFalse(state.behindAllows(spawned, now + 99L),
                "冷却未满 (99 < 100) 必须挡住");
        helper.assertTrue(state.behindAllows(spawned, now + 100L),
                "冷却边界 (100 >= 100) 必须放行");
        helper.assertTrue(state.behindAllows(other, now),
                "冷却按玩家分账: 另一名玩家的首次身后刷不受牵连");

        helper.succeed();
    }

    // ============================================================
    // mine-instance-05: 刷怪节拍按玩家 UUID 独立调度, 离区清理不泄漏
    // ============================================================

    @GameTest(templateNamespace = com.miningdim.core.MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void spawnScheduleIsIndependentPerPlayerAndClearedOnLeave(GameTestHelper helper) {
        MobPressureSystem.InstanceSpawnState state = new MobPressureSystem.InstanceSpawnState();
        UUID p1 = UUID.randomUUID();
        UUID p2 = UUID.randomUUID();
        long now = 24_000L;

        helper.assertTrue(state.spawnAllows(p1, 0L) && state.spawnAllows(p1, now),
                "从未刷怪的玩家首次必须放行 (哨兵 Long.MIN_VALUE 不溢出)");
        state.scheduleNextSpawn(p1, now + 280L);
        helper.assertFalse(state.spawnAllows(p1, now + 279L),
                "p1 冷却未满 (279 < 280) 必须挡住");
        helper.assertTrue(state.spawnAllows(p1, now + 280L),
                "p1 冷却边界 (280 >= 280) 必须放行");
        helper.assertTrue(state.spawnAllows(p2, now),
                "同实例另一名玩家 p2 不得被 p1 的刷怪节拍挡住");

        state.clearNextSpawn(p1);
        helper.assertTrue(state.nextSpawnTickOf(p1) == Long.MIN_VALUE && state.spawnAllows(p1, now),
                "离区清理后 p1 节拍条目必须移除");
        helper.succeed();
    }

    @GameTest(templateNamespace = com.miningdim.core.MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void tickPlayerSchedulesTwoPlayersIndependentlyInSharedInstance(GameTestHelper helper) {
        MobPressureSystem worker = new MobPressureSystem();
        ServerLevel level = helper.getLevel();
        BlockPos origin = helper.absolutePos(new BlockPos(0, 1, 0));
        long instanceId = 905_001L;
        InstanceState inst = new InstanceState(instanceId, 1L, Difficulty.MEDIUM,
                new RegionBox(origin.getX() - 32, origin.getY() - 8, origin.getZ() - 32, 64, 32, 64),
                null, true, 0L, GenState.READY);
        inst.setActive(true);
        boolean[] inside = {true};
        IInstanceManager mgr = new SingleInstanceManager(inst, inside);
        IMiningConfig config = new SpawnTestConfig();
        IMiningNetwork network = new NoopNetwork();

        ServerPlayer p1 = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        ServerPlayer p2 = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        try {
            p1.moveTo(origin.getX() + 0.5, origin.getY(), origin.getZ() + 0.5);
            p2.moveTo(origin.getX() + 4.5, origin.getY(), origin.getZ() + 0.5);

            // 初始化压力态并跳过 200t 出生冻结, 使两人在同一 now=5000 处于同相位、同 LIGHT 档。
            long now = 5_000L;
            PlayerMiningData d1 = worker.danger().onEnter(p1.getUUID(), instanceId, now - 40L);
            d1.setSpawnFreezeUntil(now - 1L);
            PlayerMiningData d2 = worker.danger().onEnter(p2.getUUID(), instanceId, now - 40L);
            d2.setSpawnFreezeUntil(now - 1L);

            worker.tickPlayer(p1, level, mgr, config, network, now, 20);
            worker.tickPlayer(p2, level, mgr, config, network, now, 20);

            MobPressureSystem.InstanceSpawnState ss = worker.spawnStateForTest(instanceId);
            helper.assertTrue(ss != null, "刷怪调度态必须已创建");
            long expectedNext = now + SpawnTier.LIGHT.spawnIntervalTicks();
            helper.assertTrue(ss.nextSpawnTickOf(p1.getUUID()) == expectedNext,
                    "p1 必须在 now=" + now + " 推进到 " + expectedNext + ", 实得 " + ss.nextSpawnTickOf(p1.getUUID()));
            helper.assertTrue(ss.nextSpawnTickOf(p2.getUUID()) == expectedNext,
                    "同实例同相位 p2 不得被 p1 抢光节拍, 期望 " + expectedNext + ", 实得 " + ss.nextSpawnTickOf(p2.getUUID()));

            // p1 走出 region 时只清 p1 的节拍条目, p2 保持不变。
            inside[0] = false;
            worker.tickPlayer(p1, level, mgr, config, network, now + 20L, 20);
            helper.assertTrue(ss.nextSpawnTickOf(p1.getUUID()) == Long.MIN_VALUE,
                    "p1 离区后节拍条目必须清除");
            helper.assertTrue(ss.nextSpawnTickOf(p2.getUUID()) == expectedNext,
                    "p1 离区不得误清 p2 的节拍条目");
        } finally {
            discardTaggedMobs(level, origin, instanceId);
            MockGameTestPlayers.logout(p1);
            MockGameTestPlayers.logout(p2);
        }
        helper.succeed();
    }

    // ============================================================
    // mine-instance-07: AFK 暂停、活体离区重入 danger 保留 (跳过 200t 冻结) 与死亡不覆盖 0.0f
    // ============================================================

    @GameTest(templateNamespace = com.miningdim.core.MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void afkFrozenPlayerDoesNotAccrueTWinOrSpawnMobs(GameTestHelper helper) {
        MobPressureSystem worker = new MobPressureSystem();
        ServerLevel level = helper.getLevel();
        BlockPos origin = helper.absolutePos(new BlockPos(0, 1, 0));
        long instanceId = 907_001L;
        InstanceState inst = new InstanceState(instanceId, 1L, Difficulty.HARD,
                new RegionBox(origin.getX() - 32, origin.getY() - 8, origin.getZ() - 32, 64, 32, 64),
                null, true, 0L, GenState.READY);
        inst.setActive(true);
        IInstanceManager mgr = new SingleInstanceManager(inst, new boolean[]{true});
        IMiningConfig config = new SpawnTestConfig();
        IMiningNetwork network = new NoopNetwork();

        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        MiningAbuseSeam.Handler previous = MiningAbuseSeam.current();
        try {
            MiningAbuseSeam.bind(new MiningAbuseSeam.Handler() {
                @Override public boolean isAfkFrozen(ServerPlayer p) { return true; }
                @Override public void recordInstanceLeave(ServerPlayer p, long id, long t, float d) {}
                @Override public float computeReentryDanger(ServerPlayer p, long id, float dec, long t) { return dec; }
            });
            player.moveTo(origin.getX() + 0.5, origin.getY(), origin.getZ() + 0.5);
            long now = 6_000L;
            PlayerMiningData data = worker.danger().onEnter(player.getUUID(), instanceId, now - 40L);
            data.setSpawnFreezeUntil(now - 1L);
            data.setTWin(200);

            worker.tickPlayer(player, level, mgr, config, network, now, 20);
            int afterFirst = data.tWin();
            worker.tickPlayer(player, level, mgr, config, network, now + 20L, 20);
            int afterSecond = data.tWin();

            helper.assertTrue(afterFirst < 200 && afterSecond < afterFirst,
                    "AFK 冻结态连续两次评估 tWin 不得增加 (应按 decay 衰减): 200 -> " + afterFirst + " -> " + afterSecond);
            helper.assertTrue(worker.spawnStateForTest(instanceId) == null,
                    "AFK 冻结态必须跳过刷怪调度 (不得创建/推进 nextSpawnTick)");
        } finally {
            restoreAbuseSeam(previous);
            discardTaggedMobs(level, origin, instanceId);
            MockGameTestPlayers.logout(player);
        }
        helper.succeed();
    }

    @GameTest(templateNamespace = com.miningdim.core.MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void liveLeaveRetainsReentryDangerAndSkipsFreezeViaBoundSeam(GameTestHelper helper) {
        helper.assertTrue(MiningAbuseSeam.isBound(),
                "运行服启动期 EconomySystem#onServerStarting 必须已绑定 MiningAbuseSeam");
        MobPressureSystem worker = new MobPressureSystem();
        ServerLevel level = helper.getLevel();
        BlockPos origin = helper.absolutePos(new BlockPos(0, 1, 0));
        long instanceId = 907_002L;
        InstanceState inst = new InstanceState(instanceId, 1L, Difficulty.HARD,
                new RegionBox(origin.getX() - 32, origin.getY() - 8, origin.getZ() - 32, 64, 32, 64),
                null, true, 0L, GenState.READY);
        inst.setActive(true);
        boolean[] inside = {true};
        IInstanceManager mgr = new SingleInstanceManager(inst, inside);
        IMiningConfig config = new SpawnTestConfig();
        IMiningNetwork network = new NoopNetwork();

        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        try {
            player.moveTo(origin.getX() + 0.5, origin.getY(), origin.getZ() + 0.5);
            long leaveTick = 10_000L;
            PlayerMiningData beforeLeave = worker.danger().onEnter(player.getUUID(), instanceId, leaveTick - 20L);
            beforeLeave.setTWin(2000);
            beforeLeave.setDanger(0.80f);
            beforeLeave.setSpawnFreezeUntil(0L);

            // 活体走出 region: 通过真实已绑定的 EconomySystem seam 记录 leaveDanger=0.80f。
            inside[0] = false;
            worker.tickPlayer(player, level, mgr, config, network, leaveTick, 20);
            helper.assertTrue(worker.danger().get(player.getUUID()) == null, "离区后内存压力态应移除");

            // 60 秒 (1200 tick) 内重入同一实例: 初始 danger >= 0.8 * 0.80 = 0.64, 反解 tWin 一致, 且不重赠 200t 冻结。
            long reenterTick = leaveTick + 600L;
            inside[0] = true;
            worker.tickPlayer(player, level, mgr, config, network, reenterTick, 20);
            PlayerMiningData reentered = worker.danger().get(player.getUUID());
            helper.assertTrue(reentered != null, "重入后必须重建压力态");
            float expectedMin = 0.80f * 0.80f - 1.0e-4f;
            helper.assertTrue(reentered.danger() >= expectedMin,
                    "重入初始 danger 须 >= 0.64 (0.8 * 离开值 0.80), 实得 " + reentered.danger());
            float composed = Danger.compose(Difficulty.HARD, reentered.tWin(), 0.0f, config);
            helper.assertTrue(composed >= expectedMin && reentered.tWin() > 0,
                    "反解 tWin 后 compose 须 >= 0.64, 实得 tWin=" + reentered.tWin() + " composed=" + composed);
            helper.assertFalse(reentered.inSpawnFreeze(reenterTick),
                    "冷却内重入保留 danger 时不得重赠 200 tick 出生冻结");

            // 模拟死亡清零: 设 lastLeaveDanger=0.0f 且直接清除压力态, 验证后续再离区/重入不会把旧高 danger 写回且恢复 200t 冻结。
            long deathTick = reenterTick + 100L;
            reentered.setDanger(0.85f);
            MiningAbuseSeam.recordInstanceLeave(player, instanceId, deathTick, 0.0f);
            ServerLevel miningLevel = helper.getLevel().getServer()
                    .getLevel(com.miningdim.core.MiningConstants.MINING_LEVEL);
            helper.assertTrue(miningLevel != null, "MINING_LEVEL 必须已加载");
            // 经真实 onPlayerDeath 事件 (MINING_LEVEL 内) 清除压力态且不调 recordInstanceLeave, 验证不覆盖 0.0f。
            ServerPlayer deadInMining = new ServerPlayer(helper.getLevel().getServer(), miningLevel,
                    player.getGameProfile());
            worker.onPlayerDeath(new net.minecraftforge.event.entity.living.LivingDeathEvent(
                    deadInMining, miningLevel.damageSources().generic()));
            helper.assertTrue(worker.danger().get(player.getUUID()) == null,
                    "矿山内死亡必须立即清除内存压力态");
            inside[0] = false;
            worker.tickPlayer(player, level, mgr, config, network, deathTick + 1L, 20);
            inside[0] = true;
            long afterDeathTick = deathTick + 200L;
            worker.tickPlayer(player, level, mgr, config, network, afterDeathTick, 20);
            PlayerMiningData fresh = worker.danger().get(player.getUUID());
            helper.assertTrue(fresh != null && fresh.danger() == 0.0f && fresh.tWin() == 0
                            && fresh.inSpawnFreeze(afterDeathTick),
                    "死亡清零后重入不得被旧 danger 覆盖且应恢复 200t 出生冻结, 实得 danger="
                            + (fresh == null ? "null" : fresh.danger()) + " tWin=" + (fresh == null ? "null" : fresh.tWin()));
        } finally {
            discardTaggedMobs(level, origin, instanceId);
            MockGameTestPlayers.logout(player);
        }
        helper.succeed();
    }

    /**
     * job-core-miner-04: PressureSpawnFreeze 启停成对重绑 (解绑后安全空操作)；
     * 冻结期内 inSpawnFreeze 为真且 tickPlayer 不调度刷怪，窗口过后恢复；未 onEnter 前的请求暂存并取 max 合并。
     */
    @GameTest(templateNamespace = com.miningdim.core.MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void pressureSpawnFreezeBlocksSpawningUntilExpiredAndRebinds(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        var server = level.getServer();
        BlockPos origin = helper.absolutePos(new BlockPos(0, 2, 0));
        long instanceId = 900_404L;
        InstanceState inst = new InstanceState(instanceId, 1L, Difficulty.HARD,
                new RegionBox(origin.getX() - 32, origin.getY() - 8, origin.getZ() - 32, 64, 32, 64),
                null, true, 0L, GenState.READY);
        inst.setActive(true);
        boolean[] inside = {true};
        IInstanceManager mgr = new SingleInstanceManager(inst, inside);
        IMiningConfig config = new SpawnTestConfig();
        IMiningNetwork network = new NoopNetwork();
        MobPressureSystem worker = new MobPressureSystem();
        PressureSpawnFreeze.Handler prevFreeze = PressureSpawnFreeze.current();
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        try {
            player.setPos(origin.getX() + 0.5, origin.getY(), origin.getZ() + 0.5);
            worker.onServerStarting(new net.minecraftforge.event.server.ServerStartingEvent(server));
            helper.assertTrue(PressureSpawnFreeze.isBound(), "ServerStarting 后 PressureSpawnFreeze 必须已绑定");

            // 停服解绑后安全空操作、不抛异常，且二次 ServerStarting 重新绑定。
            worker.onServerStopping(new net.minecraftforge.event.server.ServerStoppingEvent(server));
            helper.assertFalse(PressureSpawnFreeze.isBound(), "ServerStopping 后必须解绑");
            PressureSpawnFreeze.request(player.getUUID(), 9_999L);

            worker.onServerStarting(new net.minecraftforge.event.server.ServerStartingEvent(server));
            helper.assertTrue(PressureSpawnFreeze.isBound(), "二次 ServerStarting 必须重绑");

            // 尚未 onEnter 前的请求暂存并在首次 tickPlayer onEnter 时取 max 合并。
            long t0 = 1_000L;
            PressureSpawnFreeze.request(player.getUUID(), t0 + 500L);
            worker.tickPlayer(player, level, mgr, config, network, t0, 20);
            PlayerMiningData data = worker.danger().get(player.getUUID());
            helper.assertTrue(data != null && data.spawnFreezeUntil() == t0 + 500L && data.inSpawnFreeze(t0 + 499L),
                    "pending 冻结截止 tick 应在首次 onEnter 时合并 (期望 " + (t0 + 500L) + ", 实得 "
                            + (data == null ? "null" : data.spawnFreezeUntil()) + ")");

            // 已 onEnter 后请求更短的值不得覆盖既有更长冻结 (Math.max)。
            PressureSpawnFreeze.request(player.getUUID(), t0 + 300L);
            helper.assertTrue(data.spawnFreezeUntil() == t0 + 500L, "较短冻结请求不得缩短既有窗口");

            // 冻结窗口内把 danger 推高也必须被钳低且不调度刷怪。
            long tFrozen = t0 + 400L;
            worker.tickPlayer(player, level, mgr, config, network, tFrozen, 20);
            helper.assertTrue(data.inSpawnFreeze(tFrozen), "窗口内 inSpawnFreeze 必须为 true");
            helper.assertTrue(worker.spawnStateForTest(instanceId) == null
                            || worker.spawnStateForTest(instanceId).nextSpawnTickOf(player.getUUID()) == Long.MIN_VALUE,
                    "冻结期内 tickPlayer 不得调度刷怪");

            // 窗口过后恢复评估与刷怪调度 (HARD 难度 zone 项已足以进入可刷档位)。
            long tAfter = t0 + 520L;
            worker.tickPlayer(player, level, mgr, config, network, tAfter, 20);
            helper.assertFalse(data.inSpawnFreeze(tAfter), "窗口过后 inSpawnFreeze 必须归 false");
            helper.assertTrue(worker.spawnStateForTest(instanceId) != null
                            && worker.spawnStateForTest(instanceId).nextSpawnTickOf(player.getUUID()) > tAfter,
                    "窗口过后 HARD 难度 tickPlayer 必须恢复刷怪调度");
        } finally {
            if (prevFreeze != null) {
                PressureSpawnFreeze.bind(prevFreeze);
            } else {
                PressureSpawnFreeze.unbind();
            }
            discardTaggedMobs(level, origin, instanceId);
            MockGameTestPlayers.logout(player);
        }
        helper.succeed();
    }

    /**
     * client-runtime-crash-05: 校验纯数据 {@code ClientDangerState} 的接收与离开维度/登出清空契约
     * (本用例不触碰任何 {@code net.minecraft.client.*} 类, 专用 GameTestServer 安全)。
     */
    @GameTest(templateNamespace = com.miningdim.core.MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void clientDangerStateAcceptAndClearResetsSnapshot(GameTestHelper helper) {
        try {
            com.miningdim.network.ClientDangerState.clear();
            helper.assertTrue(!com.miningdim.network.ClientDangerState.hasData(),
                    "clear 后 hasData 应为 false");

            com.miningdim.network.DangerSyncS2C sync = new com.miningdim.network.DangerSyncS2C(
                    42L, 75.5F, 100.0F, (byte) IMiningNetwork.DangerTier.HIGH.ordinal(), 0.66F);
            com.miningdim.network.ClientDangerState.accept(sync);
            helper.assertTrue(com.miningdim.network.ClientDangerState.hasData(),
                    "accept 后 hasData 应为 true");
            helper.assertTrue(com.miningdim.network.ClientDangerState.instanceId() == 42L,
                    "instanceId 应为 42");
            helper.assertTrue(Math.abs(com.miningdim.network.ClientDangerState.danger() - 75.5F) < 1e-4F,
                    "danger 应为 75.5");
            helper.assertTrue(Math.abs(com.miningdim.network.ClientDangerState.dangerMax() - 100.0F) < 1e-4F,
                    "dangerMax 应为 100.0");
            helper.assertTrue(com.miningdim.network.ClientDangerState.tier() == IMiningNetwork.DangerTier.HIGH,
                    "tier 应为 HIGH");
            helper.assertTrue(Math.abs(com.miningdim.network.ClientDangerState.lightDimFactor() - 0.66F) < 1e-4F,
                    "lightDimFactor 应为 0.66");

            // 兼容 2 参 sendDanger 重载 (instanceId = -1L): hasData 仍必须为 true。
            com.miningdim.network.ClientDangerState.accept(new com.miningdim.network.DangerSyncS2C(
                    -1L, 12.0F, 100.0F, (byte) IMiningNetwork.DangerTier.ALERT.ordinal(), 0.33F));
            helper.assertTrue(com.miningdim.network.ClientDangerState.hasData(),
                    "instanceId=-1 的同步包也应标记 hasData=true");

            com.miningdim.network.ClientDangerState.clear();
            helper.assertTrue(!com.miningdim.network.ClientDangerState.hasData(),
                    "二次 clear 后 hasData 必须复位为 false");
            helper.assertTrue(com.miningdim.network.ClientDangerState.instanceId() == -1L,
                    "clear 后 instanceId 必须复位为 -1");
            helper.assertTrue(com.miningdim.network.ClientDangerState.danger() == 0.0F,
                    "clear 后 danger 必须复位为 0");
            helper.assertTrue(com.miningdim.network.ClientDangerState.dangerMax() == 1.0F,
                    "clear 后 dangerMax 必须复位为 1");
            helper.assertTrue(com.miningdim.network.ClientDangerState.tier() == IMiningNetwork.DangerTier.SAFE,
                    "clear 后 tier 必须复位为 SAFE");
            helper.assertTrue(com.miningdim.network.ClientDangerState.lightDimFactor() == 0.0F,
                    "clear 后 lightDimFactor 必须复位为 0");
        } finally {
            com.miningdim.network.ClientDangerState.clear();
        }
        helper.succeed();
    }

    private static void restoreAbuseSeam(MiningAbuseSeam.Handler previous) {
        if (previous == null) {
            MiningAbuseSeam.unbind();
        } else {
            MiningAbuseSeam.bind(previous);
        }
    }

    private static void discardTaggedMobs(ServerLevel level, BlockPos center, long instanceId) {
        net.minecraft.world.phys.AABB box = new net.minecraft.world.phys.AABB(center).inflate(48.0);
        for (Mob mob : level.getEntitiesOfClass(Mob.class, box,
                m -> Long.valueOf(instanceId).equals(MobInstanceTag.instanceIdOf(m)))) {
            mob.discard();
        }
    }

    private static class SpawnTestConfig extends DangerTestConfig {
        @Override public int mobMaxPerInstance() { return 30; }
        @Override public int mobMaxPerPlayer() { return 6; }
        @Override public int mobSpawnRadius() { return 20; }
        @Override public double mobBehindPlayerChance() { return 0.0; }
    }

    private static final class SingleInstanceManager implements IInstanceManager {
        private final InstanceState instance;
        private final boolean[] inside;

        SingleInstanceManager(InstanceState instance, boolean[] inside) {
            this.instance = instance;
            this.inside = inside;
        }

        @Override public InstanceState regionAt(int worldX, int worldZ) { return inside[0] ? instance : null; }
        @Override public Optional<InstanceState> byId(long instanceId) {
            return instanceId == instance.instanceId() ? Optional.of(instance) : Optional.empty();
        }
        @Override public CompletableFuture<InstanceState> allocate(ServerPlayer r, Difficulty d) { throw new UnsupportedOperationException(); }
        @Override public void onPlayerEnter(long id, ServerPlayer p) { throw new UnsupportedOperationException(); }
        @Override public void onPlayerLeave(long id, ServerPlayer p) { throw new UnsupportedOperationException(); }
        @Override public void release(long id) { throw new UnsupportedOperationException(); }
        @Override public int activeInstanceCount() { return 1; }
        @Override public Collection<InstanceState> snapshot() { return List.of(instance); }
        @Override public void forEach(Consumer<InstanceState> action) { action.accept(instance); }
        @Override public long nextSeedFor(long id) { throw new UnsupportedOperationException(); }
        @Override public RegionBox slideRegion(long id, long s) { throw new UnsupportedOperationException(); }
        @Override public long deriveNextResetSeed(long id) { throw new UnsupportedOperationException(); }
        @Override public void markFailed(long id) { throw new UnsupportedOperationException(); }
    }

    private static final class NoopNetwork implements IMiningNetwork {
        @Override public void sendDanger(ServerPlayer p, long id, float d, float m, DangerTier t, float l) {}
        @Override public void sendDanger(ServerPlayer p, float d) {}
        @Override public void sendTeleportResult(ServerPlayer p, TeleportResult r, long id, int q, String k) {}
        @Override public void sendInstanceStatus(ServerPlayer p, InstanceState i, float g) {}
        @Override public void openGui(ServerPlayer p, String m) {}
    }

    /**
     * 最小 IMiningConfig 替身: 仅 danger 子表方法返回 16.2.6 spec 默认值 (本测试 evaluate 仅触达这些)。
     * 其余方法抛 UnsupportedOperationException —— 本测试不该读它们, 一旦被读即被测路径意外扩散 (异常痛纪律, 不静默返默认值)。
     */
    private static class DangerTestConfig implements IMiningConfig {
        @Override public double dangerMax() { return 1.0; }
        @Override public double dangerWeightZone() { return 1.0; }
        @Override public double dangerWeightTime() { return 0.5; }
        @Override public double dangerWeightOre() { return 0.3; }
        @Override public double dangerTimeSoftCap() { return 60.0; }
        @Override public double dangerDecayPerEval() { return 0.2; }

        @Override public int globalCap() { throw unused(); }
        @Override public boolean queueOnOverflow() { throw unused(); }
        @Override public boolean sharedByDefault() { throw unused(); }
        @Override public int maxPartySize() { throw unused(); }
        @Override public int shareCap() { throw unused(); }
        @Override public int regionSizeChunks() { throw unused(); }
        @Override public int bufferChunks() { throw unused(); }
        @Override public int oreBaseWeight() { throw unused(); }
        @Override public double oreGlobalDensity() { throw unused(); }
        @Override public boolean useDatapackOreDistribution() { throw unused(); }
        @Override public double difficultyMultiplier(Difficulty difficulty) { throw unused(); }
        @Override public double trapBaseChance() { throw unused(); }
        @Override public double trapLocalRiskMax() { throw unused(); }
        @Override public boolean trapDynamicEnabled() { throw unused(); }
        @Override public int trapMinSpacingBlocks() { throw unused(); }
        @Override public int dangerEvalIntervalTicks() { throw unused(); }
        @Override public int mobSpawnIntervalTicks() { throw unused(); }
        @Override public int mobMaxPerPlayer() { throw unused(); }
        @Override public int mobMaxPerInstance() { throw unused(); }
        @Override public double mobBehindPlayerChance() { throw unused(); }
        @Override public int mobSpawnRadius() { throw unused(); }
        @Override public int spawnHeadroomBlocks() { throw unused(); }
        @Override public boolean spawnRequireSolidFloor() { throw unused(); }
        @Override public int spawnLavaAvoidRadius() { throw unused(); }
        @Override public boolean spawnAvoidTrapZones() { throw unused(); }
        @Override public int spawnPoolSize() { throw unused(); }
        @Override public boolean spawnMustBeMainComponent() { throw unused(); }
        @Override public int resetCooldownSeconds() { throw unused(); }
        @Override public boolean resetRequireEmpty() { throw unused(); }
        @Override public boolean resetKickOnForce() { throw unused(); }
        @Override public int resetConfirmationWindowSeconds() { throw unused(); }
        @Override public int autoResetHours(Difficulty difficulty) { throw unused(); }
        @Override public int autoResetWarnSeconds() { throw unused(); }
        @Override public List<String> placeWhitelist() { throw unused(); }
        @Override public String entryLabel(Difficulty difficulty) { throw unused(); }
        @Override public long entryFee(Difficulty difficulty) { return 0L; }
        @Override public int loadRadiusChunks() { throw unused(); }
        @Override public int emptyInstanceTtlSeconds() { throw unused(); }
        @Override public int gcGraceSeconds() { throw unused(); }
        @Override public int gcScanIntervalTicks() { throw unused(); }
        @Override public int maxGenWorkers() { throw unused(); }
        @Override public int creativeFlightMaxBlocksPerTick() { throw unused(); }

        private static UnsupportedOperationException unused() {
            return new UnsupportedOperationException("config method not exercised by PressureGameTests");
        }
    }
}
