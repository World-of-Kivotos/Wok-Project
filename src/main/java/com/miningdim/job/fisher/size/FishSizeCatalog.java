package com.miningdim.job.fisher.size;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.miningdim.job.fisher.FishingDataGate;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.packs.resources.SimpleJsonResourceReloadListener;
import net.minecraft.server.packs.resources.SimplePreparableReloadListener;
import net.minecraft.util.GsonHelper;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 体型档案目录, 数据包路径 {@code data/<namespace>/fishing/sizes/*.json}。只在服务端使用: 物品上只留档位,
 * 客户端显示不需要档案。
 *
 * 与图鉴目录同一套纪律: 可选 MOD 门控走 {@link FishingDataGate}; 物品不存在、重复或数值非法时整次拒绝发布,
 * 保留此前完整目录。没有档案的物品永远不做体型结算。
 */
public final class FishSizeCatalog extends SimplePreparableReloadListener<FishSizeCatalog.Prepared> {
    public record Prepared(Map<ResourceLocation, FishSizeProfile> profiles) {
    }

    public static final int MAX_ENTRIES = 512;
    public static final FishSizeCatalog INSTANCE = new FishSizeCatalog();
    private static final Logger LOGGER = LoggerFactory.getLogger("miningdim/fishing");
    private static final Gson GSON = new Gson();
    private static final String DIRECTORY = "fishing/sizes";

    private volatile Map<ResourceLocation, FishSizeProfile> profiles = Map.of();

    public FishSizeCatalog() {
    }

    public FishSizeProfile profile(ResourceLocation itemId) {
        return profiles.get(itemId);
    }

    public FishSizeProfile profile(ItemStack stack) {
        return stack.isEmpty() ? null : profiles.get(BuiltInRegistries.ITEM.getKey(stack.getItem()));
    }

    public Map<ResourceLocation, FishSizeProfile> profiles() {
        return profiles;
    }

    public void clear() {
        profiles = Map.of();
    }

    @Override
    protected Prepared prepare(ResourceManager resources, ProfilerFiller profiler) {
        Map<ResourceLocation, JsonElement> parsed = new HashMap<>();
        SimpleJsonResourceReloadListener.scanDirectory(resources, DIRECTORY, GSON, parsed);
        return parseAll(parsed);
    }

    @Override
    protected void apply(Prepared prepared, ResourceManager resources, ProfilerFiller profiler) {
        profiles = prepared.profiles();
        LOGGER.info("Loaded {} fish size profiles", profiles.size());
    }

    /** 兼容既有单元测试的直接注入入口 (解析校验 + 原子替换)。 */
    public void apply(Map<ResourceLocation, JsonElement> parsed, ResourceManager resources, ProfilerFiller profiler) {
        apply(parseAll(parsed), resources, profiler);
    }

    private static Prepared parseAll(Map<ResourceLocation, JsonElement> parsed) {
        Map<ResourceLocation, FishSizeProfile> loaded = new LinkedHashMap<>();
        parsed.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(source -> {
            JsonObject root = GsonHelper.convertToJsonObject(source.getValue(), source.getKey().toString());
            if (!FishingDataGate.isAvailable(root)) {
                return;
            }
            for (JsonElement element : GsonHelper.getAsJsonArray(root, "entries")) {
                FishSizeProfile profile = parseEntry(GsonHelper.convertToJsonObject(element, "entry"));
                if (!BuiltInRegistries.ITEM.containsKey(profile.itemId())
                        || BuiltInRegistries.ITEM.get(profile.itemId()) == Items.AIR) {
                    throw new IllegalArgumentException("Unknown fish size item in " + source.getKey() + ": " + profile.itemId());
                }
                if (loaded.putIfAbsent(profile.itemId(), profile) != null) {
                    throw new IllegalArgumentException("Duplicate fish size item in " + source.getKey() + ": " + profile.itemId());
                }
                if (loaded.size() > MAX_ENTRIES) {
                    throw new IllegalArgumentException("Fish size catalog exceeds " + MAX_ENTRIES + " entries");
                }
            }
        });
        return new Prepared(Collections.unmodifiableMap(loaded));
    }

    static FishSizeProfile parseEntry(JsonObject json) {
        return new FishSizeProfile(new ResourceLocation(GsonHelper.getAsString(json, "item")),
                GsonHelper.getAsDouble(json, "min_cm"),
                GsonHelper.getAsDouble(json, "common_cm"),
                GsonHelper.getAsDouble(json, "max_cm"),
                GsonHelper.getAsDouble(json, "a"),
                GsonHelper.getAsDouble(json, "b"));
    }
}
