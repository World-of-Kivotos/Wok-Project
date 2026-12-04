package com.miningdim.stacking;

import com.miningdim.core.MiningConstants;
import com.miningdim.testutil.EntityBaseline;
import com.miningdim.testutil.MockGameTestPlayers;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.animal.Cow;
import net.minecraft.world.entity.animal.Pig;
import net.minecraft.world.entity.animal.Sheep;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.phys.AABB;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.entity.living.LivingDeathEvent;
import net.minecraftforge.event.entity.player.PlayerInteractEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.util.ArrayList;
import java.util.List;

/**
 * 实体堆叠 拆分 / 拴绳 / 剪毛恢复 GameTest (F066 拆分与拴绳语义; F095 剪毛按 N 个体结算; FR-1.1 已剪态等价键)。
 *
 * 范式与 {@link StackingGameTests} 完全一致 (类上 {@code @GameTestHolder} + {@code @PrefixGameTestTemplate(false)},
 * 每方法首行 {@link StackingConfig#ensureLoadedForTest}, template = "empty", batch = "stacking"), 避免 Forge 按
 * structure namespace 过滤导致的假绿陷阱。
 *
 * 本文件只驱动 {@link StackSplit} / {@link StackPassive} 的纯逻辑与直接方法调用 (不依赖 tick 调度或
 * {@code PlayerInteractEvent} 事件总线), 与 {@link StackingGameTests} 分工互不重叠, 断言均落到具体堆叠数 /
 * 实体存活 delta / 布尔状态 / 恢复账推进次数, 无一为 {@code assertTrue(x != null)} 一类永真弱校验。
 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class StackingInteractionGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "stacking";

    /** 统计某维度内某 EntityType 的存活实体数 (delta 计数用, 抄 {@link StackingGameTests#countAlive})。 */
    private static <E extends Entity> int countAlive(
            GameTestHelper helper, EntityType<E> type, BlockPos around, double radius) {
        return helper.getEntities(type, around, radius).size();
    }

    /** 统计半径内某物品的落地总数 (跨多个 ItemEntity 求和), 供掉落断言用。 */
    private static int countItemsOfType(GameTestHelper helper, net.minecraft.world.item.Item item, BlockPos around) {
        int total = 0;
        for (ItemEntity itemEntity : helper.getEntities(EntityType.ITEM, around, 6.0)) {
            if (itemEntity.getItem().is(item)) {
                total += itemEntity.getItem().getCount();
            }
        }
        return total;
    }

    // ============================================================
    // F066 / FR-5.1: 拆分从堆叠数 N>1 剥离 1 个独立个体, 源堆叠 -1 且标签刷新, 附近实体数 +1
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void f066SplitOnePeelsSingleIndividual(GameTestHelper helper) {
        StackingConfig.ensureLoadedForTest();
        ServerLevel level = helper.getLevel();
        BlockPos origin = new BlockPos(1, 2, 1);

        Cow cow = helper.spawn(EntityType.COW, origin);
        StackData.setStackSize(cow, 8);
        int cowsBefore = countAlive(helper, EntityType.COW, origin, 8.0);

        Animal newCow = StackSplit.splitOne(level, cow);

        // (a) 返回的新牛 isAlive 且 StackSize == 1。删 setStackSize(single,1) 或让新个体不落地则必挂。
        helper.assertTrue(newCow.isAlive(), "split-off individual is alive");
        helper.assertTrue(StackData.getStackSize(newCow) == 1,
                "split-off individual stack size is 1, got " + StackData.getStackSize(newCow));

        // (b) 源牛 StackSize == 7。删 incr(source, -1) 则源仍是 8, 必挂。
        helper.assertTrue(StackData.getStackSize(cow) == 7,
                "source stack decremented to 7, got " + StackData.getStackSize(cow));

        // (c) 源牛显示名含 "x7"。删 applyLabel(source) 则名仍是旧的 "x8", 必挂。
        helper.assertTrue(cow.getCustomName() != null && cow.getCustomName().getString().contains("x7"),
                "source label refreshed to x7, got "
                        + (cow.getCustomName() == null ? "<null>" : cow.getCustomName().getString()));

        // (d) 附近牛实体数恰好 +1 (delta 计数, 免疫相邻测试区漂移)。
        int cowsAfter = countAlive(helper, EntityType.COW, origin, 8.0);
        helper.assertTrue(cowsAfter - cowsBefore == 1,
                "exactly one new cow entity appears near origin, delta = " + (cowsAfter - cowsBefore));
        helper.succeed();
    }

    // ============================================================
    // F066: 拆出的个体带拆分保护期, 不被下一轮扫描立刻吸回; 保护期清零后恢复正常合并语义
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void f066SplitGraceBlocksImmediateReabsorption(GameTestHelper helper) {
        StackingConfig.ensureLoadedForTest();
        ServerLevel level = helper.getLevel();
        BlockPos origin = new BlockPos(1, 2, 1);

        Cow cow = helper.spawn(EntityType.COW, origin);
        StackData.setStackSize(cow, 8);
        Animal newCow = StackSplit.splitOne(level, cow);

        // 保护期内: mergeCandidates 必不吸收刚拆出的个体。删 getNoMergeUntil 保护期判定则必挂 (discarded 变 1)。
        int discardedDuringGrace = StackMerge.mergeCandidates(List.of(cow, newCow));
        helper.assertTrue(discardedDuringGrace == 0,
                "grace period blocks the immediate re-merge pass, discarded = " + discardedDuringGrace);
        helper.assertTrue(newCow.isAlive(), "split-off individual survives the merge pass during its grace period");
        helper.assertTrue(StackData.getStackSize(newCow) == 1,
                "split-off individual stays at stack size 1 during its grace period");

        // 保护期清零后: 恢复正常合并语义 (证明不是 "永久不可合并" 蒙混过关)。
        StackData.setNoMergeUntil(newCow, 0);
        int discardedAfterGrace = StackMerge.mergeCandidates(List.of(cow, newCow));
        helper.assertTrue(discardedAfterGrace == 1,
                "after the grace period elapses, normal merge semantics resume, discarded = " + discardedAfterGrace);
        helper.succeed();
    }

    // ============================================================
    // FR-5.1: 拆分保真 —— 羊的色/已剪态与年龄段全部被复制到新个体
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void fr51SplitPreservesVariantAndAgeState(GameTestHelper helper) {
        StackingConfig.ensureLoadedForTest();
        ServerLevel level = helper.getLevel();
        BlockPos origin = new BlockPos(1, 2, 1);

        Sheep sheep = helper.spawn(EntityType.SHEEP, origin);
        sheep.setColor(DyeColor.RED);
        sheep.setSheared(true);
        StackData.setStackSize(sheep, 5);

        Animal splitAnimal = StackSplit.splitOne(level, sheep);
        helper.assertTrue(splitAnimal instanceof Sheep, "split-off individual from a sheep stack is a Sheep");
        Sheep splitSheep = (Sheep) splitAnimal;

        // 删羊状态拷贝 (out.setColor/out.setSheared) -> 变白羊/带毛羊, 必挂。
        helper.assertTrue(splitSheep.getColor() == DyeColor.RED,
                "split-off sheep keeps wool color RED, got " + splitSheep.getColor());
        helper.assertTrue(splitSheep.isSheared(), "split-off sheep keeps sheared=true");
        helper.assertTrue(!splitSheep.isBaby(), "split-off sheep from an adult source is not a baby");

        Cow babyParent = helper.spawn(EntityType.COW, origin);
        babyParent.setBaby(true);
        StackData.setStackSize(babyParent, 4);
        Animal splitBaby = StackSplit.splitOne(level, babyParent);

        // 删 single.setAge(source.getAge()) -> 幼崽拆出后变成年, 必挂。
        helper.assertTrue(splitBaby.isBaby(), "split-off individual from a baby source is also a baby");
        helper.succeed();
    }

    // ============================================================
    // F066 / FR-5.2: 拴绳两种语义 —— SPLIT_ONE 拆出并单独拴住 1 只; WHOLE_STACK 放行原版整堆语义
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void fr52LeashModeSplitOneVsWholeStack(GameTestHelper helper) {
        StackingConfig.ensureLoadedForTest();
        ServerLevel level = helper.getLevel();
        BlockPos origin = new BlockPos(1, 2, 1);
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);

        StackingConfig.LeashMode prevMode = StackingConfig.LEASH_MODE.get();

        // ---- SPLIT_ONE: handleLead 接管, 拆出 1 只并拴住它, 源堆叠 -1 ----
        StackingConfig.LEASH_MODE.set(StackingConfig.LeashMode.SPLIT_ONE);
        try {
            Cow cow = helper.spawn(EntityType.COW, origin);
            StackData.setStackSize(cow, 6);
            List<Cow> cowsBefore = helper.getEntities(EntityType.COW, origin, 8.0);

            boolean handled = StackSplit.handleLead(level, player, cow);
            helper.assertTrue(handled, "SPLIT_ONE leash mode: handleLead reports it took over the interaction");
            helper.assertTrue(StackData.getStackSize(cow) == 5,
                    "source stack decremented to 5 after SPLIT_ONE lead, got " + StackData.getStackSize(cow));

            // 附近牛数恰好 +1, 用前后 delta/排除法定位新拆出的那只 (handleLead 只返回 boolean, 不返回实体)。
            List<Cow> cowsAfter = helper.getEntities(EntityType.COW, origin, 8.0);
            helper.assertTrue(cowsAfter.size() - cowsBefore.size() == 1,
                    "SPLIT_ONE lead spawns exactly one new cow, delta = " + (cowsAfter.size() - cowsBefore.size()));
            List<Cow> newCows = cowsAfter.stream().filter(c -> !cowsBefore.contains(c)).toList();
            helper.assertTrue(newCows.size() == 1,
                    "exactly one NEW cow identified via before/after exclusion, got " + newCows.size());
            Cow leashed = newCows.get(0);

            helper.assertTrue(leashed.isLeashed(), "split-off individual is leashed");
            helper.assertTrue(leashed.getLeashHolder() == player,
                    "split-off individual's leash holder is the interacting player");
            // 拴住的个体退出合并候选 (StackMerge.canMerge 的 isLeashed 闸), 否则会被吸回堆叠; 但它仍是合法堆叠
            // 个体 (findings 1/3/5 回归修复: isLeashed 不得混进 canStack, 否则死亡/被动产出/拆分结算会被误判为
            // "不再是堆叠成员")。
            helper.assertTrue(!StackMerge.canMerge(leashed),
                    "leashed split-off individual is excluded from further merge candidacy");
            helper.assertTrue(StackMerge.canStack(leashed),
                    "leashed individual remains a legitimate stack member for settlement purposes (canStack)");
        } finally {
            StackingConfig.LEASH_MODE.set(prevMode);
        }

        // ---- WHOLE_STACK: handleLead 不接管, 放行原版整堆拴绳, 源堆叠不变, 不产生新实体 ----
        StackingConfig.LEASH_MODE.set(StackingConfig.LeashMode.WHOLE_STACK);
        try {
            Cow cow2 = helper.spawn(EntityType.COW, origin);
            StackData.setStackSize(cow2, 6);
            int cowsBefore2 = countAlive(helper, EntityType.COW, origin, 8.0);

            boolean handled2 = StackSplit.handleLead(level, player, cow2);
            helper.assertFalse(handled2,
                    "WHOLE_STACK leash mode: handleLead defers to vanilla whole-stack leashing");
            helper.assertTrue(StackData.getStackSize(cow2) == 6,
                    "WHOLE_STACK mode leaves source stack size unchanged at 6, got " + StackData.getStackSize(cow2));

            int cowsAfter2 = countAlive(helper, EntityType.COW, origin, 8.0);
            helper.assertTrue(cowsAfter2 - cowsBefore2 == 0,
                    "WHOLE_STACK mode spawns no new cow entity, delta = " + (cowsAfter2 - cowsBefore2));
        } finally {
            StackingConfig.LEASH_MODE.set(prevMode);
        }
        helper.succeed();
    }

    // ============================================================
    // F095: 剪毛恢复按 N 个体结算 —— 需要恰好 N 次独立吃草整堆才重新可剪, 非固定 tick 冷却/一次回满
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void f095ShearRegrowSettlesPerIndividual(GameTestHelper helper) {
        StackingConfig.ensureLoadedForTest();
        BlockPos origin = new BlockPos(2, 2, 2);

        Sheep sheep = helper.spawn(EntityType.SHEEP, origin);
        sheep.setColor(DyeColor.WHITE);
        sheep.setSheared(false);
        StackData.setStackSize(sheep, 16);

        helper.assertTrue(sheep.readyForShearing(), "unsheared adult stack is ready for shearing before marking");

        StackPassive.markStackSheared(sheep, 16);
        helper.assertTrue(sheep.isSheared(), "stack marked sheared after markStackSheared(sheep, 16)");
        helper.assertTrue(!sheep.readyForShearing(), "sheared stack is not ready for re-shearing right after marking");

        // 第 1 次模拟吃草: regrowTick 消耗 1 笔恢复账, 但整堆 (16 只里的 15 只仍待长毛) 仍不可剪。
        // 删 F095 修复 (即恢复成只有一句 setSheared(true)) -> 一次吃草即整堆可剪, 本断言必挂。
        sheep.setSheared(false);
        boolean firstConsumed = StackPassive.regrowTick(sheep);
        helper.assertTrue(firstConsumed, "1st simulated grass-eating consumes one regrow ledger entry, returns true");
        helper.assertTrue(sheep.isSheared(), "after 1/16 regrowth ticks, the 16-strong stack is still shown sheared");
        helper.assertTrue(!sheep.readyForShearing(), "after 1/16 regrowth ticks, stack is not yet ready for shearing");

        // 第 2..15 次模拟吃草 (共 14 次), 每次仍不可剪。
        for (int i = 2; i <= 15; i++) {
            sheep.setSheared(false);
            boolean consumed = StackPassive.regrowTick(sheep);
            helper.assertTrue(consumed, "grass-eating #" + i + " consumes a regrow ledger entry, returns true");
            helper.assertTrue(!sheep.readyForShearing(), "after " + i + "/16 regrowth ticks, still not shearable");
        }

        // 第 16 次: 恰好走完整个恢复账, 整堆恢复可剪 (不多不少 16 次)。
        sheep.setSheared(false);
        boolean lastConsumed = StackPassive.regrowTick(sheep);
        helper.assertTrue(lastConsumed, "16th grass-eating consumes the final regrow ledger entry, returns true");
        helper.assertTrue(!sheep.isSheared(), "after exactly 16/16 regrowth ticks, sheared flips back to false");
        helper.assertTrue(sheep.readyForShearing(), "after exactly 16/16 regrowth ticks, stack is shearable again");

        // 兜底补记分支: 发射器/其它 mod 剪毛不经 markStackSheared, regrowTick 首次调用须按当前 stackSize=8 补记
        // 恢复账, 不留 "一次吃草回满" 的捷径。删补记分支 -> 单次吃草即整堆恢复, 必挂。
        Sheep externallySheared = helper.spawn(EntityType.SHEEP, origin.offset(3, 0, 0));
        externallySheared.setColor(DyeColor.WHITE);
        externallySheared.setSheared(true);
        StackData.setStackSize(externallySheared, 8);

        StackPassive.regrowTick(externallySheared); // 首次调用: 补记 8 笔恢复账, 不消耗、不清 sheared。
        externallySheared.setSheared(false);
        boolean fallbackConsumed = StackPassive.regrowTick(externallySheared);
        helper.assertTrue(fallbackConsumed, "fallback ledger consumes one entry after backfilling, returns true");
        helper.assertTrue(externallySheared.isSheared(),
                "after only 1/8 regrowth ticks the backfilled 8-strong stack is put back to sheared=true");
        helper.succeed();
    }

    // ============================================================
    // FR-1.1: 已剪态是等价键的一个维度 —— 已剪羊与带毛羊分堆, 各自堆叠数守恒
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void fr11ShearedStateIsPartOfMatchKey(GameTestHelper helper) {
        StackingConfig.ensureLoadedForTest();
        BlockPos origin = new BlockPos(1, 2, 1);

        List<Sheep> all = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            Sheep s = helper.spawn(EntityType.SHEEP, origin);
            s.setColor(DyeColor.WHITE);
            s.setSheared(true);
            all.add(s);
        }
        for (int i = 0; i < 2; i++) {
            Sheep s = helper.spawn(EntityType.SHEEP, origin);
            s.setColor(DyeColor.WHITE);
            s.setSheared(false);
            all.add(s);
        }

        StackMerge.mergeCandidates(new ArrayList<>(all));

        // 删 StackMatchKey.variantSignature 的 sheared 维度 -> 5 只并成 1 只, 必挂。
        List<Sheep> survivors = all.stream().filter(Entity::isAlive).toList();
        helper.assertTrue(survivors.size() == 2,
                "sheared-state isolation: two stacks remain (sheared + woolly), got " + survivors.size());

        int shearedStack = survivors.stream().filter(Sheep::isSheared).mapToInt(StackData::getStackSize).sum();
        int woollyStack = survivors.stream().filter(s -> !s.isSheared()).mapToInt(StackData::getStackSize).sum();
        helper.assertTrue(shearedStack == 3, "sheared stack size 3, got " + shearedStack);
        helper.assertTrue(woollyStack == 2, "woolly stack size 2, got " + woollyStack);
        helper.succeed();
    }

    // ============================================================
    // findings 1/3/5 (三独立复核者共同指出的回归) + C-05: 被拴住的堆叠死亡时仍必须走满 FR-2 倍增结算 —— isLeashed
    // 只应挡合并候选 (canMerge), 绝不能挡结算准入; 且结算准入必须是不含存活闸的 canSettleOnDeath, 否则真实致死
    // (生命已归零) 会把整堆战利品静默丢弃
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void leashedStackStillSettlesDeathDropsOnKill(GameTestHelper helper) {
        StackingConfig.ensureLoadedForTest();
        ServerLevel level = helper.getLevel();
        BlockPos origin = new BlockPos(1, 2, 1);
        ServerPlayer killer = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);

        StackingConfig.DeathMode prevMode = StackingConfig.DROPS_DEATH_MODE.get();
        StackingConfig.DROPS_DEATH_MODE.set(StackingConfig.DeathMode.INSTANT_ALL);
        // 死亡事件抵达时的现场快照 (探针里不能调 helper.assert*: GameTest 断言异常会从事件总线里冒出去, 现场
        // 读数改由数组带回, 断言留到 hurt() 返回之后)。
        boolean[] deathFired = {false};
        boolean[] aliveAtDeath = {true};
        boolean[] canStackAtDeath = {true};
        boolean[] canSettleAtDeath = {false};
        Object deathProbe = null;
        try {
            Cow cow = helper.spawn(EntityType.COW, origin);
            StackData.setStackSize(cow, 5);
            StackMerge.applyLabel(cow);

            // 模拟 interaction.leashMode=WHOLE_STACK 下原版把整堆拴住 (StackSplit.handleLead 对该模式 return
            // false, 放行原版 Mob.mobInteract 执行的正是 setLeashedTo 这一步)。
            cow.setLeashedTo(killer, true);
            helper.assertTrue(cow.isLeashed(), "cow is leashed, simulating a WHOLE_STACK lead interaction");

            // 活体侧判据: canStack (被动产出/拆分侧) 对被拴住的堆叠仍为 true; 只有 canMerge (合并候选判据) 才因
            // isLeashed 排除。
            helper.assertTrue(StackMerge.canStack(cow),
                    "leashed 5-strong stack remains a legitimate stack member while alive (canStack)");
            helper.assertTrue(!StackMerge.canMerge(cow),
                    "leashed stack is excluded from merge candidacy (canMerge)");

            deathProbe = new Object() {
                @SubscribeEvent(priority = EventPriority.HIGHEST)
                public void onDeathProbe(LivingDeathEvent event) {
                    if (event.getEntity() != cow) {
                        return;
                    }
                    deathFired[0] = true;
                    aliveAtDeath[0] = cow.isAlive();
                    canStackAtDeath[0] = StackMerge.canStack(cow);
                    canSettleAtDeath[0] = StackMerge.canSettleOnDeath(cow);
                }
            };
            MinecraftForge.EVENT_BUS.register(deathProbe);

            int beefBefore = countItemsOfType(helper, Items.BEEF, origin);

            // 真实致死路径 (C-05 的判据): mock 玩家一击打空生命, 由原版 LivingEntity.hurt -> die() ->
            // ForgeHooks.onLivingDeath 派发事件。旧用例在满血牛上手工 new LivingDeathEvent, 恰好绕过了 "事件
            // 抵达时生命已归零" 这一唯一会触发缺陷的前置条件, 是与缺陷同源的假绿。
            cow.invulnerableTime = 0;
            cow.hurt(level.damageSources().playerAttack(killer), 1000.0F);

            int beefAfter = countItemsOfType(helper, Items.BEEF, origin);

            helper.assertTrue(deathFired[0], "the mock player's lethal hit fires a real vanilla LivingDeathEvent");
            // C-05 的现场取证: 事件抵达时 isAlive 恒 false, 故含存活闸的 canStack 恒拒绝, 只有 canSettleOnDeath 放行。
            helper.assertFalse(aliveAtDeath[0],
                    "health is already zero when LivingDeathEvent arrives (vanilla drains HP before calling die)");
            helper.assertFalse(canStackAtDeath[0],
                    "canStack (alive-gated) rejects the stack at death time; wiring it into StackDeath is exactly C-05");
            helper.assertTrue(canSettleAtDeath[0],
                    "canSettleOnDeath still admits the stack at death time (same exclusions, no alive gate)");

            // 5 只堆叠 = 原版那 1 份 + 本 handler 补的 4 份, 共 5 次独立 roll, 每次生牛肉 1~3 -> 总数必落 [5,15]。
            // 退回 canStack 作准入则只剩原版 1 份 (<=3), 下界 5 立刻挂。
            int beefDelta = beefAfter - beefBefore;
            helper.assertTrue(beefDelta >= 5 && beefDelta <= 15,
                    "leashed 5-strong stack settles all 5 individuals on a real kill: beef delta in [5,15], got "
                            + beefDelta);
        } finally {
            if (deathProbe != null) {
                MinecraftForge.EVENT_BUS.unregister(deathProbe);
            }
            StackingConfig.DROPS_DEATH_MODE.set(prevMode);
        }
        helper.succeed();
    }

    // ============================================================
    // C-05 配套: ONE_PER_KILL 的 setCanceled(true) 修复后才真正执行 —— 必须只剥离 1 只并让堆叠存活, 且不得把
    // 下游常规优先级监听器 (任务系统的击杀投递就在这一档) 的这一次击杀吞掉或重复投递
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void onePerKillPeelsOneAndKeepsDownstreamKillDelivery(GameTestHelper helper) {
        StackingConfig.ensureLoadedForTest();
        ServerLevel level = helper.getLevel();
        BlockPos origin = new BlockPos(1, 2, 1);
        ServerPlayer killer = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);

        StackingConfig.DeathMode prevMode = StackingConfig.DROPS_DEATH_MODE.get();
        StackingConfig.DROPS_DEATH_MODE.set(StackingConfig.DeathMode.ONE_PER_KILL);
        int[] downstreamDeliveries = {0};
        Object questLikeProbe = null;
        try {
            Cow cow = helper.spawn(EntityType.COW, origin);
            StackData.setStackSize(cow, 3);
            StackMerge.applyLabel(cow);

            // 与 quest/QuestEventHooks.onLivingDeath 同一档的探针: 默认优先级 + 默认 receiveCanceled=false,
            // 且注册时机比它更晚 (MiningDim 装配里 StackingSystem 排在 QuestSystem 之前, 同优先级按注册先后
            // 派发), 故本探针收得到就意味着任务钩子也收得到。StackDeath 若留在默认优先级, 它会先取消事件,
            // 本计数恒为 0。
            questLikeProbe = new Object() {
                @SubscribeEvent
                public void onKillProbe(LivingDeathEvent event) {
                    if (event.getEntity() == cow) {
                        downstreamDeliveries[0]++;
                    }
                }
            };
            MinecraftForge.EVENT_BUS.register(questLikeProbe);

            int beefBefore = countItemsOfType(helper, Items.BEEF, origin);
            cow.invulnerableTime = 0;
            cow.hurt(level.damageSources().playerAttack(killer), 1000.0F);
            int beefAfter = countItemsOfType(helper, Items.BEEF, origin);

            // (a) 剥离语义: 堆叠实体存活 (原版移除被 setCanceled 撤销), 堆叠数 3 -> 2, 标签同步刷新。
            helper.assertTrue(cow.isAlive(), "ONE_PER_KILL keeps the surviving stack alive (vanilla removal undone)");
            helper.assertTrue(StackData.getStackSize(cow) == 2,
                    "one individual peeled off: stack size 3 -> 2, got " + StackData.getStackSize(cow));
            helper.assertTrue(cow.getCustomName() != null && cow.getCustomName().getString().contains("x2"),
                    "surviving stack label refreshed to x2, got "
                            + (cow.getCustomName() == null ? "<null>" : cow.getCustomName().getString()));

            // (b) 恰好结算 1 只的战利品 (取消事件后原版那份不再掉, 由本 handler 自行补上唯一一份)。
            int beefDelta = beefAfter - beefBefore;
            helper.assertTrue(beefDelta >= 1 && beefDelta <= 3,
                    "exactly one individual's loot is rolled on a peel kill: beef delta in [1,3], got " + beefDelta);

            // (c) 下游常规优先级监听器不丢不重: 恰一次。StackDeath 跑在 LOWEST 才能保证这一点。
            helper.assertTrue(downstreamDeliveries[0] == 1,
                    "a normal-priority, non-receiveCanceled listener (the quest kill hook tier) still gets this "
                            + "kill exactly once, got " + downstreamDeliveries[0]);
        } finally {
            if (questLikeProbe != null) {
                MinecraftForge.EVENT_BUS.unregister(questLikeProbe);
            }
            StackingConfig.DROPS_DEATH_MODE.set(prevMode);
        }
        helper.succeed();
    }

    // ============================================================
    // findings 2/4/6 (三独立复核者共同指出的回归): 两个已剪堆叠合并后, 恢复账 (REGROW_KEY) 必须按比例搬到幸存者
    // 身上求和, 不得随被并方 discard 一起丢弃 —— 否则堆叠越合越大, 免冷却二次剪毛的漏洞按合并次数复活
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void mergeCarriesShearRegrowLedgerAcrossMerge(GameTestHelper helper) {
        StackingConfig.ensureLoadedForTest();
        BlockPos origin = new BlockPos(1, 2, 1);

        // 两堆各 8 只白羊, 各自独立剪毛后开出各自的 8 笔恢复账, 再靠近合并 (牧场常见操作: 分摊剪毛再自然聚拢)。
        Sheep stackA = helper.spawn(EntityType.SHEEP, origin);
        stackA.setColor(DyeColor.WHITE);
        StackData.setStackSize(stackA, 8);
        StackPassive.markStackSheared(stackA, 8);

        Sheep stackB = helper.spawn(EntityType.SHEEP, origin);
        stackB.setColor(DyeColor.WHITE);
        StackData.setStackSize(stackB, 8);
        StackPassive.markStackSheared(stackB, 8);

        int discarded = StackMerge.mergeCandidates(List.of(stackA, stackB));
        helper.assertTrue(discarded == 1, "two 8-strong sheared stacks merge into one, discarded=" + discarded);

        Sheep survivor = List.of(stackA, stackB).stream().filter(Entity::isAlive).findFirst().orElseThrow();
        helper.assertTrue(StackData.getStackSize(survivor) == 16,
                "merged survivor stack size is 16, got " + StackData.getStackSize(survivor));

        // 核心断言: 恢复账必须是 16 笔, 不是被并方那 8 笔丢失后只剩的 8 笔。删 StackMerge -> mergeRegrowLedger
        // 的调用即退回旧漏洞: 第 9 次吃草时 readyForShearing() 会提前翻 true (16 只堆叠只需 8 次吃草整堆回满,
        // 免冷却按半价复活), 下面循环第 9 轮的断言必挂。
        for (int i = 1; i <= 15; i++) {
            survivor.setSheared(false);
            boolean consumed = StackPassive.regrowTick(survivor);
            helper.assertTrue(consumed, "grass-eating #" + i + " of 16 (merged stack) consumes a ledger entry");
            helper.assertTrue(!survivor.readyForShearing(),
                    "after " + i + "/16 regrowth ticks on the merged 16-strong stack, must NOT be shearable yet "
                            + "(shearable here means the absorbed party's regrow ledger was silently dropped)");
        }
        survivor.setSheared(false);
        boolean lastConsumed = StackPassive.regrowTick(survivor);
        helper.assertTrue(lastConsumed, "16th grass-eating consumes the final regrow ledger entry");
        helper.assertTrue(survivor.readyForShearing(), "after exactly 16/16 regrowth ticks, stack is shearable again");
        helper.succeed();
    }

    // ============================================================
    // findings 8: 玩家给拆分出的个体命名后仍必须被排除 —— 命名闸须靠 "CustomName 是否等于系统自打标签" 判定,
    // 不能靠 StackData.hasStackData (splitOne 会给拆出个体写 StackSize=1, 这是合法数据但与 "被系统命名" 无关)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void namedSplitOffIndividualStaysExcludedFromMerging(GameTestHelper helper) {
        StackingConfig.ensureLoadedForTest();
        ServerLevel level = helper.getLevel();
        BlockPos origin = new BlockPos(1, 2, 1);

        Cow cow = helper.spawn(EntityType.COW, origin);
        StackData.setStackSize(cow, 6);
        Animal split = StackSplit.splitOne(level, cow); // source 6 -> 5; split 带 StackSize=1 + 拆分保护期。
        split.setCustomName(net.minecraft.network.chat.Component.literal("Bessie"));

        // 保护期一过 (FR-5.1) 后命名闸必须仍然生效。删 StackMerge.isSelfAppliedLabel 或退回旧的
        // "!StackData.hasStackData" 判据都会让这里的 canStack 变 true, 必挂。
        StackData.setNoMergeUntil(split, 0);
        helper.assertTrue(!StackMerge.canStack(split),
                "named split-off individual is excluded from stacking despite carrying StackData (StackSize=1 "
                        + "from splitOne); a regression here means the naming gate is keyed off hasStackData "
                        + "instead of comparing the CustomName against the system's own applied label");

        Cow plain = helper.spawn(EntityType.COW, origin);
        StackData.setStackSize(plain, 3);
        int discarded = StackMerge.mergeCandidates(List.of(split, cow, plain));
        helper.assertTrue(discarded == 1,
                "only the two unnamed cow stacks merge (named individual stays out of the candidate pool "
                        + "entirely), discarded=" + discarded);
        helper.assertTrue(split.isAlive(), "named split-off individual survives the merge pass");
        helper.assertTrue(split.getCustomName() != null && "Bessie".equals(split.getCustomName().getString()),
                "named split-off individual keeps its player-given name, got "
                        + (split.getCustomName() == null ? "<null>" : split.getCustomName().getString()));
        helper.assertTrue(StackData.getStackSize(split) == 1,
                "named split-off individual's stack size is untouched at 1, got " + StackData.getStackSize(split));
        helper.succeed();
    }

    // ============================================================
    // findings 9: 带鞍猪不参与堆叠 —— discard() (合并对被并方的操作) 不像原版 die() 那样触发 dropEquipment,
    // 若不排除, 被并方的鞍会随 discard 直接从世界上消失
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void saddledPigExcludedFromStacking(GameTestHelper helper) {
        StackingConfig.ensureLoadedForTest();
        BlockPos origin = new BlockPos(1, 2, 1);

        Pig saddled = helper.spawn(EntityType.PIG, origin);
        saddled.equipSaddle(null);
        helper.assertTrue(saddled.isSaddled(), "pig carries a saddle before the merge attempt");
        helper.assertTrue(!StackMerge.canStack(saddled),
                "saddled pig is excluded from stacking (findings 9); a regression here would let it be merged "
                        + "and discard()-ed without ever dropping its saddle, since discard() does not run "
                        + "vanilla dropEquipment the way die() does");

        Pig plain = helper.spawn(EntityType.PIG, origin);
        int discarded = StackMerge.mergeCandidates(List.of(saddled, plain));
        helper.assertTrue(discarded == 0,
                "saddled pig never merges (zero discards; the lone plain pig has no other candidate to merge "
                        + "with), got discarded=" + discarded);
        helper.assertTrue(saddled.isAlive() && saddled.isSaddled(), "saddled pig survives with its saddle intact");
        helper.assertTrue(!StackData.hasStackData(saddled), "saddled pig never receives stack data");
        helper.succeed();
    }

    // ============================================================
    // job-farmer-stacking-04: 命名牌/猪鞍先拆出单体，结算准入不再被命名/上鞍锁死
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void nameTagOnCowStackSplitsAndNamesSingleWithoutLockingSource(GameTestHelper helper) {
        StackingConfig.ensureLoadedForTest();
        ServerLevel level = helper.getLevel();
        BlockPos rel = new BlockPos(1, 2, 1);
        BlockPos abs = helper.absolutePos(rel);
        AABB box = new AABB(abs).inflate(4.0);
        StackingConfig.DeathMode prevMode = StackingConfig.DROPS_DEATH_MODE.get();
        StackingConfig.DROPS_DEATH_MODE.set(StackingConfig.DeathMode.INSTANT_ALL);
        EntityBaseline<Cow> cowsBefore = EntityBaseline.capture(level, Cow.class, box);
        EntityBaseline<ItemEntity> dropsBefore = EntityBaseline.capture(level, ItemEntity.class, box);
        ServerPlayer player = MockGameTestPlayers.makeMockSurvivalServerPlayerWithChannel(helper);
        try {
            Cow source = helper.spawn(EntityType.COW, rel);
            StackData.setStackSize(source, 6);
            StackMerge.applyLabel(source);
            ItemStack tag = new ItemStack(Items.NAME_TAG, 2);
            tag.setHoverName(Component.literal("MooOne"));
            player.setItemInHand(InteractionHand.MAIN_HAND, tag);

            PlayerInteractEvent.EntityInteract interact =
                    new PlayerInteractEvent.EntityInteract(player, InteractionHand.MAIN_HAND, source);
            new StackSplit().onEntityInteract(interact);

            helper.assertTrue(interact.isCanceled(), "手持带自定义名命名牌右键堆叠牛必须取消原交互并拆出单体");
            helper.assertTrue(player.getMainHandItem().getCount() == 1, "生存模式应消耗 1 个命名牌");
            helper.assertTrue(StackData.getStackSize(source) == 5,
                    "源牛堆叠数应减为 5, 实得 " + StackData.getStackSize(source));
            helper.assertTrue(StackMerge.isSelfAppliedLabel(source),
                    "源牛名字必须保持系统 x5 标签, 实得 " + source.getCustomName());

            List<Cow> splitCows = cowsBefore.fresh(c -> c != source);
            helper.assertTrue(splitCows.size() == 1, "必须恰拆出 1 只独立牛, 实得 " + splitCows.size());
            Cow namedSingle = splitCows.get(0);
            helper.assertTrue(StackData.getStackSize(namedSingle) == 1
                            && namedSingle.getCustomName() != null
                            && "MooOne".equals(namedSingle.getCustomName().getString())
                            && namedSingle.isPersistenceRequired()
                            && !StackMerge.canStack(namedSingle),
                    "拆出个体必须 StackSize=1、持名 MooOne、持久化且不可再合并");

            source.hurt(level.damageSources().playerAttack(player), 1_000.0F);
            int beef = dropsBefore.fresh(e -> e.getItem().is(Items.BEEF))
                    .stream().mapToInt(e -> e.getItem().getCount()).sum();
            helper.assertTrue(beef >= 5,
                    "击杀源堆 x5 (原版 1 + 额外 4 次独立 roll, 每只 1..3 生牛肉) 应至少掉 5 份, 实得 " + beef);
        } finally {
            StackingConfig.DROPS_DEATH_MODE.set(prevMode);
            dropsBefore.discardFresh();
            cowsBefore.discardFresh();
            MockGameTestPlayers.logout(player);
        }
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void saddleOnAdultPigStackSplitsAndSaddlesSingle(GameTestHelper helper) {
        StackingConfig.ensureLoadedForTest();
        ServerLevel level = helper.getLevel();
        BlockPos rel = new BlockPos(1, 2, 1);
        AABB box = new AABB(helper.absolutePos(rel)).inflate(4.0);
        EntityBaseline<Pig> pigsBefore = EntityBaseline.capture(level, Pig.class, box);
        ServerPlayer player = MockGameTestPlayers.makeMockSurvivalServerPlayerWithChannel(helper);
        try {
            Pig source = helper.spawn(EntityType.PIG, rel);
            StackData.setStackSize(source, 4);
            StackMerge.applyLabel(source);
            player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.SADDLE, 1));

            PlayerInteractEvent.EntityInteract interact =
                    new PlayerInteractEvent.EntityInteract(player, InteractionHand.MAIN_HAND, source);
            new StackSplit().onEntityInteract(interact);

            helper.assertTrue(interact.isCanceled(), "手持鞍右键成年堆叠猪必须取消原交互并拆出单体");
            helper.assertTrue(player.getMainHandItem().isEmpty(), "生存模式应消耗 1 个鞍");
            helper.assertTrue(StackData.getStackSize(source) == 3 && !source.isSaddled(),
                    "源猪堆应减为 3 且无鞍");
            List<Pig> splitPigs = pigsBefore.fresh(p -> p != source);
            helper.assertTrue(splitPigs.size() == 1 && splitPigs.get(0).isSaddled()
                            && StackData.getStackSize(splitPigs.get(0)) == 1
                            && !StackMerge.canStack(splitPigs.get(0)),
                    "拆出猪必须带鞍、StackSize=1 且不可再合并");
        } finally {
            pigsBefore.discardFresh();
            MockGameTestPlayers.logout(player);
        }
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void legacyNamedStackStillSplitsPreservingNameAndSettlesOnDeath(GameTestHelper helper) {
        StackingConfig.ensureLoadedForTest();
        ServerLevel level = helper.getLevel();
        BlockPos rel = new BlockPos(1, 2, 1);
        AABB box = new AABB(helper.absolutePos(rel)).inflate(4.0);
        StackingConfig.DeathMode prevMode = StackingConfig.DROPS_DEATH_MODE.get();
        StackingConfig.DROPS_DEATH_MODE.set(StackingConfig.DeathMode.INSTANT_ALL);
        EntityBaseline<Cow> cowsBefore = EntityBaseline.capture(level, Cow.class, box);
        EntityBaseline<ItemEntity> dropsBefore = EntityBaseline.capture(level, ItemEntity.class, box);
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        try {
            Cow legacy = helper.spawn(EntityType.COW, rel);
            StackData.setStackSize(legacy, 5);
            legacy.setCustomName(Component.literal("OldBessie"));

            helper.assertFalse(StackMerge.canStack(legacy), "命名堆叠仍不得参与合并 (canStack=false)");
            helper.assertTrue(StackMerge.canSettle(legacy) && StackMerge.canSettleOnDeath(legacy),
                    "老档已命名堆叠必须允许结算与拆分 (canSettle/canSettleOnDeath=true)");

            Animal split = StackSplit.splitOne(level, legacy);
            helper.assertTrue(StackData.getStackSize(legacy) == 4 && StackData.getStackSize(split) == 1,
                    "拆分后源堆应为 4、新个体为 1");
            helper.assertTrue(legacy.getCustomName() != null && "OldBessie".equals(legacy.getCustomName().getString()),
                    "splitOne 不得覆盖源实体的玩家自定义名, 实得 " + legacy.getCustomName());

            legacy.hurt(level.damageSources().playerAttack(player), 1_000.0F);
            int beef = dropsBefore.fresh(e -> e.getItem().is(Items.BEEF))
                    .stream().mapToInt(e -> e.getItem().getCount()).sum();
            helper.assertTrue(beef >= 4,
                    "击杀老档命名堆叠 x4 必须按 4 只倍增结算 (至少 4 生牛肉), 实得 " + beef);
        } finally {
            StackingConfig.DROPS_DEATH_MODE.set(prevMode);
            dropsBefore.discardFresh();
            cowsBefore.discardFresh();
            MockGameTestPlayers.logout(player);
        }
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void unnamedNameTagAndBabyPigSaddleDoNotSplitStack(GameTestHelper helper) {
        StackingConfig.ensureLoadedForTest();
        ServerLevel level = helper.getLevel();
        BlockPos rel = new BlockPos(1, 2, 1);
        AABB box = new AABB(helper.absolutePos(rel)).inflate(4.0);
        EntityBaseline<Animal> animalsBefore = EntityBaseline.capture(level, Animal.class, box);
        ServerPlayer player = MockGameTestPlayers.makeMockSurvivalServerPlayerWithChannel(helper);
        try {
            Cow cow = helper.spawn(EntityType.COW, rel);
            StackData.setStackSize(cow, 4);
            StackMerge.applyLabel(cow);
            player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.NAME_TAG, 1));
            PlayerInteractEvent.EntityInteract tagEvent =
                    new PlayerInteractEvent.EntityInteract(player, InteractionHand.MAIN_HAND, cow);
            new StackSplit().onEntityInteract(tagEvent);
            helper.assertFalse(tagEvent.isCanceled(), "无自定义名的命名牌不得取消交互或误拆");
            helper.assertTrue(StackData.getStackSize(cow) == 4, "无名命名牌不得减少堆叠数");

            Pig babyPig = helper.spawn(EntityType.PIG, rel);
            babyPig.setBaby(true);
            StackData.setStackSize(babyPig, 4);
            StackMerge.applyLabel(babyPig);
            player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.SADDLE, 1));
            PlayerInteractEvent.EntityInteract saddleEvent =
                    new PlayerInteractEvent.EntityInteract(player, InteractionHand.MAIN_HAND, babyPig);
            new StackSplit().onEntityInteract(saddleEvent);
            helper.assertFalse(saddleEvent.isCanceled(), "对幼猪使用鞍不得取消交互或误拆");
            helper.assertTrue(StackData.getStackSize(babyPig) == 4 && !babyPig.isSaddled(),
                    "幼猪堆叠不得被拆分或上鞍");
            helper.assertTrue(animalsBefore.fresh().size() == 2,
                    "两次无效交互均不得生成新实体, 实得 " + animalsBefore.fresh().size());
        } finally {
            animalsBefore.discardFresh();
            MockGameTestPlayers.logout(player);
        }
        helper.succeed();
    }

    // ============================================================
    // job-farmer-stacking-05: 幼崽堆叠不掉成年战利品且遵循 doMobLoot
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void babyCowStackDeathDropsNoLootWhileAdultStackDoes(GameTestHelper helper) {
        StackingConfig.ensureLoadedForTest();
        ServerLevel level = helper.getLevel();
        BlockPos rel = new BlockPos(1, 2, 1);
        AABB box = new AABB(helper.absolutePos(rel)).inflate(4.0);
        StackingConfig.DeathMode prevMode = StackingConfig.DROPS_DEATH_MODE.get();
        GameRules.BooleanValue doMobLoot = level.getGameRules().getRule(GameRules.RULE_DOMOBLOOT);
        boolean prevLoot = doMobLoot.get();
        StackingConfig.DROPS_DEATH_MODE.set(StackingConfig.DeathMode.INSTANT_ALL);
        doMobLoot.set(true, level.getServer());
        EntityBaseline<Cow> cowsBefore = EntityBaseline.capture(level, Cow.class, box);
        EntityBaseline<ItemEntity> dropsBefore = EntityBaseline.capture(level, ItemEntity.class, box);
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        try {
            Cow baby = helper.spawn(EntityType.COW, rel);
            baby.setBaby(true);
            StackData.setStackSize(baby, 8);
            baby.hurt(level.damageSources().playerAttack(player), 1_000.0F);
            int babyDrops = dropsBefore.fresh(e -> e.getItem().is(Items.BEEF) || e.getItem().is(Items.LEATHER))
                    .stream().mapToInt(e -> e.getItem().getCount()).sum();
            helper.assertTrue(babyDrops == 0,
                    "幼牛堆叠 x8 击杀不得掉落任何生牛肉或皮革, 实得 " + babyDrops);

            Cow adult = helper.spawn(EntityType.COW, rel);
            StackData.setStackSize(adult, 8);
            adult.hurt(level.damageSources().playerAttack(player), 1_000.0F);
            int adultBeef = dropsBefore.fresh(e -> e.getItem().is(Items.BEEF))
                    .stream().mapToInt(e -> e.getItem().getCount()).sum();
            helper.assertTrue(adultBeef >= 8,
                    "同条件下成年牛堆叠 x8 击杀应至少掉落 8 份生牛肉, 实得 " + adultBeef);
        } finally {
            doMobLoot.set(prevLoot, level.getServer());
            StackingConfig.DROPS_DEATH_MODE.set(prevMode);
            dropsBefore.discardFresh();
            cowsBefore.discardFresh();
            MockGameTestPlayers.logout(player);
        }
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void adultCowStackRespectsDoMobLootFalse(GameTestHelper helper) {
        StackingConfig.ensureLoadedForTest();
        ServerLevel level = helper.getLevel();
        BlockPos rel = new BlockPos(1, 2, 1);
        AABB box = new AABB(helper.absolutePos(rel)).inflate(4.0);
        StackingConfig.DeathMode prevMode = StackingConfig.DROPS_DEATH_MODE.get();
        GameRules.BooleanValue doMobLoot = level.getGameRules().getRule(GameRules.RULE_DOMOBLOOT);
        boolean prevLoot = doMobLoot.get();
        StackingConfig.DROPS_DEATH_MODE.set(StackingConfig.DeathMode.INSTANT_ALL);
        doMobLoot.set(false, level.getServer());
        EntityBaseline<Cow> cowsBefore = EntityBaseline.capture(level, Cow.class, box);
        EntityBaseline<ItemEntity> dropsBefore = EntityBaseline.capture(level, ItemEntity.class, box);
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        try {
            Cow adult = helper.spawn(EntityType.COW, rel);
            StackData.setStackSize(adult, 8);
            adult.hurt(level.damageSources().playerAttack(player), 1_000.0F);
            int lootCount = dropsBefore.fresh(e -> e.getItem().is(Items.BEEF) || e.getItem().is(Items.LEATHER))
                    .stream().mapToInt(e -> e.getItem().getCount()).sum();
            helper.assertTrue(lootCount == 0,
                    "doMobLoot=false 时成年牛堆叠 x8 击杀不得掉落任何生牛肉或皮革, 实得 " + lootCount);
        } finally {
            doMobLoot.set(prevLoot, level.getServer());
            StackingConfig.DROPS_DEATH_MODE.set(prevMode);
            dropsBefore.discardFresh();
            cowsBefore.discardFresh();
            MockGameTestPlayers.logout(player);
        }
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void babyCowStackOnePerKillPeelsWithoutDroppingLoot(GameTestHelper helper) {
        StackingConfig.ensureLoadedForTest();
        ServerLevel level = helper.getLevel();
        BlockPos rel = new BlockPos(1, 2, 1);
        AABB box = new AABB(helper.absolutePos(rel)).inflate(4.0);
        StackingConfig.DeathMode prevMode = StackingConfig.DROPS_DEATH_MODE.get();
        GameRules.BooleanValue doMobLoot = level.getGameRules().getRule(GameRules.RULE_DOMOBLOOT);
        boolean prevLoot = doMobLoot.get();
        StackingConfig.DROPS_DEATH_MODE.set(StackingConfig.DeathMode.ONE_PER_KILL);
        doMobLoot.set(true, level.getServer());
        EntityBaseline<Cow> cowsBefore = EntityBaseline.capture(level, Cow.class, box);
        EntityBaseline<ItemEntity> dropsBefore = EntityBaseline.capture(level, ItemEntity.class, box);
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        try {
            Cow baby = helper.spawn(EntityType.COW, rel);
            baby.setBaby(true);
            StackData.setStackSize(baby, 3);
            StackMerge.applyLabel(baby);
            baby.hurt(level.damageSources().playerAttack(player), 1_000.0F);

            helper.assertTrue(baby.isAlive() && StackData.getStackSize(baby) == 2,
                    "ONE_PER_KILL 击杀幼牛 x3 应剥离为存活的 x2, 实得 alive="
                            + baby.isAlive() + ", size=" + StackData.getStackSize(baby));
            int babyDrops = dropsBefore.fresh(e -> e.getItem().is(Items.BEEF) || e.getItem().is(Items.LEATHER))
                    .stream().mapToInt(e -> e.getItem().getCount()).sum();
            helper.assertTrue(babyDrops == 0,
                    "ONE_PER_KILL 剥离幼牛不得掉落任何生牛肉或皮革, 实得 " + babyDrops);
        } finally {
            doMobLoot.set(prevLoot, level.getServer());
            StackingConfig.DROPS_DEATH_MODE.set(prevMode);
            dropsBefore.discardFresh();
            cowsBefore.discardFresh();
            MockGameTestPlayers.logout(player);
        }
        helper.succeed();
    }
}
