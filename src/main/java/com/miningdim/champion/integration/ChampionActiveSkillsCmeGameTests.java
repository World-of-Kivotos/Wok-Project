package com.miningdim.champion.integration;

import com.miningdim.champion.AffixQuality;
import com.miningdim.core.MiningConstants;
import com.miningdim.testutil.EntityBaseline;
import com.miningdim.testutil.MockGameTestPlayers;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LightningBolt;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Zombie;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.entity.living.LivingHurtEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * champion-active-skills-01 回归: 电磁蓄力 / 天雷 / 利刃华尔兹 / 小男孩在每 tick 推进循环内调用
 * player.hurt(source=champion) 时，若玩家触发同步魔法反伤 (如塔罗正义) 将残血冠军当场击杀，
 * onChampionDeath 会从同一张状态表 remove(uuid)；改用键快照 + 双参条件摘除后不得抛
 * ConcurrentModificationException。
 *
 * 注意: wok-champion 不依赖 wok-job-tarot，此处通过临时 LivingHurtEvent 监听器模拟同步反伤；
 * 且 mock 玩家必须用 survival 模式并等过 spawnInvulnerableTime (60 tick)，否则原版 hurt 提前返回 false。
 * 电磁/天雷/利刃各放 2 只到点 1 HP 冠军 (各自打独立 survival 玩家避开 AoeImmunityBuffer 与无敌帧) + 1 只未到点存活冠军，
 * 消除 HashMap 桶序偶然性: 任意桶序下必有至少一只在表尾之前被同步摘除。
 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class ChampionActiveSkillsCmeGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "champion_attack";
    private static final long SPAWN_INVULNERABLE_WAIT_TICKS = 65L;
    private static final int TIMEOUT_TICKS = 200;

    private ChampionActiveSkillsCmeGameTests() {
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH, timeoutTicks = TIMEOUT_TICKS)
    public static void electroChargeReflectKillDoesNotThrowCme(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        ServerPlayer p1 = MockGameTestPlayers.makeMockSurvivalServerPlayerWithChannel(helper);
        ServerPlayer p2 = MockGameTestPlayers.makeMockSurvivalServerPlayerWithChannel(helper);
        helper.runAfterDelay(SPAWN_INVULNERABLE_WAIT_TICKS, () -> {
            BlockPos base = helper.absolutePos(new BlockPos(1, 2, 1));
            EntityBaseline<ItemEntity> drops = EntityBaseline.capture(level, ItemEntity.class, new AABB(base).inflate(3.0D));
            Zombie z1 = spawnIdleZombie(level, base.getX() + 0.5D, base.getY(), base.getZ() + 0.5D, 1.0F);
            Zombie z2 = spawnIdleZombie(level, base.getX() + 1.5D, base.getY(), base.getZ() + 0.5D, 1.0F);
            Zombie z3 = spawnIdleZombie(level, base.getX() + 0.5D, base.getY(), base.getZ() + 1.5D, 20.0F);
            ChampionElectroChargeHandler handler = new ChampionElectroChargeHandler();
            int[] reflectHits = {0};
            Consumer<LivingHurtEvent> reflect = reflectKiller(level, Set.of(p1.getUUID(), p2.getUUID()),
                    Set.of(z1.getUUID(), z2.getUUID()), reflectHits);
            MinecraftForge.EVENT_BUS.register(handler);
            MinecraftForge.EVENT_BUS.addListener(EventPriority.NORMAL, false, LivingHurtEvent.class, reflect);
            try {
                placeReadyPlayer(p1, base.getX() + 0.5D, base.getY(), base.getZ() + 0.5D);
                // 水平与竖直拉出 AOE 半径之外, 避免 z1 引爆顺带触发 p2 的原版受击无敌帧 (同帧内立即 logout)。
                placeReadyPlayer(p2, base.getX() + 12.5D, base.getY() + 30.0D, base.getZ() + 0.5D);
                z1.setTarget(p1);
                z2.setTarget(p2);
                z3.setTarget(p1);
                long now = level.getGameTime();
                handler.seedChargingForTest(z1, level, p1.getX(), p1.getY(), p1.getZ(), AffixQuality.COMMON, now);
                handler.seedChargingForTest(z2, level, p2.getX(), p2.getY(), p2.getZ(), AffixQuality.COMMON, now);
                handler.seedChargingForTest(z3, level, p1.getX(), p1.getY(), p1.getZ(), AffixQuality.COMMON, now + 100L);

                handler.advanceCharges(level.getServer(), now);

                helper.assertTrue(reflectHits[0] >= 2, "两只到点电磁冠军都必须触发同步反伤, 实得 " + reflectHits[0]);
                helper.assertFalse(z1.isAlive() || z2.isAlive(), "1 HP 电磁冠军被反伤后必须死亡");
                helper.assertFalse(handler.hasTrackedState(z1.getUUID()) || handler.hasTrackedState(z2.getUUID()),
                        "死亡电磁冠军的状态条目必须已被摘除");
                helper.assertTrue(z3.isAlive() && handler.hasTrackedState(z3.getUUID()),
                        "未到点的第三只电磁冠军必须存活且保留在状态表中");
            } finally {
                MinecraftForge.EVENT_BUS.unregister(reflect);
                MinecraftForge.EVENT_BUS.unregister(handler);
                z1.discard();
                z2.discard();
                z3.discard();
                drops.discardFresh();
                MockGameTestPlayers.logout(p1);
                MockGameTestPlayers.logout(p2);
            }
            helper.succeed();
        });
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH, timeoutTicks = TIMEOUT_TICKS)
    public static void thunderReflectKillDoesNotThrowCme(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        ServerPlayer p1 = MockGameTestPlayers.makeMockSurvivalServerPlayerWithChannel(helper);
        ServerPlayer p2 = MockGameTestPlayers.makeMockSurvivalServerPlayerWithChannel(helper);
        helper.runAfterDelay(SPAWN_INVULNERABLE_WAIT_TICKS, () -> {
            BlockPos base = helper.absolutePos(new BlockPos(1, 2, 1));
            BlockPos p2Pos = base.offset(12, 30, 0);
            AABB box = new AABB(base).inflate(3.0D);
            EntityBaseline<ItemEntity> drops = EntityBaseline.capture(level, ItemEntity.class, box);
            EntityBaseline<LightningBolt> bolts1 = EntityBaseline.capture(level, LightningBolt.class, box);
            EntityBaseline<LightningBolt> bolts2 = EntityBaseline.capture(level, LightningBolt.class,
                    new AABB(p2Pos).inflate(2.0D));
            Zombie z1 = spawnIdleZombie(level, base.getX() + 0.5D, base.getY(), base.getZ() + 0.5D, 1.0F);
            Zombie z2 = spawnIdleZombie(level, base.getX() + 1.5D, base.getY(), base.getZ() + 0.5D, 1.0F);
            Zombie z3 = spawnIdleZombie(level, base.getX() + 0.5D, base.getY(), base.getZ() + 1.5D, 20.0F);
            ChampionThunderHandler handler = new ChampionThunderHandler();
            int[] reflectHits = {0};
            Consumer<LivingHurtEvent> reflect = reflectKiller(level, Set.of(p1.getUUID(), p2.getUUID()),
                    Set.of(z1.getUUID(), z2.getUUID()), reflectHits);
            MinecraftForge.EVENT_BUS.register(handler);
            MinecraftForge.EVENT_BUS.addListener(EventPriority.NORMAL, false, LivingHurtEvent.class, reflect);
            try {
                placeReadyPlayer(p1, base.getX() + 0.5D, base.getY(), base.getZ() + 0.5D);
                placeReadyPlayer(p2, p2Pos.getX() + 0.5D, p2Pos.getY(), p2Pos.getZ() + 0.5D);
                long now = level.getGameTime();
                handler.seedTelegraphForTest(z1, level, p1.getX(), p1.getY(), p1.getZ(), AffixQuality.COMMON, now);
                handler.seedTelegraphForTest(z2, level, p2.getX(), p2.getY(), p2.getZ(), AffixQuality.COMMON, now);
                handler.seedTelegraphForTest(z3, level, p1.getX(), p1.getY(), p1.getZ(), AffixQuality.COMMON, now + 100L);

                handler.advanceTelegraphs(level.getServer(), now);

                helper.assertTrue(reflectHits[0] >= 2, "两只到点天雷冠军都必须触发同步反伤, 实得 " + reflectHits[0]);
                helper.assertFalse(z1.isAlive() || z2.isAlive(), "1 HP 天雷冠军被反伤后必须死亡");
                helper.assertFalse(handler.hasTrackedState(z1.getUUID()) || handler.hasTrackedState(z2.getUUID()),
                        "死亡天雷冠军的状态条目必须已被摘除");
                helper.assertTrue(z3.isAlive() && handler.hasTrackedState(z3.getUUID()),
                        "未到点的第三只天雷冠军必须存活且保留在状态表中");
            } finally {
                MinecraftForge.EVENT_BUS.unregister(reflect);
                MinecraftForge.EVENT_BUS.unregister(handler);
                z1.discard();
                z2.discard();
                z3.discard();
                bolts1.discardFresh();
                bolts2.discardFresh();
                drops.discardFresh();
                MockGameTestPlayers.logout(p1);
                MockGameTestPlayers.logout(p2);
            }
            helper.succeed();
        });
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH, timeoutTicks = TIMEOUT_TICKS)
    public static void bladeWaltzReflectKillDoesNotThrowCme(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        ServerPlayer p1 = MockGameTestPlayers.makeMockSurvivalServerPlayerWithChannel(helper);
        ServerPlayer p2 = MockGameTestPlayers.makeMockSurvivalServerPlayerWithChannel(helper);
        helper.runAfterDelay(SPAWN_INVULNERABLE_WAIT_TICKS, () -> {
            BlockPos centerRel = new BlockPos(1, 2, 1);
            BlockPos base = helper.absolutePos(centerRel);
            Map<BlockPos, BlockState> savedBlocks = prepareFlatSafeFloor(level, base);
            EntityBaseline<ItemEntity> drops = EntityBaseline.capture(level, ItemEntity.class, new AABB(base).inflate(3.0D));
            Zombie z1 = spawnIdleZombie(level, base.getX() + 0.5D, base.getY(), base.getZ() + 0.5D, 1.0F);
            Zombie z2 = spawnIdleZombie(level, base.getX() + 0.5D, base.getY(), base.getZ() + 0.5D, 1.0F);
            Zombie z3 = spawnIdleZombie(level, base.getX() + 0.5D, base.getY(), base.getZ() + 0.5D, 20.0F);
            ChampionBladeWaltzHandler handler = new ChampionBladeWaltzHandler();
            int[] reflectHits = {0};
            Consumer<LivingHurtEvent> reflect = reflectKiller(level, Set.of(p1.getUUID(), p2.getUUID()),
                    Set.of(z1.getUUID(), z2.getUUID()), reflectHits);
            MinecraftForge.EVENT_BUS.register(handler);
            MinecraftForge.EVENT_BUS.addListener(EventPriority.NORMAL, false, LivingHurtEvent.class, reflect);
            try {
                placeReadyPlayer(p1, base.getX() + 0.5D, base.getY(), base.getZ() + 0.5D);
                placeReadyPlayer(p2, base.getX() + 0.5D, base.getY(), base.getZ() + 0.5D);
                long now = level.getGameTime();
                handler.seedStrikingForTest(z1, level, p1.getUUID(), AffixQuality.COMMON, now);
                handler.seedStrikingForTest(z2, level, p2.getUUID(), AffixQuality.COMMON, now);
                handler.seedStrikingForTest(z3, level, p1.getUUID(), AffixQuality.COMMON, now + 100L);

                handler.advanceActiveCombos(level.getServer(), now);

                helper.assertTrue(reflectHits[0] >= 2, "两只到点利刃华尔兹冠军都必须触发同步反伤, 实得 " + reflectHits[0]);
                helper.assertFalse(z1.isAlive() || z2.isAlive(), "1 HP 利刃华尔兹冠军被反伤后必须死亡");
                helper.assertFalse(handler.hasTrackedState(z1.getUUID()) || handler.hasTrackedState(z2.getUUID()),
                        "死亡利刃华尔兹冠军的状态条目必须已被摘除");
                helper.assertTrue(z3.isAlive() && handler.hasTrackedState(z3.getUUID()),
                        "未到点的第三只利刃华尔兹冠军必须存活且保留在状态表中");
            } finally {
                MinecraftForge.EVENT_BUS.unregister(reflect);
                MinecraftForge.EVENT_BUS.unregister(handler);
                z1.discard();
                z2.discard();
                z3.discard();
                drops.discardFresh();
                restoreBlocks(level, savedBlocks);
                MockGameTestPlayers.logout(p1);
                MockGameTestPlayers.logout(p2);
            }
            helper.succeed();
        });
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH, timeoutTicks = TIMEOUT_TICKS)
    public static void littleBoySingleEntryReflectKillDoesNotThrowCme(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        ServerPlayer player = MockGameTestPlayers.makeMockSurvivalServerPlayerWithChannel(helper);
        helper.runAfterDelay(SPAWN_INVULNERABLE_WAIT_TICKS, () -> {
            BlockPos base = helper.absolutePos(new BlockPos(1, 2, 1));
            EntityBaseline<ItemEntity> drops = EntityBaseline.capture(level, ItemEntity.class, new AABB(base).inflate(3.0D));
            Zombie z1 = spawnIdleZombie(level, base.getX() + 0.5D, base.getY(), base.getZ() + 0.5D, 1.0F);
            ChampionLittleBoyHandler handler = new ChampionLittleBoyHandler();
            int[] reflectHits = {0};
            Consumer<LivingHurtEvent> reflect = reflectKiller(level, Set.of(player.getUUID()),
                    Set.of(z1.getUUID()), reflectHits);
            MinecraftForge.EVENT_BUS.register(handler);
            MinecraftForge.EVENT_BUS.addListener(EventPriority.NORMAL, false, LivingHurtEvent.class, reflect);
            try {
                placeReadyPlayer(player, base.getX() + 0.5D, base.getY(), base.getZ() + 0.5D);
                long now = level.getGameTime();
                // 小男孩词条最低有效品质为超凡 (EPIC, aoePct=0.70); COMMON..RARE 为 0 占位不触发入伤。
                handler.seedChargingForTest(z1, level, AffixQuality.EPIC, now, 10_000.0D);

                handler.advanceCharges(level.getServer(), now);

                helper.assertTrue(reflectHits[0] >= 1, "单条目小男孩引爆必须触发同步反伤, 实得 " + reflectHits[0]);
                helper.assertFalse(z1.isAlive(), "1 HP 小男孩冠军被反伤后必须死亡");
                helper.assertFalse(handler.hasTrackedState(z1.getUUID()),
                        "死亡小男孩冠军的状态条目必须已被摘除");
            } finally {
                MinecraftForge.EVENT_BUS.unregister(reflect);
                MinecraftForge.EVENT_BUS.unregister(handler);
                z1.discard();
                drops.discardFresh();
                MockGameTestPlayers.logout(player);
            }
            helper.succeed();
        });
    }

    private static Zombie spawnIdleZombie(ServerLevel level, double x, double y, double z, float hp) {
        Zombie zombie = new Zombie(EntityType.ZOMBIE, level);
        zombie.setNoAi(true);
        zombie.setSilent(true);
        zombie.moveTo(x, y, z, 0.0F, 0.0F);
        zombie.setHealth(hp);
        level.addFreshEntity(zombie);
        return zombie;
    }

    private static void placeReadyPlayer(ServerPlayer player, double x, double y, double z) {
        player.setHealth(player.getMaxHealth());
        player.invulnerableTime = 0;
        player.setPos(x, y, z);
    }

    private static Consumer<LivingHurtEvent> reflectKiller(ServerLevel level, Set<UUID> victimIds,
                                                           Set<UUID> targetChampionIds, int[] counter) {
        return event -> {
            if (victimIds.contains(event.getEntity().getUUID())
                    && event.getSource().getEntity() instanceof LivingEntity attacker
                    && targetChampionIds.contains(attacker.getUUID())
                    && attacker.isAlive()) {
                counter[0]++;
                attacker.hurt(level.damageSources().magic(), 100.0F);
            }
        };
    }

    private static Map<BlockPos, BlockState> prepareFlatSafeFloor(ServerLevel level, BlockPos center) {
        Map<BlockPos, BlockState> saved = new HashMap<>();
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                BlockPos floor = center.offset(dx, -1, dz);
                saved.put(floor, level.getBlockState(floor));
                level.setBlock(floor, Blocks.STONE.defaultBlockState(), 2);
                for (int dy = 0; dy <= 1; dy++) {
                    BlockPos space = center.offset(dx, dy, dz);
                    saved.put(space, level.getBlockState(space));
                    level.setBlock(space, Blocks.AIR.defaultBlockState(), 2);
                }
            }
        }
        return saved;
    }

    private static void restoreBlocks(ServerLevel level, Map<BlockPos, BlockState> saved) {
        for (Map.Entry<BlockPos, BlockState> entry : saved.entrySet()) {
            level.setBlock(entry.getKey(), entry.getValue(), 2);
        }
    }
}
