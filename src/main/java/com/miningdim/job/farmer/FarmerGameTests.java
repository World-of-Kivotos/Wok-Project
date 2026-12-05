package com.miningdim.job.farmer;

import com.miningdim.core.MiningConstants;
import com.miningdim.economy.AbuseGuard;
import com.miningdim.economy.Currency;
import com.miningdim.economy.EconomyConstants;
import com.miningdim.economy.EconomyService;
import com.miningdim.economy.EconomyServices;
import com.miningdim.economy.EconomyLedger;
import com.miningdim.economy.IEconomyService;
import com.miningdim.economy.SqliteEconomyLedger;
import com.miningdim.economy.PlayerAbuseState;
import com.miningdim.job.JobId;
import com.miningdim.job.JobServices;
import com.miningdim.job.JobExperienceTracks;
import com.miningdim.job.JobXpPolicies;
import com.miningdim.job.JobXpCurve;
import com.miningdim.progression.ExperienceGrant;
import com.miningdim.progression.ExperienceServices;
import com.miningdim.progression.ExperienceSnapshot;
import com.miningdim.job.farmer.block.FarmerBlocks;
import com.miningdim.job.farmer.block.FarmerCropBlock;
import com.miningdim.job.farmer.block.FarmerFarmlandBlock;
import com.miningdim.job.farmer.item.FarmerItems;
import com.miningdim.testutil.EntityBaseline;
import com.miningdim.testutil.MockGameTestPlayers;
import com.miningdim.testutil.OptionalModGate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.RandomSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.common.IPlantable;
import net.minecraftforge.common.PlantType;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.common.util.BlockSnapshot;
import net.minecraftforge.event.entity.EntityJoinLevelEvent;
import net.minecraftforge.event.entity.player.BonemealEvent;
import net.minecraftforge.event.level.BlockEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;
import net.minecraftforge.registries.ForgeRegistries;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 农夫职业核心逻辑 GameTest (FarmingXP_Mod_DesignSpec 第六节测试断言 + 实现手册 GameTest 范式)。
 *
 * 断言具体业务结果 (删被测核心逻辑测试必挂, 禁 is-not-null 弱校验):
 *  - 放置上限/档位门控 (表A/表B): L1 第10块拒、L2 第13块拒、L4 拒高级地/L5 通;
 *  - 收获经验入账经框架 2000 系衰减 (表B 吞吐 + JobXpCurve): L5 满 25 块高级地 6h 入账精确值;
 *  - 经验硬顶边界 (9500 原始那一档): 跨 3800 有效经验前后单株有效经验差异;
 *  - 收购价递减 (第八节方案4): softCap 前后单株单价、卖菜跨边界总价连续;
 *  - 五档耕地参数表 (表B): 解锁等级/产量/成长间隔自洽。
 *
 * 纯逻辑断言不依赖结构, 用 template = "empty"。涉及 capability 挂载/世界写的端到端 (作物成长/破坏掉落)
 * 在 FarmerModule 接入 MiningDim 后生效；此处同时验证模块装配契约与驱动事件的纯裁决/纯函数逻辑
 * (与挂载后玩家身上运行的同一份逻辑)。
 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class FarmerGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "farmer";

    /**
     * 农夫模块装配契约 + 表C 衰减折算的真值锚。
     *
     * 期望值一律手算常量, 不得回调被测函数: 旧写法 {@code expected = FarmerXpCurve.applyDailyDecayExact(...)}
     * 与 actual 同源, 把表C 四段系数整体改错也照样绿, 只测出了"路由没断", 测不出"折算对不对"。
     * 手算依据 (FarmingXP 表C): 段界 1500/1800/2000/2150 划在有效经验轴上, 各段系数 1.0/0.30/0.10/0.03,
     * 越过 2150 之后按 0.005 涓流。
     */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void farmerModuleRegistersItsXpPolicy(GameTestHelper helper) {
        helper.assertTrue("wok-job-farmer".equals(FarmerModule.MODULE_ID),
                "farmer module ID must remain stable");
        helper.assertTrue(JobXpPolicies.hasCustomPolicy(JobId.FARMER),
                "FarmerModule must register the farmer XP policy through job-core");
        helper.assertTrue(ExperienceServices.experienceService().hasTrack(FarmerExperience.TRACK_ID),
                "farmer progression must be registered in the server-wide experience service");
        helper.assertTrue(ExperienceServices.experienceService().hasSource(FarmerExperience.HARVEST_SOURCE)
                        && ExperienceServices.experienceService().hasSource(FarmerExperience.PICK_SOURCE),
                "farmer XP sources must be registered before gameplay awards experience");
        helper.assertTrue(FarmerExperience.TRACK_ID.equals(JobExperienceTracks.track(JobId.FARMER)),
                "farmer source must target the compatible job/farmer track");

        // 轨道 ID 决定这笔经验落进哪份职业存档, 来源 ID 是跨模块审计口径: 两者都是对外契约, 用字面量钉死,
        // 不引用被测常量 —— 引用常量的话, 改名时断言跟着一起改, 契约破裂反而无人察觉。
        helper.assertTrue(FarmerExperience.TRACK_ID.equals(
                        new ResourceLocation(MiningConstants.MODID, "job/farmer")),
                "farmer track ID must stay miningdim:job/farmer, 实得 " + FarmerExperience.TRACK_ID);
        helper.assertTrue(FarmerExperience.HARVEST_SOURCE.equals(
                        new ResourceLocation(MiningConstants.MODID, "farmer/harvest")),
                "harvest source ID must stay miningdim:farmer/harvest, 实得 " + FarmerExperience.HARVEST_SOURCE);
        helper.assertTrue(FarmerExperience.PICK_SOURCE.equals(
                        new ResourceLocation(MiningConstants.MODID, "farmer/pick")),
                "pick source ID must stay miningdim:farmer/pick, 实得 " + FarmerExperience.PICK_SOURCE);

        // 手算 1: 当日已有 1490 有效经验时再入 100 原始。1490 -> 1500 那 10 点有效容量按 x1.0 吃掉 10 原始,
        // 余下 90 原始落 [1500,1800) 的 x0.30 得 27 有效。合计 10 + 27 = 37。
        double nearFirstBound = JobXpPolicies.applyDailyDecayExact(JobId.FARMER, 1_490.0D, 100L);
        helper.assertTrue(Math.abs(nearFirstBound - 37.0D) < 0.000_001D,
                "表C: 1490 有效起入 100 原始 = 10*1.0 + 90*0.30 = 37 有效, 实得 " + nearFirstBound);

        // 手算 2: 当日 0 起入 11100 原始。填满四段有效容量需 1500/1.0 + 300/0.30 + 200/0.10 + 150/0.03
        // = 1500 + 1000 + 2000 + 5000 = 9500 原始 (得 2150 有效 = 软上限); 余 1600 原始走 x0.005 涓流得 8 有效。
        double acrossSoftCap = JobXpPolicies.applyDailyDecayExact(JobId.FARMER, 0.0D, 11_100L);
        helper.assertTrue(Math.abs(acrossSoftCap - 2_158.0D) < 0.000_001D,
                "表C: 0 起入 11100 原始 = 2150 有效 + 1600*0.005 = 2158 有效, 实得 " + acrossSoftCap);

        // 判别锚: 同样两组输入走共享默认 2000 系曲线是 100 与 3728, 与农夫表C 差得极远。农夫策略一旦漏注册,
        // job-core 会静默回退默认曲线, 上面两条断言立刻挂 —— 这是"农夫用的是自己那份衰减"的唯一证据。
        helper.assertTrue(Math.abs(JobXpCurve.applyDailyDecayExact(1_490.0D, 100L) - 100.0D) < 0.000_001D,
                "对照真值: 默认曲线 1490 起入 100 原始全在 [0,2000) x1.0 = 100 有效");
        helper.assertTrue(Math.abs(JobXpCurve.applyDailyDecayExact(0.0D, 11_100L) - 3_728.0D) < 0.000_001D,
                "对照真值: 默认曲线 0 起入 11100 原始 = 2000 + 800 + 600 + 4100*0.08 = 3728 有效");

        helper.assertTrue(JobXpPolicies.dailySoftCap(JobId.FARMER) == 2_150L,
                "表C 每日软上限固定 2150 有效经验, 实得 " + JobXpPolicies.dailySoftCap(JobId.FARMER));
        helper.assertTrue(JobXpCurve.DAILY_SOFTCAP == 3_800L,
                "默认软上限 3800 与农夫 2150 必须不同, 否则上一条断言没有判别力");
        helper.succeed();
    }

    /**
     * 收获来源经全服经验路由入账后, 真正落进玩家存档的有效经验必须按农夫表C 折算。
     *
     * 本 PR 把入账从 {@code JobServices.jobService().grantXp} 换成经验路由后, 只剩
     * {@code onCropHarvestedSettlesXpForMatureModCrop} 那条 "0 起入 4 原始得 4 有效" 在跑 —— 而 4 落在
     * 任何一条曲线的 x1.0 首段, 两条曲线给的是同一个数, 换句话说折算这一维在 PR 之后无覆盖。此处刻意把
     * 当日经验推过软上限, 让两条曲线分叉 (2158 vs 3728 / 5 vs 400) 才有判别力。期望值全部手算。
     */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void farmerHarvestAwardUsesTheFarmerDailyTable(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        long before = ExperienceServices.experienceService()
                .snapshot(player, FarmerExperience.TRACK_ID).totalXp();
        helper.assertTrue(before == 0L, "新 mock 玩家农夫轨道基线必须是 0, 实得 " + before);

        // 手算: 11100 原始 = 9500 原始填满表C 四段 (2150 有效) + 1600 原始 x0.005 (8 有效) = 2158 有效。
        long first = FarmerExperience.awardHarvest(player, 11_100L);
        helper.assertTrue(first == 2_158L,
                "11100 原始经农夫表C 应入账 2158 有效经验 (默认曲线会给 3728), 实得 " + first);

        // 手算: 当日有效经验已越过 2150 软上限, 再入 1000 原始整笔走 x0.005 涓流 = 5 有效。
        // 若当日指针没被上一笔推进 (每笔都从 0 起算), 这里会得到 1000。
        long second = FarmerExperience.awardHarvest(player, 1_000L);
        helper.assertTrue(second == 5L,
                "越过软上限后 1000 原始只涓流出 5 有效经验 (默认曲线会给 400, 指针没推进会给 1000), 实得 " + second);

        ExperienceSnapshot after = ExperienceServices.experienceService()
                .snapshot(player, FarmerExperience.TRACK_ID);
        helper.assertTrue(after.totalXp() == 2_163L,
                "两笔累计 2158 + 5 = 2163 有效经验, 实得 " + after.totalXp());
        // 表A: 升到 L2 需累计 3300, 2163 还差得远, 等级必须仍是 1 (等级由累计经验派生, 不由入账次数派生)。
        helper.assertTrue(after.level() == 1,
                "累计 2163 未达 L2 门槛 3300, 等级必须仍为 1, 实得 " + after.level());
        helper.succeed();
    }

    /**
     * 采摘来源 (PICK_SOURCE) 的入账路径覆盖 + 来源与轨道的绑定关系。
     *
     * 生产侧唯一调用点 {@code FarmerSystem.onCropPicked} 要求装了 Farmer's Delight, dev GameTest 环境下
     * 整条方法在 {@code isPickableFarmersDelightTomato} 处直接 return, 于是这个来源自 PR 引入起一次也
     * 没被执行过 (注册断言只证明它登记了, 没证明它发得出经验)。此处直接驱动入账, 并用一条反向断言钉住
     * "采摘来源只认农夫轨道"。
     */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void farmerPickSourceAwardsOnlyOnTheFarmerTrack(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        ResourceLocation chefTrack = JobExperienceTracks.track(JobId.CHEF);
        long chefBefore = ExperienceServices.experienceService().snapshot(player, chefTrack).totalXp();
        helper.assertTrue(chefBefore == 0L, "新 mock 玩家厨师轨道基线必须是 0, 实得 " + chefBefore);

        // 手算: 超凡地一次采摘 = SINGLE_CROP_XP(2) x SUPREME 产量(6) = 12 原始; 当日 0 起全在表C 首段 x1.0 -> 12 有效。
        long gained = FarmerExperience.awardPick(player, 12L);
        helper.assertTrue(gained == 12L, "当日 0 起入 12 原始应全额折算 12 有效经验, 实得 " + gained);
        long farmerAfter = ExperienceServices.experienceService()
                .snapshot(player, FarmerExperience.TRACK_ID).totalXp();
        helper.assertTrue(farmerAfter == 12L, "采摘经验必须落在农夫轨道上, 实得 " + farmerAfter);
        helper.assertTrue(ExperienceServices.experienceService().snapshot(player, chefTrack).totalXp() == 0L,
                "采摘经验不得溢到别的职业轨道");

        // 反向: 采摘来源只登记在农夫轨道上, 拿它去发厨师轨道必须 fail-fast, 不许静默改投。
        boolean rejected = false;
        try {
            ExperienceServices.experienceService().award(player,
                    new ExperienceGrant(chefTrack, FarmerExperience.PICK_SOURCE, 12L));
        } catch (IllegalStateException expected) {
            rejected = true;
        }
        helper.assertTrue(rejected, "采摘来源绑定在农夫轨道, 用它发厨师轨道必须抛异常");
        helper.assertTrue(ExperienceServices.experienceService().snapshot(player, chefTrack).totalXp() == 0L,
                "被拒的跨轨道入账不得留下副作用");
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void farmersDelightTomatoRightClickUsesSupremeYield(GameTestHelper helper) {
        if (OptionalModGate.skipIfAbsent(helper, "farmersdelight",
                "farmersDelightTomatoRightClickUsesSupremeYield", "optional dependency absent")) {
            return;
        }

        Block tomatoBlock = ForgeRegistries.BLOCKS.getValue(
                new ResourceLocation("farmersdelight", "tomatoes"));
        helper.assertTrue(tomatoBlock instanceof net.minecraft.world.level.block.CropBlock,
                "Farmer's Delight tomato crop must be registered");
        net.minecraft.world.level.block.CropBlock crop =
                (net.minecraft.world.level.block.CropBlock) tomatoBlock;
        BlockPos relativeSoil = new BlockPos(1, 1, 1);
        BlockPos relativeCrop = relativeSoil.above();
        helper.setBlock(relativeSoil,
                FarmerBlocks.farmland(FarmerTier.SUPREME).get().defaultBlockState());
        helper.setBlock(relativeCrop, crop.getStateForAge(crop.getMaxAge()));

        // F026 复核: loot modifier / 采摘裁决对未解锁玩家退化为不放大, 1 级 mock 玩家不摆到 SUPREME 解锁线
        // (L9) 会只拿到原生 1-2 个, 与本用例断言的 6/12 SUPREME 产量互相打架 (既有假绿, 一并修掉)。
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        setFarmerLevel(player, FarmerTier.SUPREME.unlockLevel());
        BlockPos cropPos = helper.absolutePos(relativeCrop);
        BlockHitResult hit = new BlockHitResult(
                Vec3.atCenterOf(cropPos), Direction.UP, cropPos, false);
        int before = tomatoCount(helper, cropPos);
        player.gameMode.useItemOn(player, helper.getLevel(), ItemStack.EMPTY,
                InteractionHand.MAIN_HAND, hit);

        int count = tomatoCount(helper, cropPos) - before;
        helper.assertTrue(count >= 6 && count <= 12,
                "SUPREME right-click tomato harvest must drop 6 or 12, got " + count);
        helper.assertTrue(crop.getAge(helper.getLevel().getBlockState(cropPos)) == 0,
                "right-click tomato harvest must reset the crop to age 0");
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void farmersDelightHangingTomatoRightClickUsesSupremeYield(GameTestHelper helper) {
        if (OptionalModGate.skipIfAbsent(helper, "farmersdelight",
                "farmersDelightHangingTomatoRightClickUsesSupremeYield", "optional dependency absent")) {
            return;
        }

        BlockState cropState = matureFarmersDelightCropOrNull("tomatoes_on_rope");
        if (cropState == null) {
            // FD 1.2.9 没有独立的吊挂番茄方块, 那一版的番茄本来就长在绳上, 由前一个用例覆盖。
            helper.succeed();
            return;
        }
        net.minecraft.world.level.block.CropBlock crop =
                (net.minecraft.world.level.block.CropBlock) cropState.getBlock();
        BlockPos relativeSoil = new BlockPos(1, 1, 1);
        BlockPos relativeCrop = relativeSoil.above();
        helper.setBlock(relativeSoil,
                FarmerBlocks.farmland(FarmerTier.SUPREME).get().defaultBlockState());
        helper.setBlock(relativeCrop, cropState);

        // F026 复核: 同上一用例, 未摆到 SUPREME 解锁线的 1 级 mock 玩家只会拿原生 1-2 个 (既有假绿, 一并修掉)。
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        setFarmerLevel(player, FarmerTier.SUPREME.unlockLevel());
        BlockPos cropPos = helper.absolutePos(relativeCrop);
        BlockHitResult hit = new BlockHitResult(
                Vec3.atCenterOf(cropPos), Direction.UP, cropPos, false);
        int before = tomatoCount(helper, cropPos);
        player.gameMode.useItemOn(player, helper.getLevel(), ItemStack.EMPTY,
                InteractionHand.MAIN_HAND, hit);

        int count = tomatoCount(helper, cropPos) - before;
        helper.assertTrue(count == 6 || count == 12,
                "SUPREME right-click hanging tomato harvest must drop 6 or 12, got " + count);
        helper.assertTrue(crop.getAge(helper.getLevel().getBlockState(cropPos)) == 0,
                "right-click hanging tomato harvest must reset the crop to age 0");
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void farmersDelightAllCropsCanUseFarmerFarmland(GameTestHelper helper) {
        if (OptionalModGate.skipIfAbsent(helper, "farmersdelight",
                "farmersDelightAllCropsCanUseFarmerFarmland", "optional dependency absent")) {
            return;
        }

        BlockState farmland = FarmerBlocks.farmland(FarmerTier.SUPREME).get().defaultBlockState();
        BlockPos soilPos = helper.absolutePos(new BlockPos(1, 1, 1));
        for (String cropId : List.of("cabbages", "onions", "tomatoes", "rice")) {
            Block crop = requireFarmersDelightBlock(cropId);
            helper.assertTrue(crop instanceof IPlantable,
                    "Farmer's Delight crop must be plantable: " + cropId);
            helper.assertTrue(farmland.canSustainPlant(helper.getLevel(), soilPos, Direction.UP,
                            (IPlantable) crop),
                    "farmer farmland must sustain Farmer's Delight crop: " + cropId);
        }
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void farmersDelightAllMatureCropsUseSupremeYield(GameTestHelper helper) {
        if (OptionalModGate.skipIfAbsent(helper, "farmersdelight",
                "farmersDelightAllMatureCropsUseSupremeYield", "optional dependency absent")) {
            return;
        }

        // F026 复核: 这条走 loot modifier 路径, 它早就有等级门 (FarmerHarvestLootModifier.doApply 的
        // tier.yieldFor); 1 级 mock 玩家不摆到 SUPREME 解锁线, 掉落会退化为不放大, 与下方按满档产量断言
        // 互相打架 (仅因 dev 无 FarmersDelight jar 短路成 helper.succeed() 才未暴露, 既有假绿一并修掉)。
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        setFarmerLevel(player, FarmerTier.SUPREME.unlockLevel());
        BlockPos relativeSoil = new BlockPos(1, 1, 1);
        BlockPos relativeCrop = relativeSoil.above();
        helper.setBlock(relativeSoil,
                FarmerBlocks.farmland(FarmerTier.SUPREME).get().defaultBlockState());

        BlockState cabbage = matureFarmersDelightCrop("cabbages");
        helper.setBlock(relativeCrop, cabbage);
        List<ItemStack> cabbageLoot = cropDrops(helper, player, relativeCrop, cabbage);
        helper.assertTrue(itemCount(cabbageLoot, "cabbage") == 6,
                "SUPREME cabbage produce must be 1 x 6");
        int cabbageSeedCount = itemCount(cabbageLoot, "cabbage_seeds");
        helper.assertTrue(cabbageSeedCount >= 1 && cabbageSeedCount <= 4,
                "cabbage seeds must remain in Farmer's Delight's native 1-4 range, got "
                        + cabbageSeedCount);

        BlockState onion = matureFarmersDelightCrop("onions");
        helper.setBlock(relativeCrop, onion);
        int onionCount = itemCount(cropDrops(helper, player, relativeCrop, onion), "onion");
        helper.assertTrue(onionCount >= 6 && onionCount % 6 == 0,
                "SUPREME onion produce must be a whole native yield times 6, got " + onionCount);

        BlockState tomato = matureFarmersDelightCrop("tomatoes");
        helper.setBlock(relativeCrop, tomato);
        List<ItemStack> tomatoLoot = cropDrops(helper, player, relativeCrop, tomato);
        int tomatoCount = itemCount(tomatoLoot, "tomato");
        helper.assertTrue(tomatoCount == 6 || tomatoCount == 12,
                "SUPREME tomato produce must be 6 or 12, got " + tomatoCount);
        helper.assertTrue(itemCount(tomatoLoot, "tomato_seeds") <= 1,
                "tomato seeds must not be multiplied");
        helper.assertTrue(itemCount(tomatoLoot, "rotten_tomato") <= 1,
                "rare rotten tomato byproduct must not be multiplied");

        // 吊挂番茄只在 FD 1.3.x 是独立方块; 1.2.9 的番茄本身就是爬绳的那株, 已由上面 tomatoes 一段覆盖。
        BlockState hangingTomato = matureFarmersDelightCropOrNull("tomatoes_on_rope");
        if (hangingTomato != null) {
            helper.setBlock(relativeCrop, hangingTomato);
            int hangingTomatoCount = itemCount(
                    cropDrops(helper, player, relativeCrop, hangingTomato), "tomato");
            helper.assertTrue(hangingTomatoCount == 6 || hangingTomatoCount == 12,
                    "SUPREME hanging tomato produce must be 6 or 12, got " + hangingTomatoCount);
        }

        BlockState rice = requireFarmersDelightBlock("rice").defaultBlockState();
        BooleanProperty supporting = rice.getProperties().stream()
                .filter(BooleanProperty.class::isInstance)
                .map(BooleanProperty.class::cast)
                .filter(property -> property.getName().equals("supporting"))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        "Farmer's Delight rice is missing supporting property"));
        rice = rice.setValue(supporting, true);
        // Replacing tomatoes_on_rope makes Farmer's Delight restore its rope in onRemove.
        // Clear that restored rope before building the independent mature-rice fixture.
        helper.setBlock(relativeCrop, Blocks.AIR);
        BlockState ricePanicles = matureFarmersDelightCrop("rice_panicles");
        helper.setBlock(relativeCrop, rice);
        BlockPos relativePanicles = relativeCrop.above();
        helper.setBlock(relativePanicles, ricePanicles);
        helper.assertTrue(FarmerHarvests.isSupportedMatureCrop(ricePanicles),
                "mature rice panicles must be recognized as supported produce");
        BlockPos absolutePanicles = helper.absolutePos(relativePanicles);
        FarmerTier riceTier = FarmerHarvests.tierFor(
                helper.getLevel(), absolutePanicles, ricePanicles);
        ResourceLocation belowRiceId = ForgeRegistries.BLOCKS.getKey(
                helper.getLevel().getBlockState(absolutePanicles.below()).getBlock());
        helper.assertTrue(riceTier == FarmerTier.SUPREME,
                "rice panicles must trace through the lower rice block to SUPREME farmland; below="
                        + belowRiceId + ", tier=" + riceTier);
        List<ItemStack> riceLoot = cropDrops(helper, player, relativePanicles, ricePanicles);
        int ricePanicleCount = itemCount(riceLoot, "rice_panicle");
        helper.assertTrue(ricePanicleCount == 6,
                "SUPREME rice panicle produce must be 1 x 6, got " + ricePanicleCount);
        helper.assertTrue(itemCount(riceLoot, "rice") == 0,
                "rice seed/grain is not added when harvesting without a knife");

        net.minecraft.world.item.Item ironKnife = ForgeRegistries.ITEMS.getValue(
                new ResourceLocation("farmersdelight", "iron_knife"));
        helper.assertTrue(ironKnife != null,
                "Farmer's Delight iron knife must be registered for knife-harvest coverage");
        List<ItemStack> knifeRiceLoot = Block.getDrops(
                ricePanicles, helper.getLevel(), absolutePanicles,
                null, player, new ItemStack(ironKnife));
        helper.assertTrue(itemCount(knifeRiceLoot, "rice") == 6,
                "SUPREME knife-harvested rice must be 1 x 6");
        helper.assertTrue(itemCount(knifeRiceLoot, "rice_panicle") == 0,
                "knife-harvested rice must replace the panicle output, not duplicate it");
        helper.succeed();
    }

    // ============================================================
    // 放置上限 + 档位门控 (表A 方块上限 / 表B 解锁等级)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void placementCapPerLevel(GameTestHelper helper) {
        // 表A: L1 上限 9, L2 上限 12。capForLevel 精确查表。
        helper.assertTrue(FarmlandPlacementGuard.capForLevel(1) == 9, "L1 farmland cap must be 9");
        helper.assertTrue(FarmlandPlacementGuard.capForLevel(2) == 12, "L2 farmland cap must be 12");
        helper.assertTrue(FarmlandPlacementGuard.capForLevel(5) == 25, "L5 farmland cap must be 25");
        helper.assertTrue(FarmlandPlacementGuard.capForLevel(10) == 64, "L10 farmland cap must be 64");

        // L1 放第 10 块低级地被拒 (已放 9 = 上限, 第 10 块越界)。spec 第244行 "第13块在L1被拒" 是笔误,
        // 以表A L1=9 为准: 第 10 块拒。
        helper.assertTrue(
                FarmlandPlacementGuard.checkPlacement(FarmerTier.LOW, 1, 9)
                        == FarmlandPlacementGuard.PlaceResult.REJECT_CAP_REACHED,
                "L1: placing 10th low farmland (already 9) is rejected by cap");
        helper.assertTrue(
                FarmlandPlacementGuard.checkPlacement(FarmerTier.LOW, 1, 8)
                        == FarmlandPlacementGuard.PlaceResult.ALLOW,
                "L1: placing 9th low farmland (already 8) is allowed (cap 9)");

        // L2 放第 13 块低级地被拒 (上限 12, 已放 12, 第 13 越界)。
        helper.assertTrue(
                FarmlandPlacementGuard.checkPlacement(FarmerTier.LOW, 2, 12)
                        == FarmlandPlacementGuard.PlaceResult.REJECT_CAP_REACHED,
                "L2: placing 13th low farmland (already 12) is rejected by cap");
        helper.assertTrue(
                FarmlandPlacementGuard.checkPlacement(FarmerTier.LOW, 2, 11)
                        == FarmlandPlacementGuard.PlaceResult.ALLOW,
                "L2: placing 12th low farmland (already 11) is allowed (cap 12)");
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void tierUnlockGate(GameTestHelper helper) {
        // 高级地解锁等级 L5: L4 玩家放高级地被拒, L5 玩家通 (表B 解锁等级边界)。
        helper.assertTrue(
                FarmlandPlacementGuard.checkPlacement(FarmerTier.HIGH, 4, 0)
                        == FarmlandPlacementGuard.PlaceResult.REJECT_TIER_LOCKED,
                "L4 player cannot place HIGH farmland (unlocks at L5)");
        helper.assertTrue(
                FarmlandPlacementGuard.checkPlacement(FarmerTier.HIGH, 5, 0)
                        == FarmlandPlacementGuard.PlaceResult.ALLOW,
                "L5 player can place HIGH farmland (just unlocked)");
        // 超凡地解锁 L9: L8 拒 / L9 通。
        helper.assertTrue(
                FarmlandPlacementGuard.checkPlacement(FarmerTier.SUPREME, 8, 0)
                        == FarmlandPlacementGuard.PlaceResult.REJECT_TIER_LOCKED,
                "L8 player cannot place SUPREME farmland (unlocks at L9)");
        helper.assertTrue(
                FarmlandPlacementGuard.checkPlacement(FarmerTier.SUPREME, 9, 0)
                        == FarmlandPlacementGuard.PlaceResult.ALLOW,
                "L9 player can place SUPREME farmland");
        // 门控优先于上限: 即便已放 0 块, 档位未解锁仍先拒 (顺序: 档位 -> 上限)。
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void farmerFarmlandSustainsForgeCropPlants(GameTestHelper helper) {
        BlockState state = FarmerBlocks.farmland(FarmerTier.LOW).get().defaultBlockState();
        BlockPos pos = BlockPos.ZERO;

        helper.assertTrue(state.canSustainPlant(helper.getLevel(), pos, Direction.UP,
                        new TestPlantable(PlantType.CROP)),
                "farmer farmland supports Forge CROP plants such as most Farmer's Delight seeds");
        helper.assertFalse(state.canSustainPlant(helper.getLevel(), pos, Direction.UP,
                        new TestPlantable(PlantType.WATER)),
                "farmer farmland must not pretend to be water soil for special aquatic crops");
        helper.assertFalse(state.canSustainPlant(helper.getLevel(), pos, Direction.UP,
                        new TestPlantable(PlantType.DESERT)),
                "farmer farmland must not pretend to be sand for cactus/desert plants");
        helper.assertFalse(state.canSustainPlant(helper.getLevel(), pos, Direction.NORTH,
                        new TestPlantable(PlantType.CROP)),
                "farmer farmland only supports crops planted above it");
        helper.succeed();
    }

    // ============================================================
    // 收获经验入账经框架 2000 系衰减 (表B 吞吐 + JobXpCurve.applyDailyDecay)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void singleHarvestRawXp(GameTestHelper helper) {
        // 表B: 单作物经验固定 2; 一次成熟破坏的原始经验 = 2 × 该档产量。
        helper.assertTrue(rawXpForTier(FarmerTier.LOW) == 4L, "LOW harvest raw xp = 2 * yield 2 = 4");
        helper.assertTrue(rawXpForTier(FarmerTier.MEDIUM) == 6L, "MEDIUM harvest raw xp = 2 * yield 3 = 6");
        helper.assertTrue(rawXpForTier(FarmerTier.HIGH) == 8L, "HIGH harvest raw xp = 2 * yield 4 = 8");
        helper.assertTrue(rawXpForTier(FarmerTier.PREMIUM) == 10L, "PREMIUM harvest raw xp = 2 * yield 5 = 10");
        helper.assertTrue(rawXpForTier(FarmerTier.SUPREME) == 12L, "SUPREME harvest raw xp = 2 * yield 6 = 12");
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void l5HighFarmSixHourEffectiveXp(GameTestHelper helper) {
        // 表B: 高级地原始吞吐 = 收获/时(10) × 产量(4) × 单作物经验(2) = 80 经验/块/时。
        // L5 满 25 块: 25 × 80 = 2000 原始/时; 6h = 12,000 原始。
        long rawPerBlockHour = (long) harvestsPerHourHigh() * FarmerTier.HIGH.yieldPerHarvest() * FarmerConstants.SINGLE_CROP_XP;
        helper.assertTrue(rawPerBlockHour == 80L, "HIGH throughput = 10*4*2 = 80 raw xp/block/hour (table B)");
        long sixHourRaw = 25L * rawPerBlockHour * 6L;
        helper.assertTrue(sixHourRaw == 12_000L, "L5 25 HIGH blocks 6h = 12000 raw xp");

        // 经框架 2000 系衰减 (单源真值 JobXpCurve, 取代 spec 表C T=1500)。权威模型为 "有效经验容量模型" (B 解释):
        // 分段边界划分有效经验轴, 每段按系数折算原始去填满该段有效容量。当日 0 起入 12000 原始 ->
        // [0,2000) 2000 原始填满 2000 有效 + [2000,2800) 2000 原始填满 800 有效 + [2800,3400) 3000 原始填满 600 有效
        // + [3400,3800) 5000 原始填满 400 有效 (累计原始 12000 恰好填到 3800) = 2000+800+600+400 = 3800 有效经验。
        // 说明: 旧实现误把分段边界当原始经验轴 (A 解释) 得 2636, 与工程师 spec 第八章 "12000 原始 -> 3800" 定值
        // 及农夫 spec FarmingXP_Mod_DesignSpec.md:79-85 "该段累计需要的原始经验" 同源模型背离, 已修正为 3800。
        long effective = JobXpCurve.applyDailyDecay(0L, sixHourRaw);
        helper.assertTrue(effective == 3_800L,
                "L5 25 HIGH blocks 6h decays to 3800 effective xp under the effective-capacity model "
                        + "(matches engineer spec ch.8 12000 raw -> 3800; old 2636 used the wrong axis)");
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void dailyHardCapBoundary(GameTestHelper helper) {
        // 经验硬顶档 (框架末档 3800 有效经验之后 x0.02): 跨 3800 边界单株有效经验差异。
        // 一株超凡作物原始 12: 当日 3799 有效起入 12 -> [3799,3800)1*0.08 + [3800,3811)11*0.02 = floor(0.08+0.22)=0;
        // 当日 3800 有效起入 12 -> 全在末档 12*0.02 = floor(0.24)=0。两者都 floor 到 0 (末档近乎归零)。
        // 用更大的批量凸显边界: 当日 3000 起入 12 (全在 [2800,3400) x0.2) = floor(2.4)=2; 当日 3800 起入 12 = 0。
        long midSegment = JobXpCurve.applyDailyDecay(3_000L, 12L);
        long lastSegment = JobXpCurve.applyDailyDecay(3_800L, 12L);
        helper.assertTrue(midSegment == 2L, "12 raw at dailyXp 3000 (x0.2) -> 2 effective");
        helper.assertTrue(lastSegment == 0L, "12 raw at dailyXp 3800 (x0.02) -> floor(0.24) = 0 effective (hard cap)");
        helper.assertTrue(midSegment > lastSegment,
                "crossing into the last decay segment strictly reduces effective xp per harvest");
        helper.succeed();
    }

    // ============================================================
    // NPC 小麦动态收购价 (第八节方案4 — 与经验衰减独立)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void wheatBuybackDecay(GameTestHelper helper) {
        long base = FarmerConstants.WHEAT_BASE_PRICE; // 1
        int cap = FarmerConstants.WHEAT_DAILY_SOFTCAP; // 2160
        // softCap 内全价: 第 1 株与第 cap 株均 = basePrice。
        helper.assertTrue(FarmerWheatBuyback.wheatBuyPrice(1, base) == base, "first wheat at full base price");
        helper.assertTrue(FarmerWheatBuyback.wheatBuyPrice(cap, base) == base, "wheat at softCap still full price");
        // 超 softCap 衰减: 第 cap+1 株价 = floor(base * 0.97^1)。base=1 时 floor(0.97)=0 -> 触地板比例。
        // 用更大 basePrice 校验衰减形状 (与曲线无关于 base 的比例一致): base=1000。
        long b = 1000L;
        helper.assertTrue(FarmerWheatBuyback.wheatBuyPrice(cap, b) == 1000L, "at softCap full price (base 1000)");
        helper.assertTrue(FarmerWheatBuyback.wheatBuyPrice(cap + 1, b) == (long) Math.floor(1000 * 0.97D),
                "at softCap+1 price = floor(base * 0.97^1) = 970");
        helper.assertTrue(FarmerWheatBuyback.wheatBuyPrice(cap + 2, b) == (long) Math.floor(1000 * Math.pow(0.97D, 2)),
                "at softCap+2 price = floor(base * 0.97^2)");
        // 地板: 大量超出后价不低于 base * floorRatio (0.01, 已对齐 EconomyConstants.ECONOMY_PRICE_FLOOR_RATIO 单一真源)。
        long deepPrice = FarmerWheatBuyback.wheatBuyPrice(cap + 100000, b);
        helper.assertTrue(deepPrice == (long) Math.floor(1000 * FarmerConstants.WHEAT_PRICE_FLOOR_RATIO),
                "deep over-cap price floors at base * 0.01 = 10 (floor ratio now references the economy single source)");
        helper.assertTrue(deepPrice == 10L,
                "floor ratio aligned to 1%: floor(1000 * 0.01) = 10 (was 250 under the pre-migration 0.25 drift)");
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void wheatBuybackTotalIsContinuous(GameTestHelper helper) {
        long b = 1000L;
        int cap = FarmerConstants.WHEAT_DAILY_SOFTCAP;
        // 跨 softCap 边界逐株求和 = 各株单价之和 (连续, 无跳变)。卖 3 株, 起点 cap-1:
        // 第 cap 株 full(1000) + 第 cap+1 株 floor(970) + 第 cap+2 株 floor(940.9)=940 = 1000+970+940 = 2910。
        long total = FarmerWheatBuyback.totalBuyPrice(cap - 1, 3, b);
        long expected = FarmerWheatBuyback.wheatBuyPrice(cap, b)
                + FarmerWheatBuyback.wheatBuyPrice(cap + 1, b)
                + FarmerWheatBuyback.wheatBuyPrice(cap + 2, b);
        helper.assertTrue(total == expected, "batch total equals per-wheat sum across softCap boundary (continuous)");
        helper.assertTrue(total == 2910L, "3 wheat from cap-1: 1000 + 970 + 940 = 2910");
        helper.succeed();
    }

    // ============================================================
    // 五档耕地参数表自洽 (表B)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void tierParamsTableB(GameTestHelper helper) {
        // 解锁等级: 每两级一档 (表B / 表A)。
        helper.assertTrue(FarmerTier.LOW.unlockLevel() == 1, "LOW unlocks L1");
        helper.assertTrue(FarmerTier.MEDIUM.unlockLevel() == 3, "MEDIUM unlocks L3");
        helper.assertTrue(FarmerTier.HIGH.unlockLevel() == 5, "HIGH unlocks L5");
        helper.assertTrue(FarmerTier.PREMIUM.unlockLevel() == 7, "PREMIUM unlocks L7");
        helper.assertTrue(FarmerTier.SUPREME.unlockLevel() == 9, "SUPREME unlocks L9");
        // 产量: 2/3/4/5/6 (表B 每次产量)。
        helper.assertTrue(FarmerTier.LOW.yieldPerHarvest() == 2, "LOW yield 2");
        helper.assertTrue(FarmerTier.SUPREME.yieldPerHarvest() == 6, "SUPREME yield 6");
        // 成长间隔 tick: 低 10min = 12000 tick; 超凡 4min = 4800 tick。
        helper.assertTrue(FarmerTier.LOW.growthIntervalTicks() == 10L * 60L * 20L, "LOW grow interval = 12000 ticks");
        helper.assertTrue(FarmerTier.SUPREME.growthIntervalTicks() == 4L * 60L * 20L, "SUPREME grow interval = 4800 ticks");
        // 单作物经验固定 2 (表B 主方案)。
        helper.assertTrue(FarmerConstants.SINGLE_CROP_XP == 2, "single crop xp fixed at 2 (table B main plan)");
        helper.succeed();
    }

    // ============================================================
    // 档位化成长速率: 期望成熟 tick 命中表B 间隔 (farmer-01 多阶推进回归锚)
    // ============================================================

    /** 作物最大成长阶 (= 原版 CropBlock.getMaxAge() = 7; 表B 折算每阶段期望 tick 的分母)。 */
    private static final int CROP_MAX_AGE = 7;

    /** 默认 randomTickSpeed (原版 gamerule 默认 3; 表B 成长间隔即按此默认折算)。 */
    private static final int DEFAULT_RANDOM_TICK_SPEED = 3;

    /** 模拟整株成熟周期的样本数 (10 万株, 均值标准误 < 3 tick, 远小于本组断言的 1% 容差)。 */
    private static final int MATURITY_SAMPLES = 100_000;

    /** 一现实小时的游戏 tick 数 (3600 秒 × 20 tick; 把模拟出的成熟周期折成表1 的每小时产量)。 */
    private static final double TICKS_PER_HOUR = 3600.0D * FarmerConstants.TICKS_PER_SECOND;

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void growthRateHitsTableBInterval(GameTestHelper helper) {
        // 表B 的成长间隔是"种下到首次成熟的平均等待", 故按 randomTick 的真实语义 (sampleStageAdvance + 成熟截断)
        // 模拟整株周期再与该档 growthIntervalTicks 对表 (低 12000 / 中 9600 / 高 7200 / 极品 6000 / 超凡 4800)。
        // 标定退回不计末步余数的名义式时, 三高档分别慢到约 7454 / 6327 / 5462 tick (+3.5% / +5.5% / +13.8%), 越界即挂。
        double[] stagesPerTick = new double[FarmerTier.values().length];
        double[] maturityTicks = new double[FarmerTier.values().length];
        for (FarmerTier tier : FarmerTier.values()) {
            double e = FarmerCropBlock.expectedStagesPerRandomTick(tier, DEFAULT_RANDOM_TICK_SPEED, CROP_MAX_AGE);
            double simulated = simulatedMaturityTicks(e, 0xC7060000L + tier.ordinal(), MATURITY_SAMPLES);
            stagesPerTick[tier.ordinal()] = e;
            maturityTicks[tier.ordinal()] = simulated;
            long target = tier.growthIntervalTicks();
            double relativeError = Math.abs(simulated - target) / target;
            helper.assertTrue(relativeError < 0.01D,
                    tier.id() + " simulated maturity " + simulated + " ticks must hit table B " + target
                            + " ticks (relative error " + relativeError + " < 1%)");
        }

        // 三高档 (6/5/4min) 的每刻期望推进阶数必须 > 1 (多阶推进区), 且彼此严格不同 ——
        // 这正是旧"钳到 1.0 单阶推进"会塌缩掉的差异 (三档同退化为每刻恰一阶 -> 同 ~9557 tick)。
        double eHigh = stagesPerTick[FarmerTier.HIGH.ordinal()];
        double ePremium = stagesPerTick[FarmerTier.PREMIUM.ordinal()];
        double eSupreme = stagesPerTick[FarmerTier.SUPREME.ordinal()];
        helper.assertTrue(eHigh > 1.0D, "HIGH advances >1 stage per random tick (got " + eHigh + ")");
        helper.assertTrue(ePremium > 1.0D, "PREMIUM advances >1 stage per random tick (got " + ePremium + ")");
        helper.assertTrue(eSupreme > 1.0D, "SUPREME advances >1 stage per random tick (got " + eSupreme + ")");
        // 严格单调递增且间距显著 (>0.2 阶/刻), 证明三档未塌缩成同值。
        helper.assertTrue(ePremium - eHigh > 0.2D,
                "PREMIUM stages/tick (" + ePremium + ") strictly exceeds HIGH (" + eHigh + ") by >0.2");
        helper.assertTrue(eSupreme - ePremium > 0.2D,
                "SUPREME stages/tick (" + eSupreme + ") strictly exceeds PREMIUM (" + ePremium + ") by >0.2");

        // 对应成熟 tick 必须显著不同 (高 7200 / 极品 6000 / 超凡 4800, 两两差 >= 1000 tick), 不再塌缩同 ~7.96min。
        double matHigh = maturityTicks[FarmerTier.HIGH.ordinal()];
        double matPremium = maturityTicks[FarmerTier.PREMIUM.ordinal()];
        double matSupreme = maturityTicks[FarmerTier.SUPREME.ordinal()];
        helper.assertTrue(matHigh - matPremium > 1000.0D,
                "HIGH maturity " + matHigh + " strictly slower than PREMIUM " + matPremium + " by >1000 ticks");
        helper.assertTrue(matPremium - matSupreme > 1000.0D,
                "PREMIUM maturity " + matPremium + " strictly slower than SUPREME " + matSupreme + " by >1000 ticks");
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void publishedWheatPerHourMatchesSimulatedGrowth(GameTestHelper helper) {
        // 对外公布的吞吐 (tooltip / farmer crops / 面板均取 FarmerCropTable) 必须与实际成熟节奏一致:
        // 超凡 90 麦/块/时 (表1)。名义式标定下超凡实测只有 79.09 麦/时, 缺口 12.1%, 此断言即挂。
        for (FarmerTier tier : FarmerTier.values()) {
            double e = FarmerCropBlock.expectedStagesPerRandomTick(tier, DEFAULT_RANDOM_TICK_SPEED, CROP_MAX_AGE);
            double maturityTicks = simulatedMaturityTicks(e, 0xF00D0000L + tier.ordinal(), MATURITY_SAMPLES);
            double simulatedWheatPerHour = TICKS_PER_HOUR / maturityTicks * tier.yieldPerHarvest();
            double published = FarmerCropTable.row(tier).farmerWheatPerHour();
            double relativeError = Math.abs(simulatedWheatPerHour - published) / published;
            helper.assertTrue(relativeError < 0.01D,
                    tier.id() + " simulated " + simulatedWheatPerHour + " wheat/hour must match published "
                            + published + " (relative error " + relativeError + " < 1%)");
        }
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void multiStageSamplerMeanEqualsExpectedStages(GameTestHelper helper) {
        // 采样器实现 E 的证明 (drive randomTick 的真函数): 超凡按首次到达标定后 E ~ 2.198, 对 sampleStageAdvance
        // 重复采样, 经验均值必须收敛到 E (容差 0.05)。旧"单刻最多推一阶"实现均值 <= 1.0, 远超容差 -> 此断言挂。
        double eSupreme = FarmerCropBlock.expectedStagesPerRandomTick(FarmerTier.SUPREME, DEFAULT_RANDOM_TICK_SPEED, CROP_MAX_AGE);
        RandomSource rng = RandomSource.create(0xFA12E501L);
        int samples = 200_000;
        long totalStages = 0L;
        int sawThreeStages = 0; // 必须出现"单刻推进 3 阶"的事件 (整数部分 2 + 概率多推一阶), 证明确实多阶。
        for (int i = 0; i < samples; i++) {
            int adv = FarmerCropBlock.sampleStageAdvance(eSupreme, rng);
            helper.assertTrue(adv >= 2 && adv <= 3,
                    "SUPREME per-tick advance in {2,3} (E~2.198), got " + adv);
            totalStages += adv;
            if (adv == 3) {
                sawThreeStages++;
            }
        }
        double mean = (double) totalStages / samples;
        helper.assertTrue(Math.abs(mean - eSupreme) < 0.05D,
                "sampler empirical mean " + mean + " converges to E=" + eSupreme + " (within 0.05)");
        helper.assertTrue(sawThreeStages > 0,
                "SUPREME multi-stage path actually advances 3 stages in a single tick at least once");

        // 低档 (E < 1) 退化为零或一阶, 均值仍收敛到该档 E (< 1)。
        double eLow = FarmerCropBlock.expectedStagesPerRandomTick(FarmerTier.LOW, DEFAULT_RANDOM_TICK_SPEED, CROP_MAX_AGE);
        helper.assertTrue(eLow < 1.0D, "LOW advances <1 stage per random tick (got " + eLow + ")");
        RandomSource rngLow = RandomSource.create(0x10E12L);
        long totalLow = 0L;
        for (int i = 0; i < samples; i++) {
            int adv = FarmerCropBlock.sampleStageAdvance(eLow, rngLow);
            helper.assertTrue(adv == 0 || adv == 1, "LOW per-tick advance in {0,1} (E<1), got " + adv);
            totalLow += adv;
        }
        double meanLow = (double) totalLow / samples;
        helper.assertTrue(Math.abs(meanLow - eLow) < 0.05D,
                "LOW sampler mean " + meanLow + " converges to E=" + eLow + " (within 0.05)");
        helper.succeed();
    }

    /**
     * 按 randomTick 的真实语义蒙特卡洛模拟"种下到首次成熟"的平均等待 tick: 每刻用生产侧的
     * {@link FarmerCropBlock#sampleStageAdvance} 取推进阶数, 并照抄 age 封顶 maxAge 的截断 (跨成熟的余数被丢弃),
     * 数够到达 maxAge 用掉的随机刻次数。折算成游戏 tick 用 Wald 恒等式: 平均等待 = 平均随机刻次数 × 4096 /
     * randomTickSpeed (随机刻间隔与推进量独立)。
     *
     * 不复用生产侧任何解析式 (原先的 maturityTicksFromExpectedStages 是标定式的代数反函数, 断言恒真, 与截断无关);
     * 标定退回不计末步余数的名义式时, 这里数出的次数会如实变多。
     */
    private static double simulatedMaturityTicks(double stagesPerRandomTick, long seed, int samples) {
        RandomSource rng = RandomSource.create(seed);
        long totalRandomTicks = 0L;
        for (int i = 0; i < samples; i++) {
            int age = 0;
            while (age < CROP_MAX_AGE) {
                age = Math.min(age + FarmerCropBlock.sampleStageAdvance(stagesPerRandomTick, rng), CROP_MAX_AGE);
                totalRandomTicks++;
            }
        }
        return (double) totalRandomTicks / samples * (4096.0D / DEFAULT_RANDOM_TICK_SPEED);
    }

    // ============================================================
    // 当日卖菜株数持久层 (FarmerSavedData: 仅株数 + 日戳, UTC 翻日整条清; 每日信用点 cap 已收敛进货币层)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void wheatSaleRecordAccumulatesWithinDay(GameTestHelper helper) {
        FarmerSavedData data = new FarmerSavedData();
        java.util.UUID p = new java.util.UUID(0xF1L, 0xA1L);
        long day = 100L;
        // 同一日内多次记账累加株数 (供收购曲线定位边际单价档)。
        data.recordWheatSale(p, 50, day);
        data.recordWheatSale(p, 30, day);
        helper.assertTrue(data.wheatSoldToday(p, day) == 80, "same-day sold count accumulates to 50+30=80");
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void wheatSaleRolloverClearsCount(GameTestHelper helper) {
        FarmerSavedData data = new FarmerSavedData();
        java.util.UUID p = new java.util.UUID(0xF2L, 0xB2L);
        data.recordWheatSale(p, 100, 200L);
        helper.assertTrue(data.wheatSoldToday(p, 200L) == 100, "day 200 sold = 100");
        // 翻到下一日: 读取即整条清零 (株数归 0, 不留孤儿残值)。
        helper.assertTrue(data.wheatSoldToday(p, 201L) == 0, "day 201 sold rolls over to 0");
        // 翻日后再记账从新一日 0 起累加 (不继承旧日)。
        data.recordWheatSale(p, 5, 201L);
        helper.assertTrue(data.wheatSoldToday(p, 201L) == 5, "day 201 fresh accumulation = 5");
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void wheatSaleRolloverRemovesOrphanEntry(GameTestHelper helper) {
        FarmerSavedData data = new FarmerSavedData();
        java.util.UUID p = new java.util.UUID(0xF3L, 0xC3L);
        data.recordWheatSale(p, 10, 300L);
        // 翻日读取触发整条丢弃 (无孤儿日戳滞留); 落盘后重载该玩家应无任何卖菜记录。
        helper.assertTrue(data.wheatSoldToday(p, 301L) == 0, "rolled-over day reads 0 sold");
        net.minecraft.nbt.CompoundTag saved = data.save(new net.minecraft.nbt.CompoundTag());
        FarmerSavedData reloaded = FarmerSavedData.load(saved);
        helper.assertTrue(reloaded.wheatSoldToday(p, 301L) == 0,
                "reloaded data has no orphan stamp: rolled-over entry was removed before save");
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void wheatSaleRecordRoundTrips(GameTestHelper helper) {
        FarmerSavedData data = new FarmerSavedData();
        java.util.UUID p = new java.util.UUID(0xF4L, 0xD4L);
        data.recordWheatSale(p, 2200, 400L); // 株数超 cap。
        net.minecraft.nbt.CompoundTag saved = data.save(new net.minecraft.nbt.CompoundTag());
        FarmerSavedData reloaded = FarmerSavedData.load(saved);
        helper.assertTrue(reloaded.wheatSoldToday(p, 400L) == 2200, "sold count survives save/load round-trip");
        helper.succeed();
    }

    // ============================================================
    // 卖菜端到端: 触发点可达 (Critical 1) + 经 EconomyServices 定位器真发币 (Critical 2) + 并入全服每日
    // 信用点 faucet 软上限 (Major)。经济门面注册进 EconomyServices 定位器后, FarmerWheatSellService.sell
    // 必须真扣库存小麦、真增当日卖出株数、经 grantDaily 真入账。删任一修复测试必挂 (见各断言注释)。
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void sellGrantsCreditsAndDecrementsInventory(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        player.getInventory().clearContent();
        // 精通门前置: 卖家须达农夫 SELL_MIN_MASTERY_LEVEL(2)。等级写玩家真实 capability, 不换 JobServices 门面替身 ——
        // 替身只挡得住"读定位器"这一条路径, 生产侧一旦像收获那样改读 FarmerExperience.level 就会绕开它, 用例
        // 退化成恒真 (与下方档位门那条踩的是同一个坑)。真 capability 是两条读法共同的底, 换哪条都测得准。
        // 写在换入经济门面之前: 它可能抛 (capability 未挂), 夹在换入与 try 之间会让内存门面漏在定位器里。
        setFarmerLevel(player, FarmerConstants.SELL_MIN_MASTERY_LEVEL);
        IEconomyService prev = currentEconomy();
        EconomyLedger ledger = registerFreshEconomy();
        try {
            // 给 100 株 mod 小麦 (远低于收购 softCap 2160, 故全价 base=1 -> 毛收 100)。
            int amount = 100;
            long today = FarmerClock.currentUtcDayStamp();
            FarmerSavedData data = FarmerSavedData.get(player.server.overworld());
            int soldBefore = data.wheatSoldToday(player.getUUID(), today); // 基线 (共享持久层, 取增量防跨测试串扰)。
            player.getInventory().add(new ItemStack(FarmerItems.FARMER_WHEAT.get(), amount));

            FarmerWheatSellService.SellResult result = FarmerWheatSellService.sell(player, amount);

            // 触发点可达且经济已注册 -> 非 offline (删 /farmer sell 触发点或回退 isBound 死 seam 即 offline, 此断言挂)。
            helper.assertFalse(result.economyOffline(),
                    "sell with registered economy must not be offline (trigger point + locator wired)");
            helper.assertTrue(result.soldCount() == amount,
                    "sell removes all " + amount + " wheat, got soldCount=" + result.soldCount());

            // 库存小麦清零 (先扣后发, 真扣物品)。
            int leftover = player.getInventory().clearOrCountMatchingItems(
                    s -> s.is(FarmerItems.FARMER_WHEAT.get()), 0, new net.minecraft.world.SimpleContainer(0));
            helper.assertTrue(leftover == 0, "inventory mod wheat decremented to 0 after sale, got " + leftover);

            // 当日卖出株数 += amount (收购曲线计数真增; 取增量, 不依赖共享持久层的绝对值)。
            int soldAfter = data.wheatSoldToday(player.getUUID(), today);
            helper.assertTrue(soldAfter - soldBefore == amount,
                    "wheatSoldToday increased by exactly " + amount + " after sale, delta="
                            + (soldAfter - soldBefore));

            // 经 EconomyServices 定位器真入账 (删定位器调用或回退死 seam -> grant 不发生, 余额 0, 此断言挂)。
            // base=1, 全在收购 softCap(2160 株) 内 -> 毛收 100; 主闸首档 [0,60000) 系数 1.0 -> 全额入账 100
            // (第十一章: 统一 60000 档 / 0.6 衰减; 100 远在首档内不触衰减, carry 池 0.0+100.0=100.0 落整 100 留 0.0)。
            helper.assertTrue(result.creditsGranted() == 100L,
                    "100 wheat at base 1, faucet band 0 (cumulative raw 0..100 < 60000 tier) grants full 100 credits, got "
                            + result.creditsGranted());
            helper.assertTrue(ledger.balance(player.getUUID(), Currency.CREDIT) == 100L,
                    "wallet credit balance reflects the granted 100 via the economy locator");
            helper.succeed();
        } finally {
            restoreEconomy(prev);
        }
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void sellChargesTheOldestWheatFirst(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        player.getInventory().clearContent();
        setFarmerLevel(player, FarmerConstants.SELL_MIN_MASTERY_LEVEL);
        IEconomyService prev = currentEconomy();
        registerFreshEconomy();
        try {
            long nowMinute = com.miningdim.freshness.FreshnessClockData.nowMinute(player.serverLevel());
            ItemStack old = new ItemStack(FarmerItems.FARMER_WHEAT.get(), 20);
            com.miningdim.freshness.FreshnessData.stampAt(old, nowMinute - 100L * 60L, 0);   // 100 小时前收的
            ItemStack justHarvested = new ItemStack(FarmerItems.FARMER_WHEAT.get(), 20);
            com.miningdim.freshness.FreshnessData.stamp(justHarvested, nowMinute);
            player.getInventory().setItem(9, old);
            player.getInventory().setItem(10, justHarvested);

            FarmerWheatSellService.SellResult result = FarmerWheatSellService.sell(player, 5);

            helper.assertTrue(result.soldCount() == 5, "卖掉 5 株, 实得 " + result.soldCount());
            helper.assertTrue(player.getInventory().getItem(9).getCount() == 15,
                    "先扣最老的那一堆 (20 → 15), 实得 " + player.getInventory().getItem(9).getCount());
            helper.assertTrue(player.getInventory().getItem(10).getCount() == 20,
                    "刚收的那一堆一点没动, 实得 " + player.getInventory().getItem(10).getCount());
            helper.succeed();
        } finally {
            restoreEconomy(prev);
        }
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void sellSettlesTheInventoryBeforeCounting(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        player.getInventory().clearContent();
        setFarmerLevel(player, FarmerConstants.SELL_MIN_MASTERY_LEVEL);
        IEconomyService prev = currentEconomy();
        registerFreshEconomy();
        try {
            // 没盖章的 10 株: 卖之前那一步结算要先把它们盖上章 (规格「卖麦: 先结算背包再计数」)。
            ItemStack loose = new ItemStack(FarmerItems.FARMER_WHEAT.get(), 10);
            player.getInventory().setItem(9, loose);
            helper.assertTrue(!com.miningdim.freshness.FreshnessData.isStamped(loose), "夹具: 一开始没有章");

            FarmerWheatSellService.SellResult result = FarmerWheatSellService.sell(player, 4);

            helper.assertTrue(result.soldCount() == 4, "卖掉 4 株, 实得 " + result.soldCount());
            ItemStack kept = player.getInventory().getItem(9);
            helper.assertTrue(kept.getCount() == 6, "剩下的 6 株还在, 实得 " + kept.getCount());
            helper.assertTrue(com.miningdim.freshness.FreshnessData.isStamped(kept),
                    "结算过的那一批必须有章 (没盖章的货会被后来的观察点当成新货重新起算)");
            helper.succeed();
        } finally {
            restoreEconomy(prev);
        }
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void sellWhenEconomyUnregisteredIsOffline(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        player.getInventory().clearContent();
        IEconomyService prev = currentEconomy();
        EconomyServices.reset(); // 确保未注册 (定位器空 -> sell 应判 offline, 不扣不发)。
        try {
            player.getInventory().add(new ItemStack(FarmerItems.FARMER_WHEAT.get(), 10));

            FarmerWheatSellService.SellResult result = FarmerWheatSellService.sell(player, 10);

            // 未注册经济 -> offline, 不扣物品 (回退为 "未注册仍发币" 或抛 IllegalStateException 此断言挂)。
            helper.assertTrue(result.economyOffline(),
                    "sell with no registered economy must return offline (isRegistered gate)");
            helper.assertTrue(result.soldCount() == 0, "offline sale removes nothing");
            helper.assertTrue(result.creditsGranted() == 0L, "offline sale grants nothing");
            int kept = player.getInventory().clearOrCountMatchingItems(
                    s -> s.is(FarmerItems.FARMER_WHEAT.get()), 0, new net.minecraft.world.SimpleContainer(0));
            helper.assertTrue(kept == 10, "offline sale keeps all 10 wheat in inventory, got " + kept);
            helper.succeed();
        } finally {
            restoreEconomy(prev);
        }
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void sellSharesPerPlayerDailyFaucetCapWithOtherFaucets(GameTestHelper helper) {
        // Major (第十一章决策 3/4): 卖菜与卖矿并入全服每人每日统一信用点衰减主闸 —— 同一 faucetKey (credit_faucet)、
        // 同一 60000 档值。主闸把衰减档划在"当日累计原始毛收入"轴上, 第 k 档系数 = max(0.01, 0.6^k)。
        // 本测先用同一 key 把累计原始毛收入推进满两整档 (模拟矿工卖矿先撞两档), 再卖菜: 卖菜落进第 2 档 (x0.36),
        // 证明它读的是共享 (player,key) 累计计数器而非农夫私有上限, 且系数是主闸的 0.6 几何衰减 (非逐矿 0.97)。
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        player.getInventory().clearContent();
        // 精通门前置: 直接把等级写进玩家真实 capability 让卖家过农夫售卖门 (本测聚焦 faucet 共享, 非门控)。
        // 写在换入经济门面之前, 换入之后紧跟 try。
        setFarmerLevel(player, FarmerConstants.SELL_MIN_MASTERY_LEVEL);
        IEconomyService prev = currentEconomy();
        EconomyLedger ledger = registerFreshEconomy();
        try {
            long tier = FarmerConstants.DAILY_CREDIT_FAUCET_CAP;            // 60000 (= 全服统一主闸档值)
            String sharedKey = FarmerConstants.WHEAT_SELL_FAUCET_KEY;       // credit_faucet
            // 卖菜键/档值就是全服唯一真源 (回退到农夫私有字面量/旧 2160 株档此处即挂)。
            helper.assertTrue(tier == EconomyConstants.GLOBAL_DAILY_CREDIT_FAUCET_TIER && tier == 60000L,
                    "wheat faucet tier IS the global 60000 tier, got " + tier);
            helper.assertTrue(sharedKey.equals(EconomyConstants.GLOBAL_DAILY_CREDIT_FAUCET_KEY),
                    "wheat faucet key IS the shared credit_faucet key, got " + sharedKey);

            // 另一 faucet (如矿工卖矿) 先用同一 key 发两笔, 各 60000 原始毛收入, 把累计原始毛收入推进到 120000 (= 2 整档)。
            // 第 0 档系数 1.0 全额 60000; 第 1 档系数 0.6 整档 -> 60000*0.6 = 36000 (无小数, carry 始终 0)。
            long band0 = EconomyServices.economyService().grantDaily(player, tier, sharedKey, tier);
            long band1 = EconomyServices.economyService().grantDaily(player, tier, sharedKey, tier);
            helper.assertTrue(band0 == 60000L, "band 0 full ratio 1.0: 60000 raw -> 60000 (got " + band0 + ")");
            helper.assertTrue(band1 == 36000L,
                    "band 1 ratio 0.6 (cumulative raw 60000..120000): 60000 raw -> 36000 (got " + band1 + ")");

            // 卖 100 株小麦: 共享累计原始毛收入 = 120000, 本批毛收 100 全落第 2 档 (raw 120000..120100, tier=120000/60000=2),
            // 系数 0.6^2 = 0.36 -> 精确实发 100*0.36 = 36.0, carry 池 0.0+36.0 -> 落整 36 留 0.0。
            // 株档 softCap 独立: 100 株远在 WHEAT_DAILY_SOFTCAP(2160 株) 内, 收购曲线全价 -> 毛收 gross = 100,
            // 不受 CP 主闸已深入第 2 档影响 (两条曲线不同量纲, 互不串扰)。
            helper.assertTrue(FarmerConstants.WHEAT_DAILY_SOFTCAP == 2160,
                    "buyback softcap stays 2160 株, decoupled from the 60000 CP faucet tier");
            helper.assertTrue(FarmerWheatBuyback.totalBuyPrice(0, 100, FarmerConstants.WHEAT_BASE_PRICE) == 100L,
                    "100 wheat within 2160-株 softcap is full base price, gross=100 (株 softcap not yet triggered)");

            int amount = 100;
            player.getInventory().add(new ItemStack(FarmerItems.FARMER_WHEAT.get(), amount));
            FarmerWheatSellService.SellResult result = FarmerWheatSellService.sell(player, amount);

            helper.assertTrue(result.soldCount() == amount, "all 100 wheat sold");
            // 主闸第 2 档 x0.36 -> floor(100*0.36)=36。若卖菜走农夫私有/独立上限 (回退), 它读不到矿工已推进的累计原始毛收入,
            // 会落第 0 档全额 100, 此断言挂 (区分共享主闸 vs 私有上限的判定锚)。同时 36 != floor(100*0.97)=97 区分 0.6 主闸 vs 0.97 逐矿。
            helper.assertTrue(result.creditsGranted() == 36L,
                    "wheat sale shares the cumulative faucet axis at band 2 (0.6^2=0.36): floor(100*0.36)=36, got "
                            + result.creditsGranted());

            // 账本余额 = 三笔实发之和 (共享同一玩家钱包同一主闸): 60000 + 36000 + 36 = 96036。
            long expectedBalance = band0 + band1 + 36L; // 96036
            helper.assertTrue(ledger.balance(player.getUUID(), Currency.CREDIT) == 96036L
                            && ledger.balance(player.getUUID(), Currency.CREDIT) == expectedBalance,
                    "wallet = sum of all post-decay grants on the shared per-player faucet band = 96036, got "
                            + ledger.balance(player.getUUID(), Currency.CREDIT));
            helper.succeed();
        } finally {
            restoreEconomy(prev);
        }
    }

    // ============================================================
    // 精通等级门 (反洗钱): 未达 SELL_MIN_MASTERY_LEVEL 的白板玩家不得套现 (economy-laundering-vulnerability 农夫实例)。
    // 经济已注册且持有小麦时门控是唯一拦截: 删 sell() 里的 level 门则 belowMastery 变 false + 真扣真发, 本测必挂。
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void sellBelowMasteryLevelIsRejected(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        player.getInventory().clearContent();
        // 白板农夫 (从没升过级) 应被精通门 (>=2) 拒绝。等级显式写进真实 capability 而不是靠 mock 玩家默认恰好
        // 是 L1 —— 默认值只是巧合, 一旦默认值变了这条用例会静默失去它要测的那个输入。
        // 写在换入经济门面之前, 换入之后紧跟 try。
        setFarmerLevel(player, JobXpCurve.MIN_LEVEL);
        IEconomyService prev = currentEconomy();
        EconomyLedger ledger = registerFreshEconomy();
        try {
            player.getInventory().add(new ItemStack(FarmerItems.FARMER_WHEAT.get(), 50));
            long today = FarmerClock.currentUtcDayStamp();
            FarmerSavedData data = FarmerSavedData.get(player.server.overworld());
            int soldBefore = data.wheatSoldToday(player.getUUID(), today);

            FarmerWheatSellService.SellResult result = FarmerWheatSellService.sell(player, 50);

            // 精通不足 -> belowMastery 分派 (非 offline 非成功), 零副作用。
            helper.assertTrue(result.belowMastery(),
                    "L1 (below mastery 2) seller is rejected via the belowMastery gate");
            helper.assertFalse(result.economyOffline(),
                    "belowMastery is not conflated with offline (economy IS registered here)");
            helper.assertTrue(result.soldCount() == 0 && result.creditsGranted() == 0L,
                    "rejected sale removes nothing and grants nothing");
            int kept = player.getInventory().clearOrCountMatchingItems(
                    s -> s.is(FarmerItems.FARMER_WHEAT.get()), 0, new net.minecraft.world.SimpleContainer(0));
            helper.assertTrue(kept == 50, "below-mastery rejection keeps all 50 wheat (no charge before the gate), got " + kept);
            helper.assertTrue(data.wheatSoldToday(player.getUUID(), today) - soldBefore == 0,
                    "below-mastery rejection does not advance the daily sold count");
            helper.assertTrue(ledger.balance(player.getUUID(), Currency.CREDIT) == 0L,
                    "below-mastery rejection grants no credits");

            // 对照: 同一玩家升到 L2 即可正常卖 (证明拦截确由精通门, 非其它原因)。
            setFarmerLevel(player, FarmerConstants.SELL_MIN_MASTERY_LEVEL);
            FarmerWheatSellService.SellResult ok = FarmerWheatSellService.sell(player, 50);
            helper.assertFalse(ok.belowMastery(), "L2 seller passes the mastery gate");
            helper.assertTrue(ok.soldCount() == 50, "L2 seller sells all 50 wheat once mastery is met");
            helper.succeed();
        } finally {
            restoreEconomy(prev);
        }
    }

    // ============================================================
    // 事件订阅方法端到端 (审计: 4 个 @SubscribeEvent 方法本体此前无端到端触发, 仅测了它们委派的纯函数)。
    // 用 MockGameTestPlayers 真玩家 + helper 世界真放方块 + 真构造 Forge 事件对象直调方法本体 (与 EconomyGameTests
    // 构造 BlockEvent.BreakEvent 直调 recordAndSettleBreak 同范式)。
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void onCropHarvestedSettlesXpForMatureModCrop(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        FarmerSystem sys = new FarmerSystem();
        BlockPos farmlandRel = new BlockPos(0, 1, 0);
        BlockPos cropRel = new BlockPos(0, 2, 0); // 其 below == farmlandRel。
        BlockPos cropAbs = helper.absolutePos(cropRel);
        FarmerCropBlock cropBlock = (FarmerCropBlock) FarmerBlocks.FARMER_CROP.get();
        BlockState matureCrop = cropBlock.getStateForAge(cropBlock.getMaxAge());
        long xpBefore = ExperienceServices.experienceService()
                .snapshot(player, FarmerExperience.TRACK_ID).totalXp();
        // 迁到经验路由后, "这笔经验发给了谁" 不再由替身的 lastJob 记录, 只能靠邻居轨道对照。取矿工作参照:
        // 轨道选错 (例如误用 legacySource 或写死别的 JobId) 时农夫轨道不涨, 矿工轨道反而涨, 两条断言同时挂。
        ResourceLocation minerTrack = JobExperienceTracks.track(JobId.MINER);
        long minerBefore = ExperienceServices.experienceService()
                .snapshot(player, minerTrack).totalXp();

        // 成熟 mod 作物 + 下方 LOW mod 耕地 -> 通过全服经验路由结算 4 点 FARMER 经验
        // (手算: SINGLE_CROP_XP(2) x LOW 对 L1 玩家的产量 2 = 4 原始; 当日 0 起落表C 首段 x1.0 -> 4 有效)。
        helper.setBlock(farmlandRel, FarmerBlocks.farmland(FarmerTier.LOW).get());
        helper.setBlock(cropRel, matureCrop);
        sys.onCropHarvested(new BlockEvent.BreakEvent(helper.getLevel(), cropAbs, matureCrop, player));
        long xpAfterMature = ExperienceServices.experienceService()
                .snapshot(player, FarmerExperience.TRACK_ID).totalXp();
        helper.assertTrue(xpAfterMature - xpBefore == 4L,
                "mature mod crop over LOW mod farmland settles exactly 4 FARMER XP through wok-experience");
        helper.assertTrue(ExperienceServices.experienceService()
                        .snapshot(player, minerTrack).totalXp() == minerBefore,
                "收获经验只能落农夫轨道, 矿工轨道必须纹丝不动");

        // 未成熟作物 (age 0) 破坏: 不结算 (第十章只认成熟态)。
        sys.onCropHarvested(new BlockEvent.BreakEvent(
                helper.getLevel(), cropAbs, cropBlock.getStateForAge(0), player));
        helper.assertTrue(ExperienceServices.experienceService()
                        .snapshot(player, FarmerExperience.TRACK_ID).totalXp() == xpAfterMature,
                "immature mod crop break settles no xp");

        // 成熟 mod 作物但下方原版泥土 (tierBelow null): 不结算 (反扩建, 原版耕地上 mod 作物不产经验)。
        helper.setBlock(farmlandRel, Blocks.DIRT);
        sys.onCropHarvested(new BlockEvent.BreakEvent(helper.getLevel(), cropAbs, matureCrop, player));
        helper.assertTrue(ExperienceServices.experienceService()
                        .snapshot(player, FarmerExperience.TRACK_ID).totalXp() == xpAfterMature,
                "mature crop over vanilla dirt settles no xp (anti-sprawl)");

        // 非 mod 作物 (原版小麦) 破坏: 不结算 (只认 FarmerCropBlock)。
        sys.onCropHarvested(new BlockEvent.BreakEvent(
                helper.getLevel(), cropAbs, Blocks.WHEAT.defaultBlockState(), player));
        helper.assertTrue(ExperienceServices.experienceService()
                        .snapshot(player, FarmerExperience.TRACK_ID).totalXp() == xpAfterMature,
                "non-mod crop break settles no xp");
        helper.succeed();
    }

    /*
     * 原分支此处有 onFarmlandBrokenRecyclesPlacementCount 一例, 未随本次挑取带入: 它测的
     * FarmerSystem.onFarmlandBroken(BreakEvent) 与 FarmerSavedData.increment(UUID) 在 F025 之后都已不存在 ——
     * 耕地配额改按 (维度, 坐标) 记归属, 回收权唯一收在 FarmerFarmlandBlock.onRemove -> releaseFarmland。
     * 同一行为的覆盖已由本文件 F025 那一组 (claimFarmland/releaseFarmland/跨维度隔离/破坏者非放置者) 承接,
     * 且判据严于旧例 (旧例只数总量, 新例锁归属人与坐标)。
     */

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void onBonemealCanceledForModCropOnly(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        FarmerSystem sys = new FarmerSystem();
        FarmerCropBlock cropBlock = (FarmerCropBlock) FarmerBlocks.FARMER_CROP.get();
        BlockPos pos = helper.absolutePos(new BlockPos(0, 1, 0));

        // mod 作物: 骨粉事件被取消 (反作弊第十章)。
        BonemealEvent modEvent = new BonemealEvent(player, helper.getLevel(), pos,
                cropBlock.defaultBlockState(), new ItemStack(net.minecraft.world.item.Items.BONE_MEAL));
        sys.onBonemeal(modEvent);
        helper.assertTrue(modEvent.isCanceled(), "bonemeal on mod crop is canceled (anti-cheat ch.10)");

        // 原版小麦: 不取消 (守卫只认 FarmerCropBlock, 不干预原版作物)。
        BonemealEvent vanillaEvent = new BonemealEvent(player, helper.getLevel(), pos,
                Blocks.WHEAT.defaultBlockState(), new ItemStack(net.minecraft.world.item.Items.BONE_MEAL));
        sys.onBonemeal(vanillaEvent);
        helper.assertFalse(vanillaEvent.isCanceled(), "bonemeal on vanilla wheat is not canceled by the farmer guard");
        helper.succeed();
    }

    /**
     * 档位门的等级维度覆盖: 同一玩家在解锁线两侧各放一次 HIGH, 一拒一放。
     *
     * 等级只能写玩家真实 capability, 不能换 {@link JobServices} 门面替身: onFarmlandPlace 读的是
     * {@link FarmerExperience#level} -> 全服经验轨道 -> {@code JobFrameworkSystem} 构造期就捕获的那个
     * {@code JobServiceImpl} 实例, 整条路径不经过 JobServices 定位器, 换进去的替身一次也不会被调用
     * (旧写法 swapJob(FixedLevelJobService(1)) 早已失效, 只因 mock 玩家默认恰好 L1 才一直假绿)。
     */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void onFarmlandPlaceEnforcesTierGateAndCounts(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        FarmerSavedData data = FarmerSavedData.get(player.server.overworld());
        ResourceLocation dim = helper.getLevel().dimension().location();
        int before = data.placedCount(player.getUUID());
        BlockPos rel = new BlockPos(0, 1, 0);
        BlockPos abs = helper.absolutePos(rel);
        // 解锁对照组必须另占一格: claimFarmland 以 (维度, 坐标) 为键, 同坐标二次认领会先给旧 owner 减 1
        // 再给新 owner 加 1, 净增 0, 会把下方 "计数 +2" 的断言变成恒真假绿。
        BlockPos unlockedRel = new BlockPos(2, 1, 0);
        BlockPos unlockedAbs = helper.absolutePos(unlockedRel);

        try {
            setFarmerLevel(player, JobXpCurve.MIN_LEVEL);
            helper.assertTrue(FarmerExperience.level(player) == JobXpCurve.MIN_LEVEL,
                    "precondition: 等级必须经生产代码同一条读取路径生效, 实得 " + FarmerExperience.level(player));

            // L1 玩家放 HIGH 档 (解锁 L5): 档位未解锁 -> 事件取消 + 计数不变。
            helper.setBlock(rel, FarmerBlocks.farmland(FarmerTier.HIGH).get());
            BlockEvent.EntityPlaceEvent locked = new BlockEvent.EntityPlaceEvent(
                    BlockSnapshot.create(helper.getLevel().dimension(), helper.getLevel(), abs),
                    Blocks.AIR.defaultBlockState(), player);
            // 自证前置: 对 Player 实体, getPlacedBlock() 读 snapshot 当前方块 = 刚放的 HIGH mod 耕地。
            helper.assertTrue(locked.getPlacedBlock().getBlock() instanceof FarmerFarmlandBlock,
                    "precondition: EntityPlaceEvent.getPlacedBlock reads the live mod farmland for a player placer");
            new FarmerSystem().onFarmlandPlace(locked);
            helper.assertTrue(locked.isCanceled(), "L1 placing HIGH (unlocks at L5) is canceled by the tier gate");
            helper.assertTrue(data.placedCount(player.getUUID()) - before == 0, "tier-locked place does not count");

            // L1 玩家放 LOW 档 (已解锁, 未到上限): 允许 + 计数 +1。
            helper.setBlock(rel, FarmerBlocks.farmland(FarmerTier.LOW).get());
            BlockEvent.EntityPlaceEvent allowed = new BlockEvent.EntityPlaceEvent(
                    BlockSnapshot.create(helper.getLevel().dimension(), helper.getLevel(), abs),
                    Blocks.AIR.defaultBlockState(), player);
            new FarmerSystem().onFarmlandPlace(allowed);
            helper.assertFalse(allowed.isCanceled(), "L1 placing LOW (unlocked, under cap) is allowed");
            helper.assertTrue(data.placedCount(player.getUUID()) - before == 1, "allowed place increments the count by 1");

            // 同一玩家升到 HIGH 解锁线 (L5) 后重放 HIGH: 必须放行 + 再计一次数 + 登记归属。
            // 没有这条对照, 上面那条 "取消" 无法区分 "档位门按等级裁决" 与 "HIGH 档恒被拒"。
            setFarmerLevel(player, FarmerTier.HIGH.unlockLevel());
            helper.setBlock(unlockedRel, FarmerBlocks.farmland(FarmerTier.HIGH).get());
            BlockEvent.EntityPlaceEvent unlocked = new BlockEvent.EntityPlaceEvent(
                    BlockSnapshot.create(helper.getLevel().dimension(), helper.getLevel(), unlockedAbs),
                    Blocks.AIR.defaultBlockState(), player);
            new FarmerSystem().onFarmlandPlace(unlocked);
            helper.assertFalse(unlocked.isCanceled(),
                    "L" + FarmerTier.HIGH.unlockLevel() + " placing HIGH must pass the tier gate");
            helper.assertTrue(data.placedCount(player.getUUID()) - before == 2,
                    "解锁后放行的那块必须再计一次数, 实得 " + (data.placedCount(player.getUUID()) - before));
            helper.assertTrue(player.getUUID().equals(data.ownerOf(dim, unlockedAbs)),
                    "解锁放行的耕地必须登记放置者归属, 实得 " + data.ownerOf(dim, unlockedAbs));
        } finally {
            // 归属索引按 (维度, 坐标) 常驻且 runGameTestServer 复用 run/world: 不还回去会给下一轮留孤儿条目,
            // 下一轮在同坐标 claim 时会连带把本轮玩家的派生计数减 1。
            data.releaseFarmland(dim, abs);
            data.releaseFarmland(dim, unlockedAbs);
        }
        helper.succeed();
    }

    // ---- 测试辅助 (与 FarmerSystem.onCropHarvested 的原始经验公式同源) ----
    //
    // 这里曾有一套 swapJob/restoreJob/FixedLevelJobService 的 JobServices 门面替身。它已随本 PR 把等级读取
    // 迁到 FarmerExperience.level 而部分失效, 且替身只覆盖"读定位器"一条路径, 留着必然被下一个人照抄成恒真
    // 或恒假的用例。等级一律经 setFarmerLevel 写玩家真实 capability —— 那是两条读法共同的底。
    // 顺带消掉了测试对进程级 JobServices 定位器的写入: GameTest 共用一个服务器, 换门面本身就是跨用例污染源。

    /**
     * 新建一套内存经济门面 (账本 + AbuseGuard + 惰性 PlayerAbuseState 解析器) 注册进 {@link EconomyServices} 定位器,
     * 供卖菜端到端测试经定位器真发币。返回账本以便断言余额。调用方先用 {@link #currentEconomy()} 记下原门面,
     * finally 里 {@link #restoreEconomy} 放回。
     */
    private static EconomyLedger registerFreshEconomy() {
        EconomyLedger ledger = SqliteEconomyLedger.openInMemory();
        Map<UUID, PlayerAbuseState> states = new HashMap<>();
        Function<UUID, PlayerAbuseState> resolver = id -> states.computeIfAbsent(id, k -> new PlayerAbuseState());
        // 直接覆盖注册, 不先 reset: 先清空再构造的话, 构造一抛定位器就留空, 而调用方此时还没进 try。
        EconomyServices.registerEconomyService(new EconomyService(ledger, new AbuseGuard(), resolver));
        return ledger;
    }

    /** 当前门面 (未注册返回 null), 用例结束后必须原样放回 —— 定位器是进程级静态, 留个空的会串到后面的批次。 */
    private static IEconomyService currentEconomy() {
        return EconomyServices.isRegistered() ? EconomyServices.economyService() : null;
    }

    private static void restoreEconomy(IEconomyService prev) {
        if (prev != null) {
            EconomyServices.registerEconomyService(prev);
        } else {
            EconomyServices.reset();
        }
    }

    private static Block requireFarmersDelightBlock(String path) {
        Block block = ForgeRegistries.BLOCKS.getValue(new ResourceLocation("farmersdelight", path));
        if (block == null || block == Blocks.AIR) {
            throw new IllegalStateException("Missing Farmer's Delight block: " + path);
        }
        return block;
    }

    /**
     * 取不到就返回 null 的版本: 吊挂番茄 {@code tomatoes_on_rope} 是 FD 1.3.x 才从番茄里拆出来的独立方块,
     * 整合包实际装的 1.2.9 里只有 {@code tomatoes} (TomatoVineBlock, 爬绳的那株)。两版都要能跑,
     * 所以按方块在不在位决定用例走哪条分支, 而不是把 1.3.x 的方块 id 写死成硬断言。
     */
    private static Block farmersDelightBlockOrNull(String path) {
        Block block = ForgeRegistries.BLOCKS.getValue(new ResourceLocation("farmersdelight", path));
        return block == null || block == Blocks.AIR ? null : block;
    }

    private static BlockState matureFarmersDelightCropOrNull(String path) {
        Block block = farmersDelightBlockOrNull(path);
        if (!(block instanceof net.minecraft.world.level.block.CropBlock crop)) {
            return null;
        }
        return crop.getStateForAge(crop.getMaxAge());
    }

    private static BlockState matureFarmersDelightCrop(String path) {
        Block block = requireFarmersDelightBlock(path);
        if (!(block instanceof net.minecraft.world.level.block.CropBlock crop)) {
            throw new IllegalStateException("Farmer's Delight block is not a CropBlock: " + path);
        }
        return crop.getStateForAge(crop.getMaxAge());
    }

    private static List<ItemStack> cropDrops(GameTestHelper helper, ServerPlayer player,
                                              BlockPos relativePos, BlockState state) {
        return Block.getDrops(state, helper.getLevel(), helper.absolutePos(relativePos),
                null, player, ItemStack.EMPTY);
    }

    private static int itemCount(List<ItemStack> loot, String farmersDelightItemPath) {
        net.minecraft.world.item.Item item = ForgeRegistries.ITEMS.getValue(
                new ResourceLocation("farmersdelight", farmersDelightItemPath));
        return loot.stream()
                .filter(stack -> stack.is(item))
                .mapToInt(ItemStack::getCount)
                .sum();
    }

    private static long rawXpForTier(FarmerTier tier) {
        return (long) FarmerConstants.SINGLE_CROP_XP * tier.yieldPerHarvest();
    }

    /** 高级地每小时收获次数 = 60min / 6min间隔 = 10 (表B; 仅吞吐校验用)。 */
    private static int harvestsPerHourHigh() {
        return 60 / FarmerTier.HIGH.growthIntervalMinutes();
    }

    private record TestPlantable(PlantType type) implements IPlantable {
        @Override
        public PlantType getPlantType(BlockGetter level, BlockPos pos) {
            return type;
        }

        @Override
        public BlockState getPlant(BlockGetter level, BlockPos pos) {
            return Blocks.WHEAT.defaultBlockState();
        }
    }

    // ============================================================
    // 收获增产的触发者校验 (FarmerHarvestLootModifier)
    //
    // 刻意使用原版小麦而非 Farmer's Delight 作物: 上方那批 FD 兼容用例在依赖缺席时走 helper.succeed(),
    // 在 dev GameTest 环境里是不执行的假绿; 而原版小麦同样登记在 FarmerHarvests.PRODUCE_BY_CROP 中,
    // 受同一个全局掉落修改器影响, 因此下列用例在任何环境下都真实执行。
    // ============================================================

    /** 成熟原版小麦的基准产出恒为 1 个小麦 (种子数随机, 不参与断言)。 */
    private static final int VANILLA_WHEAT_BASE = 1;

    private static BlockPos prepareSupremeWheat(GameTestHelper helper) {
        BlockPos relativeSoil = new BlockPos(1, 1, 1);
        helper.setBlock(relativeSoil, FarmerBlocks.farmland(FarmerTier.SUPREME).get().defaultBlockState());
        BlockPos relativeCrop = relativeSoil.above();
        helper.setBlock(relativeCrop, matureVanillaWheat());
        return relativeCrop;
    }

    private static BlockState matureVanillaWheat() {
        return Blocks.WHEAT.defaultBlockState()
                .setValue(net.minecraft.world.level.block.CropBlock.AGE, 7);
    }

    private static int wheatCount(List<ItemStack> loot) {
        int total = 0;
        for (ItemStack stack : loot) {
            if (stack.is(net.minecraft.world.item.Items.WHEAT)) {
                total += stack.getCount();
            }
        }
        return total;
    }

    private static void setFarmerLevel(ServerPlayer player, int level) {
        com.miningdim.entry.MiningCapabilities.get(player)
                .orElseThrow(() -> new IllegalStateException("mock 玩家未挂载 capability, 无法摆放职业等级"))
                .jobProgress(com.miningdim.job.JobId.FARMER)
                .setLevel(level);
    }

    /** 无实体来源 (活塞推毁/爆炸/自动化通用 API) 不得增产。 */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void vanillaCropYieldRejectsSourceWithoutEntity(GameTestHelper helper) {
        BlockPos relativeCrop = prepareSupremeWheat(helper);
        // 4 参重载不写入 THIS_ENTITY, 等价于活塞与爆炸走的掉落路径。
        List<ItemStack> loot = Block.getDrops(matureVanillaWheat(), helper.getLevel(),
                helper.absolutePos(relativeCrop), null);
        helper.assertTrue(wheatCount(loot) == VANILLA_WHEAT_BASE,
                "无实体来源必须零增产, 期望 " + VANILLA_WHEAT_BASE + " 实得 " + wheatCount(loot));
        helper.succeed();
    }

    /** FakePlayer 驱动的自动化收割不得增产 (它是 ServerPlayer 子类且实体类型同为 minecraft:player)。 */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void vanillaCropYieldRejectsFakePlayer(GameTestHelper helper) {
        BlockPos relativeCrop = prepareSupremeWheat(helper);
        net.minecraftforge.common.util.FakePlayer fake = new net.minecraftforge.common.util.FakePlayer(
                helper.getLevel(),
                new com.mojang.authlib.GameProfile(UUID.randomUUID(), "test-fake-harvester"));
        setFarmerLevel(fake, JobXpCurve.MAX_LEVEL);
        List<ItemStack> loot = Block.getDrops(matureVanillaWheat(), helper.getLevel(),
                helper.absolutePos(relativeCrop), null, fake, ItemStack.EMPTY);
        helper.assertTrue(wheatCount(loot) == VANILLA_WHEAT_BASE,
                "FakePlayer 必须零增产 (即使等级已满), 期望 " + VANILLA_WHEAT_BASE
                        + " 实得 " + wheatCount(loot));
        helper.succeed();
    }

    /** 等级未解锁该耕地档位的玩家不得享受其倍率。 */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void vanillaCropYieldRequiresTierUnlock(GameTestHelper helper) {
        BlockPos relativeCrop = prepareSupremeWheat(helper);
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        setFarmerLevel(player, FarmerTier.SUPREME.unlockLevel() - 1);
        List<ItemStack> loot = Block.getDrops(matureVanillaWheat(), helper.getLevel(),
                helper.absolutePos(relativeCrop), null, player, ItemStack.EMPTY);
        helper.assertTrue(wheatCount(loot) == VANILLA_WHEAT_BASE,
                "等级不足 SUPREME 解锁线时必须零增产, 期望 " + VANILLA_WHEAT_BASE
                        + " 实得 " + wheatCount(loot));
        helper.succeed();
    }

    /** 等级达标的农夫本人收割时, 倍率必须照常生效 (防止修复过度杀伤合法收益)。 */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void vanillaCropYieldAppliesForUnlockedFarmer(GameTestHelper helper) {
        BlockPos relativeCrop = prepareSupremeWheat(helper);
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        setFarmerLevel(player, FarmerTier.SUPREME.unlockLevel());
        List<ItemStack> loot = Block.getDrops(matureVanillaWheat(), helper.getLevel(),
                helper.absolutePos(relativeCrop), null, player, ItemStack.EMPTY);
        int expected = VANILLA_WHEAT_BASE * FarmerTier.SUPREME.yieldPerHarvest();
        helper.assertTrue(wheatCount(loot) == expected,
                "等级达标农夫应得 SUPREME 全额倍率, 期望 " + expected + " 实得 " + wheatCount(loot));
        helper.succeed();
    }

    /** 低等级玩家在已解锁的低档耕地上仍应拿到该档倍率, 等级门只挡越级。 */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void vanillaCropYieldStillAppliesOnUnlockedLowTier(GameTestHelper helper) {
        BlockPos relativeSoil = new BlockPos(1, 1, 1);
        helper.setBlock(relativeSoil, FarmerBlocks.farmland(FarmerTier.LOW).get().defaultBlockState());
        BlockPos relativeCrop = relativeSoil.above();
        helper.setBlock(relativeCrop, matureVanillaWheat());
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        setFarmerLevel(player, JobXpCurve.MIN_LEVEL);
        List<ItemStack> loot = Block.getDrops(matureVanillaWheat(), helper.getLevel(),
                helper.absolutePos(relativeCrop), null, player, ItemStack.EMPTY);
        int expected = VANILLA_WHEAT_BASE * FarmerTier.LOW.yieldPerHarvest();
        helper.assertTrue(wheatCount(loot) == expected,
                "LOW 档对 1 级玩家已解锁, 应得其倍率, 期望 " + expected + " 实得 " + wheatCount(loot));
        helper.succeed();
    }

    // ============================================================
    // F026: 事件层 onCropHarvested 对 mod 原生作物 (miningdim:farmer_crop) 的产量/经验裁决同一等级门。
    // 刻意用 mod 原生作物而非 FD 兼容作物: 走 BlockEvent.BreakEvent -> FarmerSystem.onCropHarvested 的
    // nativeCrop 分支 (Block.popResource 单一权威发放小麦), 与 loot modifier 路径 (FD/原版小麦) 是两条独立
    // 产出路径, 必须分别覆盖; dev 环境无第三方依赖, 在任何环境下都真实执行。
    // ============================================================

    private static BlockState matureFarmerCrop() {
        net.minecraft.world.level.block.CropBlock crop =
                (net.minecraft.world.level.block.CropBlock) FarmerBlocks.FARMER_CROP.get();
        return crop.getStateForAge(crop.getMaxAge());
    }

    /**
     * 数指定方块处当前存在的农夫小麦掉落物 (绝对数量)。
     *
     * 调用方必须取<b>破坏前后的差值</b>而不是直接断言这个返回值: runGameTestServer 复用 run/world 存档, 同一
     * 用例每轮跑在同一组绝对坐标上, 上一轮掉的物品实体还躺在那里 —— 直接断言绝对值会一轮比一轮多
     * (实测 6 -> 12 -> 18), 表现成"什么都没改却挂了"。取样半径同时收到 inflate(1): empty 模板只有一格, 同
     * batch 的用例贴着排, 7x7x7 的盒子会探进隔壁用例的结构。destroyBlock 是同步的, 计数前没有 tick 过去,
     * 掉落物还落在被破坏的那一格内, 1 格余量够。
     */
    private static int farmerWheatCount(GameTestHelper helper, BlockPos absolutePos) {
        return helper.getLevel().getEntitiesOfClass(
                        ItemEntity.class, new AABB(absolutePos).inflate(1.0D)).stream()
                .map(ItemEntity::getItem)
                .filter(stack -> stack.is(FarmerItems.FARMER_WHEAT.get()))
                .mapToInt(ItemStack::getCount)
                .sum();
    }

    /**
     * 数指定方块处当前存在的 Farmer's Delight 番茄掉落物 (绝对数量)。理由与 {@link #farmerWheatCount} 相同: 调用方
     * 必须取右键采摘前后的差值 —— 上一轮采下的番茄还躺在同一组绝对坐标上 (实测 12 -> 24 -> 36, 以及 12 + 6 = 18)。
     * 右键采摘经 popResource 同步掉在被采的那一格内, 半径同样收到 1 格, 不探进隔壁用例。
     */
    private static int tomatoCount(GameTestHelper helper, BlockPos absolutePos) {
        net.minecraft.world.item.Item tomato = ForgeRegistries.ITEMS.getValue(
                new ResourceLocation("farmersdelight", "tomato"));
        return helper.getLevel().getEntitiesOfClass(
                        ItemEntity.class, new AABB(absolutePos).inflate(1.0D)).stream()
                .map(ItemEntity::getItem)
                .filter(stack -> stack.is(tomato))
                .mapToInt(ItemStack::getCount)
                .sum();
    }

    private static com.miningdim.job.JobProgress farmerProgress(ServerPlayer player) {
        return com.miningdim.entry.MiningCapabilities.get(player)
                .orElseThrow(() -> new IllegalStateException("mock 玩家未挂载 capability, 无法读取职业经验"))
                .jobProgress(com.miningdim.job.JobId.FARMER);
    }

    /**
     * 未解锁 SUPREME 档的玩家收割 mod 原生小麦必须退化为基准产量 1 (F026)。删掉
     * FarmerSystem.onCropHarvested 里 {@code tier.yieldFor(...)} 换回恒定 {@code tier.yieldPerHarvest()}
     * (即无门放大) 会让此断言挂 (1 级玩家在超凡地上也拿满 6 株)。
     */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void modCropDropRequiresTierUnlock(GameTestHelper helper) {
        BlockPos relativeSoil = new BlockPos(1, 1, 1);
        helper.setBlock(relativeSoil, FarmerBlocks.farmland(FarmerTier.SUPREME).get().defaultBlockState());
        BlockPos relativeCrop = relativeSoil.above();
        helper.setBlock(relativeCrop, matureFarmerCrop());

        ServerPlayer player = MockGameTestPlayers.makeMockSurvivalServerPlayerWithChannel(helper);
        setFarmerLevel(player, FarmerTier.SUPREME.unlockLevel() - 1);

        BlockPos cropPos = helper.absolutePos(relativeCrop);
        int before = farmerWheatCount(helper, cropPos);
        player.gameMode.destroyBlock(cropPos);

        int count = farmerWheatCount(helper, cropPos) - before;
        helper.assertTrue(count == 1,
                "未解锁 SUPREME 档收割 mod 原生小麦必须退化为基准产量 1, 实得 " + count);
        helper.succeed();
    }

    /**
     * 已解锁 SUPREME 档的玩家收割 mod 原生小麦必须拿到满档产量 6, 证明上一条修复没有过度杀伤合法收益 (F026)。
     * 删掉 tier.yieldFor(...) 的解锁分支 (钳死在 LOCKED_TIER_YIELD) 会让此断言挂 (变 1)。
     */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void modCropDropAppliesForUnlockedFarmer(GameTestHelper helper) {
        BlockPos relativeSoil = new BlockPos(1, 1, 1);
        helper.setBlock(relativeSoil, FarmerBlocks.farmland(FarmerTier.SUPREME).get().defaultBlockState());
        BlockPos relativeCrop = relativeSoil.above();
        helper.setBlock(relativeCrop, matureFarmerCrop());

        ServerPlayer player = MockGameTestPlayers.makeMockSurvivalServerPlayerWithChannel(helper);
        setFarmerLevel(player, FarmerTier.SUPREME.unlockLevel());

        BlockPos cropPos = helper.absolutePos(relativeCrop);
        int before = farmerWheatCount(helper, cropPos);
        player.gameMode.destroyBlock(cropPos);

        int count = farmerWheatCount(helper, cropPos) - before;
        helper.assertTrue(count == FarmerTier.SUPREME.yieldPerHarvest(),
                "已解锁 SUPREME 档收割应得满档产量 " + FarmerTier.SUPREME.yieldPerHarvest() + ", 实得 " + count);
        helper.succeed();
    }

    /**
     * 收获经验入账与小麦掉落同门 (F026): FarmerSystem.onCropHarvested 的 rawXp = SINGLE_CROP_XP *
     * tier.yieldFor(level), 未解锁 (yield=1) 与已解锁 (yield=6) 折算出的当日有效经验必须不同。
     * 删掉 yieldFor(...) 换回恒定产量会让两分支入账相同, 下方 "两者必须不等" 的断言挂。
     *
     * 期望值 2 / 12 是手算常量, 不再回调 {@code JobXpCurve.applyDailyDecay}: 本 PR 之后收获入账走的是
     * 农夫表C (JobXpPolicies -> FarmerXpCurve), 拿共享默认曲线算期望等于让 "农夫策略漏注册" 这种回归
     * 在断言两侧同时生效而永远测不出来 —— 两条曲线只在当日 0 起的 x1.0 首段恰好同值, 这条用例正好落在
     * 那个盲区里。当日 0 起、2 与 12 原始都在首段 x1.0, 故有效经验就等于原始经验本身。
     */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void modCropHarvestXpFollowsTheSameGate(GameTestHelper helper) {
        BlockPos lockedSoil = new BlockPos(1, 1, 1);
        helper.setBlock(lockedSoil, FarmerBlocks.farmland(FarmerTier.SUPREME).get().defaultBlockState());
        BlockPos lockedCrop = lockedSoil.above();
        helper.setBlock(lockedCrop, matureFarmerCrop());
        ServerPlayer lockedPlayer = MockGameTestPlayers.makeMockSurvivalServerPlayerWithChannel(helper);
        setFarmerLevel(lockedPlayer, FarmerTier.SUPREME.unlockLevel() - 1);
        long lockedXpBefore = farmerProgress(lockedPlayer).dailyXp(com.miningdim.job.JobId.FARMER);
        helper.assertTrue(lockedXpBefore == 0L,
                "locked mock 玩家当日经验基线必须为 0, 实得 " + lockedXpBefore);
        lockedPlayer.gameMode.destroyBlock(helper.absolutePos(lockedCrop));
        long lockedGained = farmerProgress(lockedPlayer).dailyXp(com.miningdim.job.JobId.FARMER) - lockedXpBefore;
        helper.assertTrue(lockedGained == 2L,
                "未解锁收获原始经验 2 (1x 产量) 在表C 首段 x1.0 折算有效经验应为 2, 实得 " + lockedGained);

        BlockPos unlockedSoil = new BlockPos(5, 1, 1);
        helper.setBlock(unlockedSoil, FarmerBlocks.farmland(FarmerTier.SUPREME).get().defaultBlockState());
        BlockPos unlockedCrop = unlockedSoil.above();
        helper.setBlock(unlockedCrop, matureFarmerCrop());
        ServerPlayer unlockedPlayer = MockGameTestPlayers.makeMockSurvivalServerPlayerWithChannel(helper);
        setFarmerLevel(unlockedPlayer, FarmerTier.SUPREME.unlockLevel());
        long unlockedXpBefore = farmerProgress(unlockedPlayer).dailyXp(com.miningdim.job.JobId.FARMER);
        helper.assertTrue(unlockedXpBefore == 0L,
                "unlocked mock 玩家当日经验基线必须为 0, 实得 " + unlockedXpBefore);
        unlockedPlayer.gameMode.destroyBlock(helper.absolutePos(unlockedCrop));
        long unlockedGained =
                farmerProgress(unlockedPlayer).dailyXp(com.miningdim.job.JobId.FARMER) - unlockedXpBefore;
        helper.assertTrue(unlockedGained == 12L,
                "已解锁收获原始经验 12 (6x 产量) 在表C 首段 x1.0 折算有效经验应为 12, 实得 " + unlockedGained);

        helper.assertTrue(lockedGained != unlockedGained,
                "未解锁与已解锁收获的有效经验必须不同 (两者都得 " + lockedGained + " 说明产量门未接进经验结算)");
        helper.succeed();
    }

    // ============================================================
    // F025: 耕地归属索引按 (维度, 坐标) 记, 回收权唯一在 FarmerFarmlandBlock.onRemove (反绕过 + 反泄漏)。
    // ============================================================

    /**
     * 核心反绕过断言 (F025): 破坏者破坏台主的耕地, 回收的必须是台主的配额, 破坏者自己的配额分毫不动。
     * 把回收点改回 "扣破坏者自己的计数" (旧 increment/decrement 口径) 会让两条断言同时挂
     * (owner 仍是 1、breaker 变 0)。
     */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void farmlandRemovalRecoversCountForOwnerNotBreaker(GameTestHelper helper) {
        ServerLevel overworld = helper.getLevel().getServer().overworld();
        FarmerSavedData data = FarmerSavedData.get(overworld);
        ResourceLocation dim = helper.getLevel().dimension().location();

        ServerPlayer owner = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        ServerPlayer breaker = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        BlockPos ownerRelative = new BlockPos(1, 1, 1);
        BlockPos breakerRelative = new BlockPos(3, 1, 1);
        helper.setBlock(ownerRelative, FarmerBlocks.farmland(FarmerTier.LOW).get().defaultBlockState());
        helper.setBlock(breakerRelative, FarmerBlocks.farmland(FarmerTier.LOW).get().defaultBlockState());
        BlockPos ownerAbs = helper.absolutePos(ownerRelative);
        BlockPos breakerAbs = helper.absolutePos(breakerRelative);

        data.claimFarmland(dim, ownerAbs, owner.getUUID());
        data.claimFarmland(dim, breakerAbs, breaker.getUUID());
        try {
            helper.assertTrue(data.placedCount(owner.getUUID()) == 1,
                    "owner 基线已认领 1 块, 实得 " + data.placedCount(owner.getUUID()));
            helper.assertTrue(data.placedCount(breaker.getUUID()) == 1,
                    "breaker 基线已认领 1 块, 实得 " + data.placedCount(breaker.getUUID()));

            breaker.gameMode.destroyBlock(ownerAbs);

            helper.assertTrue(data.placedCount(owner.getUUID()) == 0,
                    "台主的耕地被他人破坏后, 台主的配额必须真回收, 实得 " + data.placedCount(owner.getUUID()));
            helper.assertTrue(data.placedCount(breaker.getUUID()) == 1,
                    "破坏者破坏他人耕地不得动自己的配额, 实得 " + data.placedCount(breaker.getUUID()));
        } finally {
            data.releaseFarmland(dim, ownerAbs);
            data.releaseFarmland(dim, breakerAbs);
        }
        helper.succeed();
    }

    /**
     * 反向泄漏断言 (F025): 无玩家上下文的破坏 (等价爆炸/指令/活塞级联) 也必须真回收台主的配额, 而不是
     * 只有 BreakEvent 覆盖的玩家手动破坏才回收。删掉 FarmerFarmlandBlock.onRemove 里的 releaseFarmland
     * 调用 (退回只挂 BreakEvent 的旧实现) 会让此断言挂 (配额永久冻结在 1)。
     */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void farmlandRemovalWithoutPlayerStillRecoversOwnerQuota(GameTestHelper helper) {
        ServerLevel overworld = helper.getLevel().getServer().overworld();
        FarmerSavedData data = FarmerSavedData.get(overworld);
        ResourceLocation dim = helper.getLevel().dimension().location();

        ServerPlayer owner = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        BlockPos relative = new BlockPos(1, 1, 1);
        helper.setBlock(relative, FarmerBlocks.farmland(FarmerTier.LOW).get().defaultBlockState());
        BlockPos abs = helper.absolutePos(relative);
        data.claimFarmland(dim, abs, owner.getUUID());
        try {
            helper.assertTrue(data.placedCount(owner.getUUID()) == 1,
                    "基线已认领 1 块, 实得 " + data.placedCount(owner.getUUID()));

            helper.getLevel().destroyBlock(abs, false); // 无玩家上下文, 等价爆炸/指令/活塞级联。

            helper.assertTrue(data.placedCount(owner.getUUID()) == 0,
                    "无玩家破坏后台主配额仍必须回收到 0, 实得 " + data.placedCount(owner.getUUID()));
            helper.assertTrue(data.ownerOf(dim, abs) == null,
                    "无玩家破坏后归属索引必须清除该坐标条目, 实得 " + data.ownerOf(dim, abs));
        } finally {
            data.releaseFarmland(dim, abs);
        }
        helper.succeed();
    }

    /**
     * 真实放置链路 (F025): 经 BlockItem 放置流程 (BlockEvent.EntityPlaceEvent) 落地的 mod 耕地必须登记
     * 放置者归属, 随后破坏必须清零。删掉 FarmerSystem.onFarmlandPlace 里的 claimFarmland 调用会让放置后
     * placedCount/ownerOf 两条断言挂 (仍为 0/null)。
     */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void farmlandPlacementClaimsOwnershipForPlacer(GameTestHelper helper) {
        ServerLevel overworld = helper.getLevel().getServer().overworld();
        FarmerSavedData data = FarmerSavedData.get(overworld);
        ResourceLocation dim = helper.getLevel().dimension().location();

        BlockPos relativeGround = new BlockPos(1, 1, 1);
        helper.setBlock(relativeGround, Blocks.STONE.defaultBlockState());
        BlockPos groundAbs = helper.absolutePos(relativeGround);
        BlockPos placedAbs = groundAbs.above();

        ServerPlayer player = MockGameTestPlayers.makeMockSurvivalServerPlayerWithChannel(helper);
        setFarmerLevel(player, 1);

        ItemStack farmlandStack = new ItemStack(FarmerItems.farmlandItem(FarmerTier.LOW).get());
        player.setItemInHand(InteractionHand.MAIN_HAND, farmlandStack);
        BlockHitResult hit = new BlockHitResult(
                Vec3.atCenterOf(groundAbs), Direction.UP, groundAbs, false);
        player.gameMode.useItemOn(player, helper.getLevel(), farmlandStack, InteractionHand.MAIN_HAND, hit);

        try {
            helper.assertTrue(
                    helper.getLevel().getBlockState(placedAbs).getBlock() instanceof FarmerFarmlandBlock,
                    "useItemOn 真实放置流程必须在 " + placedAbs + " 落地一块 FarmerFarmlandBlock, 实得 "
                            + helper.getLevel().getBlockState(placedAbs).getBlock());
            helper.assertTrue(data.placedCount(player.getUUID()) == 1,
                    "放置者的配额必须恰好 +1, 实得 " + data.placedCount(player.getUUID()));
            helper.assertTrue(player.getUUID().equals(data.ownerOf(dim, placedAbs)),
                    "ownerOf 必须能解析回放置者 UUID, 实得 " + data.ownerOf(dim, placedAbs));

            player.gameMode.destroyBlock(placedAbs);
            helper.assertTrue(data.placedCount(player.getUUID()) == 0,
                    "破坏自己刚放置的耕地后配额必须回收到 0, 实得 " + data.placedCount(player.getUUID()));
        } finally {
            data.releaseFarmland(dim, placedAbs);
        }
        helper.succeed();
    }

    /**
     * 持久层往返 (F025): 按 (维度, 坐标) 记录跨维度不撞键, save/load 后 placedCount/ownerOf 精确重建;
     * 只含旧 "placedCounts" 字段的存档 (迁移前) 必须把数值原样迁入 legacyOverflow 并计入 placedCount
     * (复核 Major 修正, 不得再悄悄丢弃 —— 丢弃等于让老玩家在硬封顶外白得一份不可回收的配额), 且必须能被
     * {@link FarmerSavedData#clearLegacyOverflow} 显式清除。删掉 FarmlandKey 里的 dimension 分量会让跨维度
     * 断言挂 (posA1/posB1 同坐标撞键, ownerA 计数变 1); 让 load 丢弃 legacy 计数会让第四条断言挂 (变 0
     * 而非 7); 让 clearLegacyOverflow 忘记 setDirty 或忘记回收会让第五/六条断言挂。
     */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void farmlandOwnerIndexRoundTripsAndMigratesLegacyCountersAsOverflow(GameTestHelper helper) {
        FarmerSavedData data = new FarmerSavedData();
        UUID ownerA = new UUID(0xFA1L, 0xA00L);
        UUID ownerB = new UUID(0xFB1L, 0xB00L);
        ResourceLocation overworldDim = new ResourceLocation("minecraft", "overworld");
        ResourceLocation miningDim = new ResourceLocation("miningdim", "mining");
        BlockPos posA1 = new BlockPos(10, 64, 10);
        BlockPos posA2 = new BlockPos(20, 64, 20);
        BlockPos posB1 = new BlockPos(10, 64, 10); // 与 posA1 原始坐标相同, 维度不同: 验证不撞键。

        data.claimFarmland(overworldDim, posA1, ownerA);
        data.claimFarmland(miningDim, posA2, ownerA);
        data.claimFarmland(miningDim, posB1, ownerB);

        net.minecraft.nbt.CompoundTag saved = data.save(new net.minecraft.nbt.CompoundTag());
        FarmerSavedData reloaded = FarmerSavedData.load(saved);

        helper.assertTrue(reloaded.placedCount(ownerA) == 2,
                "ownerA 跨维度两块地重载后应为 2, 实得 " + reloaded.placedCount(ownerA));
        helper.assertTrue(reloaded.placedCount(ownerB) == 1,
                "ownerB 一块地重载后应为 1, 实得 " + reloaded.placedCount(ownerB));
        helper.assertTrue(ownerA.equals(reloaded.ownerOf(overworldDim, posA1)),
                "ownerOf 必须能把 posA1 (overworld) 解析回 ownerA");
        helper.assertTrue(ownerA.equals(reloaded.ownerOf(miningDim, posA2)),
                "ownerOf 必须能把 posA2 (miningdim) 解析回 ownerA");
        helper.assertTrue(ownerB.equals(reloaded.ownerOf(miningDim, posB1)),
                "ownerOf 必须能把 posB1 (miningdim, 与 posA1 同原始坐标) 解析回 ownerB, 不与 overworld posA1 撞键");

        // 只含旧 "placedCounts" 字段、不含 K_LEGACY_OVERFLOW / K_OWNERS 的存档: 模拟修复前的老存档首次升级。
        net.minecraft.nbt.CompoundTag legacyOnly = new net.minecraft.nbt.CompoundTag();
        net.minecraft.nbt.ListTag legacyCounts = new net.minecraft.nbt.ListTag();
        net.minecraft.nbt.CompoundTag legacyEntry = new net.minecraft.nbt.CompoundTag();
        legacyEntry.putUUID("uuid", ownerA);
        legacyEntry.putInt("count", 7);
        legacyCounts.add(legacyEntry);
        legacyOnly.put("placedCounts", legacyCounts);
        FarmerSavedData legacyLoaded = FarmerSavedData.load(legacyOnly);
        helper.assertTrue(legacyLoaded.placedCount(ownerA) == 7,
                "只含旧 placedCounts 字段的存档必须原样迁入 legacyOverflow 计入配额, 不得丢弃, 实得 "
                        + legacyLoaded.placedCount(ownerA));
        helper.assertTrue(legacyLoaded.legacyOverflow(ownerA) == 7,
                "legacyOverflow 查询接口必须能读回迁移进来的 7, 实得 " + legacyLoaded.legacyOverflow(ownerA));

        // 迁移遗留占用持久化往返: 存一次后应写出新 tag K_LEGACY_OVERFLOW, 再次 load 不再依赖旧 K_COUNTS_LEGACY。
        net.minecraft.nbt.CompoundTag resaved = legacyLoaded.save(new net.minecraft.nbt.CompoundTag());
        FarmerSavedData reloadedAgain = FarmerSavedData.load(resaved);
        helper.assertTrue(reloadedAgain.placedCount(ownerA) == 7,
                "legacyOverflow 必须能经新 tag 持久化往返, 实得 " + reloadedAgain.placedCount(ownerA));

        // 唯一清除入口: 清除前返回清除前的值, 清除后配额归零且幂等 (二次清除返回 0, 不报错)。
        int clearedFirst = reloadedAgain.clearLegacyOverflow(ownerA);
        helper.assertTrue(clearedFirst == 7,
                "clearLegacyOverflow 必须返回清除前的遗留占用数 7, 实得 " + clearedFirst);
        helper.assertTrue(reloadedAgain.placedCount(ownerA) == 0,
                "清除遗留占用后配额必须归零, 实得 " + reloadedAgain.placedCount(ownerA));
        int clearedSecond = reloadedAgain.clearLegacyOverflow(ownerA);
        helper.assertTrue(clearedSecond == 0,
                "对已清除的玩家再次清除必须返回 0 (幂等, 不误报成功), 实得 " + clearedSecond);
        helper.succeed();
    }

    /**
     * 迁移遗留占用与归属索引派生计数必须相加而非重复计入 (回归 bumpCount 曾经的一处 bug: 若 bumpCount 内部
     * 误读 placedCount(叠加态) 再写回 placedCounts, 每次 claim/release 都会把 legacyOverflow 值再累加一次)。
     * 有 3 点遗留占用的玩家再放 1 块新地必须恰好是 4, 不是 4+3=7; 破坏掉那块新地必须精确回落到 3, 不是负值
     * 或漂移值。
     */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void legacyOverflowDoesNotDoubleCountAcrossClaimAndRelease(GameTestHelper helper) {
        UUID owner = new UUID(0xFC1L, 0xC00L);
        ResourceLocation dim = new ResourceLocation("minecraft", "overworld");

        net.minecraft.nbt.CompoundTag legacyOnly = new net.minecraft.nbt.CompoundTag();
        net.minecraft.nbt.ListTag legacyCounts = new net.minecraft.nbt.ListTag();
        net.minecraft.nbt.CompoundTag legacyEntry = new net.minecraft.nbt.CompoundTag();
        legacyEntry.putUUID("uuid", owner);
        legacyEntry.putInt("count", 3);
        legacyCounts.add(legacyEntry);
        legacyOnly.put("placedCounts", legacyCounts);
        FarmerSavedData data = FarmerSavedData.load(legacyOnly);
        helper.assertTrue(data.placedCount(owner) == 3,
                "迁移后初始配额应为 3, 实得 " + data.placedCount(owner));

        BlockPos pos = new BlockPos(30, 64, 30);
        data.claimFarmland(dim, pos, owner);
        helper.assertTrue(data.placedCount(owner) == 4,
                "3 点遗留占用 + 新放 1 块必须恰好为 4, 实得 " + data.placedCount(owner)
                        + " (若为 7 说明 legacyOverflow 在 claim 时被重复叠加进了 placedCounts)");

        data.releaseFarmland(dim, pos);
        helper.assertTrue(data.placedCount(owner) == 3,
                "破坏刚放的那块新地后应精确回落到遗留占用的 3, 实得 " + data.placedCount(owner));
        helper.succeed();
    }

    /**
     * 五档耕地必须活塞不可推 (F025): 归属记录以坐标为键, 被推走会把旧坐标记录孤儿掉、新坐标又无主,
     * 重新打开放置上限绕过面。删掉 FarmerBlocks.registerFarmland 里的 .pushReaction(PushReaction.BLOCK)
     * (退回默认 NORMAL) 会让此断言挂。
     */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void farmlandIsImmovableByPistons(GameTestHelper helper) {
        for (FarmerTier tier : FarmerTier.values()) {
            net.minecraft.world.level.material.PushReaction reaction =
                    FarmerBlocks.farmland(tier).get().defaultBlockState().getPistonPushReaction();
            helper.assertTrue(reaction == net.minecraft.world.level.material.PushReaction.BLOCK,
                    tier.id() + " 耕地必须活塞不可推 (BLOCK), 实得 " + reaction);
        }
        helper.succeed();
    }

    // ============================================================
    // job-farmer-stacking-01: FD 番茄采摘先重置年龄后掉落, 音效按候选回退不抛异常
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void farmersDelightPickSoundCandidateFallback(GameTestHelper helper) {
        if (!ModList.get().isLoaded("farmersdelight")) {
            helper.assertTrue(FarmerSystem.farmersDelightPickSound() == null,
                    "未加载 Farmer's Delight 时 farmersDelightPickSound 必须返回 null 而非抛异常");
        }
        ResourceLocation missingA = new ResourceLocation("farmersdelight", "nonexistent.pick_a");
        ResourceLocation missingB = new ResourceLocation("farmersdelight", "nonexistent.pick_b");
        ResourceLocation first = SoundEvents.CROP_BREAK.getLocation();
        ResourceLocation second = SoundEvents.SWEET_BERRY_BUSH_PICK_BERRIES.getLocation();

        SoundEvent fallback = FarmerSystem.resolveOptionalSound(missingA, second);
        helper.assertTrue(fallback == SoundEvents.SWEET_BERRY_BUSH_PICK_BERRIES,
                "首候选缺失时必须命中第二个已注册音效, 实得 " + fallback);
        SoundEvent preferFirst = FarmerSystem.resolveOptionalSound(first, second);
        helper.assertTrue(preferFirst == SoundEvents.CROP_BREAK,
                "多个候选均已注册时必须优先返回第一个, 实得 " + preferFirst);
        helper.assertTrue(FarmerSystem.resolveOptionalSound(missingA, missingB) == null,
                "候选全部缺失时必须返回 null 而非抛异常");
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void tomatoPickResetsAgeBeforeDroppingProduce(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        BlockPos soilRel = new BlockPos(1, 1, 1);
        BlockPos cropRel = new BlockPos(1, 2, 1);
        BlockPos cropAbs = helper.absolutePos(cropRel);
        AABB box = new AABB(cropAbs).inflate(1.0D);
        EntityBaseline<ItemEntity> baseline = EntityBaseline.capture(level, ItemEntity.class, box);
        int[] ageAtFirstDrop = {-1};
        Consumer<EntityJoinLevelEvent> observer = e -> {
            if (e.getLevel() == level
                    && e.getEntity() instanceof ItemEntity item
                    && item.getItem().is(Items.BEETROOT)
                    && ageAtFirstDrop[0] == -1
                    && item.blockPosition().closerThan(cropAbs, 2.0D)) {
                BlockState current = level.getBlockState(cropAbs);
                ageAtFirstDrop[0] = current.hasProperty(BlockStateProperties.AGE_3)
                        ? current.getValue(BlockStateProperties.AGE_3)
                        : -2;
            }
        };
        MinecraftForge.EVENT_BUS.addListener(EventPriority.NORMAL, false, EntityJoinLevelEvent.class, observer);
        try {
            setFarmerLevel(player, JobXpCurve.MIN_LEVEL);
            helper.setBlock(soilRel, FarmerBlocks.farmland(FarmerTier.LOW).get());
            BlockState mature = Blocks.BEETROOTS.defaultBlockState().setValue(BlockStateProperties.AGE_3, 3);
            helper.setBlock(cropRel, mature);

            int yield = 1;
            int nativeCount = 2;
            long xpBefore = ExperienceServices.experienceService()
                    .snapshot(player, FarmerExperience.TRACK_ID).totalXp();
            FarmerSystem.completeTomatoPick(level, cropAbs, mature, player, yield, nativeCount,
                    Items.BEETROOT, null, null);

            helper.assertTrue(ageAtFirstDrop[0] == 0,
                    "首个掉落物入世界瞬间作物 AGE_3 必须已重置为 0 (先重置后掉落), 实得 " + ageAtFirstDrop[0]);
            helper.assertTrue(level.getBlockState(cropAbs).getValue(BlockStateProperties.AGE_3) == 0,
                    "采摘结束后作物 AGE_3 必须为 0");
            int dropped = 0;
            for (ItemEntity ie : baseline.fresh(e -> e.getItem().is(Items.BEETROOT))) {
                dropped += ie.getItem().getCount();
            }
            helper.assertTrue(dropped == nativeCount * yield,
                    "掉落增量必须等于 nativeCount * yield (" + (nativeCount * yield) + "), 实得 " + dropped);
            long xpAfter = ExperienceServices.experienceService()
                    .snapshot(player, FarmerExperience.TRACK_ID).totalXp();
            helper.assertTrue(xpAfter - xpBefore == (long) FarmerConstants.SINGLE_CROP_XP * yield,
                    "农夫经验增量必须等于 SINGLE_CROP_XP * yield, 实得 " + (xpAfter - xpBefore));
        } finally {
            MinecraftForge.EVENT_BUS.unregister(observer);
            baseline.discardFresh();
            helper.setBlock(cropRel, Blocks.AIR);
            helper.setBlock(soilRel, Blocks.AIR);
            MockGameTestPlayers.logout(player);
        }
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void tomatoPickKeepsResetAgeWhenDropListenerFails(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        BlockPos soilRel = new BlockPos(1, 1, 1);
        BlockPos cropRel = new BlockPos(1, 2, 1);
        BlockPos cropAbs = helper.absolutePos(cropRel);
        AABB box = new AABB(cropAbs).inflate(1.0D);
        EntityBaseline<ItemEntity> baseline = EntityBaseline.capture(level, ItemEntity.class, box);
        String sentinel = "simulated-tomato-drop-failure";
        Consumer<EntityJoinLevelEvent> faultInjector = e -> {
            if (e.getLevel() == level
                    && e.getEntity() instanceof ItemEntity item
                    && item.getItem().is(Items.APPLE)
                    && item.blockPosition().closerThan(cropAbs, 2.0D)) {
                throw new IllegalStateException(sentinel);
            }
        };
        MinecraftForge.EVENT_BUS.addListener(EventPriority.NORMAL, false, EntityJoinLevelEvent.class, faultInjector);
        try {
            helper.setBlock(soilRel, FarmerBlocks.farmland(FarmerTier.LOW).get());
            BlockState mature = Blocks.BEETROOTS.defaultBlockState().setValue(BlockStateProperties.AGE_3, 3);
            helper.setBlock(cropRel, mature);

            boolean caught = false;
            try {
                FarmerSystem.completeTomatoPick(level, cropAbs, mature, player, 1, 1,
                        Items.APPLE, null, null);
            } catch (IllegalStateException ex) {
                if (sentinel.equals(ex.getMessage())) {
                    caught = true;
                } else {
                    throw ex;
                }
            }
            helper.assertTrue(caught, "前置条件: 注入的掉落监听异常必须实际触发");
            helper.assertTrue(level.getBlockState(cropAbs).getValue(BlockStateProperties.AGE_3) == 0,
                    "掉落阶段抛异常后作物 AGE_3 仍必须已归零, 防止无限右键连刷");
        } finally {
            MinecraftForge.EVENT_BUS.unregister(faultInjector);
            baseline.discardFresh();
            helper.setBlock(cropRel, Blocks.AIR);
            helper.setBlock(soilRel, Blocks.AIR);
            MockGameTestPlayers.logout(player);
        }
        helper.succeed();
    }
}
