package com.miningdim.job.chef;

import com.miningdim.core.MiningConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

/** upgrade-path-baseline-08: 1.0.33 旧存档单格调味台加载后自动补齐右侧副格, 右侧被占时保留原方块不覆盖。 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class SeasoningTableUpgradeMinorGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "chef_minor_upgrade";

    private SeasoningTableUpgradeMinorGameTests() {
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH, timeoutTicks = 20)
    public static void legacySingleHalfSeasoningTableRestoresRightHalfWhenAirAndSkipsWhenBlocked(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos airPrimary = helper.absolutePos(new BlockPos(0, 2, 0));
        BlockPos airRight = airPrimary.relative(Direction.NORTH.getClockWise());
        BlockPos blockedPrimary = helper.absolutePos(new BlockPos(0, 2, 2));
        BlockPos blockedRight = blockedPrimary.relative(Direction.NORTH.getClockWise());

        BlockState primaryState = ChefBlocks.SEASONING_TABLE_RADIANT.get().defaultBlockState()
                .setValue(SeasoningTableBlock.FACING, Direction.NORTH)
                .setValue(SeasoningTableBlock.SECONDARY, false)
                .setValue(SeasoningTableBlock.ACTIVE, false);

        level.setBlock(airRight, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
        level.setBlock(airPrimary, primaryState, Block.UPDATE_ALL);
        if (level.getBlockEntity(airPrimary) instanceof SeasoningTableBlockEntity be) {
            be.onLoad();
        }

        level.setBlock(blockedRight, Blocks.STONE.defaultBlockState(), Block.UPDATE_ALL);
        level.setBlock(blockedPrimary, primaryState, Block.UPDATE_ALL);
        if (level.getBlockEntity(blockedPrimary) instanceof SeasoningTableBlockEntity be) {
            be.onLoad();
        }

        helper.runAfterDelay(2, () -> {
            try {
                BlockState restored = level.getBlockState(airRight);
                helper.assertTrue(restored.is(ChefBlocks.SEASONING_TABLE_RADIANT.get())
                                && restored.getValue(SeasoningTableBlock.SECONDARY)
                                && restored.getValue(SeasoningTableBlock.FACING) == Direction.NORTH,
                        "右侧为空气时 onLoad 后下一 tick 应补齐同档 SECONDARY=true 副格, got " + restored);

                BlockState blocked = level.getBlockState(blockedRight);
                helper.assertTrue(blocked.is(Blocks.STONE),
                        "右侧已被占用时不得覆盖原方块, got " + blocked);
                helper.succeed();
            } finally {
                level.setBlock(airPrimary, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
                level.setBlock(airRight, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
                level.setBlock(blockedPrimary, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
                level.setBlock(blockedRight, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
            }
        });
    }
}
