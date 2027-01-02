/* 文件职责：收尾施工高度修复，保留有效高程并重整桥隧及换口元数据。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Arrays;
import java.util.function.Predicate;

import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.core.constants.GradeCap;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathFinalizeOps;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileSolverMode;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileGradeWindow;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileSlopeLimits;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadWaterValidator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;

import static net.shiroha233.roadweaver.pathlogic.core.EndpointProfileOps.tryVillageApproaches;
import static net.shiroha233.roadweaver.pathlogic.core.Road.LOGGER;
import static net.shiroha233.roadweaver.pathlogic.core.RoadSpanProfileOps.applySpanWriteback;
import static net.shiroha233.roadweaver.pathlogic.structures.ProtectedGapEvaluator.protectedGapSpans;

final class ConstructionRepairFinalizer {
    private ConstructionRepairFinalizer() {}

    static RoadData resettle(Road owner, boolean automatic, RoadData repaired, TerrainSamplingCache cache,
            PathTerrainField terrain, StreamsReflowingCompat.SamplingSession streams) {
        if (ProfileSolverMode.fromProperty() == ProfileSolverMode.LEGACY) {
            if (!automatic || repaired.targetY().size() <= GradeCap.riseStations(GradeCap.current())
                    || !owner.genConfig.slopeLimitEnabled()) return repaired;
            return gentleApproach(repaired, owner.genConfig.maxSlopeStepPerTwoSegments(),
                    candidate -> RoadPathCalculator.hasBuildableConstructionHeight(candidate, owner.level, cache));
        }
        var level = owner.level;
        var connection = owner.connection;
        var pavementMode = SegmentPaver.pavementMode(repaired);
        var result = RoadProfileRecovery.resettleConstructionRepair(repaired, segments -> {
            var spans = RoadProfileRecovery.retainConstructionMetadata(
                    owner.extractPhysicalSpans(segments, level, cache, terrain, streams), repaired.spans());
            var settled = owner.settleProfile(segments, spans, level, cache, terrain, streams);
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
        var gaps = protectedGapSpans(level, connection, segments, automatic);
        LOGGER.info("【施工改线后村口重新接平】 connection={}->{} 入口={} 出口={}",
                connection.from(), connection.to(), segments.getFirst().middlePos(), segments.getLast().middlePos());
        if (gaps.isEmpty()) return result;
        var spans = new LinkedHashSet<>(result.spans());
        spans.addAll(gaps);
        return RoadProfileRecovery.withProfile(result, new RoadProfileRecovery.Profile(
                segments, List.copyOf(spans), result.targetY(), SegmentPaver.pavementMode(result)));
    }

    /** 施工改线可能带回短陡坡。沿用已定稿的接点和工程高度，缓坡超出挖填预算时保留可施工原稿。 */
    static RoadData gentleApproach(RoadData repaired, int perTwo, Predicate<RoadData> buildable) {
        var segments = repaired.roadSegmentList();
        var centers = segments.stream().map(RoadSegmentPlacement::middlePos).toList();
        var masks = ConstructionSpanMasks.of(repaired, 0);
        if (masks.unmatchedCount() != 0) return repaired;
        int[] preferred = repaired.targetY().stream().mapToInt(Integer::intValue).toArray();
        int[] lower = preferred.clone(), upper = preferred.clone();
        int min = Arrays.stream(preferred).min().orElseThrow();
        int max = Arrays.stream(preferred).max().orElseThrow();
        if (max - min <= 1) return repaired;
        for (int i = 1; i < preferred.length - 1; i++) {
            if (masks.fixedGradeAt(i) || segments.get(i).steepGrade()) continue;
            lower[i] = min;
            upper[i] = max;
        }
        var window = ProfileGradeWindow.from(centers, null, null, GradeCap.current());
        var slopes = new ProfileSlopeLimits(preferred.length, 1, perTwo, null, window);
        var solved = slopes.project(preferred, lower, upper);
        if (solved.isEmpty() || Arrays.equals(preferred, solved.get())) return repaired;
        var candidate = new RoadData(repaired.width(), repaired.roadType(), repaired.materials(),
                repaired.slabMaterials(), segments, repaired.spans(), Arrays.stream(solved.get()).boxed().toList(),
                repaired.ownerA2dKey(), repaired.ownerB2dKey());
        return RoadDataValidator.isValidFinalRoad(candidate) && buildable.test(candidate) ? candidate : repaired;
    }
}
