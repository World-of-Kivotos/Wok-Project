package com.miningdim.job.engineer;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.miningdim.core.MiningConstants;
import com.miningdim.entry.MiningCapabilities;
import com.miningdim.job.JobId;
import com.miningdim.job.JobProgress;
import com.miningdim.job.engineer.effect.NanoReactorHandler;
import com.miningdim.testutil.MockGameTestPlayers;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraftforge.event.entity.living.LivingDeathEvent;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;

/**
 * launch/16-arms-minor 千年工程师回归用例 (job-engineer-06 / job-engineer-10)。
 * 严格不引用任何客户端 tooltip 类（仅测服务端反馈消息与纯数据 {@link NanoEffectTooltipFormatter}）。
 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class EngineerMinorGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "engineer_minor";

    private EngineerMinorGameTests() {
    }

    /** job-engineer-06: 高级/闪耀套件掷出纳米特效时消息携带特效 lang 键，且纯格式化器与双语 lang 完整有效。 */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void nanoRepairFeedbackIncludesEffectKeyAndFormatterRendersNbt(GameTestHelper helper) {
        String[] requiredKeys = {
                "message.miningdim.engineer.repair.rerolled",
                "message.miningdim.engineer.repair.done_with_effect",
                "effect.miningdim.nano.reshape",
                "effect.miningdim.nano.vitality",
                "effect.miningdim.nano.shield",
                "effect.miningdim.nano.totem",
                "tooltip.miningdim.nano.effect_line",
                "tooltip.miningdim.nano.effect_shield",
                "tooltip.miningdim.nano.effect_separator"
        };
        assertLangKeysValid(helper, "/assets/miningdim/lang/zh_cn.json", requiredKeys);
        assertLangKeysValid(helper, "/assets/miningdim/lang/en_us.json", requiredKeys);

        ServerLevel level = helper.getLevel();
        ServerPlayer player = MockGameTestPlayers.makeMockSurvivalServerPlayerWithChannel(helper);
        try {
            EmbeddedChannel ch = (EmbeddedChannel) player.connection.connection.channel();

            // 1. 高级套件 (qualityHits=20 -> 概率 0.20 + 0.05*20 = 1.0 必掷) 修复受损护甲 -> done_with_effect + 特效键。
            ItemStack damagedArmor = new ItemStack(Items.DIAMOND_CHESTPLATE);
            damagedArmor.setDamageValue(40);
            ItemStack highPlate = new ItemStack(ModEngineerItems.plate(NanoTier.HIGH).get());
            NanoNbt.stampProducer(highPlate, player.getUUID(), false, 20);
            player.setItemInHand(InteractionHand.MAIN_HAND, highPlate);
            player.setItemInHand(InteractionHand.OFF_HAND, damagedArmor);
            clearOutbound(ch);
            highPlate.use(level, player, InteractionHand.MAIN_HAND);
            EnumSet<NanoEffect> highRolled = NanoNbt.effects(damagedArmor);
            helper.assertTrue(highRolled.size() == 1, "高级套件满概率应必掷 1 个纳米特效, 实得=" + highRolled);
            NanoEffect highEffect = highRolled.iterator().next();
            List<String> highKeys = drainActionbarKeys(ch);
            helper.assertTrue(highKeys.contains("message.miningdim.engineer.repair.done_with_effect"),
                    "掷出特效的修复应发送 done_with_effect, 实得=" + highKeys);
            helper.assertTrue(highKeys.contains(highEffect.translationKey()),
                    "修复消息必须包含所掷特效键 " + highEffect.translationKey() + ", 实得=" + highKeys);

            // 2. 闪耀套件重掷满耐久护甲 -> rerolled + 特效键。
            ItemStack fullArmor = new ItemStack(Items.DIAMOND_CHESTPLATE);
            ItemStack radiantPlate = new ItemStack(ModEngineerItems.plate(NanoTier.RADIANT).get());
            player.setItemInHand(InteractionHand.MAIN_HAND, radiantPlate);
            player.setItemInHand(InteractionHand.OFF_HAND, fullArmor);
            clearOutbound(ch);
            radiantPlate.use(level, player, InteractionHand.MAIN_HAND);
            EnumSet<NanoEffect> radiantRolled = NanoNbt.effects(fullArmor);
            helper.assertTrue(radiantRolled.size() == 1, "闪耀套件应必掷 1 个纳米特效, 实得=" + radiantRolled);
            NanoEffect radiantEffect = radiantRolled.iterator().next();
            List<String> rerollKeys = drainActionbarKeys(ch);
            helper.assertTrue(rerollKeys.contains("message.miningdim.engineer.repair.rerolled"),
                    "满耐久闪耀重掷应发送 repair.rerolled, 实得=" + rerollKeys);
            helper.assertTrue(rerollKeys.contains(radiantEffect.translationKey()),
                    "rerolled 消息必须包含所掷特效键 " + radiantEffect.translationKey() + ", 实得=" + rerollKeys);

            // 3. 低级套件 (不掷特效) 修复受损护甲 -> 维持原 repair.done。
            ItemStack plainDamaged = new ItemStack(Items.DIAMOND_CHESTPLATE);
            plainDamaged.setDamageValue(20);
            ItemStack lowPlate = new ItemStack(ModEngineerItems.plate(NanoTier.LOW).get());
            player.setItemInHand(InteractionHand.MAIN_HAND, lowPlate);
            player.setItemInHand(InteractionHand.OFF_HAND, plainDamaged);
            clearOutbound(ch);
            lowPlate.use(level, player, InteractionHand.MAIN_HAND);
            List<String> lowKeys = drainActionbarKeys(ch);
            helper.assertTrue(lowKeys.contains("message.miningdim.engineer.repair.done"),
                    "无特效修复应保持 repair.done, 实得=" + lowKeys);
            helper.assertFalse(lowKeys.contains("message.miningdim.engineer.repair.done_with_effect"),
                    "低级套件不应发送 done_with_effect, 实得=" + lowKeys);

            // 4. 纯 tooltip 格式化器: 无特效不追加；TOTEM 追加 effect_line；SHIELD 追加 effect_shield 并含充能数。
            List<Component> emptyLines = new ArrayList<>();
            NanoEffectTooltipFormatter.appendLines(new ItemStack(Items.DIAMOND_CHESTPLATE), emptyLines);
            helper.assertTrue(emptyLines.isEmpty(), "无特效护甲不得追加 tooltip 行");

            ItemStack shieldArmor = new ItemStack(Items.DIAMOND_CHESTPLATE);
            NanoNbt.writeEffects(shieldArmor, EnumSet.of(NanoEffect.SHIELD, NanoEffect.TOTEM));
            NanoNbt.setShieldCharges(shieldArmor, 3);
            List<Component> effectLines = new ArrayList<>();
            NanoEffectTooltipFormatter.appendLines(shieldArmor, effectLines);
            List<String> tooltipKeys = new ArrayList<>();
            for (Component line : effectLines) {
                collectKeys(line, tooltipKeys);
            }
            helper.assertTrue(tooltipKeys.contains("tooltip.miningdim.nano.effect_shield")
                            && tooltipKeys.contains("effect.miningdim.nano.shield"),
                    "SHIELD 护甲应追加 effect_shield 行, 实得=" + tooltipKeys);
            helper.assertTrue(tooltipKeys.contains("tooltip.miningdim.nano.effect_line")
                            && tooltipKeys.contains("effect.miningdim.nano.totem"),
                    "TOTEM 护甲应追加 effect_line 行, 实得=" + tooltipKeys);
            boolean sawChargeCount = effectLines.stream()
                    .filter(c -> c.getContents() instanceof TranslatableContents tc
                            && "tooltip.miningdim.nano.effect_shield".equals(tc.getKey()))
                    .anyMatch(c -> {
                        Object[] args = ((TranslatableContents) c.getContents()).getArgs();
                        return args.length >= 2 && Integer.valueOf(3).equals(args[1]);
                    });
            helper.assertTrue(sawChargeCount, "SHIELD tooltip 应携带当前剩余充能数 3");
        } finally {
            MockGameTestPlayers.logout(player);
        }
        helper.succeed();
    }

    /** job-engineer-10: 纳米图腾放行 /kill 与虚空 (bypasses_invulnerability) 不取消事件、不写 CD、不扣耐久；常规致死照常复活。 */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void nanoTotemIgnoresBypassInvulnerabilityAndRevivesNormalDeath(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        ServerPlayer player = MockGameTestPlayers.makeMockSurvivalServerPlayerWithChannel(helper);
        try {
            ItemStack chest = new ItemStack(Items.DIAMOND_CHESTPLATE);
            NanoNbt.writeEffects(chest, EnumSet.of(NanoEffect.TOTEM));
            player.setItemSlot(EquipmentSlot.CHEST, chest);

            JobProgress engineer = MiningCapabilities.get(player)
                    .orElseThrow(() -> new IllegalStateException("mock 玩家缺少能力"))
                    .jobProgress(JobId.ENGINEER);
            engineer.setNanoReactorCdEndTick(0L);
            long beforeCd = engineer.nanoReactorCdEndTick();

            NanoReactorHandler handler = new NanoReactorHandler();
            LivingDeathEvent killEvent = new LivingDeathEvent(player, level.damageSources().genericKill());
            handler.onLivingDeath(killEvent);
            helper.assertFalse(killEvent.isCanceled(), "/kill (genericKill) 不得被纳米图腾拦截");
            helper.assertTrue(engineer.nanoReactorCdEndTick() == beforeCd,
                    "/kill 不得消耗纳米图腾 CD, 实得=" + engineer.nanoReactorCdEndTick());
            helper.assertTrue(chest.getDamageValue() == 0,
                    "/kill 不得扣除图腾护甲耐久, damage=" + chest.getDamageValue());

            LivingDeathEvent voidEvent = new LivingDeathEvent(player, level.damageSources().fellOutOfWorld());
            handler.onLivingDeath(voidEvent);
            helper.assertFalse(voidEvent.isCanceled(), "虚空伤害 (fellOutOfWorld) 不得被纳米图腾拦截");
            helper.assertTrue(engineer.nanoReactorCdEndTick() == beforeCd,
                    "虚空伤害不得消耗纳米图腾 CD, 实得=" + engineer.nanoReactorCdEndTick());
            helper.assertTrue(chest.getDamageValue() == 0,
                    "虚空伤害不得扣除图腾护甲耐久, damage=" + chest.getDamageValue());

            // 对照: 常规致死伤害在 CD 就绪时应正常取消并进入 CD。
            long now = level.getServer().overworld().getGameTime();
            LivingDeathEvent normalEvent = new LivingDeathEvent(player, level.damageSources().generic());
            handler.onLivingDeath(normalEvent);
            helper.assertTrue(normalEvent.isCanceled(), "常规致死伤害应被纳米图腾正常拦截复活");
            helper.assertTrue(engineer.nanoReactorCdEndTick() > now,
                    "常规复活后应写入共享 CD, 实得=" + engineer.nanoReactorCdEndTick());
            helper.assertTrue(chest.getDamageValue() > 0,
                    "常规复活后应扣除图腾护甲耐久, damage=" + chest.getDamageValue());
        } finally {
            MockGameTestPlayers.logout(player);
        }
        helper.succeed();
    }

    private static void clearOutbound(EmbeddedChannel channel) {
        while (channel.readOutbound() != null) {
            // 清空既有出站封包。
        }
    }

    private static List<String> drainActionbarKeys(EmbeddedChannel channel) {
        List<String> keys = new ArrayList<>();
        Object outbound;
        while ((outbound = channel.readOutbound()) != null) {
            if (outbound instanceof ClientboundSetActionBarTextPacket pkt) {
                collectKeys(pkt.getText(), keys);
            } else if (outbound instanceof ClientboundSystemChatPacket pkt && pkt.overlay()) {
                collectKeys(pkt.content(), keys);
            }
        }
        return keys;
    }

    private static void collectKeys(Component component, List<String> out) {
        if (component.getContents() instanceof TranslatableContents tc) {
            out.add(tc.getKey());
            for (Object arg : tc.getArgs()) {
                if (arg instanceof Component argComp) {
                    collectKeys(argComp, out);
                }
            }
        }
        for (Component sibling : component.getSiblings()) {
            collectKeys(sibling, out);
        }
    }

    private static void assertLangKeysValid(GameTestHelper helper, String resourcePath, String[] keys) {
        try (InputStream in = EngineerMinorGameTests.class.getResourceAsStream(resourcePath)) {
            helper.assertTrue(in != null, "缺少语言文件: " + resourcePath);
            try (InputStreamReader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                JsonObject obj = JsonParser.parseReader(reader).getAsJsonObject();
                for (String key : keys) {
                    JsonElement el = obj.get(key);
                    helper.assertTrue(el != null && el.isJsonPrimitive() && !el.getAsString().isBlank(),
                            resourcePath + " 缺少或为空的键: " + key);
                }
                String rerolled = String.format(
                        obj.get("message.miningdim.engineer.repair.rerolled").getAsString(), "Armor", "Shield");
                helper.assertTrue(rerolled.contains("Armor") && rerolled.contains("Shield"),
                        resourcePath + " rerolled 占位符错误: " + rerolled);
                String doneEff = String.format(
                        obj.get("message.miningdim.engineer.repair.done_with_effect").getAsString(), "Armor", 50, "Shield");
                helper.assertTrue(doneEff.contains("Armor") && doneEff.contains("50") && doneEff.contains("Shield"),
                        resourcePath + " done_with_effect 占位符错误: " + doneEff);
                String shieldTip = String.format(
                        obj.get("tooltip.miningdim.nano.effect_shield").getAsString(), "Shield", 3, 5);
                helper.assertTrue(shieldTip.contains("Shield") && shieldTip.contains("3") && shieldTip.contains("5"),
                        resourcePath + " effect_shield 占位符错误: " + shieldTip);
            }
        } catch (IOException e) {
            throw new RuntimeException("读取语言文件失败: " + resourcePath, e);
        }
    }
}
