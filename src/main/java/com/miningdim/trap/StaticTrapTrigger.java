package com.miningdim.trap;

import com.miningdim.core.MiningConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.damagesource.DamageType;
import net.minecraft.world.damagesource.DamageTypes;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.piston.PistonBaseBlock;
import net.minecraft.world.level.block.piston.PistonStructureResolver;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.PushReaction;
import net.minecraftforge.event.level.BlockEvent;
import net.minecraftforge.event.level.ExplosionEvent;
import net.minecraftforge.event.level.PistonEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * 静态陷阱触发器 (协议级伪装版)。用户裁决后世界里已无可被识破的 trap_ore —— 陷阱身份改由 {@link TrapRegistry}
 * 持有 (伪装矿石坐标 -> {@link StaticTrapKind}), 本触发器监听 {@link BlockEvent.BreakEvent}, 玩家挖到的坐标一旦
 * 命中注册表即视为陷阱, 取消该破坏 (吞掉方块、无掉落)、从注册表移除、经 {@link TrapSystem#scheduleDelayed} 反应窗口
 * 后落地对应效果 (爆炸/岩浆/落石)。
 *
 * 取消事件即闭合经济与经验 (economy-04 语义: 取消的 BreakEvent 不入账): 本器挂 {@link EventPriority#HIGHEST}
 * 先于矿工/经济的默认优先级 handler 跑, 取消后二者 (均未开 receiveCanceled) 自动不再处理该块 —— 挖陷阱不计矿物计数、
 * 不发矿工经验、不触发连锁。
 *
 * 一致性守卫: 注册表命中但该坐标方块已不是伪装矿石族 (幽灵条目, 如被其它机制换成石头) -> 移除条目 + WARN, 不取消、
 * 不触发, 放行正常破坏。
 *
 * 伤害来源纪律 (与矿脉抗性联动, 无需专属 DamageSource): 四类效果一律用 {@link com.miningdim.job.miner.MinerSurvival#isTrapSource}
 * 已识别的原版环境伤类型 —— TNT/假矿走非玩家 {@link DamageTypes#EXPLOSION} (排除 PLAYER_EXPLOSION, 守 PvP 红线),
 * 岩浆袋走 {@link DamageTypes#LAVA}, 崩塌走 {@link DamageTypes#FALLING_BLOCK}。{@link #damageTypeFor} 暴露该映射供回归测试锁死。
 *
 * 反应窗口经 {@link TrapSystem#scheduleDelayed} 延迟到矿洞 tick 主线程落地。{@link Level#destroyBlock} 不会 post
 * BreakEvent (原版), 故取消原事件后自行 destroyBlock 不会递归触发本器; 连锁引擎复用 {@link #detonate} 亦同。
 */
public final class StaticTrapTrigger {

    private static final Logger LOGGER = LoggerFactory.getLogger("miningdim/trap/trigger");

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public void onBlockBreak(BlockEvent.BreakEvent event) {
        if (!(event.getLevel() instanceof ServerLevel level)) {
            return; // 客户端预测破坏: 不触发 (服务端权威)。
        }
        if (!level.dimension().equals(MiningConstants.MINING_LEVEL)) {
            return; // 陷阱只在矿洞维度; 防御性守卫 (异常放置不触发)。
        }
        if (tryTriggerTrap(level, event.getPos().immutable(), event.getState())) {
            // 命中并触发: 取消原破坏, 让矿工/经济的默认优先级 handler 不再处理该块 (不计数/不发经验/不连锁)。
            event.setCanceled(true);
        }
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public void onExplosionDetonate(ExplosionEvent.Detonate event) {
        if (!(event.getLevel() instanceof ServerLevel level)) {
            return;
        }
        if (!level.dimension().equals(MiningConstants.MINING_LEVEL)) {
            return;
        }
        handleExplosionDetonate(level, event.getExplosion(), event.getAffectedBlocks());
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public void onPistonPre(PistonEvent.Pre event) {
        if (!(event.getLevel() instanceof ServerLevel level)) {
            return;
        }
        if (!level.dimension().equals(MiningConstants.MINING_LEVEL)) {
            return;
        }
        if (shouldCancelPistonMove(level, event.getPos(), event.getDirection(),
                event.getPistonMoveType(), event.getStructureHelper())) {
            event.setCanceled(true);
        }
    }

    /**
     * 爆炸绕过防线内核 (mine-worldgen-06, 包级可见供 GameTest 直调)。
     *
     * <p>Forge 47.3.0 中 {@code Explosion#explode()} 即使在 {@code BlockInteraction.KEEP} ({@code NONE} 或
     * {@code mobGriefing=false}) 下仍会填充 {@code toBlow} 并派发 {@link ExplosionEvent.Detonate}，必须先判
     * {@link Explosion#interactsWithBlocks()}，否则无损爆炸会误删陷阱。命中的真伪装矿采用无掉落清除
     * ({@code destroyBlock(pos, false)})，避免连锁引爆卡顿与延迟队列残留；幽灵条目仅清注册表并打 WARN。
     */
    static void handleExplosionDetonate(ServerLevel level, Explosion explosion, List<BlockPos> affectedBlocks) {
        if (!explosion.interactsWithBlocks() || affectedBlocks.isEmpty()) {
            return;
        }
        TrapRegistry registry = TrapRegistry.get(level);
        Iterator<BlockPos> it = affectedBlocks.iterator();
        while (it.hasNext()) {
            BlockPos pos = it.next().immutable();
            if (registry.get(pos) == null) {
                continue;
            }
            BlockState state = level.getBlockState(pos);
            if (TrapDisguise.isDisguiseOre(state)) {
                registry.remove(pos);
                it.remove();
                level.destroyBlock(pos, false);
            } else {
                registry.remove(pos);
                LOGGER.warn("[miningdim] trap registry ghost entry at {} during explosion (block {} is not a disguise ore), removed without intercepting",
                        pos, state.getBlock());
            }
        }
    }

    /**
     * 活塞推拉绕过防线内核 (mine-worldgen-06, 包级可见供 GameTest 直调)。
     *
     * <p>规避三个 Forge 47.3.0 {@link PistonBaseBlock#triggerEvent} 源码坑:
     * <ol>
     *   <li>{@code triggerEvent} 在检查 {@code this.isSticky} 之前就派发 {@code RETRACT} 的
     *       {@link PistonEvent.Pre}，必须对普通活塞 ({@link Blocks#PISTON}) 收回早退，否则会永久卡在伸出态。</li>
     *   <li>{@code RETRACT} 的 {@code PistonEvent.Pre} 派发时，{@code pistonPos.relative(facing)} 仍是
     *       {@link Blocks#PISTON_HEAD} ({@code PushReaction.BLOCK})，原版是在更晚的 {@code moveBlocks} 内才将其
     *       暂置为空气；直接调 {@code event.getStructureHelper().resolve()} 会撞上活塞头恒返 {@code false}。
     *       同时绝不能在事件内临时 {@code setBlock(headPos, AIR)}，因为 {@code PistonHeadBlock#onRemove} 会
     *       顺手 {@code destroyBlock} 炸掉仍在原位的活塞底座。因此此处使用纯只读虚拟空位求解器
     *       {@link StickyRetractResolver}，把 {@code headPos} 处的活塞头/移动中活塞视作空气。</li>
     *   <li>{@code EXTEND} (及无活塞头的 {@code RETRACT}) 必须先调 {@link PistonStructureResolver#resolve()}
     *       再读 {@code getToPush()} 与 {@code getToDestroy()} (自动覆盖粘液块/蜂蜜块连带推拉)。</li>
     * </ol>
     */
    static boolean shouldCancelPistonMove(ServerLevel level, BlockPos pistonPos, Direction facing,
                                          PistonEvent.PistonMoveType moveType,
                                          @Nullable PistonStructureResolver resolver) {
        if (moveType == PistonEvent.PistonMoveType.RETRACT && level.getBlockState(pistonPos).is(Blocks.PISTON)) {
            return false;
        }
        List<BlockPos> toPush;
        List<BlockPos> toDestroy;
        if (moveType == PistonEvent.PistonMoveType.RETRACT && hasRetractingHead(level, pistonPos.relative(facing))) {
            StickyRetractResolver retractResolver = new StickyRetractResolver(level, pistonPos, facing);
            if (!retractResolver.resolve()) {
                return false;
            }
            toPush = retractResolver.toPush;
            toDestroy = retractResolver.toDestroy;
        } else {
            if (resolver == null || !resolver.resolve()) {
                return false;
            }
            toPush = resolver.getToPush();
            toDestroy = resolver.getToDestroy();
        }
        TrapRegistry registry = TrapRegistry.get(level);
        boolean pushBlocked = scanPistonTargetsForTrap(level, registry, toPush);
        boolean destroyBlocked = scanPistonTargetsForTrap(level, registry, toDestroy);
        return pushBlocked || destroyBlocked;
    }

    private static boolean hasRetractingHead(ServerLevel level, BlockPos headPos) {
        BlockState headState = level.getBlockState(headPos);
        return headState.is(Blocks.PISTON_HEAD) || headState.is(Blocks.MOVING_PISTON);
    }

    /**
     * 纯只读粘性活塞收回求解器：与原版 {@link PistonStructureResolver} 语义一致 (12 格上限、
     * {@code canStickTo} 粘液/蜂蜜块分支、{@code PushReaction.DESTROY})，仅把待收回的 {@code headPos}
     * ({@code PISTON_HEAD}/{@code MOVING_PISTON}) 在读视角视作空气，零世界写、不触发 {@code PistonHeadBlock#onRemove}。
     */
    private static final class StickyRetractResolver {
        private final ServerLevel level;
        private final BlockPos pistonPos;
        private final BlockPos headPos;
        private final BlockPos startPos;
        private final Direction pistonDirection;
        private final Direction pullDirection;
        private final List<BlockPos> toPush = new ArrayList<>();
        private final List<BlockPos> toDestroy = new ArrayList<>();

        StickyRetractResolver(ServerLevel level, BlockPos pistonPos, Direction facing) {
            this.level = level;
            this.pistonPos = pistonPos.immutable();
            this.headPos = pistonPos.relative(facing).immutable();
            this.startPos = pistonPos.relative(facing, 2).immutable();
            this.pistonDirection = facing;
            this.pullDirection = facing.getOpposite();
        }

        private BlockState virtualState(BlockPos pos) {
            return pos.equals(headPos) ? Blocks.AIR.defaultBlockState() : level.getBlockState(pos);
        }

        boolean resolve() {
            BlockState startState = virtualState(startPos);
            if (startState.isAir()
                    || !PistonBaseBlock.isPushable(startState, level, startPos, pullDirection, false, pistonDirection)) {
                return false;
            }
            if (startState.getPistonPushReaction() != PushReaction.NORMAL
                    && !startState.is(Blocks.PISTON)
                    && !startState.is(Blocks.STICKY_PISTON)) {
                return false;
            }
            if (!addBlockLine(startPos, pullDirection)) {
                return false;
            }
            for (int i = 0; i < toPush.size(); i++) {
                BlockPos pos = toPush.get(i);
                if (virtualState(pos).isStickyBlock() && !addBranchingBlocks(pos)) {
                    return false;
                }
            }
            return true;
        }

        private boolean addBlockLine(BlockPos origin, Direction moveDir) {
            BlockState state = virtualState(origin);
            if (state.isAir()
                    || !PistonBaseBlock.isPushable(state, level, origin, pullDirection, false, moveDir)
                    || origin.equals(pistonPos)
                    || toPush.contains(origin)) {
                return true;
            }
            int stickyCount = 1;
            if (stickyCount + toPush.size() > PistonStructureResolver.MAX_PUSH_DEPTH) {
                return false;
            }
            while (state.isStickyBlock()) {
                BlockPos back = origin.relative(pullDirection.getOpposite(), stickyCount);
                BlockState prev = state;
                state = virtualState(back);
                if (state.isAir()
                        || !(prev.canStickTo(state) && state.canStickTo(prev))
                        || !PistonBaseBlock.isPushable(state, level, back, pullDirection, false,
                                pullDirection.getOpposite())
                        || back.equals(pistonPos)) {
                    break;
                }
                stickyCount++;
                if (stickyCount + toPush.size() > PistonStructureResolver.MAX_PUSH_DEPTH) {
                    return false;
                }
            }
            int added = 0;
            for (int i = stickyCount - 1; i >= 0; i--) {
                toPush.add(origin.relative(pullDirection.getOpposite(), i).immutable());
                added++;
            }
            int step = 1;
            while (true) {
                BlockPos ahead = origin.relative(pullDirection, step).immutable();
                int hitIdx = toPush.indexOf(ahead);
                if (hitIdx > -1) {
                    reorderAtCollision(added, hitIdx);
                    for (int k = 0; k <= hitIdx + added; k++) {
                        BlockPos pos = toPush.get(k);
                        if (virtualState(pos).isStickyBlock() && !addBranchingBlocks(pos)) {
                            return false;
                        }
                    }
                    return true;
                }
                BlockState aheadState = virtualState(ahead);
                if (aheadState.isAir()) {
                    return true;
                }
                if (!PistonBaseBlock.isPushable(aheadState, level, ahead, pullDirection, true, pullDirection)
                        || ahead.equals(pistonPos)) {
                    return false;
                }
                if (aheadState.getPistonPushReaction() == PushReaction.DESTROY) {
                    toDestroy.add(ahead);
                    return true;
                }
                if (toPush.size() >= PistonStructureResolver.MAX_PUSH_DEPTH) {
                    return false;
                }
                toPush.add(ahead);
                added++;
                step++;
            }
        }

        private void reorderAtCollision(int added, int hitIdx) {
            List<BlockPos> prefix = new ArrayList<>(toPush.subList(0, hitIdx));
            List<BlockPos> tail = new ArrayList<>(toPush.subList(toPush.size() - added, toPush.size()));
            List<BlockPos> middle = new ArrayList<>(toPush.subList(hitIdx, toPush.size() - added));
            toPush.clear();
            toPush.addAll(prefix);
            toPush.addAll(tail);
            toPush.addAll(middle);
        }

        private boolean addBranchingBlocks(BlockPos pos) {
            BlockState base = virtualState(pos);
            for (Direction dir : Direction.values()) {
                if (dir.getAxis() != pullDirection.getAxis()) {
                    BlockPos neighbor = pos.relative(dir);
                    BlockState neighborState = virtualState(neighbor);
                    if (neighborState.canStickTo(base) && base.canStickTo(neighborState)
                            && !addBlockLine(neighbor, dir)) {
                        return false;
                    }
                }
            }
            return true;
        }
    }

    private static boolean scanPistonTargetsForTrap(ServerLevel level, TrapRegistry registry,
                                                    List<BlockPos> positions) {
        boolean blocked = false;
        for (BlockPos raw : positions) {
            BlockPos pos = raw.immutable();
            if (registry.get(pos) == null) {
                continue;
            }
            BlockState state = level.getBlockState(pos);
            if (TrapDisguise.isDisguiseOre(state)) {
                blocked = true;
            } else {
                registry.remove(pos);
                LOGGER.warn("[miningdim] trap registry ghost entry at {} during piston move (block {} is not a disguise ore), removed without canceling",
                        pos, state.getBlock());
            }
        }
        return blocked;
    }

    /**
     * 内核 (可直调测试, 不依赖 BreakEvent/维度门): 若 pos 命中注册表且方块仍是伪装矿石 -> 移除条目 + {@link #detonate},
     * 返回 true (调用方取消原破坏事件)。命中但方块已非伪装矿石族 (幽灵条目) -> 移除条目 + WARN, 返回 false (放行正常破坏)。
     * 未命中 -> 返回 false。
     */
    public static boolean tryTriggerTrap(ServerLevel level, BlockPos pos, BlockState state) {
        TrapRegistry registry = TrapRegistry.get(level);
        StaticTrapKind kind = registry.get(pos);
        if (kind == null) {
            return false; // 非陷阱 (真矿石 / 普通方块): 不干预。
        }
        if (!TrapDisguise.isDisguiseOre(state)) {
            // 幽灵条目: 注册表还记着陷阱, 但该坐标方块已不是任何伪装矿石 (被换/被清)。移除条目防误触, 放行正常破坏。
            registry.remove(pos);
            LOGGER.warn("[miningdim] trap registry ghost entry at {} (block {} is not a disguise ore), removed without triggering",
                    pos, state.getBlock());
            return false;
        }
        registry.remove(pos);
        detonate(level, pos, kind);
        return true;
    }

    /** 静态陷阱触发瞬间的预警表现 (音效 + 粒子; TR-1 / 设计文档 9.4)。 */
    public record WarningCue(
            SoundEvent sound,
            SoundSource source,
            float volume,
            float pitch,
            ParticleOptions particle,
            double yOffset,
            int particleCount,
            double spreadXZ,
            double spreadY,
            double speed) {
    }

    /**
     * 各静态陷阱种类的预警线索纯映射 (对齐设计文档 9.4 与 {@link DynamicTrapEngine} 惯例)。
     */
    public static WarningCue cueFor(StaticTrapKind kind) {
        return switch (kind) {
            case TNT_VEIN -> new WarningCue(SoundEvents.TNT_PRIMED, SoundSource.BLOCKS, 1.0f, 1.0f,
                    DustParticleOptions.REDSTONE, 0.5, 12, 0.3, 0.3, 0.02);
            case COLLAPSING_TUNNEL -> new WarningCue(SoundEvents.SAND_BREAK, SoundSource.BLOCKS, 1.0f, 0.8f,
                    ParticleTypes.SMOKE, 1.2, 10, 0.3, 0.2, 0.01);
            case FAKE_ORE -> new WarningCue(SoundEvents.STONE_BREAK, SoundSource.BLOCKS, 1.0f, 0.5f,
                    ParticleTypes.SMOKE, 0.5, 8, 0.25, 0.25, 0.02);
            case LAVA_POCKET -> new WarningCue(SoundEvents.LAVA_POP, SoundSource.BLOCKS, 1.0f, 0.9f,
                    ParticleTypes.FLAME, 0.5, 10, 0.25, 0.25, 0.02);
        };
    }

    /**
     * 各静态陷阱爆炸的地形交互口径 (设计文档 9.4): {@code TNT_VEIN} 用 {@link Level.ExplosionInteraction#MOB}
     * (受 {@code mobGriefing} 约束), {@code FAKE_ORE} 用 {@link Level.ExplosionInteraction#NONE}
     * (仅伤实体、不毁周围矿脉与箱子), 绝不使用无视 {@code mobGriefing} 的 {@code BLOCK}。
     */
    public static Level.ExplosionInteraction explosionInteractionFor(StaticTrapKind kind) {
        return switch (kind) {
            case TNT_VEIN -> Level.ExplosionInteraction.MOB;
            case FAKE_ORE, LAVA_POCKET, COLLAPSING_TUNNEL -> Level.ExplosionInteraction.NONE;
        };
    }

    /**
     * 触发某坐标的静态陷阱: 吞掉方块 (无掉落, {@link Level#destroyBlock} 不 post BreakEvent 故不递归) +
     * 立即播预警音效与粒子 + 反应窗口后落地效果。供 BreakEvent 路径 (取消原破坏后自行清块) 与连锁引擎
     * (未揭示陷阱被连锁触及时) 共用。调用方须已从注册表移除该条目。
     */
    public static void detonate(ServerLevel level, BlockPos pos, StaticTrapKind kind) {
        level.destroyBlock(pos, false);
        emitWarningCue(level, pos, kind);
        long dueTick = level.getGameTime() + kind.trapType().reactionWindowTicks();
        TrapSystem.get().scheduleDelayed(dueTick, () -> fire(level, pos, kind));
    }

    private static void emitWarningCue(ServerLevel level, BlockPos pos, StaticTrapKind kind) {
        WarningCue cue = cueFor(kind);
        double cx = pos.getX() + 0.5;
        double cy = pos.getY() + 0.5;
        double cz = pos.getZ() + 0.5;
        level.playSound(null, cx, cy, cz, cue.sound(), cue.source(), cue.volume(), cue.pitch());
        level.sendParticles(cue.particle(), cx, pos.getY() + cue.yOffset(), cz,
                cue.particleCount(), cue.spreadXZ(), cue.spreadY(), cue.spreadXZ(), cue.speed());
    }

    /** 反应窗口到点后落地陷阱效果 (主线程执行, 由 TrapSystem 延迟队列驱动; 包级可见供测试同步触发)。 */
    static void fire(ServerLevel level, BlockPos pos, StaticTrapKind kind) {
        switch (kind) {
            case TNT_VEIN, FAKE_ORE -> explode(level, pos, kind.trapType().damage(), explosionInteractionFor(kind));
            case LAVA_POCKET -> revealLava(level, pos);
            case COLLAPSING_TUNNEL -> collapseCeiling(level, pos);
        }
    }

    /** 非玩家爆炸 (source null -> DamageTypes.EXPLOSION, 非 PLAYER_EXPLOSION): power = TrapType.damage。 */
    private static void explode(ServerLevel level, BlockPos pos, float power,
                                Level.ExplosionInteraction interaction) {
        level.explode(null, pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5, power, interaction);
    }

    /** 原位喷出一格岩浆 (体积 <= 2x2x2 取 1 格, 9.4); 接触走原版 LAVA 伤害。挖后该格已成空气, 仅当仍为空气时放。 */
    private static void revealLava(ServerLevel level, BlockPos pos) {
        if (level.isLoaded(pos) && level.getBlockState(pos).isAir()) {
            level.setBlock(pos, Blocks.LAVA.defaultBlockState(), Block.UPDATE_ALL);
        }
    }

    /**
     * 头顶承重方块坍塌落块 (FALLING_BLOCK): 从触发点上方 1-5 格找第一块非空气非流体方块,
     * 复用 {@link DynamicTrapEngine#isCollapsible} 白名单 (与动态坍塌 F036 同口径): 首块不可坍塌
     * (如矿石/玩家方块) 直接放弃而不继续上找; 可坍塌则直接由 {@link FallingBlockEntity#fall}
     * 清空源格并落下真实方块态 (不再无差别替换为砂砾)。
     */
    private static void collapseCeiling(ServerLevel level, BlockPos pos) {
        BlockPos source = null;
        BlockState sourceState = null;
        for (int dy = 1; dy <= 5; dy++) {
            BlockPos c = pos.above(dy);
            if (!level.isLoaded(c)) {
                break;
            }
            BlockState bs = level.getBlockState(c);
            if (!bs.isAir() && bs.getFluidState().isEmpty()) {
                source = c;
                sourceState = bs;
                break;
            }
        }
        if (source == null || !DynamicTrapEngine.isCollapsible(sourceState)) {
            return;
        }
        FallingBlockEntity fb = FallingBlockEntity.fall(level, source, sourceState);
        fb.setHurtsEntities(TrapType.COLLAPSING_TUNNEL.damage(), (int) TrapParams.COLLAPSE_DAMAGE_CAP);
    }

    /**
     * 各静态陷阱种类触发时实际造成伤害的原版 DamageType (回归锚: 断言全部落在 {@code MinerSurvival.isTrapSource} 集合内,
     * 从而矿脉抗性必然覆盖; 若未来改触发效果引入战斗向来源, 此映射改动即被测试拦下)。
     */
    public static ResourceKey<DamageType> damageTypeFor(StaticTrapKind kind) {
        return switch (kind) {
            case TNT_VEIN, FAKE_ORE -> DamageTypes.EXPLOSION;
            case LAVA_POCKET -> DamageTypes.LAVA;
            case COLLAPSING_TUNNEL -> DamageTypes.FALLING_BLOCK;
        };
    }
}
