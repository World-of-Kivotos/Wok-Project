package com.miningdim.entry;

import com.miningdim.chunk.ChunkServices;
import com.miningdim.chunk.IChunkTicketService;
import com.miningdim.core.Difficulty;
import com.miningdim.core.GenState;
import com.miningdim.core.InstanceState;
import com.miningdim.core.InstanceLimitException;
import com.miningdim.core.MiningConstants;
import com.miningdim.core.MiningServices;
import com.miningdim.core.RegionBox;
import com.miningdim.economy.Currency;
import com.miningdim.economy.EconomyServices;
import com.miningdim.job.JobId;
import com.miningdim.job.JobServices;
import com.miningdim.job.miner.MinerLevelGate;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 入场流程编排 (设计文档 14.2 / 14.3, Critical 防虚空)。完整链路全程主线程编排:
 *  1 gateCheck 难度门控 (14.4) -> 2 snapshotFallback 写 Capability (14.2) -> 3 allocate 实例 ->
 *  4 awaitReady (生成中等待, 监听 genState) -> 5 force-load spawn 周边区块 (14.3) ->
 *  6 awaitChunksLoaded (确认 FULL 再传送, 防虚空) -> 7 经 ISpawnService.findSpawn 取安全出生点 (池 + 占用 TTL) ->
 *  8 按 PendingEnter 捕获的报价扣费 -> 9 写 currentInstanceId / danger / spawnFreeze ->
 *  10 onPlayerEnter (refCount++ / active=true) -> 11 主线程 teleportTo -> 12 成功反馈并启动收益探针。
 *
 * 步骤 4-6 是防掉虚空核心: 绝不在 genState 非 READY 或区块未 FULL 时传送。等待与轮询经 {@link #tick}
 * 每服务端 tick 推进, 不阻塞主线程; 超时/竞态 (RESETTING/断线) 回滚 force ticket 并提示。
 *
 * 在途互斥 (C-88): 步骤 1-12 跨若干 tick, 而"我在哪个实例"要到步骤 9 才写进 Capability, 所以那个字段
 * 挡不住同一玩家在完成前发出的第二个请求。互斥的真值是本类按 UUID 持有的 {@link EnterClaim} 在途意图,
 * 从步骤 1 通过后一直持到该请求终结 (成功 / 回滚 / 超时) 为止。
 *
 * 异常契约 (C9): allocate 超上限抛 {@link InstanceLimitException}, 在本类 requestEnter 的 future 回调里
 * 兜底转玩家提示 (本类即入口层之一)。其余世界写异常自然冒泡。
 */
public final class EntryGateway {

    private static final Logger LOGGER = LoggerFactory.getLogger("miningdim/entry");
    private static final String INSUFFICIENT_FUNDS_ACTIONBAR_KEY =
            "message.miningdim.gate.insufficient_funds_actionbar";

    // ---- 14.4 等级门槛: 改为委派矿工职业等级 (MinerLevelGate), 不再用原版经验等级常量 (见 gateCheck)。 ----

    // ---- 14.3 force-load 等待 (PENDING; 取设计文档建议) ----
    /** awaitChunksLoaded 最大等待 tick (默认 200 = 10s)。 */
    private static final int CHUNK_WAIT_TIMEOUT_TICKS = 200;
    /** spawn 周边强加载半径 (区块, 14.3 取 3x3 起步; 至少覆盖中心列所在区块)。 */
    private static final int SPAWN_FORCE_RADIUS_CHUNKS = 1;
    /**
     * 等 allocate 兑现的在途意图上限 (7200 = 6 分钟)。这段窗口的量级不是区块等待而是整场实例重置:
     * 目标实例处于 RESETTING 期间 allocate 会挂进 InstanceManager 的等待表 (InstanceManager 第 554 行注释
     * 记的就是这条刻意设计的兑现路径), 要等 slideRegion 置回 READY 才兑现, 而 ResetJob 给 REGEN 阶段的上限
     * 本身就是 6000 tick。所以这个上限兜的不是"重置慢", 而是 future 永不兑现的病态情形 —— 例如 ResetJob
     * 超时收尾只把 genState 置 FAILED, 并不排空那张等待表。取 REGEN 上限再留两成余量。
     */
    private static final int ALLOCATE_WAIT_TIMEOUT_TICKS = 7200;

    // ---- 11.7 出生冻结 ----
    private static final int SPAWN_FREEZE_TICKS = 200;

    /** 入场推进阶段 (14.2 步骤 4/6)。 */
    private enum Phase {
        AWAIT_READY,
        AWAIT_CHUNKS
    }

    /** 一次进行中的入场任务 (玩家 + 代次 + 目标实例 + 阶段 + 计时)。 */
    private static final class PendingEnter {
        final UUID playerId;
        final long claimId;
        final long instanceId;
        final Difficulty difficulty;
        final long entryFee;
        Phase phase;
        int waitedTicks;
        Set<Long> forcedChunks;

        PendingEnter(UUID playerId, long claimId, long instanceId, Difficulty difficulty, long entryFee) {
            this.playerId = playerId;
            this.claimId = claimId;
            this.instanceId = instanceId;
            this.difficulty = difficulty;
            this.entryFee = entryFee;
            this.phase = Phase.AWAIT_READY;
            this.waitedTicks = 0;
        }
    }

    /**
     * 一名玩家的在途入场意图。{@code claimId} 是单调递增的代次号: 完成侧拿它与当前持有者比对, 就能分辨
     * "这条链还是我"与"我这条已经被超时清理、现在的是另一次请求"。{@code registered} 区分两段窗口 ——
     * false 表示还在等 allocate 兑现 (无 PendingEnter, 由 {@link #expireStaleClaims} 兜底), true 表示已交给
     * 相位机, 释放由 {@link #tick} 在任务终结时负责。
     */
    private static final class EnterClaim {
        final long claimId;
        final long claimedAtTick;
        boolean registered;

        EnterClaim(long claimId, long claimedAtTick) {
            this.claimId = claimId;
            this.claimedAtTick = claimedAtTick;
        }
    }

    private final MinecraftServer server;
    private final List<PendingEnter> pending = new ArrayList<>();
    private final Map<UUID, EnterClaim> inFlight = new HashMap<>();
    private long nextClaimId = 1L;

    public EntryGateway(MinecraftServer server) {
        if (server == null) {
            throw new IllegalArgumentException("server must not be null");
        }
        this.server = server;
    }

    /**
     * 玩家发起进入 (命令/GUI/传送门入口统一汇聚到此)。同步部分: 门控 -> 写回退态 -> allocate;
     * allocate 的 future 在主线程回调里登记 PendingEnter, 由 tick 推进后续 force-load 与传送。
     *
     * @param player     发起者
     * @param difficulty 目标难度
     * @param reseed     true=换新图入口; 本次入场分配复用 InstanceManager 既有语义, reseed 仅透传日志与未来扩展。
     */
    public void requestEnter(ServerPlayer player, Difficulty difficulty, boolean reseed) {
        long entryFee = MiningServices.config().entryFee(difficulty);
        GateResult gate = gateCheck(player, difficulty, entryFee);
        if (!gate.passed()) {
            if (gate == GateResult.INSUFFICIENT_FUNDS) {
                sendInsufficientFundsFeedback(player, -1L, entryFee);
                return;
            }
            MiningServices.network().sendTeleportResult(
                    player, com.miningdim.core.IMiningNetwork.TeleportResult.REJECTED_FULL,
                    -1L, -1, gate.reasonKey());
            return;
        }

        IMiningPlayerData data = MiningCapabilities.get(player).orElseThrow(
                () -> new IllegalStateException("player has no mining capability: " + player.getGameProfile().getName()));
        // 已在某实例内则拒绝重复进入 (避免叠加 currentInstanceId / 回退态被覆盖)。
        if (data.currentInstanceId() != IMiningPlayerData.NO_INSTANCE) {
            MiningServices.network().sendTeleportResult(
                    player, com.miningdim.core.IMiningNetwork.TeleportResult.ERROR,
                    data.currentInstanceId(), -1, "message.miningdim.enter.already_inside");
            return;
        }

        // 上面那道门读的 currentInstanceId 要到 completeEnter 才写, 两者之间隔着 allocate 与至少两个相位
        // tick。第二个请求在这段窗口里同样看到 NO_INSTANCE, 于是会走完整条链: 再扣一次入场费、再 refCount++、
        // 再 MiningYieldProbe.start —— 最后那句的重复断言会从无捕获的 onServerTick 逃逸, 与本文件 completeEnter
        // 注释记录的那次崩溃同形状 (tick 崩 -> 关服 -> 看门狗)。故按 UUID 在这里就把在途意图锁住。
        UUID playerId = player.getUUID();
        if (inFlight.containsKey(playerId)) {
            MiningServices.network().sendTeleportResult(
                    player, com.miningdim.core.IMiningNetwork.TeleportResult.ERROR,
                    -1L, -1, "message.miningdim.enter.already_entering");
            return;
        }
        long claimId = nextClaimId++;
        inFlight.put(playerId, new EnterClaim(claimId, server.getTickCount()));

        // 14.2 步骤 2: 记录进入前现场到 Capability。
        data.snapshotFallback(player.level().dimension(), player.blockPosition(),
                player.gameMode.getGameModeForPlayer());

        // 14.2 步骤 3: 分配实例。allocate 可能立即异常完成 (REJECT 超上限) 或入队 (QUEUE)。
        MiningServices.instanceManager().allocate(player, difficulty).whenComplete((inst, err) ->
                // 回到主线程登记 (CompletableFuture 可能在工作线程兑现)。
                server.execute(() -> onAllocateComplete(playerId, claimId, difficulty, entryFee, reseed, inst, err)));
    }

    /** 该玩家是否有一次尚未终结的入场请求 (面板受理回执据此与权威路径给出同一个拒绝原因)。 */
    boolean isEnterInFlight(ServerPlayer player) {
        return inFlight.containsKey(player.getUUID());
    }

    /** allocate 兑现回调 (主线程): 异常 -> 提示; 成功 -> 登记 PendingEnter 进入 force-load 推进。 */
    private void onAllocateComplete(UUID playerId, long claimId, Difficulty difficulty, long entryFee, boolean reseed,
                                    InstanceState inst, Throwable err) {
        ServerPlayer player = server.getPlayerList().getPlayer(playerId);
        if (err != null) {
            releaseClaim(playerId, claimId);
            // C9: 入口层兜底捕获 allocate 异常转提示, 不让其逃逸吞没。
            Throwable cause = (err instanceof java.util.concurrent.CompletionException && err.getCause() != null)
                    ? err.getCause() : err;
            if (player != null) {
                if (cause instanceof InstanceLimitException limit) {
                    com.miningdim.core.IMiningNetwork.TeleportResult res =
                            limit.reason() == InstanceLimitException.Reason.GLOBAL_CAP
                                    ? com.miningdim.core.IMiningNetwork.TeleportResult.REJECTED_FULL
                                    : com.miningdim.core.IMiningNetwork.TeleportResult.QUEUED;
                    MiningServices.network().sendTeleportResult(player, res, -1L, -1,
                            "message.miningdim.enter.cap_" + limit.reason().name().toLowerCase());
                } else {
                    MiningServices.network().sendTeleportResult(player,
                            com.miningdim.core.IMiningNetwork.TeleportResult.ERROR, -1L, -1,
                            "message.miningdim.enter.alloc_failed");
                    LOGGER.warn("[miningdim] allocate failed for {}: {}", playerId, cause.toString());
                }
            }
            return;
        }
        if (player == null) {
            // 玩家在分配期间断线 (14.3 竞态): 不登记, 不改 playerSet。
            releaseClaim(playerId, claimId);
            return;
        }
        EnterClaim claim = inFlight.get(playerId);
        if (claim == null || claim.claimId != claimId) {
            // 本次请求的在途代次已被超时清理 (allocate 迟兑现), 现在的持有者是另一次请求: 再登记就又成了两条链。
            LOGGER.debug("[miningdim] dropping stale allocate result for {} (claim {})", playerId, claimId);
            return;
        }
        if (EconomyServices.isRegistered()
                && EconomyServices.economyService().isDeathReentryBlocked(
                        player, inst.instanceId(), player.serverLevel().getGameTime())) {
            releaseClaim(playerId, claimId);
            MiningServices.network().sendTeleportResult(
                    player, com.miningdim.core.IMiningNetwork.TeleportResult.REJECTED_FULL,
                    inst.instanceId(), -1, GateResult.DEATH_REENTRY_COOLDOWN.reasonKey());
            return;
        }
        claim.registered = true;
        LOGGER.debug("[miningdim] player {} allocated instance {} (reseed={})", playerId, inst.instanceId(), reseed);
        pending.add(new PendingEnter(playerId, claimId, inst.instanceId(), difficulty, entryFee));
    }

    /** 每服务端 tick 推进所有进行中的入场 (14.2 步骤 4-8)。主线程。 */
    public void tick() {
        if (pending.isEmpty() && inFlight.isEmpty()) {
            return;
        }
        Iterator<PendingEnter> it = pending.iterator();
        while (it.hasNext()) {
            PendingEnter pe = it.next();
            if (advance(pe)) {
                it.remove();
                // 任务终结的唯一出口都汇聚在这里, 所以互斥的释放也只写这一处, 不散落进各条回滚分支。
                releaseClaim(pe.playerId, pe.claimId);
            }
        }
        expireStaleClaims();
    }

    /** 按代次释放在途互斥; 代次不符说明该请求早已终结, 不得误删现任持有者。 */
    private void releaseClaim(UUID playerId, long claimId) {
        EnterClaim claim = inFlight.get(playerId);
        if (claim != null && claim.claimId == claimId) {
            inFlight.remove(playerId);
        }
    }

    /**
     * 清理迟迟等不到 allocate 兑现的在途意图。目标实例仍在生成或重置时 allocate 的 future 会被挂进
     * InstanceManager 的等待表, 那张表一直不排空就永不兑现; 不给这段窗口设上限, 互斥本身会把玩家永久挡在
     * 门外。上限取 {@link #ALLOCATE_WAIT_TIMEOUT_TICKS} 而不是区块等待那个: 正常重置期间的挂起是合法排队,
     * 必须等得起, 用 10 秒封顶会把"排队等兑现"退化成必然失败。
     * 已登记进相位机的那一段不在此列, 它有自己的 CHUNK_WAIT_TIMEOUT_TICKS 计时。
     */
    private void expireStaleClaims() {
        long now = server.getTickCount();
        Iterator<Map.Entry<UUID, EnterClaim>> it = inFlight.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, EnterClaim> entry = it.next();
            EnterClaim claim = entry.getValue();
            if (claim.registered || now - claim.claimedAtTick <= ALLOCATE_WAIT_TIMEOUT_TICKS) {
                continue;
            }
            it.remove();
            ServerPlayer player = server.getPlayerList().getPlayer(entry.getKey());
            if (player != null) {
                MiningServices.network().sendTeleportResult(player,
                        com.miningdim.core.IMiningNetwork.TeleportResult.REJECTED_GENERATING,
                        -1L, -1, "message.miningdim.enter.gen_timeout");
                player.sendSystemMessage(Component.translatable("message.miningdim.enter.gen_timeout"));
            }
        }
    }

    /** 推进单个入场; 返回 true 表示该任务终结 (成功传送 / 失败回滚), 应从队列移除。 */
    private boolean advance(PendingEnter pe) {
        ServerPlayer player = server.getPlayerList().getPlayer(pe.playerId);
        if (player == null) {
            // 14.3 竞态: 等待期间玩家断线, 取消入场, 撤 force ticket。
            rollback(pe);
            return true;
        }
        InstanceState inst = MiningServices.instanceManager().byId(pe.instanceId).orElse(null);
        if (inst == null) {
            // 14.3 竞态: 实例被 GC/重置销毁。
            notifyAndRollback(pe, player,
                    com.miningdim.core.IMiningNetwork.TeleportResult.REJECTED_GENERATING,
                    "message.miningdim.enter.instance_gone");
            return true;
        }
        // 14.3 竞态: 等待期间实例进入 RESETTING (被运维重置), 中止入场。
        if (inst.genState() == GenState.RESETTING) {
            notifyAndRollback(pe, player,
                    com.miningdim.core.IMiningNetwork.TeleportResult.REJECTED_GENERATING,
                    "message.miningdim.enter.resetting");
            return true;
        }

        pe.waitedTicks++;

        switch (pe.phase) {
            case AWAIT_READY -> {
                if (!inst.genState().isEnterable()) {
                    if (pe.waitedTicks > CHUNK_WAIT_TIMEOUT_TICKS) {
                        notifyAndRollback(pe, player,
                                com.miningdim.core.IMiningNetwork.TeleportResult.REJECTED_GENERATING,
                                "message.miningdim.enter.gen_timeout");
                        return true;
                    }
                    return false; // 继续等待生成完成
                }
                // 生成就绪: 申请 spawn 周边 ticking force-load, 进入区块就绪等待。
                if (!ChunkServices.isReady()) {
                    return false; // 维度尚未绑定 (极早期), 下 tick 重试
                }
                IChunkTicketService tickets = ChunkServices.ticketService();
                BlockPos center = regionCenter(inst);
                pe.forcedChunks = tickets.chunksAround(center, SPAWN_FORCE_RADIUS_CHUNKS);
                tickets.ensureTicking(inst, pe.forcedChunks);
                pe.phase = Phase.AWAIT_CHUNKS;
                pe.waitedTicks = 0;
                return false;
            }
            case AWAIT_CHUNKS -> {
                IChunkTicketService tickets = ChunkServices.ticketService();
                if (!tickets.areChunksLoaded(pe.forcedChunks)) {
                    if (pe.waitedTicks > CHUNK_WAIT_TIMEOUT_TICKS) {
                        notifyAndRollback(pe, player,
                                com.miningdim.core.IMiningNetwork.TeleportResult.ERROR,
                                "message.miningdim.enter.chunk_timeout");
                        return true;
                    }
                    return false; // 继续等待区块 FULL
                }
                // 区块就绪: 解析安全出生点并传送 (14.2 步骤 7-12)。
                completeEnter(pe, player, inst);
                return true;
            }
            default -> {
                return true;
            }
        }
    }

    /** 14.2 步骤 7-12: resolveSpawn 后扣费, 再写 Capability/refCount 并传送。 */
    private void completeEnter(PendingEnter pe, ServerPlayer player, InstanceState inst) {
        // 必须在传送【之前】取写 Capability: 跨维度 teleportTo 会令 Forge 在同 tick 内暂时失效玩家 capability 的
        // LazyOptional (实测崩因: 传送后立刻 get() 返 empty -> orElseThrow 抛 IllegalStateException -> 逃逸 onServerTick
        // 令主线程 tick 崩 -> 触发关服 -> 关服又卡死 60s 被 ServerHangWatchdog 判崩, 同时是僵尸进程根因)。
        // 故 currentInstanceId/danger/spawnFreeze 在传送前写 (cap 此刻有效), 传送置于最后。
        IMiningPlayerData data = MiningCapabilities.get(player).orElseThrow(
                () -> new IllegalStateException("player lost mining capability mid-enter: " + pe.playerId));

        // 完成侧复验代次: 登记到此处隔了至少两个 tick, 期间在途意图可能已被换代 (超时清理后玩家重新申请),
        // 或玩家已由别的路径落进某个实例。这一步之后就是扣费、refCount++、传送与探针启动这些不可回退的副作用,
        // 所以必须在这里而不是更晚判断该链是否仍然当代。
        EnterClaim claim = inFlight.get(pe.playerId);
        if (claim == null || claim.claimId != pe.claimId
                || data.currentInstanceId() != IMiningPlayerData.NO_INSTANCE) {
            LOGGER.warn("[miningdim] dropping stale enter for {} (claim {}, currentInstance {})",
                    pe.playerId, pe.claimId, data.currentInstanceId());
            notifyAndRollback(pe, player,
                    com.miningdim.core.IMiningNetwork.TeleportResult.ERROR,
                    "message.miningdim.enter.stale_request");
            return;
        }

        ServerLevel miningLevel = ChunkServices.ticketService().level();
        BlockPos spawn = MiningServices.spawnService().findSpawn(miningLevel, inst);

        // 余额门与此处可能相隔多个 tick, 所以必须按请求时快照的费用再次尝试扣款。费用是纯 sink,
        // 不转入任何玩家账户。免费配置必须短路, 因为货币层拒绝 amount <= 0。
        if (pe.entryFee > 0L
                && !EconomyServices.economyService().tryCharge(player, Currency.CREDIT, pe.entryFee)) {
            notifyInsufficientFundsAndRollback(pe, player, pe.entryFee);
            return;
        }

        data.setCurrentInstanceId(inst.instanceId());
        // 11.7 出生冻结 + danger 初始化 (entry 仅置初值, 第十章评估据此钳制)。
        data.setDanger(0.0f);
        data.setSpawnFreezeUntil(miningLevel.getGameTime() + SPAWN_FREEZE_TICKS);

        // refCount++ 与 active 由 InstanceManager 统一维护 (12.6)。
        MiningServices.instanceManager().onPlayerEnter(inst.instanceId(), player);

        // 主线程跨维度传送置于最后 (区块已 FULL 强加载, 不会掉虚空); cap 已在传送前写好, 不受传送期失效影响。
        player.teleportTo(miningLevel, spawn.getX() + 0.5, spawn.getY(), spawn.getZ() + 0.5,
                player.getYRot(), player.getXRot());

        MiningServices.network().sendTeleportResult(player,
                com.miningdim.core.IMiningNetwork.TeleportResult.SUCCESS, inst.instanceId(), -1, null);
        // R5: 进入成功后给玩家发一条聊天提示 (难度名 + /mining leave 退出指引), translatable。
        player.sendSystemMessage(Component.translatable("message.miningdim.enter.entered_hint",
                Component.translatable("difficulty.miningdim." + inst.difficulty().configName())));
        if (inst.difficulty() == Difficulty.HARD) {
            player.sendSystemMessage(Component.translatable("message.miningdim.enter.hard_death_drops")
                    .withStyle(ChatFormatting.RED));
        }
        LOGGER.info("[miningdim] player {} entered instance {} at {}", pe.playerId, inst.instanceId(), spawn);
        MiningYieldProbe.start(player, pe.difficulty);
    }

    /** region 几何中心 (XZ), Y 取 region 全高上界附近, 供 force-load 圆心。 */
    private BlockPos regionCenter(InstanceState inst) {
        RegionBox box = inst.regionBox();
        return new BlockPos(box.originX() + box.sizeX() / 2,
                MiningConstants.REGION_FULL_MAX_WORLD_Y,
                box.originZ() + box.sizeZ() / 2);
    }

    /**
     * 14.4 难度门控: 按矿工职业等级门槛 (Easy L1 / Medium L4 / Hard L8, 见 {@link MinerLevelGate})。
     * 集成阶段裁决 (Miner_Job_DesignSpec 第八章): 门槛口径从原版经验等级 (experienceLevel) 改为矿工职业等级,
     * 经职业框架门面 {@link com.miningdim.job.JobServices#jobService()} 读取; 数值表权威在 MinerLevelGate。
     */
    private GateResult gateCheck(ServerPlayer player, Difficulty difficulty, long entryFee) {
        int minerLevel = JobServices.jobService().level(player, JobId.MINER);
        if (!MinerLevelGate.canEnter(minerLevel, difficulty)) {
            return GateResult.LEVEL_TOO_LOW;
        }
        if (entryFee > 0L && EconomyServices.economyService().creditBalance(player) < entryFee) {
            return GateResult.INSUFFICIENT_FUNDS;
        }
        if (EconomyServices.isRegistered()
                && EconomyServices.economyService().isDeathReentryBlocked(
                        player, -1L, player.serverLevel().getGameTime())) {
            return GateResult.DEATH_REENTRY_COOLDOWN;
        }
        return GateResult.PASS;
    }

    private void sendInsufficientFundsFeedback(ServerPlayer player, long instanceId, long entryFee) {
        // TeleportResult 协议不承载翻译参数, actionbar 用无占位符专用键;
        // 精确差额另由 system chat 的带参数键告知玩家。
        MiningServices.network().sendTeleportResult(player,
                com.miningdim.core.IMiningNetwork.TeleportResult.REJECTED_FULL,
                instanceId, -1, INSUFFICIENT_FUNDS_ACTIONBAR_KEY);
        player.sendSystemMessage(Component.translatable(
                GateResult.INSUFFICIENT_FUNDS.reasonKey(), entryFeeShortfall(player, entryFee)));
    }

    private long entryFeeShortfall(ServerPlayer player, long entryFee) {
        return entryFee - EconomyServices.economyService().creditBalance(player);
    }

    private void notifyInsufficientFundsAndRollback(PendingEnter pe, ServerPlayer player, long entryFee) {
        rollback(pe);
        sendInsufficientFundsFeedback(player, pe.instanceId, entryFee);
    }

    /**
     * 失败回滚: 仅撤本任务独占的 force ticket (跳过仍被同 instanceId 其它 pending 引用的区块),
     * 避免共享实例上一人断线/超时撤掉并发入场者的出生区块强加载票。playerSet 此前未 add, 无需 remove (14.3)。
     */
    private void rollback(PendingEnter pe) {
        if (pe.forcedChunks == null || pe.forcedChunks.isEmpty() || !ChunkServices.isReady()) {
            return;
        }
        Set<Long> exclusive = new HashSet<>(pe.forcedChunks);
        for (PendingEnter other : pending) {
            if (other != pe && other.instanceId == pe.instanceId && other.forcedChunks != null) {
                exclusive.removeAll(other.forcedChunks);
                if (exclusive.isEmpty()) {
                    return;
                }
            }
        }
        ChunkServices.ticketService().releaseChunks(pe.instanceId, exclusive);
    }

    private void notifyAndRollback(PendingEnter pe, ServerPlayer player,
                                   com.miningdim.core.IMiningNetwork.TeleportResult result, String reasonKey) {
        rollback(pe);
        MiningServices.network().sendTeleportResult(player, result, pe.instanceId, -1, reasonKey);
        player.sendSystemMessage(Component.translatable(reasonKey));
    }
}
