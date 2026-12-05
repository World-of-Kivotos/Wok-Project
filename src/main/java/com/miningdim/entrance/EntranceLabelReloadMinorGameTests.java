package com.miningdim.entrance;

import com.miningdim.core.Difficulty;
import com.miningdim.core.IMiningConfig;
import com.miningdim.core.MiningConstants;
import com.miningdim.core.MiningServices;
import com.miningdim.registry.ModBlocks;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.lang.reflect.Proxy;
import java.util.UUID;

/** hot-reload-config-datapack-11: 热改 SERVER 入口标签配置并触发刷新后, 已加载入口的 TextDisplay 文本立即更新。 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class EntranceLabelReloadMinorGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "entrance_minor_reload";

    private EntranceLabelReloadMinorGameTests() {
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void refreshAllLoadedUpdatesTextDisplayComponent(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos pos = helper.absolutePos(new BlockPos(1, 2, 1));
        IMiningConfig original = MiningServices.config();
        String updatedLabel = "热重载 Easy 矿洞 / 已刷新";
        try {
            level.setBlock(pos, ModBlocks.ENTRANCE_EASY.get().defaultBlockState(), Block.UPDATE_ALL);
            EntranceBlockEntity be = (EntranceBlockEntity) level.getBlockEntity(pos);
            helper.assertTrue(be != null, "入口方块必须挂载 EntranceBlockEntity");
            be.onLoad();
            be.serverTick();

            UUID displayId = be.textDisplayId();
            helper.assertTrue(displayId != null, "serverTick 后必须生成 TextDisplay 实体");
            Entity beforeEntity = level.getEntity(displayId);
            helper.assertTrue(beforeEntity instanceof Display.TextDisplay, "绑定实体必须为 Display.TextDisplay");
            String initialText = readText((Display.TextDisplay) beforeEntity);
            helper.assertTrue(original.entryLabel(Difficulty.EASY).equals(initialText),
                    "初始 TextDisplay 文本应等于原配置, got " + initialText);

            IMiningConfig overridden = (IMiningConfig) Proxy.newProxyInstance(
                    IMiningConfig.class.getClassLoader(),
                    new Class<?>[]{IMiningConfig.class},
                    (proxy, method, args) -> {
                        if ("entryLabel".equals(method.getName()) && args != null && args.length == 1
                                && args[0] == Difficulty.EASY) {
                            return updatedLabel;
                        }
                        return method.invoke(original, args);
                    });
            MiningServices.registerConfig(overridden);

            int refreshed = EntranceBlockEntity.refreshAllLoaded();
            helper.assertTrue(refreshed >= 1, "refreshAllLoaded 应刷新至少 1 个已加载入口, got " + refreshed);
            Entity afterEntity = level.getEntity(be.textDisplayId());
            helper.assertTrue(afterEntity instanceof Display.TextDisplay, "刷新后 TextDisplay 必须存活");
            String afterText = readText((Display.TextDisplay) afterEntity);
            helper.assertTrue(updatedLabel.equals(afterText),
                    "刷新后 TextDisplay 文本必须等于新配置, expected=" + updatedLabel + ", got=" + afterText);

            level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
            helper.assertTrue(level.getEntity(displayId) == null || !level.getEntity(displayId).isAlive(),
                    "移除入口方块后应回收 TextDisplay 实体");
        } finally {
            MiningServices.registerConfig(original);
            level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
        }
        helper.succeed();
    }

    private static String readText(Display.TextDisplay display) {
        CompoundTag tag = display.saveWithoutId(new CompoundTag());
        Component parsed = Component.Serializer.fromJson(tag.getString("text"));
        return parsed == null ? "" : parsed.getString();
    }
}
