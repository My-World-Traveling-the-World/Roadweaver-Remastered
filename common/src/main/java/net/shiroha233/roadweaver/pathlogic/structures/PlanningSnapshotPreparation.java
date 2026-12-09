/* 文件职责：按原代次、服务器线程和进度顺序准备并发布规划快照。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.generation.InitialGenManager;
import net.shiroha233.roadweaver.runtime.progress.SamplingTelemetry;
import net.shiroha233.roadweaver.runtime.progress.InitialGenerationStage;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.search.StructurePredictor;

import java.util.*;
import java.util.concurrent.CompletableFuture;

// 预测与解析由本次调用独占，取消向当前阶段传播，旧世界结果不得发布。
final class PlanningSnapshotPreparation {
    private PlanningSnapshotPreparation() {}
    static CompletableFuture<Void> preparePlanningSnapshotsOnServerThread(
            ServerLevel level, Collection<StructureConnection> connections,
            PrepareTiming timing, boolean reportPlanningProgress) {
        var server = level.getServer();
        if (server == null || !server.isSameThread()) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("Structure snapshots must be submitted on the server thread"));
        }
        if (timing != null) timing.markRan();

        long snapshotStartedAt = System.nanoTime();
        long predictedBefore = StructureAvoidanceDiagnostics.PREDICTED_DIRECT_LOOKUPS.get();
        long manualBefore = StructureAvoidanceDiagnostics.MANUAL_REFERENCE_LOOKUPS.get();
        long cacheBefore = StructureAvoidanceDiagnostics.PREPARED_CACHE_HITS.get();
        long emptyBefore = StructureAvoidanceDiagnostics.PREPARED_EMPTY_RESULTS.get();
        long boxesBefore = StructureAvoidanceDiagnostics.PREPARED_EXACT_BOXES.get();
        long tilesBefore = StructureAvoidanceDiagnostics.OBSTACLE_PREDICTION_TILES.get();
        long predictionChunksBefore = StructureAvoidanceDiagnostics.OBSTACLE_PREDICTION_CHUNKS.get();
        long tileCacheBefore = StructureAvoidanceDiagnostics.OBSTACLE_TILE_CACHE_HITS.get();
        long candidatesBefore = StructureAvoidanceDiagnostics.OBSTACLE_CANDIDATES.get();
        long corridorCandidatesBefore = StructureAvoidanceDiagnostics.OBSTACLE_CORRIDOR_CANDIDATES.get();
        long directStartsBefore = StructureAvoidanceDiagnostics.DIRECT_STRUCTURE_STARTS.get();
        long directFallbacksBefore = StructureAvoidanceDiagnostics.DIRECT_STRUCTURE_FALLBACKS.get();
        boolean startup = InitialGenManager.isActive();
        // 开局补边仍用开局工作线程，只有首轮规划拥有全局扫描进度。
        boolean trackInitialProgress = startup && reportPlanningProgress;
        if (trackInitialProgress) {
            SamplingTelemetry.enterStage(
                    InitialGenerationStage.PLANNING, "predicting_structure_obstacles");
        }
        StructureFileStorage.StructureSnapshot storageSnapshot = StructureFileStorage.getStructureSnapshot(level);
        long epoch = ThreadPoolManager.currentEpoch();
        ThreadPoolManager.TaskRole predictionRole = startup
                ? ThreadPoolManager.TaskRole.INITIAL
                : ThreadPoolManager.TaskRole.STRUCTURE;
        // 世界与存储快照在服务端线程取得，后续阶段只消费本次输入。
        if (timing != null) timing.addServerInit(System.nanoTime() - snapshotStartedAt);
        var prediction = ThreadPoolManager.supplyAsync(predictionRole, () -> {
            long predictionStartedAt = System.nanoTime();
            if (!ThreadPoolManager.isEpoch(epoch)) {
                throw new java.util.concurrent.CancellationException("RoadWeaver world changed before structure prediction");
            }
            long tileSampleStartedAt = System.nanoTime();
            Map<RouteKey, List<StructurePredictor.AvoidanceStructureCandidate>> obstacleCandidates =
                    PathCorridorBuilder.predictObstacleCandidates(level, connections, trackInitialProgress);
            if (timing != null) timing.addTileSample(System.nanoTime() - tileSampleStartedAt);
            long startKeyStartedAt = System.nanoTime();
            Map<RouteKey, RouteStartPlan> routePlans = new LinkedHashMap<>();
            Set<PreparedStartKey> uniqueStarts = new LinkedHashSet<>();
            for (StructureConnection connection : connections) {
                if (connection == null) continue;
                RouteKey key = StructureAvoidanceService.routeKey(level, connection);
                if (StructureAvoidanceCache.PLANNING_SNAPSHOTS.containsKey(key)) continue;
                Set<PreparedStartKey> starts = PathCorridorBuilder.collectPlanningStartKeys(
                        level, connection, storageSnapshot, obstacleCandidates.getOrDefault(key, List.of()));
                routePlans.put(key, new RouteStartPlan(connection, starts, Set.of()));
                uniqueStarts.addAll(starts);
            }
            if (timing != null) {
                timing.addStartKeys(System.nanoTime() - startKeyStartedAt);
                timing.setRoutes(routePlans.size());
                timing.setStarts(uniqueStarts.size());
            }
            SnapshotPreparation preparation = new SnapshotPreparation(routePlans, List.copyOf(uniqueStarts));
            StructureAvoidanceService.LOGGER.debug("【结构预测阶段耗时】 " + "RoadWeaver structure prediction timing: dimension={} routes={} uniqueStarts={} elapsedMs={}",
                    level.dimension().location(), routePlans.size(), uniqueStarts.size(),
                    StructureAvoidanceService.elapsedMillis(predictionStartedAt));
            return preparation;
        });
        return net.shiroha233.roadweaver.util.TaskFutures.compose(prediction, preparation -> {
            if (!ThreadPoolManager.isEpoch(epoch)) {
                return CompletableFuture.failedFuture(new java.util.concurrent.CancellationException(
                        "RoadWeaver world changed before structure snapshot loading"));
            }
            if (trackInitialProgress) {
                SamplingTelemetry.setPlanningStartPlan(
                        preparation.uniqueStarts().size(), "loading_exact_structure_starts");
            }
            long resolutionStartedAt = System.nanoTime();
            var resolution = PreparedStartResolver.resolvePreparedStartsAsync(
                    level, preparation.uniqueStarts(), trackInitialProgress, timing);
            return net.shiroha233.roadweaver.util.TaskFutures.compose(resolution, resolvedStarts -> {
                ThreadPoolManager.requireCurrentEpoch(epoch);
                // 精确起点解析结束后合并实际占用盒。
                if (timing != null) timing.addStructureOverlay(System.nanoTime() - resolutionStartedAt);
                long cacheWriteStartedAt = System.nanoTime();
                for (Map.Entry<RouteKey, RouteStartPlan> entry : preparation.routePlans().entrySet()) {
                    Set<OwnedStructureBox> boxes = new HashSet<>();
                    for (PreparedStartKey start : entry.getValue().starts()) {
                        List<OwnedStructureBox> prepared = resolvedStarts.get(start);
                        if (prepared != null) boxes.addAll(prepared);
                    }
                    StructureAvoidanceService.indexConstructionBoxes(boxes);
                    Set<StructureOwnerKey> endpointOwners = EndpointOwnerResolver.resolveEndpointOwners(
                            entry.getValue().connection(), storageSnapshot, boxes);
                    PlanningSnapshot snapshot = PlanningSnapshot.forRoute(
                            entry.getValue().connection(), boxes, entry.getValue().starts(), Set.of(), endpointOwners);
                    StructureAvoidanceCache.ROUTE_ENDPOINT_OWNERS.put(entry.getKey(), snapshot.endpointOwners());
                    StructureAvoidanceService.putBounded(StructureAvoidanceCache.PLANNING_SNAPSHOTS, StructureAvoidanceCache.PLANNING_SNAPSHOT_ORDER, entry.getKey(), snapshot,
                            StructureAvoidanceService.PLANNING_SNAPSHOT_CACHE_CAPACITY);
                }
                if (trackInitialProgress) {
                    SamplingTelemetry.completePlanningSnapshots("structure_snapshots_ready");
                }
                // 缓存计时覆盖快照发布、施工盒索引与有界淘汰。
                if (timing != null) {
                    timing.addCacheWrite(System.nanoTime() - cacheWriteStartedAt);
                    timing.observeWorkerThread();
                }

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
                if (timing != null) {
                    timing.setObstacleTiles((int) Math.min(Integer.MAX_VALUE, tiles));
                    timing.setResolvedBoxes((int) Math.min(Integer.MAX_VALUE, boxes));
                }
                if (predicted + manual + cacheHits + tiles + tileCacheHits > 0L) {
                    StructureAvoidanceService.LOGGER.info("【结构快照来源、缓存与精确包围盒统计】 " + "RoadWeaver structure snapshots: obstacleTiles={} predictionChunks={} obstacleTileCacheHits={} obstacleCandidates={} corridorCandidates={} predictedDirect={} nativeDirectStarts={} realChunkFallbacks={} manualReferenceFallback={} cacheHits={} emptyResults={} exactPieceBoxes={} prefilterSkipped={} prefilterKept={} prefilterEnabled={}",
                            tiles, predictionChunks, tileCacheHits, candidates, corridorCandidates,
                            predicted, directStarts, directFallbacks,
                            manual, cacheHits, empty, boxes,
                            StructureAvoidanceService.PREFILTERED_CANDIDATES.get(), StructureAvoidanceService.PREFILTER_KEPT_CANDIDATES.get(),
                            StructureAvoidanceService.STRUCTURE_PREFILTER_ENABLED.get());
                }
                StructureAvoidanceService.LOGGER.info("【结构快照解析及总耗时】 " + "RoadWeaver structure snapshot timing: dimension={} routes={} uniqueStarts={} resolutionMs={} totalMs={}",
                        level.dimension().location(), preparation.routePlans().size(),
                        preparation.uniqueStarts().size(), StructureAvoidanceService.elapsedMillis(resolutionStartedAt),
                        StructureAvoidanceService.elapsedMillis(snapshotStartedAt));
                // 进程内预筛计数仅用于观测。
                // wouldRejectNonEmpty 就是「开群系预筛会丢掉的真实结构数」—— 必须是 0 才算可证明安全。
                StructureAvoidanceService.LOGGER.info("【群系预筛仅计数探测，不改变结构结果】 " + "RoadWeaver structure biome-prefilter probe (count only, results unchanged): "
                                + "probed={} wouldReject={} wouldRejectNonEmpty={} emptyResults={}",
                        StructureAvoidanceDiagnostics.BIOME_PROBE_PROBED.get(), StructureAvoidanceDiagnostics.BIOME_PROBE_REJECTED.get(),
                        StructureAvoidanceDiagnostics.BIOME_PROBE_REJECTED_NONEMPTY.get(), empty);
                return CompletableFuture.completedFuture(null);
            });
        });
    }
}
