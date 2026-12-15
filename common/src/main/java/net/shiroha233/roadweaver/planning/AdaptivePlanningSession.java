/* 文件职责：持有一次矩形规划的上下文，按拓扑、快照、地形和走廊阶段逐轮推进。 */
package net.shiroha233.roadweaver.planning;
import net.shiroha233.roadweaver.pathlogic.structures.SnapshotOrchestrator;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.generation.SpawnFirstRoutes;
import net.shiroha233.roadweaver.runtime.progress.SamplingTelemetry;
import net.shiroha233.roadweaver.pathlogic.structures.PrepareTiming;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.planning.path.PlannedPathCache;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.planning.terrain.TerrainSamplingSessions;
import net.shiroha233.roadweaver.planning.terrain.RoadTerrainPlanningPort;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.util.ComputeService;

/** 一次请求只创建一个会话，所有扩域轮次共用原连接快照、纪元和累计计时。 */
final class AdaptivePlanningSession {
    private final ServerLevel level;
    private final long epoch;
    private final int[] coreBounds;
    private final ThreadPoolManager.TaskRole taskRole;
    private final boolean requireCompletePaths;
    private final List<StructureConnection> existingSnapshot;
    private final boolean startupProgress;
    private final boolean spawnFirst;
    private final AsyncPlanningTiming timing = new AsyncPlanningTiming();
    private final AdaptivePlanState state;
    private final PrepareTiming prepTiming = new PrepareTiming();

    AdaptivePlanningSession(ServerLevel level, long epoch, int[] coreBounds,
            ThreadPoolManager.TaskRole taskRole, boolean requireCompletePaths,
            List<StructureConnection> existingSnapshot) {
        this.level = level;
        this.epoch = epoch;
        this.coreBounds = coreBounds;
        this.taskRole = taskRole;
        this.requireCompletePaths = requireCompletePaths;
        this.existingSnapshot = existingSnapshot;
        this.startupProgress = taskRole == ThreadPoolManager.TaskRole.INITIAL;
        this.spawnFirst = startupProgress && !requireCompletePaths && ConfigService.routeSettings().performance().spawnFirst();
        final AdaptiveCandidateBounds.CandidateGuard guard = AdaptiveCandidateBounds.guard(coreBounds);
        if (guard.tripped()) {
            RoadPlanningService.LOGGER.warn("【异步规划前置条件未满足】 {} ({})", guard.describe(), guard.coreAloneExceedsCap()
                    ? "core 自身面积已超 cap，几何上无法压进；余量落到 MARGIN_FLOOR，core 仍完整枚举（红线）"
                    : "余量已收窄到能落进 cap；core 仍完整枚举（红线）");
        }
        this.state = new AdaptivePlanState(PlanningBoundsOps.configuredPlanMaxEdgeLenBlocks(), guard.finalMargin());
    }

    CompletableFuture<Void> run() {
        return planRound().thenCompose(this::continueRounds)
                .whenComplete((ignored, failure) -> log(failure));
    }

    /** 本轮候选范围始终包含核心，扩域只改变额外枚举的区域。 */
    CompletableFuture<AdaptiveRound> planRound() {
        final int[] candidateBounds = AdaptiveCandidateBounds.boundsWithMargin(coreBounds, state.margin()).toArray();
        if (startupProgress) {
            SamplingTelemetry.beginPlanningRound(state.rounds());
            SamplingTelemetry.setPlanningTilePlan(1, "discovering_structures");
        }
        return ComputeService.supplyAsync(taskRole, () -> discoverTopology(candidateBounds))
                .thenCompose(this::planTerrain)
                .thenCompose(this::prepareCorridor);
    }

    private ArrayList<BlockPos> collectPoints(int[] candidateBounds) {
        ArrayList<BlockPos> points = new ArrayList<>();
        HashSet<Long> seenPos = new HashSet<>();
        RoadPlanningService.collectStructurePointsInto(
                level,
                candidateBounds[0], candidateBounds[1], candidateBounds[2], candidateBounds[3],
                points, seenPos);
        var allowedEndpoints = RoadPlanningService.collectedEndpointKeys(level);
        for (StructureConnection c : existingSnapshot) {
            BlockPos f = new BlockPos(c.from().getX(), 0, c.from().getZ());
            BlockPos t = new BlockPos(c.to().getX(), 0, c.to().getZ());
            if (allowedEndpoints.contains(PlanningUtils.pos2dKey(f))
                    && PlanningBoundsOps.inRect2d(f, candidateBounds[0], candidateBounds[1], candidateBounds[2], candidateBounds[3])) {
                long kf = PlanningUtils.pos2dKey(f);
                if (seenPos.add(kf)) points.add(f);
            }
            if (allowedEndpoints.contains(PlanningUtils.pos2dKey(t))
                    && PlanningBoundsOps.inRect2d(t, candidateBounds[0], candidateBounds[1], candidateBounds[2], candidateBounds[3])) {
                long kt = PlanningUtils.pos2dKey(t);
                if (seenPos.add(kt)) points.add(t);
            }
        }
        return points;
    }

    /** 新结构与既有连接共同形成拓扑，再选出缺草稿、未被抑制和未被本会话接纳的连接。 */
    private PlannedRegionResult discoverTopology(int[] candidateBounds) {
        long phaseStartedAt = System.nanoTime();
        try {
            ThreadPoolManager.requireCurrentEpoch(epoch);
            ArrayList<BlockPos> points = collectPoints(candidateBounds);
            timing.structureCount = points.size();
            if (startupProgress) {
                SamplingTelemetry.beginCoarseTopology(points.size());
            }
            if (points.size() < 2) {
                if (startupProgress) {
                    SamplingTelemetry.completePlanningSnapshots(
                            "structure_topology_ready");
                }
                return new PlannedRegionResult(List.of());
            }

            ModConfig cfg0 = ConfigService.routeSettings();
            ArrayList<StructureConnection> existingInRect = new ArrayList<>();
            var existingCandidates = new LinkedHashSet<StructureConnection>();
            for (StructureConnection c : existingSnapshot) {
                if (PlanningBoundsOps.inRect2d(c.from(), candidateBounds[0], candidateBounds[1], candidateBounds[2], candidateBounds[3]) &&
                        PlanningBoundsOps.inRect2d(c.to(), candidateBounds[0], candidateBounds[1], candidateBounds[2], candidateBounds[3])) {
                    existingInRect.add(c);
                    if (PlanningBoundsOps.edgeTouchesRect(c, coreBounds[0], coreBounds[1], coreBounds[2], coreBounds[3])
                            && (c.status() == null || c.status().requiresPlannedPath())) {
                        existingCandidates.add(c);
                    }
                }
            }

            List<StructureConnection> primaryEdges = RoadPlanningService.planPrimaryEdges(level, points, cfg0);
            if (primaryEdges.isEmpty() && existingInRect.isEmpty()) return new PlannedRegionResult(List.of());

            primaryEdges = primaryEdges.stream()
                    .filter(connection -> PlanningBoundsOps.edgeTouchesRect(
                            connection, coreBounds[0], coreBounds[1], coreBounds[2], coreBounds[3]))
                    .toList();

            List<StructureConnection> filteredPrimary =
                    ConnectionTopologyReconciler.reconcile(level, existingSnapshot, primaryEdges).added();

            ArrayList<StructureConnection> base = new ArrayList<>(existingInRect);
            base.addAll(filteredPrimary);
            ArrayList<BlockPos> componentPoints = PlanningBoundsOps.collectComponentPoints(points, existingInRect, filteredPrimary);
            List<StructureConnection> bridges = ComponentConnector.connectComponents(
                    componentPoints, base,
                    cfg0.planning().bridgeJoinLenBlocks(),
                    cfg0.planning().componentMinAngleDeg(),
                    cfg0.planning().componentDegreeCap()
            );
            bridges = bridges.stream()
                    .filter(connection -> PlanningBoundsOps.edgeTouchesRect(
                            connection, coreBounds[0], coreBounds[1], coreBounds[2], coreBounds[3]))
                    .toList();

            var incoming = new ArrayList<>(existingCandidates);
            incoming.addAll(filteredPrimary);
            incoming.addAll(bridges);
            var allowed = StructureFileStorage.filterSuppressedConnections(level, incoming);
            var region = selectTerrainTasks(new PlannedRegionResult(state.connectionsNeedingPaths(allowed)));
            if (!existingCandidates.isEmpty()) {
                var reader = PlannedPathCache.batchReader(level, TerrainSamplingSessions.forLevel(level).effectiveMode(),
                        cfg0.pathfindingCost());
                region = region.needingDrafts(existingCandidates, reader);
            }
            timing.connectionCount = region.incoming().size();
            if (startupProgress) {
                SamplingTelemetry.completePlanningSnapshots(
                        "structure_topology_ready");
            }
            return region;
        } finally {
            // 多轮耗时累加到同一会话，单轮失败也保留本轮已用时间。
            timing.topologyNanos += System.nanoTime() - phaseStartedAt;
        }
    }

    /** 扩围时保留已有粗稿及前轮已接纳的路段参与选路，本轮只为缺稿的首批连接准备快照。 */
    PlannedRegionResult selectTerrainTasks(PlannedRegionResult region) {
        if (!spawnFirst || region.incoming().isEmpty()) return region;
        ThreadPoolManager.requireCurrentEpoch(epoch);
        var pending = state.pendingTopology(level, existingSnapshot, region.incoming());
        var split = SpawnFirstRoutes.preselect(level, pending, existingSnapshot);
        var selected = region.firstBatch(split);
        RoadPlanningService.LOGGER.info("【开局预选出生点到首村的待建走廊】 [PLAN-SPAWN-FIRST] round={} pending={} candidates={} selected={} connected={}",
                state.rounds(), pending.size(), region.incoming().size(), selected.terrainTasks().size(), split.connected());
        return selected;
    }

    /** 结构快照准备完成后提交地形任务，分别累计快照、排队与实际规划耗时。 */
    private CompletableFuture<TerrainPlannedRegionResult> planTerrain(PlannedRegionResult region) {
        ThreadPoolManager.requireCurrentEpoch(epoch);
        if (region.terrainTasks().isEmpty()) {
            return CompletableFuture.completedFuture(new TerrainPlannedRegionResult(region, null));
        }
        long phaseStartedAt = System.nanoTime();
        return SnapshotOrchestrator.preparePlanningSnapshotsAsync(level, region.terrainTasks(), prepTiming)
                .thenCompose(ignored -> {
                    long submittedAt = System.nanoTime();
                    timing.terrainSnapshotPrepNanos += submittedAt - phaseStartedAt;
                    return ComputeService.supplyAsync(taskRole, () -> solveTerrain(region, submittedAt))
                            .whenComplete((completed, failure) -> timing.terrainNanos += System.nanoTime() - phaseStartedAt);
                });
    }

    private TerrainPlannedRegionResult solveTerrain(PlannedRegionResult region, long submittedAt) {
        ThreadPoolManager.requireCurrentEpoch(epoch);
        int[] terrainBounds = PlanningBoundsOps.boundsIncludingConnections(
                coreBounds[0], coreBounds[1], coreBounds[2], coreBounds[3], region.terrainTasks());
        timing.terrainQueueNanos += System.nanoTime() - submittedAt;
        long[] terrainParts = new long[2];
        var settings = ConfigService.captureRouteSettings();
        var request = new RoadTerrainPlanningPort.Request(level,
                new RoadTerrainPlanningPort.Bounds(terrainBounds[0], terrainBounds[1], terrainBounds[2], terrainBounds[3]),
                region.terrainTasks(), settings.pathfindingCost(), null, 0,
                startupProgress ? RoadTerrainPlanningPort.InitialSolvePass.CAPTURE
                        : RoadTerrainPlanningPort.InitialSolvePass.NONE);
        var terrain = PlanningBoundsOps.planRoadTerrainWithPreparedSnapshots(request, settings, epoch, terrainParts);
        timing.terrainCoreNanos += terrainParts[0];
        timing.terrainTailNanos += terrainParts[1];
        return new TerrainPlannedRegionResult(region, terrain);
    }

    /** 部分成功的草稿也准备其走廊，完整覆盖要求统一留到扩域结束时判断。 */
    CompletableFuture<AdaptiveRound> prepareCorridor(TerrainPlannedRegionResult planned) {
        ThreadPoolManager.requireCurrentEpoch(epoch);
        var incoming = planned.region().incoming();
        if (incoming.isEmpty()) return CompletableFuture.completedFuture(AdaptiveRound.of(incoming, Map.of(), state.margin()));
        Map<StructureConnection, List<BlockPos>> paths = planned.terrain() == null ? Map.of() : planned.terrain().paths();
        if (paths.isEmpty()) {
            return CompletableFuture.completedFuture(AdaptiveRound.of(incoming, paths, state.margin()));
        }
        long phaseStartedAt = System.nanoTime();
        return SnapshotOrchestrator.preparePlanningSnapshotsForPathsAsync(level, paths, taskRole)
                .thenApply(ignored -> AdaptiveRound.of(incoming, paths, state.margin()))
                .whenComplete((ignored, failure) -> timing.snapshotNanos += System.nanoTime() - phaseStartedAt);
    }

    /** 只退回越界草稿，缺路径按请求要求决定扩域，达到上限后统一发布或报告失败。 */
    private CompletableFuture<Void> continueRounds(AdaptiveRound round) {
        ThreadPoolManager.requireCurrentEpoch(epoch);
        state.observeStructures(timing.structureCount);
        state.absorb(round);
        AdaptiveCandidateBounds.Rect bounds =
                AdaptiveCandidateBounds.boundsWithMargin(coreBounds, round.margin());
        List<AdaptiveCandidateBounds.PathBounds> roadBounds =
                List.copyOf(round.pathBounds().values());
        int roadsOutside = AdaptiveCandidateBounds.roadsOutside(bounds, roadBounds);
        boolean complete = round.complete() && state.complete();
        boolean mustExpand = roadsOutside > 0 || (requireCompletePaths && !complete);
        if (!mustExpand || !state.canExpand()) {
            if (requireCompletePaths && !complete) {
                return CompletableFuture.failedFuture(new IllegalStateException(
                        "RoadWeaver could not persist every path required by a Chunky readiness region"));
            }
            return finish();
        }
        // 越界草稿退回后重新规划，本轮范围内的已完成路线继续保留。
        for (Map.Entry<PlannedPathKey, AdaptiveCandidateBounds.PathBounds> entry
                : round.pathBounds().entrySet()) {
            if (!entry.getValue().within(bounds)) {
                state.rewind(entry.getKey());
                PlannedPathCache.discard(level, entry.getKey());
            }
        }
        state.roadsExpanded += Math.max(1, roadsOutside);
        int fromMargin = round.margin();
        state.expand();
        RoadPlanningService.LOGGER.info("【规划边界按路线越界情况扩大】 " + "[PLAN-ADAPTIVE] expand round={} margin={} fromMargin={} toMargin={} roadsOutside={} "
                        + "maxOvershoot={} fromBounds=[{},{} -> {},{}] toBounds=[{},{} -> {},{}]",
                state.rounds(), state.margin(), fromMargin, state.margin(), roadsOutside,
                AdaptiveCandidateBounds.maxOvershoot(bounds, roadBounds),
                bounds.minX(), bounds.minZ(), bounds.maxX(), bounds.maxZ(),
                AdaptiveCandidateBounds.boundsWithMargin(coreBounds, state.margin()).minX(),
                AdaptiveCandidateBounds.boundsWithMargin(coreBounds, state.margin()).minZ(),
                AdaptiveCandidateBounds.boundsWithMargin(coreBounds, state.margin()).maxX(),
                AdaptiveCandidateBounds.boundsWithMargin(coreBounds, state.margin()).maxZ());
        return planRound().thenCompose(this::continueRounds);
    }

    /** 全部轮次结束后一次发布，空拓扑完成，取消和旧纪元沿异常退出。 */
    private CompletableFuture<Void> finish() {
        ThreadPoolManager.requireCurrentEpoch(epoch);
        List<StructureConnection> incoming = state.plannedConnections();
        timing.connectionCount = incoming.size();
        if (incoming.isEmpty()) return CompletableFuture.completedFuture(null);
        long phaseStartedAt = System.nanoTime();
        return PlanningBoundsOps.publishIncomingConnectionsAsync(level, epoch, incoming)
                .whenComplete((ignored, failure) ->
                        timing.publishNanos = System.nanoTime() - phaseStartedAt);
    }

    /** 汇总本会话阶段耗时及扩域计数，诊断字段沿用原日志口径。 */
    private void log(Throwable failure) {
        AdaptiveCandidateBounds.Rect initial = AdaptiveCandidateBounds.initial(coreBounds);
        AdaptiveCandidateBounds.Rect expanded =
                AdaptiveCandidateBounds.boundsWithMargin(coreBounds, state.margin());
        RoadPlanningService.LOGGER.info(
                "【异步规划各阶段与发布耗时】 " + "RoadWeaver async planning timing: dimension={} coreBounds=[{},{} -> {},{}] candidateBounds=[{},{} -> {},{}] structures={} connections={} topologyMs={} structureSnapshotsMs={} terrainPlanningMs={} terrainQueueMs={} terrainSnapshotPrepMs={} terrainCoreMs={} terrainTailMs={} publishMs={} totalMs={} success={}",
                level.dimension().location(), coreBounds[0], coreBounds[1], coreBounds[2], coreBounds[3],
                expanded.minX(), expanded.minZ(), expanded.maxX(), expanded.maxZ(),
                state.structures(), timing.connectionCount,
                RoadPlanningService.nanosToMillis(timing.topologyNanos), RoadPlanningService.nanosToMillis(timing.snapshotNanos),
                RoadPlanningService.nanosToMillis(timing.terrainNanos),
                RoadPlanningService.nanosToMillis(timing.terrainQueueNanos), RoadPlanningService.nanosToMillis(timing.terrainSnapshotPrepNanos),
                RoadPlanningService.nanosToMillis(timing.terrainCoreNanos),
                RoadPlanningService.nanosToMillis(timing.terrainTailNanos),
                RoadPlanningService.nanosToMillis(timing.publishNanos),
                RoadPlanningService.elapsedMillis(timing.startedAt), failure == null);
        if (prepTiming.ran()) {
            RoadPlanningService.LOGGER.info("【规划快照阶段耗时明细】 " + "[PLAN-SNAPSHOT-BREAKDOWN] {}", prepTiming.describe());
        }
        // 同时记录请求余量、面积限制后的初值和最终扩域余量，保持已有诊断字段。
        RoadPlanningService.LOGGER.info("【自适应规划边界和扩展轮次汇总】 " + "[PLAN-ADAPTIVE] initialBounds=[{},{} -> {},{}] expanded=[{},{} -> {},{}] "
                        + "roadsExpanded={} expandedRounds={} structures={} connections={} "
                        + "{} appliedMargin={} capMargin={}",
                initial.minX(), initial.minZ(), initial.maxX(), initial.maxZ(),
                expanded.minX(), expanded.minZ(), expanded.maxX(), expanded.maxZ(),
                state.roadsExpanded(), state.expandedRounds(), state.structures(),
                state.plannedConnections().size(),
                AdaptiveCandidateBounds.guard(coreBounds).diagnostics(),
                state.margin(), state.capMargin());
    }

    /** incoming 完整参与扩围和最终发布，terrainTasks 只控制本轮重快照与粗搜的开销。 */
    record PlannedRegionResult(List<StructureConnection> incoming, List<StructureConnection> terrainTasks) {
        PlannedRegionResult(List<StructureConnection> incoming) {
            this(incoming, incoming);
        }

        PlannedRegionResult firstBatch(SpawnFirstRoutes split) {
            if (split.connected()) return new PlannedRegionResult(incoming, List.of());
            if (split.remaining().isEmpty()) return this;
            var first = new HashSet<PlannedPathKey>();
            for (var edge : split.first()) first.add(PlannedPathKey.of(edge));
            return new PlannedRegionResult(incoming, incoming.stream()
                    .filter(edge -> first.contains(PlannedPathKey.of(edge))).toList());
        }

        /** 旧边已经在连接表内，只查本批选中的稿。新边即使延期也要随拓扑发布，供后台续建。 */
        PlannedRegionResult needingDrafts(Set<StructureConnection> existing,
                                          Function<StructureConnection, List<BlockPos>> readDraft) {
            var missing = new LinkedHashSet<StructureConnection>();
            for (var edge : terrainTasks) {
                if (!existing.contains(edge) || readDraft.apply(edge).size() < 2) missing.add(edge);
            }
            var tasks = List.copyOf(missing);
            if (terrainTasks == incoming) return new PlannedRegionResult(tasks);
            var publish = incoming.stream().filter(edge -> !existing.contains(edge) || missing.contains(edge)).toList();
            return new PlannedRegionResult(publish, tasks);
        }
    }

    record TerrainPlannedRegionResult(PlannedRegionResult region,
            RoadTerrainPlanningPort.Result terrain) {}

    /** 各轮累计计时。地形总耗时包含结构快照准备、排队、核心求解及缓存交付。 */
    private static final class AsyncPlanningTiming {
        final long startedAt = System.nanoTime();
        volatile int structureCount;
        volatile int connectionCount;
        volatile long topologyNanos;
        volatile long snapshotNanos;
        volatile long terrainNanos;
        volatile long terrainQueueNanos;
        volatile long terrainSnapshotPrepNanos;
        volatile long terrainCoreNanos;
        volatile long terrainTailNanos;
        volatile long publishNanos;
    }

    /** 本轮连接、有效路径键及实际走线包围盒，供下一步判断缺稿和越界。 */
    record AdaptiveRound(int margin,
                         List<StructureConnection> incoming,
                         Set<PlannedPathKey> pathKeys,
                         Map<PlannedPathKey, AdaptiveCandidateBounds.PathBounds> pathBounds,
                         boolean complete) {
        static AdaptiveRound of(List<StructureConnection> incoming,
                Map<StructureConnection, List<BlockPos>> paths, int margin) {
            List<StructureConnection> connectionList = List.copyOf(incoming);
            if (paths.isEmpty() || connectionList.isEmpty()) {
                return new AdaptiveRound(margin, connectionList, Set.of(), Map.of(), connectionList.isEmpty());
            }
            Set<PlannedPathKey> keys = new HashSet<>();
            Map<PlannedPathKey, AdaptiveCandidateBounds.PathBounds> bounds = new LinkedHashMap<>();
            for (Map.Entry<StructureConnection, List<BlockPos>> entry : paths.entrySet()) {
                StructureConnection connection = entry.getKey();
                List<BlockPos> path = entry.getValue();
                PlannedPathKey key = PlannedPathKey.of(connection);
                keys.add(key);
                int[] xs = new int[path.size()];
                int[] zs = new int[path.size()];
                for (int i = 0; i < path.size(); i++) {
                    BlockPos pos = path.get(i);
                    xs[i] = pos.getX();
                    zs[i] = pos.getZ();
                }
                bounds.put(key, AdaptiveCandidateBounds.PathBounds.of(xs, zs));
            }
            boolean complete = true;
            for (StructureConnection connection : connectionList) {
                if (!keys.contains(PlannedPathKey.of(connection))) {
                    complete = false;
                    break;
                }
            }
            return new AdaptiveRound(margin, connectionList, keys, bounds, complete);
        }
    }

    /** 按连接键保留已见拓扑和缺稿状态，决定重试集合、扩域以及最终交付。 */
    static final class AdaptivePlanState {
        final int capMargin;
        final Map<PlannedPathKey, StructureConnection> planned = new LinkedHashMap<>();
        final Set<PlannedPathKey> unrouted = new LinkedHashSet<>();
        int margin;
        int rounds = 1;
        int expandedRounds;
        int roadsExpanded;
        int structures;

        /** 初始余量服从配置上限，最低保留既有外围范围，核心覆盖由矩形构造保证。 */
        AdaptivePlanState(int configuredCapMargin, int initialMargin) {
            this.capMargin = Math.max(AdaptiveCandidateBounds.MARGIN_FLOOR, configuredCapMargin);
            // 初始余量和后续扩域使用同一配置上限。
            this.margin = Math.max(AdaptiveCandidateBounds.MARGIN_FLOOR,
                    Math.min(initialMargin, capMargin));
        }

        int margin() {
            return margin;
        }

        int capMargin() {
            return capMargin;
        }

        int rounds() {
            return rounds;
        }

        int expandedRounds() {
            return expandedRounds;
        }

        int roadsExpanded() {
            return roadsExpanded;
        }

        int structures() {
            return structures;
        }

        /** 挑出下一轮仍需路径的连接，顺序沿用本轮拓扑。 */
        List<StructureConnection> connectionsNeedingPaths(List<StructureConnection> incoming) {
            return incoming.stream().filter(connection -> {
                var key = PlannedPathKey.of(connection);
                return !planned.containsKey(key) || unrouted.contains(key);
            }).toList();
        }

        List<StructureConnection> plannedConnections() {
            return List.copyOf(planned.values());
        }

        /** 按最终发布次序去重。旧档已缓存的待建边也能接上新路，重叠的手绘边仍保留自己的高度。 */
        List<StructureConnection> pendingTopology(ServerLevel level, List<StructureConnection> existing,
                                                  List<StructureConnection> incoming) {
            var candidates = new ArrayList<>(planned.values());
            candidates.addAll(incoming);
            var pending = new ArrayList<StructureConnection>();
            for (var edge : existing) if (edge.status() == ConnectionStatus.PLANNED) pending.add(edge);
            pending.addAll(ConnectionTopologyReconciler.reconcile(level, existing, candidates).added());
            return pending;
        }

        boolean canExpand() {
            return margin < capMargin;
        }

        void expand() {
            margin = AdaptiveCandidateBounds.nextMargin(margin, capMargin);
            expandedRounds++;
            rounds++;
        }

        void observeStructures(int count) {
            structures = Math.max(structures, count);
        }

        void absorb(AdaptiveRound round) {
            for (StructureConnection connection : round.incoming()) {
                PlannedPathKey key = PlannedPathKey.of(connection);
                planned.putIfAbsent(key, connection);
                if (round.pathKeys().contains(key)) unrouted.remove(key);
                else unrouted.add(key);
            }
        }

        void rewind(PlannedPathKey key) {
            planned.remove(key);
            unrouted.remove(key);
        }

        boolean complete() {
            return unrouted.isEmpty();
        }
    }
}
