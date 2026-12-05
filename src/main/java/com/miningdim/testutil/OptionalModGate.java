package com.miningdim.testutil;

import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraftforge.fml.ModList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 可选 mod 缺席时的 GameTest 跳过守卫 (gametest-health-03)。
 * 缺席时统一输出固定前缀 {@value #SKIP_PREFIX} 的 WARN, 让本地质量门可见跳过项而非静默 succeed。
 */
public final class OptionalModGate {

    public static final String SKIP_PREFIX = "[gametest-skip]";
    private static final Logger LOGGER = LoggerFactory.getLogger("miningdim/gametest");

    private OptionalModGate() {
    }

    /**
     * 若可选 mod 未加载则打固定前缀 WARN 并调用 {@link GameTestHelper#succeed()}, 返回 {@code true} 表示应立即 return。
     */
    public static boolean skipIfAbsent(GameTestHelper helper, String modId, String testName, String reason) {
        if (ModList.get().isLoaded(modId)) {
            return false;
        }
        logSkip(modId, testName, reason);
        helper.succeed();
        return true;
    }

    /**
     * 检查可选 mod 是否已加载; 未加载时打固定前缀 WARN 并返回 {@code false} (供含降级断言的分段用例使用)。
     */
    public static boolean isLoadedOrLogSkip(String modId, String testName, String reason) {
        if (ModList.get().isLoaded(modId)) {
            return true;
        }
        logSkip(modId, testName, reason);
        return false;
    }

    private static void logSkip(String modId, String testName, String reason) {
        LOGGER.warn("{} mod={} test={} reason={}", SKIP_PREFIX, modId, testName, reason);
    }
}
