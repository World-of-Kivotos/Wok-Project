package com.miningdim.job.tarot.card;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonParseException;
import com.miningdim.job.tarot.TarotArcana;
import net.minecraft.resources.FileToIdConverter;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.packs.resources.SimpleJsonResourceReloadListener;
import net.minecraft.util.GsonHelper;
import net.minecraft.util.profiling.ProfilerFiller;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.EnumMap;
import java.util.Map;

/**
 * 塔罗牌效数值表 datapack 加载器 (TarotReader spec 第十一章; 仿 ORE_USE_DATAPACK 先例)。加载
 * data/miningdim/tarot/cards/*.json, 每张牌一份, 解析为 {@link TarotCardData}。
 *
 * reload 失败报错冒泡 (spec C9): 缺 22 张中任意一张、JSON 结构错误、缺必填字段, 都在 apply 期抛
 * IllegalStateException/JsonSyntaxException, 由原版资源重载边界报告 (不静默给默认效果)。
 *
 * 注册: 在 AddReloadListenerEvent (forgeBus) 内 event.addListener(this) (服务端数据包重载)。
 * 取用: {@link #get(TarotArcana)} 返回当前已加载表; 重载前/失败后取用抛出, 暴露装配问题。
 */
public final class TarotCardLoader extends SimpleJsonResourceReloadListener {

    private static final Logger LOGGER = LoggerFactory.getLogger("miningdim/tarot");
    private static final Gson GSON = new GsonBuilder().create();
    /** 数据目录: data/<ns>/tarot/cards/*.json (SimpleJsonResourceReloadListener 的 directory 参数)。 */
    private static final String DIRECTORY = "tarot/cards";
    private static final long FNV1A_OFFSET_BASIS = 0xcbf29ce484222325L;
    private static final long FNV1A_PRIME = 0x100000001b3L;

    private volatile Map<TarotArcana, TarotCardData> cards = new EnumMap<>(TarotArcana.class);
    /** 当前已加载 22 张牌 JSON 的 64 位 FNV-1a 指纹; 0 表示尚未加载 (例如专用服务器客户端或首次重载前)。 */
    private volatile long dataFingerprint = 0L;

    public TarotCardLoader() {
        super(GSON, DIRECTORY);
    }

    @Override
    protected void apply(Map<ResourceLocation, JsonElement> parsed, ResourceManager manager, ProfilerFiller profiler) {
        Map<TarotArcana, TarotCardData> loaded = new EnumMap<>(TarotArcana.class);
        // SimpleJsonResourceReloadListener 用 FileToIdConverter.json(DIRECTORY).fileToId 把扫到的物理文件
        // miningdim:tarot/cards/NN_id.json 去掉目录前缀与 .json 后缀后作为 parsed 键 (即 miningdim:NN_id)。
        // arcana.dataKey() 是含目录前缀的完整资源路径 miningdim:tarot/cards/NN_id (同时被 GameTest classpath
        // 读取复用), 即物理文件去掉 .json 的形态; 用同一 converter 的 fileToId 把它折算成 listener 实际入表的键,
        // 否则拿带前缀的 dataKey 直查 parsed 必然 miss -> 误报"缺张"导致服务端数据包加载失败、整套 GameTest 跑不起来。
        FileToIdConverter idConverter = FileToIdConverter.json(DIRECTORY);
        long hash = FNV1A_OFFSET_BASIS;
        for (TarotArcana arcana : TarotArcana.values()) {
            ResourceLocation resourcePath = arcana.dataKey();
            ResourceLocation physicalFile = new ResourceLocation(resourcePath.getNamespace(), resourcePath.getPath() + ".json");
            ResourceLocation key = idConverter.fileToId(physicalFile);
            JsonElement el = parsed.get(key);
            if (el == null) {
                // 缺张即数据包不完整 (spec C9: 不静默给默认, 直接报错冒泡让运维修复)。
                throw new IllegalStateException("Missing tarot card datapack entry: " + resourcePath
                        + " (expected data/" + resourcePath.getNamespace() + "/" + DIRECTORY + "/"
                        + String.format("%02d_%s.json", arcana.cardId(), arcana.id()) + ")");
            }
            TarotCardData data;
            try {
                data = TarotCardData.fromJson(GsonHelper.convertToJsonObject(el, "tarot card"));
            } catch (JsonParseException | IllegalArgumentException e) {
                throw new JsonParseException(
                        "Invalid tarot card datapack entry '" + resourcePath + "': " + e.getMessage(), e);
            }
            loaded.put(arcana, data);
            hash = fnv1aUpdate(hash, Integer.toString(arcana.cardId()));
            hash = fnv1aUpdateChar(hash, ':');
            hash = fnv1aUpdate(hash, el.toString());
            hash = fnv1aUpdateChar(hash, '\n');
        }
        // 先发布 cards 再发布非零指纹，保证看到新指纹的读线程必然可见新表 (volatile happens-before)。
        this.cards = loaded;
        this.dataFingerprint = hash == 0L ? 1L : hash;
        LOGGER.info("[miningdim] loaded {} tarot card effect tables", loaded.size());
    }

    /** 取某牌的效果数值表; 未加载 (重载前/失败) 抛出冒泡 (装配缺陷暴露, 不静默)。 */
    public TarotCardData get(TarotArcana arcana) {
        TarotCardData data = cards.get(arcana);
        if (data == null) {
            throw new IllegalStateException("Tarot card data not loaded for " + arcana
                    + " (datapack reload not completed or failed)");
        }
        return data;
    }

    /** 是否已加载全部 22 张 (供用牌前快速判定; 未加载时 use 应拒绝并提示)。 */
    public boolean isLoaded() {
        return cards.size() == TarotArcana.COUNT;
    }

    /**
     * 当前已加载 22 张牌 JSON 的内容指纹; 未加载或重载从未成功时返回 {@code 0L}，成功加载后恒非零。
     * 重载失败抛出时保留旧表与旧指纹。
     */
    public long dataFingerprint() {
        return dataFingerprint;
    }

    private static long fnv1aUpdate(long hash, String text) {
        long h = hash;
        for (int i = 0; i < text.length(); i++) {
            h = fnv1aUpdateChar(h, text.charAt(i));
        }
        return h;
    }

    private static long fnv1aUpdateChar(long hash, char c) {
        long h = hash ^ (c & 0xffL);
        h *= FNV1A_PRIME;
        h ^= (c >>> 8) & 0xffL;
        h *= FNV1A_PRIME;
        return h;
    }
}
