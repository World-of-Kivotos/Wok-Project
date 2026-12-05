package com.miningdim.job.engineer.client;

import com.miningdim.job.engineer.NanoEffectTooltipFormatter;
import net.minecraftforge.event.entity.player.ItemTooltipEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;

/**
 * 仅客户端订阅的纳米护甲特效 tooltip 处理器（经 {@code DistExecutor.unsafeRunWhenOn(Dist.CLIENT, ...)} 注册）。
 * 从服务端同步的 {@code MiningdimNano} NBT 追加特效名与护盾剩余充能，不做任何世界写。
 */
public final class NanoEffectTooltipClient {

    @SubscribeEvent
    public void onItemTooltip(ItemTooltipEvent event) {
        NanoEffectTooltipFormatter.appendLines(event.getItemStack(), event.getToolTip());
    }
}
