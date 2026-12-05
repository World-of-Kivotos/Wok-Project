package com.miningdim.quest;

import com.miningdim.core.MiningConstants;
import com.miningdim.testutil.MockGameTestPlayers;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.piston.PistonBaseBlock;
import net.minecraft.world.level.block.piston.PistonHeadBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.PistonType;
import net.minecraftforge.event.level.BlockEvent;
import net.minecraftforge.event.level.PistonEvent;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.util.List;

/**
 * quest-marriage-02: 活塞推出与粘性活塞收回 (含真实 {@link Blocks#PISTON_HEAD} 在位场景)
 * 必须同步迁移 {@link QuestPlacedBlocks} 放置标记；普通活塞收回不得误迁。
 *
 * 独立测试类复用既有 {@code quest} 批，零重叠 {@code QuestGameTests}。
 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class QuestPistonTrackingGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "quest";

    private QuestPistonTrackingGameTests() {
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void pistonExtendMigratesAdjacentPlacedCoalOreMarks(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        BlockPos pistonPos = helper.absolutePos(new BlockPos(0, 2, 1));
        BlockPos oreA = pistonPos.relative(Direction.EAST, 1);
        BlockPos oreB = pistonPos.relative(Direction.EAST, 2);
        BlockPos destB = pistonPos.relative(Direction.EAST, 3);
        BlockState coal = Blocks.COAL_ORE.defaultBlockState();
        QuestPlacedBlocks.reset();
        try {
            QuestService service = QuestServices.service();
            QuestDefinition def = service.pool().byId("daily.mine.coal");
            QuestBoard board = service.boardOf(player);
            board.restorePeriodic(QuestClock.currentUtcDayStamp(), List.of(new QuestProgress(def)),
                    QuestClock.currentUtcWeekStamp(), List.of());

            level.setBlock(pistonPos, Blocks.PISTON.defaultBlockState().setValue(PistonBaseBlock.FACING, Direction.EAST), 2);
            level.setBlock(oreA, coal, 2);
            level.setBlock(oreB, coal, 2);
            level.setBlock(destB, Blocks.AIR.defaultBlockState(), 2);

            // 两块相邻玩家放置的煤矿同轴连推 +1 (oreA->oreB, oreB->destB), 不得互相覆盖丢失标记。
            QuestPlacedBlocks.markPlaced(level, oreA);
            QuestPlacedBlocks.markPlaced(level, oreB);

            QuestEventHooks hooks = new QuestEventHooks();
            hooks.onPistonPre(new PistonEvent.Pre(level, pistonPos, Direction.EAST, PistonEvent.PistonMoveType.EXTEND));

            hooks.onBlockBreak(new BlockEvent.BreakEvent(level, oreB, coal, player));
            hooks.onBlockBreak(new BlockEvent.BreakEvent(level, destB, coal, player));
            helper.assertTrue(board.daily().get(0).count() == 0,
                    "被活塞推出一格的两块煤矿在新坐标破坏不得推进 daily.mine.coal, 实得 " + board.daily().get(0).count());

            // 原空出坐标 oreA 标记已被迁走, 若后续有自然矿应正常计数。
            hooks.onBlockBreak(new BlockEvent.BreakEvent(level, oreA, coal, player));
            helper.assertTrue(board.daily().get(0).count() == 1,
                    "迁走后的旧坐标破坏自然煤矿应恢复计数 +1, 实得 " + board.daily().get(0).count());
        } finally {
            clearBlocks(level, pistonPos, oreA, oreB, destB);
            QuestPlacedBlocks.reset();
            MockGameTestPlayers.logout(player);
        }
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void stickyPistonRetractWithHeadPresentMigratesMarkAndNormalPistonDoesNot(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        BlockPos pistonPos = helper.absolutePos(new BlockPos(0, 2, 3));
        BlockPos headPos = pistonPos.relative(Direction.EAST, 1);
        BlockPos orePos = pistonPos.relative(Direction.EAST, 2);
        BlockState coal = Blocks.COAL_ORE.defaultBlockState();
        QuestPlacedBlocks.reset();
        try {
            QuestService service = QuestServices.service();
            QuestDefinition def = service.pool().byId("daily.mine.coal");
            QuestBoard board = service.boardOf(player);
            board.restorePeriodic(QuestClock.currentUtcDayStamp(), List.of(new QuestProgress(def)),
                    QuestClock.currentUtcWeekStamp(), List.of());

            // 1) 普通活塞收回: 仅收头不拉矿, orePos 标记必须留在原地。
            level.setBlock(pistonPos, Blocks.PISTON.defaultBlockState()
                    .setValue(PistonBaseBlock.FACING, Direction.EAST)
                    .setValue(PistonBaseBlock.EXTENDED, true), 2);
            level.setBlock(headPos, Blocks.PISTON_HEAD.defaultBlockState()
                    .setValue(PistonHeadBlock.FACING, Direction.EAST)
                    .setValue(PistonHeadBlock.TYPE, PistonType.DEFAULT), 2);
            level.setBlock(orePos, coal, 2);
            QuestPlacedBlocks.markPlaced(level, orePos);

            QuestEventHooks hooks = new QuestEventHooks();
            hooks.onPistonPre(new PistonEvent.Pre(level, pistonPos, Direction.EAST, PistonEvent.PistonMoveType.RETRACT));
            helper.assertFalse(QuestPlacedBlocks.consumeIfPlaced(level, headPos),
                    "普通活塞收回不得把 orePos 标记误迁到 headPos");
            helper.assertTrue(QuestPlacedBlocks.consumeIfPlaced(level, orePos),
                    "普通活塞收回后 orePos 标记应仍留在原地");

            // 2) 粘性活塞收回 (PISTON_HEAD 仍在位): 虚拟空位求解器必须将 orePos 迁至 headPos 且不破坏底座。
            level.setBlock(pistonPos, Blocks.STICKY_PISTON.defaultBlockState()
                    .setValue(PistonBaseBlock.FACING, Direction.EAST)
                    .setValue(PistonBaseBlock.EXTENDED, true), 2);
            level.setBlock(headPos, Blocks.PISTON_HEAD.defaultBlockState()
                    .setValue(PistonHeadBlock.FACING, Direction.EAST)
                    .setValue(PistonHeadBlock.TYPE, PistonType.STICKY), 2);
            level.setBlock(orePos, coal, 2);
            QuestPlacedBlocks.markPlaced(level, orePos);

            hooks.onPistonPre(new PistonEvent.Pre(level, pistonPos, Direction.EAST, PistonEvent.PistonMoveType.RETRACT));
            helper.assertTrue(level.getBlockState(pistonPos).is(Blocks.STICKY_PISTON),
                    "只读求解不得触发 PistonHeadBlock#onRemove 破坏活塞底座");
            hooks.onBlockBreak(new BlockEvent.BreakEvent(level, headPos, coal, player));
            helper.assertTrue(board.daily().get(0).count() == 0,
                    "粘性活塞拉回至 headPos 的玩家放置煤矿破坏后不得计数, 实得 " + board.daily().get(0).count());
            helper.assertFalse(QuestPlacedBlocks.consumeIfPlaced(level, orePos),
                    "粘性活塞拉回后旧坐标 orePos 标记应已移除");
        } finally {
            // 用 flag 2 先清底座再清头, 避免触发额外掉落物。
            clearBlocks(level, pistonPos, headPos, orePos);
            QuestPlacedBlocks.reset();
            MockGameTestPlayers.logout(player);
        }
        helper.succeed();
    }

    private static void clearBlocks(ServerLevel level, BlockPos... positions) {
        for (BlockPos p : positions) {
            level.setBlock(p, Blocks.AIR.defaultBlockState(), 2);
        }
    }
}
