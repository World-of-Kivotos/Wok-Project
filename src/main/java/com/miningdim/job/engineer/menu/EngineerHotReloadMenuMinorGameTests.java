package com.miningdim.job.engineer.menu;

import com.miningdim.core.MiningConstants;
import com.miningdim.job.engineer.EngineerConfig;
import com.miningdim.job.engineer.ModEngineerBlocks;
import com.miningdim.job.engineer.NanoTier;
import com.miningdim.job.engineer.block.ProductionTableBlockEntity;
import com.miningdim.testutil.MockGameTestPlayers;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

/** hot-reload-config-datapack-06: 生产台菜单 ContainerData 实时暴露热改后的校准条配置 (纯服务端)。 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class EngineerHotReloadMenuMinorGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "engineer_minor_hot_reload";

    private EngineerHotReloadMenuMinorGameTests() {
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void productionTableMenuReflectsLiveCalibrationConfigWithoutReopening(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos pos = helper.absolutePos(new BlockPos(1, 2, 1));
        int origBar = EngineerConfig.CALIBRATION_BAR_WIDTH.get();
        int origGreen = EngineerConfig.CALIBRATION_GREEN_WIDTH.get();
        int origGoal = EngineerConfig.CALIBRATION_PROGRESS_GOAL.get();
        int origQual = EngineerConfig.CALIBRATION_QUALITY_BONUS_THRESHOLD.get();
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        try {
            level.setBlock(pos, ModEngineerBlocks.table(NanoTier.LOW).get().defaultBlockState(), Block.UPDATE_ALL);
            ProductionTableMenu menu = new ProductionTableMenu(1, player.getInventory(), pos);
            helper.assertTrue(ProductionTableBlockEntity.DATA_REQUIRED_TICKS == 8,
                    "既有 ContainerData 槽位 0..8 索引不得漂移");

            EngineerConfig.CALIBRATION_BAR_WIDTH.set(160);
            EngineerConfig.CALIBRATION_GREEN_WIDTH.set(36);
            EngineerConfig.CALIBRATION_PROGRESS_GOAL.set(7);
            EngineerConfig.CALIBRATION_QUALITY_BONUS_THRESHOLD.set(5);

            helper.assertTrue(menu.calibrationBarWidth() == 160, "barWidth 应实时反映热改值 160");
            helper.assertTrue(menu.calibrationGreenWidth() == 36, "greenWidth 应实时反映热改值 36");
            helper.assertTrue(menu.calibrationProgressGoal() == 7, "progressGoal 应实时反映热改值 7");
            helper.assertTrue(menu.calibrationQualityBonusThreshold() == 5, "qualityThreshold 应实时反映热改值 5");
        } finally {
            EngineerConfig.CALIBRATION_BAR_WIDTH.set(origBar);
            EngineerConfig.CALIBRATION_GREEN_WIDTH.set(origGreen);
            EngineerConfig.CALIBRATION_PROGRESS_GOAL.set(origGoal);
            EngineerConfig.CALIBRATION_QUALITY_BONUS_THRESHOLD.set(origQual);
            MockGameTestPlayers.logout(player);
            level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
        }
        helper.succeed();
    }
}
