package com.miningdim.marriage.client;

import com.miningdim.marriage.RingItem;
import com.miningdim.marriage.RingResonanceState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.IEventBus;

import java.util.UUID;

/**
 * 婚戒距离共鸣纯客户端渲染逻辑 (结婚系统 spec 第八章, quest-marriage-04)。
 *
 * 仅在客户端经 {@link com.miningdim.marriage.MarriageSystem} 的 {@code FMLClientSetupEvent} +
 * {@code DistExecutor} 双箭头注册到 Forge 事件总线, 专用服务端永不加载本类。
 * 使用本地世界已加载的伴侣实体 ({@code level.getPlayerByUUID}) 计算距离: 零额外网络包、零服务端开销。
 */
public final class RingResonanceClient {

    private static boolean registered = false;

    private RingResonanceClient() {
    }

    public static void register(IEventBus forgeBus) {
        if (registered) {
            return;
        }
        registered = true;
        forgeBus.addListener(RingResonanceClient::onClientTick);
        forgeBus.addListener(RingResonanceClient::onLoggingOut);
    }

    private static void onLoggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
        RingResonanceState.clear();
    }

    private static void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer self = mc.player;
        if (self == null || mc.level == null) {
            RingResonanceState.clear();
            return;
        }
        UUID spouseId = heldWeddingRingSpouse(self);
        if (spouseId == null) {
            RingResonanceState.clear();
            return;
        }
        Player spouse = mc.level.getPlayerByUUID(spouseId);
        if (spouse == null || spouse == self || !spouse.isAlive()) {
            RingResonanceState.clear();
            return;
        }
        double distance = self.distanceTo(spouse);
        int interval = RingResonanceState.particleIntervalTicks(distance);
        if (interval <= 0) {
            RingResonanceState.clear();
            return;
        }
        RingResonanceState.update(spouseId);

        if (!mc.isPaused() && mc.level.getGameTime() % interval == 0L) {
            RandomSource rng = mc.level.random;
            int count = distance <= 8.0D ? 2 : 1;
            for (int i = 0; i < count; i++) {
                double px = self.getX() + (rng.nextDouble() - 0.5D) * 0.7D;
                double py = self.getY() + 1.0D + rng.nextDouble() * 0.5D;
                double pz = self.getZ() + (rng.nextDouble() - 0.5D) * 0.7D;
                mc.level.addParticle(ParticleTypes.HEART, px, py, pz, 0.0D, 0.02D, 0.0D);
            }
        }
    }

    private static UUID heldWeddingRingSpouse(LocalPlayer self) {
        UUID main = weddingRingSpouse(self.getMainHandItem());
        if (main != null) {
            return main;
        }
        return weddingRingSpouse(self.getOffhandItem());
    }

    private static UUID weddingRingSpouse(ItemStack stack) {
        if (stack.isEmpty() || !(stack.getItem() instanceof RingItem ring) || ring.isEngagement()) {
            return null;
        }
        return RingItem.spouseUUID(stack);
    }
}
