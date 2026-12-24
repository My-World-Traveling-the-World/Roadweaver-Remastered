/* 文件职责：规划快照的编排 —— 决定「为哪条路线、在什么时机、取哪批结构」。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import net.minecraft.world.level.Level;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.generation.InitialGenManager;
import net.shiroha233.roadweaver.generation.DetailedRoadGenerationStats;
import net.shiroha233.roadweaver.runtime.progress.SamplingTelemetry;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.util.TaskFutures;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * 按连接、实际走廊或局部圆窗异步准备结构快照，并复用已覆盖的区块与起点。
 * 运行期走廊通过无阻塞队列限制并发，取消和失败沿返回Future交给规划入口。
 * 最终校验读取已准备的完整快照，服务端等待入口负责处理后台回投任务。
 */
public final class SnapshotOrchestrator {
    public static CompletableFuture<Void> preparePlanningSnapshotsAsync(
            ServerLevel level, Collection<StructureConnection> connections) {
        return preparePlanningSnapshotsAsync(level, connections, null);
    }

    /** 默认上报全网结构扫描进度，另将分阶段耗时写入调用方提供的计时器。 */
    public static CompletableFuture<Void> preparePlanningSnapshotsAsync(
            ServerLevel level, Collection<StructureConnection> connections, PrepareTiming timing) {
        return preparePlanningSnapshotsAsync(level, connections, timing, true);
    }

    /** 补边仍占用开局工作预算，但不能复写已经完成的全网结构扫描进度。 */
    public static CompletableFuture<Void> preparePlanningSnapshotsAsync(
            ServerLevel level, Collection<StructureConnection> connections, PrepareTiming timing, boolean reportPlanningProgress) {
        if (level == null || connections == null || connections.isEmpty()
                || !Level.OVERWORLD.equals(level.dimension())
                || !ConfigService.routeSettings().structureAvoidanceEnabled()) {
            return CompletableFuture.completedFuture(null);
        }
        var server = level.getServer();
        if (server == null) return CompletableFuture.completedFuture(null);

        List<StructureConnection> connectionSnapshot = List.copyOf(connections);
        CompletableFuture<Void> result = new CompletableFuture<>();
        Runnable task = () -> {
            if (result.isDone()) return;
            try {
                var source = PlanningSnapshotPreparation.preparePlanningSnapshotsOnServerThread(
                                level, connectionSnapshot, timing, reportPlanningProgress);
                result.whenComplete((ignored, failure) -> {
                    if (result.isCancelled()) source.cancel(true);
                });
                source.whenComplete((ignored, failure) -> {
                            if (failure == null) result.complete(null);
                            else result.completeExceptionally(failure);
                        });
            } catch (Throwable failure) {
                result.completeExceptionally(failure);
            }
        };
        if (server.isSameThread()) task.run();
        else server.execute(task);
        return result;
    }

    /** 异步准备多条实际路径所需的结构走廊快照。 */
    public static CompletableFuture<Void> preparePlanningSnapshotsForPathsAsync(
            ServerLevel level, Map<StructureConnection, List<BlockPos>> paths) {
        return preparePlanningSnapshotsForPathsAsync(level, paths, true, null);
    }

    public static CompletableFuture<Void> preparePlanningSnapshotsForPathsAsync(
            ServerLevel level,
            Map<StructureConnection, List<BlockPos>> paths,
            ThreadPoolManager.TaskRole requestedRole) {
        return preparePlanningSnapshotsForPathsAsync(level, paths, true, requestedRole);
    }

    /** 局部改线后增量刷新走廊快照，避免每轮重新构建全域快照。 */
    public static CompletableFuture<Void> ensurePlanningSnapshotForPathAsync(
            ServerLevel level, StructureConnection connection, List<BlockPos> path) {
        if (connection == null || path == null || path.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        return preparePlanningSnapshotsForPathsAsync(
                level, Map.of(connection, List.copyOf(path)), false,
                ThreadPoolManager.TaskRole.SNAPSHOT);
    }

    /** 终验直接取得本轮发布的快照引用，发布后的缓存淘汰不会把已准备的证据变成缺失。 */
    public static CompletableFuture<PlanningSnapshot> preparePlanningSnapshotForPathAsync(
            ServerLevel level, StructureConnection connection, List<BlockPos> path) {
        if (level == null || connection == null || path == null || path.isEmpty()) {
            return CompletableFuture.failedFuture(
                    new PlanningSnapshotUnavailableException("缺少最终路径的结构快照输入"));
        }
        var pinned = new AtomicReference<PlanningSnapshot>();
        var prepared = preparePlanningSnapshotsForPathsAsync(
                level, Map.of(connection, List.copyOf(path)), false,
                ThreadPoolManager.TaskRole.SNAPSHOT, pinned::set);
        return TaskFutures.compose(prepared, ignored -> {
            var snapshot = pinned.get();
            return snapshot == null
                    ? CompletableFuture.failedFuture(
                            new PlanningSnapshotUnavailableException("最终路径结构快照未发布"))
                    : CompletableFuture.completedFuture(snapshot);
        });
    }

    /** 单个圆域结构探测允许准备的区块数量。 */
    public static final int MAX_CIRCLE_PROBE_CHUNKS = 256;

    /** 按区块中心枚举方式限制圆窗半径，使探测量不超过既定上限。 */
    public static int clampCircleProbeRadius(int requestedRadius) {
        int radius = Math.max(1, requestedRadius);
        while (radius > 16
                && (long) (Math.PI * radius * radius / 256.0D) > MAX_CIRCLE_PROBE_CHUNKS) {
            radius -= 16;
        }
        return radius;
    }

    public static CompletableFuture<Void> ensurePlanningSnapshotForCircleAsync(
            ServerLevel level,
            StructureConnection connection,
            BlockPos center,
            int radius) {
        if (radius <= 0) return CompletableFuture.completedFuture(null);
        int effectiveRadius = clampCircleProbeRadius(radius);
        if (effectiveRadius < radius) {
            StructureAvoidanceService.LOGGER.info("【结构探测预算不足，圆形快照半径已夹取】 " + "RoadWeaver circle snapshot radius clamped by probe budget: requested={} effective={} maxProbeChunks={}",
                    radius, effectiveRadius, MAX_CIRCLE_PROBE_CHUNKS);
        }
        return preparePlanningSnapshotForSearchWindow(level, connection, center, effectiveRadius);
    }

    /** 已选定搜索圆窗时，结构证据要覆盖同一个圆窗，不能悄悄缩小用户配置的采样范围。 */
    public static CompletableFuture<Void> preparePlanningSnapshotForSearchWindow(
            ServerLevel level, StructureConnection connection, BlockPos center, int effectiveRadius) {
        if (level == null || connection == null || center == null || effectiveRadius <= 0) {
            return CompletableFuture.completedFuture(null);
        }
        int minChunkX = Math.floorDiv(center.getX() - effectiveRadius, 16);
        int maxChunkX = Math.floorDiv(center.getX() + effectiveRadius, 16);
        int minChunkZ = Math.floorDiv(center.getZ() - effectiveRadius, 16);
        int maxChunkZ = Math.floorDiv(center.getZ() + effectiveRadius, 16);
        long radiusSquared = (long) effectiveRadius * effectiveRadius;
        List<BlockPos> probes = new ArrayList<>();
        probes.add(center);
        for (int cz = minChunkZ; cz <= maxChunkZ; cz++) {
            for (int cx = minChunkX; cx <= maxChunkX; cx++) {
                int x = cx * 16 + 8;
                int z = cz * 16 + 8;
                long dx = (long) x - center.getX();
                long dz = (long) z - center.getZ();
                if (dx * dx + dz * dz <= radiusSquared + 256L) {
                    probes.add(new BlockPos(x, center.getY(), z));
                }
            }
        }
        StructureAvoidanceService.LOGGER.info("【局部圆形结构快照探测范围】 " + "RoadWeaver local structure circle snapshot: center=({}, {}) radius={} probeChunks={}",
                center.getX(), center.getZ(), effectiveRadius, probes.size());
        return preparePlanningSnapshotsForPathsAsync(
                level, Map.of(connection, List.copyOf(probes)), false,
                ThreadPoolManager.TaskRole.SNAPSHOT);
    }

    static CompletableFuture<Void> preparePlanningSnapshotsForPathsAsync(
            ServerLevel level,
            Map<StructureConnection, List<BlockPos>> paths,
            boolean trackInitialProgress,
            ThreadPoolManager.TaskRole requestedRole) {
        return preparePlanningSnapshotsForPathsAsync(
                level, paths, trackInitialProgress, requestedRole, null);
    }

    private static CompletableFuture<Void> preparePlanningSnapshotsForPathsAsync(
            ServerLevel level,
            Map<StructureConnection, List<BlockPos>> paths,
            boolean trackInitialProgress,
            ThreadPoolManager.TaskRole requestedRole,
            Consumer<PlanningSnapshot> retainSnapshot) {
        if (level == null || paths == null || paths.isEmpty()
                || !Level.OVERWORLD.equals(level.dimension())
                || !ConfigService.routeSettings().structureAvoidanceEnabled()) {
            return CompletableFuture.completedFuture(null);
        }
        var server = level.getServer();
        if (server == null) return CompletableFuture.completedFuture(null);

        Map<StructureConnection, List<BlockPos>> pathSnapshot = new LinkedHashMap<>();
        for (Map.Entry<StructureConnection, List<BlockPos>> entry : paths.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null || entry.getValue().isEmpty()) continue;
            pathSnapshot.put(entry.getKey(), List.copyOf(entry.getValue()));
        }
        if (pathSnapshot.isEmpty()) return CompletableFuture.completedFuture(null);

        CompletableFuture<Void> result = new CompletableFuture<>();
        try {
            CompletableFuture<Void> source = preparePathCorridorSnapshots(
                    level,
                    pathSnapshot,
                    trackInitialProgress && InitialGenManager.isActive(),
                    requestedRole, retainSnapshot);
            source.whenComplete((ignored, failure) -> {
                        if (failure == null) result.complete(null);
                        else result.completeExceptionally(failure);
                    });
            result.whenComplete((ignored, failure) -> {
                if (result.isCancelled()) source.cancel(true);
            });
        } catch (Throwable failure) {
            result.completeExceptionally(failure);
        }
        return result;
    }

    static CompletableFuture<Void> preparePathCorridorSnapshots(
            ServerLevel level,
            Map<StructureConnection, List<BlockPos>> paths,
            boolean trackInitialProgress,
            ThreadPoolManager.TaskRole requestedRole,
            Consumer<PlanningSnapshot> retainSnapshot) {
        if (trackInitialProgress) {
            return preparePathCorridorSnapshotsNow(level, paths, true, requestedRole, retainSnapshot);
        }
        List<CompletableFuture<Void>> routeFutures = new ArrayList<>(paths.size());
        for (Map.Entry<StructureConnection, List<BlockPos>> entry : paths.entrySet()) {
            StructureConnection connection = entry.getKey();
            List<BlockPos> path = entry.getValue();
            if (connection == null || path == null || path.isEmpty()) continue;
            RouteKey routeKey = StructureAvoidanceService.routeKey(level, connection);
            AtomicReference<CompletableFuture<Void>> createdRef = new AtomicReference<>();
            StructureAvoidanceCache.IN_FLIGHT_ROUTE_CORRIDORS.compute(routeKey, (ignored, existing) -> {
                CompletableFuture<Void> predecessor = existing == null
                        ? CompletableFuture.completedFuture(null)
                        : existing.handle((completed, failure) -> null);
                CompletableFuture<Void> created = TaskFutures.compose(predecessor, completed ->
                        preparePathCorridorSnapshotWithPermit(
                                level,
                                Map.of(connection, List.copyOf(path)),
                                trackInitialProgress,
                                requestedRole, retainSnapshot));
                createdRef.set(created);
                return created;
            });
            CompletableFuture<Void> created = createdRef.get();
            created.whenComplete((completed, failure) ->
                    StructureAvoidanceCache.IN_FLIGHT_ROUTE_CORRIDORS.remove(routeKey, created));
            routeFutures.add(created);
        }
        var result = CompletableFuture.allOf(routeFutures.toArray(CompletableFuture[]::new));
        result.whenComplete((ignored, failure) -> {
            if (result.isCancelled()) routeFutures.forEach(future -> future.cancel(true));
        });
        return result;
    }

    static CompletableFuture<Void> preparePathCorridorSnapshotWithPermit(
            ServerLevel level,
            Map<StructureConnection, List<BlockPos>> paths,
            boolean trackInitialProgress,
            ThreadPoolManager.TaskRole requestedRole,
            Consumer<PlanningSnapshot> retainSnapshot) {
        if (trackInitialProgress) {
            return preparePathCorridorSnapshotsNow(level, paths, true, requestedRole, retainSnapshot);
        }
        return StructureAvoidanceCache.RUNTIME_CORRIDORS.submit(
                () -> preparePathCorridorSnapshotsNow(level, paths, false, requestedRole, retainSnapshot));
    }

    static CompletableFuture<Void> preparePathCorridorSnapshotsNow(
            ServerLevel level,
            Map<StructureConnection, List<BlockPos>> paths,
            boolean trackInitialProgress,
            ThreadPoolManager.TaskRole requestedRole,
            Consumer<PlanningSnapshot> retainSnapshot) {
        long startedAt = System.nanoTime();
        long epoch = ThreadPoolManager.currentEpoch();
        StructureFileStorage.StructureSnapshot storageSnapshot = StructureFileStorage.getStructureSnapshot(level);
        ThreadPoolManager.TaskRole role = trackInitialProgress
                ? ThreadPoolManager.TaskRole.INITIAL
                : requestedRole == null ? ThreadPoolManager.TaskRole.STRUCTURE : requestedRole;
        if (trackInitialProgress) {
            // 此时已生成候选路径，走廊细查只更新子操作，保留真实路径阶段。
            SamplingTelemetry.enterCorridorCheck();
        }

        var batch = new CorridorBatch(
                level, storageSnapshot, epoch, startedAt, trackInitialProgress, role, retainSnapshot);
        var prediction = ThreadPoolManager.supplyAsync(role, () -> batch.predict(paths));
        var withWaystones = TaskFutures.compose(prediction, batch::prepareWaystones);
        return TaskFutures.compose(withWaystones, batch::resolve);
    }

    /** 预测与精确解析共用本轮世界代次、存储快照和任务角色。路径只在预测阶段使用。 */
    private record CorridorBatch(ServerLevel level, StructureFileStorage.StructureSnapshot storageSnapshot,
                                 long epoch, long startedAt, boolean trackInitialProgress,
                                 ThreadPoolManager.TaskRole role, Consumer<PlanningSnapshot> retainSnapshot) {
        /** 先按路线扣除已解析起点，再按首次遇到的顺序汇总本批需要解析的起点。 */
        private SnapshotPreparation predict(Map<StructureConnection, List<BlockPos>> paths) {
            if (!ThreadPoolManager.isEpoch(epoch)) {
                throw new CancellationException("RoadWeaver world changed before corridor prediction");
            }
            var corridors = PathCorridorBuilder.buildPathCorridors(level, paths, true, retainSnapshot);
            var obstacleCandidates = PathCorridorBuilder.predictObstacleCandidatesForCorridors(
                    level, corridors, trackInitialProgress);
            Map<RouteKey, RouteStartPlan> routePlans = new LinkedHashMap<>();
            Set<PreparedStartKey> uniqueStarts = new LinkedHashSet<>();
            int reusedStarts = 0;
            for (Map.Entry<RouteKey, PathCorridorPlan> entry : corridors.entrySet()) {
                RouteKey key = entry.getKey();
                PathCorridorPlan corridor = entry.getValue();
                Set<PreparedStartKey> collected = PathCorridorBuilder.collectCorridorStartKeys(
                        level, storageSnapshot, corridor.candidateChunks(), corridor.path(),
                        obstacleCandidates.getOrDefault(key, List.of()));
                PlanningSnapshot previous = corridor.previousSnapshot();
                Set<PreparedStartKey> starts = new LinkedHashSet<>(collected);
                if (previous != null && !previous.resolvedStarts().isEmpty()) {
                    starts.removeAll(previous.resolvedStarts());
                    reusedStarts += collected.size() - starts.size();
                }
                DetailedRoadGenerationStats.recordCorridorNewStarts(starts.size());
                routePlans.put(key, new RouteStartPlan(
                        corridor.connection(), starts, corridor.candidateChunks(), previous));
                uniqueStarts.addAll(starts);
            }
            if (reusedStarts > 0) {
                StructureAvoidanceService.LOGGER.info("【路径走廊复用了精确结构起点】 " + "RoadWeaver path corridor reused exact structure starts: routes={} reused={} newlyRequired={}",
                        routePlans.size(), reusedStarts, uniqueStarts.size());
            }
            return new SnapshotPreparation(routePlans, List.copyOf(uniqueStarts));
        }

        /** 实时区块仅在服务端线程读取，缺失区块的存档补查仍交给后台任务。 */
        private CompletableFuture<SnapshotPreparation> prepareWaystones(SnapshotPreparation preparation) {
            if (preparation.routePlans().isEmpty()) return CompletableFuture.completedFuture(preparation);
            var waystones = new LoadedWaystoneObstacles();
            var captured = StructureAvoidanceService.callOnServerThread(level, () -> {
                ThreadPoolManager.requireCurrentEpoch(epoch);
                for (var plan : preparation.routePlans().values()) {
                    waystones.capture(plan.connection(), plan.coveredCandidateChunks(),
                            key -> LoadedWaystoneObstacles.fromLoadedChunk(level, key));
                }
                return preparation;
            });
            return TaskFutures.compose(captured, planned -> ThreadPoolManager.supplyAsync(role, () -> {
                ThreadPoolManager.requireCurrentEpoch(epoch);
                Map<StructureConnection, Set<OwnedStructureBox>> boxes = new LinkedHashMap<>();
                for (var plan : planned.routePlans().values()) {
                    boxes.put(plan.connection(), waystones.resolve(
                            plan.connection(), keys -> LoadedWaystoneObstacles.fromStorage(level, keys)));
                }
                return new SnapshotPreparation(planned.routePlans(), planned.uniqueStarts(), Map.copyOf(boxes));
            }));
        }

        /** 串联本批独占的解析任务，使调用方取消时能传递到当前阶段。 */
        private CompletableFuture<Void> resolve(SnapshotPreparation preparation) {
            if (!ThreadPoolManager.isEpoch(epoch)) {
                return CompletableFuture.failedFuture(
                        new CancellationException("RoadWeaver world changed before corridor start resolution"));
            }
            if (trackInitialProgress) {
                SamplingTelemetry.setPlanningStartPlan(
                        preparation.uniqueStarts().size(), "loading_road_corridor_structure_starts");
            }
            var timing = PrepareTiming.forStructureSets(null);
            var resolution = PreparedStartResolver.resolvePreparedStartsAsync(
                    level, preparation.uniqueStarts(), trackInitialProgress, role, timing);
            return TaskFutures.compose(resolution, resolvedStarts -> {
                var published = publish(preparation, resolvedStarts);
                if (timing != null) timing.reportStructureSets("corridor", preparation, resolvedStarts);
                return published;
            });
        }

        /** 解析完成后再次核对世界代次，逐路发布完毕再结束走廊检查进度。 */
        private CompletableFuture<Void> publish(SnapshotPreparation preparation,
                Map<PreparedStartKey, List<OwnedStructureBox>> resolvedStarts) {
            if (!ThreadPoolManager.isEpoch(epoch)) {
                throw new CancellationException("结构快照所属世界已停止");
            }
            int resolvedBoxes = 0;
            for (var entry : preparation.routePlans().entrySet()) {
                RouteStartPlan plan = entry.getValue();
                Set<OwnedStructureBox> boxes = new HashSet<>(
                        preparation.waystones().getOrDefault(plan.connection(), Set.of()));
                for (PreparedStartKey start : plan.starts()) {
                    List<OwnedStructureBox> prepared = resolvedStarts.get(start);
                    if (prepared != null) boxes.addAll(prepared);
                }
                var merged = mergeRoute(storageSnapshot, entry.getKey(), plan, boxes);
                resolvedBoxes += boxes.size();
                if (retainSnapshot != null) retainSnapshot.accept(merged);
            }
            if (trackInitialProgress) {
                SamplingTelemetry.completePlanningSnapshots("road_corridor_structures_ready");
            }
            StructureAvoidanceService.LOGGER.info("【路径走廊快照合并耗时】 "
                            + "RoadWeaver path corridor snapshots: dimension={} routes={} uniqueStarts={} resolvedBoxes={} totalMs={}",
                    level.dimension().location(), preparation.routePlans().size(),
                    preparation.uniqueStarts().size(), resolvedBoxes, StructureAvoidanceService.elapsedMillis(startedAt));
            return CompletableFuture.completedFuture(null);
        }

    }

    /** 按当前缓存、本轮旧证据和新增保护盒的并集发布，首次入缓存才排入淘汰队列。 */
    static PlanningSnapshot mergeRoute(StructureFileStorage.StructureSnapshot storageSnapshot,
            RouteKey key, RouteStartPlan plan, Set<OwnedStructureBox> boxes) {
        StructureAvoidanceService.indexConstructionBoxes(boxes);
        AtomicReference<PlanningSnapshot> previousRef = new AtomicReference<>();
        PlanningSnapshot merged = StructureAvoidanceCache.PLANNING_SNAPSHOTS.compute(key, (ignored, current) -> {
            previousRef.set(current);
            current = plan.retainPreviousSnapshot(current);
            Set<OwnedStructureBox> allBoxes = new HashSet<>();
            if (current != null) allBoxes.addAll(current.boxes());
            allBoxes.addAll(boxes);
            Set<StructureOwnerKey> endpointOwners = EndpointOwnerResolver.resolveEndpointOwners(
                    plan.connection(), storageSnapshot, allBoxes);
            return PlanningSnapshot.merge(plan.connection(), current, boxes,
                    plan.starts(), plan.coveredCandidateChunks(), endpointOwners);
        });
        PlanningSnapshot previous = previousRef.get();
        StructureAvoidanceCache.ROUTE_ENDPOINT_OWNERS.put(key, merged.endpointOwners());
        if (previous == null) {
            StructureAvoidanceCache.PLANNING_SNAPSHOT_ORDER.add(key);
            StructureAvoidanceService.trimBounded(StructureAvoidanceCache.PLANNING_SNAPSHOTS,
                    StructureAvoidanceCache.PLANNING_SNAPSHOT_ORDER, StructureAvoidanceService.PLANNING_SNAPSHOT_CACHE_CAPACITY);
        }
        return merged;
    }
}
