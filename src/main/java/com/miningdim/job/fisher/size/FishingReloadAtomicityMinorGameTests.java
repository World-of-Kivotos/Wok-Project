package com.miningdim.job.fisher.size;

import com.miningdim.core.MiningConstants;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.PackResources;
import net.minecraft.server.packs.resources.PreparableReloadListener;
import net.minecraft.server.packs.resources.ReloadInstance;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.packs.resources.SimplePreparableReloadListener;
import net.minecraft.server.packs.resources.SimpleReloadInstance;
import net.minecraft.util.Unit;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.stream.Stream;

/** hot-reload-config-datapack-09: 钓鱼目录在 prepare 阶段校验, 坏文件阻断整批 SimpleReloadInstance, 前置监听器不 apply。 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class FishingReloadAtomicityMinorGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "fishing_minor_reload";

    private FishingReloadAtomicityMinorGameTests() {
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void badFishingSizeFileFailsInPrepareBeforeEarlierListenerApplies(GameTestHelper helper) {
        ResourceManager base = helper.getLevel().getServer().getResourceManager();
        PackResources pack = base.listPacks().findFirst().orElseThrow();
        // 合法 JSON 语法但引用不存在物品: 若校验留在 apply 阶段, prepare 会通过并导致前置监听器提前 apply。
        byte[] badJson = """
                {
                  "entries": [
                    {
                      "item": "miningdim:nonexistent_fish_for_reload_test",
                      "min_cm": 10.0,
                      "common_cm": 20.0,
                      "max_cm": 40.0,
                      "a": 2.0,
                      "b": 5.0
                    }
                  ]
                }
                """.getBytes(StandardCharsets.UTF_8);
        ResourceLocation badLoc = new ResourceLocation(MiningConstants.MODID, "fishing/sizes/zz_bad_test.json");
        ResourceManager overlaid = withExtraResource(base, "fishing/sizes", badLoc,
                new Resource(pack, () -> new ByteArrayInputStream(badJson)));

        AtomicInteger earlierApplied = new AtomicInteger();
        PreparableReloadListener earlier = new SimplePreparableReloadListener<String>() {
            @Override
            protected String prepare(ResourceManager manager, ProfilerFiller profiler) {
                return "new_generation";
            }

            @Override
            protected void apply(String prepared, ResourceManager manager, ProfilerFiller profiler) {
                earlierApplied.incrementAndGet();
            }
        };

        FishSizeCatalog catalog = new FishSizeCatalog();
        ReloadInstance instance = SimpleReloadInstance.of(
                overlaid,
                List.of(earlier, catalog),
                Runnable::run,
                Runnable::run,
                CompletableFuture.completedFuture(Unit.INSTANCE),
                false);

        helper.assertTrue(instance.done().isCompletedExceptionally(),
                "包含未知物品的钓鱼体型文件必须在 SimpleReloadInstance prepare 阶段令整次重载失败");
        helper.assertTrue(earlierApplied.get() == 0,
                "后置钓鱼加载器在 prepare 失败时, 排在前面的监听器不得执行 apply, got " + earlierApplied.get());
        helper.assertTrue(catalog.profiles().isEmpty(),
                "失败的重载不得写入半成品体型目录");
        helper.succeed();
    }

    private static ResourceManager withExtraResource(
            ResourceManager delegate, String targetDir, ResourceLocation extraLoc, Resource extra) {
        return new ResourceManager() {
            @Override
            public Set<String> getNamespaces() {
                return delegate.getNamespaces();
            }

            @Override
            public Optional<Resource> getResource(ResourceLocation location) {
                return extraLoc.equals(location) ? Optional.of(extra) : delegate.getResource(location);
            }

            @Override
            public List<Resource> getResourceStack(ResourceLocation location) {
                return extraLoc.equals(location) ? List.of(extra) : delegate.getResourceStack(location);
            }

            @Override
            public Map<ResourceLocation, Resource> listResources(String path, Predicate<ResourceLocation> filter) {
                Map<ResourceLocation, Resource> map = new LinkedHashMap<>(delegate.listResources(path, filter));
                if (targetDir.equals(path) && filter.test(extraLoc)) {
                    map.put(extraLoc, extra);
                }
                return map;
            }

            @Override
            public Map<ResourceLocation, List<Resource>> listResourceStacks(
                    String path, Predicate<ResourceLocation> filter) {
                return delegate.listResourceStacks(path, filter);
            }

            @Override
            public Stream<PackResources> listPacks() {
                return delegate.listPacks();
            }
        };
    }
}
