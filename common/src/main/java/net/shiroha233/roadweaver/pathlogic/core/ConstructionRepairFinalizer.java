/* 文件职责：收尾施工高度修复，保留有效高程并重整桥隧及换口元数据。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.LinkedHashSet;
import java.util.List;

import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathFinalizeOps;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileSolverMode;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadWaterValidator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadPlanConsistencyService;

import static net.shiroha233.roadweaver.pathlogic.core.EndpointProfileOps.tryVillageApproaches;
import static net.shiroha233.roadweaver.pathlogic.core.Road.LOGGER;
import static net.shiroha233.roadweaver.pathlogic.core.RoadSpanProfileOps.applySpanWriteback;
import static net.shiroha233.roadweaver.pathlogic.structures.ProtectedGapEvaluator.protectedGapSpans;

final class ConstructionRepairFinalizer {
    private ConstructionRepairFinalizer() {}

    static RoadData resettle(Road owner, boolean automatic, RoadData repaired, TerrainSamplingCache cache,
            PathTerrainField terrain, StreamsReflowingCompat.SamplingSession streams) {
        var level = owner.level;
        var connection = owner.connection;
        var genConfig = owner.genConfig;
        var pavementMode = SegmentPaver.pavementMode(repaired);
        if (ProfileSolverMode.fromProperty() == ProfileSolverMode.LEGACY) {
            // 施工修复已确定可用高程，只按该高程重整物理跨度，避免重新求坡覆盖修复。
            return RoadPlanConsistencyService.reconcile(
                    level, repaired, cache, terrain, streams, owner.routeBridgeMinWaterDepth());
        }
        var result = RoadProfileRecovery.resettleConstructionRepair(repaired, segments -> {
            var spans = RoadProfileRecovery.retainConstructionMetadata(
                    owner.extractPhysicalSpans(segments, level, cache, terrain, streams), repaired.spans());
            var settled = owner.settleProfile(segments, spans, level, cache, terrain, genConfig, streams);
            var physical = applySpanWriteback(settled.spans(),
                    repaired.ownerA2dKey(), repaired.ownerB2dKey(), "post-repair");
            return new RoadProfileRecovery.Profile(settled.segments(), physical, settled.targetY(), pavementMode);
        }, (segments, conflict, accept) -> tryVillageApproaches(owner, automatic, segments, repaired.width(),
                FinalRoadWaterValidator.probe(level, cache, streams), cache.getAccurateSampler(level), conflict, accept),
                candidate -> RoadPathCalculator.hasBuildableConstructionHeight(candidate, level, cache));
        var segments = result.roadSegmentList();
        if (segments.equals(repaired.roadSegmentList())) return result;
        // 换口后补齐新引道的结构证据，保留原路段上的缺口与共用关系。
        PathFinalizeOps.refreshPlanningSnapshot(level, connection, segments.stream().map(RoadSegmentPlacement::middlePos).toList());
        var gaps = protectedGapSpans(level, connection, segments);
        LOGGER.info("【施工改线后村口重新接平】 connection={}->{} 入口={} 出口={}",
                connection.from(), connection.to(), segments.getFirst().middlePos(), segments.getLast().middlePos());
        if (gaps.isEmpty()) return result;
        var spans = new LinkedHashSet<>(result.spans());
        spans.addAll(gaps);
        return RoadProfileRecovery.withProfile(result, new RoadProfileRecovery.Profile(
                segments, List.copyOf(spans), result.targetY(), SegmentPaver.pavementMode(result)));
    }

}
