package com.miningdim.job.tarot.card;

import com.miningdim.core.MiningConstants;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.packs.resources.PreparableReloadListener;
import net.minecraft.server.packs.resources.ReloadInstance;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.packs.resources.SimplePreparableReloadListener;
import net.minecraft.server.packs.resources.SimpleReloadInstance;
import net.minecraft.util.Unit;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/** hot-reload-config-datapack-09: TarotCardLoader 在同批后置加载器 prepare 失败时保持旧表与指纹不变。 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class TarotReloadPrepareMinorGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "tarot_minor_reload";

    private TarotReloadPrepareMinorGameTests() {
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void siblingPrepareFailureLeavesTarotLoaderFingerprintUnchanged(GameTestHelper helper) {
        ResourceManager resources = helper.getLevel().getServer().getResourceManager();
        TarotCardLoader loader = new TarotCardLoader();
        helper.assertTrue(loader.dataFingerprint() == 0L && !loader.isLoaded(), "初始未加载指纹应为 0");

        PreparableReloadListener failingSibling = new SimplePreparableReloadListener<Unit>() {
            @Override
            protected Unit prepare(ResourceManager manager, ProfilerFiller profiler) {
                throw new IllegalArgumentException("simulated bad datapack file in prepare");
            }

            @Override
            protected void apply(Unit prepared, ResourceManager manager, ProfilerFiller profiler) {
                // unreachable
            }
        };

        ReloadInstance failed = SimpleReloadInstance.of(
                resources,
                List.of(loader, failingSibling),
                Runnable::run,
                Runnable::run,
                CompletableFuture.completedFuture(Unit.INSTANCE),
                false);
        helper.assertTrue(failed.done().isCompletedExceptionally(), "同批监听器 prepare 失败时整次重载必须失败");
        helper.assertTrue(loader.dataFingerprint() == 0L && !loader.isLoaded(),
                "后置监听器 prepare 失败时, TarotCardLoader 不得提前 apply 更新牌表或指纹");

        ReloadInstance succeeded = SimpleReloadInstance.of(
                resources,
                List.of(loader),
                Runnable::run,
                Runnable::run,
                CompletableFuture.completedFuture(Unit.INSTANCE),
                false);
        helper.assertFalse(succeeded.done().isCompletedExceptionally(), "正常内置数据包重载应成功");
        helper.assertTrue(loader.isLoaded() && loader.dataFingerprint() != 0L,
                "正常重载后 TarotCardLoader 应加载全部 22 张牌并生成非零 FNV-1a 指纹");
        helper.succeed();
    }
}
