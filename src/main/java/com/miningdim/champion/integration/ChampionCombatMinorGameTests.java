package com.miningdim.champion.integration;

import com.miningdim.champion.AffixDef;
import com.miningdim.champion.AffixQuality;
import com.miningdim.champion.StarRank;
import com.miningdim.core.MiningConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.TextColor;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.monster.Zombie;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.util.EnumMap;
import java.util.Map;

/**
 * launch/15-combat-minor 精英怪与主动技能回归用例
 * (champion-11 / champion-active-skills-08 / -09 / -10 / -11 / -12)。
 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class ChampionCombatMinorGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "champion_combat_minor";

    private ChampionCombatMinorGameTests() {
    }

    /** champion-11: BOSS 血条词条名按各自 AffixQuality.displayColor 着色，星级色仅作用于名称/星号/分隔符。 */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void bossBarAffixNamesCarryQualityDisplayColors(GameTestHelper helper) {
        Zombie champion = helper.spawn(EntityType.ZOMBIE, new BlockPos(1, 2, 1));
        Map<AffixDef, AffixQuality> affixes = new EnumMap<>(AffixDef.class);
        affixes.put(AffixDef.BURNING, AffixQuality.LEGENDARY);
        affixes.put(AffixDef.BLINK, AffixQuality.COMMON);
        ChampionPromoter.applyChampion(champion, 9, affixes);

        Component title = ChampionBossBarHandler.titleForTest(champion);
        helper.assertTrue(title != null, "9★ 精英怪应生成 BOSS 条标题");
        helper.assertTrue(title.getStyle().getColor() == null,
                "标题根组件不得统一套星级色，否则会干扰子组件独立着色");

        TextColor legendaryColor = findTranslatableColor(title, AffixDef.BURNING.displayNameKey());
        TextColor commonColor = findTranslatableColor(title, AffixDef.BLINK.displayNameKey());
        helper.assertTrue(legendaryColor != null
                        && legendaryColor.getValue() == AffixQuality.LEGENDARY.displayColor(),
                "闪耀词条色应等于 LEGENDARY.displayColor (0xE0B020), 实得=" + legendaryColor);
        helper.assertTrue(commonColor != null
                        && commonColor.getValue() == AffixQuality.COMMON.displayColor(),
                "普通词条色应等于 COMMON.displayColor (0xC8C8C8), 实得=" + commonColor);

        int tierRgb = StarRank.ofStar(9).barColorRgb();
        boolean starHasTierColor = title.getSiblings().stream()
                .anyMatch(s -> s.getString().contains("★")
                        && s.getStyle().getColor() != null
                        && s.getStyle().getColor().getValue() == tierRgb);
        helper.assertTrue(starHasTierColor, "星号段应保留 9★ 星级 signature 色");
        helper.succeed();
    }

    private static TextColor findTranslatableColor(Component root, String key) {
        if (root.getContents() instanceof TranslatableContents tc && key.equals(tc.getKey())) {
            return root.getStyle().getColor();
        }
        for (Component sibling : root.getSiblings()) {
            TextColor found = findTranslatableColor(sibling, key);
            if (found != null) {
                return found;
            }
        }
        return null;
    }
}
