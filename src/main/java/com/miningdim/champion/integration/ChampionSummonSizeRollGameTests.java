package com.miningdim.champion.integration;

import com.miningdim.champion.AffixDef;
import com.miningdim.champion.AffixSelection;
import com.miningdim.champion.StarRank;
import com.miningdim.core.MiningConstants;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.monster.CaveSpider;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Spider;
import net.minecraft.world.entity.monster.Zombie;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.util.List;

/**
 * champion-06 回归: 支援召唤物抽词条必须透传主人体型白名单资格 (spec 9A.4)，
 * 蜘蛛/洞穴蜘蛛/苦力怕等非白名单主人的 3-4 星召唤物绝不抽出巨大化或缩小化，僵尸主人仍可抽出。
 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class ChampionSummonSizeRollGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "champion_summon";

    private ChampionSummonSizeRollGameTests() {
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void summonAffixRollExcludesSizeAffixesForSpiderAndAllowsZombie(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        Spider spiderOwner = new Spider(EntityType.SPIDER, level);
        CaveSpider caveSpiderOwner = new CaveSpider(EntityType.CAVE_SPIDER, level);
        Creeper creeperOwner = new Creeper(EntityType.CREEPER, level);
        Zombie zombieOwner = new Zombie(EntityType.ZOMBIE, level);
        try {
            helper.assertFalse(ChampionPromoter.sizeEligibleOf(spiderOwner), "前提校验: 蜘蛛不在体型白名单");
            helper.assertFalse(ChampionPromoter.sizeEligibleOf(caveSpiderOwner), "前提校验: 洞穴蜘蛛不在体型白名单");
            helper.assertFalse(ChampionPromoter.sizeEligibleOf(creeperOwner), "前提校验: 苦力怕不在体型白名单");
            helper.assertTrue(ChampionPromoter.sizeEligibleOf(zombieOwner), "前提校验: 僵尸在体型白名单");

            // 6 星主人的召唤物为 4 星 (5 星为 3 星)，均跨过 SIZE 族最低 3 星门槛。
            StarRank[] ranks = {StarRank.ofStar(3), StarRank.ofStar(4)};
            int zombieSizeHits = 0;
            for (StarRank rank : ranks) {
                for (long seed = 1L; seed <= 200L; seed++) {
                    List<AffixSelection> spiderRolled = ChampionSummonHandler.rollSummonAffixes(
                            spiderOwner, rank, RandomSource.create(seed * 997L + rank.star()));
                    for (AffixSelection sel : spiderRolled) {
                        helper.assertFalse(sel.affix() == AffixDef.GIGANTISM || sel.affix() == AffixDef.MINIATURIZATION,
                                "蜘蛛主人的 " + rank.star() + " 星召唤物在 seed=" + seed + " 不得抽到体型词条: " + sel.affix());
                    }

                    List<AffixSelection> zombieRolled = ChampionSummonHandler.rollSummonAffixes(
                            zombieOwner, rank, RandomSource.create(seed * 997L + rank.star()));
                    for (AffixSelection sel : zombieRolled) {
                        if (sel.affix() == AffixDef.GIGANTISM || sel.affix() == AffixDef.MINIATURIZATION) {
                            zombieSizeHits++;
                        }
                    }
                }
            }
            helper.assertTrue(zombieSizeHits > 0,
                    "对照校验: 僵尸主人在 3-4 星各 200 个种子内应至少抽到 1 次巨大化或缩小化, 实得 0");
        } finally {
            spiderOwner.discard();
            caveSpiderOwner.discard();
            creeperOwner.discard();
            zombieOwner.discard();
        }
        helper.succeed();
    }
}
