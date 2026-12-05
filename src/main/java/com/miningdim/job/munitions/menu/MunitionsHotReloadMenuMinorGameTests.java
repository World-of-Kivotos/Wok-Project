package com.miningdim.job.munitions.menu;

import com.miningdim.core.MiningConstants;
import com.miningdim.job.munitions.ModMunitionsBlocks;
import com.miningdim.job.munitions.MunitionsConfig;
import com.miningdim.job.munitions.block.GunsmithPressBlockEntity;
import com.miningdim.job.munitions.block.MunitionsBenchBlock;
import com.miningdim.job.munitions.block.MunitionsBenchBlockEntity;
import com.miningdim.job.munitions.gunsmith.GunsmithPartQuality;
import com.miningdim.job.munitions.gunsmith.GunsmithPartRarity;
import com.miningdim.testutil.MockGameTestPlayers;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.BeforeBatch;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

/** hot-reload-config-datapack-06: 冲压机与军火台菜单 ContainerData 实时同步热改费用且高额费用不被 short 截断 (纯服务端)。 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class MunitionsHotReloadMenuMinorGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "munitions_minor_hot_reload";

    private MunitionsHotReloadMenuMinorGameTests() {
    }

    @BeforeBatch(batch = BATCH)
    public static void ensureConfig(ServerLevel level) {
        MunitionsConfig.ensureLoadedForTest();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void pressAndBenchMenusReflectLiveFeesAboveInt16Max(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos pressPos = helper.absolutePos(new BlockPos(0, 2, 0));
        BlockPos benchPos = helper.absolutePos(new BlockPos(2, 2, 1));
        int origPressFee = MunitionsConfig.PRESS_WORK_FEE_CREDITS.get();
        int origBenchFee = MunitionsConfig.WORK_FEE_PER_TEN_ROUNDS.get();
        int origDirect = MunitionsConfig.DIRECT_ROUNDS_PER_BATCH.get();
        int origRefined = MunitionsConfig.REFINED_ROUNDS_PER_BATCH.get();
        int origRefineUnlock = MunitionsConfig.REFINE_UNLOCK_LEVEL.get();
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        try {
            level.setBlock(pressPos, ModMunitionsBlocks.GUNSMITH_PRESS.get().defaultBlockState(), Block.UPDATE_ALL);
            GunsmithPressMenu pressMenu = new GunsmithPressMenu(1, player.getInventory(), pressPos);
            helper.assertTrue(MunitionsBenchBlockEntity.DATA_FEE_BLOCKED == 16,
                    "军火台既有 ContainerData 槽位 0..16 (含 DATA_FEE_BLOCKED=16) 不得漂移");

            MunitionsBenchBlock bench = (MunitionsBenchBlock) ModMunitionsBlocks.MUNITIONS_BENCH.get();
            BlockState benchState = bench.defaultBlockState()
                    .setValue(MunitionsBenchBlock.FACING, Direction.NORTH)
                    .setValue(MunitionsBenchBlock.PART, MunitionsBenchBlock.Part.MAIN)
                    .setValue(MunitionsBenchBlock.LAYOUT, MunitionsBenchBlock.Layout.WIDE)
                    .setValue(MunitionsBenchBlock.ACTIVE, false);
            level.setBlock(benchPos, benchState, Block.UPDATE_ALL);
            bench.setPlacedBy(level, benchPos, benchState, null, ItemStack.EMPTY);
            MunitionsBenchMenu benchMenu = new MunitionsBenchMenu(2, player.getInventory(), benchPos);

            // 选大于 32767 (int16 上限) 的费用值, 验证双 15 位半字编解码不截断。
            int largePressFee = 45_678;
            MunitionsConfig.PRESS_WORK_FEE_CREDITS.set(largePressFee);
            long expectedPressFee = MunitionsConfig.pressWorkFeeCredits(
                    GunsmithPartQuality.COMMON, GunsmithPartRarity.STANDARD);
            GunsmithPressBlockEntity pressBe = (GunsmithPressBlockEntity) level.getBlockEntity(pressPos);
            helper.assertTrue(pressBe != null && pressBe.dataAccess().getCount() == GunsmithPressBlockEntity.DATA_COUNT,
                    "冲压机 dataAccess 长度应等于 DATA_COUNT");
            helper.assertTrue(pressMenu.baseWorkFeeCredits() == largePressFee,
                    "冲压机基础工费应实时反映 >32767 热改值, got " + pressMenu.baseWorkFeeCredits());
            helper.assertTrue(pressMenu.selectedPressFeeCredits() == expectedPressFee,
                    "冲压机当前选中工费应实时一致, got " + pressMenu.selectedPressFeeCredits());
            // 校验每个半字均落在 [0, 32767] 避免 vanilla short 符号回绕。
            helper.assertTrue(pressBe.dataAccess().get(GunsmithPressBlockEntity.DATA_BASE_WORK_FEE_LO) >= 0
                            && pressBe.dataAccess().get(GunsmithPressBlockEntity.DATA_BASE_WORK_FEE_LO) <= 0x7FFF
                            && pressBe.dataAccess().get(GunsmithPressBlockEntity.DATA_BASE_WORK_FEE_HI) >= 0
                            && pressBe.dataAccess().get(GunsmithPressBlockEntity.DATA_BASE_WORK_FEE_HI) <= 0x7FFF,
                    "双 15 位半字必须恒在 short 非负范围内");

            int largeBenchFee = 54_321;
            MunitionsConfig.WORK_FEE_PER_TEN_ROUNDS.set(largeBenchFee);
            MunitionsConfig.DIRECT_ROUNDS_PER_BATCH.set(55);
            MunitionsConfig.REFINED_ROUNDS_PER_BATCH.set(88);
            MunitionsConfig.REFINE_UNLOCK_LEVEL.set(6);
            helper.assertTrue(benchMenu.workFeePerTenRounds() == largeBenchFee,
                    "军火台每 10 发工费应实时反映 >32767 热改值, got " + benchMenu.workFeePerTenRounds());
            helper.assertTrue(benchMenu.directRoundsPerBatch() == 55,
                    "军火台直造批产应实时反映 55, got " + benchMenu.directRoundsPerBatch());
            helper.assertTrue(benchMenu.refinedRoundsPerBatch() == 88,
                    "军火台提炼批产应实时反映 88, got " + benchMenu.refinedRoundsPerBatch());
            helper.assertTrue(benchMenu.refineUnlockLevel() == 6,
                    "军火台提炼解锁等级应实时反映 6, got " + benchMenu.refineUnlockLevel());
        } finally {
            MunitionsConfig.PRESS_WORK_FEE_CREDITS.set(origPressFee);
            MunitionsConfig.WORK_FEE_PER_TEN_ROUNDS.set(origBenchFee);
            MunitionsConfig.DIRECT_ROUNDS_PER_BATCH.set(origDirect);
            MunitionsConfig.REFINED_ROUNDS_PER_BATCH.set(origRefined);
            MunitionsConfig.REFINE_UNLOCK_LEVEL.set(origRefineUnlock);
            MockGameTestPlayers.logout(player);
            level.setBlock(pressPos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
            level.setBlock(benchPos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
        }
        helper.succeed();
    }
}
