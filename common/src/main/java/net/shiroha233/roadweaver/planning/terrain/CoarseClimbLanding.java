/* 文件职责：粗网格不能接入锁高入口时，只精采入口相邻的施工列。 */
package net.shiroha233.roadweaver.planning.terrain;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;

record CoarseClimbLanding(PathTerrainField terrain, int sampled, boolean blocked) {
    private record Neighbor(BlockPos column, int rise) {}

    static CoarseClimbLanding inWorld(ServerLevel level, TerrainSamplingCache cache, PathTerrainField terrain,
            BlockPos goal, int step, StreamsReflowingCompat.SamplingSession streams) {
        if (level == null || cache == null || step <= 1) return new CoarseClimbLanding(terrain, 0, false);
        var config = ConfigService.get();
        var appearance = config.roadAppearance();
        var accurate = cache.getAccurateSampler(level);
        boolean byArc = !appearance.slopeLimitEnabled() || appearance.slopeByArcLength();
        return check(terrain, goal, step, byArc, CoarseHeightAwarePlanner.surfaceGradeLimit(),
                config.planning().tunnelDepthBlocks(), config.planning().surfaceFillMaxBlocks(),
                point -> CoarseVillageLanding.sampleBoundary(point, accurate, streams));
    }

    static CoarseClimbLanding check(PathTerrainField terrain, BlockPos goal, int step, boolean arcGrade,
            double grade, int cut, int fill, Function<BlockPos, CoarseVillageLanding.Column> sample) {
        var neighbors = new ArrayList<Neighbor>(8);
        // 搜索靠近入口时只允许一条粗网格边接到锁高坐标。
        for (int x = Math.floorDiv(goal.getX() - step, step) * step; x <= goal.getX() + step; x += step) {
            for (int z = Math.floorDiv(goal.getZ() - step, step) * step; z <= goal.getZ() + step; z += step) {
                int dx = Math.abs(x - goal.getX()), dz = Math.abs(z - goal.getZ());
                if (Math.max(dx, dz) > step || (dx == 0 && dz == 0)) continue;
                int rise = riseBudget(dx, dz, arcGrade, grade);
                if (terrain.contains(x, z) && !terrain.isColumnWater(x, z)
                        && fits(goal.getY(), terrain.height(x, z), rise, cut, fill)) {
                    return new CoarseClimbLanding(terrain, 0, false);
                }
                neighbors.add(new Neighbor(new BlockPos(x, 0, z), rise));
            }
        }
        var confirmed = new HashMap<Long, BlockPos>();
        int sampled = 0;
        boolean unknown = false;
        boolean reachable = false;
        for (var neighbor : neighbors) {
            var position = neighbor.column();
            if (!terrain.contains(position.getX(), position.getZ())) {
                unknown = true;
                continue;
            }
            var column = sample.apply(position);
            if (column == null) {
                unknown = true;
                continue;
            }
            sampled++;
            if (!column.dry()) continue;
            confirmed.put(position.asLong(), position.atY(column.height()));
            reachable |= fits(goal.getY(), column.height(), neighbor.rise(), cut, fill);
        }
        if (reachable) {
            for (var position : disconnectedBoundary(terrain, goal, neighbors, confirmed, step, arcGrade, grade, cut, fill)) {
                var column = sample.apply(position);
                if (column == null) continue;
                sampled++;
                if (column.dry()) confirmed.put(position.asLong(), position.atY(column.height()));
            }
        }
        var checked = confirmed.isEmpty() ? terrain : new ConfirmedLandingTerrain(terrain, null, null, confirmed);
        return new CoarseClimbLanding(checked, sampled, !reachable && !unknown);
    }

    private static Set<BlockPos> disconnectedBoundary(PathTerrainField terrain, BlockPos goal, List<Neighbor> neighbors,
            Map<Long, BlockPos> confirmed, int step, boolean arcGrade, double grade, int cut, int fill) {
        var innerColumns = new HashSet<Long>();
        innerColumns.add(BlockPos.asLong(goal.getX(), 0, goal.getZ()));
        for (var neighbor : neighbors) innerColumns.add(neighbor.column().asLong());
        var outer = new LinkedHashSet<BlockPos>();
        for (var neighbor : neighbors) {
            var inner = confirmed.get(neighbor.column().asLong());
            if (inner == null) continue;
            int low = Math.max(inner.getY() - cut, goal.getY() - neighbor.rise());
            int high = Math.min(inner.getY() + fill, goal.getY() + neighbor.rise());
            if (low > high) continue;
            for (int dx = -step; dx <= step; dx += step) {
                for (int dz = -step; dz <= step; dz += step) {
                    int x = inner.getX() + dx, z = inner.getZ() + dz;
                    if (innerColumns.contains(BlockPos.asLong(x, 0, z)) || !terrain.contains(x, z)) continue;
                    int rise = riseBudget(dx, dz, arcGrade, grade);
                    // 有一条粗边接得上精测入口，直接交给扩搜。否则只补足接不到的外圈施工列。
                    int ground = terrain.height(x, z);
                    if (!terrain.isColumnWater(x, z) && ground + fill >= low - rise && ground - cut <= high + rise) {
                        return Set.of();
                    }
                    outer.add(new BlockPos(x, 0, z));
                }
            }
        }
        return outer;
    }

    private static int riseBudget(int dx, int dz, boolean arcGrade, double grade) {
        return (int) Math.floor((arcGrade ? Math.hypot(dx, dz) : Math.max(Math.abs(dx), Math.abs(dz))) * grade);
    }

    private static boolean fits(int goal, int ground, int rise, int cut, int fill) {
        return goal - rise <= ground + fill && goal + rise >= ground - cut;
    }
}
