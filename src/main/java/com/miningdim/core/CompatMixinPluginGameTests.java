package com.miningdim.core;

import com.miningdim.mixin.compat.CompatMixinPlugin;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

/**
 * core-infra-01: Tide 兼容 mixin 版本门控纯函数与未安装态回归测试。
 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class CompatMixinPluginGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "core_compat_mixin";

    private CompatMixinPluginGameTests() {
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void tideMixinVersionGateAllowsOnlyPinnedOneSixFive(GameTestHelper helper) {
        helper.assertTrue(CompatMixinPlugin.shouldApplyTideMixin("1.6.5"),
                "精确匹配的 Tide 1.6.5 必须放行 TideOreFishMixin");
        helper.assertFalse(CompatMixinPlugin.shouldApplyTideMixin("1.6.6"),
                "Tide 1.6.6 必须跳过 TideOreFishMixin 避免 require=1 崩服");
        helper.assertFalse(CompatMixinPlugin.shouldApplyTideMixin("2.0.1"),
                "Tide 2.0.1 必须跳过 TideOreFishMixin");
        helper.assertFalse(CompatMixinPlugin.shouldApplyTideMixin(null),
                "未安装 Tide (null) 必须跳过 TideOreFishMixin");
        helper.assertFalse(CompatMixinPlugin.shouldApplyTideMixin(""),
                "空版本字符串必须跳过 TideOreFishMixin");

        CompatMixinPlugin plugin = new CompatMixinPlugin();
        String tideMixin = "com.miningdim.mixin.compat.TideOreFishMixin";
        boolean tideInstalled = ModList.get().isLoaded("tide");
        if (!tideInstalled) {
            helper.assertFalse(plugin.shouldApplyMixin("com.li64.tide.registries.entities.misc.fishing.TideFishingHook",
                            tideMixin),
                    "未安装 Tide 时 plugin.shouldApplyMixin 必须返回 false");
        }
        helper.assertTrue(plugin.shouldApplyMixin("net.minecraft.world.entity.Entity",
                        "com.miningdim.mixin.compat.OtherCompatMixin"),
                "非 TideOreFishMixin 不应被 Tide 版本门误拦截");
        helper.succeed();
    }
}
