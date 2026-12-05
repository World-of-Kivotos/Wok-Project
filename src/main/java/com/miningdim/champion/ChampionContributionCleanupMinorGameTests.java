package com.miningdim.champion;

import com.miningdim.champion.reward.ContributionTracker;
import com.miningdim.core.MiningConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.monster.Zombie;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.util.Map;
import java.util.UUID;

/** ops-perf-10: 冠军非死亡销毁离场回收 ContributionTracker, 区块卸载保留账本。 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class ChampionContributionCleanupMinorGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "champion_chain";

    private ChampionContributionCleanupMinorGameTests() {
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void discardedLowStarChampionClearsLedgerWhileChunkUnloadRetainsIt(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        Zombie lowStar = helper.spawn(EntityType.ZOMBIE, new BlockPos(0, 1, 0));
        Zombie unloaded = helper.spawn(EntityType.ZOMBIE, new BlockPos(2, 1, 0));
        UUID playerId = UUID.randomUUID();
        try {
            // 3★ 冠军无血池 (BloodPoolRegistry.get == null), 验证不会因 pool==null 早退而泄漏账本。
            MiningChampions.get(lowStar).orElseThrow().promote(3, Map.of(), 200.0D);
            ContributionTracker.record(lowStar.getUUID(), playerId, 42.0D, level.getGameTime());
            helper.assertTrue(ContributionTracker.hasLedger(lowStar.getUUID()), "前置: 应已记录 3★ 冠军贡献账本");

            lowStar.remove(Entity.RemovalReason.DISCARDED);
            helper.assertFalse(ContributionTracker.hasLedger(lowStar.getUUID()),
                    "DISCARDED 离场后即使无血池也必须回收 ContributionTracker 账本");

            MiningChampions.get(unloaded).orElseThrow().promote(3, Map.of(), 200.0D);
            ContributionTracker.record(unloaded.getUUID(), playerId, 18.0D, level.getGameTime());
            unloaded.remove(Entity.RemovalReason.UNLOADED_TO_CHUNK);
            helper.assertTrue(ContributionTracker.hasLedger(unloaded.getUUID()),
                    "UNLOADED_TO_CHUNK 区块卸载时必须保留 ContributionTracker 账本供重载续战");
        } finally {
            ContributionTracker.discard(lowStar.getUUID());
            ContributionTracker.discard(unloaded.getUUID());
            if (!lowStar.isRemoved()) {
                lowStar.discard();
            }
            if (unloaded.getRemovalReason() == null) {
                unloaded.discard();
            }
        }
        helper.succeed();
    }
}
