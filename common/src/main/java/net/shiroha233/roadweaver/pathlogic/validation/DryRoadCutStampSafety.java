/* 文件职责：验收明挖候选额外启用的地形塑形体积。 */
package net.shiroha233.roadweaver.pathlogic.validation;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathlogic.construction.HugeTreeReservation;
import net.shiroha233.roadweaver.pathlogic.structures.PlanningSnapshot;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import net.shiroha233.roadweaver.pathlogic.tunnel.DryRoadCutFinalizer.Rejection;
import net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder;
import net.shiroha233.roadweaver.worldgen.road.RoadChunkPlanCompiler;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;

final class DryRoadCutStampSafety {
    private DryRoadCutStampSafety() {}

    record Band(int minY, int maxY) {
        Band union(Band other) {
            return new Band(Math.min(minY, other.minY), Math.max(maxY, other.maxY));
        }
    }

    static Rejection rejection(ServerLevel level, RoadData before, RoadData after, TerrainSamplingCache cache,
                               StreamsReflowingCompat.SamplingSession streams) {
        var config = ConfigService.get();
        var columns = columns(before, after, config.roadClearHeight());
        var snapshot = config.structureAvoidanceEnabled()
                ? StructureAvoidanceService.requirePlanningSnapshot(level, before) : PlanningSnapshot.EMPTY;
        var samples = cache.getAccurateSampler(level).cachedSamples(columns.keySet());
        var rivers = streams == null ? StreamsReflowingCompat.openSession(level) : streams;
        return rivers.withQueryBatch(() -> {
            for (var entry : columns.entrySet()) {
                int x = entry.getKey().getX(), z = entry.getKey().getZ();
                var band = entry.getValue();
                var sample = samples.get(AccurateHeightSample.key(x, z));
                // 明挖是可选改写，只用已采的真实塑形列。缺列和命中保护需要分别诊断。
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
        var kept = new HashSet<>(after.spans());
        var centers = before.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        var profile = before.targetY();
        var columns = new LinkedHashMap<BlockPos, Band>();
        for (RoadSpan span : before.spans()) {
            if (span.type() != SpanType.TUNNEL || kept.contains(span)) continue;
            int a = PlannedSectionBuilder.indexOf(centers, span.start());
            int b = PlannedSectionBuilder.indexOf(centers, span.end());
            if (a < 0 || b < 0) continue;
            // 进出洞口也会换成普通路，检查边的圆角和与列位置对应的高度。
            int first = Math.max(0, Math.min(a, b) - 1);
            int last = Math.min(centers.size() - 1, Math.max(a, b) + 1);
            for (int i = first; i < last; i++) {
                RoadChunkPlanCompiler.visitTerrainStampColumns(before.width(), centers.get(i), profile.get(i),
                        centers.get(i + 1), profile.get(i + 1), clearHeight,
                        (x, z, low, high) -> columns.merge(new BlockPos(x, 0, z), new Band(low, high), Band::union));
            }
        }
        return columns;
    }
}
