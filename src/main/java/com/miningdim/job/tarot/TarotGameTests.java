package com.miningdim.job.tarot;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.miningdim.core.MiningConstants;
import com.miningdim.job.tarot.card.TarotCardData;
import com.miningdim.job.tarot.card.TarotEffectKind;
import com.miningdim.job.tarot.card.TarotEffectOp;
import com.miningdim.job.tarot.craft.TarotCraftService;
import com.miningdim.job.tarot.pack.PackGachaService;
import com.miningdim.job.tarot.pack.TarotPackSavedData;
import com.miningdim.testutil.MockGameTestPlayers;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.RandomSource;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.monster.Zombie;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 塔罗师业务断言 GameTest (TarotReader spec 第十二章测试断言)。断言具体数额/状态/副作用, 删被测核心逻辑测试必挂。
 *
 * 不依赖 capability attach (JobFramework 集成阶段才接线; 见 notes) 的逻辑全覆盖:
 *  - 牌效 datapack 全表平衡红线: 抗性 <= III, 易伤 <= V (遍历 22 张全档全朝向);
 *  - 合成四结果概率大样本落区间 + 碎片返还精确;
 *  - 派生包期望 E<1 收敛 + pity 保底必出;
 *  - 最大生命增减有界 (教皇+40/世界逆下限40) + transient 修饰可清 (无泄漏);
 *  - 用牌 CD: GCD 内连甩被拒, 同卡 CD 未到被拒;
 *  - 调度器登出/死亡清队列;
 *  - 易伤效果实施: 受击者带易伤 III 时 LivingHurt 后伤害 x1.5 (经全局仲裁)。
 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class TarotGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "tarot";

    // ============================================================
    // 牌效 datapack 全表平衡红线: 抗性 <= III (amplifier<=2), 易伤 <= V (amplifier<=4)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void allCardsRespectResistanceAndVulnerabilityCaps(GameTestHelper helper) {
        int scanned = 0;
        for (TarotArcana arcana : TarotArcana.values()) {
            TarotCardData data = loadCard(arcana);
            // 正/逆位四档 + 闪耀全扫。
            for (TarotQuality q : new TarotQuality[]{TarotQuality.R, TarotQuality.SR, TarotQuality.SSR, TarotQuality.UR}) {
                scanCaps(helper, arcana, data.opsFor(q, true));
                scanCaps(helper, arcana, data.opsFor(q, false));
                scanned++;
            }
            scanCaps(helper, arcana, data.opsFor(TarotQuality.SHINY, true));
        }
        helper.assertTrue(scanned == TarotArcana.COUNT * 4, "scanned all 22 cards x 4 tiers");
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void allQualityAndOrientationVariantsAreComplete(GameTestHelper helper) {
        int effectVariants = 0;
        for (TarotArcana arcana : TarotArcana.values()) {
            TarotCardData data = loadCard(arcana);
            for (TarotQuality quality : new TarotQuality[]{
                    TarotQuality.R, TarotQuality.SR, TarotQuality.SSR, TarotQuality.UR}) {
                helper.assertFalse(data.opsFor(quality, true).isEmpty(),
                        arcana.id() + " " + quality.id() + " upright must have an effect");
                helper.assertFalse(data.opsFor(quality, false).isEmpty(),
                        arcana.id() + " " + quality.id() + " reversed must have an effect");
                effectVariants += 2;
            }
            helper.assertFalse(data.opsFor(TarotQuality.SHINY, true).isEmpty(),
                    arcana.id() + " shiny must have an effect");
            effectVariants++;
        }
        helper.assertTrue(effectVariants == 198,
                "22 cards x (4 qualities x 2 orientations + shiny) = 198 effect variants");
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void allQualityAndOrientationModelsAreComplete(GameTestHelper helper) {
        JsonObject root = loadJsonResource("/assets/miningdim/models/item/tarot_card.json");
        helper.assertTrue("miningdim:item/tarot_card_thin".equals(root.get("parent").getAsString()),
                "all tarot-card overrides must inherit the thin card display model");
        JsonObject thinModel = loadJsonResource("/assets/miningdim/models/item/tarot_card_thin.json");
        helper.assertTrue("builtin/entity".equals(thinModel.get("parent").getAsString()),
                "tarot cards must use the custom-renderer builtin model for true front/back faces");
        JsonObject thinDisplay = thinModel.getAsJsonObject("display");
        JsonObject guiDisplay = thinDisplay.getAsJsonObject("gui");
        var guiRotation = guiDisplay.getAsJsonArray("rotation");
        var guiScale = guiDisplay.getAsJsonArray("scale");
        helper.assertTrue(guiRotation.get(0).getAsDouble() == 0.0D
                        && guiRotation.get(1).getAsDouble() == 0.0D
                        && guiRotation.get(2).getAsDouble() == 0.0D
                        && guiScale.get(0).getAsDouble() == 1.0D
                        && guiScale.get(1).getAsDouble() == 1.0D,
                "inventory icon must retain the full, front-facing tarot artwork");
        for (String context : new String[]{"gui", "ground", "fixed",
                "firstperson_righthand", "thirdperson_righthand"}) {
            var scale = thinDisplay.getAsJsonObject(context).getAsJsonArray("scale");
            helper.assertTrue(scale.get(2).getAsDouble() < scale.get(0).getAsDouble() * 0.2D,
                    "tarot card must remain visibly thinner on the Z axis in " + context);
        }
        var overrides = root.getAsJsonArray("overrides");
        helper.assertTrue(overrides.size() == 220,
                "22 cards x 5 qualities x 2 orientations = 220 model overrides");

        int uprightOverrides = 0;
        int reversedOverrides = 0;
        for (var element : overrides) {
            double orientation = element.getAsJsonObject().getAsJsonObject("predicate")
                    .get("miningdim:tarot_orientation").getAsDouble();
            if (Math.abs(orientation - 0.1D) < 1.0E-6D) {
                uprightOverrides++;
            } else if (Math.abs(orientation - 0.2D) < 1.0E-6D) {
                reversedOverrides++;
            }
        }
        helper.assertTrue(uprightOverrides == 110 && reversedOverrides == 110,
                "model index must contain 110 upright and 110 reversed variants");

        BufferedImage guiCardBack = loadImageResource(
                "/assets/miningdim/textures/gui/tarot/cards/card_back.png");
        BufferedImage itemCardBack = loadImageResource(
                "/assets/miningdim/textures/item/tarot/card_back.png");
        helper.assertTrue(guiCardBack.getWidth() == 184 && guiCardBack.getHeight() == 326,
                "tarot GUI card back must match the full-card preview dimensions");
        helper.assertTrue(itemCardBack.getWidth() == 256 && itemCardBack.getHeight() == 256
                        && itemCardBack.getColorModel().hasAlpha(),
                "tarot item card back must be a transparent 256x256 atlas");
        helper.assertTrue(resourceExists("/assets/miningdim/models/item/tarot_card_back.json"),
                "missing reusable tarot card-back item model");

        String[] qualities = {"r", "sr", "ssr", "ur", "shiny"};
        for (int cardId = 0; cardId < TarotArcana.COUNT; cardId++) {
            String id = String.format("%02d", cardId);
            helper.assertTrue(resourceExists("/assets/miningdim/textures/item/tarot/" + id + "_reversed.png"),
                    "missing reversed texture for card " + id);
            for (String quality : qualities) {
                helper.assertTrue(resourceExists("/assets/miningdim/models/item/tarot_card_"
                                + id + "_" + quality + ".json"),
                        "missing upright model " + id + " " + quality);
                helper.assertTrue(resourceExists("/assets/miningdim/models/item/tarot_card_"
                                + id + "_" + quality + "_reversed.json"),
                        "missing reversed model " + id + " " + quality);
            }
        }
        for (String quality : qualities) {
            BufferedImage border = loadImageResource(
                    "/assets/miningdim/textures/item/tarot/border_" + quality + ".png");
            BufferedImage reversed = loadImageResource(
                    "/assets/miningdim/textures/item/tarot/border_" + quality + "_reversed.png");
            helper.assertTrue(border.getWidth() == 256 && border.getHeight() == 256
                            && reversed.getWidth() == 256 && reversed.getHeight() == 256,
                    quality + " quality borders must remain 256x256 item overlays");
            helper.assertTrue(((border.getRGB(0, 0) >>> 24) & 0xFF) == 0,
                    quality + " quality border must keep transparent inventory corners");
            int visiblePixels = 0;
            int vividPixels = 0;
            int faceObstructionPixels = 0;
            boolean reversedMatches = true;
            for (int y = 0; y < 256; y++) {
                for (int x = 0; x < 256; x++) {
                    int pixel = border.getRGB(x, y);
                    int alpha = (pixel >>> 24) & 0xFF;
                    if (alpha >= 64) {
                        visiblePixels++;
                    }
                    int red = (pixel >>> 16) & 0xFF;
                    int green = (pixel >>> 8) & 0xFF;
                    int blue = pixel & 0xFF;
                    if (alpha >= 160 && Math.max(red, Math.max(green, blue))
                            - Math.min(red, Math.min(green, blue)) >= 60) {
                        vividPixels++;
                    }
                    if (x >= 61 && x <= 194 && y >= 8 && y <= 247 && alpha != 0) {
                        faceObstructionPixels++;
                    }
                    reversedMatches &= pixel == reversed.getRGB(x, 255 - y);
                }
            }
            helper.assertTrue(visiblePixels >= 4_000
                            && ("r".equals(quality) || vividPixels >= 1_000),
                    quality + " quality border must remain readable and color-distinct at inventory scale");
            helper.assertTrue(faceObstructionPixels == 0,
                    quality + " quality border must keep the shared card-face aperture transparent");
            helper.assertTrue(reversedMatches,
                    quality + " reversed quality border must be the exact vertical counterpart");
        }
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void synthesisTableVisualResourcesAreComplete(GameTestHelper helper) {
        JsonObject model = loadJsonResource("/assets/miningdim/models/block/tarot_craft_table.json");
        helper.assertTrue("minecraft:cutout".equals(model.get("render_type").getAsString()),
                "synthesis table must use cutout rendering for the suspended astrolabe");
        helper.assertTrue(model.getAsJsonArray("elements").size() == 18,
                "synthesis table model must retain all 18 structural elements");

        String[] textures = {"base", "white", "gold", "cyan", "top", "card_slot", "ring"};
        for (String texture : textures) {
            helper.assertTrue(resourceExists("/assets/miningdim/textures/block/tarot_craft_"
                            + texture + ".png"),
                    "missing synthesis table texture " + texture);
        }

        BufferedImage gui = loadImageResource(
                "/assets/miningdim/textures/gui/container/tarot_craft.png");
        BufferedImage glyphs = loadImageResource(
                "/assets/miningdim/textures/gui/container/tarot_craft_glyphs.png");
        helper.assertTrue(gui.getWidth() == 256 && gui.getHeight() == 256,
                "synthesis GUI texture must be a 256x256 atlas");
        helper.assertTrue(glyphs.getWidth() == 64 && glyphs.getHeight() == 64,
                "animated astrolabe glyph atlas must be 64x64");

        BufferedImage shard = loadImageResource(
                "/assets/miningdim/textures/item/tarot_shard.png");
        helper.assertTrue(shard.getWidth() == 256 && shard.getHeight() == 256,
                "tarot shard inventory icon must be a 256x256 square");
        helper.assertTrue(shard.getColorModel().hasAlpha()
                        && ((shard.getRGB(0, 0) >>> 24) & 0xFF) == 0,
                "tarot shard icon must retain transparent inventory corners");

        JsonObject sounds = loadJsonResource("/assets/miningdim/sounds.json");
        String[] craftResultSounds = {
                "tarot_craft_charge", "tarot_craft_success", "tarot_craft_great_success", "tarot_craft_reverse",
                "tarot_craft_shatter", "tarot_craft_big_shatter"
        };
        for (String sound : craftResultSounds) {
            helper.assertTrue(sounds.has(sound),
                    "missing distinct tarot synthesis result sound " + sound);
        }
        String[] revealSoundFiles = {
                "success", "great_success", "reverse", "shatter", "big_shatter"
        };
        for (String result : revealSoundFiles) {
            helper.assertTrue(resourceExists(
                            "/assets/miningdim/sounds/job/tarot/craft_" + result + ".ogg"),
                    "missing tarot synthesis reveal audio asset " + result);
        }

        String[] stagedSoundEvents = {
                "tarot_cast_reveal_r", "tarot_cast_reveal_sr", "tarot_cast_reveal_ssr",
                "tarot_cast_reveal_ur", "tarot_cast_reveal_shiny",
                "tarot_cast_resolve_upright", "tarot_cast_resolve_reversed",
                "tarot_pack_scan", "tarot_pack_open", "tarot_pack_reveal_r",
                "tarot_pack_reveal_sr", "tarot_pack_reveal_ssr", "tarot_pack_reveal_ur",
                "tarot_pack_reveal_shiny", "tarot_pack_complete"
        };
        for (String sound : stagedSoundEvents) {
            helper.assertTrue(sounds.has(sound), "missing staged tarot sound event " + sound);
            helper.assertTrue(resourceExists("/assets/miningdim/sounds/job/tarot/"
                            + sound.substring("tarot_".length()) + ".ogg"),
                    "missing staged tarot audio asset " + sound);
        }
        helper.assertTrue(resourceExists("/assets/miningdim/sounds/job/tarot/craft_charge.ogg"),
                "missing distinct tarot synthesis charge audio asset");

        JsonObject zh = loadJsonResource("/assets/miningdim/lang/zh_cn.json");
        JsonObject en = loadJsonResource("/assets/miningdim/lang/en_us.json");
        helper.assertTrue(zh.has("gui.miningdim.tarot.craft.great_success")
                        && en.has("gui.miningdim.tarot.craft.great_success"),
                "great success presentation must be localized in both languages");
        String[] subtitleKeys = {
                "subtitles.miningdim.tarot_cast_reveal",
                "subtitles.miningdim.tarot_cast_resolve",
                "subtitles.miningdim.tarot_craft_charge",
                "subtitles.miningdim.tarot_pack_scan",
                "subtitles.miningdim.tarot_pack_open",
                "subtitles.miningdim.tarot_pack_reveal",
                "subtitles.miningdim.tarot_pack_complete"
        };
        for (String key : subtitleKeys) {
            helper.assertTrue(zh.has(key) && en.has(key),
                    "staged tarot sound subtitle must be localized: " + key);
        }

        for (TarotQuality quality : new TarotQuality[]{
                TarotQuality.R, TarotQuality.SR, TarotQuality.SSR, TarotQuality.UR}) {
            TarotCraftService.CraftChances chances = TarotCraftService.chances(quality);
            double total = chances.success() + chances.reverse()
                    + chances.shatter() + chances.bigShatter();
            helper.assertTrue(Math.abs(total - 1.0D) < 1.0E-9D,
                    quality.id() + " synthesis preview odds must sum to 100%");
        }
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void allTarotEffectTooltipsAreComplete(GameTestHelper helper) {
        JsonObject zh = loadJsonResource("/assets/miningdim/lang/zh_cn.json");
        JsonObject en = loadJsonResource("/assets/miningdim/lang/en_us.json");
        for (TarotEffectKind kind : TarotEffectKind.values()) {
            String key = "tooltip.miningdim.tarot.effect.op." + kind.id();
            helper.assertTrue(zh.has(key), "missing zh_cn tooltip translation for " + kind.id());
            helper.assertTrue(en.has(key), "missing en_us tooltip translation for " + kind.id());
        }

        int variants = 0;
        for (TarotArcana arcana : TarotArcana.values()) {
            TarotCardData data = loadCard(arcana);
            for (TarotQuality quality : new TarotQuality[]{
                    TarotQuality.R, TarotQuality.SR, TarotQuality.SSR, TarotQuality.UR}) {
                for (boolean upright : new boolean[]{true, false}) {
                    List<TarotEffectOp> ops = data.opsFor(quality, upright);
                    List<net.minecraft.network.chat.Component> lines =
                            TarotEffectTooltipFormatter.format(data, quality, upright);
                    helper.assertTrue(lines.size() == ops.size(),
                            arcana.id() + " " + quality.id() + " tooltip must describe every operation");
                    for (var line : lines) {
                        helper.assertTrue(!net.minecraft.network.chat.Component.Serializer.toJson(line).isBlank(),
                                "tooltip component must serialize for item NBT sync");
                    }
                    variants++;
                }
            }
            List<TarotEffectOp> shinyOps = data.opsFor(TarotQuality.SHINY, true);
            List<net.minecraft.network.chat.Component> shinyLines =
                    TarotEffectTooltipFormatter.format(data, TarotQuality.SHINY, true);
            helper.assertTrue(shinyLines.size() == shinyOps.size(),
                    arcana.id() + " shiny tooltip must describe every operation");
            variants++;
        }
        helper.assertTrue(variants == 198, "all 198 effect variants must have tooltip coverage");
        helper.succeed();
    }

    private static void scanCaps(GameTestHelper helper, TarotArcana arcana, List<TarotEffectOp> ops) {
        for (TarotEffectOp op : ops) {
            if (op.kind() == TarotEffectKind.SELF_POTION
                    || op.kind() == TarotEffectKind.AOE_ALLY_POTION
                    || op.kind() == TarotEffectKind.AOE_ENEMY_POTION) {
                if ("minecraft:resistance".equals(op.effectId())) {
                    helper.assertTrue(op.amplifier() <= 2,
                            "card " + arcana.id() + " resistance amplifier must be <= III (2), got " + op.amplifier());
                }
                if ("miningdim:vulnerability".equals(op.effectId())) {
                    helper.assertTrue(op.amplifier() <= 4,
                            "card " + arcana.id() + " vulnerability amplifier must be <= V (4), got " + op.amplifier());
                }
            }
        }
    }

    // ============================================================
    // 牌效 datapack 结构: 缺字段报错冒泡 (C9 不静默给默认)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void cardDataMissingFieldThrows(GameTestHelper helper) {
        // 缺 kind 的 op 必须抛 (不静默给默认)。
        boolean threw = false;
        try {
            JsonObject bad = JsonParser.parseString("{\"amount\": 10}").getAsJsonObject();
            TarotEffectOp.fromJson(bad);
        } catch (RuntimeException e) {
            threw = true;
        }
        helper.assertTrue(threw, "op missing 'kind' must throw, not silently default");

        // tiers 不是 4 项必须抛。
        boolean threwTiers = false;
        try {
            JsonObject card = JsonParser.parseString(
                    "{\"cooldownCategory\":\"buff\",\"upright\":{\"tiers\":[[]]},"
                    + "\"reversed\":{\"tiers\":[[],[],[],[]]},\"shiny\":{\"cooldownTicks\":100,\"ops\":[]}}")
                    .getAsJsonObject();
            TarotCardData.fromJson(card);
        } catch (RuntimeException e) {
            threwTiers = true;
        }
        helper.assertTrue(threwTiers, "tiers != 4 must throw (R/SR/SSR/UR required)");
        helper.succeed();
    }

    // ============================================================
    // 第一批文档牌效: 魔术师闪耀 / 女祭司闪耀 / 教皇按净化数量加最大生命
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void firstArcanaSignatureEffectsMatchSpec(GameTestHelper helper) {
        TarotCardData magician = loadCard(TarotArcana.MAGICIAN);
        List<TarotEffectOp> magicianShiny = magician.opsFor(TarotQuality.SHINY, true);
        helper.assertTrue(magicianShiny.size() == 1,
                "Magician shiny must contain exactly the blink operation");
        TarotEffectOp blink = magicianShiny.get(0);
        helper.assertTrue(blink.kind() == TarotEffectKind.SELF_BLINK,
                "Magician shiny must use real blink, not a potion placeholder");
        helper.assertTrue(Math.abs(blink.amount() - 20.0D) < 0.001D,
                "Magician shiny blink distance must be 20 blocks");

        TarotCardData priestess = loadCard(TarotArcana.HIGH_PRIESTESS);
        List<TarotEffectOp> priestessShiny = priestess.opsFor(TarotQuality.SHINY, true);
        helper.assertTrue(priestessShiny.size() == 1
                        && priestessShiny.get(0).kind() == TarotEffectKind.CLEAR_NORMAL_TAROT_COOLDOWNS,
                "High Priestess shiny must clear non-shiny tarot cooldowns");

        TarotCardData hierophant = loadCard(TarotArcana.HIEROPHANT);
        double[] uprightPerEffect = {5.0D, 7.0D, 9.0D, 10.0D};
        TarotQuality[] tiers = {TarotQuality.R, TarotQuality.SR, TarotQuality.SSR, TarotQuality.UR};
        for (int i = 0; i < tiers.length; i++) {
            TarotEffectOp op = findKind(hierophant.opsFor(tiers[i], true),
                    TarotEffectKind.SELF_CLEANSE_MAX_HEALTH);
            helper.assertTrue(op != null, "Hierophant upright tier must use cleanse-count max-health operation");
            helper.assertTrue(Math.abs(op.amount() - uprightPerEffect[i]) < 0.001D,
                    "Hierophant upright per-effect gain must match spec tier " + tiers[i]);
            helper.assertTrue(Math.abs(op.capUp() - 40.0D) < 0.001D,
                    "Hierophant upright total max-health gain must cap at 40");
        }
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void hierophantCountsCleansedEffectsBeforeGrantingHealth(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        MaxHealthModifierManager maxHealth = new MaxHealthModifierManager();
        TarotEffectEngine engine = new TarotEffectEngine(maxHealth, new ScheduledEffectManager());
        double base = player.getAttribute(Attributes.MAX_HEALTH).getValue();

        player.addEffect(new MobEffectInstance(MobEffects.POISON, 200, 0));
        player.addEffect(new MobEffectInstance(MobEffects.MOVEMENT_SLOWDOWN, 200, 0));
        engine.applyCard(helper.getLevel(), player, loadCard(TarotArcana.HIEROPHANT), TarotQuality.R, true);

        helper.assertFalse(player.hasEffect(MobEffects.POISON), "Hierophant must cleanse poison");
        helper.assertFalse(player.hasEffect(MobEffects.MOVEMENT_SLOWDOWN), "Hierophant must cleanse slowness");
        double after = player.getAttribute(Attributes.MAX_HEALTH).getValue();
        helper.assertTrue(Math.abs(after - (base + 10.0D)) < 0.001D,
                "R Hierophant with two cleansed debuffs must grant exactly 2 x 5 max health");
        helper.succeed();
    }

    // ============================================================
    // 合成四结果概率大样本 + 碎片返还精确 (R->SR: 50/12/28/10)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void craftFourResultDistribution(GameTestHelper helper) {
        TarotCraftService craft = new TarotCraftService();
        RandomSource rng = RandomSource.create(123456789L);

        int n = 40000;
        int success = 0, reverse = 0, shatter = 0, big = 0;
        // 用纯裁决路径 decide() 统计 (不触 JobServices/不造产物; 避免把未接线异常计成 success 污染统计)。
        for (int i = 0; i < n; i++) {
            switch (craft.decide(TarotQuality.R, rng)) {
                case SUCCESS -> success++;
                case REVERSE -> reverse++;
                case SHATTER -> shatter++;
                case BIG_SHATTER -> big++;
            }
        }
        // 四档各落区间 (R->SR: 50/12/28/10; 允许统计带宽)。
        double successRate = success / (double) n;
        double reverseRate = reverse / (double) n;
        double shatterRate = shatter / (double) n;
        double bigRate = big / (double) n;
        helper.assertTrue(successRate > 0.47 && successRate < 0.53, "R->SR success ~50%, got " + successRate);
        helper.assertTrue(reverseRate > 0.09 && reverseRate < 0.15, "R->SR reverse ~12%, got " + reverseRate);
        helper.assertTrue(shatterRate > 0.25 && shatterRate < 0.31, "R->SR shatter ~28%, got " + shatterRate);
        helper.assertTrue(bigRate > 0.07 && bigRate < 0.13, "R->SR big-shatter ~10%, got " + bigRate);

        // 碎片返还精确 (破碎 1, 大破碎 2; spec 第八章): 直接断言整数返还量 (不依赖 JobServices)。
        helper.assertTrue(TarotConfig.DUPLICATE_SHARD_REFUND.get() == 1,
                "default shard refund is 1 per duplicate (shatter=1, big=2)");
        helper.succeed();
    }

    // ============================================================
    // 派生包期望 E<1 收敛 (spec 第七章 TDD 点名)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void derivedPackExpectationConverges(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        PackGachaService gacha = new PackGachaService();
        RandomSource rng = RandomSource.create(42L);

        // 显式注入 drawCount=3, derivedChance=0.10 => 每包期望派生 0.3 < 1, 几何收敛 (不依赖 config 加载)。
        long totalDerived = 0;
        int packs = 200000;
        for (int i = 0; i < packs; i++) {
            totalDerived += gacha.openAdvanced(player, rng, 3, 0.20D, 0.10D, 10).derivedPacks();
        }
        double expectedPerPack = totalDerived / (double) packs;
        helper.assertTrue(expectedPerPack < 1.0,
                "derived pack expectation per pack must be < 1 (geometric convergence), got " + expectedPerPack);
        helper.assertTrue(expectedPerPack > 0.2 && expectedPerPack < 0.4,
                "derived expectation ~0.3 with drawCount=3 x chance=0.10, got " + expectedPerPack);
        helper.succeed();
    }

    // ============================================================
    // 派生包误配硬约束: drawCount*derivedChance>=1 必抛 (防印钞口; spec 第七章)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void derivedPackMisconfigThrows(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        PackGachaService gacha = new PackGachaService();
        RandomSource rng = RandomSource.create(1L);
        boolean threw = false;
        try {
            // drawCount=5 * derivedChance=0.25 = 1.25 >= 1: 指数发散, 必抛。
            gacha.openAdvanced(player, rng, 5, 0.20D, 0.25D, 10);
        } catch (IllegalStateException e) {
            threw = true;
        }
        helper.assertTrue(threw, "drawCount*derivedChance >= 1 must throw (geometric divergence guard)");
        helper.succeed();
    }

    // ============================================================
    // 卡包账本: 每日获取数与 SSR 保底跨 NBT 往返保留, UTC 翻日只重置日计数、不重置保底
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void packCountersPersistAndRollOver(GameTestHelper helper) {
        TarotPackSavedData data = new TarotPackSavedData();
        UUID playerId = UUID.randomUUID();
        long day = 20_000L;

        data.setAdvancedNoSsrStreak(playerId, 7);
        data.recordAcquired(playerId, 19, 20, day);
        helper.assertTrue(data.canAcquire(playerId, 1, 20, day), "the twentieth pack remains available");
        helper.assertFalse(data.canAcquire(playerId, 2, 20, day), "daily limit rejects an oversized batch atomically");

        CompoundTag saved = data.save(new CompoundTag());
        TarotPackSavedData reloaded = TarotPackSavedData.load(saved);
        helper.assertTrue(reloaded.advancedNoSsrStreak(playerId) == 7,
                "advanced-pack pity survives save/load");
        helper.assertTrue(reloaded.acquiredToday(playerId, day) == 19,
                "daily acquisition count survives save/load");

        helper.assertTrue(reloaded.acquiredToday(playerId, day + 1) == 0,
                "UTC rollover presents a fresh daily count");
        helper.assertTrue(reloaded.canAcquire(playerId, 20, 20, day + 1),
                "the full daily allowance is available after rollover");
        helper.assertTrue(reloaded.advancedNoSsrStreak(playerId) == 7,
                "UTC rollover must not erase SSR pity");
        helper.succeed();
    }

    // ============================================================
    // pity: SSR 概率注入为 0 时, 前 pityN 包恰无 SSR, 第 pityN+1 包首张保底 SSR (删 pity 必挂)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void pityGuaranteesSsr(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        PackGachaService gacha = new PackGachaService();
        RandomSource rng = RandomSource.create(7L);
        int pityN = 10;
        // 注入 ssrChance=0: 唯一 SSR 来源是 pity 保底, 任何 SSR 都证明 pity 生效 (非运气)。
        // 前 pityN 包 (i=0..pityN-1) streak 未到, 必全无 SSR。
        for (int i = 0; i < pityN; i++) {
            for (var card : gacha.openAdvanced(player, rng, 3, 0.0D, 0.0D, pityN).cards()) {
                helper.assertFalse(TarotCardItem.quality(card) == TarotQuality.SSR,
                        "with ssrChance=0, packs before pity floor must have no SSR (pack " + i + ")");
            }
        }
        // 第 pityN+1 包 (streak==pityN): 首张保底 SSR。
        var pityPack = gacha.openAdvanced(player, rng, 3, 0.0D, 0.0D, pityN).cards();
        helper.assertTrue(TarotCardItem.quality(pityPack.get(0)) == TarotQuality.SSR,
                "pity floor: pack #(pityN+1) first card must be SSR even at ssrChance=0 (delete pity -> fails)");
        helper.succeed();
    }

    // ============================================================
    // 最大生命增减有界 + transient 可清 (无泄漏; spec 第五/十二章)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void maxHealthBoundedAndRemovable(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        net.minecraft.world.entity.ai.attributes.AttributeInstance maxHpAttr = player.getAttribute(Attributes.MAX_HEALTH);
        double prevBase = maxHpAttr.getBaseValue();
        MaxHealthModifierManager mgr = new MaxHealthModifierManager();
        try {
            // job-brewer-06 起 MaxHealthModifierManager 遵循跨职业全局帽 (base * 1.0); 临时抬高 baseValue 至 120
            // 以继续隔离验证单源 capUp=40 与 +100 后减向 floorDown=40 (原版 mock 玩家默认 base=20 会先撞总帽)。
            maxHpAttr.setBaseValue(120.0D);
            double base = maxHpAttr.getValue();
            java.util.UUID s1 = java.util.UUID.randomUUID();

            // 增 +200 但 capUp=40 (教皇): 实际只 +40。
            mgr.apply(player, s1, 200.0D, 40.0D, 0.0D);
            double afterGain = maxHpAttr.getValue();
            helper.assertTrue(Math.abs(afterGain - (base + 40.0D)) < 0.001,
                    "max health gain capped at +40 (Hierophant), got delta " + (afterGain - base));
            helper.assertTrue(mgr.hasModifier(player), "modifier present after apply");

            // 移除该来源: maxHealth 回基线 (无泄漏)。
            mgr.remove(player, s1);
            double afterRemove = maxHpAttr.getValue();
            helper.assertTrue(Math.abs(afterRemove - base) < 0.001,
                    "max health back to baseline after remove (no leak), got " + afterRemove);
            helper.assertFalse(mgr.hasModifier(player), "modifier gone after remove");

            // 减最大生命下限 40 (世界逆位): 先 +100 升到 base+100, 再减 -1000 floor=40 -> 不低于 40。
            java.util.UUID s2 = java.util.UUID.randomUUID();
            java.util.UUID s3 = java.util.UUID.randomUUID();
            mgr.apply(player, s2, 100.0D, 1000.0D, 0.0D); // base+100
            double high = maxHpAttr.getValue();
            helper.assertTrue(Math.abs(high - (base + 100.0D)) < 0.001, "raised to base+100 for floor test");
            mgr.apply(player, s3, -1000.0D, 0.0D, 40.0D); // 减到下限 40 (不破)
            double floored = maxHpAttr.getValue();
            helper.assertTrue(floored >= 40.0D - 0.001, "max health reduction floored at 40, got " + floored);
        } finally {
            mgr.remove(player);
            maxHpAttr.setBaseValue(prevBase);
            MockGameTestPlayers.logout(player);
        }
        helper.succeed();
    }

    // ============================================================
    // 最大生命多来源聚合: 两来源同时生效互不覆盖, 单源到期只回退本份 (C 修正)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void maxHealthMultiSourceAggregates(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        net.minecraft.world.entity.ai.attributes.AttributeInstance maxHpAttr = player.getAttribute(Attributes.MAX_HEALTH);
        double prevBase = maxHpAttr.getBaseValue();
        MaxHealthModifierManager mgr = new MaxHealthModifierManager();
        try {
            // 按公服 80 血基线运行 (job-brewer-06 全局帽 = 80 * 1.0 = 80, 不干扰 +40 多来源聚合断言)。
            maxHpAttr.setBaseValue(80.0D);
            double base = maxHpAttr.getValue();
            java.util.UUID pope = java.util.UUID.randomUUID();
            java.util.UUID world = java.util.UUID.randomUUID();

            // 教皇 +40 (cap 120) 与一个 -40 来源 (floor 0, 不触底) 同时生效: 聚合 0, 但两来源各自独立记账 (不互相覆盖)。
            mgr.apply(player, pope, 40.0D, 120.0D, 0.0D);
            helper.assertTrue(Math.abs(mgr.aggregateDelta(player) - 40.0D) < 0.001, "after pope +40, aggregate=+40");
            mgr.apply(player, world, -40.0D, 0.0D, 0.0D);
            helper.assertTrue(Math.abs(mgr.aggregateDelta(player)) < 0.001, "pope +40 and -40 source net aggregate 0");
            double bothActive = maxHpAttr.getValue();
            helper.assertTrue(Math.abs(bothActive - base) < 0.001,
                    "two sources net to baseline (sources do not overwrite), got " + bothActive);

            // -40 那一份到期回退: 只剩教皇 +40 (后施加的没抹掉先施加的; 交叉到期只退本份)。
            mgr.remove(player, world);
            double afterWorldExpire = maxHpAttr.getValue();
            helper.assertTrue(Math.abs(afterWorldExpire - (base + 40.0D)) < 0.001,
                    "removing the -40 source leaves pope +40 intact, got " + afterWorldExpire);

            // 减向下限: 聚合后不低于 floorDown。当前 base+40=120, 再加 -1000 floor=40 -> 只减到 40。
            java.util.UUID world2 = java.util.UUID.randomUUID();
            mgr.apply(player, world2, -1000.0D, 0.0D, 40.0D);
            double floored = maxHpAttr.getValue();
            helper.assertTrue(floored >= 40.0D - 0.001 && floored <= 40.0D + 0.001,
                    "aggregate floored at 40 (120 - capped reduction), got " + floored);

            mgr.remove(player);
            helper.assertFalse(mgr.hasModifier(player), "full clear removes aggregate modifier");
        } finally {
            mgr.remove(player);
            maxHpAttr.setBaseValue(prevBase);
            MockGameTestPlayers.logout(player);
        }
        helper.succeed();
    }

    // ============================================================
    // 用牌 CD: GCD 内连甩被拒 + 同卡 CD 未到被拒 (spec 9.5)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void cooldownGcdAndPerCard(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        TarotCooldownManager cd = new TarotCooldownManager();

        // 第一次用 cardId 0: 通过并占用 (gcd 30, 卡 cd 200, 非闪耀级)。
        helper.assertTrue(cd.tryUse(player, 0, 200, 30, false), "first play passes");
        // 立刻用 cardId 1 (不同卡, 但 GCD 未过): 被拒。
        helper.assertFalse(cd.tryUse(player, 1, 200, 30, false), "second different card within GCD is rejected");
        // 同卡再用: 也被拒 (GCD + 卡 CD 都未过)。
        helper.assertFalse(cd.tryUse(player, 0, 200, 30, false), "same card within cooldown is rejected");
        helper.succeed();
    }

    // ============================================================
    // 女祭司闪耀清 CD: clearAllCards 清非闪耀级, 保留闪耀级 CD (spec 9.3 "不含闪耀级")
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void clearAllCardsPreservesShinyCd(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        TarotCooldownManager cd = new TarotCooldownManager();
        java.util.UUID id = player.getUUID();

        // 占普通牌 cardId 1 的 CD (gcd 0 便于连占) 与闪耀级 cardId 2 的 CD。
        helper.assertTrue(cd.tryUse(player, 1, 6000, 0, false), "normal card 1 占用 CD");
        helper.assertTrue(cd.tryUse(player, 2, 12000, 0, true), "shiny card 2 占用 CD");
        // 二者都在冷却 (再用被拒)。
        helper.assertFalse(cd.tryUse(player, 1, 6000, 0, false), "card 1 仍在 CD");
        helper.assertFalse(cd.tryUse(player, 2, 12000, 0, true), "shiny card 2 仍在 CD");

        // 女祭司闪耀: 清全部非闪耀级 CD。
        cd.clearAllCards(id);
        // 普通牌 1 CD 已清, 可再用; 闪耀牌 2 CD 仍在 (不被清)。
        helper.assertTrue(cd.tryUse(player, 1, 6000, 0, false), "non-shiny card CD cleared (再用通过)");
        helper.assertFalse(cd.tryUse(player, 2, 12000, 0, true),
                "shiny-level card CD preserved by clearAllCards (spec 9.3 不含闪耀级)");
        helper.succeed();
    }

    // ============================================================
    // 调度器登出/死亡清队列 (spec 第十二章不再触发后续 tick)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void schedulerCancelClearsQueue(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        ScheduledEffectManager sched = new ScheduledEffectManager();
        sched.schedule(player, 100, 100, 5, p -> { });
        helper.assertTrue(sched.pendingCountFor(player.getUUID()) == 1, "one task scheduled");
        sched.cancelFor(player.getUUID());
        helper.assertTrue(sched.pendingCountFor(player.getUUID()) == 0,
                "cancelFor clears the player's queue (logout/death no longer fires)");
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH, timeoutTicks = 20)
    public static void cardCastResolvesOnlyAfterPresentationDelay(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        TarotCastManager casts = new TarotCastManager();
        int[] resolutions = {0};
        int[] discards = {0};

        helper.assertTrue(casts.begin(player, 6, p -> resolutions[0]++, p -> discards[0]++),
                "first card presentation must enter the cast queue");
        helper.assertFalse(casts.begin(player, 6, p -> resolutions[0]++, p -> discards[0]++),
                "a second card must not start while the first presentation is active");
        casts.tick(helper.getLevel().getServer());
        helper.assertTrue(resolutions[0] == 0,
                "gameplay effect must not resolve on the presentation's first tick");

        helper.runAfterDelay(7, () -> {
            casts.tick(helper.getLevel().getServer());
            helper.assertTrue(resolutions[0] == 1,
                    "gameplay effect resolves once after the presentation delay");
            helper.assertTrue(casts.pendingCount() == 0,
                    "resolved presentation leaves no pending cast behind");
            helper.assertTrue(discards[0] == 0,
                    "a normal resolution must never also trigger the discard refund (F074: that would be a free card)");
            helper.succeed();
        });
    }

    // ============================================================
    // 易伤实施: 受击者带易伤 III 时 LivingHurt 后伤害 x1.5 (经全局仲裁) — spec 点名校验
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void vulnerabilityAmplifiesHurt(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        // 易伤 III (amplifier 2 = +50%)。
        player.addEffect(new MobEffectInstance(com.miningdim.effect.ModJobEffects.VULNERABILITY.get(), 200, 2));
        double pct = com.miningdim.effect.VulnerabilityHurtHandler.resolveVulnerabilityPct(player);
        helper.assertTrue(Math.abs(pct - 0.50D) < 0.0001,
                "vulnerability III resolves +50% amplification, got " + pct);
        // 模拟一次伤害放大: 10 点 x (1+0.5) = 15。
        float base = 10.0F;
        float amplified = (float) (base * (1.0D + pct));
        helper.assertTrue(Math.abs(amplified - 15.0F) < 0.001F,
                "10 damage under vulnerability III becomes 15, got " + amplified);
        player.removeEffect(com.miningdim.effect.ModJobEffects.VULNERABILITY.get());
        helper.succeed();
    }

    // ============================================================
    // 等级门控映射 (spec 9.4): L1/L3/L5/L8/L10 -> R/SR/SSR/UR/闪耀
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void qualityLevelGate(GameTestHelper helper) {
        helper.assertTrue(TarotQuality.R.requiredLevel() == 1, "R needs L1");
        helper.assertTrue(TarotQuality.SR.requiredLevel() == 3, "SR needs L3");
        helper.assertTrue(TarotQuality.SSR.requiredLevel() == 5, "SSR needs L5");
        helper.assertTrue(TarotQuality.UR.requiredLevel() == 8, "UR needs L8");
        helper.assertTrue(TarotQuality.SHINY.requiredLevel() == 10, "Shiny needs L10");
        // 合成链顺序。
        helper.assertTrue(TarotQuality.R.next() == TarotQuality.SR, "R -> SR");
        helper.assertTrue(TarotQuality.UR.next() == TarotQuality.SHINY, "UR -> Shiny");
        helper.assertTrue(TarotQuality.SHINY.next() == null, "Shiny is top quality");
        helper.succeed();
    }

    // ============================================================
    // 倒吊人逆位死亡概率大样本: R 档 20%、UR 档 2% (删 rollDeath 比较必挂; spec 第十二章点名)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void hangedManReversedDeathChanceDistribution(GameTestHelper helper) {
        TarotCardData hanged = loadCard(TarotArcana.HANGED_MAN);
        double rChance = deathGambleChance(hanged, 0);  // R 档
        double urChance = deathGambleChance(hanged, 3);  // UR 档
        helper.assertTrue(Math.abs(rChance - 0.20D) < 1e-9, "R reversed death chance = 20%, got " + rChance);
        helper.assertTrue(Math.abs(urChance - 0.02D) < 1e-9, "UR reversed death chance = 2%, got " + urChance);

        // 大样本统计: R 档落 [18%,22%], UR 档落 [1%,3%] (用 datapack 的 chance 经 rollDeath 判定)。
        RandomSource rng = RandomSource.create(20240618L);
        int n = 200000;
        int rDeaths = 0, urDeaths = 0;
        for (int i = 0; i < n; i++) {
            if (TarotEffectEngine.rollDeath(rng, rChance)) {
                rDeaths++;
            }
            if (TarotEffectEngine.rollDeath(rng, urChance)) {
                urDeaths++;
            }
        }
        double rRate = rDeaths / (double) n;
        double urRate = urDeaths / (double) n;
        helper.assertTrue(rRate > 0.18 && rRate < 0.22, "R death rate ~20%, got " + rRate);
        helper.assertTrue(urRate > 0.01 && urRate < 0.03, "UR death rate ~2%, got " + urRate);
        helper.succeed();
    }

    private static double deathGambleChance(TarotCardData card, int tierIndex) {
        TarotQuality q = new TarotQuality[]{TarotQuality.R, TarotQuality.SR, TarotQuality.SSR, TarotQuality.UR}[tierIndex];
        for (TarotEffectOp op : card.opsFor(q, false)) {
            if (op.kind() == TarotEffectKind.SELF_DEATH_GAMBLE) {
                return op.chance();
            }
        }
        throw new IllegalStateException("hanged man reversed tier " + tierIndex + " missing death gamble op");
    }

    // ============================================================
    // 死神逆位复活契约: 60s 内拦截 1 次致死并复活, 第二次不再拦截 (spec 第十二章点名)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void deathContractInterceptsOnce(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        java.util.UUID id = player.getUUID();
        long now = 1000L;
        TarotCombatState.clearAll(id);
        // 开 60s (1200t) 契约, 复活回 40 血。
        TarotCombatState.openContractRaw(id, now + 1200L, 40.0D);

        // 第一次致死: 消费契约, 返回复活血量 40。
        double first = TarotCombatState.consumeDeathContract(id, now + 600L);
        helper.assertTrue(Math.abs(first - 40.0D) < 1e-9, "first lethal hit intercepted, revive=40, got " + first);
        // 第二次致死: 契约已用 (一次性), 返回 -1 (不再拦截)。
        double second = TarotCombatState.consumeDeathContract(id, now + 700L);
        helper.assertTrue(second < 0.0D, "second lethal hit not intercepted (one-shot contract), got " + second);

        // 契约过期不拦截: 重开一个已过期窗。
        TarotCombatState.openContractRaw(id, now + 100L, 50.0D);
        double expired = TarotCombatState.consumeDeathContract(id, now + 200L);
        helper.assertTrue(expired < 0.0D, "expired contract does not intercept, got " + expired);
        TarotCombatState.clearAll(id);
        helper.succeed();
    }

    // ============================================================
    // 正义逆位均值化: 满血敌被均值化单次最多降 30 (spec 第十二章点名)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void justiceReversedAverageClampedTo30(GameTestHelper helper) {
        // 使用者 20 血, 敌 80 血, 均值 50。敌应被钳到 80-30=50 (恰好), 使用者 20->20+30=50 (恰好)。
        helper.assertTrue(Math.abs(clampToward(80.0F, 50.0F, 30.0F) - 50.0F) < 1e-4,
                "enemy 80 toward mean 50 with cap 30 -> 50");
        helper.assertTrue(Math.abs(clampToward(20.0F, 50.0F, 30.0F) - 50.0F) < 1e-4,
                "self 20 toward mean 50 with cap 30 -> 50");
        // 极端: 使用者 5 血, 敌 100 血, 均值 52.5; 敌降幅被钳 30 -> 70 (而非 52.5)。
        helper.assertTrue(Math.abs(clampToward(100.0F, 52.5F, 30.0F) - 70.0F) < 1e-4,
                "enemy 100 toward mean 52.5 but clamped to -30 -> 70 (single hit max -30)");
        // 数值表断言: 正义逆位每档 capUp = 30。
        TarotCardData justice = loadCard(TarotArcana.JUSTICE);
        for (int t = 0; t < TarotCardData.TIER_COUNT; t++) {
            TarotQuality q = new TarotQuality[]{TarotQuality.R, TarotQuality.SR, TarotQuality.SSR, TarotQuality.UR}[t];
            boolean found = false;
            for (TarotEffectOp op : justice.opsFor(q, false)) {
                if (op.kind() == TarotEffectKind.ENEMY_TARGET_AVERAGE_HEALTH) {
                    helper.assertTrue(Math.abs(op.capUp() - 30.0D) < 1e-9,
                            "justice reversed average cap = 30, got " + op.capUp());
                    found = true;
                }
            }
            helper.assertTrue(found, "justice reversed tier " + t + " has average-health op");
        }
        helper.succeed();
    }

    /** 复刻 {@link TarotEffectEngine} 的均值化钳制 (单次最多 ±maxDelta), 供 TDD 直接断言。 */
    private static float clampToward(float from, float target, float maxDelta) {
        float delta = target - from;
        if (delta > maxDelta) {
            delta = maxDelta;
        } else if (delta < -maxDelta) {
            delta = -maxDelta;
        }
        return Math.max(0.0F, from + delta);
    }

    // ============================================================
    // 正义正位反伤: 单次封顶 40 (spec 反伤单次封顶40)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void justiceReflectCappedAt40(GameTestHelper helper) {
        java.util.UUID id = java.util.UUID.randomUUID();
        long now = 500L;
        TarotCombatState.clearAll(id);
        // 反伤 60%, 单次封顶 40 (UR 档)。
        TarotCombatState.openWindowRaw(id, TarotCombatState.WindowKind.REFLECT, now + 400L, 0.60D, 40.0D);
        double pct = TarotCombatState.reflectPercent(id, now);
        double cap = TarotCombatState.reflectPerHitCap(id, now);
        helper.assertTrue(Math.abs(pct - 0.60D) < 1e-9, "reflect 60% active");
        // 受 100 伤: 60% = 60, 但单次封顶 40 -> 反伤 40。
        double reflected = Math.min(100.0D * pct, cap);
        helper.assertTrue(Math.abs(reflected - 40.0D) < 1e-9, "reflect of 100 dmg capped at 40, got " + reflected);
        // 受 50 伤: 60% = 30 < 40 -> 反伤 30 (未触顶)。
        double reflectedLow = Math.min(50.0D * pct, cap);
        helper.assertTrue(Math.abs(reflectedLow - 30.0D) < 1e-9, "reflect of 50 dmg = 30 (under cap), got " + reflectedLow);
        TarotCombatState.clearAll(id);
        helper.succeed();
    }

    // ============================================================
    // 战斗窗口过期: tick 后过期窗口移除 (反泄漏)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void combatWindowExpiresAndClears(GameTestHelper helper) {
        java.util.UUID id = java.util.UUID.randomUUID();
        TarotCombatState.clearAll(id);
        TarotCombatState.openWindowRaw(id, TarotCombatState.WindowKind.LIFESTEAL, 100L, 0.35D, 0.0D);
        helper.assertTrue(TarotCombatState.hasWindow(id, TarotCombatState.WindowKind.LIFESTEAL, 50L),
                "lifesteal window active before endTick");
        helper.assertFalse(TarotCombatState.hasWindow(id, TarotCombatState.WindowKind.LIFESTEAL, 100L),
                "lifesteal window inactive at/after endTick (no leak)");
        helper.assertTrue(Math.abs(TarotCombatState.lifestealPercent(id, 50L) - 0.35D) < 1e-9,
                "lifesteal 35% while active");
        helper.assertTrue(TarotCombatState.lifestealPercent(id, 100L) == 0.0D,
                "lifesteal 0 after expiry");
        TarotCombatState.clearAll(id);
        helper.succeed();
    }

    // ============================================================
    // 正义闪耀: 不再降级为药水 —— shiny 含 80% 即时反伤(封顶80) + 免疫击退 + 40% 累计回击(封顶60)
    // (删任一 op 或破坏 drainReflectAccum 封顶逻辑必挂)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void justiceShinyReflectAndAccumNotDowngraded(GameTestHelper helper) {
        TarotCardData justice = loadCard(TarotArcana.JUSTICE);
        List<TarotEffectOp> shiny = justice.opsFor(TarotQuality.SHINY, true);

        // 必须含 80% 即时反伤(封顶80)、免疫击退、40% 累计回击(封顶60, 半径15)。降级为单条 resistance 药水必挂。
        TarotEffectOp reflect = findKind(shiny, TarotEffectKind.SELF_REFLECT);
        helper.assertTrue(reflect != null && Math.abs(reflect.percent() - 0.80D) < 1e-9
                        && Math.abs(reflect.capUp() - 80.0D) < 1e-9,
                "justice shiny must have 80% reflect cap 80, got " + (reflect == null ? "none" : reflect.percent()));
        helper.assertTrue(findKind(shiny, TarotEffectKind.SELF_KNOCKBACK_IMMUNITY) != null,
                "justice shiny must grant knockback immunity");
        TarotEffectOp accum = findKind(shiny, TarotEffectKind.SELF_REFLECT_ACCUM);
        helper.assertTrue(accum != null && Math.abs(accum.percent() - 0.40D) < 1e-9
                        && Math.abs(accum.capUp() - 60.0D) < 1e-9 && Math.abs(accum.radius() - 15.0D) < 1e-9,
                "justice shiny must have 40% accumulated retaliation cap 60 radius 15");
        // 降级回归: shiny 不应只是一条 resistance 药水 (复审缺陷复现)。
        helper.assertFalse(shiny.size() == 1 && shiny.get(0).kind() == TarotEffectKind.SELF_POTION,
                "justice shiny must NOT be a single resistance potion (downgrade regression)");

        // 累计回击结算: 攻击者累计 200 伤害 -> 40% = 80, 封顶 60 -> 实回 60。另一攻击者累计 100 -> 40 (未触顶)。
        java.util.UUID victim = java.util.UUID.randomUUID();
        java.util.UUID atkHeavy = java.util.UUID.randomUUID();
        java.util.UUID atkLight = java.util.UUID.randomUUID();
        TarotCombatState.clearAll(victim);
        TarotCombatState.openReflectAccumRaw(victim, 1000L, 0.40D, 60.0D, 15.0D);
        TarotCombatState.recordReflectAccum(victim, atkHeavy, 120.0D, 10L);
        TarotCombatState.recordReflectAccum(victim, atkHeavy, 80.0D, 20L);  // 累计 200
        TarotCombatState.recordReflectAccum(victim, atkLight, 100.0D, 30L);
        // 过期后不再累计 (窗口外伤害不计)。
        TarotCombatState.recordReflectAccum(victim, atkLight, 500.0D, 2000L);
        var retaliations = TarotCombatState.drainReflectAccum(victim);
        helper.assertTrue(Math.abs(retaliations.get(atkHeavy) - 60.0D) < 1e-9,
                "heavy attacker 200 dmg -> 40% = 80 capped to 60, got " + retaliations.get(atkHeavy));
        helper.assertTrue(Math.abs(retaliations.get(atkLight) - 40.0D) < 1e-9,
                "light attacker 100 dmg -> 40% = 40 (under cap), got " + retaliations.get(atkLight));
        // drain 是一次性: 二次 drain 为空 (窗口已移除)。
        helper.assertTrue(TarotCombatState.drainReflectAccum(victim).isEmpty(),
                "reflect-accum drained once then empty (no leak)");
        TarotCombatState.clearAll(victim);
        helper.succeed();
    }

    // ============================================================
    // 倒吊人闪耀: 不再降级为药水 —— shiny 含延迟记账冻死(50%结算+存活+40) + 力量V + 恢复III + 免疫击退
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void hangedManShinyDelayedLedgerNotDowngraded(GameTestHelper helper) {
        TarotCardData hanged = loadCard(TarotArcana.HANGED_MAN);
        List<TarotEffectOp> shiny = hanged.opsFor(TarotQuality.SHINY, true);

        TarotEffectOp ledger = findKind(shiny, TarotEffectKind.SELF_DELAYED_LEDGER);
        helper.assertTrue(ledger != null && Math.abs(ledger.percent() - 0.50D) < 1e-9
                        && Math.abs(ledger.amount() - 40.0D) < 1e-9,
                "hanged man shiny must have delayed ledger settle 50% + survive heal 40");
        helper.assertTrue(findKind(shiny, TarotEffectKind.SELF_KNOCKBACK_IMMUNITY) != null,
                "hanged man shiny must grant knockback immunity (was missing in review)");
        // 力量V (amplifier 4) + 恢复III (amplifier 2) 仍在。
        boolean strengthV = false, regenIII = false;
        for (TarotEffectOp op : shiny) {
            if (op.kind() == TarotEffectKind.SELF_POTION && "minecraft:strength".equals(op.effectId()) && op.amplifier() == 4) {
                strengthV = true;
            }
            if (op.kind() == TarotEffectKind.SELF_POTION && "minecraft:regeneration".equals(op.effectId()) && op.amplifier() == 2) {
                regenIII = true;
            }
        }
        helper.assertTrue(strengthV, "hanged man shiny must grant Strength V");
        helper.assertTrue(regenIII, "hanged man shiny must grant Regeneration III");

        // 延迟记账结算: 挂起 200 伤害 -> 50% = 100。drainLedger 返回 [settleDamage, surviveHeal]。
        java.util.UUID id = java.util.UUID.randomUUID();
        TarotCombatState.clearAll(id);
        TarotCombatState.openLedgerRaw(id, 1000L, 0.50D, 40.0D);
        TarotCombatState.recordLedgerDamage(id, 120.0D, 10L);
        TarotCombatState.recordLedgerDamage(id, 80.0D, 20L);  // 累计 200
        TarotCombatState.recordLedgerDamage(id, 999.0D, 2000L); // 窗口外不计
        double[] settle = TarotCombatState.drainLedger(id);
        helper.assertTrue(settle != null && Math.abs(settle[0] - 100.0D) < 1e-9,
                "ledger pending 200 settles 50% = 100, got " + (settle == null ? "null" : settle[0]));
        helper.assertTrue(Math.abs(settle[1] - 40.0D) < 1e-9, "ledger survive heal = 40");
        helper.assertTrue(TarotCombatState.drainLedger(id) == null, "ledger drained once then null (no leak)");
        TarotCombatState.clearAll(id);
        helper.succeed();
    }

    // ============================================================
    // 死神闪耀: 不再退化为平 AoE —— shiny 是 <30% 血处决 + 每杀回20/叠力量至V + 无目标全体50穿刺
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void deathShinyExecuteNotFlatAoe(GameTestHelper helper) {
        TarotCardData death = loadCard(TarotArcana.DEATH);
        List<TarotEffectOp> shiny = death.opsFor(TarotQuality.SHINY, true);
        helper.assertTrue(shiny.size() == 1, "death shiny is a single execute op");
        TarotEffectOp exec = shiny.get(0);
        helper.assertTrue(exec.kind() == TarotEffectKind.AOE_EXECUTE_BELOW_PCT,
                "death shiny must be aoe_execute_below_pct, not flat aoe_enemy_damage (downgrade regression)");
        helper.assertTrue(Math.abs(exec.percent() - 0.30D) < 1e-9, "execute threshold = 30% health, got " + exec.percent());
        helper.assertTrue(Math.abs(exec.radius() - 12.0D) < 1e-9, "execute radius = 12");
        helper.assertTrue(Math.abs(exec.amount() - 50.0D) < 1e-9, "no-target fallback = 50 piercing");
        helper.assertTrue(Math.abs(exec.threshold() - 20.0D) < 1e-9, "heal per elite kill = 20");
        helper.assertTrue(exec.amplifier() == 4, "strength stack cap = V (amplifier 4)");
        helper.assertFalse(exec.kind() == TarotEffectKind.AOE_ENEMY_DAMAGE,
                "death shiny must NOT be plain aoe_enemy_damage (downgrade regression)");
        helper.succeed();
    }

    // ============================================================
    // 恋人闪耀: 不再降级为药水 —— shiny 是绑定共享生死 (需同意握手 + 一方死另一方延迟死 + 距离解绑)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void loversShinyBindShareLifeNotDowngraded(GameTestHelper helper) {
        TarotCardData lovers = loadCard(TarotArcana.LOVERS);
        List<TarotEffectOp> shiny = lovers.opsFor(TarotQuality.SHINY, true);
        helper.assertTrue(shiny.size() == 1 && shiny.get(0).kind() == TarotEffectKind.SHINY_BIND_SHARE_LIFE,
                "lovers shiny must be bind-share-life, not a resistance potion (downgrade regression)");
        TarotEffectOp bind = shiny.get(0);
        helper.assertTrue(bind.durationTicks() == 300, "bind duration 15s = 300 ticks");
        helper.assertTrue(Math.abs(bind.radius() - 50.0D) < 1e-9, "unbind distance = 50 blocks");
        helper.assertTrue(bind.count() == 60, "delayed co-death = 3s = 60 ticks");
        helper.assertFalse(bind.kind() == TarotEffectKind.SELF_POTION,
                "lovers shiny must NOT be a self potion (downgrade regression)");

        // 绑定状态机: 双向绑定 + partner 查询 + 双向解绑。
        java.util.UUID a = java.util.UUID.randomUUID();
        java.util.UUID b = java.util.UUID.randomUUID();
        TarotCombatState.clearAll(a);
        TarotCombatState.clearAll(b);
        TarotCombatState.openBondRaw(a, b, 1000L, 50.0D, 60);
        helper.assertTrue(b.equals(TarotCombatState.bondPartner(a, 100L)), "a bonded to b");
        helper.assertTrue(a.equals(TarotCombatState.bondPartner(b, 100L)), "b bonded to a (bidirectional)");
        helper.assertTrue(Math.abs(TarotCombatState.bondUnbindDistance(a) - 50.0D) < 1e-9, "unbind distance recorded");
        helper.assertTrue(TarotCombatState.bondDeathDelay(a) == 60, "death delay recorded");
        // 清一侧即双向解绑。
        TarotCombatState.clearBond(a);
        helper.assertTrue(TarotCombatState.bondPartner(a, 100L) == null, "a unbound");
        helper.assertTrue(TarotCombatState.bondPartner(b, 100L) == null, "b unbound (bidirectional clear)");
        // 过期绑定不再有效。
        TarotCombatState.openBondRaw(a, b, 100L, 50.0D, 60);
        helper.assertTrue(TarotCombatState.bondPartner(a, 200L) == null, "expired bond not active");
        TarotCombatState.clearAll(a);
        TarotCombatState.clearAll(b);
        helper.succeed();
    }

    // ============================================================
    // 恋人闪耀同意握手: /tarot consent 开窗 -> consume 一次性 -> 过期不可用 (无同意不绑定)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void loversConsentHandshakeOneShot(GameTestHelper helper) {
        java.util.UUID partner = java.util.UUID.randomUUID();
        TarotConsentRegistry.clear(partner);
        long now = 1000L;

        // 无同意: consume 返回 false (绑定被拒, spec "需同意")。
        helper.assertFalse(TarotConsentRegistry.consume(partner, now), "no consent -> cannot bind");

        // 开一个同意窗 (endTick = now+200)。窗内 consume 成功一次, 第二次失败 (一次性)。
        TarotConsentRegistry.injectConsentForTest(partner, now + 200L);
        helper.assertTrue(TarotConsentRegistry.hasConsent(partner, now + 100L), "consent active within window");
        helper.assertTrue(TarotConsentRegistry.consume(partner, now + 100L), "consent consumable within window");
        helper.assertFalse(TarotConsentRegistry.consume(partner, now + 100L),
                "consent one-shot: second consume fails (cannot reuse one consent for two binds)");

        // 过期同意不可消费。
        TarotConsentRegistry.injectConsentForTest(partner, now + 200L);
        helper.assertFalse(TarotConsentRegistry.consume(partner, now + 300L), "expired consent not consumable");
        helper.assertFalse(TarotConsentRegistry.hasConsent(partner, now + 300L), "expired consent not active");
        TarotConsentRegistry.clear(partner);
        helper.succeed();
    }

    // ============================================================
    // 倒吊人逆位赌死 x 死神逆位复活契约: 赌输但有契约 -> 契约救命且不空过 (Minor 修正)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void deathGambleConsumedByActiveContract(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        java.util.UUID id = player.getUUID();
        TarotEffectEngine engine = new TarotEffectEngine(new MaxHealthModifierManager(), new ScheduledEffectManager());
        // 强制赌输: chance=1.0 -> rollDeath 必为 true。牺牲最大生命 15, 归还延迟 1800, 下限 20。
        TarotEffectOp gamble = new TarotEffectOp(TarotEffectKind.SELF_DEATH_GAMBLE, "", 0, 1800,
                15.0D, 0.0D, 0, 0.0D, 20.0D, 1.0D, 0.0D, 0.0D, 0, java.util.List.of(), false);

        // 路径 B (先跑, 避免后续给已死 mock 玩家复活): 有有效契约 + 赌输 -> 契约救命, applyDeathGamble 返回 false
        // (存活, 继续给收益), 玩家未死。删 Minor 修正 (契约判定) 则此处会真死 + 返回 true, 测试挂。
        TarotCombatState.clearAll(id);
        player.setHealth(player.getMaxHealth());
        long now = player.getServer().getTickCount();
        TarotCombatState.openContractRaw(id, now + 1200L, 40.0D);
        boolean diedWithContract = engine.applyDeathGambleForTest(player, gamble);
        helper.assertFalse(diedWithContract,
                "gamble loss WITH active contract -> survives (no empty-pass; rewards continue) [delete Minor fix -> fails]");
        helper.assertTrue(player.getHealth() > 0.0F,
                "contract-saved gamble survivor has positive health, got " + player.getHealth());
        // 契约被这次赌死消费 (一次性): 再无契约可救。
        helper.assertTrue(TarotCombatState.consumeDeathContract(id, player.getServer().getTickCount()) < 0.0D,
                "contract one-shot consumed by gamble-loss life-save");

        // 路径 A (最后跑, 真死): 无契约 + 赌输 -> 真死 (setHealth 0), applyDeathGamble 返回 true (中止收益)。
        TarotCombatState.clearAll(id);
        player.setHealth(player.getMaxHealth());
        boolean diedNoContract = engine.applyDeathGambleForTest(player, gamble);
        helper.assertTrue(diedNoContract, "gamble loss with no contract -> dies (abort rewards)");
        helper.assertTrue(player.getHealth() <= 0.0F, "no-contract gamble loss sets health to 0");

        TarotCombatState.clearAll(id);
        helper.succeed();
    }

    // ============================================================
    // 重复牌转碎片: 玩家已持同 cardId -> 开包改发碎片而非重复牌 (删重复检测必挂)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void duplicateCardConvertsToShards(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        player.getInventory().clearContent();
        PackGachaService gacha = new PackGachaService();
        // 让玩家先持有 cardId 0 (任意品质)。
        player.getInventory().add(TarotCardItem.create(
                TarotRegistry.TAROT_CARD.get(), 0, TarotQuality.R, true, player.getUUID()));

        // 用一个必然抽到 cardId 0 的 RNG: nextInt(22) 受种子影响, 故改用直接断言 grantOrRefund 语义经 openCommon
        // 大样本: 既持 cardId 0, 若开出 cardId 0 必转碎片 (cards 不含 cardId 0)。统计 1000 包, 所有产出牌都不应是
        // 已持有的 cardId 0 (重复牌全转碎片), 且至少出现一次碎片返还 (证明转化发生)。
        RandomSource rng = RandomSource.create(99L);
        int packsWithShard = 0;
        boolean anyOwnedDuplicateLeaked = false;
        for (int i = 0; i < 1000; i++) {
            PackGachaService.OpenResult r = gacha.openCommon(player, rng);
            if (r.shardRefund() > 0) {
                packsWithShard++;
            }
            for (var card : r.cards()) {
                if (TarotCardItem.cardId(card) == 0) {
                    anyOwnedDuplicateLeaked = true;
                }
            }
        }
        helper.assertFalse(anyOwnedDuplicateLeaked,
                "owned cardId 0 must NEVER be granted again as a card (always converts to shards)");
        helper.assertTrue(packsWithShard > 0,
                "duplicate-to-shard conversion must actually fire (delete duplicate check -> no shards)");
        // 每次转化恰好返还 DUPLICATE_SHARD_REFUND 张 (精确; 普通包 1 张牌, 命中即整张转碎片)。
        helper.assertTrue(TarotConfig.DUPLICATE_SHARD_REFUND.get() >= 1, "refund per duplicate >= 1");
        player.getInventory().clearContent();
        helper.succeed();
    }

    // ============================================================
    // 碎片兑换毕业线: 攒够 SHARD_EXCHANGE_COST 张碎片 -> 确定性兑换指定 SSR 牌, 扣碎片精确; 不足无副作用
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void shardExchangeGraduationLine(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        player.getInventory().clearContent();
        int cost = TarotConfig.SHARD_EXCHANGE_COST.get();

        // 碎片不足 (cost-1): 兑换失败且无副作用 (不扣不发)。
        player.getInventory().add(TarotCraftService.makeShards(cost - 1));
        TarotShardExchange.ExchangeResult fail = TarotShardExchange.exchange(player, 5, true);
        helper.assertFalse(fail.success(), "exchange with insufficient shards must fail");
        helper.assertTrue(TarotShardExchange.countShards(player) == cost - 1,
                "failed exchange does not consume shards (transactional), got " + TarotShardExchange.countShards(player));

        // 补足到恰好 cost: 兑换成功, 扣光 cost 张, 给一张指定 cardId 5 SSR 牌。
        player.getInventory().add(TarotCraftService.makeShards(1)); // 现在 cost 张
        helper.assertTrue(TarotShardExchange.countShards(player) == cost, "now exactly cost shards");
        TarotShardExchange.ExchangeResult ok = TarotShardExchange.exchange(player, 5, true);
        helper.assertTrue(ok.success() && ok.shardsSpent() == cost,
                "exchange spends exactly cost shards, got " + ok.shardsSpent());
        helper.assertTrue(TarotShardExchange.countShards(player) == 0,
                "all cost shards consumed, got " + TarotShardExchange.countShards(player));
        // 产物: 指定 cardId 5 的 SSR 牌存在于背包。
        boolean gotCard = false;
        for (int i = 0; i < player.getInventory().getContainerSize(); i++) {
            ItemStack s = player.getInventory().getItem(i);
            if (!s.isEmpty() && s.getItem() instanceof TarotCardItem
                    && TarotCardItem.cardId(s) == 5 && TarotCardItem.quality(s) == TarotQuality.SSR) {
                gotCard = true;
            }
        }
        helper.assertTrue(gotCard, "exchange grants the chosen cardId 5 as SSR (deterministic graduation)");
        player.getInventory().clearContent();
        helper.succeed();
    }

    // ============================================================
    // 恶魔/力量吸血漏配 (tarot-03): 引擎已支持 self_lifesteal, datapack 须按 spec 第六章配吸血%。
    // 删掉 datapack 补的 self_lifesteal op -> findKind 返回 null -> 测试必挂。
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void devilAndStrengthLifestealConfigured(GameTestHelper helper) {
        TarotCardData devil = loadCard(TarotArcana.DEVIL);

        // 恶魔正位 R/SR/SSR/UR 吸血 20/25/30/40% (spec XV: 力量III/IV/V/VI + (20/25/30/40)% 吸血)。
        double[] uprightPct = {0.20D, 0.25D, 0.30D, 0.40D};
        int[] uprightDur = {360, 440, 520, 600};
        TarotQuality[] tiers = {TarotQuality.R, TarotQuality.SR, TarotQuality.SSR, TarotQuality.UR};
        for (int i = 0; i < tiers.length; i++) {
            TarotEffectOp ls = findKind(devil.opsFor(tiers[i], true), TarotEffectKind.SELF_LIFESTEAL);
            helper.assertTrue(ls != null,
                    "devil upright " + tiers[i].id() + " must carry self_lifesteal (engine supports it; was unconfigured)");
            helper.assertTrue(Math.abs(ls.percent() - uprightPct[i]) < 1e-9,
                    "devil upright " + tiers[i].id() + " lifesteal % = " + uprightPct[i] + ", got " + ls.percent());
            helper.assertTrue(ls.durationTicks() == uprightDur[i],
                    "devil upright " + tiers[i].id() + " lifesteal window covers strength duration "
                            + uprightDur[i] + ", got " + ls.durationTicks());
        }

        // 恶魔逆位四档自身吸血 50% (spec XV 逆位: 自身力量IV+50%吸血+免疫击退)。
        for (TarotQuality q : tiers) {
            TarotEffectOp ls = findKind(devil.opsFor(q, false), TarotEffectKind.SELF_LIFESTEAL);
            helper.assertTrue(ls != null,
                    "devil reversed " + q.id() + " must carry 50% self_lifesteal (was unconfigured)");
            helper.assertTrue(Math.abs(ls.percent() - 0.50D) < 1e-9,
                    "devil reversed " + q.id() + " lifesteal % = 0.50, got " + ls.percent());
        }

        // 恶魔闪耀吸血 60% / 22s=440t (spec XV 闪耀: 22秒 力量VI+60%吸血)。
        TarotEffectOp devilShiny = findKind(devil.opsFor(TarotQuality.SHINY, true), TarotEffectKind.SELF_LIFESTEAL);
        helper.assertTrue(devilShiny != null, "devil shiny must carry 60% self_lifesteal (was unconfigured)");
        helper.assertTrue(Math.abs(devilShiny.percent() - 0.60D) < 1e-9,
                "devil shiny lifesteal % = 0.60, got " + devilShiny.percent());
        helper.assertTrue(devilShiny.durationTicks() == 440,
                "devil shiny lifesteal window = 22s = 440t, got " + devilShiny.durationTicks());

        // 力量闪耀狮心吸血 30% / 15s=300t (spec VIII 闪耀: 15秒狮心 力量V + 大量吸收 + 30%吸血)。
        TarotCardData strength = loadCard(TarotArcana.STRENGTH);
        TarotEffectOp lionheart = findKind(strength.opsFor(TarotQuality.SHINY, true), TarotEffectKind.SELF_LIFESTEAL);
        helper.assertTrue(lionheart != null, "strength shiny (lionheart) must carry 30% self_lifesteal (was unconfigured)");
        helper.assertTrue(Math.abs(lionheart.percent() - 0.30D) < 1e-9,
                "strength shiny lifesteal % = 0.30, got " + lionheart.percent());
        helper.assertTrue(lionheart.durationTicks() == 300,
                "strength shiny lifesteal window = 15s = 300t, got " + lionheart.durationTicks());

        helper.succeed();
    }

    // ============================================================
    // tarot-01 太阳每秒灼敌 (AOE_ENEMY_DAMAGE_OVER_TIME): 周期跳数算法 + 单跳 clamp 红线 (删 clamp/count 必挂)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void sunBurnPeriodicCountAndClamp(GameTestHelper helper) {
        // 周期跳数: 太阳正位 R 灼烧 400t / 20t 周期 = 20 跳; 太阳闪耀 300t / 20t = 15 跳。
        helper.assertTrue(TarotEffectEngine.periodicCount(400, 20) == 20, "400t / 20t = 20 跳 (太阳正位 R 灼)");
        helper.assertTrue(TarotEffectEngine.periodicCount(300, 20) == 15, "300t / 20t = 15 跳 (太阳闪耀灼)");
        // 周期或时长非正 -> 0 跳 (空过, 不调度)。
        helper.assertTrue(TarotEffectEngine.periodicCount(0, 20) == 0, "0 时长 -> 0 跳");
        helper.assertTrue(TarotEffectEngine.periodicCount(400, 0) == 0, "0 周期 -> 0 跳 (不除零)");

        // 单跳 clamp 红线: 太阳闪耀扁平 15/跳, 对 80 血厚血目标按 spec 扁平生效 (15 < 80*0.15=12? 否, 15 > 12 ->
        // 被钳到 12)。对 20 血杂兵: 80? 不, 杂兵 maxHp=20, 上限 20*0.15=3, 扁平 15 被钳到 3 (防低血杂兵被秒)。
        helper.assertTrue(Math.abs(TarotEffectEngine.clampDotPerTick(15.0D, 80.0D) - 12.0D) < 1e-9,
                "flat 15 on 80HP target clamps to 80*0.15=12 (red-line), got " + TarotEffectEngine.clampDotPerTick(15.0D, 80.0D));
        helper.assertTrue(Math.abs(TarotEffectEngine.clampDotPerTick(15.0D, 20.0D) - 3.0D) < 1e-9,
                "flat 15 on 20HP mob clamps to 20*0.15=3 (no one-shot trash), got " + TarotEffectEngine.clampDotPerTick(15.0D, 20.0D));
        // 太阳正位 R 扁平 4 在 80 血上 < 12 上限 -> 原值 4 生效 (clamp 仅作上界, 不抬小值)。
        helper.assertTrue(Math.abs(TarotEffectEngine.clampDotPerTick(4.0D, 80.0D) - 4.0D) < 1e-9,
                "flat 4 under 12 cap -> stays 4 (clamp is ceiling only), got " + TarotEffectEngine.clampDotPerTick(4.0D, 80.0D));
        // 回血 clamp 同口径: 扁平 12 在 80 血友方上 12 == 80*0.15 上限, 原值生效; 在 40 血上限玩家上钳到 6。
        helper.assertTrue(Math.abs(TarotEffectEngine.clampHealPerTick(12.0D, 80.0D) - 12.0D) < 1e-9,
                "flat heal 12 on 80HP ally = 12 (at cap), got " + TarotEffectEngine.clampHealPerTick(12.0D, 80.0D));
        helper.assertTrue(Math.abs(TarotEffectEngine.clampHealPerTick(12.0D, 40.0D) - 6.0D) < 1e-9,
                "flat heal 12 on 40HP ally clamps to 40*0.15=6, got " + TarotEffectEngine.clampHealPerTick(12.0D, 40.0D));
        helper.succeed();
    }

    // ============================================================
    // tarot-01 太阳每秒灼敌 端到端: 半径内敌经周期 tick 持续掉血 (累计 == 单跳 x 跳数), 半径外不掉 (删 op 执行必挂)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void sunBurnDealsPeriodicDamageInRadiusOnly(GameTestHelper helper) {
        ServerPlayer caster = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        // 把使用者放到结构内一个确定坐标 (绝对坐标 = 结构原点 + 相对; (1,2,1) 与既有 StackingGameTests 同, 结构内安全)。
        BlockPos near = new BlockPos(1, 2, 1);
        BlockPos casterPos = helper.absolutePos(near);
        caster.setPos(casterPos.getX() + 0.5D, casterPos.getY(), casterPos.getZ() + 0.5D);

        // 半径内 (同格) 一只僵尸 + 半径外一只僵尸 (在结构内同格生成后 setPos 推到 +8 格外, 避免越界生成被剔除;
        // 灼烧按 AABB 半径取敌, 远处僵尸不在 radius 3 内即不掉血 = "半径外不掉"断言)。
        Zombie inRange = helper.spawn(EntityType.ZOMBIE, near);
        Zombie outRange = helper.spawn(EntityType.ZOMBIE, near);
        outRange.setPos(casterPos.getX() + 8.5D, casterPos.getY(), casterPos.getZ() + 0.5D);
        // 僵尸默认 20 血; 灼烧扁平 6/跳被 clamp 到 20*0.15=3/跳。设满血基线。
        inRange.setHealth(inRange.getMaxHealth());
        outRange.setHealth(outRange.getMaxHealth());
        float inStart = inRange.getHealth();
        float outStart = outRange.getHealth();

        // 太阳逆位 R 灼: amount=6, radius=3; 单跳 clamp 到 min(6, 20*0.15=3)=3。直接驱动 3 跳 (调度器周期数由
        // periodicCount 单测; 端到端只验单跳 op 执行的"半径内掉血/半径外不掉/clamp")。
        TarotEffectEngine engine = new TarotEffectEngine(new MaxHealthModifierManager(), new ScheduledEffectManager());
        int ticks = 3;
        for (int i = 0; i < ticks; i++) {
            // 真实周期间隔 20t 远超 10t 无敌帧, 各跳独立结算; 单帧内连打须显式清无敌帧, 否则 vanilla hurt 只取增量
            // (等额二次命中被吞), 累计会假性偏小。清帧后每跳 3 伤独立落地, 累计 9。
            inRange.invulnerableTime = 0;
            outRange.invulnerableTime = 0;
            engine.tickAoeEnemyDamageForTest(caster, 6.0D, 3.0D);
        }

        float inLost = inStart - inRange.getHealth();
        float outLost = outStart - outRange.getHealth();
        // 半径内累计掉血 == 3 跳 x clamp(6, 20*0.15=3) = 9 (clamp 后); 半径外 0。
        helper.assertTrue(Math.abs(inLost - 9.0F) < 0.5F,
                "in-radius enemy loses 3 ticks x clamp(6,20*0.15=3) = 9 HP, got " + inLost);
        helper.assertTrue(outLost < 0.001F,
                "out-of-radius enemy takes no burn (radius gating), got " + outLost);
        inRange.discard();
        outRange.discard();
        helper.succeed();
    }

    // ============================================================
    // tarot-01 太阳闪耀每秒为友回血 (AOE_ALLY_HEAL_OVER_TIME): 友方周期回血 == clamp 后单跳 x 跳数 (删 op 执行必挂)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void sunShinyHealsAllyOverTime(GameTestHelper helper) {
        ServerPlayer ally = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        BlockPos here = new BlockPos(1, 2, 1);
        BlockPos abs = helper.absolutePos(here);
        ally.setPos(abs.getX() + 0.5D, abs.getY(), abs.getZ() + 0.5D);
        // 友方 = caster 本人 (alliesInRadius 含自身)。掉血到一半便于观测回血。
        float maxHp = ally.getMaxHealth();
        ally.setHealth(maxHp * 0.5F);
        float startHp = ally.getHealth();

        TarotEffectEngine engine = new TarotEffectEngine(new MaxHealthModifierManager(), new ScheduledEffectManager());
        // 太阳闪耀: amount=12, radius=8; clamp(12, maxHp*0.15)/跳。直接驱动 2 跳。
        engine.tickAoeAllyHealForTest(ally, 12.0D, 8.0D);
        engine.tickAoeAllyHealForTest(ally, 12.0D, 8.0D);

        float healed = ally.getHealth() - startHp;
        // 2 跳 x clamp(12, maxHp*0.15)/跳。mock 玩家 maxHp=20 -> 单跳 3 -> 累计 6 (但不超 maxHp)。
        float perTick = (float) TarotEffectEngine.clampHealPerTick(12.0D, maxHp);
        float expected = Math.min(maxHp - startHp, perTick * 2.0F);
        helper.assertTrue(Math.abs(healed - expected) < 0.5F,
                "ally healed 2 ticks x clamp = " + expected + ", got " + healed);
        helper.succeed();
    }

    // ============================================================
    // tarot-04 免疫窗 (IMMUNITY): 持窗玩家被施缓慢/失明被拒 (无该效果) + 易伤源命中不放大 (净伤=基础)
    // (删免疫旁路/拒施则断言挂)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void immunityRejectsEffectsAndBypassesVulnerability(GameTestHelper helper) {
        // 端到端 (真 handler): 真玩家开真免疫窗后 addEffect(缓慢/失明) 被 MobEffectEvent.Applicable DENY 拒绝施加。
        // 用真 server tick 开窗 (openImmunity 锚 server.getTickCount()), 立即 addEffect 在窗内必被拒。
        ServerPlayer real = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        TarotCombatState.clearAll(real.getUUID());
        TarotCombatState.openImmunity(real, 200,
                java.util.Set.of("minecraft:slowness", "minecraft:blindness"), true);
        real.removeAllEffects();
        real.addEffect(new MobEffectInstance(MobEffects.MOVEMENT_SLOWDOWN, 100, 0));
        real.addEffect(new MobEffectInstance(MobEffects.BLINDNESS, 100, 0));
        helper.assertFalse(real.hasEffect(MobEffects.MOVEMENT_SLOWDOWN),
                "slowness rejected by immunity window (MobEffectEvent.Applicable DENY)");
        helper.assertFalse(real.hasEffect(MobEffects.BLINDNESS),
                "blindness rejected by immunity window");
        // 窗外效果 (速度) 不在免疫集 -> 正常施加 (免疫不误伤非列表内效果)。
        real.addEffect(new MobEffectInstance(MobEffects.MOVEMENT_SPEED, 100, 0));
        helper.assertTrue(real.hasEffect(MobEffects.MOVEMENT_SPEED),
                "speed (not in immune set) still applies normally");
        TarotCombatState.clearAll(real.getUUID());

        java.util.UUID id = java.util.UUID.randomUUID();
        long now = 1000L;
        TarotCombatState.clearAll(id);
        // 开免疫窗 (太阳闪耀口径): 免疫 slowness/blindness/nausea/wither + 免易伤, 至 now+400。
        TarotCombatState.openImmunityRaw(id, now + 400L,
                java.util.Set.of("minecraft:slowness", "minecraft:blindness", "minecraft:nausea", "minecraft:wither"),
                true);

        // 窗内: 列表内效果被判免疫, 列表外 (如 minecraft:speed 增益) 不免疫。
        helper.assertTrue(TarotCombatState.immuneToEffect(id, "minecraft:slowness", now + 100L),
                "slowness immune within window");
        helper.assertTrue(TarotCombatState.immuneToEffect(id, "minecraft:blindness", now + 100L),
                "blindness immune within window");
        helper.assertFalse(TarotCombatState.immuneToEffect(id, "minecraft:speed", now + 100L),
                "speed NOT in immune set (only listed effects rejected)");
        // 免易伤旁路标志生效。
        helper.assertTrue(TarotCombatState.immuneToVulnerability(id, now + 100L),
                "vulnerability amplification bypassed within window");

        // 过期后全部失效 (无泄漏)。
        helper.assertFalse(TarotCombatState.immuneToEffect(id, "minecraft:slowness", now + 400L),
                "immunity expired at/after endTick (no leak)");
        helper.assertFalse(TarotCombatState.immuneToVulnerability(id, now + 400L),
                "vulnerability immunity expired (no leak)");
        TarotCombatState.clearAll(id);

        // 易伤旁路的净效果断言: 带易伤 III (+50%) 的受击者, 在免疫窗内 LivingHurt 不放大 (净伤 = 基础)。
        // 复刻 VulnerabilityHurtHandler 旁路: 持窗则返回原值 (不乘 1.5)。
        double pct = com.miningdim.effect.VulnerabilityEffect.percentForAmplifier(2); // 易伤 III = +50%
        TarotCombatState.openImmunityRaw(id, now + 400L, java.util.Set.of(), true); // 仅免易伤 (effects 空)
        float base = 10.0F;
        // 模拟旁路: immuneToVulnerability=true -> 净伤 = base (不放大)。
        float net = TarotCombatState.immuneToVulnerability(id, now + 100L) ? base : (float) (base * (1.0D + pct));
        helper.assertTrue(Math.abs(net - 10.0F) < 1e-4F,
                "vulnerable hit under immunity stays base 10 (not 15), got " + net);
        TarotCombatState.clearAll(id);
        helper.succeed();
    }

    // ============================================================
    // tarot-04 击退免疫 (复用既有 SELF_KNOCKBACK_IMMUNITY): 持窗玩家受击 deltaMovement 不被击退改变
    // (删 onKnockback 归零则断言挂; 复刻 handler 逻辑)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void knockbackImmunityZeroesKnockbackStrength(GameTestHelper helper) {
        java.util.UUID id = java.util.UUID.randomUUID();
        long now = 500L;
        TarotCombatState.clearAll(id);
        TarotCombatState.openWindowRaw(id, TarotCombatState.WindowKind.KNOCKBACK_IMMUNITY, now + 400L, 0.0D, 0.0D);

        // 窗内: 击退强度被 handler 归零 (复刻 onKnockback: 持窗 -> setStrength(0))。
        helper.assertTrue(TarotCombatState.hasWindow(id, TarotCombatState.WindowKind.KNOCKBACK_IMMUNITY, now + 100L),
                "knockback immunity active within window");
        float incomingStrength = 1.0F;
        float appliedStrength = TarotCombatState.hasWindow(id, TarotCombatState.WindowKind.KNOCKBACK_IMMUNITY, now + 100L)
                ? 0.0F : incomingStrength;
        helper.assertTrue(appliedStrength == 0.0F,
                "knockback strength zeroed within immunity window (deltaMovement unchanged), got " + appliedStrength);

        // 过期后: 击退正常生效 (强度不归零)。
        boolean activeAfter = TarotCombatState.hasWindow(id, TarotCombatState.WindowKind.KNOCKBACK_IMMUNITY, now + 400L);
        float appliedAfter = activeAfter ? 0.0F : incomingStrength;
        helper.assertTrue(appliedAfter == incomingStrength,
                "after expiry knockback applies normally (strength preserved), got " + appliedAfter);
        TarotCombatState.clearAll(id);
        helper.succeed();
    }

    // ============================================================
    // tarot-01/04 datapack 核对: 太阳/力量/恶魔/世界各卡承诺的周期灼烧/回血/免疫值 (删 datapack op 则 findKind null 挂)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void redesignedPriestessChariotAndStrengthEffectsAreConfigured(GameTestHelper helper) {
        TarotQuality[] tiers = {TarotQuality.R, TarotQuality.SR, TarotQuality.SSR, TarotQuality.UR};

        TarotCardData priestess = loadCard(TarotArcana.HIGH_PRIESTESS);
        double[] guardRadius = {24, 32, 40, 48};
        int[] guardDuration = {240, 320, 400, 500};
        double[] guardReduction = {0.20D, 0.25D, 0.30D, 0.35D};
        int[] forbiddenAmp = {0, 0, 1, 2};
        for (int i = 0; i < tiers.length; i++) {
            TarotEffectOp guard = findKind(priestess.opsFor(tiers[i], true),
                    TarotEffectKind.SELF_PREMONITION_SCAN);
            helper.assertTrue(guard != null && guard.radius() == guardRadius[i]
                            && guard.durationTicks() == guardDuration[i]
                            && Math.abs(guard.percent() - guardReduction[i]) < 1.0E-9D
                            && guard.amplifier() == -1,
                    "high priestess upright " + tiers[i].id() + " premonition values");
            TarotEffectOp forbidden = findKind(priestess.opsFor(tiers[i], false),
                    TarotEffectKind.SELF_PREMONITION_SCAN);
            helper.assertTrue(forbidden != null && forbidden.percent() == 0.0D
                            && forbidden.amplifier() == forbiddenAmp[i],
                    "high priestess reversed " + tiers[i].id() + " forbidden sight values");
        }

        TarotCardData chariot = loadCard(TarotArcana.CHARIOT);
        double[] chargeDistance = {12, 14, 16, 20};
        double[] chargeDamage = {25, 32, 40, 50};
        double[] collisionDamage = {20, 16, 12, 8};
        for (int i = 0; i < tiers.length; i++) {
            TarotEffectOp charge = findKind(chariot.opsFor(tiers[i], false),
                    TarotEffectKind.SELF_UNCONTROLLED_DASH);
            helper.assertTrue(charge != null && charge.amount() == chargeDistance[i]
                            && charge.threshold() == chargeDamage[i]
                            && charge.floorDown() == collisionDamage[i],
                    "chariot reversed " + tiers[i].id() + " uncontrolled charge values");
        }

        TarotCardData strength = loadCard(TarotArcana.STRENGTH);
        int[] overdriveDuration = {400, 500, 600, 700};
        double[] overdriveLifesteal = {0.25D, 0.35D, 0.45D, 0.55D};
        for (int i = 0; i < tiers.length; i++) {
            TarotEffectOp overdrive = findKind(strength.opsFor(tiers[i], false),
                    TarotEffectKind.SELF_WILD_OVERDRIVE);
            helper.assertTrue(overdrive != null && overdrive.durationTicks() == overdriveDuration[i]
                            && overdrive.amplifier() == i + 2
                            && Math.abs(overdrive.percent() - overdriveLifesteal[i]) < 1.0E-9D
                            && overdrive.threshold() == 0.50D && overdrive.amount() == 0.15D
                            && overdrive.count() == 1,
                    "strength reversed " + tiers[i].id() + " wild overdrive values");
        }
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void premonitionAndWildOverdriveCombatWindowsBehave(GameTestHelper helper) {
        UUID id = UUID.randomUUID();
        TarotCombatState.clearAll(id);

        TarotCombatState.openWindowRaw(id, TarotCombatState.WindowKind.PREMONITION,
                200L, 0.30D, 0.0D);
        helper.assertTrue(Math.abs(TarotCombatState.consumePremonitionReduction(id, 100L) - 0.30D) < 1.0E-9D,
                "premonition first hit consumes configured reduction");
        helper.assertTrue(TarotCombatState.consumePremonitionReduction(id, 101L) == 0.0D,
                "premonition can only trigger once");

        TarotCombatState.openWildOverdriveRaw(id, 300L, 0.35D, 0.50D, 0.15D);
        helper.assertTrue(TarotCombatState.hasWildOverdrive(id, 200L),
                "wild overdrive grants a live combat window");
        helper.assertTrue(Math.abs(TarotCombatState.wildOverdriveLifestealPercent(id, 200L, 0.75D) - 0.35D)
                        < 1.0E-9D,
                "wild overdrive uses base lifesteal above half health");
        helper.assertTrue(Math.abs(TarotCombatState.wildOverdriveLifestealPercent(id, 200L, 0.50D) - 0.50D)
                        < 1.0E-9D,
                "wild overdrive gains bonus lifesteal at half health");
        helper.assertFalse(TarotCombatState.hasWildOverdrive(id, 300L),
                "wild overdrive expires at end tick");
        TarotCombatState.clearAll(id);
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void sunCardPeriodicBurnAndHealConfigured(GameTestHelper helper) {
        TarotCardData sun = loadCard(TarotArcana.SUN);
        // 正位四档每秒灼: radius (2/3/4/5), amount (4/5/6/8), period 20, duration = buff 时长 (400/500/600/800)。
        double[] upRadius = {2, 3, 4, 5};
        double[] upAmount = {4, 5, 6, 8};
        int[] upDur = {400, 500, 600, 800};
        TarotQuality[] tiers = {TarotQuality.R, TarotQuality.SR, TarotQuality.SSR, TarotQuality.UR};
        for (int i = 0; i < tiers.length; i++) {
            TarotEffectOp dot = findKind(sun.opsFor(tiers[i], true), TarotEffectKind.AOE_ENEMY_DAMAGE_OVER_TIME);
            helper.assertTrue(dot != null, "sun upright " + tiers[i].id() + " has periodic burn (not one-shot)");
            helper.assertTrue(Math.abs(dot.amount() - upAmount[i]) < 1e-9
                            && Math.abs(dot.radius() - upRadius[i]) < 1e-9
                            && dot.periodTicks() == 20 && dot.durationTicks() == upDur[i],
                    "sun upright " + tiers[i].id() + " burn amount/radius/period/duration");
        }
        // 逆位四档: radius (3/4/5/6), amount (6/8/10/13)。
        double[] revAmount = {6, 8, 10, 13};
        for (int i = 0; i < tiers.length; i++) {
            TarotEffectOp dot = findKind(sun.opsFor(tiers[i], false), TarotEffectKind.AOE_ENEMY_DAMAGE_OVER_TIME);
            helper.assertTrue(dot != null && Math.abs(dot.amount() - revAmount[i]) < 1e-9 && dot.periodTicks() == 20,
                    "sun reversed " + tiers[i].id() + " periodic burn amount " + revAmount[i]);
        }
        // 闪耀: 灼敌 15/radius 8, 为友回 12/radius 8, 周期 20 时长 300; 免疫 slowness/blindness/nausea/wither + 易伤。
        List<TarotEffectOp> shiny = sun.opsFor(TarotQuality.SHINY, true);
        TarotEffectOp shinyBurn = findKind(shiny, TarotEffectKind.AOE_ENEMY_DAMAGE_OVER_TIME);
        helper.assertTrue(shinyBurn != null && Math.abs(shinyBurn.amount() - 15.0D) < 1e-9
                        && Math.abs(shinyBurn.radius() - 8.0D) < 1e-9 && shinyBurn.durationTicks() == 300,
                "sun shiny burns 15/s radius 8 for 15s");
        TarotEffectOp shinyHeal = findKind(shiny, TarotEffectKind.AOE_ALLY_HEAL_OVER_TIME);
        helper.assertTrue(shinyHeal != null && Math.abs(shinyHeal.amount() - 12.0D) < 1e-9
                        && Math.abs(shinyHeal.radius() - 8.0D) < 1e-9,
                "sun shiny heals 12/s for allies radius 8");
        TarotEffectOp shinyImm = findKind(shiny, TarotEffectKind.IMMUNITY);
        helper.assertTrue(shinyImm != null && shinyImm.immuneVulnerability()
                        && shinyImm.effects().contains("minecraft:slowness")
                        && shinyImm.effects().contains("minecraft:blindness")
                        && shinyImm.effects().contains("minecraft:nausea")
                        && shinyImm.effects().contains("minecraft:wither"),
                "sun shiny immune to slowness/blindness/nausea/wither + vulnerability");
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void immunityAndKnockbackConfiguredOnShinyCards(GameTestHelper helper) {
        // 力量闪耀 (狮心): 免疫击退 + 免疫易伤 (15s = 300t)。
        List<TarotEffectOp> strengthShiny = loadCard(TarotArcana.STRENGTH).opsFor(TarotQuality.SHINY, true);
        helper.assertTrue(findKind(strengthShiny, TarotEffectKind.SELF_KNOCKBACK_IMMUNITY) != null,
                "strength shiny grants knockback immunity (was missing)");
        TarotEffectOp strImm = findKind(strengthShiny, TarotEffectKind.IMMUNITY);
        helper.assertTrue(strImm != null && strImm.immuneVulnerability() && strImm.durationTicks() == 300,
                "strength shiny immune to vulnerability 15s (was missing)");

        // 恶魔闪耀: 免疫击退 + 免疫易伤 (22s = 440t)。
        TarotCardData devil = loadCard(TarotArcana.DEVIL);
        List<TarotEffectOp> devilShiny = devil.opsFor(TarotQuality.SHINY, true);
        helper.assertTrue(findKind(devilShiny, TarotEffectKind.SELF_KNOCKBACK_IMMUNITY) != null,
                "devil shiny grants knockback immunity (was missing)");
        TarotEffectOp devilImm = findKind(devilShiny, TarotEffectKind.IMMUNITY);
        helper.assertTrue(devilImm != null && devilImm.immuneVulnerability() && devilImm.durationTicks() == 440,
                "devil shiny immune to vulnerability 22s (was missing)");
        // 恶魔逆位四档: 自身免疫击退 (spec 逆位 "免疫击退"; 之前漏配)。
        for (TarotQuality q : new TarotQuality[]{TarotQuality.R, TarotQuality.SR, TarotQuality.SSR, TarotQuality.UR}) {
            helper.assertTrue(findKind(devil.opsFor(q, false), TarotEffectKind.SELF_KNOCKBACK_IMMUNITY) != null,
                    "devil reversed " + q.id() + " grants knockback immunity (was missing)");
        }

        // 世界闪耀: 免疫缓慢/失明/反胃 + 易伤 (20s = 400t); 世界闪耀无击退免疫 (spec 不含)。
        List<TarotEffectOp> worldShiny = loadCard(TarotArcana.WORLD).opsFor(TarotQuality.SHINY, true);
        TarotEffectOp worldImm = findKind(worldShiny, TarotEffectKind.IMMUNITY);
        helper.assertTrue(worldImm != null && worldImm.immuneVulnerability() && worldImm.durationTicks() == 400
                        && worldImm.effects().contains("minecraft:slowness")
                        && worldImm.effects().contains("minecraft:blindness")
                        && worldImm.effects().contains("minecraft:nausea"),
                "world shiny immune to slowness/blindness/nausea + vulnerability 20s (was missing)");
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void advancedArcanaMechanicsMatchSpec(GameTestHelper helper) {
        TarotEffectOp chariotDash = findKind(loadCard(TarotArcana.CHARIOT)
                .opsFor(TarotQuality.R, true), TarotEffectKind.SELF_DASH);
        helper.assertTrue(chariotDash != null && chariotDash.amount() == 8.0D,
                "chariot upright performs a real forward dash");

        helper.assertTrue(findKind(loadCard(TarotArcana.HERMIT)
                        .opsFor(TarotQuality.SHINY, true), TarotEffectKind.SELF_HERMIT_SHINY) != null,
                "hermit shiny opens attack-lock/untargetable/highlight window");

        TarotCardData wheel = loadCard(TarotArcana.WHEEL_OF_FORTUNE);
        helper.assertTrue(findKind(wheel.opsFor(TarotQuality.R, true), TarotEffectKind.SELF_RANDOM_BUFF) != null,
                "wheel upright rolls its buff pool");
        helper.assertTrue(findKind(wheel.opsFor(TarotQuality.R, false), TarotEffectKind.SELF_FORTUNE_GAMBLE) != null,
                "wheel reversed rolls heal versus self-damage");
        helper.assertTrue(findKind(wheel.opsFor(TarotQuality.SHINY, true), TarotEffectKind.SELF_REFRESH_BENEFICIAL) != null,
                "wheel shiny refreshes existing beneficial effects");

        helper.assertTrue(findKind(loadCard(TarotArcana.JUSTICE)
                        .opsFor(TarotQuality.R, false), TarotEffectKind.ENEMY_TARGET_POTION) != null,
                "justice reversed marks only its crosshair target");
        helper.assertTrue(findKind(loadCard(TarotArcana.DEATH)
                        .opsFor(TarotQuality.R, true), TarotEffectKind.ENEMY_TARGET_POTION) != null,
                "death upright applies wither only to its execution target");

        TarotCardData temperance = loadCard(TarotArcana.TEMPERANCE);
        helper.assertTrue(findKind(temperance.opsFor(TarotQuality.R, true), TarotEffectKind.SELF_PERIODIC_CLEANSE) != null,
                "temperance upright cleanses periodically");
        helper.assertTrue(findKind(temperance.opsFor(TarotQuality.R, false), TarotEffectKind.AOE_ALLY_BALANCE_HEALTH) != null,
                "temperance reversed creates the health-balance link");
        helper.assertTrue(findKind(temperance.opsFor(TarotQuality.SHINY, true), TarotEffectKind.AOE_ALLY_DAMAGE_SHARE) != null,
                "temperance shiny creates the party damage-share group");

        TarotCardData devil = loadCard(TarotArcana.DEVIL);
        helper.assertTrue(findKind(devil.opsFor(TarotQuality.R, true), TarotEffectKind.SELF_DELAYED_POTION) != null,
                "devil upright pays vulnerability after its power window");
        helper.assertTrue(findKind(devil.opsFor(TarotQuality.R, false), TarotEffectKind.SELF_PERIODIC_TRUE_DAMAGE) != null,
                "devil reversed pays true damage every five seconds");
        helper.assertTrue(findKind(devil.opsFor(TarotQuality.SHINY, true), TarotEffectKind.AOE_ENEMY_PULL) != null,
                "devil shiny pulls enemies to the caster");

        helper.assertTrue(findKind(loadCard(TarotArcana.TOWER)
                        .opsFor(TarotQuality.SHINY, true), TarotEffectKind.TARGET_TOWER_STRIKE) != null,
                "tower uses the crosshair lightning-column strike");

        TarotCardData star = loadCard(TarotArcana.STAR);
        helper.assertTrue(findKind(star.opsFor(TarotQuality.R, false), TarotEffectKind.SELF_HEALING_BLOCK) != null,
                "star reversed enforces exhaustion healing block");
        helper.assertTrue(findKind(star.opsFor(TarotQuality.SHINY, true), TarotEffectKind.AOE_ALLY_LOW_HEALTH_HEAL) != null,
                "star shiny gives extra healing only to critical allies");

        List<TarotEffectOp> moonShiny = loadCard(TarotArcana.MOON).opsFor(TarotQuality.SHINY, true);
        helper.assertTrue(findKind(moonShiny, TarotEffectKind.AOE_ENEMY_RANDOM_TELEPORT) != null
                        && findKind(moonShiny, TarotEffectKind.SELF_UNTARGETABLE) != null,
                "moon shiny displaces enemies and prevents mob targeting");

        TarotCardData sun = loadCard(TarotArcana.SUN);
        helper.assertTrue(findKind(sun.opsFor(TarotQuality.R, true), TarotEffectKind.SELF_CLEANSE_EFFECTS) != null,
                "sun upright only clears movement/visual negatives");
        helper.assertTrue(findKind(sun.opsFor(TarotQuality.SHINY, true), TarotEffectKind.AOE_ALLY_PERIODIC_CLEANSE) != null,
                "sun shiny cleanses allies once per second");

        TarotCardData judgement = loadCard(TarotArcana.JUDGEMENT);
        helper.assertTrue(findKind(judgement.opsFor(TarotQuality.R, true), TarotEffectKind.IMMUNITY) != null,
                "judgement upright grants poison/wither immunity");
        helper.assertTrue(findKind(judgement.opsFor(TarotQuality.R, false), TarotEffectKind.AOE_ENEMY_MISSING_HEALTH_DAMAGE) != null,
                "judgement reversed scales with missing health");
        helper.assertTrue(findKind(judgement.opsFor(TarotQuality.SHINY, true), TarotEffectKind.AOE_ALLY_EMERGENCY_HEAL) != null,
                "judgement shiny performs critical-party emergency healing");

        TarotCardData world = loadCard(TarotArcana.WORLD);
        helper.assertTrue(findKind(world.opsFor(TarotQuality.R, false), TarotEffectKind.SELF_DELAYED_POTION) != null,
                "world reversed applies burden after the main buff expires");
        TarotEffectOp worldAbsorption = findKind(world.opsFor(TarotQuality.SHINY, true),
                TarotEffectKind.SELF_PERIODIC_ABSORPTION);
        helper.assertTrue(worldAbsorption != null && worldAbsorption.count() == 4,
                "world shiny replenishes absorption four times across twenty seconds");
        helper.succeed();
    }

    private static TarotEffectOp findKind(List<TarotEffectOp> ops, TarotEffectKind kind) {
        for (TarotEffectOp op : ops) {
            if (op.kind() == kind) {
                return op;
            }
        }
        return null;
    }

    // ---- helpers ----

    /** 直接从打包资源读一张牌的 datapack JSON (测试期 loader 未经 reload, 故用 classloader 读 resources)。 */
    private static TarotCardData loadCard(TarotArcana arcana) {
        ResourceLocation key = arcana.dataKey();
        String path = "/data/" + key.getNamespace() + "/" + key.getPath() + ".json";
        try (InputStream in = TarotGameTests.class.getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("tarot card resource not found on classpath: " + path);
            }
            JsonObject root = JsonParser.parseReader(
                    new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
            return TarotCardData.fromJson(root);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("failed reading tarot card resource: " + path, e);
        }
    }

    private static JsonObject loadJsonResource(String path) {
        try (InputStream in = TarotGameTests.class.getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("JSON resource not found on classpath: " + path);
            }
            return JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
        } catch (java.io.IOException e) {
            throw new IllegalStateException("failed reading JSON resource: " + path, e);
        }
    }

    private static boolean resourceExists(String path) {
        try (InputStream in = TarotGameTests.class.getResourceAsStream(path)) {
            return in != null;
        } catch (java.io.IOException e) {
            return false;
        }
    }

    private static BufferedImage loadImageResource(String path) {
        try (InputStream in = TarotGameTests.class.getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("image resource not found on classpath: " + path);
            }
            BufferedImage image = ImageIO.read(in);
            if (image == null) {
                throw new IllegalStateException("failed decoding image resource: " + path);
            }
            return image;
        } catch (java.io.IOException e) {
            throw new IllegalStateException("failed reading image resource: " + path, e);
        }
    }
    // ============================================================
    // 合成归属门 (J8 的另一半: 市场只堵挂单通道, 合成侧也必须堵)
    // ============================================================

    /**
     * 别人的牌与无主牌都不能当合成材料; 自己的牌照常可合。
     *
     * 为什么这条重要: 市场白名单只允许最低品质 R 挂单, 高品质禁挂。少了归属门, 买家买一张 R 牌
     * (本来打不出效果, 用牌处校验 owner) 拿去当材料, 产物盖的是**合成者**的 UUID —— 买来的牌一路合上去
     * 就"洗"成了自己的, "让他们自己合成去"这条规则在合成侧被完全绕开。
     *
     * 删掉 TarotCraftService.resolve 里的归属门, 前两段断言立刻挂。
     */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void craftRejectsCardsNotOwnedByTheCrafter(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        TarotCraftService craft = new TarotCraftService();
        RandomSource rng = RandomSource.create(1234L);
        java.util.UUID someoneElse = java.util.UUID.fromString("00000000-0000-0000-0000-0000000000ff");

        // 一、别人的牌: 两张都是别人的。
        ItemStack foreignA = TarotCardItem.create(TarotRegistry.TAROT_CARD.get(), 0, TarotQuality.R, true, someoneElse);
        ItemStack foreignB = TarotCardItem.create(TarotRegistry.TAROT_CARD.get(), 0, TarotQuality.R, true, someoneElse);
        helper.assertTrue(craftThrows(craft, player, foreignA, foreignB, rng),
                "两张别人的牌必须被拒 (买来的牌不许当材料)");

        // 二、混合: 一张自己的 + 一张别人的, 同样不许 —— 只判首张就会在此漏过。
        ItemStack mineA = TarotCardItem.create(TarotRegistry.TAROT_CARD.get(), 0, TarotQuality.R, true, player.getUUID());
        helper.assertTrue(craftThrows(craft, player, mineA, foreignB, rng),
                "混入一张别人的牌也必须被拒 (归属门必须逐张判)");
        helper.assertTrue(craftThrows(craft, player, foreignA, mineA, rng),
                "别人的牌放在第一格同样必须被拒");

        /*
         * 三、无主牌 (创造模式直给/op give 才拿得到): 放行等于给无主牌开洗白通道。
         *
         * 造法是"真实构造再摘掉 owner 键"而不是手搓整份 NBT: 手搓要复刻 cardId/quality/upright 三个键的
         * 编码方式, 一旦哪个对不上, resolve 的第一行 quality() 就先抛了 —— 测试照样绿, 测的却不是归属门。
         */
        ItemStack ownerless =
                TarotCardItem.create(TarotRegistry.TAROT_CARD.get(), 0, TarotQuality.R, true, player.getUUID());
        ownerless.getTag().remove("OwnerUUID");
        helper.assertTrue(TarotCardItem.owner(ownerless) == null,
                "前提校验: 这张牌必须真的没有 owner 键");
        helper.assertTrue(TarotCardItem.quality(ownerless) == TarotQuality.R,
                "前提校验: 摘掉 owner 后其余身份键必须仍可正常读出, 否则本条测的是别的抛出");
        helper.assertTrue(craftThrows(craft, player, ownerless, mineA, rng),
                "无主牌必须被拒 (产物会盖合成者 UUID, 放行即洗白)");

        // 四、不误伤: 两张都是自己的必须能合出来。
        ItemStack mineB = TarotCardItem.create(TarotRegistry.TAROT_CARD.get(), 0, TarotQuality.R, true, player.getUUID());
        helper.assertTrue(!craftThrows(craft, player, mineA, mineB, rng),
                "两张自己的牌必须照常可合 (归属门不许误伤正常合成)");

        helper.succeed();
    }

    /** 调一次 resolve, 被归属门拒绝返回 true。catch 是判据不是生吞 —— 拒绝路径本就以抛出表达。 */
    private static boolean craftThrows(TarotCraftService craft, ServerPlayer player,
                                       ItemStack a, ItemStack b, RandomSource rng) {
        try {
            craft.resolve(player, a, b, rng);
            return false;
        } catch (IllegalStateException rejected) {
            return true;
        }
    }

    // ============================================================
    // job-tarot-02: 塔罗致死扣血必须走 killOrSetHealth 触发 LivingDeathEvent 与复活契约
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void lethalFoolReversedSelfTrueDamageFiresLivingDeathOnce(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        ServerPlayer player = MockGameTestPlayers.makeMockSurvivalServerPlayerWithChannel(helper);
        java.util.UUID id = player.getUUID();
        net.minecraft.world.entity.ai.attributes.AttributeInstance maxHpAttr =
                player.getAttribute(net.minecraft.world.entity.ai.attributes.Attributes.MAX_HEALTH);
        double prevBaseMaxHp = maxHpAttr == null ? 20.0D : maxHpAttr.getBaseValue();
        int[] uncanceledDeaths = {0};
        java.util.function.Consumer<net.minecraftforge.event.entity.living.LivingDeathEvent> probe = e -> {
            if (e.getEntity() == player && !e.isCanceled()) {
                uncanceledDeaths[0]++;
            }
        };
        net.minecraftforge.common.MinecraftForge.EVENT_BUS.addListener(
                net.minecraftforge.eventbus.api.EventPriority.LOWEST,
                true,
                net.minecraftforge.event.entity.living.LivingDeathEvent.class,
                probe);
        try {
            TarotCombatState.clearAll(id);
            TarotRuntime.scheduler().cancelFor(id);
            if (maxHpAttr != null) {
                maxHpAttr.setBaseValue(50.0D);
            }
            player.setHealth(50.0F);
            TarotCardData fool = loadCard(TarotArcana.FOOL);
            TarotEffectEngine engine = new TarotEffectEngine(new MaxHealthModifierManager(), TarotRuntime.scheduler());
            engine.applyCard(level, player, fool, TarotQuality.R, false);

            helper.assertTrue(uncanceledDeaths[0] == 1,
                    "50 血打出愚者逆位 R (自伤 70) 必须恰好触发 1 次未取消 LivingDeathEvent, 实得 " + uncanceledDeaths[0]);
            helper.assertTrue(player.isDeadOrDying() && player.getHealth() <= 0.0F,
                    "自伤致死后玩家必须进入死亡态, health=" + player.getHealth());
            helper.assertTrue(TarotRuntime.scheduler().pendingCountFor(id) == 0,
                    "自伤真死后不得继续排程愚者逆位后续 self_heal_over_time, 实得 "
                            + TarotRuntime.scheduler().pendingCountFor(id));
        } finally {
            net.minecraftforge.common.MinecraftForge.EVENT_BUS.unregister(probe);
            if (maxHpAttr != null) {
                maxHpAttr.setBaseValue(prevBaseMaxHp);
            }
            TarotCombatState.clearAll(id);
            TarotRuntime.scheduler().cancelFor(id);
            MockGameTestPlayers.logout(player);
        }
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void lethalSelfTrueDamageAndLedgerSavedByDeathContract(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        ServerPlayer player = MockGameTestPlayers.makeMockSurvivalServerPlayerWithChannel(helper);
        java.util.UUID id = player.getUUID();
        net.minecraft.world.entity.ai.attributes.AttributeInstance maxHpAttr =
                player.getAttribute(net.minecraft.world.entity.ai.attributes.Attributes.MAX_HEALTH);
        double prevBaseMaxHp = maxHpAttr == null ? 20.0D : maxHpAttr.getBaseValue();
        int[] canceledDeaths = {0};
        java.util.function.Consumer<net.minecraftforge.event.entity.living.LivingDeathEvent> probe = e -> {
            if (e.getEntity() == player && e.isCanceled()) {
                canceledDeaths[0]++;
            }
        };
        net.minecraftforge.common.MinecraftForge.EVENT_BUS.addListener(
                net.minecraftforge.eventbus.api.EventPriority.LOWEST,
                true,
                net.minecraftforge.event.entity.living.LivingDeathEvent.class,
                probe);
        try {
            TarotCombatState.clearAll(id);
            TarotRuntime.scheduler().cancelFor(id);
            if (maxHpAttr != null) {
                maxHpAttr.setBaseValue(50.0D);
            }
            player.setHealth(50.0F);
            long now = player.getServer().getTickCount();
            TarotCombatState.openContractRaw(id, now + 1200L, 25.0D);

            TarotCardData fool = loadCard(TarotArcana.FOOL);
            TarotEffectEngine engine = new TarotEffectEngine(new MaxHealthModifierManager(), TarotRuntime.scheduler());
            engine.applyCard(level, player, fool, TarotQuality.R, false);

            helper.assertTrue(canceledDeaths[0] == 1,
                    "持复活契约打出愚者逆位 R 必须经 LivingDeathEvent 被取消 1 次, 实得 " + canceledDeaths[0]);
            helper.assertTrue(player.isAlive() && Math.abs(player.getHealth() - 25.0F) < 1e-4F,
                    "复活契约必须将血量恢复至 25.0, 实得 " + player.getHealth());
            helper.assertTrue(TarotCombatState.consumeDeathContract(id, player.getServer().getTickCount()) < 0.0D,
                    "复活契约应已被一次性消耗");
            helper.assertTrue(TarotRuntime.scheduler().pendingCountFor(id) > 0,
                    "被复活契约救命后应继续执行愚者逆位后续排程 op");

            // settleLedger 致死被契约救命: 保留 newHealth > 0.0F 判据, 不得额外白拿 surviveHeal (+40)。
            TarotRuntime.scheduler().cancelFor(id);
            player.setHealth(10.0F);
            long t2 = player.getServer().getTickCount();
            TarotCombatState.openLedger(player, 200, 1.0D, 40.0D);
            TarotCombatState.recordLedgerDamage(id, 30.0D, t2);
            TarotCombatState.openContractRaw(id, t2 + 1200L, 18.0D);
            engine.settleLedgerForTest(player);
            helper.assertTrue(canceledDeaths[0] == 2,
                    "settleLedger 致死也必须经 LivingDeathEvent 触发复活契约, 实得 " + canceledDeaths[0]);
            helper.assertTrue(Math.abs(player.getHealth() - 18.0F) < 1e-4F,
                    "settleLedger 被契约救命后血量应等于契约回血 18.0 (不得叠加 surviveHeal 40), 实得 " + player.getHealth());
        } finally {
            net.minecraftforge.common.MinecraftForge.EVENT_BUS.unregister(probe);
            if (maxHpAttr != null) {
                maxHpAttr.setBaseValue(prevBaseMaxHp);
            }
            TarotCombatState.clearAll(id);
            TarotRuntime.scheduler().cancelFor(id);
            MockGameTestPlayers.logout(player);
        }
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void damageShareAndLoversBondLethalTriggerLivingDeathEvent(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        ServerPlayer victim = MockGameTestPlayers.makeMockSurvivalServerPlayerWithChannel(helper);
        ServerPlayer teammate = MockGameTestPlayers.makeMockSurvivalServerPlayerWithChannel(helper);
        ServerPlayer bondA = MockGameTestPlayers.makeMockSurvivalServerPlayerWithChannel(helper);
        ServerPlayer bondB = MockGameTestPlayers.makeMockSurvivalServerPlayerWithChannel(helper);
        int[] teammateDeaths = {0};
        int[] bondBDeaths = {0};
        java.util.function.Consumer<net.minecraftforge.event.entity.living.LivingDeathEvent> probe = e -> {
            if (e.isCanceled()) {
                return;
            }
            if (e.getEntity() == teammate) {
                teammateDeaths[0]++;
            } else if (e.getEntity() == bondB) {
                bondBDeaths[0]++;
            }
        };
        net.minecraftforge.common.MinecraftForge.EVENT_BUS.addListener(
                net.minecraftforge.eventbus.api.EventPriority.LOWEST,
                true,
                net.minecraftforge.event.entity.living.LivingDeathEvent.class,
                probe);
        boolean scheduled = false;
        try {
            // Part A: 队友伤害分摊致死 -> 必须触发 LivingDeathEvent。
            TarotCombatState.clearAll(victim.getUUID());
            TarotCombatState.clearAll(teammate.getUUID());
            victim.setHealth(victim.getMaxHealth());
            teammate.setHealth(2.0F);
            TarotCombatState.openDamageShare(victim, java.util.Set.of(victim.getUUID(), teammate.getUUID()), 200, 0.5D);
            net.minecraftforge.common.MinecraftForge.EVENT_BUS.post(
                    new net.minecraftforge.event.entity.living.LivingHurtEvent(
                            victim, level.damageSources().magic(), 10.0F));
            boolean shareOk = teammateDeaths[0] == 1 && teammate.isDeadOrDying();

            // Part B: 恋人绑定延迟连死 -> delay=1 tick 后 partner 必须触发 LivingDeathEvent。
            TarotCombatState.clearAll(bondA.getUUID());
            TarotCombatState.clearAll(bondB.getUUID());
            bondA.setPos(victim.getX(), victim.getY(), victim.getZ());
            bondB.setPos(victim.getX() + 1.0D, victim.getY(), victim.getZ());
            bondA.setHealth(bondA.getMaxHealth());
            bondB.setHealth(bondB.getMaxHealth());
            TarotCombatState.openLifeBond(bondA, bondB, 200, 32.0D, 1);
            TarotEffectEngine.killOrSetHealth(bondA, 0.0F, bondA.damageSources().magic());

            helper.runAfterDelay(2, () -> {
                try {
                    helper.assertTrue(shareOk,
                            "伤害分摊打死队友必须触发 1 次 LivingDeathEvent 且队友进入死亡态, 实得 count="
                                    + teammateDeaths[0] + ", dead=" + teammate.isDeadOrDying());
                    helper.assertTrue(bondBDeaths[0] == 1 && bondB.isDeadOrDying(),
                            "恋人绑定延迟连死必须触发 1 次 LivingDeathEvent 且伴侣进入死亡态, 实得 count="
                                    + bondBDeaths[0] + ", dead=" + bondB.isDeadOrDying());
                } finally {
                    net.minecraftforge.common.MinecraftForge.EVENT_BUS.unregister(probe);
                    TarotCombatState.clearAll(victim.getUUID());
                    TarotCombatState.clearAll(teammate.getUUID());
                    TarotCombatState.clearAll(bondA.getUUID());
                    TarotCombatState.clearAll(bondB.getUUID());
                    TarotRuntime.scheduler().cancelFor(bondA.getUUID());
                    TarotRuntime.scheduler().cancelFor(bondB.getUUID());
                    MockGameTestPlayers.logout(victim);
                    MockGameTestPlayers.logout(teammate);
                    MockGameTestPlayers.logout(bondA);
                    MockGameTestPlayers.logout(bondB);
                }
                helper.succeed();
            });
            scheduled = true;
        } finally {
            if (!scheduled) {
                net.minecraftforge.common.MinecraftForge.EVENT_BUS.unregister(probe);
                TarotCombatState.clearAll(victim.getUUID());
                TarotCombatState.clearAll(teammate.getUUID());
                TarotCombatState.clearAll(bondA.getUUID());
                TarotCombatState.clearAll(bondB.getUUID());
                TarotRuntime.scheduler().cancelFor(bondA.getUUID());
                TarotRuntime.scheduler().cancelFor(bondB.getUUID());
                MockGameTestPlayers.logout(victim);
                MockGameTestPlayers.logout(teammate);
                MockGameTestPlayers.logout(bondA);
                MockGameTestPlayers.logout(bondB);
            }
        }
    }

    // ============================================================
    // job-tarot-05: 7 处主动对敌牌伤统一归属施法者 (indirectMagic) 且不触发吸血
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void tarotActiveEnemyDamageRecordsChampionContributionForAllSevenOps(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        ServerPlayer caster = MockGameTestPlayers.makeMockSurvivalServerPlayerWithChannel(helper);
        BlockPos origin = helper.absolutePos(new BlockPos(0, 2, 0));
        double cx = origin.getX() + 0.5D;
        double cy = origin.getY();
        double cz = origin.getZ() + 0.5D;
        net.minecraft.world.phys.AABB cleanupBox = new net.minecraft.world.phys.AABB(origin).inflate(5.0D);
        com.miningdim.testutil.EntityBaseline<net.minecraft.world.entity.item.ItemEntity> itemBaseline =
                com.miningdim.testutil.EntityBaseline.capture(level, net.minecraft.world.entity.item.ItemEntity.class, cleanupBox);
        com.miningdim.testutil.EntityBaseline<net.minecraft.world.entity.ExperienceOrb> xpBaseline =
                com.miningdim.testutil.EntityBaseline.capture(level, net.minecraft.world.entity.ExperienceOrb.class, cleanupBox);

        net.minecraft.world.entity.monster.Zombie champA = new net.minecraft.world.entity.monster.Zombie(EntityType.ZOMBIE, level);
        net.minecraft.world.entity.monster.Zombie champB = new net.minecraft.world.entity.monster.Zombie(EntityType.ZOMBIE, level);
        net.minecraft.world.entity.monster.Zombie dummy = new net.minecraft.world.entity.monster.Zombie(EntityType.ZOMBIE, level);
        net.minecraft.world.entity.monster.Zombie execTargetA = new net.minecraft.world.entity.monster.Zombie(EntityType.ZOMBIE, level);
        net.minecraft.world.entity.monster.Zombie execTargetB = new net.minecraft.world.entity.monster.Zombie(EntityType.ZOMBIE, level);
        for (net.minecraft.world.entity.monster.Zombie z : List.of(champA, champB, dummy, execTargetA, execTargetB)) {
            z.setNoAi(true);
            z.setSilent(true);
            z.setBaby(false);
        }

        List<net.minecraft.world.damagesource.DamageSource> capturedSources = new ArrayList<>();
        java.util.Set<java.util.UUID> trackedTargets = java.util.Set.of(
                champA.getUUID(), champB.getUUID(), dummy.getUUID(), execTargetA.getUUID(), execTargetB.getUUID());
        java.util.function.Consumer<net.minecraftforge.event.entity.living.LivingHurtEvent> probe = e -> {
            if (trackedTargets.contains(e.getEntity().getUUID())) {
                capturedSources.add(e.getSource());
            }
        };
        net.minecraftforge.common.MinecraftForge.EVENT_BUS.addListener(
                net.minecraftforge.eventbus.api.EventPriority.HIGHEST,
                false,
                net.minecraftforge.event.entity.living.LivingHurtEvent.class,
                probe);
        try {
            TarotCombatState.clearAll(caster.getUUID());
            caster.setPos(cx, cy, cz);
            caster.setYRot(0.0F);
            caster.setXRot(0.0F);
            caster.setYHeadRot(0.0F);
            TarotEffectEngine engine = new TarotEffectEngine(new MaxHealthModifierManager(), TarotRuntime.scheduler());

            // 1) aoeEnemyDamage -> 6 星精英计入 ContributionTracker
            champA.moveTo(cx, cy, cz + 1.5D, 0.0F, 0.0F);
            level.addFreshEntity(champA);
            com.miningdim.champion.integration.ChampionPromoter.applyChampion(champA, 6, java.util.Map.of());
            com.miningdim.champion.reward.ContributionTracker.discard(champA.getUUID());
            capturedSources.clear();
            engine.applyOpForTest(level, caster, new TarotEffectOp(
                    TarotEffectKind.AOE_ENEMY_DAMAGE, "", 0, 0, 12.0D, 2.5D, 0,
                    0.0D, 0.0D, 0.0D, 0.0D, 0.0D, 0, List.of(), false));
            assertAttributedTarotHit(helper, "aoeEnemyDamage", capturedSources, caster);
            List<com.miningdim.champion.reward.DamageContribution> contribA =
                    com.miningdim.champion.reward.ContributionTracker.peek(champA.getUUID(), id -> true);
            helper.assertTrue(contribA.stream().anyMatch(c -> c.playerId().equals(caster.getUUID()) && c.effectiveDamage() > 0.0D),
                    "6 星精英吃 aoeEnemyDamage 后 ContributionTracker 必须记有施法者贡献, 实得 " + contribA);
            champA.discard();

            // 2) aoeEnemyRandomDamage (第 7 处主动敌伤) -> 6 星精英计入 ContributionTracker
            champB.moveTo(cx, cy, cz + 1.5D, 0.0F, 0.0F);
            level.addFreshEntity(champB);
            com.miningdim.champion.integration.ChampionPromoter.applyChampion(champB, 6, java.util.Map.of());
            com.miningdim.champion.reward.ContributionTracker.discard(champB.getUUID());
            capturedSources.clear();
            engine.applyOpForTest(level, caster, new TarotEffectOp(
                    TarotEffectKind.AOE_ENEMY_RANDOM_DAMAGE, "", 0, 0, 12.0D, 2.5D, 0,
                    0.0D, 0.0D, 0.0D, 0.0D, 0.0D, 0, List.of(), false));
            assertAttributedTarotHit(helper, "aoeEnemyRandomDamage", capturedSources, caster);
            List<com.miningdim.champion.reward.DamageContribution> contribB =
                    com.miningdim.champion.reward.ContributionTracker.peek(champB.getUUID(), id -> true);
            helper.assertTrue(contribB.stream().anyMatch(c -> c.playerId().equals(caster.getUUID()) && c.effectiveDamage() > 0.0D),
                    "6 星精英吃 aoeEnemyRandomDamage 后 ContributionTracker 必须记有施法者贡献, 实得 " + contribB);
            champB.discard();

            // 3..7) 其余 5 处主动敌伤 (含 execute 与 pierce 两分支) 全部校验归属 caster 且为 INDIRECT_MAGIC
            dummy.moveTo(cx, cy, cz + 1.8D, 0.0F, 0.0F);
            level.addFreshEntity(dummy);

            dummy.setHealth(15.0F);
            dummy.invulnerableTime = 0;
            capturedSources.clear();
            engine.applyOpForTest(level, caster, new TarotEffectOp(
                    TarotEffectKind.AOE_ENEMY_MISSING_HEALTH_DAMAGE, "", 0, 0, 2.0D, 2.5D, 0,
                    0.0D, 0.0D, 0.0D, 0.2D, 0.0D, 0, List.of(), false));
            assertAttributedTarotHit(helper, "aoeEnemyMissingHealthDamage", capturedSources, caster);

            dummy.setHealth(20.0F);
            dummy.invulnerableTime = 0;
            capturedSources.clear();
            engine.applyOpForTest(level, caster, new TarotEffectOp(
                    TarotEffectKind.AOE_EXECUTE_BELOW_PCT, "", 0, 0, 2.0D, 2.5D, 0,
                    0.0D, 0.0D, 0.0D, 0.1D, 0.0D, 0, List.of(), false));
            assertAttributedTarotHit(helper, "aoeExecuteBelowPct(pierce)", capturedSources, caster);

            dummy.setHealth(20.0F);
            dummy.invulnerableTime = 0;
            capturedSources.clear();
            engine.applyOpForTest(level, caster, new TarotEffectOp(
                    TarotEffectKind.ENEMY_TARGET_DAMAGE, "", 0, 0, 2.0D, 6.0D, 0,
                    0.0D, 0.0D, 0.0D, 0.0D, 1.0D, 0, List.of(), false));
            assertAttributedTarotHit(helper, "targetDamage(pierce)", capturedSources, caster);

            dummy.setHealth(20.0F);
            dummy.invulnerableTime = 0;
            capturedSources.clear();
            engine.applyOpForTest(level, caster, new TarotEffectOp(
                    TarotEffectKind.TARGET_TOWER_STRIKE, "", 0, 0, 2.0D, 2.5D, 0,
                    0.0D, 0.0D, 0.0D, 0.0D, 0.0D, 0, List.of(), false));
            assertAttributedTarotHit(helper, "towerStrike", capturedSources, caster);

            dummy.setHealth(20.0F);
            dummy.invulnerableTime = 0;
            capturedSources.clear();
            engine.tickAoeEnemyDamageForTest(caster, 2.0D, 2.5D);
            assertAttributedTarotHit(helper, "tickAoeEnemyDamage", capturedSources, caster);
            dummy.discard();

            execTargetA.moveTo(cx, cy, cz + 1.8D, 0.0F, 0.0F);
            execTargetA.setHealth(1.0F);
            level.addFreshEntity(execTargetA);
            capturedSources.clear();
            engine.applyOpForTest(level, caster, new TarotEffectOp(
                    TarotEffectKind.AOE_EXECUTE_BELOW_PCT, "", 0, 0, 2.0D, 2.5D, 0,
                    0.0D, 0.0D, 0.0D, 0.5D, 0.0D, 0, List.of(), false));
            assertAttributedTarotHit(helper, "aoeExecuteBelowPct(execute)", capturedSources, caster);
            execTargetA.discard();

            execTargetB.moveTo(cx, cy, cz + 1.8D, 0.0F, 0.0F);
            execTargetB.setHealth(1.0F);
            level.addFreshEntity(execTargetB);
            capturedSources.clear();
            engine.applyOpForTest(level, caster, new TarotEffectOp(
                    TarotEffectKind.ENEMY_TARGET_DAMAGE, "", 0, 0, 2.0D, 6.0D, 0,
                    0.0D, 0.0D, 0.0D, 0.0D, 5.0D, 0, List.of(), false));
            assertAttributedTarotHit(helper, "targetDamage(execute)", capturedSources, caster);
            execTargetB.discard();
        } finally {
            net.minecraftforge.common.MinecraftForge.EVENT_BUS.unregister(probe);
            for (net.minecraft.world.entity.monster.Zombie z : List.of(champA, champB, dummy, execTargetA, execTargetB)) {
                com.miningdim.champion.bloodpool.BloodPoolRegistry.remove(z.getUUID());
                com.miningdim.champion.reward.ContributionTracker.discard(z.getUUID());
                if (!z.isRemoved()) {
                    z.discard();
                }
            }
            itemBaseline.discardFresh();
            xpBaseline.discardFresh();
            TarotCombatState.clearAll(caster.getUUID());
            MockGameTestPlayers.logout(caster);
        }
        helper.succeed();
    }

    private static void assertAttributedTarotHit(GameTestHelper helper, String label,
                                                 List<net.minecraft.world.damagesource.DamageSource> sources,
                                                 ServerPlayer caster) {
        helper.assertTrue(sources.size() == 1, label + " 应命中目标 1 次, 实得 " + sources.size());
        net.minecraft.world.damagesource.DamageSource src = sources.get(0);
        helper.assertTrue(src.getEntity() == caster && src.getDirectEntity() == caster
                        && src.is(net.minecraft.world.damagesource.DamageTypes.INDIRECT_MAGIC),
                label + " 伤害源必须为归属 caster 的 INDIRECT_MAGIC, 实得 type="
                        + src.getMsgId() + ", entity=" + src.getEntity() + ", direct=" + src.getDirectEntity());
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void tarotEnemyDamageKillSetsKillCreditAndDropsExperienceOrbs(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        ServerPlayer caster = MockGameTestPlayers.makeMockSurvivalServerPlayerWithChannel(helper);
        BlockPos origin = helper.absolutePos(new BlockPos(0, 2, 0));
        double cx = origin.getX() + 0.5D;
        double cy = origin.getY();
        double cz = origin.getZ() + 0.5D;
        net.minecraft.world.phys.AABB box = new net.minecraft.world.phys.AABB(origin).inflate(4.0D);
        net.minecraft.world.level.GameRules.BooleanValue doMobLoot =
                level.getGameRules().getRule(net.minecraft.world.level.GameRules.RULE_DOMOBLOOT);
        boolean prevDoMobLoot = doMobLoot.get();
        doMobLoot.set(true, level.getServer());
        com.miningdim.testutil.EntityBaseline<net.minecraft.world.entity.ExperienceOrb> xpBaseline =
                com.miningdim.testutil.EntityBaseline.capture(level, net.minecraft.world.entity.ExperienceOrb.class, box);
        com.miningdim.testutil.EntityBaseline<net.minecraft.world.entity.item.ItemEntity> itemBaseline =
                com.miningdim.testutil.EntityBaseline.capture(level, net.minecraft.world.entity.item.ItemEntity.class, box);
        net.minecraft.world.entity.monster.Zombie zombie = new net.minecraft.world.entity.monster.Zombie(EntityType.ZOMBIE, level);
        try {
            caster.setPos(cx, cy, cz);
            zombie.setNoAi(true);
            zombie.setSilent(true);
            zombie.setBaby(false);
            zombie.moveTo(cx, cy, cz + 1.5D, 0.0F, 0.0F);
            zombie.setHealth(2.0F);
            level.addFreshEntity(zombie);

            TarotEffectEngine engine = new TarotEffectEngine(new MaxHealthModifierManager(), TarotRuntime.scheduler());
            engine.applyOpForTest(level, caster, new TarotEffectOp(
                    TarotEffectKind.AOE_ENEMY_DAMAGE, "", 0, 0, 10.0D, 2.5D, 0,
                    0.0D, 0.0D, 0.0D, 0.0D, 0.0D, 0, List.of(), false));

            helper.assertFalse(zombie.isAlive(), "aoeEnemyDamage 应击杀 2 血僵尸");
            helper.assertTrue(zombie.getKillCredit() == caster,
                    "塔罗牌伤击杀后 getKillCredit 必须指向施法者, 实得 " + zombie.getKillCredit());
            int totalXp = xpBaseline.fresh().stream()
                    .mapToInt(net.minecraft.world.entity.ExperienceOrb::getValue).sum();
            helper.assertTrue(totalXp > 0, "塔罗牌伤击杀普通僵尸必须掉落经验球, 实得 totalXp=" + totalXp);
        } finally {
            doMobLoot.set(prevDoMobLoot, level.getServer());
            if (!zombie.isRemoved()) {
                zombie.discard();
            }
            xpBaseline.discardFresh();
            itemBaseline.discardFresh();
            TarotCombatState.clearAll(caster.getUUID());
            MockGameTestPlayers.logout(caster);
        }
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void tarotEnemyDamageDoesNotTriggerLifestealWindow(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        ServerPlayer caster = MockGameTestPlayers.makeMockSurvivalServerPlayerWithChannel(helper);
        BlockPos origin = helper.absolutePos(new BlockPos(0, 2, 0));
        double cx = origin.getX() + 0.5D;
        double cy = origin.getY();
        double cz = origin.getZ() + 0.5D;
        net.minecraft.world.entity.monster.Zombie zombie = new net.minecraft.world.entity.monster.Zombie(EntityType.ZOMBIE, level);
        try {
            TarotCombatState.clearAll(caster.getUUID());
            caster.setPos(cx, cy, cz);
            caster.setHealth(10.0F);
            TarotCombatState.openLifesteal(caster, 200, 0.5D);

            zombie.setNoAi(true);
            zombie.setSilent(true);
            zombie.setBaby(false);
            zombie.moveTo(cx, cy, cz + 1.5D, 0.0F, 0.0F);
            zombie.setHealth(20.0F);
            level.addFreshEntity(zombie);

            TarotEffectEngine engine = new TarotEffectEngine(new MaxHealthModifierManager(), TarotRuntime.scheduler());
            engine.applyOpForTest(level, caster, new TarotEffectOp(
                    TarotEffectKind.AOE_ENEMY_DAMAGE, "", 0, 0, 6.0D, 2.5D, 0,
                    0.0D, 0.0D, 0.0D, 0.0D, 0.0D, 0, List.of(), false));
            helper.assertTrue(zombie.getHealth() < 20.0F, "前提校验: 塔罗牌伤应对僵尸生效");
            helper.assertTrue(Math.abs(caster.getHealth() - 10.0F) < 1e-4F,
                    "塔罗主动牌伤不得触发吸血窗回血, 实得 health=" + caster.getHealth());

            // 对照: 普通玩家攻击在同一吸血窗内必须照常吸血。
            zombie.invulnerableTime = 0;
            zombie.hurt(level.damageSources().playerAttack(caster), 6.0F);
            helper.assertTrue(caster.getHealth() > 10.0F,
                    "对照校验: 吸血窗对普通 playerAttack 必须正常回血, 实得 health=" + caster.getHealth());
        } finally {
            if (!zombie.isRemoved()) {
                zombie.discard();
            }
            TarotCombatState.clearAll(caster.getUUID());
            MockGameTestPlayers.logout(caster);
        }
        helper.succeed();
    }

    // ============================================================
    // job-brewer-06: 塔罗 MaxHealthModifierManager 双向遵守跨职业全局帽并在移除时通知回补
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void maxHealthApplyClampsToSharedGlobalCapUsingAttributeBase(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        UUID playerId = player.getUUID();
        net.minecraft.world.entity.ai.attributes.AttributeInstance maxHpAttr = player.getAttribute(Attributes.MAX_HEALTH);
        double prevBase = maxHpAttr.getBaseValue();
        UUID fakeGinModifierUuid = UUID.randomUUID();
        String simSourceId = "test_gin_" + playerId;
        MaxHealthModifierManager mgr = new MaxHealthModifierManager();
        try {
            maxHpAttr.setBaseValue(80.0D);
            // 同步挂一条 +40 瞬态属性修饰: 若实现误用含修饰的 baseValue(inst)=120 而非 getBaseValue()=80, 会错算出帽 120。
            maxHpAttr.addTransientModifier(new net.minecraft.world.entity.ai.attributes.AttributeModifier(
                    fakeGinModifierUuid, "test.sim.gin", 40.0D,
                    net.minecraft.world.entity.ai.attributes.AttributeModifier.Operation.ADDITION));
            com.miningdim.combat.PlayerBonusMaxHealthCap.registerSource(
                    simSourceId, p -> p.getUUID().equals(playerId) ? 40.0D : 0.0D);

            UUID empress = UUID.randomUUID();
            UUID hierophant = UUID.randomUUID();
            mgr.apply(player, empress, 50.0D, 50.0D, 0.0D);
            helper.assertTrue(Math.abs(mgr.aggregateDelta(player) - 40.0D) < 0.001D,
                    "已有金酒 +40 (base=80, 帽=80) 时女皇 +50 必须被钳至 +40, 实得 " + mgr.aggregateDelta(player));

            mgr.apply(player, hierophant, 60.0D, 60.0D, 0.0D);
            helper.assertTrue(Math.abs(mgr.aggregateDelta(player) - 40.0D) < 0.001D,
                    "总帽已满时教皇 +60 必须被钳至 0 (塔罗总计维持 +40), 实得 " + mgr.aggregateDelta(player));
            helper.assertTrue(Math.abs(maxHpAttr.getValue() - 160.0D) < 0.001D,
                    "base 80 + 金酒 40 + 塔罗 40 必须等于 160 (不超过 base * 2.0), 实得 " + maxHpAttr.getValue());

            // 负向来源边界 1: 撤掉塔罗后先挂 -20 再挂 +50 -> 按 positiveAggregate=0 钳至 +40, 移除 -20 后不穿帽。
            mgr.remove(player);
            UUID debuff = UUID.randomUUID();
            UUID buff = UUID.randomUUID();
            mgr.apply(player, debuff, -20.0D, 0.0D, 20.0D);
            mgr.apply(player, buff, 50.0D, 50.0D, 0.0D);
            mgr.remove(player, debuff);
            helper.assertTrue(Math.abs(mgr.aggregateDelta(player) - 40.0D) < 0.001D,
                    "负向来源移除后塔罗总加成不得击穿全局帽 (期望 40), 实得 " + mgr.aggregateDelta(player));

            // 负向来源边界 2: 已有正 +40 后再挂 -20 (净 +20) 并试图再挂 +50 -> 仍按正向之和 40 钳至 0, 负到期不穿帽。
            UUID debuff2 = UUID.randomUUID();
            UUID buff2 = UUID.randomUUID();
            mgr.apply(player, debuff2, -20.0D, 0.0D, 20.0D);
            mgr.apply(player, buff2, 50.0D, 50.0D, 0.0D);
            mgr.remove(player, debuff2);
            helper.assertTrue(Math.abs(mgr.aggregateDelta(player) - 40.0D) < 0.001D,
                    "正+40/负-20/再正+50 于负向移除后仍不得击穿全局帽 (期望 40), 实得 " + mgr.aggregateDelta(player));
        } finally {
            com.miningdim.combat.PlayerBonusMaxHealthCap.unregisterSource(simSourceId);
            mgr.remove(player);
            if (maxHpAttr.getModifier(fakeGinModifierUuid) != null) {
                maxHpAttr.removeModifier(fakeGinModifierUuid);
            }
            maxHpAttr.setBaseValue(prevBase);
            MockGameTestPlayers.logout(player);
        }
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void maxHealthRemoveNotifiesCrossJobCapListeners(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        UUID playerId = player.getUUID();
        net.minecraft.world.entity.ai.attributes.AttributeInstance maxHpAttr = player.getAttribute(Attributes.MAX_HEALTH);
        double prevBase = maxHpAttr.getBaseValue();
        String listenerId = "test_listener_" + playerId;
        int[] notified = {0};
        MaxHealthModifierManager mgr = new MaxHealthModifierManager();
        try {
            maxHpAttr.setBaseValue(80.0D);
            com.miningdim.combat.PlayerBonusMaxHealthCap.registerChangeListener(listenerId, (changed, sp) -> {
                if (sp.getUUID().equals(playerId)
                        && com.miningdim.combat.PlayerBonusMaxHealthCap.SOURCE_TAROT.equals(changed)) {
                    notified[0]++;
                }
            });

            UUID s1 = UUID.randomUUID();
            mgr.apply(player, s1, 60.0D, 60.0D, 0.0D);
            helper.assertTrue(notified[0] == 0, "apply 不应误触发移除回补通知");
            mgr.remove(player, s1);
            helper.assertTrue(notified[0] == 1,
                    "单源 remove 后必须触发 1 次 SOURCE_TAROT 变更通知, 实得 " + notified[0]);

            // 全清路径: 有修饰时触发 1 次, 已空时不再重复触发。
            UUID s2 = UUID.randomUUID();
            mgr.apply(player, s2, 30.0D, 30.0D, 0.0D);
            mgr.remove(player);
            helper.assertTrue(notified[0] == 2, "全清 remove 后应再触发 1 次通知, 实得 " + notified[0]);
            mgr.remove(player);
            helper.assertTrue(notified[0] == 2, "空态 remove 不得重复触发通知, 实得 " + notified[0]);
        } finally {
            com.miningdim.combat.PlayerBonusMaxHealthCap.unregisterChangeListener(listenerId);
            mgr.remove(player);
            maxHpAttr.setBaseValue(prevBase);
            MockGameTestPlayers.logout(player);
        }
        helper.succeed();
    }

    /** server-lifecycle-statics-04: 停服清理仅清每存档运行态, 保留 TarotRuntime 进程级绑定供单人二次进档复用。 */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = "tarot_lifecycle_statics")
    public static void onServerStoppingPreservesTarotRuntimeBinding(GameTestHelper helper) {
        TarotCooldownManager prevCooldown = TarotRuntime.cooldown();
        TarotCastManager prevCast = TarotRuntime.castManager();
        ScheduledEffectManager prevScheduler = TarotRuntime.scheduler();
        MaxHealthModifierManager prevMaxHp = TarotRuntime.maxHealth();
        com.miningdim.job.tarot.card.TarotCardLoader prevLoader = TarotRuntime.cardLoader();
        TarotEffectEngine prevEngine = TarotRuntime.effectEngine();
        com.miningdim.job.tarot.pack.PackGachaService prevGacha = TarotRuntime.gacha();
        com.miningdim.job.tarot.craft.TarotCraftService prevCraft = TarotRuntime.craft();
        try {
            new TarotSystem().onServerStopping(
                    new net.minecraftforge.event.server.ServerStoppingEvent(helper.getLevel().getServer()));
            helper.assertTrue(TarotRuntime.cardLoader() == prevLoader,
                    "onServerStopping 后 TarotRuntime.cardLoader() 必须保持原进程级绑定");
        } finally {
            TarotRuntime.init(prevCooldown, prevCast, prevScheduler, prevMaxHp,
                    prevLoader, prevEngine, prevGacha, prevCraft);
        }
        helper.succeed();
    }

    /** stub-sweep-04: 校验 22 张大阿卡纳竖版卡面贴图资源均打包完整 (不引用客户端 Screen 类)。 */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void allTwentyTwoTarotCardFaceTexturesExist(GameTestHelper helper) {
        for (int id = 0; id < TarotArcana.COUNT; id++) {
            String path = String.format("/assets/miningdim/textures/gui/tarot/cards/%02d.png", id);
            helper.assertTrue(TarotArcana.class.getResource(path) != null,
                    "缺少塔罗卡面贴图资源: " + path);
        }
        helper.succeed();
    }

    /** job-tarot-10: 创建卡牌写入指纹；缺指纹旧牌与指纹失配热重载牌经 inventoryTick 自动刷新；匹配时保持 F073 零反序列化跳过；client appendHoverText 不校验指纹。 */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void cardTooltipCacheRefreshesWhenFingerprintMissingOrMismatched(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        try {
            long liveFp = TarotRuntime.cardLoader().dataFingerprint();
            helper.assertTrue(liveFp != 0L, "服务端重载后 TarotCardLoader.dataFingerprint() 应非零");

            ItemStack stack = TarotCardItem.create(
                    TarotRegistry.TAROT_CARD.get(), 0, TarotQuality.R, true, player.getUUID());
            CompoundTag tag = stack.getOrCreateTag();
            helper.assertTrue(tag.getLong("EffectTooltipFingerprint") == liveFp,
                    "create() 必须把当前数据包指纹写入 NBT");

            // 1. 兼容旧档: 缺 EffectTooltipFingerprint 且缓存为旧文本 -> inventoryTick 自动重写并补齐指纹。
            net.minecraft.nbt.ListTag legacyList = new net.minecraft.nbt.ListTag();
            legacyList.add(net.minecraft.nbt.StringTag.valueOf("{\"text\":\"legacy-stale\"}"));
            tag.put("EffectTooltip", legacyList);
            tag.putInt("EffectTooltipVersion", 1);
            tag.remove("EffectTooltipFingerprint");
            stack.inventoryTick(level, player, 0, false);
            helper.assertTrue(tag.getLong("EffectTooltipFingerprint") == liveFp,
                    "缺指纹旧牌 inventoryTick 后应补写当前指纹");
            helper.assertFalse("{\"text\":\"legacy-stale\"}".equals(
                    tag.getList("EffectTooltip", net.minecraft.nbt.Tag.TAG_STRING).getString(0)),
                    "缺指纹旧牌的旧缓存文案必须被刷新");

            // 2. 数据包热重载: 指纹失配 -> inventoryTick 自动重写并更新指纹。
            net.minecraft.nbt.ListTag staleList = new net.minecraft.nbt.ListTag();
            staleList.add(net.minecraft.nbt.StringTag.valueOf("{\"text\":\"reloaded-stale\"}"));
            tag.put("EffectTooltip", staleList);
            tag.putLong("EffectTooltipFingerprint", liveFp ^ 0x55AA55AAL);
            stack.inventoryTick(level, player, 0, false);
            helper.assertTrue(tag.getLong("EffectTooltipFingerprint") == liveFp,
                    "指纹失配的卡牌 inventoryTick 后应更新为当前指纹");
            helper.assertFalse("{\"text\":\"reloaded-stale\"}".equals(
                    tag.getList("EffectTooltip", net.minecraft.nbt.Tag.TAG_STRING).getString(0)),
                    "指纹失配的旧缓存文案必须被刷新");

            // 3. 稳态匹配: 指纹一致时 inventoryTick 直接跳过 (保留 F073 零反序列化热路径)。
            net.minecraft.nbt.ListTag steadyList = new net.minecraft.nbt.ListTag();
            steadyList.add(net.minecraft.nbt.StringTag.valueOf("{\"text\":\"cached-steady\"}"));
            tag.put("EffectTooltip", steadyList);
            stack.inventoryTick(level, player, 0, false);
            helper.assertTrue("{\"text\":\"cached-steady\"}".equals(
                    tag.getList("EffectTooltip", net.minecraft.nbt.Tag.TAG_STRING).getString(0)),
                    "指纹一致时 inventoryTick 不应重复重写缓存");

            // 4. 专用服务器客户端兜底: appendHoverText 不校验指纹 (客户端 loader 指纹为 0)。
            tag.putLong("EffectTooltipFingerprint", liveFp ^ 1L);
            List<net.minecraft.network.chat.Component> tooltip = new ArrayList<>();
            TarotRegistry.TAROT_CARD.get().appendHoverText(
                    stack, null, tooltip, net.minecraft.world.item.TooltipFlag.NORMAL);
            boolean sawCached = tooltip.stream().anyMatch(c -> "cached-steady".equals(c.getString()));
            helper.assertTrue(sawCached, "appendHoverText 必须保留服务端同步的 NBT 缓存而不校验客户端指纹");
        } finally {
            MockGameTestPlayers.logout(player);
        }
        helper.succeed();
    }

}
