package com.miningdim.quest;

import com.miningdim.core.MiningConstants;
import com.miningdim.testutil.MockGameTestPlayers;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.monster.Zombie;
import net.minecraft.world.level.block.Blocks;
import net.minecraftforge.common.util.BlockSnapshot;
import net.minecraftforge.common.util.FakePlayer;
import net.minecraftforge.common.util.FakePlayerFactory;
import net.minecraftforge.event.level.BlockEvent;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.util.List;

/**
 * automation-create-bypass-02: FakePlayer 不得替同 UUID 真玩家推进任务计数, 但其放置的矿石仍记入防刷表。
 *
 * 独立测试类复用既有 {@code quest} 批, 避免与保鲜/粮仓堆叠占用的 {@code QuestGameTests} 重叠。
 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class QuestFakePlayerGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "quest";

    private QuestFakePlayerGameTests() {
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void fakePlayerKillWithSameUuidDoesNotAdvanceRealPlayerQuestBoard(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        ServerPlayer real = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        Zombie zombie = EntityType.ZOMBIE.create(level);
        helper.assertTrue(zombie != null, "应能构造僵尸实体");
        try {
            QuestService service = QuestServices.service();
            QuestDefinition def = service.pool().byId("daily.kill.zombie");
            QuestBoard board = service.boardOf(real);
            board.restorePeriodic(QuestClock.currentUtcDayStamp(), List.of(new QuestProgress(def)),
                    QuestClock.currentUtcWeekStamp(), List.of());

            FakePlayer fake = FakePlayerFactory.get(level, real.getGameProfile());
            helper.assertTrue(fake.getUUID().equals(real.getUUID()), "前提校验: 假玩家与真玩家须同 UUID");

            QuestEventHooks.post(new QuestFacts.EntityKill(fake, zombie));
            helper.assertTrue(board.daily().get(0).count() == 0,
                    "FakePlayer 击杀不得推进同 UUID 真玩家的任务进度, 实得 " + board.daily().get(0).count());

            QuestEventHooks.post(new QuestFacts.EntityKill(real, zombie));
            helper.assertTrue(board.daily().get(0).count() == 1,
                    "真 ServerPlayer 击杀必须正常 +1, 实得 " + board.daily().get(0).count());
        } finally {
            zombie.discard();
            MockGameTestPlayers.logout(real);
        }
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void fakePlayerPlacedOreStillRecordedInQuestPlacedBlocks(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        ServerPlayer real = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        BlockPos pos = helper.absolutePos(new BlockPos(1, 2, 1));
        QuestPlacedBlocks.reset();
        try {
            FakePlayer fake = FakePlayerFactory.get(level, real.getGameProfile());
            level.setBlock(pos, Blocks.IRON_ORE.defaultBlockState(), 3);
            BlockSnapshot snapshot = BlockSnapshot.create(level.dimension(), level, pos);
            new QuestEventHooks().onBlockPlace(
                    new BlockEvent.EntityPlaceEvent(snapshot, Blocks.AIR.defaultBlockState(), fake));
            helper.assertTrue(QuestPlacedBlocks.consumeIfPlaced(level, pos),
                    "FakePlayer 放置的矿石必须仍被 QuestPlacedBlocks 记录, 防止真人挖取刷任务");
        } finally {
            level.setBlock(pos, Blocks.AIR.defaultBlockState(), 3);
            QuestPlacedBlocks.reset();
            MockGameTestPlayers.logout(real);
        }
        helper.succeed();
    }
}
