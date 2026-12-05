package com.miningdim.core;

import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.gametest.framework.GameTestRegistry;
import net.minecraft.gametest.framework.TestFunction;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.forgespi.language.ModFileScanData;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import com.electronwill.nightconfig.core.file.FileWatcher;
import org.objectweb.asm.Type;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.annotation.ElementType;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * {@link GameTestConfigWatchGuard} 的契约测试。
 *
 * 守卫本身是为了让质量门可信而存在的: 它一旦被摘掉或者挂错时机, 表面上什么都不会红, 只是全套用例
 * 重新开始随机变色 —— 而随机变色恰恰最容易被当成"重跑一次就好"糊过去。所以这里必须有一条会红的断言。
 *
 * 判据取磁盘这个独立事实源: 世界存档 serverconfig 目录下每一份 {@code miningdim-*.toml}, 都必须出现在
 * 守卫实际禁用过热重载的清单里。少一份就说明那一份的热重载还在, 也就还会自写自重载。
 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class GameTestConfigWatchGuardGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "core_config_watch_guard";

    private GameTestConfigWatchGuardGameTests() {
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void everyServerConfigFileHasItsHotReloadDisabled(GameTestHelper helper) {
        Set<Path> disabled = GameTestConfigWatchGuard.hotReloadDisabledFiles();
        helper.assertTrue(!disabled.isEmpty(),
                "守卫没跑: GameTestServer 起来了却一份配置热重载都没禁用, 检查 MiningDim 里的 register 调用"
                        + "与 ServerStartedEvent 的挂载");

        Path serverConfigDir = helper.getLevel().getServer().getWorldPath(
                net.minecraft.world.level.storage.LevelResource.ROOT).resolve("serverconfig");
        List<Path> onDisk = ownConfigFiles(serverConfigDir);
        helper.assertTrue(!onDisk.isEmpty(),
                "serverconfig 目录下一份 miningdim-*.toml 都没有, 断言失去意义: " + serverConfigDir);

        // 逐份比对: 磁盘上存在的, 守卫必须都禁用过热重载。比"数量相等"更严, 且不会因为新增配置而误红 ——
        // 新增一份配置只要走的是标准 registerConfig, 就会被 ModConfigEvent.Loading 一并收走。
        for (Path file : onDisk) {
            Path normalized = file.toAbsolutePath().normalize();
            boolean covered = disabled.stream()
                    .anyMatch(path -> path.toAbsolutePath().normalize().equals(normalized));
            helper.assertTrue(covered,
                    normalized.getFileName() + " 的热重载回调没被禁用; 它会在测试写配置时异步重载,"
                            + " 读到半截文件就把内存配置打成默认值");
        }
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void disabledReloadRetainsBalancedWatcherCleanup(GameTestHelper helper) throws IOException {
        // GameTest 写配置不应热重载，但 Forge 停服仍会对同一路径调用 removeWatch。
        Path directory = Files.createTempDirectory("wok-config-unload-");
        Path file = directory.resolve("probe.toml");
        Files.writeString(file, "value = 1\n");
        FileWatcher watcher = FileWatcher.defaultInstance();
        AtomicInteger reloads = new AtomicInteger();
        watcher.addWatch(file, reloads::incrementAndGet);
        GameTestConfigWatchGuard.disableHotReload(file);
        Files.writeString(file, "value = 2\n");
        helper.runAfterDelay(20, () -> {
            try {
                helper.assertTrue(reloads.get() == 0, "test config writes must not reload the config");
                watcher.removeWatch(file);
                watcher.addWatch(file, reloads::incrementAndGet);
                watcher.removeWatch(file);
                helper.succeed();
            } catch (IOException exception) {
                throw new UncheckedIOException(exception);
            } finally {
                try {
                    Files.delete(file);
                    Files.delete(directory);
                } catch (IOException exception) {
                    throw new UncheckedIOException(exception);
                }
            }
        });
    }

    /** gametest-health-04: 核对本 mod 扫描到的 @GameTest 注解总数与 GameTestRegistry 登记数一致, 防止漏写 @GameTestHolder。 */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void allAnnotatedGameTestsAreRegistered(GameTestHelper helper) {
        ModFileScanData scanData = ModList.get()
                .getModFileById(MiningConstants.MODID)
                .getFile()
                .getScanResult();
        Type gameTestType = Type.getType(GameTest.class);
        Type holderType = Type.getType(GameTestHolder.class);

        Set<String> holderClasses = new LinkedHashSet<>();
        for (ModFileScanData.AnnotationData ann : scanData.getAnnotations()) {
            if (ann.targetType() == ElementType.TYPE && holderType.equals(ann.annotationType())) {
                Object value = ann.annotationData().get("value");
                if (MiningConstants.MODID.equals(value)) {
                    holderClasses.add(ann.clazz().getClassName());
                }
            }
        }

        int annotatedCount = 0;
        Set<String> missingHolderClasses = new LinkedHashSet<>();
        for (ModFileScanData.AnnotationData ann : scanData.getAnnotations()) {
            if (ann.targetType() == ElementType.METHOD && gameTestType.equals(ann.annotationType())) {
                annotatedCount++;
                String className = ann.clazz().getClassName();
                if (!holderClasses.contains(className)) {
                    missingHolderClasses.add(className);
                }
            }
        }

        Collection<TestFunction> registered = GameTestRegistry.getAllTestFunctions();
        int registeredCount = registered.size();
        helper.assertTrue(annotatedCount > 0, "ModFileScanData 未扫描到任何 @GameTest 注解");
        helper.assertTrue(missingHolderClasses.isEmpty(),
                "存在带 @GameTest 却缺少 @GameTestHolder(\"" + MiningConstants.MODID + "\") 的类: "
                        + missingHolderClasses + " (annotated=" + annotatedCount
                        + ", registered=" + registeredCount + ", diff=" + (annotatedCount - registeredCount) + ")");
        helper.assertTrue(annotatedCount == registeredCount,
                "@GameTest 注解数与 GameTestRegistry 登记数不一致: annotated=" + annotatedCount
                        + ", registered=" + registeredCount + ", diff=" + (annotatedCount - registeredCount));
        helper.succeed();
    }

    private static List<Path> ownConfigFiles(Path serverConfigDir) {
        if (!Files.isDirectory(serverConfigDir)) {
            throw new IllegalStateException("找不到世界存档的 serverconfig 目录: " + serverConfigDir);
        }
        try (Stream<Path> files = Files.list(serverConfigDir)) {
            return files.filter(path -> {
                String name = path.getFileName().toString();
                return name.startsWith(MiningConstants.MODID + "-") && name.endsWith(".toml");
            }).toList();
        } catch (IOException exception) {
            throw new IllegalStateException("读取 serverconfig 目录失败: " + serverConfigDir, exception);
        }
    }
}
