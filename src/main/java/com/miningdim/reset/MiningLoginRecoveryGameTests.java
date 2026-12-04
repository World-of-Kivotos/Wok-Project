package com.miningdim.reset;

import com.miningdim.core.Difficulty;
import com.miningdim.core.GenState;
import com.miningdim.core.IInstanceManager;
import com.miningdim.core.InstanceState;
import com.miningdim.core.MiningConstants;
import com.miningdim.core.MiningServices;
import com.miningdim.core.RegionBox;
import com.miningdim.entry.EntrySystem;
import com.miningdim.entry.IMiningPlayerData;
import com.miningdim.entry.MiningCapabilities;
import com.miningdim.testutil.MockGameTestPlayers;
import com.mojang.authlib.GameProfile;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.util.UUID;

/**
 * gametest-health-02: 入场登录恢复 (14.6 情况 A/B/C) 与真实 {@code ResetSystem#evacuate} 回归用例。
 *
 * 复用既有 {@code entry} 批；每个用例使用随机 {@link GameProfile} 并经真实登出落盘 / 同 profile 重登
 * 触发 {@link EntrySystem#onPlayerLoggedIn}，{@code finally} 清理玩家、待撤离标记与实例在场集合。
 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class MiningLoginRecoveryGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "entry";

    private MiningLoginRecoveryGameTests() {
    }

    /** 情况 C (14.6): 实例存活且就绪, 但重登坐标位于 regionBox 外 -> 送回主世界回退点并清空矿山态。 */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void caseCOutsideRegionReloginReturnsToFallback(GameTestHelper helper) {
        MinecraftServer server = helper.getLevel().getServer();
        ServerLevel miningLevel = requireMiningLevel(helper, server);
        GameProfile profile = uniqueProfile("recover_c");
        BlockPos fallback = new BlockPos(17, 82, -23);
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper, profile);
        ServerPlayer relogged = null;
        InstanceState inst = null;
        GenState prevState = null;
        try {
            inst = obtainReadyHardInstance(player);
            prevState = inst.genState();
            inst.setGenState(GenState.READY);

            RegionBox box = inst.regionBox();
            int outX = box.originX() + box.sizeX() + 16;
            int outZ = box.originZ() + 8;
            helper.assertTrue(!box.contains(outX, outZ), "前提校验: 目标点必须位于 regionBox 外");

            player.teleportTo(miningLevel, outX + 0.5D, 80.0D, outZ + 0.5D, 0.0F, 0.0F);
            IMiningPlayerData data = MiningCapabilities.get(player).orElseThrow();
            data.snapshotFallback(Level.OVERWORLD, fallback, GameType.SURVIVAL);
            data.setCurrentInstanceId(inst.instanceId());

            MockGameTestPlayers.logout(player);
            player = null;

            relogged = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper, profile);
            IMiningPlayerData after = MiningCapabilities.get(relogged).orElseThrow();
            helper.assertTrue(relogged.level().dimension().equals(Level.OVERWORLD),
                    "情况 C 重登后必须在主世界回退维度, 实为 " + relogged.level().dimension().location());
            helper.assertTrue(relogged.blockPosition().equals(fallback),
                    "情况 C 重登后坐标必须等于回退点 " + fallback + ", 实为 " + relogged.blockPosition());
            helper.assertTrue(after.currentInstanceId() == IMiningPlayerData.NO_INSTANCE,
                    "情况 C 重登后 currentInstanceId 必须清为 NO_INSTANCE, 实为 " + after.currentInstanceId());
            helper.assertTrue(!inst.playerSet().contains(profile.getId()),
                    "情况 C 送回后不得留在实例 playerSet");
        } finally {
            cleanupPlayer(player, relogged, profile.getId(), inst, prevState);
        }
        helper.succeed();
    }

    /** 情况 B (14.6): 实例存活且就绪, 重登坐标位于 regionBox 内 -> 留在矿洞并恢复在场集合。 */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void caseBInsideRegionReloginRestoresPresence(GameTestHelper helper) {
        MinecraftServer server = helper.getLevel().getServer();
        ServerLevel miningLevel = requireMiningLevel(helper, server);
        GameProfile profile = uniqueProfile("recover_b");
        BlockPos fallback = new BlockPos(21, 80, -11);
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper, profile);
        ServerPlayer relogged = null;
        InstanceState inst = null;
        GenState prevState = null;
        try {
            inst = obtainReadyHardInstance(player);
            prevState = inst.genState();
            inst.setGenState(GenState.READY);

            RegionBox box = inst.regionBox();
            int inX = box.originX() + 8;
            int inZ = box.originZ() + 8;
            helper.assertTrue(box.contains(inX, inZ), "前提校验: 目标点必须位于 regionBox 内");

            player.teleportTo(miningLevel, inX + 0.5D, 80.0D, inZ + 0.5D, 0.0F, 0.0F);
            IMiningPlayerData data = MiningCapabilities.get(player).orElseThrow();
            data.snapshotFallback(Level.OVERWORLD, fallback, GameType.SURVIVAL);
            data.setCurrentInstanceId(inst.instanceId());
            MiningServices.instanceManager().onPlayerEnter(inst.instanceId(), player);
            helper.assertTrue(inst.playerSet().contains(profile.getId()), "登出前应在 playerSet 中");

            MockGameTestPlayers.logout(player);
            player = null;
            helper.assertTrue(!inst.playerSet().contains(profile.getId()), "登出后应先移出 playerSet");

            relogged = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper, profile);
            IMiningPlayerData after = MiningCapabilities.get(relogged).orElseThrow();
            helper.assertTrue(relogged.level().dimension().equals(MiningConstants.MINING_LEVEL),
                    "情况 B 重登后应留在矿洞维度, 实为 " + relogged.level().dimension().location());
            helper.assertTrue(inst.playerSet().contains(profile.getId()),
                    "情况 B 重登后必须恢复进实例 playerSet");
            helper.assertTrue(after.currentInstanceId() == inst.instanceId(),
                    "情况 B 重登后 currentInstanceId 应保持为 " + inst.instanceId() + ", 实为 " + after.currentInstanceId());
        } finally {
            cleanupPlayer(player, relogged, profile.getId(), inst, prevState);
        }
        helper.succeed();
    }

    /** 情况 A (14.6): PendingEvacuations 标记或无效 instanceId 重登 -> 均送回回退点并清除标记与矿山态。 */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void caseAPendingEvacuationAndMissingInstanceReturnToFallback(GameTestHelper helper) {
        MinecraftServer server = helper.getLevel().getServer();
        ServerLevel miningLevel = requireMiningLevel(helper, server);
        GameProfile markedProfile = uniqueProfile("recover_a1");
        GameProfile missingProfile = uniqueProfile("recover_a2");
        BlockPos fallback1 = new BlockPos(31, 81, -15);
        BlockPos fallback2 = new BlockPos(-19, 83, 27);
        ServerPlayer p1 = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper, markedProfile);
        ServerPlayer p1Relog = null;
        ServerPlayer p2 = null;
        ServerPlayer p2Relog = null;
        InstanceState inst = null;
        GenState prevState = null;
        try {
            inst = obtainReadyHardInstance(p1);
            prevState = inst.genState();
            inst.setGenState(GenState.READY);

            RegionBox box = inst.regionBox();
            int inX = box.originX() + 10;
            int inZ = box.originZ() + 10;

            // 子场景 1: 坐标在 region 内但被 PendingEvacuations 标记。
            p1.teleportTo(miningLevel, inX + 0.5D, 80.0D, inZ + 0.5D, 0.0F, 0.0F);
            IMiningPlayerData d1 = MiningCapabilities.get(p1).orElseThrow();
            d1.snapshotFallback(Level.OVERWORLD, fallback1, GameType.SURVIVAL);
            d1.setCurrentInstanceId(inst.instanceId());
            MockGameTestPlayers.logout(p1);
            p1 = null;

            PendingEvacuations.mark(markedProfile.getId());
            p1Relog = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper, markedProfile);
            IMiningPlayerData d1After = MiningCapabilities.get(p1Relog).orElseThrow();
            helper.assertTrue(p1Relog.level().dimension().equals(Level.OVERWORLD)
                            && p1Relog.blockPosition().equals(fallback1),
                    "待撤离标记重登必须送回回退点 " + fallback1 + ", 实为 " + p1Relog.level().dimension().location()
                            + " " + p1Relog.blockPosition());
            helper.assertTrue(!PendingEvacuations.isMarked(markedProfile.getId()),
                    "情况 A 送回后必须清除 PendingEvacuations 标记");
            helper.assertTrue(d1After.currentInstanceId() == IMiningPlayerData.NO_INSTANCE,
                    "情况 A 送回后 currentInstanceId 必须清为 NO_INSTANCE");
            helper.assertTrue(!inst.playerSet().contains(markedProfile.getId()),
                    "情况 A 送回后不得留在 playerSet");

            // 子场景 2: capability 指向不存在的 instanceId。
            long missingId = 999_999_991L;
            helper.assertTrue(MiningServices.instanceManager().byId(missingId).isEmpty(),
                    "前提校验: missingId 不得存在于 InstanceManager");
            p2 = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper, missingProfile);
            p2.teleportTo(miningLevel, inX + 0.5D, 80.0D, inZ + 0.5D, 0.0F, 0.0F);
            IMiningPlayerData d2 = MiningCapabilities.get(p2).orElseThrow();
            d2.snapshotFallback(Level.OVERWORLD, fallback2, GameType.SURVIVAL);
            d2.setCurrentInstanceId(missingId);
            MockGameTestPlayers.logout(p2);
            p2 = null;

            p2Relog = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper, missingProfile);
            IMiningPlayerData d2After = MiningCapabilities.get(p2Relog).orElseThrow();
            helper.assertTrue(p2Relog.level().dimension().equals(Level.OVERWORLD)
                            && p2Relog.blockPosition().equals(fallback2),
                    "无效 instanceId 重登必须送回回退点 " + fallback2 + ", 实为 " + p2Relog.blockPosition());
            helper.assertTrue(d2After.currentInstanceId() == IMiningPlayerData.NO_INSTANCE,
                    "无效 instanceId 重登后 currentInstanceId 必须清为 NO_INSTANCE");
        } finally {
            cleanupPlayer(p1, p1Relog, markedProfile.getId(), inst, prevState);
            cleanupPlayer(p2, p2Relog, missingProfile.getId(), null, null);
        }
        helper.succeed();
    }

    /** 真实 ResetSystem#evacuate: 在线玩家送回回退点清态离场, 离线 UUID 写入 PendingEvacuations 并移出 playerSet。 */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void resetServiceEvacuateMovesOnlinePlayerAndMarksOfflineUuid(GameTestHelper helper) {
        MinecraftServer server = helper.getLevel().getServer();
        ServerLevel miningLevel = requireMiningLevel(helper, server);
        GameProfile onlineProfile = uniqueProfile("evac_on");
        UUID offlineUuid = UUID.randomUUID();
        BlockPos fallback = new BlockPos(-29, 84, 13);
        ServerPlayer online = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper, onlineProfile);
        InstanceState inst = null;
        GenState prevState = null;
        try {
            inst = obtainReadyHardInstance(online);
            prevState = inst.genState();
            inst.setGenState(GenState.READY);

            RegionBox box = inst.regionBox();
            int inX = box.originX() + 12;
            int inZ = box.originZ() + 12;
            online.teleportTo(miningLevel, inX + 0.5D, 80.0D, inZ + 0.5D, 0.0F, 0.0F);
            IMiningPlayerData data = MiningCapabilities.get(online).orElseThrow();
            data.snapshotFallback(Level.OVERWORLD, fallback, GameType.SURVIVAL);
            data.setCurrentInstanceId(inst.instanceId());
            MiningServices.instanceManager().onPlayerEnter(inst.instanceId(), online);
            inst.playerSet().add(offlineUuid);

            MiningServices.resetService().evacuate(inst, server);

            IMiningPlayerData after = MiningCapabilities.get(online).orElseThrow();
            helper.assertTrue(online.level().dimension().equals(Level.OVERWORLD),
                    "evacuate 后在线玩家必须回到主世界, 实为 " + online.level().dimension().location());
            helper.assertTrue(online.blockPosition().equals(fallback),
                    "evacuate 后在线玩家坐标必须等于回退点 " + fallback + ", 实为 " + online.blockPosition());
            helper.assertTrue(after.currentInstanceId() == IMiningPlayerData.NO_INSTANCE,
                    "evacuate 后在线玩家 currentInstanceId 必须清为 NO_INSTANCE");
            helper.assertTrue(!inst.playerSet().contains(onlineProfile.getId()),
                    "evacuate 后在线玩家必须移出 playerSet");
            helper.assertTrue(PendingEvacuations.isMarked(offlineUuid),
                    "evacuate 后离线 UUID 必须写入 PendingEvacuations");
            helper.assertTrue(!inst.playerSet().contains(offlineUuid),
                    "evacuate 后离线 UUID 必须移出 playerSet");
        } finally {
            PendingEvacuations.clear(offlineUuid);
            if (inst != null) {
                inst.playerSet().remove(offlineUuid);
            }
            cleanupPlayer(online, null, onlineProfile.getId(), inst, prevState);
        }
        helper.succeed();
    }

    private static ServerLevel requireMiningLevel(GameTestHelper helper, MinecraftServer server) {
        ServerLevel miningLevel = server.getLevel(MiningConstants.MINING_LEVEL);
        helper.assertTrue(miningLevel != null, "矿洞维度必须已加载");
        return miningLevel;
    }

    private static InstanceState obtainReadyHardInstance(ServerPlayer player) {
        IInstanceManager mgr = MiningServices.instanceManager();
        for (InstanceState existing : mgr.snapshot()) {
            if (existing.difficulty() == Difficulty.HARD && existing.genState().isAlive()) {
                return existing;
            }
        }
        return mgr.allocate(player, Difficulty.HARD).join();
    }

    private static GameProfile uniqueProfile(String prefix) {
        UUID id = UUID.randomUUID();
        String shortHex = id.toString().substring(0, 6);
        return new GameProfile(id, prefix + "_" + shortHex);
    }

    private static void cleanupPlayer(ServerPlayer initial,
                                      ServerPlayer relogged,
                                      UUID uuid,
                                      InstanceState inst,
                                      GenState prevState) {
        PendingEvacuations.clear(uuid);
        if (relogged != null) {
            if (inst != null && inst.playerSet().contains(uuid)) {
                MiningServices.instanceManager().onPlayerLeave(inst.instanceId(), relogged);
            }
            MockGameTestPlayers.logout(relogged);
        }
        if (initial != null) {
            if (inst != null && inst.playerSet().contains(uuid)) {
                MiningServices.instanceManager().onPlayerLeave(inst.instanceId(), initial);
            }
            MockGameTestPlayers.logout(initial);
        }
        if (inst != null) {
            inst.playerSet().remove(uuid);
            if (prevState != null) {
                inst.setGenState(prevState);
            }
        }
    }
}
