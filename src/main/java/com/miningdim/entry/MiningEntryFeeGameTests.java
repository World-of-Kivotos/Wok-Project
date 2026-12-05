package com.miningdim.entry;

import com.miningdim.chunk.ChunkServices;
import com.miningdim.config.MiningServerConfig;
import com.miningdim.core.Difficulty;
import com.miningdim.core.GenState;
import com.miningdim.core.IMiningNetwork;
import com.miningdim.core.InstanceState;
import com.miningdim.core.MiningConstants;
import com.miningdim.core.MiningServices;
import com.miningdim.economy.AbuseGuard;
import com.miningdim.economy.Currency;
import com.miningdim.economy.EconomyConstants;
import com.miningdim.economy.EconomyConstants.HighValueOre;
import com.miningdim.economy.EconomyService;
import com.miningdim.economy.EconomyServices;
import com.miningdim.economy.PlayerAbuseState;
import com.miningdim.economy.SqliteEconomyLedger;
import com.miningdim.job.JobId;
import com.miningdim.job.miner.MinerConstants;
import com.miningdim.network.MiningNetwork;
import com.miningdim.network.TeleportResultS2C;
import com.miningdim.testutil.MockGameTestPlayers;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.network.protocol.game.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import com.miningdim.core.IMiningConfig;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiConsumer;

@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class MiningEntryFeeGameTests {

    private static final String EMPTY = "empty";
    private static final String SYNC_BATCH = "entry_fee_sync";
    private static final String PROBE_BATCH = "entry_fee_probe";
    private static final String FREE_BATCH = "entry_fee_free";
    private static final String PAID_BATCH = "entry_fee_paid";
    private static final String RESETTING_BATCH = "entry_fee_resetting";
    private static final String BALANCE_DRIFT_BATCH = "entry_fee_balance_drift";
    private static final String INFLIGHT_MUTEX_BATCH = "entry_inflight_mutex";
    private static final String INFLIGHT_STALE_BATCH = "entry_inflight_stale";
    private static final int ASYNC_TIMEOUT_TICKS = 400;
    private static final int MAX_PUMP_ATTEMPTS = 300;
    private static final String ENTERED_MESSAGE_KEY = "message.miningdim.enter.entered_hint";
    private static final String RESETTING_MESSAGE_KEY = "message.miningdim.enter.resetting";
    private static final String ALREADY_ENTERING_KEY = "message.miningdim.enter.already_entering";
    private static final String STALE_REQUEST_KEY = "message.miningdim.enter.stale_request";
    /** 首次入场完成后再空转的 tick 数: 足够让一条本不该存在的第二个 PendingEnter 走完两个相位并露馅。 */
    private static final int SETTLE_TICKS = 5;
    private static final String INSUFFICIENT_ACTIONBAR_KEY =
            "message.miningdim.gate.insufficient_funds_actionbar";
    private static final ResourceLocation MAIN_CHANNEL = new ResourceLocation(MiningConstants.MODID, "main");

    private MiningEntryFeeGameTests() {
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = SYNC_BATCH)
    public static void insufficientBalanceIsRejectedSynchronouslyWithoutCharging(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        EmbeddedChannel channel = channelOf(player);
        drainSystemMessages(channel);
        setMaximumMinerLevel(player);
        EconomyService economy = newTestEconomy();
        economy.grant(player, Currency.CREDIT, 40L);

        InstanceState target = requireFixedInstance(helper, Difficulty.EASY);
        int refsBefore = target.refCount();
        MiningYieldProbe.clear();
        long previousFee = currentEntryFee(Difficulty.EASY);
        try {
            overrideEntryFee(Difficulty.EASY, 50L);
            withEconomyService(economy,
                    () -> new EntryGateway(helper.getLevel().getServer())
                            .requestEnter(player, Difficulty.EASY, false));
        } finally {
            clearEntryFeeOverride(Difficulty.EASY);
        }

        FeedbackPackets feedback = drainFeedbackPackets(channel);
        List<SystemMessage> messages = feedback.systemMessages();
        SystemMessage insufficient = findMessage(messages, GateResult.INSUFFICIENT_FUNDS.reasonKey());
        TeleportResultS2C insufficientResult = findTeleportResult(
                feedback.teleportResults(), INSUFFICIENT_ACTIONBAR_KEY);
        long balanceAfter = economy.creditBalance(player);
        IMiningPlayerData data = dataOf(player);
        boolean hasFallbackAfter = data.hasFallback();
        long instanceAfter = data.currentInstanceId();
        int refsAfter = target.refCount();
        MiningYieldProbe.YieldSample unexpectedProbe = MiningYieldProbe.finish(player).orElse(null);
        MiningYieldProbe.clear();

        removePlayer(player);
        helper.assertTrue(insufficient != null,
                "missing system message " + GateResult.INSUFFICIENT_FUNDS.reasonKey()
                        + "; observed=" + messages);
        helper.assertTrue(balanceAfter == 40L,
                "an initial balance below the quoted fee must remain exactly 40, got " + balanceAfter);
        helper.assertTrue(!hasFallbackAfter && instanceAfter == IMiningPlayerData.NO_INSTANCE,
                "the synchronous balance gate must reject before writing fallback or instance capability state");
        helper.assertTrue(refsAfter == refsBefore,
                "the synchronous balance gate must not change target refCount; before="
                        + refsBefore + " after=" + refsAfter);
        helper.assertTrue(unexpectedProbe == null,
                "a synchronous balance rejection must not start a yield probe session");
        helper.assertTrue(insufficient.args().length == 1
                        && insufficient.args()[0] instanceof Long shortfall
                        && shortfall == 10L,
                "the insufficient-funds system message must carry the exact shortfall 10, got "
                        + java.util.Arrays.toString(insufficient.args()));
        helper.assertTrue(insufficientResult != null
                        && insufficientResult.resultEnum() == IMiningNetwork.TeleportResult.REJECTED_FULL
                        && insufficientResult.instanceId() == -1L
                        && insufficientResult.queuePos() == -1,
                "synchronous insufficient funds must send REJECTED_FULL with instanceId=-1, queuePos=-1, and the "
                        + "dedicated no-argument actionbar key; observed=" + feedback.teleportResults());
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = PROBE_BATCH)
    public static void realOreSettlementRecordsExactGrossInTheActiveYieldProbe(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        Map<UUID, PlayerAbuseState> states = new HashMap<>();
        EconomyService economy = new EconomyService(
                SqliteEconomyLedger.openInMemory(),
                new AbuseGuard(),
                id -> states.computeIfAbsent(id, ignored -> new PlayerAbuseState()));

        final long credited;
        MiningYieldProbe.clear();
        try {
            long firstTier = EconomyConstants.GLOBAL_DAILY_CREDIT_FAUCET_TIER;
            economy.grantDaily(player, firstTier, EconomyConstants.GLOBAL_DAILY_CREDIT_FAUCET_KEY, firstTier);
            MiningYieldProbe.start(player, Difficulty.HARD);
            credited = economy.settleOreSale(player, HighValueOre.DIAMOND, 1, 321.75D);
        } catch (RuntimeException | Error failure) {
            MiningYieldProbe.clear();
            removePlayer(player);
            throw failure;
        }
        helper.runAfterDelay(2, () -> {
            MiningYieldProbe.YieldSample sample;
            try {
                sample = MiningYieldProbe.finish(player).orElseThrow(
                        () -> new IllegalStateException("active yield probe did not produce a sample"));
            } finally {
                MiningYieldProbe.clear();
                removePlayer(player);
            }

            helper.assertTrue(credited == 192L,
                    "after one full faucet tier, net credit must be floor(321 * 0.6) = 192, got " + credited);
            helper.assertTrue(sample.difficulty() == Difficulty.HARD,
                    "the sample must retain the entry difficulty HARD, got " + sample.difficulty());
            helper.assertTrue(sample.oreDrops() == 1L && sample.creditGross() == 321L,
                    "the probe must record pre-decay gross 321 rather than net 192, got drops="
                            + sample.oreDrops() + " gross=" + sample.creditGross());
            helper.assertTrue(sample.dwellTicks() == 2L,
                    "finishing two server ticks later must report dwellTicks=2, got " + sample.dwellTicks());
            helper.succeed();
        });
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = FREE_BATCH,
            timeoutTicks = ASYNC_TIMEOUT_TICKS)
    public static void freeEntrySucceedsWithoutTouchingTheBalance(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        EmbeddedChannel channel = channelOf(player);
        drainSystemMessages(channel);
        setMaximumMinerLevel(player);
        EconomyService economy = newTestEconomy();
        economy.grant(player, Currency.CREDIT, 777L);

        boolean defaultsAreZero = MiningServerConfig.ENTRY_FEE_EASY.getDefault() == 0L
                && MiningServerConfig.ENTRY_FEE_MEDIUM.getDefault() == 0L
                && MiningServerConfig.ENTRY_FEE_HARD.getDefault() == 0L;
        long balanceBefore = economy.creditBalance(player);
        InstanceState target = requireFixedInstance(helper, Difficulty.EASY);
        int refsBefore = target.refCount();
        PlayerOrigin origin = PlayerOrigin.capture(player);
        EntryGateway gateway = new EntryGateway(helper.getLevel().getServer());
        Runnable cleanup = () -> withEconomyService(economy, () -> cleanupPlayer(player, gateway, origin));
        MiningYieldProbe.clear();

        long previousFee = currentEntryFee(Difficulty.EASY);
        try {
            overrideEntryFee(Difficulty.EASY, 0L);
            withEconomyService(economy, () -> gateway.requestEnter(player, Difficulty.EASY, false));
        } finally {
            clearEntryFeeOverride(Difficulty.EASY);
        }

        pumpUntilMessage(helper, channel, ENTERED_MESSAGE_KEY, MAX_PUMP_ATTEMPTS,
                () -> withEconomyService(economy, gateway::tick), (message, teleportResults) -> {
            long balanceDuring = economy.creditBalance(player);
            long instanceDuring = dataOf(player).currentInstanceId();
            ResourceKey<Level> dimensionDuring = player.level().dimension();
            int refsDuring = target.refCount();
            cleanup.run();
            int refsAfterCleanup = target.refCount();

            helper.assertTrue(defaultsAreZero,
                    "all three entry-fee config defaults must remain exactly zero until yield data is priced");
            helper.assertTrue(balanceDuring == balanceBefore,
                    "a quoted fee of zero must leave the balance exactly " + balanceBefore
                            + ", got " + balanceDuring);
            helper.assertTrue(instanceDuring == target.instanceId()
                            && MiningConstants.MINING_LEVEL.equals(dimensionDuring),
                    "free entry must complete through the real gateway into the target resident instance");
            helper.assertTrue(refsDuring == refsBefore + 1 && refsAfterCleanup == refsBefore,
                    "successful free entry must add exactly one ref and cleanup must restore it; before="
                            + refsBefore + " during=" + refsDuring + " after=" + refsAfterCleanup);
            helper.succeed();
        }, cleanup);
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = PAID_BATCH,
            timeoutTicks = ASYNC_TIMEOUT_TICKS)
    public static void paidEntryChargesTheCapturedQuoteExactlyOnce(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        EmbeddedChannel channel = channelOf(player);
        drainSystemMessages(channel);
        setMaximumMinerLevel(player);
        EconomyService economy = newTestEconomy();
        economy.grant(player, Currency.CREDIT, 250L);

        long fee = 75L;
        long balanceBefore = economy.creditBalance(player);
        InstanceState target = requireFixedInstance(helper, Difficulty.EASY);
        int refsBefore = target.refCount();
        PlayerOrigin origin = PlayerOrigin.capture(player);
        EntryGateway gateway = new EntryGateway(helper.getLevel().getServer());
        Runnable cleanup = () -> withEconomyService(economy, () -> cleanupPlayer(player, gateway, origin));
        MiningYieldProbe.clear();

        long previousFee = currentEntryFee(Difficulty.EASY);
        try {
            overrideEntryFee(Difficulty.EASY, fee);
            withEconomyService(economy, () -> gateway.requestEnter(player, Difficulty.EASY, false));
        } finally {
            clearEntryFeeOverride(Difficulty.EASY);
        }

        pumpUntilMessage(helper, channel, ENTERED_MESSAGE_KEY, MAX_PUMP_ATTEMPTS,
                () -> withEconomyService(economy, gateway::tick), (message, teleportResults) -> {
            long balanceDuring = economy.creditBalance(player);
            long instanceDuring = dataOf(player).currentInstanceId();
            ResourceKey<Level> dimensionDuring = player.level().dimension();
            int refsDuring = target.refCount();
            boolean duplicateProbeRejected;
            try {
                MiningYieldProbe.start(player, Difficulty.HARD);
                duplicateProbeRejected = false;
            } catch (IllegalStateException expected) {
                duplicateProbeRejected = true;
            }
            MiningYieldProbe.record(player, 2, 50L);
            cleanup.run();
            int refsAfterCleanup = target.refCount();
            MiningYieldProbe.YieldSample lingeringSample = MiningYieldProbe.finish(player).orElse(null);
            MiningYieldProbe.clear();

            helper.assertTrue(balanceDuring == balanceBefore - fee,
                    "successful paid entry must charge the captured quote exactly once: expected "
                            + (balanceBefore - fee) + ", got " + balanceDuring);
            helper.assertTrue(instanceDuring == target.instanceId()
                            && MiningConstants.MINING_LEVEL.equals(dimensionDuring),
                    "paid entry must complete into the target resident instance");
            helper.assertTrue(refsDuring == refsBefore + 1 && refsAfterCleanup == refsBefore,
                    "successful paid entry must add exactly one ref and cleanup must restore it; before="
                            + refsBefore + " during=" + refsDuring + " after=" + refsAfterCleanup);
            helper.assertTrue(duplicateProbeRejected,
                    "EntryGateway must start exactly one yield probe session on successful entry");
            helper.assertTrue(lingeringSample == null,
                    "EntrySystem.leaveToFallback must finish and remove the active yield probe session");
            helper.succeed();
        }, cleanup);
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = RESETTING_BATCH,
            timeoutTicks = ASYNC_TIMEOUT_TICKS)
    public static void resettingAfterTheGateDoesNotChargeOrEnter(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        EmbeddedChannel channel = channelOf(player);
        drainSystemMessages(channel);
        setMaximumMinerLevel(player);
        EconomyService economy = newTestEconomy();
        economy.grant(player, Currency.CREDIT, 100L);

        long fee = 60L;
        long balanceBefore = economy.creditBalance(player);
        InstanceState target = requireFixedInstance(helper, Difficulty.EASY);
        int refsBefore = target.refCount();
        PlayerOrigin origin = PlayerOrigin.capture(player);
        EntryGateway gateway = new EntryGateway(helper.getLevel().getServer());
        Runnable cleanup = () -> withEconomyService(economy, () -> cleanupPlayer(player, gateway, origin));
        MiningYieldProbe.clear();

        long previousFee = currentEntryFee(Difficulty.EASY);
        try {
            overrideEntryFee(Difficulty.EASY, fee);
            withEconomyService(economy, () -> gateway.requestEnter(player, Difficulty.EASY, false));
        } finally {
            clearEntryFeeOverride(Difficulty.EASY);
        }

        Runnable advanceWhileResetting = () -> {
            GenState originalState = target.genState();
            target.setGenState(GenState.RESETTING);
            try {
                withEconomyService(economy, gateway::tick);
            } finally {
                target.setGenState(originalState);
            }
        };
        pumpUntilMessage(helper, channel, RESETTING_MESSAGE_KEY, MAX_PUMP_ATTEMPTS,
                advanceWhileResetting, (message, teleportResults) -> {
                    long balanceAfter = economy.creditBalance(player);
                    IMiningPlayerData data = dataOf(player);
                    long instanceAfter = data.currentInstanceId();
                    boolean fallbackWritten = data.hasFallback();
                    ResourceKey<Level> dimensionAfter = player.level().dimension();
                    int refsAfter = target.refCount();
                    cleanup.run();
                    MiningYieldProbe.YieldSample unexpectedProbe = MiningYieldProbe.finish(player).orElse(null);
                    MiningYieldProbe.clear();

                    helper.assertTrue(balanceAfter == balanceBefore,
                            "an entry aborted by RESETTING must not charge any credit; expected "
                                    + balanceBefore + ", got " + balanceAfter);
                    helper.assertTrue(instanceAfter == IMiningPlayerData.NO_INSTANCE
                                    && origin.dimension().equals(dimensionAfter),
                            "RESETTING must abort before capability state or dimension changes");
                    helper.assertTrue(fallbackWritten,
                            "the RESETTING scenario must pass the synchronous gate and write its fallback first");
                    helper.assertTrue(refsAfter == refsBefore && target.refCount() == refsBefore,
                            "RESETTING must not change target refCount; before=" + refsBefore
                                    + " after=" + refsAfter + " cleanup=" + target.refCount());
                    helper.assertTrue(unexpectedProbe == null,
                            "an entry aborted by RESETTING must not start a yield probe session");
                    helper.succeed();
                }, cleanup);
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BALANCE_DRIFT_BATCH,
            timeoutTicks = ASYNC_TIMEOUT_TICKS)
    public static void balanceSpentAfterTheGateAbortsBeforeTeleport(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        EmbeddedChannel channel = channelOf(player);
        drainSystemMessages(channel);
        setMaximumMinerLevel(player);
        EconomyService economy = newTestEconomy();
        economy.grant(player, Currency.CREDIT, 90L);

        long fee = 90L;
        long balanceBefore = economy.creditBalance(player);
        InstanceState target = requireFixedInstance(helper, Difficulty.EASY);
        int refsBefore = target.refCount();
        PlayerOrigin origin = PlayerOrigin.capture(player);
        EntryGateway gateway = new EntryGateway(helper.getLevel().getServer());
        Runnable cleanup = () -> withEconomyService(economy, () -> cleanupPlayer(player, gateway, origin));
        MiningYieldProbe.clear();

        long previousFee = currentEntryFee(Difficulty.EASY);
        try {
            overrideEntryFee(Difficulty.EASY, fee);
            withEconomyService(economy, () -> gateway.requestEnter(player, Difficulty.EASY, false));
        } finally {
            clearEntryFeeOverride(Difficulty.EASY);
        }
        boolean balanceExhausted = economy.tryCharge(player, Currency.CREDIT, balanceBefore);

        pumpUntilMessage(helper, channel, GateResult.INSUFFICIENT_FUNDS.reasonKey(),
                MAX_PUMP_ATTEMPTS, () -> withEconomyService(economy, gateway::tick),
                (message, teleportResults) -> {
                    long balanceAfter = economy.creditBalance(player);
                    IMiningPlayerData data = dataOf(player);
                    long instanceAfter = data.currentInstanceId();
                    boolean fallbackWritten = data.hasFallback();
                    ResourceKey<Level> dimensionAfter = player.level().dimension();
                    int refsAfter = target.refCount();
                    Object[] messageArgs = message.args();
                    boolean ticketsRemain = ChunkServices.ticketService().hasTickets(target.instanceId());
                    TeleportResultS2C insufficientResult = findTeleportResult(
                            teleportResults, INSUFFICIENT_ACTIONBAR_KEY);
                    cleanup.run();
                    MiningYieldProbe.YieldSample unexpectedProbe = MiningYieldProbe.finish(player).orElse(null);
                    MiningYieldProbe.clear();

                    helper.assertTrue(balanceExhausted && balanceAfter == 0L,
                            "the test must spend the full post-gate balance and the failed completion must leave it at 0");
                    helper.assertTrue(instanceAfter == IMiningPlayerData.NO_INSTANCE
                                    && origin.dimension().equals(dimensionAfter),
                            "a completion-time charge failure must abort before capability state or teleport");
                    helper.assertTrue(fallbackWritten,
                            "the balance-drift scenario must pass the initial gate before spending the balance");
                    helper.assertTrue(refsAfter == refsBefore && target.refCount() == refsBefore,
                            "a completion-time charge failure must not change target refCount; before="
                                    + refsBefore + " after=" + refsAfter + " cleanup=" + target.refCount());
                    helper.assertTrue(!ticketsRemain,
                            "a completion-time charge failure must release every force ticket for instance "
                                    + target.instanceId());
                    helper.assertTrue(messageArgs.length == 1
                                    && messageArgs[0] instanceof Long shortfall
                                    && shortfall == fee,
                            "completion-time insufficient feedback must carry exact shortfall " + fee
                                    + ", got " + java.util.Arrays.toString(messageArgs));
                    helper.assertTrue(unexpectedProbe == null,
                            "a completion-time charge failure must not start a yield probe session");
                    helper.assertTrue(insufficientResult != null
                                    && insufficientResult.resultEnum()
                                    == IMiningNetwork.TeleportResult.REJECTED_FULL
                                    && insufficientResult.instanceId() == target.instanceId()
                                    && insufficientResult.queuePos() == -1,
                            "completion-time insufficient funds must send REJECTED_FULL with the target instance, "
                                    + "queuePos=-1, and the dedicated no-argument actionbar key; observed="
                                    + teleportResults);
                    helper.succeed();
                }, cleanup);
    }

    /**
     * C-88: 首次入场完成之前, 同一 UUID 的第二个有效请求必须被拒绝, 且两个在途相位都要覆盖。
     *
     * 相位落点是确定的, 不靠运气: GameTest 跑在服务端主线程上, 而 {@code BlockableEventLoop.execute} 在同线程
     * 调用时直接内联执行, 所以 allocate 的回调在 requestEnter 返回之前就登记好了 PendingEnter。于是
     * "requestEnter 后未 tick" = AWAIT_READY, "恰好一次 tick 之后" = AWAIT_CHUNKS (该次转相唯一的可观察副作用
     * 就是申请了 force ticket, 用它做前后对照)。这条在途窗口至少两 tick, 正是缺陷可利用的那段。
     *
     * 断言不看 gateway 内部结构, 只看业务结果: 两次重复请求各回一条 already_entering 的传送结果, 入场费只扣
     * 一次, refCount 只加一。删掉 requestEnter 里的按 UUID 互斥, 这两条拒绝就不会存在, 本用例立刻挂。
     */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = INFLIGHT_MUTEX_BATCH,
            timeoutTicks = ASYNC_TIMEOUT_TICKS)
    public static void duplicateEnterIsRejectedInBothInFlightPhases(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        EmbeddedChannel channel = channelOf(player);
        drainSystemMessages(channel);
        setMaximumMinerLevel(player);
        EconomyService economy = newTestEconomy();
        economy.grant(player, Currency.CREDIT, 250L);

        long fee = 75L;
        long balanceBefore = economy.creditBalance(player);
        InstanceState target = requireFixedInstance(helper, Difficulty.EASY);
        int refsBefore = target.refCount();
        PlayerOrigin origin = PlayerOrigin.capture(player);
        EntryGateway gateway = new EntryGateway(helper.getLevel().getServer());
        Runnable cleanup = () -> {
            clearEntryFeeOverride(Difficulty.EASY);
            withEconomyService(economy, () -> cleanupPlayer(player, gateway, origin));
        };
        MiningYieldProbe.clear();
        // 上一批用例成功入场留下的 ticket 会按 TTL 悬留, 先清干净, 转相对照才有意义。
        // 注意这撤的是该常驻实例上的全部 ticket, 不只是本用例申请的那批 —— GameTest 批次串行执行, 此刻
        // 没有别的用例持有它, 但换成并行跑就是跨用例副作用。
        ChunkServices.ticketService().releaseAll(target.instanceId());
        boolean ticketsBeforeEntry = ChunkServices.ticketService().hasTickets(target.instanceId());

        // 入场费覆盖全程保持: 两次重复请求也要按真实报价过一遍余额门, 才算"有效请求"。
        overrideEntryFee(Difficulty.EASY, fee);
        try {
            withEconomyService(economy, () -> gateway.requestEnter(player, Difficulty.EASY, false));
            // 在途相位一: AWAIT_READY (尚未推进任何 tick, 相位字段就是构造时的初值)。
            withEconomyService(economy, () -> gateway.requestEnter(player, Difficulty.EASY, false));
        } catch (RuntimeException | Error failure) {
            cleanup.run();
            throw failure;
        }

        boolean[] awaitChunksRequestSent = { false };
        boolean[] stillOutsideWhenSent = { false };
        Runnable advance = () -> withEconomyService(economy, () -> {
            gateway.tick();
            if (!awaitChunksRequestSent[0] && ChunkServices.ticketService().hasTickets(target.instanceId())) {
                // 在途相位二: 申请 force ticket 是 AWAIT_READY -> AWAIT_CHUNKS 转相唯一的可观察副作用,
                // 而转相那一 tick 必定不传送, 所以此刻发出的请求稳定落在 AWAIT_CHUNKS 窗口内。
                // ticket 是按 instanceId 记的、并非本任务独占, 所以再取一条正交的事实同时记下来: 玩家此刻
                // 还在原维度。两条合起来才排得掉"其实早已传送完成、这次拒绝来自 already_inside"的可能。
                awaitChunksRequestSent[0] = true;
                stillOutsideWhenSent[0] = !MiningConstants.MINING_LEVEL.equals(player.level().dimension());
                gateway.requestEnter(player, Difficulty.EASY, false);
            }
        });

        pumpUntilMessage(helper, channel, ENTERED_MESSAGE_KEY, MAX_PUMP_ATTEMPTS,
                advance, (message, teleportResults) -> {
                    long balanceAfterEntry;
                    int refsAfterEntry;
                    long instanceAfterEntry;
                    ResourceKey<Level> dimensionAfterEntry;
                    List<TeleportResultS2C> tailResults;
                    try {
                        // 若互斥失守而多出一条 PendingEnter, 它会在这几 tick 内完成: 再扣一次费、再 refCount++,
                        // 并让 MiningYieldProbe.start 的重复断言逃逸出 tick。
                        for (int i = 0; i < SETTLE_TICKS; i++) {
                            withEconomyService(economy, gateway::tick);
                        }
                        balanceAfterEntry = economy.creditBalance(player);
                        refsAfterEntry = target.refCount();
                        instanceAfterEntry = dataOf(player).currentInstanceId();
                        dimensionAfterEntry = player.level().dimension();
                        tailResults = drainFeedbackPackets(channel).teleportResults();
                    } catch (RuntimeException | Error failure) {
                        cleanup.run();
                        throw failure;
                    }
                    cleanup.run();
                    int refsAfterCleanup = target.refCount();
                    MiningYieldProbe.YieldSample sample = MiningYieldProbe.finish(player).orElse(null);
                    MiningYieldProbe.clear();

                    List<TeleportResultS2C> allResults = new ArrayList<>(teleportResults);
                    allResults.addAll(tailResults);
                    long rejections = allResults.stream()
                            .filter(result -> ALREADY_ENTERING_KEY.equals(result.reasonKey()))
                            .count();
                    TeleportResultS2C rejection = findTeleportResult(allResults, ALREADY_ENTERING_KEY);

                    helper.assertTrue(!ticketsBeforeEntry && awaitChunksRequestSent[0]
                                    && stillOutsideWhenSent[0],
                            "前提校验: 第二次重复请求必须真的发在 AWAIT_CHUNKS 窗口内 (转相已申请 ticket 且"
                                    + "玩家尚未被传送), 否则本用例只盖了一个相位; ticketsBefore="
                                    + ticketsBeforeEntry + " awaitChunksRequestSent=" + awaitChunksRequestSent[0]
                                    + " stillOutsideWhenSent=" + stillOutsideWhenSent[0]);
                    helper.assertTrue(rejections == 2L,
                            "AWAIT_READY 与 AWAIT_CHUNKS 两个在途相位各有一次重复请求, 必须各回一条 "
                                    + ALREADY_ENTERING_KEY + " 的拒绝, 实得 " + rejections + " 条; observed="
                                    + allResults);
                    helper.assertTrue(rejection.resultEnum() == IMiningNetwork.TeleportResult.ERROR
                                    && rejection.instanceId() == -1L
                                    && rejection.queuePos() == -1,
                            "在途拒绝必须是 ERROR + instanceId=-1 + queuePos=-1 (此刻还没有属于该玩家的实例), 实得 "
                                    + rejection);
                    helper.assertTrue(balanceAfterEntry == balanceBefore - fee,
                            "三次请求只应结算一次入场费: 期望 " + (balanceBefore - fee) + ", 实得 "
                                    + balanceAfterEntry);
                    helper.assertTrue(refsAfterEntry == refsBefore + 1 && refsAfterCleanup == refsBefore,
                            "三次请求只应让目标实例 refCount 加一: before=" + refsBefore + " after="
                                    + refsAfterEntry + " cleanup=" + refsAfterCleanup);
                    helper.assertTrue(instanceAfterEntry == target.instanceId()
                                    && MiningConstants.MINING_LEVEL.equals(dimensionAfterEntry),
                            "被拒的两次不得妨碍第一次入场真正落地");
                    helper.assertTrue(sample == null,
                            "离开时唯一那次采样已被结算, 不得残留第二个采样会话");
                    helper.succeed();
                }, cleanup);
    }

    /**
     * C-88 完成侧: 从登记 PendingEnter 到真正传送隔着至少两 tick, 期间玩家若已由别的路径落进某个实例,
     * 这条链就已经过期, 必须在扣费与 refCount++ 之前中止。
     *
     * 用例把"别的路径"压缩成直接改写 capability 的实例指针 —— 那正是完成侧唯一能观察到的事实。删掉
     * completeEnter 开头对 currentInstanceId 的复验, 这条链会照常扣费并把指针改写成目标实例, 于是等不到
     * stale_request 而超时挂掉。
     *
     * 复验的另一半 (代次 claimId 是否仍是当代) 本用例覆盖不到, 且按当前释放点构造上不可达: 已 registered
     * 的 claim 只在 tick 的任务终结出口释放, expireStaleClaims 明确跳过 registered, onAllocateComplete 的
     * 两条早退都发生在 registered 之前 —— PendingEnter 存活期间 inFlight 里必然是它自己的代次。它是按 C-88
     * 硬约束保留的纵深防御, 不是已被覆盖的分支, 不要据此以为代次逻辑有用例护着。
     */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = INFLIGHT_STALE_BATCH,
            timeoutTicks = ASYNC_TIMEOUT_TICKS)
    public static void completionAbortsWhenThePlayerAlreadyLandedInAnotherInstance(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        EmbeddedChannel channel = channelOf(player);
        drainSystemMessages(channel);
        setMaximumMinerLevel(player);
        EconomyService economy = newTestEconomy();
        economy.grant(player, Currency.CREDIT, 200L);

        long fee = 60L;
        long foreignInstanceId = 77L;
        long balanceBefore = economy.creditBalance(player);
        InstanceState target = requireFixedInstance(helper, Difficulty.EASY);
        int refsBefore = target.refCount();
        PlayerOrigin origin = PlayerOrigin.capture(player);
        EntryGateway gateway = new EntryGateway(helper.getLevel().getServer());
        Runnable cleanup = () -> {
            clearEntryFeeOverride(Difficulty.EASY);
            dataOf(player).clearMiningState();
            withEconomyService(economy, () -> cleanupPlayer(player, gateway, origin));
        };
        MiningYieldProbe.clear();

        overrideEntryFee(Difficulty.EASY, fee);
        try {
            withEconomyService(economy, () -> gateway.requestEnter(player, Difficulty.EASY, false));
            withEconomyService(economy, gateway::tick);
            // 相位已到 AWAIT_CHUNKS, 传送尚未发生: 此刻玩家由别的路径进了另一个实例。
            dataOf(player).setCurrentInstanceId(foreignInstanceId);
        } catch (RuntimeException | Error failure) {
            cleanup.run();
            throw failure;
        }

        pumpUntilMessage(helper, channel, STALE_REQUEST_KEY, MAX_PUMP_ATTEMPTS,
                () -> withEconomyService(economy, gateway::tick), (message, teleportResults) -> {
                    long balanceAfter = economy.creditBalance(player);
                    long instanceAfter = dataOf(player).currentInstanceId();
                    ResourceKey<Level> dimensionAfter = player.level().dimension();
                    int refsAfter = target.refCount();
                    boolean ticketsRemain = ChunkServices.ticketService().hasTickets(target.instanceId());
                    TeleportResultS2C staleResult = findTeleportResult(teleportResults, STALE_REQUEST_KEY);
                    cleanup.run();
                    MiningYieldProbe.YieldSample unexpectedProbe = MiningYieldProbe.finish(player).orElse(null);
                    MiningYieldProbe.clear();

                    helper.assertTrue(balanceAfter == balanceBefore,
                            "过期的入场链一分钱都不许扣: 期望 " + balanceBefore + ", 实得 " + balanceAfter);
                    helper.assertTrue(instanceAfter == foreignInstanceId
                                    && origin.dimension().equals(dimensionAfter),
                            "过期的入场链不得改写实例指针或传送玩家; instanceId=" + instanceAfter
                                    + " dimension=" + dimensionAfter.location());
                    helper.assertTrue(refsAfter == refsBefore,
                            "过期的入场链不得改动目标实例 refCount; before=" + refsBefore + " after=" + refsAfter);
                    helper.assertTrue(!ticketsRemain,
                            "过期的入场链必须回滚它申请的全部 force ticket, 实例 " + target.instanceId());
                    helper.assertTrue(staleResult != null
                                    && staleResult.resultEnum() == IMiningNetwork.TeleportResult.ERROR
                                    && staleResult.instanceId() == target.instanceId(),
                            "完成侧中止必须回一条带目标实例号的 ERROR 传送结果; observed=" + teleportResults);
                    helper.assertTrue(unexpectedProbe == null,
                            "过期的入场链不得启动收益探针");
                    helper.succeed();
                }, cleanup);
    }

    private static void pumpUntilMessage(
            GameTestHelper helper,
            EmbeddedChannel channel,
            String expectedKey,
            int attemptsRemaining,
            Runnable advance,
            BiConsumer<SystemMessage, List<TeleportResultS2C>> onMessage,
            Runnable cleanup) {
        pumpUntilMessage(helper, channel, expectedKey, attemptsRemaining, advance,
                onMessage, cleanup, new ArrayList<>(), new ArrayList<>());
    }

    private static void pumpUntilMessage(
            GameTestHelper helper,
            EmbeddedChannel channel,
            String expectedKey,
            int attemptsRemaining,
            Runnable advance,
            BiConsumer<SystemMessage, List<TeleportResultS2C>> onMessage,
            Runnable cleanup,
            List<String> observedKeys,
            List<TeleportResultS2C> observedTeleportResults) {
        helper.runAfterDelay(1, () -> {
            FeedbackPackets feedback;
            try {
                advance.run();
                feedback = drainFeedbackPackets(channel);
            } catch (RuntimeException | Error failure) {
                cleanup.run();
                throw failure;
            }
            List<SystemMessage> messages = feedback.systemMessages();
            observedTeleportResults.addAll(feedback.teleportResults());
            for (SystemMessage message : messages) {
                observedKeys.add(message.key());
            }
            SystemMessage terminal = findMessage(messages, expectedKey);
            if (terminal != null) {
                onMessage.accept(terminal, List.copyOf(observedTeleportResults));
                return;
            }
            if (attemptsRemaining <= 1) {
                cleanup.run();
                helper.fail("timed out waiting for system message " + expectedKey
                        + "; observed keys=" + observedKeys);
                return;
            }
            pumpUntilMessage(helper, channel, expectedKey, attemptsRemaining - 1,
                    advance, onMessage, cleanup, observedKeys, observedTeleportResults);
        });
    }

    /** 18.6 (mine-instance-06): 矿区死亡再入冷却内 EntryGateway 与 mining.enter 均拒绝且不写回退快照, 满 1200 tick 放行。 */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = SYNC_BATCH)
    public static void deathReentryCooldownRejectsGatewayAndWebUiEnterUntilExpired(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        EmbeddedChannel channel = channelOf(player);
        drainFeedbackPackets(channel);
        setMaximumMinerLevel(player);

        AbuseGuard guard = new AbuseGuard();
        PlayerAbuseState abuseState = new PlayerAbuseState();
        EconomyService economy = new EconomyService(
                SqliteEconomyLedger.openInMemory(), guard, ignored -> abuseState);
        long now = player.serverLevel().getGameTime();
        guard.applyDeathPenalty(abuseState, 42L, now);

        EntryGateway gateway = new EntryGateway(helper.getLevel().getServer());
        com.google.gson.JsonObject enterPayload = new com.google.gson.JsonObject();
        enterPayload.addProperty("difficulty", "easy");
        overrideEntryFee(Difficulty.EASY, 0L);
        try {
            helper.assertTrue(economy.isDeathReentryBlocked(player, -1L, now),
                    "死亡当刻全局再入冷却必须生效");
            helper.assertTrue(economy.isDeathReentryBlocked(player, -1L,
                            now + EconomyConstants.DEATH_REENTRY_COOLDOWN_TICKS - 1L),
                    "冷却满 1200 tick 前 1 tick 仍必须拦截");
            helper.assertFalse(economy.isDeathReentryBlocked(player, -1L,
                            now + EconomyConstants.DEATH_REENTRY_COOLDOWN_TICKS),
                    "满 1200 tick 后全局再入冷却必须放行");

            withEconomyService(economy, () -> {
                gateway.requestEnter(player, Difficulty.EASY, false);
                FeedbackPackets packets = drainFeedbackPackets(channel);
                TeleportResultS2C rejection = findTeleportResult(
                        packets.teleportResults(), GateResult.DEATH_REENTRY_COOLDOWN.reasonKey());
                helper.assertTrue(rejection != null
                                && rejection.resultEnum() == IMiningNetwork.TeleportResult.REJECTED_FULL,
                        "冷却内 requestEnter 必须发送 REJECTED_FULL + "
                                + GateResult.DEATH_REENTRY_COOLDOWN.reasonKey()
                                + ", observed=" + packets.teleportResults());
                helper.assertFalse(dataOf(player).hasFallback(),
                        "冷却拒绝不得写回退快照");
                helper.assertFalse(gateway.isEnterInFlight(player),
                        "冷却拒绝不得占在途互斥");

                String raw = MiningWebUiActions.ENTER.handle(player, enterPayload);
                com.google.gson.JsonObject webResult = com.google.gson.JsonParser.parseString(raw).getAsJsonObject();
                helper.assertFalse(webResult.get("accepted").getAsBoolean(),
                        "冷却内 WebUI mining.enter 必须同步拒绝");
                helper.assertTrue(GateResult.DEATH_REENTRY_COOLDOWN.name()
                                .equals(webResult.get("reasonCode").getAsString()),
                        "reasonCode 应为 DEATH_REENTRY_COOLDOWN, 实得 " + webResult.get("reasonCode"));
                helper.assertTrue(GateResult.DEATH_REENTRY_COOLDOWN.reasonKey()
                                .equals(webResult.get("reasonKey").getAsString()),
                        "reasonKey 应复用 GateResult, 实得 " + webResult.get("reasonKey"));
            });
        } finally {
            clearEntryFeeOverride(Difficulty.EASY);
            dataOf(player).clearMiningState();
            removePlayer(player);
        }
        helper.succeed();
    }

    /** mine-instance-04: 两名玩家并发进入同一共享实例推进至 AWAIT_CHUNKS, A 断线回滚不得撤掉 B 共用的出生区块票且 B 顺利传送。 */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY,
            batch = "entry_concurrent_rollback", timeoutTicks = ASYNC_TIMEOUT_TICKS)
    public static void concurrentEntryRollbackPreservesSharedSpawnTicketsAndLetsPeerEnter(GameTestHelper helper) {
        ServerPlayer playerA = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        ServerPlayer playerB = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        EmbeddedChannel channelA = channelOf(playerA);
        EmbeddedChannel channelB = channelOf(playerB);
        drainFeedbackPackets(channelA);
        drainFeedbackPackets(channelB);
        setMaximumMinerLevel(playerA);
        setMaximumMinerLevel(playerB);
        EconomyService economy = newTestEconomy();
        InstanceState target = requireFixedInstance(helper, Difficulty.EASY);
        int refsBefore = target.refCount();
        PlayerOrigin originA = PlayerOrigin.capture(playerA);
        PlayerOrigin originB = PlayerOrigin.capture(playerB);
        EntryGateway gateway = new EntryGateway(helper.getLevel().getServer());
        Runnable cleanup = () -> {
            clearEntryFeeOverride(Difficulty.EASY);
            withEconomyService(economy, () -> {
                if (playerA.server.getPlayerList().getPlayer(playerA.getUUID()) != null) {
                    cleanupPlayer(playerA, gateway, originA);
                }
                if (playerB.server.getPlayerList().getPlayer(playerB.getUUID()) != null) {
                    cleanupPlayer(playerB, gateway, originB);
                }
            });
            if (target.playerSet().isEmpty() && ChunkServices.isReady()) {
                ChunkServices.ticketService().releaseAll(target.instanceId());
            }
            MiningYieldProbe.clear();
        };
        MiningYieldProbe.clear();
        if (target.playerSet().isEmpty() && ChunkServices.isReady()) {
            ChunkServices.ticketService().releaseAll(target.instanceId());
        }

        boolean ticketsAfterARollback;
        boolean peerEnteredImmediately;
        overrideEntryFee(Difficulty.EASY, 0L);
        try {
            withEconomyService(economy, () -> {
                gateway.requestEnter(playerA, Difficulty.EASY, false);
                gateway.requestEnter(playerB, Difficulty.EASY, false);
                // 第 1 tick: 两名玩家均从 AWAIT_READY 进入 AWAIT_CHUNKS 并共用同一组出生 3x3 强加载票。
                gateway.tick();
            });
            helper.assertTrue(ChunkServices.ticketService().hasTickets(target.instanceId()),
                    "前置条件: 两名并发入场者进入 AWAIT_CHUNKS 后目标实例必须持有出生区块强加载票");

            // A 断线后推进 1 tick: A 触发 rollback, 但 B 仍在 pending 中共用这组出生区块票, 不得被撤空。
            removePlayer(playerA);
            withEconomyService(economy, gateway::tick);
            ticketsAfterARollback = ChunkServices.ticketService().hasTickets(target.instanceId());
            FeedbackPackets immediateB = drainFeedbackPackets(channelB);
            peerEnteredImmediately = findMessage(immediateB.systemMessages(), ENTERED_MESSAGE_KEY) != null;
        } catch (RuntimeException | Error failure) {
            cleanup.run();
            throw failure;
        }

        if (!ticketsAfterARollback) {
            cleanup.run();
            helper.fail("mine-instance-04: 并发入场者 A 断线回滚不得撤掉同实例 B 共用的出生区块强加载票");
            return;
        }

        Runnable verifyBEntered = () -> {
            long instanceB = dataOf(playerB).currentInstanceId();
            ResourceKey<Level> dimensionB = playerB.level().dimension();
            int refsDuring = target.refCount();
            cleanup.run();
            int refsAfterCleanup = target.refCount();

            helper.assertTrue(instanceB == target.instanceId()
                            && MiningConstants.MINING_LEVEL.equals(dimensionB),
                    "并发入场者 B 必须在 A 回滚后顺利完成传送; instanceId=" + instanceB
                            + " dimension=" + dimensionB.location());
            helper.assertTrue(refsDuring == refsBefore + 1 && refsAfterCleanup == refsBefore,
                    "仅 B 成功入场时 refCount 应恰好 +1 且清理还原; before=" + refsBefore
                            + " during=" + refsDuring + " after=" + refsAfterCleanup);
            helper.succeed();
        };

        if (peerEnteredImmediately) {
            verifyBEntered.run();
            return;
        }

        pumpUntilMessage(helper, channelB, ENTERED_MESSAGE_KEY, MAX_PUMP_ATTEMPTS,
                () -> withEconomyService(economy, gateway::tick),
                (message, teleportResults) -> verifyBEntered.run(), cleanup);
    }

    private static EconomyService newTestEconomy() {
        Map<UUID, PlayerAbuseState> states = new HashMap<>();
        return new EconomyService(
                SqliteEconomyLedger.openInMemory(),
                new AbuseGuard(),
                id -> states.computeIfAbsent(id, ignored -> new PlayerAbuseState()));
    }

    private static void withEconomyService(EconomyService economy, Runnable action) {
        var previous = EconomyServices.isRegistered() ? EconomyServices.economyService() : null;
        EconomyServices.registerEconomyService(economy);
        try {
            action.run();
        } finally {
            if (previous == null) {
                EconomyServices.reset();
            } else {
                EconomyServices.registerEconomyService(previous);
            }
        }
    }

    private static void cleanupPlayer(ServerPlayer player, EntryGateway gateway, PlayerOrigin origin) {
        IMiningPlayerData data = dataOf(player);
        long instanceId = data.currentInstanceId();
        if (instanceId != IMiningPlayerData.NO_INSTANCE) {
            if (!new EntrySystem().leaveToFallback(player)) {
                throw new IllegalStateException("failed to leave active mining instance " + instanceId);
            }
        } else {
            player.teleportTo(origin.level(), origin.x(), origin.y(), origin.z(), origin.yRot(), origin.xRot());
        }
        removePlayer(player);
        // 若测试因等待目标消息超时而仍有 PendingEnter, 摘出 PlayerList 后再推进一次会走断线回滚并释放票。
        gateway.tick();
    }

    private static InstanceState requireFixedInstance(GameTestHelper helper, Difficulty difficulty) {
        InstanceState target = MiningWebUiActions.fixedInstanceFor(difficulty);
        if (target == null) {
            helper.fail("missing resident instance for difficulty " + difficulty);
            throw new IllegalStateException("unreachable: helper.fail already threw");
        }
        return target;
    }

    private static IMiningPlayerData dataOf(ServerPlayer player) {
        return MiningCapabilities.get(player).orElseThrow(
                () -> new IllegalStateException("mock player has no mining capability"));
    }

    private static void setMaximumMinerLevel(ServerPlayer player) {
        dataOf(player).jobProgress(JobId.MINER).setLevel(MinerConstants.MAX_LEVEL);
    }

    private static EmbeddedChannel channelOf(ServerPlayer player) {
        return (EmbeddedChannel) player.connection.connection.channel();
    }

    private static List<SystemMessage> drainSystemMessages(EmbeddedChannel channel) {
        return drainFeedbackPackets(channel).systemMessages();
    }

    private static FeedbackPackets drainFeedbackPackets(EmbeddedChannel channel) {
        int teleportResultDiscriminator = teleportResultDiscriminator();
        List<SystemMessage> systemMessages = new ArrayList<>();
        List<TeleportResultS2C> teleportResults = new ArrayList<>();
        Object outbound;
        while ((outbound = channel.readOutbound()) != null) {
            try {
                if (outbound instanceof ClientboundSystemChatPacket packet) {
                    Component content = packet.content();
                    if (content.getContents() instanceof TranslatableContents translatable) {
                        systemMessages.add(new SystemMessage(translatable.getKey(), translatable.getArgs()));
                    }
                } else if (outbound instanceof ClientboundCustomPayloadPacket payload
                        && MAIN_CHANNEL.equals(payload.getIdentifier())) {
                    FriendlyByteBuf copy = new FriendlyByteBuf(payload.getData().copy());
                    try {
                        int discriminator = copy.readVarInt();
                        if (discriminator == teleportResultDiscriminator) {
                            teleportResults.add(TeleportResultS2C.decode(copy));
                        }
                    } finally {
                        copy.release();
                    }
                }
            } finally {
                ReferenceCountUtil.release(outbound);
            }
        }
        return new FeedbackPackets(List.copyOf(systemMessages), List.copyOf(teleportResults));
    }

    /**
     * 向真实通道问 TeleportResultS2C 的 discriminator: 编一条探针消息, 取 SimpleChannel 写在包体最前面的那个字节。
     *
     * 不写死注册序号: discriminator 就是 {@link MiningNetwork#register} 里 registerMessage 的调用次序, 在
     * TeleportResultS2C 之前增删任何一个包都会让写死的数错位, 而错位的表现不是报错, 是 drainFeedbackPackets
     * 一条下行都解不出来、断言以 "observed=[]" 失败 (F087 删掉原本排在 0 位的 SelectZoneC2S 时就撞过一次)。
     * 探针只写进本地缓冲, 不经过玩家的连接。
     */
    private static int teleportResultDiscriminator() {
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            MiningNetwork.CHANNEL.encodeMessage(new TeleportResultS2C((byte) 0, -1L, -1, ""), buf);
            return buf.readUnsignedByte();
        } finally {
            buf.release();
        }
    }

    private static SystemMessage findMessage(List<SystemMessage> messages, String expectedKey) {
        return messages.stream()
                .filter(message -> expectedKey.equals(message.key()))
                .findFirst()
                .orElse(null);
    }

    private static TeleportResultS2C findTeleportResult(
            List<TeleportResultS2C> results, String expectedReasonKey) {
        return results.stream()
                .filter(result -> expectedReasonKey.equals(result.reasonKey()))
                .findFirst()
                .orElse(null);
    }

    private static void removePlayer(ServerPlayer player) {
        player.server.getPlayerList().remove(player);
    }

    private record PlayerOrigin(ServerLevel level, ResourceKey<Level> dimension,
                                double x, double y, double z, float yRot, float xRot) {

        private static PlayerOrigin capture(ServerPlayer player) {
            return new PlayerOrigin(player.serverLevel(), player.level().dimension(),
                    player.getX(), player.getY(), player.getZ(), player.getYRot(), player.getXRot());
        }
    }

    private record SystemMessage(String key, Object[] args) {
    }

    private record FeedbackPackets(
            List<SystemMessage> systemMessages,
            List<TeleportResultS2C> teleportResults) {
    }

    // ============================================================
    // 入场费的测试替身 (不碰文件型配置)
    // ============================================================

    /**
     * 本批用例覆盖入场费的取值, 但<b>严禁直接改 {@code MiningServerConfig.ENTRY_FEE_*}</b>。
     *
     * 那条路踩过一次: ForgeConfigSpec 的 set 只改内存, 而 NightConfig 的自动保存会在任意时刻把当前内存值
     * 刷进 world/serverconfig/*.toml。用例在 finally 里恢复了内存值, 却挡不住恢复<b>之前</b>那一次自动保存
     * —— 磁盘上留下 entryFeeEasy=90, 下一轮启动带着这个值跑, 于是另一个文件里两条与入场费无关的用例
     * (miningEnterRejectsMissingAndUnknownDifficulty / ...WhenAlreadyInsideAnInstance) 集体红掉, 且症状与
     * 病因隔着一整个 run。
     *
     * 改走 {@code MiningServices.registerConfig} 这个门面: 装一个把 entryFee 拦下、其余全部委派给真实配置的
     * 代理。全程只在内存里, 没有任何东西会被写进存档。
     */
    private static final Map<Difficulty, Long> ENTRY_FEE_OVERRIDES = new EnumMap<>(Difficulty.class);

    private static IMiningConfig delegateConfig;

    private static long currentEntryFee(Difficulty difficulty) {
        return MiningServices.config().entryFee(difficulty);
    }

    /**
     * 撤掉覆盖, 让该难度重新走真实配置。
     *
     * 必须是"撤掉"而不是"设回旧值": 代理只要还持有这个键就会一直遮住真实配置, 于是别处那些直接改
     * {@code MiningServerConfig.ENTRY_FEE_*} 的用例 (如 MiningWebUiGameTests 的实时入场费映射) 会读到
     * 本批用例最后写进去的那个数, 而不是它们自己设的值。
     */
    private static void clearEntryFeeOverride(Difficulty difficulty) {
        ENTRY_FEE_OVERRIDES.remove(difficulty);
    }

    /** 安装 (或更新) 入场费覆盖值。首次调用时把真实配置包进代理并注册回门面。 */
    private static void overrideEntryFee(Difficulty difficulty, long fee) {
        if (delegateConfig == null) {
            IMiningConfig real = MiningServices.config();
            delegateConfig = real;
            IMiningConfig proxy = (IMiningConfig) Proxy.newProxyInstance(
                    IMiningConfig.class.getClassLoader(),
                    new Class<?>[] { IMiningConfig.class },
                    (unusedProxy, method, args) -> {
                        if ("entryFee".equals(method.getName()) && args != null && args.length == 1) {
                            Difficulty asked = (Difficulty) args[0];
                            Long override = ENTRY_FEE_OVERRIDES.get(asked);
                            if (override != null) {
                                return override;
                            }
                        }
                        return method.invoke(delegateConfig, args);
                    });
            MiningServices.registerConfig(proxy);
        }
        ENTRY_FEE_OVERRIDES.put(difficulty, fee);
    }

}
