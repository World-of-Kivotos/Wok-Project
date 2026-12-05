package com.miningdim.core;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * resources-lang-06: 核验塔罗、铸甲师纳米特效/属性与陷阱矿石共 25 个翻译键在双语 lang 中齐全且占位符一致。
 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class CrossLangMinorGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "cross_lang_minor";

    private static final List<String> REQUIRED_KEYS = List.of(
            "message.miningdim.tarot.lovers.consent_granted",
            "message.miningdim.tarot.lovers.no_consent",
            "message.miningdim.tarot.exchange.done",
            "message.miningdim.tarot.exchange.not_enough",
            "effect.miningdim.nano.reshape",
            "effect.miningdim.nano.vitality",
            "effect.miningdim.nano.shield",
            "effect.miningdim.nano.totem",
            "effect.miningdim.nano.reshape.desc",
            "effect.miningdim.nano.vitality.desc",
            "effect.miningdim.nano.shield.desc",
            "effect.miningdim.nano.totem.desc",
            "stat.miningdim.engineer.durabilityPerTick",
            "stat.miningdim.engineer.failDamagePct",
            "stat.miningdim.engineer.intervalTicks",
            "stat.miningdim.engineer.healPctPerTick",
            "stat.miningdim.engineer.failDurabilityPct",
            "stat.miningdim.engineer.immunityTicks",
            "stat.miningdim.engineer.regenIntervalTicks",
            "stat.miningdim.engineer.maxCharges",
            "stat.miningdim.engineer.sharedCdTicks",
            "stat.miningdim.engineer.reviveHealthPct",
            "stat.miningdim.engineer.invulnTicks",
            "stat.miningdim.engineer.durabilityCostPct",
            "block.miningdim.trap_ore"
    );

    private CrossLangMinorGameTests() {
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void requiredCrossModuleLangKeysExistInBothLocales(GameTestHelper helper) {
        JsonObject zh = loadLang("assets/miningdim/lang/zh_cn.json");
        JsonObject en = loadLang("assets/miningdim/lang/en_us.json");
        for (String key : REQUIRED_KEYS) {
            helper.assertTrue(zh.has(key) && !zh.get(key).getAsString().isBlank(),
                    "zh_cn.json 缺少或为空翻译键: " + key);
            helper.assertTrue(en.has(key) && !en.get(key).getAsString().isBlank(),
                    "en_us.json 缺少或为空翻译键: " + key);
        }
        helper.assertTrue(countPercentS(zh.get("message.miningdim.tarot.exchange.done").getAsString()) == 2
                        && countPercentS(en.get("message.miningdim.tarot.exchange.done").getAsString()) == 2,
                "tarot.exchange.done 双语均须恰好含 2 个 %s");
        helper.assertTrue(countPercentS(zh.get("message.miningdim.tarot.exchange.not_enough").getAsString()) == 1
                        && countPercentS(en.get("message.miningdim.tarot.exchange.not_enough").getAsString()) == 1,
                "tarot.exchange.not_enough 双语均须恰好含 1 个 %s");
        helper.succeed();
    }

    private static JsonObject loadLang(String path) {
        try (InputStream stream = CrossLangMinorGameTests.class.getClassLoader().getResourceAsStream(path)) {
            if (stream == null) {
                throw new IllegalStateException("missing lang resource: " + path);
            }
            return JsonParser.parseReader(new InputStreamReader(stream, StandardCharsets.UTF_8)).getAsJsonObject();
        } catch (IOException e) {
            throw new IllegalStateException("failed to read lang resource: " + path, e);
        }
    }

    private static int countPercentS(String value) {
        int count = 0;
        int idx = 0;
        while ((idx = value.indexOf("%s", idx)) >= 0) {
            count++;
            idx += 2;
        }
        return count;
    }
}
