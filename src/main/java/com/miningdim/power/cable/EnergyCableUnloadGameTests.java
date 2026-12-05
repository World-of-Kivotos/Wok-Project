package com.miningdim.power.cable;

import com.miningdim.core.MiningConstants;
import com.miningdim.power.PowerRegistry;
import com.miningdim.power.grid.EnergyNetworkManager;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

/**
 * power-12 + ops-perf-08: 区块卸载按网批量移除线缆，不刷弃电 WARN 且每张幸存网仅 reindex 一次。
 * 独立测试类，避免与保鲜/粮仓堆叠中的 EnergyCableGameTests 重叠。
 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class EnergyCableUnloadGameTests {

    private static final String EMPTY = "empty";

    private EnergyCableUnloadGameTests() {
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = "energy_cable_unload_whole")
    public static void chunkUnloadOfWholeNetworkTracksUnloadCountWithoutDiscardedBuffer(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        EnergyNetworkManager manager = EnergyNetworkManager.get(level);
        BlockState copper = PowerRegistry.CABLES.get(ConductorMaterial.COPPER).get().defaultBlockState();
        BlockPos aRel = new BlockPos(1, 1, 1);
        BlockPos bRel = new BlockPos(1, 1, 2);
        BlockPos breakRel = new BlockPos(3, 1, 1);
        BlockPos aAbs = helper.absolutePos(aRel);
        BlockPos bAbs = helper.absolutePos(bRel);
        BlockPos breakAbs = helper.absolutePos(breakRel);

        helper.setBlock(aRel, copper);
        helper.setBlock(bRel, copper);
        helper.assertTrue(manager.debugNetworkSize(aAbs) == 2 && manager.debugSameNetwork(aAbs, bAbs),
                "两根相邻铜缆应合并为同一张 2 缆网络");
        int charged = manager.receiveIntoNetwork(aAbs, 1_000, false);
        helper.assertTrue(charged == 1_000, "铜缆网络应能注入 1000 FE, 实得 " + charged);

        EnergyCableBlockEntity aBe = (EnergyCableBlockEntity) level.getBlockEntity(aAbs);
        EnergyCableBlockEntity bBe = (EnergyCableBlockEntity) level.getBlockEntity(bAbs);
        helper.assertTrue(aBe != null && bBe != null, "铜缆方块实体必须存在");

        long discardedBefore = manager.discardedBufferFe();
        long unloadedFeBefore = manager.unloadedBufferFe();
        long unloadedNetBefore = manager.unloadedNetworkCount();
        long reindexBefore = manager.debugReindexCount();

        // 模拟 Forge LevelChunk#clearAllBlockEntities 的真实卸载顺序: onChunkUnloaded -> setRemoved。
        aBe.onChunkUnloaded();
        bBe.onChunkUnloaded();
        aBe.setRemoved();
        bBe.setRemoved();

        helper.assertTrue(manager.debugReindexCount() == reindexBefore,
                "区块卸载登记期间不得立即逐根 reindex, 实得增量 " + (manager.debugReindexCount() - reindexBefore));

        // 经真实 LevelTick END -> settle -> flushPendingUnloads 完成批量摘除。
        helper.runAfterDelay(1, () -> {
            try {
                helper.assertTrue(manager.debugNetworkSize(aAbs) == 0 && manager.debugNetworkSize(bAbs) == 0,
                        "tick END 后整网已卸载线缆必须全部离网");
                helper.assertTrue(manager.discardedBufferFe() - discardedBefore == 0L,
                        "区块卸载整网不得计入玩家拆除弃电 discardedBufferFe, 实得增量 "
                                + (manager.discardedBufferFe() - discardedBefore));
                helper.assertTrue(manager.unloadedBufferFe() - unloadedFeBefore == 1_000L,
                        "整网卸载释放的 1000 FE 必须计入 unloadedBufferFe, 实得增量 "
                                + (manager.unloadedBufferFe() - unloadedFeBefore));
                helper.assertTrue(manager.unloadedNetworkCount() - unloadedNetBefore == 1L,
                        "整网卸载计数应精确增加 1, 实得增量 "
                                + (manager.unloadedNetworkCount() - unloadedNetBefore));
                helper.assertTrue(manager.debugReindexCount() == reindexBefore,
                        "整网全部卸载无幸存成员时不应触发 flood-fill reindex");

                // 对照: 未调用 onChunkUnloaded 的真实拆除仍计入 discardedBufferFe，不计入卸载账。
                helper.setBlock(breakRel, copper);
                helper.assertTrue(manager.receiveIntoNetwork(breakAbs, 500, false) == 500,
                        "对照单缆应能注入 500 FE");
                helper.setBlock(breakRel, Blocks.AIR);
                helper.assertTrue(manager.discardedBufferFe() - discardedBefore == 500L,
                        "玩家拆除最后一根线缆仍须记入 discardedBufferFe (+500), 实得增量 "
                                + (manager.discardedBufferFe() - discardedBefore));
                helper.assertTrue(manager.unloadedBufferFe() - unloadedFeBefore == 1_000L,
                        "玩家拆除不得误计入 unloadedBufferFe");
            } finally {
                helper.setBlock(aRel, Blocks.AIR);
                helper.setBlock(bRel, Blocks.AIR);
                helper.setBlock(breakRel, Blocks.AIR);
            }
            helper.succeed();
        });
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = "energy_cable_unload_batch")
    public static void partialChunkUnloadBatchesReindexOnceAndPreservesBuffer(GameTestHelper helper) {
        EnergyNetworkManager manager = EnergyNetworkManager.get(helper.getLevel());
        CableProfile copper = ((EnergyCableBlock) PowerRegistry.CABLES.get(ConductorMaterial.COPPER).get()).material();
        BlockPos origin = helper.absolutePos(new BlockPos(0, 12, 0));
        BlockPos[] cables = new BlockPos[8];
        for (int i = 0; i < cables.length; i++) {
            cables[i] = origin.offset(i, 0, 0);
        }

        try {
            for (BlockPos pos : cables) {
                manager.addCable(pos, copper);
            }
            helper.assertTrue(manager.debugNetworkSize(cables[0]) == 8, "应形成 8 根连续铜缆网");
            helper.assertTrue(manager.receiveIntoNetwork(cables[0], 1_000, false) == 1_000,
                    "8 缆网应能注入 1000 FE");

            long discardedBefore = manager.discardedBufferFe();
            long unloadedFeBefore = manager.unloadedBufferFe();
            long unloadedNetBefore = manager.unloadedNetworkCount();
            long reindexBefore = manager.debugReindexCount();

            for (int i = 0; i < 5; i++) {
                manager.markUnloaded(cables[i]);
            }
            helper.assertTrue(manager.debugReindexCount() == reindexBefore,
                    "批量 markUnloaded 阶段不得触发 reindex");

            manager.flushPendingUnloads();
            long reindexDelta = manager.debugReindexCount() - reindexBefore;
            helper.assertTrue(reindexDelta == 1L,
                    "同网 5 根线缆批量卸载必须合并为恰好 1 次 reindex, 实得 " + reindexDelta);
            helper.assertTrue(manager.debugNetworkSize(cables[0]) == 0
                            && manager.debugNetworkSize(cables[5]) == 3
                            && manager.debugSameNetwork(cables[5], cables[7]),
                    "幸存的 3 根线缆应合并留在同一张网内");
            helper.assertTrue(manager.storedAt(cables[5]) == 1_000,
                    "部分卸载后 1000 FE 瞬态缓冲必须全额保留给幸存分量, 实得 " + manager.storedAt(cables[5]));
            helper.assertTrue(manager.discardedBufferFe() == discardedBefore
                            && manager.unloadedBufferFe() == unloadedFeBefore
                            && manager.unloadedNetworkCount() == unloadedNetBefore,
                    "仍有幸存分量时不得记弃电或整网卸载账");

            // 同刻重载/补放取消待卸载登记。
            manager.markUnloaded(cables[5]);
            manager.addCable(cables[5], copper);
            manager.flushPendingUnloads();
            helper.assertTrue(manager.debugNetworkSize(cables[5]) == 3,
                    "同刻重新 addCable 的坐标必须撤销待卸载标记");
        } finally {
            for (BlockPos pos : cables) {
                manager.markUnloaded(pos);
            }
            manager.flushPendingUnloads();
        }
        helper.succeed();
    }
}
