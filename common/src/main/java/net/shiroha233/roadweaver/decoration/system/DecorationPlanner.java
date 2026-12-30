/* 文件职责：装饰规划器。 */
package net.shiroha233.roadweaver.decoration.system;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Vec3i;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.util.RandomSource;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.decoration.base.Decoration;
import net.shiroha233.roadweaver.decoration.types.DistanceSignDecoration;
import net.shiroha233.roadweaver.decoration.types.LamppostDecoration;
import net.shiroha233.roadweaver.decoration.types.LanternPostDecoration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/**
 * 装饰规划器
 */
public final class DecorationPlanner {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final boolean LAMP_BASE_TIMINGS = "on".equalsIgnoreCase(
            System.getProperty("roadweaver.lampBaseTimings", "off"));

    private DecorationPlanner() {}

    public enum Mode { ARTIFICIAL, NATURAL }

    private static final List<LampOffset> LAMP_OFFSETS = lampOffsets();

    public static void placeOnSurface(WorldGenLevel world, BlockPos placePos, List<BlockState> material, RandomSource random, ModConfig cfg, Mode mode) {
        int roadType = (mode == Mode.ARTIFICIAL) ? 0 : 1;
        SurfacePlacementUtil.placeOnSurface(world, placePos, material, roadType, random, cfg);
    }

    /** 已完成站的装饰输入，随机源仅在实际进入候选分支后消费。 */
    public record PlacementRequest(Set<Decoration> out, BlockPos position, int segmentIndex,
            BlockPos next, BlockPos previous, List<BlockPos> centers, int roadWidth,
            RandomSource random, boolean intervalStation, int lampInterval, Mode mode) {}

    public static void addDecoration(WorldGenLevel world, PlacementRequest request) {
        var out = request.out();
        var placePos = request.position();
        int segmentIndex = request.segmentIndex();
        var nextPos = request.next();
        var prevPos = request.previous();
        var middlePositions = request.centers();
        int roadWidth = request.roadWidth();
        var random = request.random();
        boolean distanceIntervalStation = request.intervalStation();
        int lampInterval = request.lampInterval();
        var mode = request.mode();
        int dx = nextPos.getX() - prevPos.getX();
        int dz = nextPos.getZ() - prevPos.getZ();
        double len = Math.sqrt((double) dx * dx + (double) dz * dz);
        int nx = len != 0 ? (int) Math.round(dx / len) : 0;
        int nz = len != 0 ? (int) Math.round(dz / len) : 0;
        Vec3i dir = new Vec3i(nx, 0, nz);
        Vec3i ortho = new Vec3i(-dir.getZ(), 0, dir.getX());
        int sideOffset = roadsideOffset(roadWidth);

        boolean isStartSign = (segmentIndex == 8);
        boolean isEndSign = (segmentIndex == middlePositions.size() - 10);

        if (isStartSign || isEndSign) {
            boolean isStart = isStartSign;
            BlockPos shifted = isStart ? placePos.offset(ortho.getX() * sideOffset, 0, ortho.getZ() * sideOffset)
                    : placePos.offset(-ortho.getX() * sideOffset, 0, -ortho.getZ() * sideOffset);
            if (ChunkPos.asLong(shifted) != ChunkPos.asLong(placePos)) return;
            if (!clearsRoad(shifted, middlePositions, sideOffset)) {
                LOGGER.info("【路牌避让完整路幅】 [ROAD-DECORATION-SITE] segment={} pos={} reason=road_footprint", segmentIndex, shifted);
                return;
            }
            int dist = computeApproxDistanceMeters(world, shifted, isStart, middlePositions);
            out.add(new DistanceSignDecoration(shifted, ortho, world, isStart, String.valueOf(dist)));
            return;
        }

        // 里程只决定候选，不提前取随机数或检查世界，避免改变施工时的装饰落点。
        if (distanceIntervalStation) {
            boolean left = random.nextBoolean();
            BlockPos shifted = findRoadsideLampBase(world, placePos, ortho, sideOffset, left, middlePositions, mode);
            // 路灯基座按道路高度在路侧寻找支撑，避免按地表重算后悬空或落到高架路下。

            if (shifted == null) return;
            // 候选可能在写块前取消。只以实际灯柱去重，同批重复候选由落块前的体积检查排除。
            if (LOGGER.isDebugEnabled()) {
                LOGGER.debug("【路灯候选位置与间距】 RoadWeaver lamp candidate mode={} pos={},{} y={} chunk=[{},{}] segment={} interval={}",
                        mode,
                        shifted.getX(), shifted.getZ(), shifted.getY(),
                        Math.floorDiv(shifted.getX(), 16), Math.floorDiv(shifted.getZ(), 16),
                        segmentIndex, lampInterval);
            }
            if (mode == Mode.ARTIFICIAL) {
                out.add(new LamppostDecoration(shifted, ortho, world));
            } else {
                out.add(new LanternPostDecoration(shifted, ortho, world));
            }
        }
    }

    /** 区块占地按上取整的半宽再留一格。底座外移两格，横臂向内伸一格后仍在占地之外。 */
    static int roadsideOffset(int roadWidth) {
        return Math.max(1, (roadWidth + 1) / 2) + 3;
    }

    /** 在当前区块内寻找接近计划高度且有支撑的路灯座，避免灯落入峡谷或占据路面。 */
    private static BlockPos findRoadsideLampBase(WorldGenLevel world,
                                                  BlockPos roadPos,
                                                  Vec3i ortho,
                                                  int sideOffset,
                                                  boolean left,
                                                  List<BlockPos> middlePositions,
                                                  Mode mode) {
        LampBaseTiming timing = LAMP_BASE_TIMINGS ? new LampBaseTiming() : null;
        BlockPos best = findRoadsideLampBase(roadPos, ortho, sideOffset, left, candidate -> {
            if (timing != null) timing.candidates++;
            if (!clearsRoad(candidate, middlePositions, sideOffset)) return false;
            // 已有完整灯柱占住原候选，避免补建选到旁边再立一柱。
            if (existingLamp(world, candidate, timing)) return true;
            return isSupportedLampBase(world, candidate, mode, timing);
        });
        if (timing != null) {
            long searchUs = (System.nanoTime() - timing.started) / 1000;
            LOGGER.info("【灯座候选检查次数与耗时】 " + "[LAMP-BASE-TIMING] pos={} left={} candidates={} directReads={} found={} searchUs={}",
                    roadPos, left, timing.candidates, timing.directReads, best != null, searchUs);
        }
        if (best != null && existingLamp(world, best, timing)) {
            LOGGER.debug("【保留已有路灯】 [ROAD-DECORATION-SITE] pos={} reason=existing_lamp", best);
            return null;
        }
        return best;
    }

    static boolean clearsRoad(BlockPos candidate, List<BlockPos> centers, int clearance) {
        double limit = (double) clearance * clearance;
        for (int i = 0; i < centers.size(); i++) {
            BlockPos a = centers.get(i), b = centers.get(Math.min(i + 1, centers.size() - 1));
            double dx = b.getX() - a.getX(), dz = b.getZ() - a.getZ();
            double length = dx * dx + dz * dz;
            double t = length == 0 ? 0 : Math.clamp(((candidate.getX() - a.getX()) * dx
                    + (candidate.getZ() - a.getZ()) * dz) / length, 0, 1);
            double x = candidate.getX() - a.getX() - t * dx;
            double z = candidate.getZ() - a.getZ() - t * dz;
            if (x * x + z * z < limit) return false;
        }
        return true;
    }

    public static boolean existingLamp(WorldGenLevel world, BlockPos base) {
        return existingLamp(world, base, null);
    }

    private static boolean existingLamp(WorldGenLevel world, BlockPos base, LampBaseTiming timing) {
        BlockState block = lampBlock(world, base, timing);
        if (block.is(Blocks.STONE_BRICKS)) {
            return lampBlock(world, base.above(), timing).is(Blocks.STONE_BRICK_WALL)
                    && lampBlock(world, base.above(2), timing).is(BlockTags.FENCES)
                    && lampBlock(world, base.above(3), timing).is(BlockTags.FENCES)
                    && lampBlock(world, base.above(4), timing).is(Blocks.STONE_BRICK_WALL)
                    && lampBlock(world, base.above(5), timing).is(Blocks.REDSTONE_LAMP)
                    && lampBlock(world, base.above(6), timing).is(Blocks.DAYLIGHT_DETECTOR);
        }
        return block.is(BlockTags.FENCES)
                && lampBlock(world, base.above(), timing).is(BlockTags.FENCES)
                && lampBlock(world, base.above(2), timing).is(BlockTags.FENCES)
                && lampBlock(world, base.above(3), timing).is(Blocks.LANTERN);
    }

    static BlockPos findRoadsideLampBase(BlockPos roadPos, Vec3i ortho, int sideOffset, boolean left,
                                         Predicate<BlockPos> supported) {
        int side = left ? 1 : -1;
        int chunkX = roadPos.getX() >> 4, chunkZ = roadPos.getZ() >> 4;
        // 跨一条横向带至少加 100 分，带内最多加 33 分；按总分的顺序找到第一处支撑即可停。
        // 从路面宽度以外开始，不能把更靠内却会压住最外铺装的列加回候选。
        for (int lateral = Math.max(1, sideOffset); lateral <= sideOffset + 3; lateral++) {
            for (LampOffset offset : LAMP_OFFSETS) {
                int x = roadPos.getX() + side * ortho.getX() * lateral + ortho.getZ() * offset.tangent();
                int z = roadPos.getZ() + side * ortho.getZ() * lateral - ortho.getX() * offset.tangent();
                if ((x >> 4) != chunkX || (z >> 4) != chunkZ) continue;
                BlockPos candidate = new BlockPos(x, roadPos.getY() + offset.dy(), z);
                if (supported.test(candidate)) return candidate;
            }
        }
        return null;
    }

    private static List<LampOffset> lampOffsets() {
        var offsets = new ArrayList<LampOffset>(21);
        for (int tangent = -3; tangent <= 3; tangent++) {
            for (int dy : new int[]{0, -1, 1}) offsets.add(new LampOffset(tangent, dy));
        }
        // 稳定排序保持旧遍历的平分次序：先负切向，再同切向的低侧高度。
        offsets.sort(Comparator.comparingInt(LampOffset::score));
        return List.copyOf(offsets);
    }

    private record LampOffset(int tangent, int dy) {
        int score() {
            return Math.abs(tangent) * 10 + Math.abs(dy) * 3;
        }
    }

    private static boolean isSupportedLampBase(WorldGenLevel world, BlockPos base, Mode mode, LampBaseTiming timing) {
        // 红石灯的四面灯罩也必须在施工块内。越界时继续选址，避免先读邻块再被落块检查拒绝。
        boolean hasShade = mode == Mode.ARTIFICIAL;
        if (hasShade) {
            int x = base.getX() & 15;
            int z = base.getZ() & 15;
            if (x == 0 || x == 15 || z == 0 || z == 15) return false;
        }
        BlockState below = lampBlock(world, base.below(), timing);
        if (!below.isFaceSturdy(world, base.below(), Direction.UP)) return false;
        if (!below.getFluidState().isEmpty()) return false;
        if (!lampBlock(world, base, timing).canBeReplaced()) return false;
        int top = hasShade ? 6 : 3;
        for (int y = 1; y <= top; y++) {
            if (!lampBlock(world, base.above(y), timing).canBeReplaced()) return false;
        }
        if (!hasShade) return true;
        for (Direction side : Direction.Plane.HORIZONTAL) {
            if (!lampBlock(world, base.above(5).relative(side), timing).canBeReplaced()) return false;
        }
        return true;
    }

    private static BlockState lampBlock(WorldGenLevel world, BlockPos position, LampBaseTiming timing) {
        // 只数灯座算法主动发出的读请求；方块形状查询的内部开销由总时长覆盖。
        if (timing != null) timing.directReads++;
        return world.getBlockState(position);
    }

    private static final class LampBaseTiming {
        private final long started = System.nanoTime();
        private int candidates;
        private int directReads;
    }

    private static int computeApproxDistanceMeters(WorldGenLevel world, BlockPos fromPos, boolean isStart, List<BlockPos> middlePositions) {
        BlockPos target = isStart ? middlePositions.get(middlePositions.size() - 1) : middlePositions.get(0);
        long dx = (long) target.getX() - fromPos.getX();
        long dz = (long) target.getZ() - fromPos.getZ();
        double d = Math.sqrt((double) dx * dx + (double) dz * dz);
        return (int) Math.round(d);
    }
}
