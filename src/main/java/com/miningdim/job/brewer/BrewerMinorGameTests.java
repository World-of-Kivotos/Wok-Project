package com.miningdim.job.brewer;

import com.miningdim.core.MiningConstants;
import com.miningdim.testutil.MockGameTestPlayers;
import net.minecraft.ChatFormatting;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.TextColor;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.TooltipFlag;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.util.ArrayList;
import java.util.List;

/**
 * 酿酒师 Minor 修复回归测试 (launch/17-cook-minor)。
 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class BrewerMinorGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "brewer_minor";

    private BrewerMinorGameTests() {
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void spoiledWineTooltipShowsRedSpoiledLineWhileFreshDoesNot(GameTestHelper helper) {
        ItemStack stack = new ItemStack(BrewerItems.itemFor(WineType.BRANDY));
        WineNbt.stamp(stack, WineQuality.HIGH, null);

        List<Component> freshTooltip = new ArrayList<>();
        stack.getItem().appendHoverText(stack, null, freshTooltip, TooltipFlag.Default.NORMAL);
        helper.assertFalse(hasTranslatableKey(freshTooltip, "brewer.cellar.spoiled"),
                "未变质基酒的 tooltip 不应包含 brewer.cellar.spoiled, 实得 " + freshTooltip);

        WineNbt.setSpoiled(stack, true);
        List<Component> spoiledTooltip = new ArrayList<>();
        stack.getItem().appendHoverText(stack, null, spoiledTooltip, TooltipFlag.Default.NORMAL);
        Component spoiledLine = findTranslatableKey(spoiledTooltip, "brewer.cellar.spoiled");
        helper.assertTrue(spoiledLine != null,
                "变质酒的 tooltip 必须包含 brewer.cellar.spoiled 键, 实得 " + spoiledTooltip);
        TextColor expectedRed = TextColor.fromLegacyFormat(ChatFormatting.RED);
        helper.assertTrue(expectedRed != null && expectedRed.equals(spoiledLine.getStyle().getColor()),
                "变质提示行应为红色 (ChatFormatting.RED), 实得 " + spoiledLine.getStyle().getColor());

        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void brandyPermanentHasteSurvivesMilkBucketCure(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        BrewPermanentBuffs buffs = new BrewPermanentBuffs(new GinMaxHealthManager());
        buffs.applyBrandyHaste(player, 5);
        player.addEffect(new MobEffectInstance(MobEffects.POISON, 200, 0));

        player.curePotionEffects(new ItemStack(Items.MILK_BUCKET));
        helper.assertFalse(player.hasEffect(MobEffects.POISON),
                "对照中毒效果应被牛奶桶正常清除");
        MobEffectInstance haste = player.getEffect(MobEffects.DIG_SPEED);
        helper.assertTrue(haste != null && haste.getAmplifier() == 2,
                "喝牛奶后 5 层白兰地永久急迫 III (amplifier=2) 必须保留, 实得 " + haste);

        buffs.applyBrandyHaste(player, 0);
        helper.assertFalse(player.hasEffect(MobEffects.DIG_SPEED),
                "层数归零时仍应按 duration 识别并正常移除白兰地永久急迫");
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void moonshineNightVisionSurvivesMilkBucketCure(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        MoonshinePerk.NIGHT_VISION.apply(player);
        player.addEffect(new MobEffectInstance(MobEffects.POISON, 200, 0));

        player.curePotionEffects(new ItemStack(Items.MILK_BUCKET));
        helper.assertFalse(player.hasEffect(MobEffects.POISON),
                "对照中毒效果应被牛奶桶正常清除");
        MobEffectInstance vision = player.getEffect(MobEffects.NIGHT_VISION);
        helper.assertTrue(vision != null && vision.getAmplifier() == 0,
                "喝牛奶后月光永久夜视必须保留, 实得 " + vision);

        MoonshinePerk.NIGHT_VISION.remove(player);
        helper.assertFalse(player.hasEffect(MobEffects.NIGHT_VISION),
                "显式 remove 仍应正常移除月光永久夜视");
        helper.succeed();
    }

    private static boolean hasTranslatableKey(List<Component> lines, String key) {
        return findTranslatableKey(lines, key) != null;
    }

    private static Component findTranslatableKey(List<Component> lines, String key) {
        for (Component line : lines) {
            if (line.getContents() instanceof TranslatableContents tc && key.equals(tc.getKey())) {
                return line;
            }
        }
        return null;
    }
}
