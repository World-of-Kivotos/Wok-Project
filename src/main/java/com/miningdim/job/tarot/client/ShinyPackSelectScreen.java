package com.miningdim.job.tarot.client;

import com.miningdim.core.MiningConstants;
import com.miningdim.job.tarot.TarotArcana;
import com.miningdim.job.tarot.pack.ShinyPackSelectMenu;
import com.miningdim.menu.AbstractMiningScreen;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.player.Inventory;

/**
 * 闪耀卡包自选 GUI 客户端屏幕 (TarotReader spec 第七章)。22 张大阿卡纳排成竖版卡面网格
 * (4 行 x 6 列, 末行 4 张居中), 悬停高亮并显示中文牌名 tooltip, 左键点击发
 * clickMenuButton(cardId) 到服务端给一张该牌 SSR。
 */
public final class ShinyPackSelectScreen extends AbstractMiningScreen<ShinyPackSelectMenu> {

    private static final ResourceLocation BG =
            new ResourceLocation(MiningConstants.MODID, "textures/gui/container/shiny_select.png");
    private static final int W = 192;
    private static final int H = 204;

    private static final int COLS = 6;
    private static final int THUMB_W = 24;
    private static final int THUMB_H = 42;
    private static final int GAP_X = 4;
    private static final int GAP_Y = 3;
    private static final int CELL_W = THUMB_W + GAP_X;
    private static final int CELL_H = THUMB_H + GAP_Y;
    private static final int GRID_X = 14;
    private static final int GRID_Y = 20;

    /** 卡面原图为 184x326 竖版, 必须走 11 参 blit 缩放避免裁切变形 (同 ClientTarotCardTooltip)。 */
    private static final int CARD_TEXTURE_WIDTH = 184;
    private static final int CARD_TEXTURE_HEIGHT = 326;

    private static final int COLOR_PANEL_BG = 0xF00D1932;
    private static final int COLOR_PANEL_BORDER = 0xFF3E5678;
    private static final int COLOR_CARD_BORDER = 0xFF4A668C;
    private static final int COLOR_CARD_HOVER = 0xFFFFD866;
    private static final int COLOR_CARD_HOVER_TINT = 0x28FFF2B2;
    private static final int COLOR_TITLE = 0xFFE6F0FF;

    private static final ResourceLocation[] CARD_TEXTURES = buildCardTextures();

    public ShinyPackSelectScreen(ShinyPackSelectMenu menu, Inventory inv, Component title) {
        super(menu, inv, title, BG, W, H);
    }

    private static ResourceLocation[] buildCardTextures() {
        ResourceLocation[] out = new ResourceLocation[TarotArcana.COUNT];
        for (int id = 0; id < TarotArcana.COUNT; id++) {
            String num = id < 10 ? "0" + id : Integer.toString(id);
            out[id] = new ResourceLocation(MiningConstants.MODID, "textures/gui/tarot/cards/" + num + ".png");
        }
        return out;
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (button == 0) {
            int cardId = cardIdAt(mouseX, mouseY);
            if (cardId >= 0) {
                if (this.minecraft != null && this.minecraft.gameMode != null) {
                    this.minecraft.gameMode.handleInventoryButtonClick(this.menu.containerId, cardId);
                }
                return true;
            }
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    protected void renderBg(GuiGraphics graphics, float partialTick, int mouseX, int mouseY) {
        int x = (this.width - this.imageWidth) / 2;
        int y = (this.height - this.imageHeight) / 2;
        graphics.fill(x - 1, y - 1, x + this.imageWidth + 1, y + this.imageHeight + 1, COLOR_PANEL_BORDER);
        graphics.fill(x, y, x + this.imageWidth, y + this.imageHeight, COLOR_PANEL_BG);
        renderExtra(graphics, x, y, mouseX, mouseY, partialTick);
    }

    @Override
    protected void renderLabels(GuiGraphics graphics, int mouseX, int mouseY) {
        // 无背包槽的纯按钮选择界面: 仅绘制居中标题, 不绘制多余的 playerInventoryTitle 压住卡面。
        int titleX = (this.imageWidth - this.font.width(this.title)) / 2;
        graphics.drawString(this.font, this.title, titleX, 6, COLOR_TITLE, false);
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        super.render(graphics, mouseX, mouseY, partialTick);
        int hovered = cardIdAt(mouseX, mouseY);
        if (hovered >= 0) {
            TarotArcana arcana = TarotArcana.byId(hovered);
            graphics.renderTooltip(
                    this.font,
                    Component.translatable("tooltip.miningdim.tarot.arcana." + arcana.id()),
                    mouseX,
                    mouseY);
        }
    }

    private int cellX(int baseLeft, int cardId) {
        int row = cardId / COLS;
        int col = cardId % COLS;
        int rowStart = row * COLS;
        int itemsInRow = Math.min(COLS, TarotArcana.COUNT - rowStart);
        int totalRowW = COLS * CELL_W - GAP_X;
        int curRowW = itemsInRow * CELL_W - GAP_X;
        int offset = (totalRowW - curRowW) / 2;
        return baseLeft + GRID_X + offset + col * CELL_W;
    }

    private int cellY(int baseTop, int cardId) {
        int row = cardId / COLS;
        return baseTop + GRID_Y + row * CELL_H;
    }

    private int cardIdAt(double mouseX, double mouseY) {
        for (int id = 0; id < TarotArcana.COUNT; id++) {
            int x = cellX(this.leftPos, id);
            int y = cellY(this.topPos, id);
            if (mouseX >= x && mouseX < x + THUMB_W && mouseY >= y && mouseY < y + THUMB_H) {
                return id;
            }
        }
        return -1;
    }

    @Override
    protected void renderExtra(GuiGraphics graphics, int leftPos, int topPos, int mouseX, int mouseY, float pt) {
        int hovered = cardIdAt(mouseX, mouseY);
        for (int id = 0; id < TarotArcana.COUNT; id++) {
            int x = cellX(leftPos, id);
            int y = cellY(topPos, id);
            boolean isHovered = id == hovered;
            int borderColor = isHovered ? COLOR_CARD_HOVER : COLOR_CARD_BORDER;
            graphics.fill(x - 1, y - 1, x + THUMB_W + 1, y + THUMB_H + 1, borderColor);
            graphics.blit(
                    CARD_TEXTURES[id],
                    x, y,
                    THUMB_W, THUMB_H,
                    0.0F, 0.0F,
                    CARD_TEXTURE_WIDTH, CARD_TEXTURE_HEIGHT,
                    CARD_TEXTURE_WIDTH, CARD_TEXTURE_HEIGHT);
            if (isHovered) {
                graphics.fill(x, y, x + THUMB_W, y + THUMB_H, COLOR_CARD_HOVER_TINT);
            }
        }
    }
}
