package com.miningdim.champion.integration;

import com.miningdim.champion.AffixDef;
import com.miningdim.champion.AffixQuality;
import com.miningdim.champion.StarRank;
import com.miningdim.core.MiningConstants;
import com.miningdim.testutil.MockGameTestPlayers;
import com.mojang.authlib.GameProfile;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.TextColor;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.monster.Spider;
import net.minecraft.world.entity.monster.Zombie;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * launch/15-combat-minor 精英怪与主动技能回归用例
 * (champion-11 / champion-active-skills-08 / -09 / -10 / -11 / -12)。
 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class ChampionCombatMinorGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "champion_combat_minor";

    private ChampionCombatMinorGameTests() {
    }

    /** champion-11: BOSS 血条词条名按各自 AffixQuality.displayColor 着色，星级色仅作用于名称/星号/分隔符。 */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void bossBarAffixNamesCarryQualityDisplayColors(GameTestHelper helper) {
        Zombie champion = helper.spawn(EntityType.ZOMBIE, new BlockPos(1, 2, 1));
        Map<AffixDef, AffixQuality> affixes = new EnumMap<>(AffixDef.class);
        affixes.put(AffixDef.BURNING, AffixQuality.LEGENDARY);
        affixes.put(AffixDef.BLINK, AffixQuality.COMMON);
        ChampionPromoter.applyChampion(champion, 9, affixes);

        Component title = ChampionBossBarHandler.titleForTest(champion);
        helper.assertTrue(title != null, "9★ 精英怪应生成 BOSS 条标题");
        helper.assertTrue(title.getStyle().getColor() == null,
                "标题根组件不得统一套星级色，否则会干扰子组件独立着色");

        TextColor legendaryColor = findTranslatableColor(title, AffixDef.BURNING.displayNameKey());
        TextColor commonColor = findTranslatableColor(title, AffixDef.BLINK.displayNameKey());
        helper.assertTrue(legendaryColor != null
                        && legendaryColor.getValue() == AffixQuality.LEGENDARY.displayColor(),
                "闪耀词条色应等于 LEGENDARY.displayColor (0xE0B020), 实得=" + legendaryColor);
        helper.assertTrue(commonColor != null
                        && commonColor.getValue() == AffixQuality.COMMON.displayColor(),
                "普通词条色应等于 COMMON.displayColor (0xC8C8C8), 实得=" + commonColor);

        int tierRgb = StarRank.ofStar(9).barColorRgb();
        boolean starHasTierColor = title.getSiblings().stream()
                .anyMatch(s -> s.getString().contains("★")
                        && s.getStyle().getColor() != null
                        && s.getStyle().getColor().getValue() == tierRgb);
        helper.assertTrue(starHasTierColor, "星号段应保留 9★ 星级 signature 色");
        helper.succeed();
    }

    /** champion-active-skills-08: 1 格宽石隧道中 1.4 宽蜘蛛冠军不得被闪光/战术传送/利刃华尔兹瞬移进墙。 */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void wideSpiderRejectedFromOneBlockTunnelAcrossBlinkSkills(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos origin = helper.absolutePos(new BlockPos(0, 12, 0));
        Map<BlockPos, BlockState> saved = new LinkedHashMap<>();
        ServerPlayer player = MockGameTestPlayers.makeMockSurvivalServerPlayerWithChannel(helper);
        Spider spider = Objects.requireNonNull(EntityType.SPIDER.create(level));
        try {
            // 构造实心石块包围的 1 格宽隧道 (dx==0, dz in [-4..11]) 与 3x3 起点房 (dx,dz in [-1..1])。
            for (int dx = -6; dx <= 6; dx++) {
                for (int dz = -5; dz <= 12; dz++) {
                    for (int dy = 0; dy <= 4; dy++) {
                        boolean inTunnel = dy >= 1 && dy <= 3 && dx == 0 && dz >= -4 && dz <= 11;
                        boolean inChamber = dy >= 1 && dy <= 3 && dx >= -1 && dx <= 1 && dz >= -1 && dz <= 1;
                        BlockPos pos = origin.offset(dx, dy, dz);
                        saved.put(pos, level.getBlockState(pos));
                        level.setBlock(pos, (inTunnel || inChamber)
                                ? Blocks.AIR.defaultBlockState()
                                : Blocks.STONE.defaultBlockState(), 2);
                    }
                }
            }

            double sx = origin.getX() + 0.5D;
            double sy = origin.getY() + 1.0D;
            double sz = origin.getZ() + 0.5D;
            spider.moveTo(sx, sy, sz, 0.0F, 0.0F);
            level.addFreshEntity(spider);
            helper.assertTrue(spider.getBbWidth() > 1.0F, "前提: 蜘蛛体宽应大于 1 格");
            helper.assertTrue(KnockbackSafetyGuard.evaluateLanding(level, origin.offset(0, 1, 8)).outcome()
                    == KnockbackSafetyGuard.Outcome.SAFE, "前提: 隧道 1x2 柱应通过基础 evaluateLanding");
            helper.assertTrue(ChampionPhaseWalkHandler.noCollisionAt(level, spider, origin.offset(0, 1, 0)),
                    "前提: 3x3 起点房应容纳蜘蛛");
            helper.assertFalse(ChampionPhaseWalkHandler.noCollisionAt(level, spider, origin.offset(0, 1, 8)),
                    "前提: 1 格宽隧道应与蜘蛛碰撞箱冲突");

            long now = level.getGameTime();
            // 1. 闪光 (BLINK): 玩家面北站在 dz=+6，身后 dz=+8..+9 全是 1 格宽隧道 -> 放弃起预兆。
            player.teleportTo(level, sx, sy, origin.getZ() + 6.5D, 180.0F, 0.0F);
            ChampionBlinkHandler blink = new ChampionBlinkHandler();
            boolean blinkLocked = blink.tryBeginPremonitionForTest(spider, level, player, AffixQuality.COMMON, now);
            helper.assertFalse(blinkLocked,
                    "闪光不得把宽体蜘蛛锁定进 1 格宽隧道, landing=" + blink.premonitionLandingForTest(spider.getUUID()));

            // 2. 战术传送 (TACTICAL_BLINK): 玩家站在 dz=-3，远离方向 dz=+4..+8 全是 1 格宽隧道 -> 不位移。
            player.teleportTo(level, sx, sy, origin.getZ() - 3.5D, 0.0F, 0.0F);
            ChampionTacticalBlinkHandler tactical = new ChampionTacticalBlinkHandler();
            tactical.attemptDisengage(level, spider, player, 3, "test");
            helper.assertTrue(spider.distanceToSqr(sx, sy, sz) < 0.01D,
                    "战术传送不得把宽体蜘蛛瞬移进 1 格宽隧道, pos=" + spider.position());

            // 3. 利刃华尔兹 (BLADE_WALTZ): 玩家站在 dz=+6 (距蜘蛛 6 格 <= 12)，周围 1.5/2.0 环落点全是 1 格宽隧道 -> 跳过。
            player.teleportTo(level, sx, sy, origin.getZ() + 6.5D, 180.0F, 0.0F);
            ChampionBladeWaltzHandler waltz = new ChampionBladeWaltzHandler();
            waltz.seedStrikingForTest(spider, level, player.getUUID(), AffixQuality.COMMON, now);
            waltz.advanceActiveCombos(level.getServer(), now);
            helper.assertTrue(spider.distanceToSqr(sx, sy, sz) < 0.01D,
                    "利刃华尔兹不得把宽体蜘蛛瞬移进 1 格宽隧道, pos=" + spider.position());
        } finally {
            MockGameTestPlayers.logout(player);
            spider.discard();
            for (Map.Entry<BlockPos, BlockState> entry : saved.entrySet()) {
                level.setBlock(entry.getKey(), entry.getValue(), 2);
            }
        }
        helper.succeed();
    }

    /** champion-active-skills-09: 停服时强制实体化 PHASING 冠军，复位 noPhysics 并退回安全 lastValidPos。 */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void phaseWalkMaterializeAllRecoversEmbeddedChampionOnServerStopping(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos origin = helper.absolutePos(new BlockPos(0, 12, 0));
        BlockPos lastValidPos = origin.offset(0, 1, 0);
        BlockPos embedPos = origin.offset(4, 1, 0);
        Map<BlockPos, BlockState> saved = new LinkedHashMap<>();
        Zombie zombie = Objects.requireNonNull(EntityType.ZOMBIE.create(level));
        try {
            // 安全起点平台 (lastValidPos)
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    for (int dy = 0; dy <= 3; dy++) {
                        BlockPos pos = origin.offset(dx, dy, dz);
                        saved.put(pos, level.getBlockState(pos));
                        level.setBlock(pos, dy == 0
                                ? Blocks.STONE.defaultBlockState()
                                : Blocks.AIR.defaultBlockState(), 2);
                    }
                }
            }
            // 实心石块立方体 (embedPos 位于内部)
            for (int dx = 3; dx <= 5; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    for (int dy = 0; dy <= 3; dy++) {
                        BlockPos pos = origin.offset(dx, dy, dz);
                        saved.put(pos, level.getBlockState(pos));
                        level.setBlock(pos, Blocks.STONE.defaultBlockState(), 2);
                    }
                }
            }

            zombie.moveTo(embedPos.getX() + 0.5D, embedPos.getY(), embedPos.getZ() + 0.5D, 0.0F, 0.0F);
            zombie.noPhysics = true;
            level.addFreshEntity(zombie);

            ChampionPhaseWalkHandler handler = new ChampionPhaseWalkHandler();
            handler.seedPhasingForTest(zombie, level, lastValidPos, level.getGameTime() + 80L);
            helper.assertTrue(zombie.noPhysics, "前提: 冠军应处于 noPhysics 灵体态");
            helper.assertFalse(level.noCollision(zombie, zombie.getBoundingBox()),
                    "前提: 冠军当前坐标应嵌在实心石块内");
            helper.assertTrue(handler.hasTrackedState(zombie.getUUID()), "前提: 状态表应记录该冠军");

            handler.onServerStopping(new ServerStoppingEvent(level.getServer()));

            helper.assertFalse(zombie.noPhysics, "停服实体化后 noPhysics 必须复位为 false");
            helper.assertTrue(level.noCollision(zombie, zombie.getBoundingBox()),
                    "停服实体化后冠军碰撞箱必须无阻塞, pos=" + zombie.position());
            helper.assertTrue(zombie.blockPosition().equals(lastValidPos),
                    "停服实体化应退回 lastValidPos=" + lastValidPos + ", 实得=" + zombie.blockPosition());
            helper.assertFalse(handler.hasTrackedState(zombie.getUUID()),
                    "停服实体化后状态表必须清空");
        } finally {
            zombie.discard();
            for (Map.Entry<BlockPos, BlockState> entry : saved.entrySet()) {
                level.setBlock(entry.getKey(), entry.getValue(), 2);
            }
        }
        helper.succeed();
    }

    /** champion-active-skills-12: 小男孩起手打断门槛仅计入存活非旁观/非创造玩家 (1 生存 + 1 创造 + 1 旁观 = 120)。 */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void littleBoyExcludesSpectatorAndCreativeFromInterruptThreshold(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos anchor = helper.absolutePos(new BlockPos(1, 2, 1));
        ServerPlayer survival = MockGameTestPlayers.makeMockSurvivalServerPlayerWithChannel(helper);
        ServerPlayer creative = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        ServerPlayer spectator = makeMockSpectatorPlayer(level);
        Zombie champion = Objects.requireNonNull(EntityType.ZOMBIE.create(level));
        try {
            double cx = anchor.getX() + 0.5D;
            double cy = anchor.getY();
            double cz = anchor.getZ() + 0.5D;
            champion.moveTo(cx, cy, cz, 0.0F, 0.0F);
            level.addFreshEntity(champion);
            Map<AffixDef, AffixQuality> affixes = new EnumMap<>(AffixDef.class);
            affixes.put(AffixDef.LITTLE_BOY, AffixQuality.COMMON);
            ChampionPromoter.applyChampion(champion, 5, affixes);
            champion.setHealth(champion.getMaxHealth() * 0.4F);

            survival.teleportTo(level, cx + 2.0D, cy, cz, 0.0F, 0.0F);
            creative.teleportTo(level, cx - 2.0D, cy, cz, 0.0F, 0.0F);
            spectator.teleportTo(level, cx, cy, cz + 2.0D, 0.0F, 0.0F);
            helper.assertFalse(survival.isCreative() || survival.isSpectator(), "前提: survival 应为生存模式");
            helper.assertTrue(creative.isCreative() && !creative.isSpectator(), "前提: creative 应为创造模式");
            helper.assertTrue(spectator.isSpectator() && !spectator.isCreative(), "前提: spectator 应为旁观模式");

            ChampionLittleBoyHandler handler = new ChampionLittleBoyHandler();
            handler.maybeIgnite(champion, level, level.getGameTime());
            helper.assertTrue(handler.hasTrackedState(champion.getUUID()), "低于背水血线时小男孩应起手蓄力");
            double threshold = handler.trackedThresholdForTest(champion.getUUID());
            helper.assertTrue(Math.abs(threshold - 120.0D) < 1e-6D,
                    "1 生存 + 1 创造 + 1 旁观打断门槛应为 120.0, 实得=" + threshold);
        } finally {
            MockGameTestPlayers.logout(survival);
            MockGameTestPlayers.logout(creative);
            MockGameTestPlayers.logout(spectator);
            champion.discard();
        }
        helper.succeed();
    }

    private static ServerPlayer makeMockSpectatorPlayer(ServerLevel level) {
        ServerPlayer player = new ServerPlayer(
                level.getServer(), level, new GameProfile(UUID.randomUUID(), "test-spectator")) {
            @Override
            public boolean isSpectator() {
                return true;
            }

            @Override
            public boolean isCreative() {
                return false;
            }
        };
        Connection connection = new Connection(PacketFlow.SERVERBOUND);
        new EmbeddedChannel(connection);
        level.getServer().getPlayerList().placeNewPlayer(connection, player);
        return player;
    }

    private static TextColor findTranslatableColor(Component root, String key) {
        if (root.getContents() instanceof TranslatableContents tc && key.equals(tc.getKey())) {
            return root.getStyle().getColor();
        }
        for (Component sibling : root.getSiblings()) {
            TextColor found = findTranslatableColor(sibling, key);
            if (found != null) {
                return found;
            }
        }
        return null;
    }
}
