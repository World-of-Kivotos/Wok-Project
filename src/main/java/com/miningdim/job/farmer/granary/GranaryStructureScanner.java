package com.miningdim.job.farmer.granary;

import com.miningdim.job.farmer.granary.block.GranaryBinBlock;
import com.miningdim.job.farmer.granary.block.GranaryCenterBlock;
import com.miningdim.job.farmer.granary.block.GranaryVentBlock;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 粮仓结构判定 (Spoilage_Granary_DesignSpec「房间判定」「容量怎么算」)。
 *
 * 从账台周围每个能走的格子起洪泛, 把「账台所在的封闭屋子」找出来, 顺带数清屋里有什么:
 * 室内格数、储粮囤 (含「必须整个在屋里」的过滤)、账台数、气窗数、冷源数。
 *
 * 判据逐条对应设计文档:
 * <ol>
 *   <li>哪些算墙: 门、活板门、栅栏门不管开关都算墙; 气窗也算墙 (所以气窗不参与洪泛, 只被计数);</li>
 *   <li>哪些算漏洞: 树叶、脚手架、蜘蛛网、细雪 —— 室内碰到就判漏风;</li>
 *   <li>屋里不能有水或岩浆;</li>
 *   <li>技术上限: 室内最多 4096 格、范围以账台为中心水平 ±24 垂直 ±12 (防卡服);</li>
 *   <li>储粮囤四周所有能走的格子都在屋里才算数 (嵌在墙里、或有一面朝外的不算);</li>
 *   <li>一间屋只能有一座账台; 账台两边都是屋子的判冲突 (提示换个位置)。</li>
 * </ol>
 *
 * 只读世界、不改方块, 也不做分帧 (分帧由调用方按「同一座最快每 20 tick 一次」的节流决定)。
 */
public final class GranaryStructureScanner {

    /** 室内格数上限 (技术上限, 防卡服)。 */
    public static final int MAX_INTERIOR_CELLS = 4_096;

    /** 以账台为中心的水平半径与垂直半径。 */
    public static final int HORIZONTAL_RADIUS = 24;
    public static final int VERTICAL_RADIUS = 12;

    /** 每个储粮囤至少要有的室内格数。 */
    public static final int CELLS_PER_BIN = 9;

    /** 一扇气窗能撑几个囤。 */
    public static final int BINS_PER_VENT = 4;

    /** 一个冷源能撑几个囤。 */
    public static final int BINS_PER_COLD_SOURCE = 2;

    /** 判定失败的原因 (每个原因对应一条提示)。 */
    public enum Failure {
        /** 成立。 */
        NONE,
        /** 漏风: 洪泛碰到树叶、脚手架、蜘蛛网或细雪。 */
        LEAK,
        /** 屋里进水或岩浆。 */
        FLUID,
        /** 室内格数超过技术上限。 */
        TOO_LARGE,
        /** 超出以账台为中心的范围。 */
        OUT_OF_RANGE,
        /** 一间屋里有不止一座账台。 */
        DUPLICATE_CENTER,
        /** 账台正好卡在两间屋之间。 */
        CENTER_BETWEEN_ROOMS
    }

    /**
     * 一次判定的结果 (纯数据, 界面直接照它写清单数字)。
     *
     * {@code bins} 是**整个在屋里**的囤数, {@code binPositions} 是它们各自的坐标 (顺序稳定: 按坐标排序),
     * 验收与启用重排都要按坐标把囤连到粮仓上。判定失败时位置列表为空 —— 失败时只有原因有意义。
     */
    public record ScanResult(int interiorCells, int bins, int binsNotEnclosed, int centers,
                             int vents, int coldSources, Failure failure, List<BlockPos> binPositions) {

        /** 只喂数字的调用方 (界面、纯逻辑用例) 用这个: 位置列表留空。 */
        public ScanResult(int interiorCells, int bins, int binsNotEnclosed, int centers,
                          int vents, int coldSources, Failure failure) {
            this(interiorCells, bins, binsNotEnclosed, centers, vents, coldSources, failure, List.of());
        }

        public ScanResult {
            binPositions = List.copyOf(binPositions);
        }

        public boolean ok() {
            return failure == Failure.NONE;
        }

        /** 可支撑囤数: 室内 ÷ 9、气窗 × 4 取小; 冷库与官仓再加「冷源 × 2」这一项。 */
        public int supportedBins(boolean coldTier) {
            int byCells = interiorCells / CELLS_PER_BIN;
            int byVents = vents * BINS_PER_VENT;
            if (!coldTier) {
                return Math.min(byCells, byVents);
            }
            return Math.min(Math.min(byCells, byVents), coldSources * BINS_PER_COLD_SOURCE);
        }
    }

    private GranaryStructureScanner() {
    }

    private record SideResult(ScanResult result, boolean exposed) {}

    /** 判定账台所在的屋子。 */
    public static ScanResult scan(Level level, BlockPos centerPos) {
        Set<BlockPos> seeds = new LinkedHashSet<>();
        for (Direction direction : Direction.values()) {
            BlockPos start = centerPos.relative(direction);
            if (level.getBlockState(start).isAir()) {
                seeds.add(start);
            }
        }
        // 每个连通区域只计一次。触及技术上限的一侧无法验收，另一侧仍可能是独立的小屋。
        ScanResult room = null;
        ScanResult firstOpenSide = null;
        ScanResult uncertainSide = null;
        while (!seeds.isEmpty()) {
            BlockPos start = seeds.iterator().next();
            seeds.remove(start);
            SideResult scanned = scanSide(level, centerPos, start, seeds);
            ScanResult side = scanned.result();
            if (side.failure() == Failure.OUT_OF_RANGE || side.failure() == Failure.TOO_LARGE) {
                if (!scanned.exposed()) {
                    uncertainSide = side;
                } else if (firstOpenSide == null) {
                    firstOpenSide = side;
                }
            } else if (room == null) {
                room = side;
            } else {
                return new ScanResult(side.interiorCells(), side.bins(), 0, side.centers(), side.vents(),
                        side.coldSources(), Failure.CENTER_BETWEEN_ROOMS);
            }
        }
        if (uncertainSide != null) {
            return uncertainSide;
        }
        if (room != null) {
            return room;
        }
        return firstOpenSide != null ? firstOpenSide : new ScanResult(1, 0, 0, 1, 0, 0, Failure.NONE);
    }

    private static SideResult scanSide(Level level, BlockPos centerPos, BlockPos start, Set<BlockPos> seeds) {
        Set<Long> interior = new HashSet<>();
        Set<Long> countedParts = new HashSet<>();
        Deque<BlockPos> queue = new ArrayDeque<>();
        interior.add(centerPos.asLong());
        countedParts.add(centerPos.asLong());
        interior.add(start.asLong());
        queue.add(start);
        Failure fault = Failure.NONE;
        boolean exposed = false;
        int centers = 1; // 自己
        int bins = 0;
        int vents = 0;
        int coldSources = 0;

        while (!queue.isEmpty()) {
            BlockPos pos = queue.poll();
            if (!exposed && level.hasChunkAt(pos)) {
                exposed = hasOpenSky(level, pos);
            }
            if (outOfRange(pos, centerPos)) {
                return new SideResult(new ScanResult(interior.size(), bins, 0, centers, vents, coldSources, Failure.OUT_OF_RANGE), exposed);
            }
            for (Direction direction : Direction.values()) {
                BlockPos next = pos.relative(direction);
                BlockState nextState = level.getBlockState(next);
                // 先记下这一侧的缺陷。若随后洪泛越界，这些树叶或水在屋外。
                boolean leak = isLeak(nextState);
                if (leak || !nextState.getFluidState().isEmpty()) {
                    if (fault == Failure.NONE) {
                        fault = leak ? Failure.LEAK : Failure.FLUID;
                    }
                    continue;
                }
                if (nextState.isAir()) {
                    if (interior.add(next.asLong())) {
                        seeds.remove(next);
                        queue.add(next);
                    }
                    continue;
                }
                // 贴着室内的部件: 记账 + 算一格室内, 但不从它继续洪泛 (它是实心的)。
                boolean first = countedParts.add(next.asLong());
                if (nextState.getBlock() instanceof GranaryBinBlock) {
                    if (first) {
                        bins++;
                    }
                    interior.add(next.asLong());
                } else if (nextState.getBlock() instanceof GranaryCenterBlock) {
                    if (first) {
                        centers++;
                    }
                    interior.add(next.asLong());
                } else if (nextState.getBlock() instanceof GranaryVentBlock) {
                    if (first) {
                        vents++;
                    }
                } else if (isColdSource(nextState)) {
                    if (first) {
                        coldSources++;
                    }
                    interior.add(next.asLong());
                }
            }
            if (interior.size() > MAX_INTERIOR_CELLS) {
                return new SideResult(new ScanResult(interior.size(), bins, 0, centers, vents, coldSources, Failure.TOO_LARGE), exposed);
            }
        }

        if (fault != Failure.NONE || centers > 1) {
            return new SideResult(new ScanResult(interior.size(), bins, 0, centers, vents, coldSources,
                    fault != Failure.NONE ? fault : Failure.DUPLICATE_CENTER), exposed);
        }

        int notEnclosed = 0;
        List<BlockPos> inside = new ArrayList<>();
        for (long key : interior) {
            BlockPos cell = BlockPos.of(key);
            if (!(level.getBlockState(cell).getBlock() instanceof GranaryBinBlock)) {
                continue;
            }
            if (isFullyInside(level, cell, interior)) {
                inside.add(cell);
            } else {
                notEnclosed++;
            }
        }
        // 坐标排序: 入册顺序由账本的序号决定, 这里的顺序只求**可复现**, 免得同一间屋两次判定出来不一样。
        inside.sort(java.util.Comparator.comparingLong(BlockPos::asLong));
        return new SideResult(new ScanResult(interior.size(), inside.size(), notEnclosed, centers, vents, coldSources,
                Failure.NONE, inside), exposed);
    }

    // WORLD_SURFACE 使用非空气判据，与允许玻璃等任意屋顶的规则一致。
    private static boolean hasOpenSky(Level level, BlockPos pos) {
        return pos.getY() >= level.getHeight(Heightmap.Types.WORLD_SURFACE, pos.getX(), pos.getZ());
    }

    /**
     * 储粮囤必须整个在屋里: 四周所有**能走的**格子都得是室内格。
     * 有一面朝外 (邻格是空气却不属于这间屋) 就不算数 —— 嵌在墙里的囤正是这种情况。
     */
    private static boolean isFullyInside(Level level, BlockPos binPos, Set<Long> interior) {
        for (Direction direction : Direction.values()) {
            BlockPos neighbour = binPos.relative(direction);
            if (level.getBlockState(neighbour).isAir() && !interior.contains(neighbour.asLong())) {
                return false;
            }
        }
        return true;
    }

    /** 漏洞: 碰到就判漏风 (树叶、脚手架、蜘蛛网、细雪)。 */
    private static boolean isLeak(BlockState state) {
        return state.is(BlockTags.LEAVES)
                || state.is(Blocks.SCAFFOLDING)
                || state.is(Blocks.COBWEB)
                || state.is(Blocks.POWDER_SNOW);
    }

    /** 冷源: 浮冰、蓝冰 (refurbished 的冰箱/冷柜/冷藏箱随兼容那一批加进来)。 */
    private static boolean isColdSource(BlockState state) {
        return state.is(Blocks.PACKED_ICE) || state.is(Blocks.BLUE_ICE);
    }

    private static boolean outOfRange(BlockPos pos, BlockPos center) {
        return Math.abs(pos.getX() - center.getX()) > HORIZONTAL_RADIUS
                || Math.abs(pos.getZ() - center.getZ()) > HORIZONTAL_RADIUS
                || Math.abs(pos.getY() - center.getY()) > VERTICAL_RADIUS;
    }
}
