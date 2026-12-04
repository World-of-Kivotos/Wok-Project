package com.miningdim.job.tarot.card;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.miningdim.core.MiningConstants;
import com.miningdim.job.tarot.TarotArcana;
import com.miningdim.job.tarot.TarotQuality;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.FileToIdConverter;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.profiling.InactiveProfiler;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * hot-reload-config-datapack-05: 塔罗卡数据包 JSON 效果 ID 与数值范围校验回归用例。
 *
 * 置于 {@code com.miningdim.job.tarot.card} 包内以无反射直调 {@link TarotCardLoader#apply}，
 * 复用既有 {@code tarot} 批。
 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class TarotCardValidationGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "tarot";

    private TarotCardValidationGameTests() {
    }

    /** 22 份内置塔罗 JSON 必须全量通过校验 (覆盖 count=-1、vulnerabilityAmplifier=-1、mode=push/pull 与负 maxHealth)。 */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void allBuiltinTwentyTwoTarotCardsPassStrictValidation(GameTestHelper helper) {
        Map<ResourceLocation, JsonElement> builtin = loadBuiltinMap(helper);
        TarotCardLoader loader = new TarotCardLoader();
        loader.apply(builtin, null, InactiveProfiler.INSTANCE);
        helper.assertTrue(loader.isLoaded(), "22 份内置塔罗 JSON 必须全量加载成功");
        // 抽检特殊合法值未被误杀: 02_high_priestess (-1 易伤)、14_temperance (-1 全清)、16_tower (push/pull)。
        helper.assertTrue(loader.get(TarotArcana.HIGH_PRIESTESS).opsFor(TarotQuality.R, true)
                        .stream().anyMatch(op -> op.kind() == TarotEffectKind.SELF_PREMONITION_SCAN && op.amplifier() == -1),
                "02_high_priestess 应保留 vulnerabilityAmplifier == -1");
        helper.assertTrue(loader.get(TarotArcana.TEMPERANCE).opsFor(TarotQuality.SHINY, true)
                        .stream().anyMatch(op -> op.kind() == TarotEffectKind.AOE_ALLY_CLEANSE_LIMITED && op.count() == -1),
                "14_temperance 闪耀应保留 count == -1");
        helper.assertTrue(loader.get(TarotArcana.TOWER).opsFor(TarotQuality.R, true)
                        .stream().anyMatch(op -> op.kind() == TarotEffectKind.TARGET_TOWER_STRIKE
                                && ("push".equals(op.effectId()) || "pull".equals(op.effectId()))),
                "16_tower 应保留 mode=push/pull");
        helper.succeed();
    }

    /** 未知 effect / 非法 effects[] 在 apply 期抛 JsonParseException (含卡名) 且完整保留旧表。 */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void unknownEffectInReloadThrowsWithCardNameAndPreservesOldTable(GameTestHelper helper) {
        Map<ResourceLocation, JsonElement> valid = loadBuiltinMap(helper);
        TarotCardLoader loader = new TarotCardLoader();
        loader.apply(valid, null, InactiveProfiler.INSTANCE);
        TarotCardData previousFool = loader.get(TarotArcana.FOOL);

        // (1) 单项 effect 未知
        Map<ResourceLocation, JsonElement> badSingle = deepCopyMap(valid);
        ResourceLocation foolKey = keyOf(TarotArcana.FOOL);
        JsonObject foolObj = badSingle.get(foolKey).getAsJsonObject();
        foolObj.getAsJsonObject("shiny").getAsJsonArray("ops").add(JsonParser.parseString(
                "{\"kind\":\"self_potion\",\"effect\":\"minecraft:no_such_effect\",\"amplifier\":0,\"durationTicks\":100}"));
        assertApplyRejectsWithCard(helper, loader, badSingle, "00_fool", "effect");
        helper.assertTrue(loader.get(TarotArcana.FOOL) == previousFool, "重载失败后必须完整保留旧表实例");

        // (2) effects[] 数组含未知效果
        Map<ResourceLocation, JsonElement> badList = deepCopyMap(valid);
        JsonObject magObj = badList.get(keyOf(TarotArcana.MAGICIAN)).getAsJsonObject();
        magObj.getAsJsonObject("shiny").getAsJsonArray("ops").add(JsonParser.parseString(
                "{\"kind\":\"immunity\",\"durationTicks\":100,\"vulnerability\":false,\"effects\":[\"minecraft:speed\",\"bad:ghost\"]}"));
        assertApplyRejectsWithCard(helper, loader, badList, "01_magician", "effects[1]");
        helper.assertTrue(loader.get(TarotArcana.FOOL) == previousFool, "effects[] 失败后旧表不得被替换");

        helper.succeed();
    }

    /** 越界 durationTicks / periodTicks / chance / radius / amplifier / tower mode / shiny.cooldownTicks 均抛 JsonParseException。 */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void invalidNumericRangesAndTowerModeRejectedWithFieldName(GameTestHelper helper) {
        assertOpRejected(helper,
                "{\"kind\":\"self_potion\",\"effect\":\"minecraft:speed\",\"amplifier\":0,\"durationTicks\":-1}",
                "durationTicks");
        assertOpRejected(helper,
                "{\"kind\":\"self_potion\",\"effect\":\"minecraft:speed\",\"amplifier\":128,\"durationTicks\":20}",
                "amplifier");
        assertOpRejected(helper,
                "{\"kind\":\"self_heal_over_time\",\"amount\":4,\"periodTicks\":0,\"count\":3}",
                "periodTicks");
        assertOpRejected(helper,
                "{\"kind\":\"self_death_gamble\",\"chance\":1.5,\"amount\":10,\"durationTicks\":100,\"floorDown\":20}",
                "chance");
        assertOpRejected(helper,
                "{\"kind\":\"aoe_enemy_damage\",\"amount\":10,\"radius\":0}",
                "radius");
        assertOpRejected(helper,
                "{\"kind\":\"target_tower_strike\",\"amount\":10,\"radius\":6,\"force\":1.0,\"mode\":\"sideways\"}",
                "mode");
        assertOpRejected(helper,
                "{\"kind\":\"self_cleanse_limited\",\"count\":0}",
                "count");

        JsonObject badShinyCd = JsonParser.parseString(
                "{\"cooldownCategory\":\"buff\","
                        + "\"upright\":{\"tiers\":[[],[],[],[]]},"
                        + "\"reversed\":{\"tiers\":[[],[],[],[]]},"
                        + "\"shiny\":{\"cooldownTicks\":0,\"ops\":[]}}").getAsJsonObject();
        JsonParseException caught = null;
        try {
            TarotCardData.fromJson(badShinyCd);
        } catch (JsonParseException e) {
            caught = e;
        }
        helper.assertTrue(caught != null && caught.getMessage().contains("cooldownTicks"),
                "shiny.cooldownTicks=0 必须抛含 cooldownTicks 的 JsonParseException");
        helper.succeed();
    }

    /** job-tarot-10: 重载生成确定性非零指纹；数值改动后指纹变化；失败重载保留旧指纹。 */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void reloadDataFingerprintTracksContentAndPreservesOnFailure(GameTestHelper helper) {
        TarotCardLoader loader = new TarotCardLoader();
        helper.assertTrue(loader.dataFingerprint() == 0L, "未加载前 dataFingerprint 应为 0");

        Map<ResourceLocation, JsonElement> valid = loadBuiltinMap(helper);
        loader.apply(valid, null, InactiveProfiler.INSTANCE);
        long first = loader.dataFingerprint();
        helper.assertTrue(first != 0L, "加载完成后 dataFingerprint 必须非零");

        // 同内容再次重载应产生完全一致的指纹。
        loader.apply(deepCopyMap(valid), null, InactiveProfiler.INSTANCE);
        helper.assertTrue(loader.dataFingerprint() == first, "相同数据包重载后指纹应稳定不变");

        // 修改任意合法数值后指纹必须变化。
        Map<ResourceLocation, JsonElement> tweaked = deepCopyMap(valid);
        JsonObject foolShiny = tweaked.get(keyOf(TarotArcana.FOOL)).getAsJsonObject().getAsJsonObject("shiny");
        int origCd = foolShiny.get("cooldownTicks").getAsInt();
        foolShiny.addProperty("cooldownTicks", origCd + 20);
        loader.apply(tweaked, null, InactiveProfiler.INSTANCE);
        long second = loader.dataFingerprint();
        helper.assertTrue(second != 0L && second != first, "牌效 JSON 数值变化后 dataFingerprint 必须改变");

        // 重载失败不得覆盖已生效指纹。
        Map<ResourceLocation, JsonElement> broken = deepCopyMap(tweaked);
        broken.get(keyOf(TarotArcana.FOOL)).getAsJsonObject().getAsJsonObject("shiny")
                .addProperty("cooldownTicks", 0);
        assertApplyRejectsWithCard(helper, loader, broken, "00_fool", "cooldownTicks");
        helper.assertTrue(loader.dataFingerprint() == second, "失败重载必须保留旧 dataFingerprint");
        helper.succeed();
    }

    private static void assertApplyRejectsWithCard(GameTestHelper helper,
                                                   TarotCardLoader loader,
                                                   Map<ResourceLocation, JsonElement> map,
                                                   String expectedCardFragment,
                                                   String expectedFieldFragment) {
        JsonParseException caught = null;
        try {
            loader.apply(map, null, InactiveProfiler.INSTANCE);
        } catch (JsonParseException e) {
            caught = e;
        }
        helper.assertTrue(caught != null, "非法数据包必须抛 JsonParseException (" + expectedCardFragment + ")");
        String msg = caught.getMessage() == null ? "" : caught.getMessage();
        helper.assertTrue(msg.contains(expectedCardFragment) && msg.contains(expectedFieldFragment),
                "异常消息须同时包含卡名 '" + expectedCardFragment + "' 与字段名 '" + expectedFieldFragment
                        + "', 实得: " + msg);
    }

    private static void assertOpRejected(GameTestHelper helper, String json, String expectedField) {
        JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
        JsonParseException caught = null;
        try {
            TarotEffectOp.fromJson(obj);
        } catch (JsonParseException e) {
            caught = e;
        }
        helper.assertTrue(caught != null && caught.getMessage() != null && caught.getMessage().contains(expectedField),
                "预期抛含字段 '" + expectedField + "' 的 JsonParseException, 输入=" + json
                        + ", 实得=" + (caught == null ? "未抛" : caught.getMessage()));
    }

    private static ResourceLocation keyOf(TarotArcana arcana) {
        FileToIdConverter conv = FileToIdConverter.json("tarot/cards");
        ResourceLocation rp = arcana.dataKey();
        return conv.fileToId(new ResourceLocation(rp.getNamespace(), rp.getPath() + ".json"));
    }

    private static Map<ResourceLocation, JsonElement> loadBuiltinMap(GameTestHelper helper) {
        Map<ResourceLocation, JsonElement> map = new LinkedHashMap<>();
        for (TarotArcana arcana : TarotArcana.values()) {
            String cp = String.format("/data/miningdim/tarot/cards/%02d_%s.json", arcana.cardId(), arcana.id());
            try (InputStream in = TarotCardLoader.class.getResourceAsStream(cp)) {
                helper.assertTrue(in != null, "缺少内置塔罗 JSON: " + cp);
                try (InputStreamReader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                    map.put(keyOf(arcana), JsonParser.parseReader(reader));
                }
            } catch (IOException e) {
                throw new RuntimeException("读取内置塔罗 JSON 失败: " + cp, e);
            }
        }
        return map;
    }

    private static Map<ResourceLocation, JsonElement> deepCopyMap(Map<ResourceLocation, JsonElement> src) {
        Map<ResourceLocation, JsonElement> copy = new LinkedHashMap<>(src.size());
        for (Map.Entry<ResourceLocation, JsonElement> entry : src.entrySet()) {
            copy.put(entry.getKey(), entry.getValue().deepCopy());
        }
        return copy;
    }
}
