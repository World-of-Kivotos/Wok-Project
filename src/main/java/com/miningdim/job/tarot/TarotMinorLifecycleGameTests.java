package com.miningdim.job.tarot;

import com.miningdim.core.MiningConstants;
import com.miningdim.testutil.MockGameTestPlayers;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.util.UUID;

/**
 * 塔罗师 Minor 生命周期与 NBT 边界回归测试 (launch/19-webui-minor; 零客户端类引用)。
 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class TarotMinorLifecycleGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "tarot_minor_lifecycle";

    private TarotMinorLifecycleGameTests() {
    }

    /** server-lifecycle-statics-03: 关服 cancelAll 必须把演出中的卡牌退还给在线玩家并撤销单卡冷却（F074 刻意保留 GCD）。 */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH, timeoutTicks = 120)
    public static void cancelAllRefundsInFlightTarotCastCardAndClearsCooldown(GameTestHelper helper) {
        MinecraftServer server = helper.getLevel().getServer();
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        int cardId = 0;
        TarotQuality quality = TarotQuality.R;
        ItemStack card = TarotCardItem.create(TarotRegistry.TAROT_CARD.get(), cardId, quality, true, player.getUUID());
        player.setItemInHand(InteractionHand.MAIN_HAND, card);

        boolean ok = false;
        try {
            boolean started = TarotPlayHandler.tryPlay(helper.getLevel(), player,
                    player.getMainHandItem(), InteractionHand.MAIN_HAND);
            helper.assertTrue(started, "自有 R 级塔罗牌应成功进入揭牌演出");
            helper.assertTrue(player.getMainHandItem().isEmpty(), "进入演出时原主手牌应已被扣除");
            helper.assertTrue(TarotRuntime.castManager().isCasting(player.getUUID()),
                    "进入演出后 isCasting 必须为 true");

            TarotRuntime.castManager().cancelAll(server);
            helper.assertFalse(TarotRuntime.castManager().isCasting(player.getUUID()),
                    "cancelAll 后 isCasting 必须为 false");

            ItemStack refunded = ItemStack.EMPTY;
            for (ItemStack slot : player.getInventory().items) {
                if (slot.is(TarotRegistry.TAROT_CARD.get())
                        && TarotCardItem.hasReadableCardIdentity(slot)
                        && TarotCardItem.cardId(slot) == cardId
                        && TarotCardItem.quality(slot) == quality
                        && TarotCardItem.upright(slot)) {
                    refunded = slot;
                    break;
                }
            }
            helper.assertTrue(!refunded.isEmpty() && refunded.getCount() == 1,
                    "cancelAll 必须把同 cardId/同品质/正位的卡牌退还到玩家背包");

            // F074: refundCast 撤销该卡每卡 CD 但刻意保留短 GCD；待 GCD 自然过期后立即可再次打出。
            ItemStack replayCard = refunded.copy();
            refunded.shrink(1);
            int waitTicks = Math.max(1, TarotConfig.GCD_TICKS.get()) + 1;
            helper.runAfterDelay(waitTicks, () -> {
                try {
                    player.setItemInHand(InteractionHand.MAIN_HAND, replayCard);
                    boolean replayed = TarotPlayHandler.tryPlay(helper.getLevel(), player,
                            player.getMainHandItem(), InteractionHand.MAIN_HAND);
                    helper.assertTrue(replayed, "cancelAll 退牌且 GCD 过期后，该牌单卡冷却必须已清除并允许再次打出");
                    helper.succeed();
                } finally {
                    TarotRuntime.castManager().cancel(player);
                    server.getPlayerList().remove(player);
                }
            });
            ok = true;
        } finally {
            if (!ok) {
                TarotRuntime.castManager().cancel(player);
                server.getPlayerList().remove(player);
            }
        }
    }

    /** client-runtime-crash-02: 越界 Quality NBT 不得通过 hasReadableCardIdentity 守卫（服务端测试零加载 TarotClientSetup）。 */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void hasReadableCardIdentityRejectsOutOfRangeQualityWithoutThrowing(GameTestHelper helper) {
        ItemStack valid = TarotCardItem.create(TarotRegistry.TAROT_CARD.get(), 0, TarotQuality.R, true,
                UUID.randomUUID());
        helper.assertTrue(TarotCardItem.hasReadableCardIdentity(valid),
                "合法塔罗牌 hasReadableCardIdentity 必须返回 true");

        ItemStack quality99 = new ItemStack(TarotRegistry.TAROT_CARD.get());
        quality99.getOrCreateTag().putInt("CardId", 0);
        quality99.getOrCreateTag().putInt("Quality", 99);
        helper.assertFalse(TarotCardItem.hasReadableCardIdentity(quality99),
                "越界 Quality:99 必须返回 false 而非抛出异常");

        ItemStack qualityNeg = new ItemStack(TarotRegistry.TAROT_CARD.get());
        qualityNeg.getOrCreateTag().putInt("CardId", 0);
        qualityNeg.getOrCreateTag().putInt("Quality", -1);
        helper.assertFalse(TarotCardItem.hasReadableCardIdentity(qualityNeg),
                "越界 Quality:-1 必须返回 false 而非抛出异常");

        ItemStack empty = new ItemStack(TarotRegistry.TAROT_CARD.get());
        helper.assertFalse(TarotCardItem.hasReadableCardIdentity(empty),
                "无 NBT 空白塔罗牌必须返回 false");
        helper.succeed();
    }
}
