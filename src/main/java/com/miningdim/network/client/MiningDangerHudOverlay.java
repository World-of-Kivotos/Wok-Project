package com.miningdim.network.client;

import com.miningdim.config.MiningClientConfig;
import com.miningdim.core.GenState;
import com.miningdim.core.IMiningNetwork;
import com.miningdim.core.MiningConstants;
import com.miningdim.network.ClientDangerState;
import com.miningdim.network.ClientFeedback;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.RegisterGuiOverlaysEvent;
import net.minecraftforge.client.gui.overlay.ForgeGui;
import net.minecraftforge.client.gui.overlay.VanillaGuiOverlay;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

import java.util.Locale;

/**
 * 矿洞危险度 / 实例状态 HUD 与屏幕压暗覆层 (设计文档 15.4.2 / 15.4.4 / 16.5)。
 *
 * 仅客户端加载 (MOD/FORGE 双总线均限定 {@link Dist#CLIENT}, 专用服务端永不触链)。
 * 严格遵循服务端权威 (N2): 只读 {@link ClientDangerState} 与 {@link ClientFeedback} 缓存, 不自算危险度。
 * 面板锚定屏幕右上角, 避开左上角 {@code MinerHudOverlay} 与底部原版物品栏。
 * 受 {@link MiningClientConfig#DANGER_VISUAL_MODE}、{@link MiningClientConfig#SHOW_INSTANCE_HUD}、
 * {@link MiningClientConfig#DANGER_HUD_SCALE} 实时控制; 离开矿洞维度或登出时立即清快照。
 */
@Mod.EventBusSubscriber(modid = MiningConstants.MODID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.MOD)
public final class MiningDangerHudOverlay {

    private MiningDangerHudOverlay() {
    }

    private static final String DIM_OVERLAY_ID = "mining_danger_dim";
    private static final String HUD_OVERLAY_ID = "mining_danger_hud";

    /** lightDimFactor = 1.0 时对应的最大黑色压暗透明度 (保留矿洞可玩视野, 不至于全黑)。 */
    private static final float MAX_SCREEN_DIM_ALPHA = 0.55F;

    private static final int MARGIN = 4;
    private static final int PAD = 4;
    private static final int LINE_H = 10;
    private static final int GAP = 6;
    private static final int BAR_W = 104;
    private static final int BAR_H = 4;
    private static final int BAR_GAP = 3;

    private static final int COLOR_BG = 0x90000000;
    private static final int COLOR_HEADER = 0xFFFFE066;
    private static final int COLOR_LABEL = 0xFFCCCCCC;
    private static final int COLOR_TEXT = 0xFFFFFFFF;
    private static final int COLOR_BAR_BG = 0xFF3A3A3A;
    private static final int COLOR_SAFE = 0xFF55E06B;
    private static final int COLOR_ALERT = 0xFFFFC94D;
    private static final int COLOR_HIGH = 0xFFFF5C5C;

    @SubscribeEvent
    public static void onRegisterOverlays(RegisterGuiOverlaysEvent event) {
        event.registerAbove(VanillaGuiOverlay.VIGNETTE.id(), DIM_OVERLAY_ID, MiningDangerHudOverlay::renderScreenDim);
        event.registerAbove(VanillaGuiOverlay.HOTBAR.id(), HUD_OVERLAY_ID, MiningDangerHudOverlay::renderHud);
    }

    /** 客户端登出事件清理: 切换服务器或重进存档前清空旧危险度与实例快照。 */
    @Mod.EventBusSubscriber(modid = MiningConstants.MODID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
    public static final class ForgeBus {

        private ForgeBus() {
        }

        @SubscribeEvent
        public static void onLoggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
            clearCachedState();
        }
    }

    private static void renderScreenDim(ForgeGui gui, GuiGraphics g, float partialTick,
                                        int screenWidth, int screenHeight) {
        Minecraft mc = gui.getMinecraft();
        if (mc.player == null || mc.level == null) {
            return;
        }
        if (!mc.level.dimension().equals(MiningConstants.MINING_LEVEL)) {
            clearCachedState();
            return;
        }
        if (MiningClientConfig.DANGER_VISUAL_MODE.get() != MiningClientConfig.DangerVisualMode.HUD_AND_SCREEN_DIM) {
            return;
        }
        if (!ClientDangerState.hasData()) {
            return;
        }
        float rawDim = ClientDangerState.lightDimFactor();
        if (!Float.isFinite(rawDim) || rawDim <= 0.0F) {
            return;
        }
        float clampedDim = rawDim > 1.0F ? 1.0F : rawDim;
        int alpha = Math.round(clampedDim * MAX_SCREEN_DIM_ALPHA * 255.0F);
        if (alpha > 0) {
            g.fill(0, 0, screenWidth, screenHeight, alpha << 24);
        }
    }

    private static void renderHud(ForgeGui gui, GuiGraphics g, float partialTick,
                                  int screenWidth, int screenHeight) {
        Minecraft mc = gui.getMinecraft();
        if (mc.player == null || mc.level == null) {
            return;
        }
        if (!mc.level.dimension().equals(MiningConstants.MINING_LEVEL)) {
            clearCachedState();
            return;
        }
        if (mc.options.hideGui || !MiningClientConfig.SHOW_INSTANCE_HUD.get()) {
            return;
        }
        if (MiningClientConfig.DANGER_VISUAL_MODE.get() == MiningClientConfig.DangerVisualMode.OFF) {
            return;
        }

        boolean hasDanger = ClientDangerState.hasData();
        long feedbackInstanceId = ClientFeedback.lastInstanceId();
        boolean hasInstanceFeedback = feedbackInstanceId >= 0L;
        if (!hasDanger && !hasInstanceFeedback) {
            return;
        }

        Font font = mc.font;
        Component header = Component.translatableWithFallback("hud.miningdim.danger.title", "矿洞状态");

        int maxW = font.width(header);
        int textLines = 1;

        Component tierLabel = null;
        Component tierValue = null;
        int tierColor = COLOR_SAFE;
        Component dangerLabel = null;
        Component dangerValue = null;
        int barFilled = 0;

        if (hasDanger) {
            IMiningNetwork.DangerTier tier = ClientDangerState.tier();
            float danger = ClientDangerState.danger();
            float dangerMax = ClientDangerState.dangerMax();
            tierLabel = Component.translatableWithFallback("hud.miningdim.danger.tier", "危险档位");
            tierValue = tierText(tier);
            tierColor = tierColor(tier);
            dangerLabel = Component.translatableWithFallback("hud.miningdim.danger.value", "危险度");
            dangerValue = Component.literal(formatDanger(danger, dangerMax));

            float ratio = (Float.isFinite(danger) && Float.isFinite(dangerMax) && dangerMax > 0.0F)
                    ? danger / dangerMax
                    : 0.0F;
            if (ratio < 0.0F) {
                ratio = 0.0F;
            } else if (ratio > 1.0F) {
                ratio = 1.0F;
            }
            barFilled = Math.round(BAR_W * ratio);

            maxW = Math.max(maxW, BAR_W);
            maxW = Math.max(maxW, rowWidth(font, tierLabel, tierValue));
            maxW = Math.max(maxW, rowWidth(font, dangerLabel, dangerValue));
            textLines += 2;
        }

        long shownInstanceId = hasInstanceFeedback ? feedbackInstanceId : ClientDangerState.instanceId();
        Component instanceLabel = null;
        Component instanceValue = null;
        if (shownInstanceId >= 0L) {
            instanceLabel = Component.translatableWithFallback("hud.miningdim.instance.id", "实例");
            instanceValue = Component.literal("#" + shownInstanceId);
            maxW = Math.max(maxW, rowWidth(font, instanceLabel, instanceValue));
            textLines += 1;
        }

        Component stateLabel = null;
        Component stateValue = null;
        Component playersLabel = null;
        Component playersValue = null;
        if (hasInstanceFeedback) {
            GenState genState = ClientFeedback.lastGenState();
            stateLabel = Component.translatableWithFallback("hud.miningdim.instance.state", "状态");
            stateValue = genStateText(genState, ClientFeedback.lastGenProgress());
            playersLabel = Component.translatableWithFallback("hud.miningdim.instance.players", "人数");
            playersValue = Component.literal(Integer.toString(ClientFeedback.lastPlayerCount()));
            maxW = Math.max(maxW, rowWidth(font, stateLabel, stateValue));
            maxW = Math.max(maxW, rowWidth(font, playersLabel, playersValue));
            textLines += 2;
        }

        int panelW = maxW + PAD * 2;
        int panelH = PAD * 2 + textLines * LINE_H + (hasDanger ? BAR_H + BAR_GAP : 0);
        float scale = MiningClientConfig.DANGER_HUD_SCALE.get().floatValue();

        g.pose().pushPose();
        try {
            // 锚定右上角并按 scale 缩放, 避免放大后右侧裁切出屏且与左上角 MinerHudOverlay 物理隔离。
            g.pose().translate(screenWidth - MARGIN, MARGIN, 0.0F);
            g.pose().scale(scale, scale, 1.0F);

            int left = -panelW;
            g.fill(left, 0, 0, panelH, COLOR_BG);

            int x = left + PAD;
            int y = PAD;

            g.drawString(font, header, x, y, COLOR_HEADER);
            y += LINE_H;

            if (hasDanger) {
                y = drawRow(g, font, x, y, tierLabel, tierValue, tierColor);
                y = drawRow(g, font, x, y, dangerLabel, dangerValue, COLOR_TEXT);
                g.fill(x, y, x + BAR_W, y + BAR_H, COLOR_BAR_BG);
                if (barFilled > 0) {
                    g.fill(x, y, x + barFilled, y + BAR_H, tierColor);
                }
                y += BAR_H + BAR_GAP;
            }

            if (shownInstanceId >= 0L) {
                y = drawRow(g, font, x, y, instanceLabel, instanceValue, COLOR_TEXT);
            }

            if (hasInstanceFeedback) {
                y = drawRow(g, font, x, y, stateLabel, stateValue, COLOR_TEXT);
                drawRow(g, font, x, y, playersLabel, playersValue, COLOR_TEXT);
            }
        } finally {
            g.pose().popPose();
        }
    }

    private static void clearCachedState() {
        ClientDangerState.clear();
        ClientFeedback.clear();
    }

    private static int drawRow(GuiGraphics g, Font font, int x, int y,
                               Component label, Component value, int valueColor) {
        g.drawString(font, label, x, y, COLOR_LABEL);
        g.drawString(font, value, x + font.width(label) + GAP, y, valueColor);
        return y + LINE_H;
    }

    private static int rowWidth(Font font, Component label, Component value) {
        return font.width(label) + GAP + font.width(value);
    }

    private static String formatDanger(float danger, float dangerMax) {
        float safeDanger = Float.isFinite(danger) ? danger : 0.0F;
        float safeMax = Float.isFinite(dangerMax) ? dangerMax : 0.0F;
        return String.format(Locale.ROOT, "%.1f / %.0f", safeDanger, safeMax);
    }

    private static Component tierText(IMiningNetwork.DangerTier tier) {
        return switch (tier) {
            case SAFE -> Component.translatableWithFallback("hud.miningdim.danger.tier.safe", "安全");
            case ALERT -> Component.translatableWithFallback("hud.miningdim.danger.tier.alert", "警戒");
            case HIGH -> Component.translatableWithFallback("hud.miningdim.danger.tier.high", "高危");
        };
    }

    private static int tierColor(IMiningNetwork.DangerTier tier) {
        return switch (tier) {
            case SAFE -> COLOR_SAFE;
            case ALERT -> COLOR_ALERT;
            case HIGH -> COLOR_HIGH;
        };
    }

    private static Component genStateText(GenState state, float progress) {
        return switch (state) {
            case PENDING -> Component.translatableWithFallback("hud.miningdim.instance.state.pending", "等待中");
            case GENERATING -> {
                float clamped = Float.isFinite(progress)
                        ? (progress < 0.0F ? 0.0F : Math.min(1.0F, progress))
                        : 0.0F;
                int pct = Math.round(clamped * 100.0F);
                yield Component.translatableWithFallback(
                        "hud.miningdim.instance.state.generating", "生成中 %s%%", pct);
            }
            case READY -> Component.translatableWithFallback("hud.miningdim.instance.state.ready", "就绪");
            case READY_FALLBACK -> Component.translatableWithFallback("hud.miningdim.instance.state.fallback", "降级就绪");
            case RESETTING -> Component.translatableWithFallback("hud.miningdim.instance.state.resetting", "重置中");
            case FAILED -> Component.translatableWithFallback("hud.miningdim.instance.state.failed", "失败");
            case RECYCLED -> Component.translatableWithFallback("hud.miningdim.instance.state.recycled", "已回收");
        };
    }
}
