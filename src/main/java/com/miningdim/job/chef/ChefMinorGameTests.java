package com.miningdim.job.chef;

import com.miningdim.core.MiningConstants;
import com.miningdim.testutil.MockGameTestPlayers;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

/**
 * 厨师 Minor 修复回归测试 (launch/17-cook-minor)。
 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class ChefMinorGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "chef_minor";

    static {
        ChefConfig.ensureLoadedForTest();
    }

    private ChefMinorGameTests() {
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void fullHungerDoesNotRefillSaturationWhileBelowTwentyDoes(GameTestHelper helper) {
        ChefHungerHandler hunger = new ChefHungerHandler();

        ServerPlayer sated = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        ChefWindowEffectState.stamp(sated, ChefEffectType.SATIATION, ChefQuality.RADIANT,
                ChefConfig.satiationSeconds(ChefQuality.RADIANT));
        sated.getFoodData().setFoodLevel(20);
        sated.getFoodData().setSaturation(0.0F);
        sated.addEffect(new MobEffectInstance(MobEffects.HUNGER, 200, 0));
        sated.tickCount = 40;
        hunger.onPlayerTick(new TickEvent.PlayerTickEvent(TickEvent.Phase.END, sated));
        helper.assertTrue(sated.getFoodData().getSaturationLevel() == 0.0F,
                "饱食满 20 时饱腹不得回补饱和 (防触发原版快速回血), 实得 "
                        + sated.getFoodData().getSaturationLevel());
        helper.assertFalse(sated.hasEffect(MobEffects.HUNGER),
                "饱食满 20 时饱腹仍应清除原版饥饿 debuff");

        sated.getFoodData().setFoodLevel(19);
        sated.tickCount = 80;
        hunger.onPlayerTick(new TickEvent.PlayerTickEvent(TickEvent.Phase.END, sated));
        helper.assertTrue(Math.abs(sated.getFoodData().getSaturationLevel() - 1.0F) < 0.001F,
                "饱食降至 19 后饱腹应恢复每周期回补 1.0 饱和, 实得 "
                        + sated.getFoodData().getSaturationLevel());

        ServerPlayer enduring = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        ChefWindowEffectState.stamp(enduring, ChefEffectType.ENDURANCE, ChefQuality.RADIANT,
                ChefConfig.enduranceSeconds(ChefQuality.RADIANT));
        enduring.getFoodData().setFoodLevel(20);
        enduring.getFoodData().setSaturation(0.0F);
        enduring.tickCount = 40;
        hunger.onPlayerTick(new TickEvent.PlayerTickEvent(TickEvent.Phase.END, enduring));
        helper.assertTrue(enduring.getFoodData().getSaturationLevel() == 0.0F,
                "饱食满 20 时耐饥不得回补饱和, 实得 " + enduring.getFoodData().getSaturationLevel());

        enduring.getFoodData().setFoodLevel(19);
        enduring.tickCount = 80;
        hunger.onPlayerTick(new TickEvent.PlayerTickEvent(TickEvent.Phase.END, enduring));
        helper.assertTrue(Math.abs(enduring.getFoodData().getSaturationLevel() - 0.9F) < 0.001F,
                "饱食降至 19 后闪耀耐饥应回补 0.9 饱和, 实得 "
                        + enduring.getFoodData().getSaturationLevel());

        helper.succeed();
    }
}
