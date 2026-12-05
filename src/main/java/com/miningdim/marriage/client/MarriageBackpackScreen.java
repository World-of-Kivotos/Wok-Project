package com.miningdim.marriage.client;

import com.miningdim.marriage.MarriageBackpackMenu;
import com.miningdim.menu.AbstractMiningScreen;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Inventory;

/**
 * 共享背包客户端屏幕 (结婚系统 spec 第四章; 仅客户端逻辑端加载, 经 {@link MarriageBackpackClient} + DistExecutor 隔离
 * 注册)。按当前婚龄可见格数对应的行数 (1..6) 复用原版 {@code generic_54.png} 分两段绘制 (与原版
 * {@code ContainerScreen} 逐像素一致), 并重算 {@code inventoryLabelY} 避免标签压在槽位上。
 *
 * 服务端权威: 取放变更走原版 menu 同步回服务端校验 (容器 canPlaceItem 白名单), 客户端不自算、不对账。
 */
public final class MarriageBackpackScreen extends AbstractMiningScreen<MarriageBackpackMenu> {

    private static final int W = 176;
    private static final int HEADER_HEIGHT = 17;
    private static final int ROW_HEIGHT = 18;
    private static final int PLAYER_INV_V = 126;
    private static final int PLAYER_INV_HEIGHT = 96;
    private static final int BASE_HEIGHT = 114;
    private static final int INVENTORY_LABEL_OFFSET = 94;

    private final int containerRows;

    public MarriageBackpackScreen(MarriageBackpackMenu menu, Inventory inv, Component title) {
        super(menu, inv, title, MarriageBackpackMenu.BG, W,
                BASE_HEIGHT + MarriageBackpackMenu.rowCount(menu.containerSlotCount()) * ROW_HEIGHT);
        this.containerRows = MarriageBackpackMenu.rowCount(menu.containerSlotCount());
        this.inventoryLabelY = this.imageHeight - INVENTORY_LABEL_OFFSET;
    }

    @Override
    protected void renderBg(GuiGraphics graphics, float partialTick, int mouseX, int mouseY) {
        int x = (this.width - this.imageWidth) / 2;
        int y = (this.height - this.imageHeight) / 2;
        int topHeight = this.containerRows * ROW_HEIGHT + HEADER_HEIGHT;
        graphics.blit(MarriageBackpackMenu.BG, x, y, 0, 0, this.imageWidth, topHeight);
        graphics.blit(MarriageBackpackMenu.BG, x, y + topHeight, 0, PLAYER_INV_V, this.imageWidth, PLAYER_INV_HEIGHT);
        renderExtra(graphics, x, y, mouseX, mouseY, partialTick);
    }
}
