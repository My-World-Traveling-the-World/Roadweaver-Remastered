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

    static boolean safe(ServerLevel level, RoadData before, RoadData after, TerrainSamplingCache cache,
                        StreamsReflowingCompat.SamplingSession streams) {
        var config = ConfigService.get();
        var columns = columns(before, after, config.roadClearHeight());
        var snapshot = config.structureAvoidanceEnabled()
                ? StructureAvoidanceService.requirePlanningSnapshot(level, before) : PlanningSnapshot.EMPTY;
        var samples = cache.getAccurateSampler(level).cachedSamples(columns.keySet());
        // 这是可选改写。只复用已采样列，避免为了少一段隧道重新扩大精采走廊。
        if (samples.size() != columns.size()) return false;
        var rivers = streams == null ? StreamsReflowingCompat.openSession(level) : streams;
        return rivers.withQueryBatch(() -> {
            for (var entry : columns.entrySet()) {
                int x = entry.getKey().getX(), z = entry.getKey().getZ();
                var band = entry.getValue();
                if (snapshot.findCollision(x, z, band.minY(), band.maxY()) != null
                        || HugeTreeReservation.isReserved(level, x, z)
                        || rivers.confirmedSurfaceWater(x, z) != null
                        || FinalRoadWaterValidator.terrainWater(samples.get(AccurateHeightSample.key(x, z)),
                                cache.isWaterLike(level, x, z), level.getSeaLevel()).water()) return false;
            }
            return true;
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
            // 新启用的塑形包含跨进洞口和跨出洞口的两条边。矩形是光栅圆角的保守外包。
            int first = Math.max(0, Math.min(a, b) - 1);
            int last = Math.min(centers.size() - 1, Math.max(a, b) + 1);
            for (int i = first; i < last; i++) {
                var box = RoadChunkPlanCompiler.terrainStampBounds(before.width(), centers.get(i), profile.get(i),
                        centers.get(i + 1), profile.get(i + 1), clearHeight);
                var band = new Band(box.minY(), box.maxY());
                for (int x = box.minX(); x <= box.maxX(); x++) {
                    for (int z = box.minZ(); z <= box.maxZ(); z++) {
                        columns.merge(new BlockPos(x, 0, z), band, Band::union);
                    }
                }
            }
        }
        return columns;
    }
}
