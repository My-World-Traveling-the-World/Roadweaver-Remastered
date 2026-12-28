/* 文件职责：提供普通道路寻路阶段的公共地形读取与网格工具。 */
package net.shiroha233.roadweaver.pathfinding.impl;

import java.util.function.Predicate;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.core.Holder;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;

/**
 * 寻路公共工具方法
 */
public final class PathfindingHelper {
    private PathfindingHelper() {}

    public static int heightSampler(PathTerrainField terrain, int x, int z) {
        return terrain.height(x, z);
    }

    public static Holder<Biome> biome(PathTerrainField terrain, int x, int z) {
        return terrain.biome(x, z);
    }

    public static boolean isWaterLike(TerrainSamplingCache cache, int x, int z, ServerLevel level) {
        return cache.isWaterLike(level, x, z);
    }

    public static int oceanFloorSampler(PathTerrainField terrain, int x, int z) {
        return terrain.oceanFloor(x, z);
    }

    public static boolean isNearWaterLike(PathTerrainField terrain, int x, int z, int neighborDistance) {
        return terrain.isNearWater(x, z, neighborDistance);
    }

    public static boolean isColumnWater(PathTerrainField terrain, int x, int z) {
        return terrain.isColumnWater(x, z);
    }

    public static int snapToGrid(int v, int gridSize) {
        return Math.floorDiv(v, gridSize) * gridSize;
    }

    /** 逐列检查整条边，包括接点与没有内点的短边。 */
    public static boolean edgeIntersectsPlanningObstacle(BlockPos from, BlockPos to, int horizontalClearance) {
        return edgeIntersectsPlanningObstacle(from, to,
                probe -> StructureAvoidanceService.shouldAvoidPlanning(probe, horizontalClearance));
    }

    public static boolean edgeIntersectsPlanningObstacle(BlockPos from, BlockPos to,
            Predicate<BlockPos> blocked) {
        return blocked.test(from) || edgeAfterStart(from, to, blocked);
    }

    /** 单次路径扫描或节点展开共用一个固定快照与半径的判据。只复用同一三维站的端点结果。 */
    public static final class PlanningEdges {
        private final Predicate<BlockPos> blocked;
        private BlockPos previousStart;
        private boolean startBlocked;
        private BlockPos clearEnd;

        public PlanningEdges(Predicate<BlockPos> blocked) {
            this.blocked = blocked;
        }

        public boolean intersects(BlockPos from, BlockPos to) {
            if (!from.equals(previousStart)) {
                // 一条边中途命中时尚未查询终点，下一条边不能把它当成已通过。
                startBlocked = !from.equals(clearEnd) && blocked.test(from);
                previousStart = from.immutable();
            }
            boolean hit = startBlocked || edgeAfterStart(from, to, blocked);
            clearEnd = hit ? null : to.immutable();
            return hit;
        }
    }

    private static boolean edgeAfterStart(BlockPos from, BlockPos to, Predicate<BlockPos> blocked) {
        return edgeInteriorIntersectsPlanningObstacle(from, to, blocked)
                || !from.equals(to) && blocked.test(to);
    }

    /** 只扫描两个已确认畅通的端点之间的列，保留原有高程插值与方向。 */
    public static boolean edgeInteriorIntersectsPlanningObstacle(BlockPos from, BlockPos to,
            Predicate<BlockPos> blocked) {
        int dx = to.getX() - from.getX();
        int dy = to.getY() - from.getY();
        int dz = to.getZ() - from.getZ();
        int samples = Math.max(Math.abs(dx), Math.abs(dz));
        // 同列的不同高度交给竖向体积规则；此处只检查它的两个接点。
        for (int sample = 1; sample < samples; sample++) {
            double t = sample / (double) samples;
            var probe = new BlockPos(from.getX() + (int) Math.round(dx * t),
                    from.getY() + (int) Math.round(dy * t), from.getZ() + (int) Math.round(dz * t));
            if (blocked.test(probe)) return true;
        }
        return false;
    }

    public static int calculateTerrainStability(PathTerrainField terrain, BlockPos pos, int y, int step) {
        int cost = 0;
        if (neighborDiffersOrMissing(terrain, pos.getX() + step, pos.getZ(), y)) cost++;
        if (neighborDiffersOrMissing(terrain, pos.getX() - step, pos.getZ(), y)) cost++;
        if (neighborDiffersOrMissing(terrain, pos.getX(), pos.getZ() + step, y)) cost++;
        if (neighborDiffersOrMissing(terrain, pos.getX(), pos.getZ() - step, y)) cost++;
        return cost;
    }

    private static boolean neighborDiffersOrMissing(PathTerrainField terrain, int x, int z, int y) {
        if (!terrain.contains(x, z)) {
            return true;
        }
        return Math.abs(heightSampler(terrain, x, z) - y) > 0;
    }
}
