package com.miningdim.job.munitions.gunsmith;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.miningdim.core.MiningConstants;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.packs.resources.SimpleJsonResourceReloadListener;
import net.minecraft.server.packs.resources.SimplePreparableReloadListener;
import net.minecraft.util.GsonHelper;
import net.minecraft.util.profiling.ProfilerFiller;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Collectors;

/** 加载 data/miningdim/gunsmith/components/*.json 的组件平衡规则 (prepare 阶段解析校验, apply 原子替换)。 */
public final class GunsmithComponentRuleLoader
        extends SimplePreparableReloadListener<EnumMap<GunsmithPartVariant, GunsmithComponentRule>> {

    private static final Logger LOGGER = LoggerFactory.getLogger("miningdim/gunsmith");
    private static final Gson GSON = new GsonBuilder().create();
    private static final String DIRECTORY = "gunsmith/components";

    /**
     * 文件名到组件的严格映射。刻意不复用 GunsmithPartVariant.byId: 那里保留了 basic /
     * gehenna_high_speed_gas / mk_ax_a_receiver 三个存量物品迁移用的历史别名, 一旦让它们也能当文件名,
     * 同一个组件就会有两个"看起来合法"的规则文件互相覆盖。
     */
    private static final Map<String, GunsmithPartVariant> BY_FILE_NAME = Arrays
            .stream(GunsmithPartVariant.values())
            .collect(Collectors.toUnmodifiableMap(GunsmithPartVariant::id, variant -> variant));

    public GunsmithComponentRuleLoader() {
    }

    @Override
    protected EnumMap<GunsmithPartVariant, GunsmithComponentRule> prepare(
            ResourceManager manager, ProfilerFiller profiler) {
        Map<ResourceLocation, JsonElement> parsed = new HashMap<>();
        SimpleJsonResourceReloadListener.scanDirectory(manager, DIRECTORY, GSON, parsed);
        return parseAll(parsed);
    }

    @Override
    protected void apply(EnumMap<GunsmithPartVariant, GunsmithComponentRule> prepared,
                         ResourceManager manager, ProfilerFiller profiler) {
        GunsmithComponentRules.install(prepared);
        LOGGER.info("[miningdim] loaded {} gunsmith component rules", prepared.size());
    }

    void apply(Map<ResourceLocation, JsonElement> parsed, ResourceManager manager, ProfilerFiller profiler) {
        apply(parseAll(parsed), manager, profiler);
    }

    private static EnumMap<GunsmithPartVariant, GunsmithComponentRule> parseAll(
            Map<ResourceLocation, JsonElement> parsed) {
        EnumMap<GunsmithPartVariant, GunsmithComponentRule> loaded =
                new EnumMap<>(GunsmithPartVariant.class);
        loaded.put(GunsmithPartVariant.BASE, GunsmithComponentRule.identity());

        for (Map.Entry<ResourceLocation, JsonElement> entry : parsed.entrySet()) {
            ResourceLocation file = entry.getKey();
            if (!MiningConstants.MODID.equals(file.getNamespace())) {
                LOGGER.warn("[miningdim] ignoring gunsmith component rule outside the {} namespace: {}",
                        MiningConstants.MODID, file);
                continue;
            }
            GunsmithPartVariant variant = BY_FILE_NAME.get(file.getPath());
            if (variant == null) {
                LOGGER.error("[miningdim] ignoring unknown gunsmith component rule file {}:"
                        + " the file name must equal a registered variant id", file);
                continue;
            }
            if (variant == GunsmithPartVariant.BASE) {
                LOGGER.error("[miningdim] ignoring {}: the base gunsmith component rule is the"
                        + " identity rule and cannot be overridden", file);
                continue;
            }
            loaded.put(variant, GunsmithComponentRule.fromJson(
                    GsonHelper.convertToJsonObject(entry.getValue(), "gunsmith component rule")));
        }

        Map<GunsmithPartVariant, GunsmithComponentRule> builtIn = GunsmithComponentRules.defaults();
        for (GunsmithPartVariant variant : GunsmithPartVariant.values()) {
            if (loaded.containsKey(variant)) {
                continue;
            }
            LOGGER.error("[miningdim] gunsmith component rule {} is missing from the datapack snapshot"
                    + " (most likely a JSON parse failure in an override file, see the preceding"
                    + " \"Couldn't parse data file\" line); falling back to the built-in rule", variant.id());
            loaded.put(variant, builtIn.get(variant));
        }
        return loaded;
    }
}
