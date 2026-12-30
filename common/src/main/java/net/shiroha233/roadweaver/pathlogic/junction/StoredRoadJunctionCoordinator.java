/* 文件职责：协调已存道路的接驳，主次路一起验证并按旧版本原子提交。 */
package net.shiroha233.roadweaver.pathlogic.junction;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathfinding.PathSpanExtractor;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathFinalizeOps;
import net.shiroha233.roadweaver.pathlogic.postprocess.JunctionConnector;
import net.shiroha233.roadweaver.pathlogic.postprocess.RoadSnapService;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadStructureValidator;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadWaterValidator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.runtime.RoadLifecycle;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.util.TaskFailures;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 每次接驳成功落盘后才影响后续选主，失败候选不进入共享几何。 */
public final class StoredRoadJunctionCoordinator {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private StoredRoadJunctionCoordinator() {}

    private static final Object RECONCILIATION_LOCK = new Object();
    private static volatile BiConsumer<ServerLevel, List<RoadData>> committedRoads = (level, roads) -> {};

    /** 平台初始化时绑定一次。接收方在接驳线程取得本批已提交道路的最终版本，负责安排后续同步。 */
    public static void setCommitListener(BiConsumer<ServerLevel, List<RoadData>> listener) {
        committedRoads = Objects.requireNonNull(listener);
    }

    public static void snapAroundConnection(ServerLevel level, BlockPos from, BlockPos to) {
        if (level == null || from == null || to == null) return;
        synchronized (RECONCILIATION_LOCK) {
            int minX = Math.min(from.getX(), to.getX());
            int minZ = Math.min(from.getZ(), to.getZ());
            int maxX = Math.max(from.getX(), to.getX());
            int maxZ = Math.max(from.getZ(), to.getZ());
            int margin = RoadConstants.ROAD_SNAP_SPLIT_THRESHOLD * 2;
            List<RoadData> roads = RoadShardStorage.queryRect(level,
                    minX - margin, minZ - margin, maxX + margin, maxZ + margin);
            if (roads.size() < 2) return;
            reconcile(level, roads);
        }
    }

    public static CompletableFuture<Void> snapAroundConnectionAsync(ServerLevel level, BlockPos from, BlockPos to) {
        if (level == null || from == null || to == null || RoadLifecycle.isStopping()) {
            return CompletableFuture.completedFuture(null);
        }
        int minX = Math.min(from.getX(), to.getX());
        int minZ = Math.min(from.getZ(), to.getZ());
        int maxX = Math.max(from.getX(), to.getX());
        int maxZ = Math.max(from.getZ(), to.getZ());
        int margin = RoadConstants.ROAD_SNAP_SPLIT_THRESHOLD * 2;
        var settings = ConfigService.captureRouteSettings();
        long epoch = ThreadPoolManager.currentEpoch();
        return RoadShardStorage.queryRectAsync(level,
                minX - margin, minZ - margin, maxX + margin, maxZ + margin)
                .thenCompose(ignored -> ThreadPoolManager.runAsync(ThreadPoolManager.TaskRole.POSTPROCESS, () -> {
                    // 跟踪真正的落地任务，前置读取完成后停服也能结束整条完成链。
                    if (!ThreadPoolManager.isEpoch(epoch) || RoadLifecycle.isStopping()) return;
                    // 同步入口串行完成当前世界的重新查询、终验和提交。
                    try (var scope = ConfigService.useRouteSettings(settings)) {
                        snapAroundConnection(level, from, to);
                    }
                }));
    }

    public static void reconcile(ServerLevel level, List<RoadData> roads) {
        long started = System.nanoTime();
        var current = new ArrayList<>(roads);
        var published = new LinkedHashMap<Long, RoadData>();
        var cache = new TerrainSamplingCache();
        var streams = StreamsReflowingCompat.openSession(level);
        try (var scope = ConfigService.useRouteSettings(ConfigService.captureRouteSettings())) {
            for (int first = 0; first < current.size(); first++) {
                for (int second = first + 1; second < current.size(); second++) {
                    TaskFailures.throwIfInterrupted();
                    if (!RoadLifecycle.allowsWrites()) return;
                    RoadData primary = current.get(first), secondary = current.get(second);
                    if (primary.roadSegmentList().size() < 5 || secondary.roadSegmentList().size() < 5) continue;
                    var a = RoadSnapService.roadBounds(primary);
                    var b = RoadSnapService.roadBounds(secondary);
                    if (a != null && b != null && a.gap(b) > RoadConstants.ROAD_SNAP_THRESHOLD * 4) continue;
                    if (shareBridge(level, primary, secondary, current, second, published, cache, streams)) continue;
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
            if (!published.isEmpty()) committedRoads.accept(level, List.copyOf(published.values()));
            long elapsed = (System.nanoTime() - started) / 1_000_000L;
            if (elapsed >= 1000) LOGGER.info(
                    "【存量道路接驳耗时】 roads={} published={} elapsedMs={}", roads.size(), published.size(), elapsed);
        }
    }

    private static boolean shareBridge(ServerLevel level, RoadData primary, RoadData secondary,
            List<RoadData> current, int second, LinkedHashMap<Long, RoadData> published,
            TerrainSamplingCache cache, StreamsReflowingCompat.SamplingSession streams) {
        try {
            var candidate = ParallelBridgeReuse.connect(primary, secondary);
            if (candidate == null || validate(level, candidate, cache, streams, false) == null) return false;
            if (!RoadShardStorage.commitJunction(level, primary, secondary, primary, candidate)) return false;
            current.set(second, candidate);
            published.remove(RoadShardStorage.computeFingerprint(secondary));
            published.put(RoadShardStorage.computeFingerprint(candidate), candidate);
            LOGGER.info("【存量道路共桥】 owner={} branch={}", RoadShardStorage.computeFingerprint(primary),
                    RoadShardStorage.computeFingerprint(candidate));
            return true;
        } catch (RuntimeException failure) {
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            LOGGER.warn("【共桥未完成，继续检查普通接驳】", failure);
            return false;
        }
    }

    private static RoadData validate(ServerLevel level, RoadData road, TerrainSamplingCache cache,
            StreamsReflowingCompat.SamplingSession streams, boolean retainWaterGaps) {
        if (!RoadDataValidator.validateFinalRoad(road).valid()) return null;
        if (!net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator.hasBuildableConstructionHeight(road, level, cache)) return null;
        var water = FinalRoadWaterValidator.validate(level, road, cache, streams);
        if (!water.safe()) {
            if (!retainWaterGaps || !FinalRoadWaterValidator.canRetainProtectedGap(water)) return null;
            road = FinalRoadWaterValidator.retainProtectedGaps(level, road, cache, streams);
            if (road == null) return null;
        }
        var connection = ParallelOverlapResolver.connectionOf(road);
        if (connection == null) return null;
        if (ConfigService.routeSettings().structureAvoidanceEnabled()) PathFinalizeOps.refreshPlanningSnapshot(level, connection,
                road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList());
        return FinalRoadStructureValidator.validate(level, connection, road, cache, streams).safe() ? road : null;
    }
}
