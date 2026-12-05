package com.miningdim.trap;

import com.miningdim.core.Difficulty;
import com.miningdim.core.MiningConstants;
import com.miningdim.core.MiningServices;
import com.miningdim.job.miner.ChainMiningEngine;
import com.miningdim.job.miner.MinerSurvival;
import com.miningdim.job.miner.TrapScanService;
import com.miningdim.registry.ModBlocks;
import com.miningdim.testutil.EntityBaseline;
import com.miningdim.testutil.MockGameTestPlayers;
import com.miningdim.trap.block.TrapOreBlock;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageType;
import net.minecraft.world.damagesource.DamageTypes;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.piston.PistonBaseBlock;
import net.minecraft.world.level.block.piston.PistonHeadBlock;
import net.minecraft.world.level.block.piston.PistonStructureResolver;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.PistonType;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.level.PistonEvent;
import net.minecraftforge.fml.LogicalSide;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 静态陷阱协议级伪装契约 GameTest。用户裁决后世界里已无可被识破的 trap_ore —— 陷阱身份只存 {@link TrapRegistry},
 * 触发/探测/连锁一律查注册表。断言具体业务结果 (删被测逻辑必挂, 禁弱校验): 注册表 CRUD + 序列化往返 + 分 chunk
 * nearby / 触发取消并调度且幽灵条目守卫 / 探测按等级揭示且只揭示下发的 / 连锁对已揭示跳过对未揭示触发且不计产出 /
 * damageTypeFor 与矿脉抗性联动 / 动态陷阱首次评估门经 onLevelTick 真入口验。纯逻辑 + 真实 ServerLevel 直读,
 * 不依赖外部 mod。真实爆炸/岩浆/落石世界写属 vanilla
 * 机制, 需 runClient/真服观测, 不在 dev GameTest 断言范围。
 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class TrapGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "trap";

    // ============================================================
    // 注册表: CRUD + nearby (分 chunk / 多 chunk / 边界半径) + 序列化往返
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void trapRegistryCrudNearbyAndSerializationRoundTrip(GameTestHelper helper) {
        // 独立实例 (不碰 level 共享 SavedData), 纯逻辑断言。
        TrapRegistry reg = new TrapRegistry();
        // 同 chunk (0,0) 两格 + 相邻 chunk (0,1) 一格 + 远 chunk (0,4) 一格 (含负 y 打包)。
        BlockPos a = new BlockPos(5, 20, 5);        // chunk (0,0)
        BlockPos aSibling = new BlockPos(6, -30, 5); // chunk (0,0), 负 y
        BlockPos b = new BlockPos(5, 20, 21);       // chunk (0,1)
        BlockPos far = new BlockPos(5, 20, 69);     // chunk (0,4)
        reg.put(a, StaticTrapKind.TNT_VEIN);
        reg.put(aSibling, StaticTrapKind.COLLAPSING_TUNNEL);
        reg.put(b, StaticTrapKind.FAKE_ORE);
        reg.put(far, StaticTrapKind.LAVA_POCKET);

        // get 命中/未命中。
        helper.assertTrue(reg.get(a) == StaticTrapKind.TNT_VEIN, "get(a) == TNT_VEIN");
        helper.assertTrue(reg.get(aSibling) == StaticTrapKind.COLLAPSING_TUNNEL, "get(aSibling) == COLLAPSING_TUNNEL");
        helper.assertTrue(reg.get(b) == StaticTrapKind.FAKE_ORE, "get(b) == FAKE_ORE");
        helper.assertTrue(reg.get(new BlockPos(999, 0, 999)) == null, "get(miss) == null");

        // remove 只删该格, 同 chunk 兄弟存活。
        reg.remove(a);
        helper.assertTrue(reg.get(a) == null, "after remove(a) get(a) == null");
        helper.assertTrue(reg.get(aSibling) == StaticTrapKind.COLLAPSING_TUNNEL, "same-chunk sibling survives remove(a)");

        // nearby 多 chunk: 中心 (5,20,13) 半径 12 覆盖 chunk (0,0)+(0,1), 收 aSibling+b, 不收 far。
        List<BlockPos> nearMulti = positions(reg.nearby(new BlockPos(5, 20, 13), 12));
        helper.assertTrue(nearMulti.size() == 2, "nearby(r=12) spans 2 chunks -> 2 entries, got " + nearMulti.size());
        helper.assertTrue(nearMulti.contains(aSibling) && nearMulti.contains(b), "nearby(r=12) has aSibling + b");
        helper.assertFalse(nearMulti.contains(far), "nearby(r=12) excludes far chunk (0,4)");

        // nearby 边界半径: 中心 (5,20,5) 半径 4 只落 chunk (0,0), 仅收 aSibling (a 已删)。
        List<BlockPos> nearOne = positions(reg.nearby(new BlockPos(5, 20, 5), 4));
        helper.assertTrue(nearOne.size() == 1 && nearOne.contains(aSibling),
                "nearby(r=4) single chunk -> only aSibling, got " + nearOne.size());

        // 序列化往返: save -> load 后陷阱身份逐条相等 (含负 y 打包 / 多 chunk)。
        CompoundTag tag = reg.save(new CompoundTag());
        TrapRegistry loaded = TrapRegistry.load(tag);
        helper.assertTrue(loaded.get(aSibling) == StaticTrapKind.COLLAPSING_TUNNEL, "round-trip aSibling kind");
        helper.assertTrue(loaded.get(b) == StaticTrapKind.FAKE_ORE, "round-trip b kind");
        helper.assertTrue(loaded.get(far) == StaticTrapKind.LAVA_POCKET, "round-trip far kind (chunk 0,4)");
        helper.assertTrue(loaded.get(a) == null, "round-trip: removed a stays absent");
        helper.succeed();
    }

    // ============================================================
    // 触发: 注册表命中 -> 取消 + 移除 + 调度; 幽灵条目守卫 -> 清条目, 不调度
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void trapTriggerCancelsRemovesAndSchedules(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        TrapRegistry reg = TrapRegistry.get(level);
        // 各测试用自身结构区绝对坐标, 天然与其它测试隔离。
        BlockPos hit = helper.absolutePos(new BlockPos(1, 1, 0));
        BlockState coal = Blocks.COAL_ORE.defaultBlockState();
        helper.setBlock(new BlockPos(1, 1, 0), Blocks.COAL_ORE);
        reg.put(hit, StaticTrapKind.FAKE_ORE);

        int before = TrapSystem.get().pendingDelayedTaskCount();
        boolean triggered = StaticTrapTrigger.tryTriggerTrap(level, hit, coal);
        helper.assertTrue(triggered, "registry hit on a disguise ore -> tryTriggerTrap returns true (caller cancels break)");
        helper.assertTrue(reg.get(hit) == null, "triggered trap entry removed from registry");
        helper.assertTrue(TrapSystem.get().pendingDelayedTaskCount() == before + 1,
                "one reaction-window task scheduled on trigger");
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void trapTriggerGhostGuardClearsEntryWithoutScheduling(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        TrapRegistry reg = TrapRegistry.get(level);
        BlockPos ghost = helper.absolutePos(new BlockPos(2, 1, 0));
        // 注册表还记着陷阱, 但该坐标方块是石头 (非伪装矿石族) -> 幽灵条目。
        reg.put(ghost, StaticTrapKind.TNT_VEIN);
        BlockState stone = Blocks.STONE.defaultBlockState();

        int before = TrapSystem.get().pendingDelayedTaskCount();
        boolean triggered = StaticTrapTrigger.tryTriggerTrap(level, ghost, stone);
        helper.assertFalse(triggered, "ghost entry (block not ore-family) -> not triggered, break proceeds normally");
        helper.assertTrue(reg.get(ghost) == null, "ghost entry removed by consistency guard");
        helper.assertTrue(TrapSystem.get().pendingDelayedTaskCount() == before,
                "ghost guard schedules no reaction-window task");
        helper.succeed();
    }

    // ============================================================
    // 探测: L5-7 只揭示非致死且只揭示下发的; L8+ 全揭示; 半径 0 空
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void trapScanFiltersLethalAndRevealsOnlyReturned(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        TrapRegistry reg = TrapRegistry.get(level);
        BlockPos center = helper.absolutePos(new BlockPos(1, 1, 1));
        // 2 非致死 (假矿/崩塌) + 2 致死 (TNT/岩浆袋); 探测只读注册表, 无需世界方块。
        BlockPos fake = helper.absolutePos(new BlockPos(0, 1, 0));
        BlockPos collapse = helper.absolutePos(new BlockPos(2, 1, 0));
        BlockPos tnt = helper.absolutePos(new BlockPos(0, 1, 2));
        BlockPos lava = helper.absolutePos(new BlockPos(2, 1, 2));
        // 半径 8 的探测球会罩到相邻用例的格子, 注册表又是整个存档共用且落盘的: 别的用例漏下的条目不该算进本用例的个数,
        // 所以扫描结果只认自己登记的这四个坐标。
        Set<BlockPos> own = Set.of(fake, collapse, tnt, lava);
        try {
            reg.put(fake, StaticTrapKind.FAKE_ORE);
            reg.put(collapse, StaticTrapKind.COLLAPSING_TUNNEL);
            reg.put(tnt, StaticTrapKind.TNT_VEIN);
            reg.put(lava, StaticTrapKind.LAVA_POCKET);

            // L5-7 (lethalAllowed=false): 只下发 2 非致死, 且只揭示这 2 个 (致死被过滤的不揭示)。
            UUID low = UUID.randomUUID();
            List<BlockPos> nonLethal = ownOnly(TrapScanService.scanWorld(level, center, 8, false, low), own);
            helper.assertTrue(nonLethal.size() == 2, "L5-7 scan returns only 2 non-lethal, got " + nonLethal.size());
            helper.assertTrue(reg.isRevealed(low, fake) && reg.isRevealed(low, collapse),
                    "L5-7 reveals the 2 returned non-lethal traps");
            helper.assertFalse(reg.isRevealed(low, tnt) || reg.isRevealed(low, lava),
                    "L5-7 does NOT reveal lethal traps hidden by the filter");

            // L8+ (lethalAllowed=true): 4 个全收全揭示。
            UUID high = UUID.randomUUID();
            List<BlockPos> all = ownOnly(TrapScanService.scanWorld(level, center, 8, true, high), own);
            helper.assertTrue(all.size() == 4, "L8+ scan returns all 4 traps, got " + all.size());
            helper.assertTrue(reg.isRevealed(high, fake) && reg.isRevealed(high, collapse)
                            && reg.isRevealed(high, tnt) && reg.isRevealed(high, lava),
                    "L8+ reveals all 4 returned traps");

            // 半径 0 -> 空 (与 scan 上游门控一致), 且不揭示。
            UUID zero = UUID.randomUUID();
            helper.assertTrue(TrapScanService.scanWorld(level, center, 0, true, zero).isEmpty(), "radius 0 yields no hits");
            helper.assertFalse(reg.isRevealed(zero, fake), "radius 0 reveals nothing");
        } finally {
            // 清理本测试写入的注册表条目 (共享 level SavedData); 放在 finally 里, 断言中途失败也不把条目留进存档。
            reg.remove(fake);
            reg.remove(collapse);
            reg.remove(tnt);
            reg.remove(lava);
        }
        helper.succeed();
    }

    // ============================================================
    // 连锁: 已揭示位跳过 (方块保留, 不触发); 未揭示位触发 (移除+调度) 且不计产出
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void chainSkipsRevealedTrapKeepingBlock(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        // 手持正确档位镐: 新 chainable 谓词要求 isCorrectToolForDrops, 空手会使 coal origin 不可连锁 (整链不启动)。
        player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.NETHERITE_PICKAXE));
        TrapRegistry reg = TrapRegistry.get(level);
        ChainMiningEngine engine = new ChainMiningEngine();

        // coal_ore 矿脉: origin 与相邻的伪装陷阱; 陷阱已被该玩家探测揭示。
        helper.setBlock(new BlockPos(0, 1, 0), Blocks.COAL_ORE);
        helper.setBlock(new BlockPos(1, 1, 0), Blocks.COAL_ORE);
        BlockPos origin = helper.absolutePos(new BlockPos(0, 1, 0));
        BlockPos trap = helper.absolutePos(new BlockPos(1, 1, 0));
        try {
            reg.put(trap, StaticTrapKind.FAKE_ORE);
            reg.markRevealed(player.getUUID(), trap);

            List<BlockPos> produced = new ArrayList<>();
            int before = TrapSystem.get().pendingDelayedTaskCount();
            int broken = engine.chainBreak(player, origin, level, 16, (pos, block, drops) -> produced.add(pos));

            helper.assertTrue(broken == 0, "revealed trap is skipped, no chain break counted (broken=" + broken + ")");
            helper.assertFalse(produced.contains(trap), "revealed trap not in chain output settlement");
            helper.assertTrue(reg.get(trap) == StaticTrapKind.FAKE_ORE, "revealed trap entry preserved (not triggered)");
            helper.assertBlockPresent(Blocks.COAL_ORE, new BlockPos(1, 1, 0)); // 方块保留原地。
            helper.assertTrue(TrapSystem.get().pendingDelayedTaskCount() == before,
                    "revealed trap schedules no reaction-window task");
        } finally {
            // 注册表是共享的 level SavedData 且会落盘: 断言中途失败也要撤掉这一条, 不把它留进存档。
            reg.remove(trap);
        }
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void chainTriggersUnrevealedTrapExcludingItFromOutput(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        // 手持正确档位镐: 新 chainable 谓词要求 isCorrectToolForDrops, 空手会使 coal origin 不可连锁 (整链不启动)。
        player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.NETHERITE_PICKAXE));
        TrapRegistry reg = TrapRegistry.get(level);
        ChainMiningEngine engine = new ChainMiningEngine();

        helper.setBlock(new BlockPos(0, 1, 0), Blocks.COAL_ORE);
        helper.setBlock(new BlockPos(1, 1, 0), Blocks.COAL_ORE);
        BlockPos origin = helper.absolutePos(new BlockPos(0, 1, 0));
        BlockPos trap = helper.absolutePos(new BlockPos(1, 1, 0));
        try {
            reg.put(trap, StaticTrapKind.TNT_VEIN); // 未揭示 (未 markRevealed)。

            List<BlockPos> produced = new ArrayList<>();
            int before = TrapSystem.get().pendingDelayedTaskCount();
            int broken = engine.chainBreak(player, origin, level, 16, (pos, block, drops) -> produced.add(pos));

            helper.assertTrue(broken == 0, "triggered trap is not counted as a chain break (broken=" + broken + ")");
            helper.assertFalse(produced.contains(trap), "triggered trap excluded from chain output settlement");
            helper.assertTrue(reg.get(trap) == null, "unrevealed trap triggered -> entry removed");
            helper.assertTrue(TrapSystem.get().pendingDelayedTaskCount() == before + 1,
                    "unrevealed trap trigger schedules one reaction-window task");
        } finally {
            // 这一条本该由被测的连锁引擎触发后移除; 引擎没走到那一步时它会留在共享且落盘的注册表里, 用例自己兜底撤掉。
            reg.remove(trap);
        }
        helper.succeed();
    }

    // ============================================================
    // 回归: damageTypeFor 与矿脉抗性联动 + KIND<->TrapType 双射 (保持不变)
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void trapEffectDamageTypesAreRecognizedByVeinResistance(GameTestHelper helper) {
        // 每种陷阱触发效果的伤害类型固定映射 (改触发效果引入战斗向来源即挂)。
        helper.assertTrue(StaticTrapTrigger.damageTypeFor(StaticTrapKind.TNT_VEIN) == DamageTypes.EXPLOSION,
                "TNT_VEIN triggers a (non-player) EXPLOSION");
        helper.assertTrue(StaticTrapTrigger.damageTypeFor(StaticTrapKind.FAKE_ORE) == DamageTypes.EXPLOSION,
                "FAKE_ORE triggers a (non-player) EXPLOSION");
        helper.assertTrue(StaticTrapTrigger.damageTypeFor(StaticTrapKind.LAVA_POCKET) == DamageTypes.LAVA,
                "LAVA_POCKET triggers LAVA damage");
        helper.assertTrue(StaticTrapTrigger.damageTypeFor(StaticTrapKind.COLLAPSING_TUNNEL) == DamageTypes.FALLING_BLOCK,
                "COLLAPSING_TUNNEL triggers FALLING_BLOCK damage");

        // 且每种映射类型都被矿脉抗性识别为陷阱专属来源 -> 减伤 (L5+, 矿洞内) 自动覆盖全部静态陷阱, 闭合审计 Critical。
        for (StaticTrapKind kind : StaticTrapKind.values()) {
            ResourceKey<DamageType> dt = StaticTrapTrigger.damageTypeFor(kind);
            helper.assertTrue(MinerSurvival.isTrapSource(sourceOf(helper, dt)),
                    kind + " effect damage type " + dt.location() + " must be recognized by miner vein resistance");
        }
        // 反向红线: 玩家点燃的 TNT (PLAYER_EXPLOSION) 与近战 (PLAYER_ATTACK) 不得被当陷阱伤软化 (守 PvP attrition)。
        helper.assertFalse(MinerSurvival.isTrapSource(sourceOf(helper, DamageTypes.PLAYER_EXPLOSION)),
                "PLAYER_EXPLOSION is NOT a trap source (PvP red line)");
        helper.assertFalse(MinerSurvival.isTrapSource(sourceOf(helper, DamageTypes.PLAYER_ATTACK)),
                "PLAYER_ATTACK is NOT a trap source (combat red line)");
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void staticTrapKindMapsToTrapTypeAndLethality(GameTestHelper helper) {
        // KIND <-> TrapType 双射。
        helper.assertTrue(StaticTrapKind.TNT_VEIN.trapType() == TrapType.TNT_VEIN, "TNT_VEIN -> TrapType.TNT_VEIN");
        helper.assertTrue(StaticTrapKind.LAVA_POCKET.trapType() == TrapType.LAVA_POCKET, "LAVA_POCKET -> TrapType.LAVA_POCKET");
        helper.assertTrue(StaticTrapKind.COLLAPSING_TUNNEL.trapType() == TrapType.COLLAPSING_TUNNEL, "COLLAPSING -> TrapType.COLLAPSING_TUNNEL");
        helper.assertTrue(StaticTrapKind.FAKE_ORE.trapType() == TrapType.FAKE_ORE, "FAKE_ORE -> TrapType.FAKE_ORE");
        // 致死分类 (探测按此分级: L5-7 仅非致死 / L8+ 含致死)。
        helper.assertTrue(StaticTrapKind.TNT_VEIN.trapType().lethal(), "TNT_VEIN is lethal");
        helper.assertTrue(StaticTrapKind.LAVA_POCKET.trapType().lethal(), "LAVA_POCKET is lethal");
        helper.assertFalse(StaticTrapKind.FAKE_ORE.trapType().lethal(), "FAKE_ORE is non-lethal");
        helper.assertFalse(StaticTrapKind.COLLAPSING_TUNNEL.trapType().lethal(), "COLLAPSING_TUNNEL is non-lethal");

        // TrapOreBlock KIND 属性对每个 kind 可 setValue/getValue 往返 (布点时 datapack 据此, 转换前瞬时存在)。
        for (StaticTrapKind k : StaticTrapKind.values()) {
            BlockState st = ModBlocks.TRAP_ORE.get().defaultBlockState().setValue(TrapOreBlock.KIND, k);
            helper.assertTrue(st.getValue(TrapOreBlock.KIND) == k, "TrapOreBlock KIND round-trips for " + k);
        }
        helper.succeed();
    }

    // ============================================================
    // 调试落点 (/mining trap place 命令核心): place 写伪装矿石 + 登记陷阱身份; 非法 skin 被拒。
    // 删 setBlock 或 registry.put -> 断言必挂; 删 isDisguiseOre 契约前置 -> 非法 skin 不再抛必挂。
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void trapDebugPlaceWritesSkinAndRegistersIdentity(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        TrapRegistry reg = TrapRegistry.get(level);
        BlockPos rel = new BlockPos(3, 1, 0);
        BlockPos pos = helper.absolutePos(rel);
        BlockState skin = Blocks.DEEPSLATE_IRON_ORE.defaultBlockState(); // 合法伪装矿石 (铁的深板岩变体)。
        BlockPos rel2 = new BlockPos(4, 1, 0);
        BlockPos pos2 = helper.absolutePos(rel2);

        try {
            BlockState placed = TrapDebugPlacement.place(level, pos, StaticTrapKind.TNT_VEIN, skin);
            // 目标位方块态 == skin, 且注册表登记为该 kind (世界只存真伪装矿石, 陷阱身份进注册表)。
            helper.assertTrue(placed == skin, "place returns the applied skin state");
            helper.assertTrue(level.getBlockState(pos).is(Blocks.DEEPSLATE_IRON_ORE),
                    "target block state set to the skin ore (deepslate iron)");
            helper.assertTrue(reg.get(pos) == StaticTrapKind.TNT_VEIN, "registry records the trap kind at the placed pos");

            // 非法 skin (非伪装矿石族, 如石头) 被拒: place 抛 IllegalArgumentException, 不写世界不登记。
            boolean threw = false;
            try {
                TrapDebugPlacement.place(level, pos2, StaticTrapKind.FAKE_ORE, Blocks.STONE.defaultBlockState());
            } catch (IllegalArgumentException rejected) {
                threw = true;
            }
            helper.assertTrue(threw, "place rejects a non-disguise-ore skin (stone) with IllegalArgumentException");
            helper.assertTrue(reg.get(pos2) == null, "rejected skin leaves no registry entry at that pos");
        } finally {
            // 清理共享 SavedData; 放在 finally 里, 断言中途失败也不把条目留进存档。
            // 非法 skin 万一没被拒, pos2 也会被登记, 一并撤掉。
            reg.remove(pos);
            reg.remove(pos2);
        }
        helper.succeed();
    }

    // ============================================================
    // 动态陷阱首次评估门: 进程内第一个 LevelTick 必须放行, 放行后 DG-4 降频仍生效。
    // 必须走 onLevelTick 真入口: 内层 DynamicTrapEngine.cooldownAllows 的纯函数用例锁不住这道外层门。
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH, timeoutTicks = 600)
    public static void dynamicTrapFirstLevelTickPassesEvalGate(GameTestHelper helper) {
        ServerLevel miningLevel = requireMiningLevel(helper);
        int evalInterval = MiningServices.config().dangerEvalIntervalTicks();
        helper.assertTrue(evalInterval >= 2,
                "前提校验: dangerEvalIntervalTicks 必须 >= 2 才能观测降频窗口, 当前 " + evalInterval);
        // 生产单例自开服起每 tick 都在跑, lastEvalTick 早已推进; "首次评估"只能在一个全新生命周期的实例上观测。
        TrapSystem fresh = new TrapSystem();
        helper.assertTrue(fresh.lastEvalTick() == Long.MIN_VALUE, "全新 TrapSystem 的 lastEvalTick 是未评估哨兵");

        long firstTick = miningLevel.getGameTime();
        fresh.onLevelTick(levelTickEnd(miningLevel));
        helper.assertTrue(fresh.lastEvalTick() == firstTick,
                "首次 LevelTick 必须放行并写下时间戳 (期望 " + firstTick + ", 实际 " + fresh.lastEvalTick() + ")");

        helper.startSequence()
                .thenIdle(evalInterval / 2)
                .thenExecute(() -> {
                    long inWindow = miningLevel.getGameTime();
                    helper.assertTrue(inWindow - firstTick < evalInterval,
                            "前提校验: 本步必须仍在评估周期内, 已过 " + (inWindow - firstTick) + " tick");
                    fresh.onLevelTick(levelTickEnd(miningLevel));
                    helper.assertTrue(fresh.lastEvalTick() == firstTick,
                            "周期内的 tick 必须被 DG-4 降频挡住, 时间戳不得推进");
                })
                .thenIdle(evalInterval)
                .thenExecute(() -> {
                    long dueTick = miningLevel.getGameTime();
                    helper.assertTrue(dueTick - firstTick >= evalInterval,
                            "前提校验: 本步必须已过一个评估周期, 已过 " + (dueTick - firstTick) + " tick");
                    fresh.onLevelTick(levelTickEnd(miningLevel));
                    helper.assertTrue(fresh.lastEvalTick() == dueTick,
                            "到期后必须再次放行并把时间戳推到当前 tick (期望 " + dueTick
                                    + ", 实际 " + fresh.lastEvalTick() + ")");
                })
                .thenSucceed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void trapInvalidateKeepsGlobalEvalClock(GameTestHelper helper) {
        ServerLevel miningLevel = requireMiningLevel(helper);
        TrapSystem fresh = new TrapSystem();
        long firstTick = miningLevel.getGameTime();
        fresh.onLevelTick(levelTickEnd(miningLevel));
        helper.assertTrue(fresh.lastEvalTick() == firstTick, "首次 LevelTick 放行并写下时间戳");

        // 滑动重置/实例释放只清引擎节流状态; 降频时钟是维度级的, 回写哨兵等于重置即可绕过 DG-4。
        fresh.invalidate(4321L);
        helper.assertTrue(fresh.lastEvalTick() == firstTick,
                "实例失效不得把全局降频时钟拨回哨兵 (期望 " + firstTick + ", 实际 " + fresh.lastEvalTick() + ")");
        helper.succeed();
    }

    // ============================================================
    // mine-worldgen-04: 静态陷阱预警线索与爆炸地形交互口径
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void staticTrapCueForCoversAllKindsWithExpectedCues(GameTestHelper helper) {
        for (StaticTrapKind kind : StaticTrapKind.values()) {
            StaticTrapTrigger.WarningCue cue = StaticTrapTrigger.cueFor(kind);
            helper.assertTrue(cue != null && cue.sound() != null && cue.source() != null && cue.particle() != null,
                    "静态陷阱 " + kind + " 的预警线索、音效与粒子不得为 null");
            helper.assertTrue(cue.volume() > 0.0f && cue.pitch() > 0.0f && cue.particleCount() > 0,
                    "静态陷阱 " + kind + " 的预警音量/音调/粒子数必须为正, 实得 " + cue);
        }
        StaticTrapTrigger.WarningCue tnt = StaticTrapTrigger.cueFor(StaticTrapKind.TNT_VEIN);
        helper.assertTrue(tnt.sound() == SoundEvents.TNT_PRIMED && DustParticleOptions.REDSTONE.equals(tnt.particle()),
                "TNT_VEIN 预警应为 TNT_PRIMED + REDSTONE 红尘, 实得 " + tnt);
        StaticTrapTrigger.WarningCue collapse = StaticTrapTrigger.cueFor(StaticTrapKind.COLLAPSING_TUNNEL);
        helper.assertTrue(collapse.sound() == SoundEvents.SAND_BREAK && collapse.yOffset() > 0.5,
                "COLLAPSING_TUNNEL 预警应为 SAND_BREAK 且顶部偏移, 实得 " + collapse);
        StaticTrapTrigger.WarningCue fake = StaticTrapTrigger.cueFor(StaticTrapKind.FAKE_ORE);
        helper.assertTrue(fake.sound() == SoundEvents.STONE_BREAK && fake.pitch() < 1.0f,
                "FAKE_ORE 预警应为低音调 STONE_BREAK, 实得 " + fake);
        StaticTrapTrigger.WarningCue lava = StaticTrapTrigger.cueFor(StaticTrapKind.LAVA_POCKET);
        helper.assertTrue(lava.sound() == SoundEvents.LAVA_POP && lava.particle() == ParticleTypes.FLAME,
                "LAVA_POCKET 预警应为 LAVA_POP + FLAME, 实得 " + lava);
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void staticTrapExplosionPreservesAdjacentStoneWhenMobGriefingDisabled(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos center = helper.absolutePos(new BlockPos(0, 1, 0));
        BlockPos adjacentStone = helper.absolutePos(new BlockPos(1, 1, 0));
        AABB sampleBox = new AABB(center).inflate(3.0);
        GameRules.BooleanValue mobGriefing = level.getGameRules().getRule(GameRules.RULE_MOBGRIEFING);
        boolean prevMobGriefing = mobGriefing.get();
        EntityBaseline<ItemEntity> drops = EntityBaseline.capture(level, ItemEntity.class, sampleBox);
        try {
            level.setBlock(center, Blocks.AIR.defaultBlockState(), 3);
            level.setBlock(adjacentStone, Blocks.STONE.defaultBlockState(), 3);

            mobGriefing.set(false, level.getServer());
            StaticTrapTrigger.fire(level, center, StaticTrapKind.FAKE_ORE);
            helper.assertTrue(level.getBlockState(adjacentStone).is(Blocks.STONE),
                    "mobGriefing=false 时 FAKE_ORE 引爆不得炸毁相邻石头");
            StaticTrapTrigger.fire(level, center, StaticTrapKind.TNT_VEIN);
            helper.assertTrue(level.getBlockState(adjacentStone).is(Blocks.STONE),
                    "mobGriefing=false 时 TNT_VEIN (MOB 交互) 引爆不得炸毁相邻石头");
            helper.assertTrue(drops.fresh().isEmpty(),
                    "mobGriefing=false 时静态陷阱引爆不得产生方块掉落物, 实得 " + drops.fresh().size());

            // FAKE_ORE 使用 NONE 交互，即使 mobGriefing=true 也不毁周围矿脉与箱子。
            mobGriefing.set(true, level.getServer());
            StaticTrapTrigger.fire(level, center, StaticTrapKind.FAKE_ORE);
            helper.assertTrue(level.getBlockState(adjacentStone).is(Blocks.STONE),
                    "mobGriefing=true 时 FAKE_ORE (NONE 交互) 引爆仍不得炸毁相邻石头");
            helper.assertTrue(drops.fresh().isEmpty(),
                    "FAKE_ORE (NONE 交互) 引爆不得产生掉落物, 实得 " + drops.fresh().size());
        } finally {
            mobGriefing.set(prevMobGriefing, level.getServer());
            level.setBlock(adjacentStone, Blocks.AIR.defaultBlockState(), 3);
            level.setBlock(center, Blocks.AIR.defaultBlockState(), 3);
            drops.discardFresh();
        }
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void staticTrapExplosionInteractionNeverUsesBlock(GameTestHelper helper) {
        helper.assertTrue(StaticTrapTrigger.explosionInteractionFor(StaticTrapKind.TNT_VEIN)
                        == Level.ExplosionInteraction.MOB,
                "TNT_VEIN 爆炸交互必须对齐规格 9.4 为 MOB");
        helper.assertTrue(StaticTrapTrigger.explosionInteractionFor(StaticTrapKind.FAKE_ORE)
                        == Level.ExplosionInteraction.NONE,
                "FAKE_ORE 爆炸交互必须为 NONE (仅伤实体不毁方块)");
        for (StaticTrapKind kind : StaticTrapKind.values()) {
            helper.assertTrue(StaticTrapTrigger.explosionInteractionFor(kind) != Level.ExplosionInteraction.BLOCK,
                    "静态陷阱 " + kind + " 严禁使用无视 mobGriefing 的 BLOCK 爆炸交互");
        }
        helper.succeed();
    }

    // ============================================================
    // mine-worldgen-06: 爆炸与活塞推拉不得绕过伪装陷阱并掉真矿
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void explosionDetonateClearsDisguiseTrapWithoutDroppingOre(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        TrapRegistry reg = TrapRegistry.get(level);
        BlockPos trapDiamond = helper.absolutePos(new BlockPos(0, 1, 0));
        BlockPos normalStone = helper.absolutePos(new BlockPos(2, 1, 0));
        AABB sampleBox = new AABB(trapDiamond).inflate(4.0);
        EntityBaseline<ItemEntity> drops = EntityBaseline.capture(level, ItemEntity.class, sampleBox);
        try {
            level.setBlock(trapDiamond, Blocks.DIAMOND_ORE.defaultBlockState(), 3);
            level.setBlock(normalStone, Blocks.STONE.defaultBlockState(), 3);
            reg.put(trapDiamond, StaticTrapKind.TNT_VEIN);

            Explosion explosion = new Explosion(level, null,
                    trapDiamond.getX() + 0.5, trapDiamond.getY() + 0.5, trapDiamond.getZ() + 0.5,
                    3.0f, false, Explosion.BlockInteraction.DESTROY, List.of(trapDiamond, normalStone));
            StaticTrapTrigger.handleExplosionDetonate(level, explosion, explosion.getToBlow());

            helper.assertFalse(explosion.getToBlow().contains(trapDiamond),
                    "破坏性爆炸必须把伪装钻石陷阱移出 affectedBlocks");
            helper.assertTrue(explosion.getToBlow().contains(normalStone),
                    "普通石头必须保留在 affectedBlocks 中不受误伤");
            helper.assertTrue(level.getBlockState(trapDiamond).isAir(),
                    "伪装钻石陷阱应被无掉落清除为空气");
            helper.assertTrue(reg.get(trapDiamond) == null,
                    "伪装钻石陷阱清除后必须从 TrapRegistry 移除");

            explosion.finalizeExplosion(false);
            List<ItemEntity> oreDrops = drops.fresh(e -> e.getItem().is(Items.DIAMOND)
                    || e.getItem().is(Items.DIAMOND_ORE));
            helper.assertTrue(oreDrops.isEmpty(),
                    "爆炸清除伪装钻石陷阱后不得掉落任何钻石/钻石矿, 实得 " + oreDrops.size());
            helper.assertTrue(level.getBlockState(normalStone).isAir(),
                    "普通石头应由 finalizeExplosion 正常炸毁 (证明爆炸结算确已执行)");
        } finally {
            reg.remove(trapDiamond);
            level.setBlock(trapDiamond, Blocks.AIR.defaultBlockState(), 3);
            level.setBlock(normalStone, Blocks.AIR.defaultBlockState(), 3);
            drops.discardFresh();
        }
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void explosionDetonateKeepInteractionLeavesDisguiseTrapIntact(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        TrapRegistry reg = TrapRegistry.get(level);
        BlockPos trapDiamond = helper.absolutePos(new BlockPos(0, 1, 0));
        try {
            level.setBlock(trapDiamond, Blocks.DIAMOND_ORE.defaultBlockState(), 3);
            reg.put(trapDiamond, StaticTrapKind.TNT_VEIN);

            Explosion keepExplosion = new Explosion(level, null,
                    trapDiamond.getX() + 0.5, trapDiamond.getY() + 0.5, trapDiamond.getZ() + 0.5,
                    3.0f, false, Explosion.BlockInteraction.KEEP, List.of(trapDiamond));
            StaticTrapTrigger.handleExplosionDetonate(level, keepExplosion, keepExplosion.getToBlow());

            helper.assertTrue(keepExplosion.getToBlow().contains(trapDiamond),
                    "BlockInteraction.KEEP 无损爆炸不得改动 affectedBlocks");
            helper.assertTrue(level.getBlockState(trapDiamond).is(Blocks.DIAMOND_ORE),
                    "BlockInteraction.KEEP 无损爆炸不得误删伪装钻石陷阱方块");
            helper.assertTrue(reg.get(trapDiamond) == StaticTrapKind.TNT_VEIN,
                    "BlockInteraction.KEEP 无损爆炸不得移除 TrapRegistry 条目");
        } finally {
            reg.remove(trapDiamond);
            level.setBlock(trapDiamond, Blocks.AIR.defaultBlockState(), 3);
        }
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void pistonExtendCancelsDisguiseOreAndAllowsNormalOre(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        TrapRegistry reg = TrapRegistry.get(level);
        BlockPos pistonPos = helper.absolutePos(new BlockPos(0, 1, 0));
        BlockPos orePos = helper.absolutePos(new BlockPos(1, 1, 0));
        BlockPos beyondPos = helper.absolutePos(new BlockPos(2, 1, 0));
        BlockPos slimeOrePos = helper.absolutePos(new BlockPos(1, 2, 0));
        BlockPos slimeBeyondPos = helper.absolutePos(new BlockPos(2, 2, 0));
        try {
            level.setBlock(pistonPos, Blocks.PISTON.defaultBlockState()
                    .setValue(PistonBaseBlock.FACING, Direction.EAST)
                    .setValue(PistonBaseBlock.EXTENDED, false), 3);
            level.setBlock(orePos, Blocks.GOLD_ORE.defaultBlockState(), 3);
            level.setBlock(beyondPos, Blocks.AIR.defaultBlockState(), 3);
            level.setBlock(slimeOrePos, Blocks.AIR.defaultBlockState(), 3);
            level.setBlock(slimeBeyondPos, Blocks.AIR.defaultBlockState(), 3);

            boolean normalBlocked = StaticTrapTrigger.shouldCancelPistonMove(level, pistonPos, Direction.EAST,
                    PistonEvent.PistonMoveType.EXTEND,
                    new PistonStructureResolver(level, pistonPos, Direction.EAST, true));
            helper.assertFalse(normalBlocked, "普通金矿必须允许活塞推动");

            reg.put(orePos, StaticTrapKind.FAKE_ORE);
            boolean trapBlocked = StaticTrapTrigger.shouldCancelPistonMove(level, pistonPos, Direction.EAST,
                    PistonEvent.PistonMoveType.EXTEND,
                    new PistonStructureResolver(level, pistonPos, Direction.EAST, true));
            helper.assertTrue(trapBlocked, "已登记的伪装金矿必须取消活塞 EXTEND");
            helper.assertTrue(reg.get(orePos) == StaticTrapKind.FAKE_ORE,
                    "取消活塞推动后陷阱注册条目必须保留");

            // 粘液块侧挂伪装金矿连带推动同样被 resolve() 纳入 toPush 并拦截。
            reg.remove(orePos);
            level.setBlock(orePos, Blocks.SLIME_BLOCK.defaultBlockState(), 3);
            level.setBlock(slimeOrePos, Blocks.GOLD_ORE.defaultBlockState(), 3);
            reg.put(slimeOrePos, StaticTrapKind.LAVA_POCKET);
            boolean slimeTrapBlocked = StaticTrapTrigger.shouldCancelPistonMove(level, pistonPos, Direction.EAST,
                    PistonEvent.PistonMoveType.EXTEND,
                    new PistonStructureResolver(level, pistonPos, Direction.EAST, true));
            helper.assertTrue(slimeTrapBlocked, "粘液块连带推动的伪装金矿必须取消活塞 EXTEND");
        } finally {
            reg.remove(orePos);
            reg.remove(slimeOrePos);
            level.setBlock(slimeBeyondPos, Blocks.AIR.defaultBlockState(), 3);
            level.setBlock(slimeOrePos, Blocks.AIR.defaultBlockState(), 3);
            level.setBlock(beyondPos, Blocks.AIR.defaultBlockState(), 3);
            level.setBlock(orePos, Blocks.AIR.defaultBlockState(), 3);
            level.setBlock(pistonPos, Blocks.AIR.defaultBlockState(), 3);
        }
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void pistonRetractCancelsStickyPullOnTrapAndAllowsRegularPiston(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        TrapRegistry reg = TrapRegistry.get(level);
        BlockPos pistonPos = helper.absolutePos(new BlockPos(0, 2, 0));
        BlockPos headPos = helper.absolutePos(new BlockPos(1, 2, 0));
        BlockPos trapDiamond = helper.absolutePos(new BlockPos(2, 2, 0));
        try {
            level.setBlock(helper.absolutePos(new BlockPos(2, 1, 0)), Blocks.AIR.defaultBlockState(), 3);
            level.setBlock(trapDiamond, Blocks.DIAMOND_ORE.defaultBlockState(), 3);
            reg.put(trapDiamond, StaticTrapKind.TNT_VEIN);

            // 粘性活塞收回会拉动 2 格外的伪装钻石矿，必须取消。
            level.setBlock(pistonPos, Blocks.STICKY_PISTON.defaultBlockState()
                    .setValue(PistonBaseBlock.FACING, Direction.EAST)
                    .setValue(PistonBaseBlock.EXTENDED, true), 2);
            level.setBlock(headPos, Blocks.PISTON_HEAD.defaultBlockState()
                    .setValue(PistonHeadBlock.FACING, Direction.EAST)
                    .setValue(PistonHeadBlock.TYPE, PistonType.STICKY), 2);
            boolean stickyBlocked = StaticTrapTrigger.shouldCancelPistonMove(level, pistonPos, Direction.EAST,
                    PistonEvent.PistonMoveType.RETRACT,
                    new PistonStructureResolver(level, pistonPos, Direction.EAST, false));
            helper.assertTrue(stickyBlocked, "粘性活塞 RETRACT 拉动伪装钻石陷阱必须被取消 (即使 PISTON_HEAD 仍在位)");
            helper.assertTrue(level.getBlockState(pistonPos).is(Blocks.STICKY_PISTON)
                            && level.getBlockState(headPos).is(Blocks.PISTON_HEAD),
                    "只读收回预检不得改动或破坏活塞底座与活塞头");

            // 粘液块侧挂伪装钻石矿连带收回同样被拦截。
            BlockPos sideTrap = helper.absolutePos(new BlockPos(2, 3, 0));
            try {
                reg.remove(trapDiamond);
                level.setBlock(trapDiamond, Blocks.SLIME_BLOCK.defaultBlockState(), 3);
                level.setBlock(sideTrap, Blocks.DIAMOND_ORE.defaultBlockState(), 3);
                level.setBlock(helper.absolutePos(new BlockPos(1, 3, 0)), Blocks.AIR.defaultBlockState(), 3);
                reg.put(sideTrap, StaticTrapKind.FAKE_ORE);
                boolean slimeRetractBlocked = StaticTrapTrigger.shouldCancelPistonMove(level, pistonPos, Direction.EAST,
                        PistonEvent.PistonMoveType.RETRACT,
                        new PistonStructureResolver(level, pistonPos, Direction.EAST, false));
                helper.assertTrue(slimeRetractBlocked, "粘性活塞经粘液块侧拉伪装钻石陷阱必须被取消");
            } finally {
                reg.remove(sideTrap);
                level.setBlock(sideTrap, Blocks.AIR.defaultBlockState(), 3);
                level.setBlock(trapDiamond, Blocks.DIAMOND_ORE.defaultBlockState(), 3);
                reg.put(trapDiamond, StaticTrapKind.TNT_VEIN);
            }

            // 普通活塞收回不拉方块 (Forge 47.3.0 在判 isSticky 前派发 Pre)，必须放行以防永久卡在伸出态。
            level.setBlock(pistonPos, Blocks.PISTON.defaultBlockState()
                    .setValue(PistonBaseBlock.FACING, Direction.EAST)
                    .setValue(PistonBaseBlock.EXTENDED, true), 2);
            level.setBlock(headPos, Blocks.PISTON_HEAD.defaultBlockState()
                    .setValue(PistonHeadBlock.FACING, Direction.EAST)
                    .setValue(PistonHeadBlock.TYPE, PistonType.DEFAULT), 2);
            boolean regularBlocked = StaticTrapTrigger.shouldCancelPistonMove(level, pistonPos, Direction.EAST,
                    PistonEvent.PistonMoveType.RETRACT,
                    new PistonStructureResolver(level, pistonPos, Direction.EAST, false));
            helper.assertFalse(regularBlocked, "普通活塞 RETRACT 不得被取消 (否则永久卡在伸出态)");
            helper.assertTrue(reg.get(trapDiamond) == StaticTrapKind.TNT_VEIN,
                    "普通活塞放行收回不得误删 2 格外的真陷阱条目");
        } finally {
            reg.remove(trapDiamond);
            level.setBlock(headPos, Blocks.AIR.defaultBlockState(), 2);
            level.setBlock(pistonPos, Blocks.AIR.defaultBlockState(), 3);
            level.setBlock(trapDiamond, Blocks.AIR.defaultBlockState(), 3);
        }
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void explosionAndPistonCleanGhostTrapEntryWithoutIntercepting(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        TrapRegistry reg = TrapRegistry.get(level);
        BlockPos pistonPos = helper.absolutePos(new BlockPos(0, 1, 0));
        BlockPos ghostPos = helper.absolutePos(new BlockPos(1, 1, 0));
        BlockPos beyondPos = helper.absolutePos(new BlockPos(2, 1, 0));
        try {
            level.setBlock(ghostPos, Blocks.STONE.defaultBlockState(), 3);
            level.setBlock(beyondPos, Blocks.AIR.defaultBlockState(), 3);
            reg.put(ghostPos, StaticTrapKind.TNT_VEIN);

            Explosion explosion = new Explosion(level, null,
                    ghostPos.getX() + 0.5, ghostPos.getY() + 0.5, ghostPos.getZ() + 0.5,
                    3.0f, false, Explosion.BlockInteraction.DESTROY, List.of(ghostPos));
            StaticTrapTrigger.handleExplosionDetonate(level, explosion, explosion.getToBlow());
            helper.assertTrue(reg.get(ghostPos) == null, "爆炸命中幽灵条目后必须清理 TrapRegistry");
            helper.assertTrue(explosion.getToBlow().contains(ghostPos),
                    "爆炸命中幽灵条目不得把普通石头移出 affectedBlocks");
            helper.assertTrue(level.getBlockState(ghostPos).is(Blocks.STONE),
                    "爆炸幽灵条目清理不得越权提前 destroyBlock 普通石头");

            reg.put(ghostPos, StaticTrapKind.FAKE_ORE);
            level.setBlock(pistonPos, Blocks.PISTON.defaultBlockState()
                    .setValue(PistonBaseBlock.FACING, Direction.EAST)
                    .setValue(PistonBaseBlock.EXTENDED, false), 3);
            boolean ghostBlocked = StaticTrapTrigger.shouldCancelPistonMove(level, pistonPos, Direction.EAST,
                    PistonEvent.PistonMoveType.EXTEND,
                    new PistonStructureResolver(level, pistonPos, Direction.EAST, true));
            helper.assertFalse(ghostBlocked, "活塞命中幽灵条目不得取消推动");
            helper.assertTrue(reg.get(ghostPos) == null, "活塞命中幽灵条目后必须清理 TrapRegistry");
        } finally {
            reg.remove(ghostPos);
            level.setBlock(beyondPos, Blocks.AIR.defaultBlockState(), 3);
            level.setBlock(ghostPos, Blocks.AIR.defaultBlockState(), 3);
            level.setBlock(pistonPos, Blocks.AIR.defaultBlockState(), 3);
        }
        helper.succeed();
    }

    // ============================================================
    // mine-worldgen-07: 静态崩塌复用 isCollapsible 白名单并落下真实方块态
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void staticCollapseCeilingPreservesOreAndDropsRealStoneBlockState(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos trapPos = helper.absolutePos(new BlockPos(0, 1, 0));
        BlockPos gapPos = helper.absolutePos(new BlockPos(0, 2, 0));
        BlockPos ceilingPos = helper.absolutePos(new BlockPos(0, 3, 0));
        BlockPos aboveCeilingPos = helper.absolutePos(new BlockPos(0, 4, 0));
        AABB sampleBox = new AABB(trapPos).inflate(2.0, 5.0, 2.0);
        EntityBaseline<FallingBlockEntity> falling = EntityBaseline.capture(level, FallingBlockEntity.class, sampleBox);
        try {
            level.setBlock(trapPos, Blocks.AIR.defaultBlockState(), 3);
            level.setBlock(gapPos, Blocks.AIR.defaultBlockState(), 3);

            // 首块是钻石矿 (上方有石头): 必须直接放弃，不得吞掉矿石也不得越过矿石拉落上方石头。
            level.setBlock(ceilingPos, Blocks.DIAMOND_ORE.defaultBlockState(), 3);
            level.setBlock(aboveCeilingPos, Blocks.STONE.defaultBlockState(), 3);
            StaticTrapTrigger.fire(level, trapPos, StaticTrapKind.COLLAPSING_TUNNEL);
            helper.assertTrue(level.getBlockState(ceilingPos).is(Blocks.DIAMOND_ORE),
                    "mine-worldgen-07: 静态崩塌不得吞掉头顶钻石矿");
            helper.assertTrue(level.getBlockState(aboveCeilingPos).is(Blocks.STONE),
                    "mine-worldgen-07: 首块不可坍塌时应直接放弃，不得越过钻石矿拉落上方石头");
            helper.assertTrue(falling.fresh().isEmpty(),
                    "头顶钻石矿时不得生成 FallingBlockEntity, 实得 " + falling.fresh().size());

            // 首块是玩家方块 (橡木木板): 同样放弃。
            level.setBlock(ceilingPos, Blocks.OAK_PLANKS.defaultBlockState(), 3);
            StaticTrapTrigger.fire(level, trapPos, StaticTrapKind.COLLAPSING_TUNNEL);
            helper.assertTrue(level.getBlockState(ceilingPos).is(Blocks.OAK_PLANKS),
                    "mine-worldgen-07: 静态崩塌不得吞掉玩家放置的木板");
            helper.assertTrue(falling.fresh().isEmpty(),
                    "头顶木板时不得生成 FallingBlockEntity, 实得 " + falling.fresh().size());

            // 首块是可坍塌石头: 源格清为空气，且下落实体保留 STONE 真实方块态而非砂砾。
            level.setBlock(aboveCeilingPos, Blocks.AIR.defaultBlockState(), 3);
            level.setBlock(ceilingPos, Blocks.STONE.defaultBlockState(), 3);
            StaticTrapTrigger.fire(level, trapPos, StaticTrapKind.COLLAPSING_TUNNEL);
            helper.assertTrue(level.getBlockState(ceilingPos).isAir(),
                    "FallingBlockEntity.fall 应自动清空源格石头为空气");
            List<FallingBlockEntity> spawned = falling.fresh();
            helper.assertTrue(spawned.size() == 1,
                    "头顶石头坍塌应生成恰好 1 个 FallingBlockEntity, 实得 " + spawned.size());
            helper.assertTrue(spawned.get(0).getBlockState().is(Blocks.STONE),
                    "mine-worldgen-07: 下落实体方块态应为真实 STONE 而非砂砾, 实得 "
                            + spawned.get(0).getBlockState());
        } finally {
            falling.discardFresh();
            level.setBlock(aboveCeilingPos, Blocks.AIR.defaultBlockState(), 3);
            level.setBlock(ceilingPos, Blocks.AIR.defaultBlockState(), 3);
            level.setBlock(gapPos, Blocks.AIR.defaultBlockState(), 3);
            level.setBlock(trapPos, Blocks.AIR.defaultBlockState(), 3);
        }
        helper.succeed();
    }

    // ============================================================
    // mine-worldgen-09: TrapDisguiseConverter#convertChunk 幂等性与上下文覆盖
    // ============================================================

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = "trap_disguise_converter")
    public static void trapDisguiseConverterReplacesAllKindsIdempotently(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        TrapRegistry reg = TrapRegistry.get(level);
        StaticTrapKind[] kinds = StaticTrapKind.values();
        Map<StaticTrapKind, BlockPos> positions = new EnumMap<>(StaticTrapKind.class);
        Map<StaticTrapKind, BlockState> firstPassSkins = new EnumMap<>(StaticTrapKind.class);
        for (int i = 0; i < kinds.length; i++) {
            positions.put(kinds[i], helper.absolutePos(new BlockPos(0, 1 + i * 2, 0)));
        }
        BlockPos controlStone = helper.absolutePos(new BlockPos(0, 1 + kinds.length * 2, 0));
        LevelChunk chunk = level.getChunkAt(controlStone);
        TrapDisguiseConverter converter = new TrapDisguiseConverter();

        try {
            for (StaticTrapKind kind : kinds) {
                BlockPos pos = positions.get(kind);
                reg.remove(pos);
                level.setBlock(pos, ModBlocks.TRAP_ORE.get().defaultBlockState()
                        .setValue(TrapOreBlock.KIND, kind), 3);
            }
            reg.remove(controlStone);
            level.setBlock(controlStone, Blocks.STONE.defaultBlockState(), 3);

            chunk.setUnsaved(false);
            converter.convertChunk(level, chunk, Difficulty.HARD);

            helper.assertTrue(chunk.isUnsaved(),
                    "首次转换存在 trap_ore 时必须调用 chunk.setUnsaved(true) 以便伪装落盘");
            for (StaticTrapKind kind : kinds) {
                BlockPos pos = positions.get(kind);
                BlockState disguised = level.getBlockState(pos);
                helper.assertFalse(disguised.is(ModBlocks.TRAP_ORE.get()),
                        "KIND=" + kind + " 转换后不得残留 trap_ore");
                helper.assertTrue(TrapDisguise.isDisguiseOre(disguised),
                        "KIND=" + kind + " 转换后必须为合法伪装矿石, 实得 " + disguised);
                helper.assertTrue(reg.get(pos) == kind,
                        "KIND=" + kind + " 必须在 TrapRegistry 登记一致种类, 实得 " + reg.get(pos));
                firstPassSkins.put(kind, disguised);
            }
            helper.assertTrue(level.getBlockState(controlStone).is(Blocks.STONE)
                            && reg.get(controlStone) == null,
                    "对照普通石头不得被 convertChunk 改写或误登记");

            // 二次调用必须完全幂等: 方块态不重随机、注册表不变、不重复标脏。
            chunk.setUnsaved(false);
            converter.convertChunk(level, chunk, Difficulty.HARD);
            helper.assertFalse(chunk.isUnsaved(),
                    "已转换区块二次调用 convertChunk 不得重复标脏");
            for (StaticTrapKind kind : kinds) {
                BlockPos pos = positions.get(kind);
                helper.assertTrue(level.getBlockState(pos).equals(firstPassSkins.get(kind)),
                        "二次 convertChunk 不得改写 KIND=" + kind + " 的既有伪装皮肤");
                helper.assertTrue(reg.get(pos) == kind,
                        "二次 convertChunk 不得改动 KIND=" + kind + " 的注册表条目");
            }
        } finally {
            for (BlockPos pos : positions.values()) {
                reg.remove(pos);
                level.setBlock(pos, Blocks.AIR.defaultBlockState(), 3);
            }
            reg.remove(controlStone);
            level.setBlock(controlStone, Blocks.AIR.defaultBlockState(), 3);
        }
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = "trap_disguise_converter")
    public static void trapDisguiseConverterHonorsVerticalNeighborDeepslateContext(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        TrapRegistry reg = TrapRegistry.get(level);
        BlockPos stoneBase = helper.absolutePos(new BlockPos(0, 1, 0));
        BlockPos stoneTrap = helper.absolutePos(new BlockPos(0, 2, 0));
        BlockPos stoneAbove = helper.absolutePos(new BlockPos(0, 3, 0));
        BlockPos deepslateBase = helper.absolutePos(new BlockPos(0, 5, 0));
        BlockPos deepslateTrap = helper.absolutePos(new BlockPos(0, 6, 0));
        BlockPos deepslateAbove = helper.absolutePos(new BlockPos(0, 7, 0));
        LevelChunk chunk = level.getChunkAt(stoneTrap);
        TrapDisguiseConverter converter = new TrapDisguiseConverter();

        try {
            level.setBlock(stoneBase, Blocks.STONE.defaultBlockState(), 3);
            level.setBlock(stoneTrap, ModBlocks.TRAP_ORE.get().defaultBlockState()
                    .setValue(TrapOreBlock.KIND, StaticTrapKind.TNT_VEIN), 3);
            level.setBlock(stoneAbove, Blocks.AIR.defaultBlockState(), 3);

            level.setBlock(deepslateBase, Blocks.DEEPSLATE.defaultBlockState(), 3);
            level.setBlock(deepslateTrap, ModBlocks.TRAP_ORE.get().defaultBlockState()
                    .setValue(TrapOreBlock.KIND, StaticTrapKind.LAVA_POCKET), 3);
            level.setBlock(deepslateAbove, Blocks.AIR.defaultBlockState(), 3);

            converter.convertChunk(level, chunk, Difficulty.MEDIUM);
            BlockState stoneSkin = level.getBlockState(stoneTrap);
            BlockState deepslateSkin = level.getBlockState(deepslateTrap);

            helper.assertTrue(TrapDisguise.isDisguiseOre(stoneSkin)
                            && TrapDisguise.isStoneFamily(stoneSkin)
                            && !TrapDisguise.isDeepslateFamily(stoneSkin),
                    "MEDIUM 难度下石头邻格 trap_ore 应转为石头变体伪装矿, 实得 " + stoneSkin);
            helper.assertTrue(TrapDisguise.isDisguiseOre(deepslateSkin)
                            && TrapDisguise.isDeepslateFamily(deepslateSkin),
                    "MEDIUM 难度下深板岩邻格 trap_ore 应转为深板岩变体伪装矿, 实得 " + deepslateSkin);
            helper.assertTrue(reg.get(stoneTrap) == StaticTrapKind.TNT_VEIN
                            && reg.get(deepslateTrap) == StaticTrapKind.LAVA_POCKET,
                    "两种上下文陷阱均须按原 KIND 登记进 TrapRegistry");

            converter.convertChunk(level, chunk, Difficulty.MEDIUM);
            helper.assertTrue(level.getBlockState(stoneTrap).equals(stoneSkin)
                            && level.getBlockState(deepslateTrap).equals(deepslateSkin),
                    "二次调用 convertChunk 不得改变已选定的石头/深板岩伪装皮肤");
        } finally {
            reg.remove(stoneTrap);
            reg.remove(deepslateTrap);
            level.setBlock(deepslateAbove, Blocks.AIR.defaultBlockState(), 3);
            level.setBlock(deepslateTrap, Blocks.AIR.defaultBlockState(), 3);
            level.setBlock(deepslateBase, Blocks.AIR.defaultBlockState(), 3);
            level.setBlock(stoneAbove, Blocks.AIR.defaultBlockState(), 3);
            level.setBlock(stoneTrap, Blocks.AIR.defaultBlockState(), 3);
            level.setBlock(stoneBase, Blocks.AIR.defaultBlockState(), 3);
        }
        helper.succeed();
    }

    // ---- 测试辅助 ----

    /** 把 nearby 返回的 Entry 列表投影成坐标列表 (断言收集内容)。 */
    private static List<BlockPos> positions(List<TrapRegistry.Entry> entries) {
        List<BlockPos> out = new ArrayList<>(entries.size());
        for (TrapRegistry.Entry e : entries) {
            out.add(e.pos());
        }
        return out;
    }

    /** 从探测结果里只留下本用例自己登记的坐标 (注册表整个存档共用, 球内可能有别的用例留下的条目)。 */
    private static List<BlockPos> ownOnly(List<BlockPos> hits, Set<BlockPos> own) {
        List<BlockPos> out = new ArrayList<>(hits.size());
        for (BlockPos pos : hits) {
            if (own.contains(pos)) {
                out.add(pos);
            }
        }
        return out;
    }

    /** 矿山维度未加载直接 helper.fail 报出来, 不静默跳过。 */
    private static ServerLevel requireMiningLevel(GameTestHelper helper) {
        ServerLevel miningLevel = helper.getLevel().getServer().getLevel(MiningConstants.MINING_LEVEL);
        if (miningLevel == null) {
            helper.fail("前提校验: 矿山维度 " + MiningConstants.MINING_LEVEL.location() + " 必须已加载");
        }
        return miningLevel;
    }

    /** 构造一个 SERVER/END 相位、矿山维度的 LevelTickEvent (走 TrapSystem 的真实订阅入口, 不绕过端/相位/维度三道门)。 */
    private static TickEvent.LevelTickEvent levelTickEnd(ServerLevel level) {
        return new TickEvent.LevelTickEvent(LogicalSide.SERVER, TickEvent.Phase.END, level, () -> true);
    }

    /** 由 DamageType 键构造一个该类型的 DamageSource (供断言 isTrapSource 分类; 从伤害类型注册表取 Holder)。 */
    private static DamageSource sourceOf(GameTestHelper helper, ResourceKey<DamageType> key) {
        return new DamageSource(helper.getLevel().registryAccess()
                .registryOrThrow(Registries.DAMAGE_TYPE).getHolderOrThrow(key));
    }
}
