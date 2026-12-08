/* 文件职责：协调已存道路的接驳，主次路一起验证并按旧版本原子提交。 */
package net.shiroha233.roadweaver.pathlogic.junction;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.map.MapPatchService;
import net.shiroha233.roadweaver.pathfinding.PathSpanExtractor;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathFinalizeOps;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadStructureValidator;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadWaterValidator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.postprocess.JunctionConnector;
import net.shiroha233.roadweaver.postprocess.RoadSnapService;
import net.shiroha233.roadweaver.runtime.RoadLifecycle;
import net.shiroha233.roadweaver.util.TaskFailures;
import org.slf4j.LoggerFactory;
import org.slf4j.Logger;

/** 每次接驳成功落盘后才影响后续选主，失败候选不进入共享几何。 */
public final class StoredRoadJunctionCoordinator {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private StoredRoadJunctionCoordinator() {}

    public static void reconcile(ServerLevel level, List<RoadData> roads) {
        long started = System.nanoTime();
        var current = new ArrayList<>(roads);
        var published = new LinkedHashMap<Long, RoadData>();
        var cache = new TerrainSamplingCache();
        var streams = StreamsReflowingCompat.openSession(level);
        try {
            for (int first = 0; first < current.size(); first++) {
                for (int second = first + 1; second < current.size(); second++) {
                    TaskFailures.throwIfInterrupted();
                    if (!RoadLifecycle.allowsWrites()) return;
                    RoadData primary = current.get(first), secondary = current.get(second);
                    if (primary.roadSegmentList().size() < 5 || secondary.roadSegmentList().size() < 5) continue;
                    var a = RoadSnapService.roadBounds(primary);
                    var b = RoadSnapService.roadBounds(secondary);
                    if (a != null && b != null && a.gap(b) > RoadConstants.ROAD_SNAP_THRESHOLD * 4) continue;
                    RoadData candidate = JunctionConnector.connectSecondaryToPrimary(primary, secondary);
                    if (!RoadSnapService.preferReuseCandidate(candidate, secondary)) continue;
                    try {
                        candidate = RoadSnapService.enforceNetworkReuseConstructionOwnership(
                                PathSpanExtractor.refineRoadTunnels(candidate, level, cache), primary);
                        candidate = validate(level, candidate, cache, streams, true);
                        if (candidate == null) continue;
                        RoadData donor = JunctionConnector.lowerPrimaryTunnelGradeAtJunction(primary, candidate);
                        if (donor != primary && validate(level, donor, cache, streams, false) == null) continue;
                        if (!NetworkJunctionDependencies.supports(donor, candidate)) continue;
                        if (!RoadShardStorage.commitJunction(level, primary, secondary, donor, candidate)) continue;
                        current.set(first, donor);
                        current.set(second, candidate);
                        published.remove(RoadShardStorage.computeFingerprint(primary));
                        published.remove(RoadShardStorage.computeFingerprint(secondary));
                        published.put(RoadShardStorage.computeFingerprint(donor), donor);
                        published.put(RoadShardStorage.computeFingerprint(candidate), candidate);
                    } catch (RuntimeException failure) {
                        TaskFailures.rethrowIfCancelledOrFatal(failure);
                        LOGGER.warn("【存量道路接驳未提交，保留原路线】 primary={} secondary={}",
                                RoadShardStorage.computeFingerprint(primary), RoadShardStorage.computeFingerprint(secondary), failure);
                    }
                }
            }
        } finally {
            cache.clear();
            // 已提交的前序接驳即使被后续取消打断，仍须发布实际存储结果。
            if (!published.isEmpty()) MapPatchService.publishRoads(level, List.copyOf(published.values()));
            long elapsed = (System.nanoTime() - started) / 1_000_000L;
            if (elapsed >= 1000) LOGGER.info(
                    "【存量道路接驳耗时】 roads={} published={} elapsedMs={}", roads.size(), published.size(), elapsed);
        }
    }

    private static RoadData validate(ServerLevel level, RoadData road, TerrainSamplingCache cache,
            StreamsReflowingCompat.SamplingSession streams, boolean retainWaterGaps) {
        if (!RoadDataValidator.validateFinalRoad(road).valid()) return null;
        if (!net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator.hasBuildableConstructionHeight(road, level, cache)) return null;
        var water = FinalRoadWaterValidator.validate(level, road, cache, streams);
        if (!water.safe()) {
            if (!retainWaterGaps || !"ordinary_construction_in_water".equals(water.reason())) return null;
            road = FinalRoadWaterValidator.retainProtectedGaps(road, FinalRoadWaterValidator.MAX_PROTECTED_GAP_FALLBACK,
                    candidate -> FinalRoadWaterValidator.validate(level, candidate, cache, streams));
            if (road == null) return null;
        }
        var connection = ParallelOverlapResolver.connectionOf(road);
        if (connection == null) return null;
        if (ConfigService.get().structureAvoidanceEnabled()) PathFinalizeOps.refreshPlanningSnapshot(level, connection,
                road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList());
        return FinalRoadStructureValidator.validate(level, connection, road, cache, streams).safe() ? road : null;
    }
}
