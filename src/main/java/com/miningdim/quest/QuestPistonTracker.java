package com.miningdim.quest;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.piston.PistonBaseBlock;
import net.minecraft.world.level.block.piston.PistonStructureResolver;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.PushReaction;
import net.minecraftforge.event.level.PistonEvent;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * 活塞推拉时同步迁移 {@link QuestPlacedBlocks} 的放置标记 (quest-marriage-02)。
 *
 * 独立落于 {@code com.miningdim.quest} 避免反向依赖 {@code wok-mining} ({@code StaticTrapTrigger})；
 * 沿用 Forge 47.3.0 实测避坑:
 * <ul>
 *   <li>普通活塞 ({@link Blocks#PISTON}) 收回不拉方块，直接返回；</li>
 *   <li>粘性活塞 {@code RETRACT} 派发 {@link PistonEvent.Pre} 时，{@code pistonPos.relative(facing)} 仍是
 *       {@link Blocks#PISTON_HEAD} / {@link Blocks#MOVING_PISTON}，直接调 {@code resolver.resolve()} 会被活塞头
 *       挡住恒返 {@code false}；且不可临时置空气（{@code PistonHeadBlock#onRemove} 会连带炸毁底座），故使用
 *       纯只读虚拟空位求解器 {@link StickyRetractResolver}。</li>
 * </ul>
 */
final class QuestPistonTracker {

    private QuestPistonTracker() {
    }

    static void onPistonPre(ServerLevel level, BlockPos pistonPos, Direction facing,
                            PistonEvent.PistonMoveType moveType,
                            @Nullable PistonStructureResolver resolver) {
        if (QuestPlacedBlocks.trackedCount() == 0) {
            return;
        }
        if (moveType == PistonEvent.PistonMoveType.RETRACT && level.getBlockState(pistonPos).is(Blocks.PISTON)) {
            return;
        }
        List<BlockPos> toPush;
        List<BlockPos> toDestroy;
        Direction moveDir;
        if (moveType == PistonEvent.PistonMoveType.RETRACT
                && hasRetractingHead(level, pistonPos.relative(facing))) {
            StickyRetractResolver retract = new StickyRetractResolver(level, pistonPos, facing);
            if (!retract.resolve()) {
                return;
            }
            toPush = retract.toPush;
            toDestroy = retract.toDestroy;
            moveDir = facing.getOpposite();
        } else {
            if (resolver == null || !resolver.resolve()) {
                return;
            }
            toPush = resolver.getToPush();
            toDestroy = resolver.getToDestroy();
            moveDir = moveType == PistonEvent.PistonMoveType.EXTEND ? facing : facing.getOpposite();
        }
        if (toPush.isEmpty() && toDestroy.isEmpty()) {
            return;
        }
        QuestPlacedBlocks.migrateMoved(level, toPush, toDestroy, moveDir);
    }

    private static boolean hasRetractingHead(ServerLevel level, BlockPos headPos) {
        BlockState headState = level.getBlockState(headPos);
        return headState.is(Blocks.PISTON_HEAD) || headState.is(Blocks.MOVING_PISTON);
    }

    /** 纯只读粘性活塞收回求解器 (12 格上限 + 粘液/蜂蜜块分支 + DESTROY, 零世界写)。 */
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
}
