package com.miningdim.job.tarot;

import com.miningdim.core.MiningConstants;
import com.miningdim.job.tarot.pack.PackKind;
import com.miningdim.job.tarot.pack.TarotPackItem;
import com.mojang.authlib.GameProfile;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.common.util.FakePlayer;
import net.minecraftforge.common.util.FakePlayerFactory;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.util.UUID;

/** automation-create-bypass-08: 拒绝 FakePlayer 冒用同 UUID 打塔罗牌或拆塔罗卡包。 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class TarotFakePlayerMinorGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "tarot_minor";

    private TarotFakePlayerMinorGameTests() {
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void fakePlayerWithOwnerUuidCannotPlayCardOrOpenPack(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        UUID ownerId = UUID.randomUUID();
        FakePlayer fake = FakePlayerFactory.get(level, new GameProfile(ownerId, "fake_tarot_owner"));

        ItemStack card = TarotCardItem.create(TarotRegistry.TAROT_CARD.get(), 0, TarotQuality.R, true, ownerId);
        fake.setItemInHand(InteractionHand.MAIN_HAND, card);
        boolean played = TarotPlayHandler.tryPlay(level, fake, fake.getMainHandItem(), InteractionHand.MAIN_HAND);
        helper.assertFalse(played, "同 UUID 的 FakePlayer 调 TarotPlayHandler#tryPlay 必须返回 false");
        helper.assertTrue(fake.getMainHandItem().getCount() == 1, "被拒后手中塔罗牌数量不得减少");
        helper.assertFalse(TarotRuntime.castManager().isCasting(ownerId), "被拒后 castManager 不得挂起施放");

        ItemStack pack = TarotPackItem.create(PackKind.SHINY, ownerId);
        fake.setItemInHand(InteractionHand.MAIN_HAND, pack);
        InteractionResultHolder<ItemStack> packResult = pack.getItem().use(level, fake, InteractionHand.MAIN_HAND);
        helper.assertTrue(packResult.getResult() == InteractionResult.PASS,
                "FakePlayer 调 TarotPackItem#use 必须返回 PASS, got " + packResult.getResult());
        helper.assertTrue(fake.getMainHandItem().getCount() == 1, "FakePlayer 使用卡包后数量不得减少");
        helper.assertTrue(fake.containerMenu == fake.inventoryMenu, "FakePlayer 使用闪耀包不得打开选牌 GUI");

        ItemStack commonPack = TarotPackItem.create(PackKind.COMMON, ownerId);
        fake.setItemInHand(InteractionHand.MAIN_HAND, commonPack);
        InteractionResultHolder<ItemStack> commonResult = commonPack.getItem().use(level, fake, InteractionHand.MAIN_HAND);
        helper.assertTrue(commonResult.getResult() == InteractionResult.PASS
                        && fake.getMainHandItem().getCount() == 1,
                "FakePlayer 使用普通卡包必须返回 PASS 且不消耗");

        fake.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
        helper.succeed();
    }
}
