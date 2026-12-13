/* 文件职责：验收明挖候选额外启用的地形塑形体积。 */
package net.shiroha233.roadweaver.pathlogic.validation;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathlogic.construction.HugeTreeReservation;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.structures.PlanningSnapshot;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import net.shiroha233.roadweaver.pathlogic.tunnel.DryRoadCutFinalizer.Rejection;
import net.shiroha233.roadweaver.worldgen.road.RoadChunkPlanCompiler;

import java.util.LinkedHashMap;
import java.util.Map;

public final class DryRoadCutStampSafety {
    private DryRoadCutStampSafety() {}

    record Band(int minY, int maxY) {
        Band union(Band other) {
            return new Band(Math.min(minY, other.minY), Math.max(maxY, other.maxY));
        }
    }

    public static Rejection rejection(ServerLevel level, RoadData before, RoadData after, TerrainSamplingCache cache,
                               StreamsReflowingCompat.SamplingSession streams) {
        var config = ConfigService.routeSettings();
        var columns = columns(before, after, config.roadClearHeight());
        if (columns.isEmpty()) return null;
        var snapshot = config.structureAvoidanceEnabled()
                ? StructureAvoidanceService.requirePlanningSnapshot(level, before) : PlanningSnapshot.EMPTY;
        // 只补这次新增普通塑形边的真实圆角列，剩余洞身与整域不参加精采。
        var samples = cache.getAccurateSampler(level).samplePositions(columns.keySet());
        var rivers = streams == null ? StreamsReflowingCompat.openSession(level) : streams;
        return rivers.withQueryBatch(() -> {
            for (var entry : columns.entrySet()) {
                int x = entry.getKey().getX(), z = entry.getKey().getZ();
                var band = entry.getValue();
                var sample = samples.get(AccurateHeightSample.key(x, z));
                // 补采仍未返回真实列时拒绝候选，不能把缺测解释成干地。
                int topY = band.maxY();
                if (sample == null) return new Rejection("stamp-missing-sample", new BlockPos(x, topY, z));
                if (snapshot.findCollision(x, z, band.minY(), topY) != null) {
                    return new Rejection("stamp-protected-structure", new BlockPos(x, topY, z));
                }
                if (HugeTreeReservation.isReserved(level, x, z)) {
                    return new Rejection("stamp-reserved-tree", new BlockPos(x, topY, z));
                }
                if (rivers.confirmedSurfaceWater(x, z) != null) {
                    return new Rejection("stamp-streams-water", new BlockPos(x, topY, z));
                }
                if (FinalRoadWaterValidator.terrainWater(sample, cache.isWaterLike(level, x, z), level.getSeaLevel()).water()) {
                    return new Rejection("stamp-terrain-water", new BlockPos(x, topY, z));
                }
            }
            return null;
        });
    }

    static Map<BlockPos, Band> columns(RoadData before, RoadData after, int clearHeight) {
        var centers = after.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        var profile = after.targetY();
        if (centers.size() != before.roadSegmentList().size() || profile.size() != centers.size()) {
            throw new IllegalArgumentException("明挖塑形验收要求同站序和完整定稿高度");
        }
        var original = ConstructionSpanMasks.of(before, 0);
        var selected = ConstructionSpanMasks.of(after, 0);
        var columns = new LinkedHashMap<BlockPos, Band>();
        for (int i = 0; i + 1 < centers.size(); i++) {
            if (!original.tunnelAt(i) && !original.tunnelAt(i + 1)) continue;
            // 与区块编译器一致，只要边上还保留洞身、桥涵或保护归属，就没有新增普通塑形。
            if (!ordinary(selected, i) || !ordinary(selected, i + 1)) continue;
            RoadChunkPlanCompiler.visitTerrainStampColumns(after.width(), centers.get(i), profile.get(i),
                    centers.get(i + 1), profile.get(i + 1), clearHeight,
                    (x, z, low, high) -> columns.merge(new BlockPos(x, 0, z), new Band(low, high), Band::union));
        }
        return columns;
    }

    private static boolean ordinary(ConstructionSpanMasks.Masks masks, int station) {
        return !masks.tunnelAt(station) && !masks.junctionAt(station) && !masks.preserveGradeAt(station)
                && !masks.networkReuseAt(station) && !masks.protectedGapAt(station);
    }
}
