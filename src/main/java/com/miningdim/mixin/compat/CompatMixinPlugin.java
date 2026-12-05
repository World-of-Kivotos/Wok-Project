package com.miningdim.mixin.compat;

import net.minecraftforge.fml.loading.FMLLoader;
import net.minecraftforge.fml.loading.LoadingModList;
import net.minecraftforge.forgespi.language.IModFileInfo;
import net.minecraftforge.forgespi.language.IModInfo;
import org.jetbrains.annotations.Nullable;
import org.objectweb.asm.tree.ClassNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

/**
 * 可选兼容 mixin 版本门控插件 (core-infra-01)。
 *
 * <p>{@code TideOreFishMixin} 对 Tide {@value #REQUIRED_TIDE_VERSION} 的私有字段与方法签名声明了
 * {@code require = 1}；在 Mixin 0.8.5 中，即便配置 {@code required = false}，{@code InjectionError}
 * 仍会中止启动。因此在织入前即按 {@link FMLLoader#getLoadingModList()} 精确校验 Tide 版本，
 * 未安装或版本漂移时跳过该 mixin 并记 WARN，避免因版本不匹配崩服。
 */
public final class CompatMixinPlugin implements IMixinConfigPlugin {

    private static final Logger LOGGER = LoggerFactory.getLogger("miningdim/fishing");
    private static final String TIDE_MOD_ID = "tide";
    public static final String REQUIRED_TIDE_VERSION = "1.6.5";
    private static final String TIDE_MIXIN_SUFFIX = ".TideOreFishMixin";

    /** 纯函数版本判据：仅已安装版本精确等于 {@value #REQUIRED_TIDE_VERSION} 时返回 true。 */
    public static boolean shouldApplyTideMixin(@Nullable String installedTideVersion) {
        return REQUIRED_TIDE_VERSION.equals(installedTideVersion);
    }

    @Nullable
    private static String detectInstalledTideVersion() {
        LoadingModList modList = FMLLoader.getLoadingModList();
        if (modList == null) {
            return null;
        }
        IModFileInfo fileInfo = modList.getModFileById(TIDE_MOD_ID);
        if (fileInfo == null) {
            return null;
        }
        for (IModInfo mod : fileInfo.getMods()) {
            if (TIDE_MOD_ID.equals(mod.getModId())) {
                return mod.getVersion().toString();
            }
        }
        return null;
    }

    @Override
    public void onLoad(String mixinPackage) {
    }

    @Override
    public @Nullable String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        if (!mixinClassName.endsWith(TIDE_MIXIN_SUFFIX)) {
            return true;
        }
        String installed = detectInstalledTideVersion();
        boolean apply = shouldApplyTideMixin(installed);
        if (!apply && installed != null) {
            LOGGER.warn("Skipping TideOreFishMixin: requires tide {}, but installed version is {}",
                    REQUIRED_TIDE_VERSION, installed);
        }
        return apply;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
    }

    @Override
    public @Nullable List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }
}
