/* 文件职责：粗网格不能接入锁高入口时，只精采入口相邻的施工列。 */
package net.shiroha233.roadweaver.planning.terrain;

import java.util.ArrayList;
import java.util.HashMap;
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
                int rise = (int) Math.floor((arcGrade ? Math.hypot(dx, dz) : Math.max(dx, dz)) * grade);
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
        var checked = confirmed.isEmpty() ? terrain : new ConfirmedLandingTerrain(terrain, null, null, confirmed);
        return new CoarseClimbLanding(checked, sampled, !reachable && !unknown);
    }

    private static boolean fits(int goal, int ground, int rise, int cut, int fill) {
        return goal - rise <= ground + fill && goal + rise >= ground - cut;
    }
}
