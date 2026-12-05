package com.miningdim.job.engineer;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.world.item.ItemStack;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * 纳米特效文案与 tooltip 行构建纯逻辑（无客户端专属类依赖，供服务端修复反馈与客户端
 * {@code ItemTooltipEvent} 共同复用）。
 */
public final class NanoEffectTooltipFormatter {

    private NanoEffectTooltipFormatter() {
    }

    /** 把一组纳米特效拼接为可翻译组件（单特效直接返回其 translatable 节点）。 */
    public static Component formatEffectNames(Set<NanoEffect> effects) {
        MutableComponent out = null;
        for (NanoEffect effect : effects) {
            MutableComponent name = Component.translatable(effect.translationKey());
            if (out == null) {
                out = name;
            } else {
                out = out.append(Component.translatable("tooltip.miningdim.nano.effect_separator")).append(name);
            }
        }
        return out == null ? Component.empty() : out;
    }

    /** 读取物品 NBT 上的纳米特效并追加展示行；无特效物品直接早退不改列表。 */
    public static void appendLines(ItemStack stack, List<Component> lines) {
        if (stack.isEmpty()) {
            return;
        }
        EnumSet<NanoEffect> effects = NanoNbt.effects(stack);
        if (effects.isEmpty()) {
            return;
        }
        int maxCharges = EngineerConfig.SPEC.isLoaded()
                ? EngineerConfig.SHIELD_MAX_CHARGES.get()
                : EngineerConfig.SHIELD_MAX_CHARGES.getDefault();
        for (NanoEffect effect : effects) {
            ChatFormatting color = effect == NanoEffect.TOTEM ? ChatFormatting.GOLD : ChatFormatting.AQUA;
            Component name = Component.translatable(effect.translationKey());
            if (effect == NanoEffect.SHIELD) {
                lines.add(Component.translatable("tooltip.miningdim.nano.effect_shield",
                        name, NanoNbt.shieldCharges(stack), maxCharges).withStyle(color));
            } else {
                lines.add(Component.translatable("tooltip.miningdim.nano.effect_line", name).withStyle(color));
            }
        }
    }
}
