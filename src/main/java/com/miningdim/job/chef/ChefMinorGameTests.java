package com.miningdim.job.chef;

import com.miningdim.core.MiningConstants;
import com.miningdim.testutil.MockGameTestPlayers;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;
import net.minecraftforge.items.ItemStackHandler;

import java.util.List;

/**
 * 厨师 Minor 修复回归测试 (launch/17-cook-minor)。
 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class ChefMinorGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "chef_minor";

    static {
        ChefConfig.ensureLoadedForTest();
    }

    private ChefMinorGameTests() {
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void fullHungerDoesNotRefillSaturationWhileBelowTwentyDoes(GameTestHelper helper) {
        ChefHungerHandler hunger = new ChefHungerHandler();

        ServerPlayer sated = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        ChefWindowEffectState.stamp(sated, ChefEffectType.SATIATION, ChefQuality.RADIANT,
                ChefConfig.satiationSeconds(ChefQuality.RADIANT));
        sated.getFoodData().setFoodLevel(20);
        sated.getFoodData().setSaturation(0.0F);
        sated.addEffect(new MobEffectInstance(MobEffects.HUNGER, 200, 0));
        sated.tickCount = 40;
        hunger.onPlayerTick(new TickEvent.PlayerTickEvent(TickEvent.Phase.END, sated));
        helper.assertTrue(sated.getFoodData().getSaturationLevel() == 0.0F,
                "饱食满 20 时饱腹不得回补饱和 (防触发原版快速回血), 实得 "
                        + sated.getFoodData().getSaturationLevel());
        helper.assertFalse(sated.hasEffect(MobEffects.HUNGER),
                "饱食满 20 时饱腹仍应清除原版饥饿 debuff");

        sated.getFoodData().setFoodLevel(19);
        sated.tickCount = 80;
        hunger.onPlayerTick(new TickEvent.PlayerTickEvent(TickEvent.Phase.END, sated));
        helper.assertTrue(Math.abs(sated.getFoodData().getSaturationLevel() - 1.0F) < 0.001F,
                "饱食降至 19 后饱腹应恢复每周期回补 1.0 饱和, 实得 "
                        + sated.getFoodData().getSaturationLevel());

        ServerPlayer enduring = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        ChefWindowEffectState.stamp(enduring, ChefEffectType.ENDURANCE, ChefQuality.RADIANT,
                ChefConfig.enduranceSeconds(ChefQuality.RADIANT));
        enduring.getFoodData().setFoodLevel(20);
        enduring.getFoodData().setSaturation(0.0F);
        enduring.tickCount = 40;
        hunger.onPlayerTick(new TickEvent.PlayerTickEvent(TickEvent.Phase.END, enduring));
        helper.assertTrue(enduring.getFoodData().getSaturationLevel() == 0.0F,
                "饱食满 20 时耐饥不得回补饱和, 实得 " + enduring.getFoodData().getSaturationLevel());

        enduring.getFoodData().setFoodLevel(19);
        enduring.tickCount = 80;
        hunger.onPlayerTick(new TickEvent.PlayerTickEvent(TickEvent.Phase.END, enduring));
        helper.assertTrue(Math.abs(enduring.getFoodData().getSaturationLevel() - 0.9F) < 0.001F,
                "饱食降至 19 后闪耀耐饥应回补 0.9 饱和, 实得 "
                        + enduring.getFoodData().getSaturationLevel());

        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void seasoningConsumptionReturnsCraftingRemainderToSlotInventoryOrGround(GameTestHelper helper) {
        ItemStackHandler slots = new ItemStackHandler(SeasoningMenu.CONTAINER_SLOTS);
        ServerPlayer operator = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);

        // (a) 单瓶蜂蜜扣完槽空 -> 空玻璃瓶直接放回调料槽；紧接再做一道不得误扣空瓶。
        slots.setStackInSlot(SeasoningMenu.SLOT_SEASONING, new ItemStack(Items.HONEY_BOTTLE, 1));
        SeasoningTableBlockEntity.consumeSeasoningWithRemainder(slots, operator);
        ItemStack returnedInSlot = slots.getStackInSlot(SeasoningMenu.SLOT_SEASONING);
        helper.assertTrue(returnedInSlot.is(Items.GLASS_BOTTLE) && returnedInSlot.getCount() == 1,
                "单瓶蜂蜜扣完后调料槽应返还 1 个玻璃瓶, 实得 " + returnedInSlot);

        SeasoningTableBlockEntity.consumeSeasoningWithRemainder(slots, operator);
        ItemStack afterSecondCook = slots.getStackInSlot(SeasoningMenu.SLOT_SEASONING);
        helper.assertTrue(afterSecondCook.is(Items.GLASS_BOTTLE) && afterSecondCook.getCount() == 1,
                "留在调料槽里的空玻璃瓶不属于调料, 下次做菜不得被误消耗, 实得 " + afterSecondCook);

        // (b) 2 瓶蜂蜜 -> 槽内余 1 瓶蜂蜜, 空玻璃瓶入操作者背包。
        slots.setStackInSlot(SeasoningMenu.SLOT_SEASONING, new ItemStack(Items.HONEY_BOTTLE, 2));
        SeasoningTableBlockEntity.consumeSeasoningWithRemainder(slots, operator);
        ItemStack remainingHoney = slots.getStackInSlot(SeasoningMenu.SLOT_SEASONING);
        helper.assertTrue(remainingHoney.is(Items.HONEY_BOTTLE) && remainingHoney.getCount() == 1,
                "2 瓶蜂蜜消耗 1 瓶后槽内应余 1 瓶蜂蜜, 实得 " + remainingHoney);
        int bottlesInInv = operator.getInventory().countItem(Items.GLASS_BOTTLE);
        helper.assertTrue(bottlesInInv == 1,
                "调料槽仍有剩余蜂蜜时, 空玻璃瓶应进操作者背包, 实得 " + bottlesInInv);

        // (c) 2 瓶蜂蜜且背包全满 -> 空玻璃瓶掉落在操作者脚下不丢失。
        ServerPlayer fullPlayer = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        Vec3 origin = helper.absoluteVec(new Vec3(0.5D, 1.0D, 0.5D));
        fullPlayer.setPos(origin.x, origin.y, origin.z);
        for (int i = 0; i < fullPlayer.getInventory().items.size(); i++) {
            fullPlayer.getInventory().items.set(i, new ItemStack(Items.COBBLESTONE, 64));
        }
        AABB box = new AABB(origin, origin).inflate(4.0D);
        List<ItemEntity> dropped = List.of();
        try {
            slots.setStackInSlot(SeasoningMenu.SLOT_SEASONING, new ItemStack(Items.HONEY_BOTTLE, 2));
            SeasoningTableBlockEntity.consumeSeasoningWithRemainder(slots, fullPlayer);
            dropped = helper.getLevel().getEntitiesOfClass(ItemEntity.class, box,
                    e -> e.getItem().is(Items.GLASS_BOTTLE));
            int droppedCount = dropped.stream().mapToInt(e -> e.getItem().getCount()).sum();
            helper.assertTrue(droppedCount == 1,
                    "背包全满时应向地面掉落 1 个空玻璃瓶, 实得 " + droppedCount);
        } finally {
            for (ItemEntity entity : dropped) {
                entity.discard();
            }
        }

        // (d) 无容器调料 (糖) -> 正常清空, 不凭空产出容器。
        slots.setStackInSlot(SeasoningMenu.SLOT_SEASONING, new ItemStack(Items.SUGAR, 1));
        SeasoningTableBlockEntity.consumeSeasoningWithRemainder(slots, operator);
        helper.assertTrue(slots.getStackInSlot(SeasoningMenu.SLOT_SEASONING).isEmpty(),
                "无容器调料糖消耗后调料槽应为空");

        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void negativeMagnitudeEffectInNbtIsSkippedWithoutThrowing(GameTestHelper helper) {
        ItemStack badOnly = new ItemStack(Items.BREAD);
        ChefQualityNbt.stamp(badOnly, ChefQuality.MEDIUM, List.of());
        CompoundTag negEntry = new CompoundTag();
        negEntry.putString("type", ChefEffectType.ENDURANCE.id());
        negEntry.putInt("mag", -1);
        ListTag badList = badOnly.getOrCreateTag().getCompound(ChefQualityNbt.ROOT_TAG)
                .getList("effects", Tag.TAG_COMPOUND);
        badList.add(negEntry.copy());
        badOnly.getOrCreateTag().getCompound(ChefQualityNbt.ROOT_TAG).put("effects", badList);

        List<ChefEffectInstance> badResult = ChefQualityNbt.readEffects(badOnly);
        helper.assertTrue(badResult.isEmpty(),
                "仅含负数 mag=-1 条目的菜品 readEffects 应返回空列表且不抛异常, 实得 " + badResult);
        helper.assertTrue(ChefEffectInstance.fromNbt(negEntry) == null,
                "直接调用 fromNbt 遇到负数 mag 应返回 null");

        ItemStack mixed = new ItemStack(Items.BREAD);
        ChefQualityNbt.stamp(mixed, ChefQuality.HIGH,
                List.of(new ChefEffectInstance(ChefEffectType.SATIATION, 200)));
        CompoundTag negFive = new CompoundTag();
        negFive.putString("type", ChefEffectType.ENDURANCE.id());
        negFive.putInt("mag", -5);
        ListTag mixedList = mixed.getOrCreateTag().getCompound(ChefQualityNbt.ROOT_TAG)
                .getList("effects", Tag.TAG_COMPOUND);
        mixedList.add(negFive);
        mixed.getOrCreateTag().getCompound(ChefQualityNbt.ROOT_TAG).put("effects", mixedList);

        List<ChefEffectInstance> mixedResult = ChefQualityNbt.readEffects(mixed);
        helper.assertTrue(mixedResult.size() == 1
                        && mixedResult.get(0).type() == ChefEffectType.SATIATION
                        && mixedResult.get(0).magnitude() == 200,
                "坏条目应被跳过且保留同菜品合法效果, 实得 " + mixedResult);

        boolean threw = false;
        try {
            new ChefEffectInstance(ChefEffectType.ENDURANCE, -1);
        } catch (IllegalArgumentException expected) {
            threw = true;
        }
        helper.assertTrue(threw, "程序内直接构造负数 magnitude 的 ChefEffectInstance 仍应抛出 IllegalArgumentException");

        helper.succeed();
    }
}
