/* 文件职责：在服务端线程取得规划输入，异步预测、解析结构起点并逐条发布路线快照。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.generation.InitialGenManager;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.runtime.progress.InitialGenerationStage;
import net.shiroha233.roadweaver.runtime.progress.SamplingTelemetry;
import net.shiroha233.roadweaver.util.TaskFutures;

import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;

/** 每批规划独占一次预测和解析，取消沿组合任务传给当前阶段。 */
final class PlanningSnapshotPreparation {
    private final ServerLevel level;
    private final PrepareTiming timing;
    private final long snapshotStartedAt = System.nanoTime();
    private final CounterBaseline counters = new CounterBaseline();
    private final boolean trackInitialProgress;
    private final StructureFileStorage.StructureSnapshot storageSnapshot;
    private final long epoch;
    private final ThreadPoolManager.TaskRole predictionRole;
    private final Map<StructureConnection, Set<OwnedStructureBox>> loadedWaystones = new LinkedHashMap<>();

    static CompletableFuture<Void> preparePlanningSnapshotsOnServerThread(
            ServerLevel level, Collection<StructureConnection> connections,
            PrepareTiming timing, boolean reportPlanningProgress) {
        var server = level.getServer();
        if (server == null || !server.isSameThread()) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("Structure snapshots must be submitted on the server thread"));
        }
        if (timing != null) timing.markRan();
        var batch = new PlanningSnapshotPreparation(level, timing, reportPlanningProgress);
        var waystones = new LoadedWaystoneObstacles();
        for (var connection : connections) {
            if (connection != null && !StructureAvoidanceCache.PLANNING_SNAPSHOTS
                    .containsKey(StructureAvoidanceService.routeKey(level, connection))) {
                waystones.capture(connection, key -> LoadedWaystoneObstacles.fromLoadedChunk(level, key));
            }
        }
        if (timing != null) timing.addServerInit(System.nanoTime() - batch.snapshotStartedAt);
        var prediction = ThreadPoolManager.supplyAsync(batch.predictionRole, () -> batch.predict(connections, waystones));
        return TaskFutures.compose(prediction, batch::resolve);
    }

    /** 服务端线程固定本批的存储视图和世界代次。开局补边共享开局线程，只有首轮规划更新全网进度。 */
    private PlanningSnapshotPreparation(ServerLevel level, PrepareTiming timing, boolean reportPlanningProgress) {
        this.level = level;
        this.timing = PrepareTiming.forStructureSets(timing);
        boolean startup = InitialGenManager.isActive();
        trackInitialProgress = startup && reportPlanningProgress;
        if (trackInitialProgress) {
            SamplingTelemetry.enterStage(InitialGenerationStage.PLANNING, "predicting_structure_obstacles");
        }
        storageSnapshot = StructureFileStorage.getStructureSnapshot(level);
        epoch = ThreadPoolManager.currentEpoch();
        predictionRole = startup ? ThreadPoolManager.TaskRole.INITIAL : ThreadPoolManager.TaskRole.STRUCTURE;
    }

    /** 跳过已有快照的路线，按连接顺序汇总首次出现的起点，供后续统一解析。 */
    private SnapshotPreparation predict(Collection<StructureConnection> connections, LoadedWaystoneObstacles waystones) {
        long predictionStartedAt = System.nanoTime();
        if (!ThreadPoolManager.isEpoch(epoch)) {
            throw new CancellationException("RoadWeaver world changed before structure prediction");
        }
        long tileSampleStartedAt = System.nanoTime();
        var obstacleCandidates = PathCorridorBuilder.predictObstacleCandidates(level, connections, trackInitialProgress);
        if (timing != null) timing.addTileSample(System.nanoTime() - tileSampleStartedAt);

        long startKeyStartedAt = System.nanoTime();
        Map<RouteKey, RouteStartPlan> routePlans = new LinkedHashMap<>();
        Set<PreparedStartKey> uniqueStarts = new LinkedHashSet<>();
        for (StructureConnection connection : connections) {
            if (connection == null) continue;
            RouteKey key = StructureAvoidanceService.routeKey(level, connection);
            if (StructureAvoidanceCache.PLANNING_SNAPSHOTS.containsKey(key)) continue;
            loadedWaystones.put(connection, waystones.resolve(connection, keys -> LoadedWaystoneObstacles.fromStorage(level, keys)));
            Set<PreparedStartKey> starts = PathCorridorBuilder.collectPlanningStartKeys(
                    level, connection, storageSnapshot, obstacleCandidates.getOrDefault(key, List.of()));
            routePlans.put(key, new RouteStartPlan(connection, starts,
                    PathCorridorBuilder.initialCoveredChunks(connection, waystones.coveredChunks(connection))));
            uniqueStarts.addAll(starts);
        }
        if (timing != null) {
            timing.addStartKeys(System.nanoTime() - startKeyStartedAt);
            timing.setRoutes(routePlans.size());
            timing.setStarts(uniqueStarts.size());
        }
        SnapshotPreparation preparation = new SnapshotPreparation(routePlans, List.copyOf(uniqueStarts));
        StructureAvoidanceService.LOGGER.debug("【结构预测阶段耗时】 RoadWeaver structure prediction timing: "
                        + "dimension={} routes={} uniqueStarts={} elapsedMs={}",
                level.dimension().location(), routePlans.size(), uniqueStarts.size(),
                StructureAvoidanceService.elapsedMillis(predictionStartedAt));
        return preparation;
    }

    private CompletableFuture<Void> resolve(SnapshotPreparation preparation) {
        if (!ThreadPoolManager.isEpoch(epoch)) {
            return CompletableFuture.failedFuture(new CancellationException(
                    "RoadWeaver world changed before structure snapshot loading"));
        }
        if (trackInitialProgress) {
            SamplingTelemetry.setPlanningStartPlan(preparation.uniqueStarts().size(), "loading_exact_structure_starts");
        }
        long resolutionStartedAt = System.nanoTime();
        var resolution = PreparedStartResolver.resolvePreparedStartsAsync(
                level, preparation.uniqueStarts(), trackInitialProgress, timing);
        return TaskFutures.compose(resolution, resolvedStarts -> {
            publish(preparation, resolvedStarts, resolutionStartedAt);
            return CompletableFuture.completedFuture(null);
        });
    }

    /** 解析完成后再次核对世界代次。缓存计时包含施工盒索引、快照发布和有界淘汰。 */
    private void publish(SnapshotPreparation preparation, Map<PreparedStartKey, List<OwnedStructureBox>> resolvedStarts,
                         long resolutionStartedAt) {
        ThreadPoolManager.requireCurrentEpoch(epoch);
        if (timing != null) timing.addStructureOverlay(System.nanoTime() - resolutionStartedAt);
        long cacheWriteStartedAt = System.nanoTime();
        for (var entry : preparation.routePlans().entrySet()) {
            RouteStartPlan plan = entry.getValue();
            Set<OwnedStructureBox> boxes = new HashSet<>();
            boxes.addAll(loadedWaystones.getOrDefault(plan.connection(), Set.of()));
            for (PreparedStartKey start : plan.starts()) {
                List<OwnedStructureBox> prepared = resolvedStarts.get(start);
                if (prepared != null) boxes.addAll(prepared);
            }
            StructureAvoidanceService.indexConstructionBoxes(boxes);
            Set<StructureOwnerKey> endpointOwners = EndpointOwnerResolver.resolveEndpointOwners(
                    plan.connection(), storageSnapshot, boxes);
            PlanningSnapshot snapshot = PlanningSnapshot.forRoute(
                    plan.connection(), boxes, plan.starts(), plan.coveredCandidateChunks(), endpointOwners);
            StructureAvoidanceCache.ROUTE_ENDPOINT_OWNERS.put(entry.getKey(), snapshot.endpointOwners());
            StructureAvoidanceService.putBounded(StructureAvoidanceCache.PLANNING_SNAPSHOTS,
                    StructureAvoidanceCache.PLANNING_SNAPSHOT_ORDER, entry.getKey(), snapshot,
                    StructureAvoidanceService.PLANNING_SNAPSHOT_CACHE_CAPACITY);
        }
        if (trackInitialProgress) {
            SamplingTelemetry.completePlanningSnapshots("structure_snapshots_ready");
        }
        if (timing != null) {
            timing.addCacheWrite(System.nanoTime() - cacheWriteStartedAt);
            timing.observeWorkerThread();
        }
        counters.report(level, preparation, timing, resolutionStartedAt, snapshotStartedAt);
        if (timing != null) timing.reportStructureSets("planning", preparation, resolvedStarts);
    }

    /** 进程计数器的前后差值覆盖本批执行时段，可能包含并发批次的活动。 */
    private static final class CounterBaseline {
        private final long predictedBefore = StructureAvoidanceDiagnostics.PREDICTED_DIRECT_LOOKUPS.get();
        private final long manualBefore = StructureAvoidanceDiagnostics.MANUAL_REFERENCE_LOOKUPS.get();
        private final long cacheBefore = StructureAvoidanceDiagnostics.PREPARED_CACHE_HITS.get();
        private final long emptyBefore = StructureAvoidanceDiagnostics.PREPARED_EMPTY_RESULTS.get();
        private final long boxesBefore = StructureAvoidanceDiagnostics.PREPARED_EXACT_BOXES.get();
        private final long tilesBefore = StructureAvoidanceDiagnostics.OBSTACLE_PREDICTION_TILES.get();
        private final long predictionChunksBefore = StructureAvoidanceDiagnostics.OBSTACLE_PREDICTION_CHUNKS.get();
        private final long tileCacheBefore = StructureAvoidanceDiagnostics.OBSTACLE_TILE_CACHE_HITS.get();
        private final long candidatesBefore = StructureAvoidanceDiagnostics.OBSTACLE_CANDIDATES.get();
        private final long corridorCandidatesBefore = StructureAvoidanceDiagnostics.OBSTACLE_CORRIDOR_CANDIDATES.get();
        private final long directStartsBefore = StructureAvoidanceDiagnostics.DIRECT_STRUCTURE_STARTS.get();
        private final long directFallbacksBefore = StructureAvoidanceDiagnostics.DIRECT_STRUCTURE_FALLBACKS.get();
        private final long impossibleBiomesBefore = StructureAvoidanceDiagnostics.IMPOSSIBLE_BIOME_STARTS.get();

        private void report(ServerLevel level, SnapshotPreparation preparation, PrepareTiming timing,
                            long resolutionStartedAt, long snapshotStartedAt) {
            long predicted = StructureAvoidanceDiagnostics.PREDICTED_DIRECT_LOOKUPS.get() - predictedBefore;
            long manual = StructureAvoidanceDiagnostics.MANUAL_REFERENCE_LOOKUPS.get() - manualBefore;
            long cacheHits = StructureAvoidanceDiagnostics.PREPARED_CACHE_HITS.get() - cacheBefore;
            long empty = StructureAvoidanceDiagnostics.PREPARED_EMPTY_RESULTS.get() - emptyBefore;
            long boxes = StructureAvoidanceDiagnostics.PREPARED_EXACT_BOXES.get() - boxesBefore;
            long tiles = StructureAvoidanceDiagnostics.OBSTACLE_PREDICTION_TILES.get() - tilesBefore;
            long predictionChunks = StructureAvoidanceDiagnostics.OBSTACLE_PREDICTION_CHUNKS.get() - predictionChunksBefore;
            long tileCacheHits = StructureAvoidanceDiagnostics.OBSTACLE_TILE_CACHE_HITS.get() - tileCacheBefore;
            long candidates = StructureAvoidanceDiagnostics.OBSTACLE_CANDIDATES.get() - candidatesBefore;
            long corridorCandidates = StructureAvoidanceDiagnostics.OBSTACLE_CORRIDOR_CANDIDATES.get() - corridorCandidatesBefore;
            long directStarts = StructureAvoidanceDiagnostics.DIRECT_STRUCTURE_STARTS.get() - directStartsBefore;
            long directFallbacks = StructureAvoidanceDiagnostics.DIRECT_STRUCTURE_FALLBACKS.get() - directFallbacksBefore;
            long impossibleBiomes = StructureAvoidanceDiagnostics.IMPOSSIBLE_BIOME_STARTS.get() - impossibleBiomesBefore;
            if (timing != null) {
                timing.setObstacleTiles((int) Math.min(Integer.MAX_VALUE, tiles));
                timing.setResolvedBoxes((int) Math.min(Integer.MAX_VALUE, boxes));
            }
            if (predicted + manual + cacheHits + tiles + tileCacheHits > 0L) {
                StructureAvoidanceService.LOGGER.info("【结构快照来源、缓存与精确包围盒统计】 RoadWeaver structure snapshots: "
                                + "obstacleTiles={} predictionChunks={} obstacleTileCacheHits={} obstacleCandidates={} "
                                + "corridorCandidates={} predictedDirect={} nativeDirectStarts={} realChunkFallbacks={} "
                                + "manualReferenceFallback={} cacheHits={} emptyResults={} exactPieceBoxes={} impossibleBiomeStarts={}",
                        tiles, predictionChunks, tileCacheHits, candidates, corridorCandidates,
                        predicted, directStarts, directFallbacks, manual, cacheHits, empty, boxes, impossibleBiomes);
            }
            StructureAvoidanceService.LOGGER.info("【结构快照解析及总耗时】 RoadWeaver structure snapshot timing: "
                            + "dimension={} routes={} uniqueStarts={} resolutionMs={} totalMs={}",
                    level.dimension().location(), preparation.routePlans().size(), preparation.uniqueStarts().size(),
                    StructureAvoidanceService.elapsedMillis(resolutionStartedAt),
                    StructureAvoidanceService.elapsedMillis(snapshotStartedAt));
            if (PreparedStartResolver.probeEnabled()) {
                StructureAvoidanceService.LOGGER.info("【群系预筛探针进程累计】 RoadWeaver structure biome-prefilter probe: "
                                + "probed={} wouldReject={} wouldRejectNonEmpty={}",
                        StructureAvoidanceDiagnostics.BIOME_PROBE_PROBED.get(),
                        StructureAvoidanceDiagnostics.BIOME_PROBE_REJECTED.get(),
                        StructureAvoidanceDiagnostics.BIOME_PROBE_REJECTED_NONEMPTY.get());
            }
        }
    }
}
