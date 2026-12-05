package com.miningdim.registry;

import com.miningdim.core.MiningConstants;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.CreativeModeTab;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.util.Set;
import java.util.stream.Collectors;

/**
 * resources-lang-07 (去重 core-infra-09): 创造栏隐藏无资产死方块 mining_portal 与 fake_ore，同时保留注册项兼容旧档。
 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class CreativeTabMinorGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "creative_tab_minor";

    private CreativeTabMinorGameTests() {
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void miningCreativeTabOmitsDeadBlocksWhileKeepingRegistrations(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        CreativeModeTab tab = ModCreativeTabs.MINING_TAB.get();
        tab.buildContents(new CreativeModeTab.ItemDisplayParameters(
                level.enabledFeatures(), true, level.registryAccess()));
        Set<Item> displayed = tab.getDisplayItems().stream()
                .map(ItemStack::getItem)
                .collect(Collectors.toSet());

        helper.assertTrue(displayed.contains(ModBlocks.ENTRANCE_EASY.get().asItem())
                        && displayed.contains(ModBlocks.ENTRANCE_MEDIUM.get().asItem())
                        && displayed.contains(ModBlocks.ENTRANCE_HARD.get().asItem()),
                "矿洞三档入口方块仍必须在创造栏中可见");
        helper.assertFalse(displayed.contains(ModBlocks.MINING_PORTAL.get().asItem()),
                "无资产死方块 mining_portal 不得出现在创造栏");
        helper.assertFalse(displayed.contains(ModBlocks.FAKE_ORE.get().asItem()),
                "旧占位方块 fake_ore 不得出现在创造栏");

        helper.assertTrue(BuiltInRegistries.BLOCK.containsKey(ModBlocks.MINING_PORTAL.getId())
                        && BuiltInRegistries.BLOCK.containsKey(ModBlocks.FAKE_ORE.getId()),
                "D3 旧档兼容: mining_portal 与 fake_ore 注册项必须保留");
        helper.succeed();
    }
}
