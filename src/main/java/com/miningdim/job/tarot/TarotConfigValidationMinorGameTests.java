package com.miningdim.job.tarot;

import com.miningdim.core.MiningConstants;
import com.miningdim.job.tarot.craft.TarotCraftService;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

/** hot-reload-config-datapack-08: TarotConfig 跨键不变量校验、热重载回退旧快照与 buildChances 拒绝静默钳制。 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class TarotConfigValidationMinorGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "tarot_minor_config";

    private TarotConfigValidationMinorGameTests() {
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void invalidCrossKeyReloadIsRejectedAndRetainsPreviousSnapshot(GameTestHelper helper) {
        int origDraws = TarotConfig.ADVANCED_DRAW_COUNT.get();
        double origDerived = TarotConfig.ADVANCED_DERIVED_CHANCE.get();
        double origRSucc = TarotConfig.CRAFT_R_SUCCESS.get();
        double origRRev = TarotConfig.CRAFT_R_REVERSE.get();
        double origRShat = TarotConfig.CRAFT_R_SHATTER.get();
        try {
            TarotConfig.validate();
            TarotConfig.ValidatedSnapshot baseline = TarotConfig.snapshot();

            // 1. 高级卡包 drawCount * derivedChance = 5 * 0.25 = 1.25 >= 1.0 -> validate 抛异常, reload 返 false 并保留旧快照。
            TarotConfig.ADVANCED_DRAW_COUNT.set(5);
            TarotConfig.ADVANCED_DERIVED_CHANCE.set(0.25D);
            boolean threwGacha = false;
            try {
                TarotConfig.validate();
            } catch (IllegalArgumentException expected) {
                threwGacha = true;
            }
            helper.assertTrue(threwGacha, "drawCount * derivedChance >= 1.0 时 validate 必须抛出");
            helper.assertFalse(TarotConfig.reload(), "drawCount * derivedChance >= 1.0 时 reload 必须返回 false");
            helper.assertTrue(TarotConfig.snapshot().advancedDrawCount() == baseline.advancedDrawCount()
                            && Math.abs(TarotConfig.snapshot().advancedDerivedChance() - baseline.advancedDerivedChance()) < 1e-9,
                    "非法高级卡包配置被拒后必须保留上次合法快照");

            TarotConfig.ADVANCED_DRAW_COUNT.set(origDraws);
            TarotConfig.ADVANCED_DERIVED_CHANCE.set(origDerived);

            // 2. 合成概率和 > 1.0 -> reload 返 false 并保留旧快照; buildChances 直接抛异常而非静默 Math.max 钳制。
            TarotConfig.CRAFT_R_SUCCESS.set(0.70D);
            TarotConfig.CRAFT_R_REVERSE.set(0.20D);
            TarotConfig.CRAFT_R_SHATTER.set(0.25D);
            helper.assertFalse(TarotConfig.reload(), "合成概率和 > 1.0 时 reload 必须返回 false");
            TarotCraftService.CraftChances retained = TarotCraftService.chances(TarotQuality.R);
            helper.assertTrue(Math.abs(retained.success() - baseline.craftRSuccess()) < 1e-9,
                    "非法合成概率被拒后 chances(R) 必须沿用旧快照");

            boolean threwCraft = false;
            try {
                TarotCraftService.buildChances(TarotQuality.R, 0.70D, 0.20D, 0.25D);
            } catch (IllegalArgumentException expected) {
                threwCraft = true;
            }
            helper.assertTrue(threwCraft, "buildChances 在概率和 > 1.0 时必须抛异常, 不得静默钳制");

            // 3. 合法组合应通过 reload 并更新快照。
            TarotConfig.CRAFT_R_SUCCESS.set(0.45D);
            TarotConfig.CRAFT_R_REVERSE.set(0.15D);
            TarotConfig.CRAFT_R_SHATTER.set(0.25D);
            helper.assertTrue(TarotConfig.reload(), "合法合成概率组合应通过 reload");
            TarotCraftService.CraftChances updated = TarotCraftService.chances(TarotQuality.R);
            helper.assertTrue(Math.abs(updated.bigShatter() - 0.15D) < 1e-9,
                    "合法组合大破碎概率应为 0.15, got " + updated.bigShatter());
        } finally {
            TarotConfig.ADVANCED_DRAW_COUNT.set(origDraws);
            TarotConfig.ADVANCED_DERIVED_CHANCE.set(origDerived);
            TarotConfig.CRAFT_R_SUCCESS.set(origRSucc);
            TarotConfig.CRAFT_R_REVERSE.set(origRRev);
            TarotConfig.CRAFT_R_SHATTER.set(origRShat);
            TarotConfig.validate();
        }
        helper.succeed();
    }
}
