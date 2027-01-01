/* 文件职责：路线精化 —— 初始路线与局部窗口的异步精化、预取。 */
package net.shiroha233.roadweaver.planning;

import net.shiroha233.roadweaver.runtime.ConnectionRecoveryBudget;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.shorts.ShortArrayList;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.config.sub.TerrainSamplingMode;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.PlannedRoute;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.pathfinding.terrain.region.AccurateTerrainRegionSampler;
import net.shiroha233.roadweaver.pathlogic.structures.SnapshotOrchestrator;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import net.shiroha233.roadweaver.planning.RoadPlanningService.LocalRouteSlice;
import net.shiroha233.roadweaver.planning.RoadPlanningService.LocalSamplingWindow;
import net.shiroha233.roadweaver.planning.path.PlannedPathCache;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.planning.terrain.DeferredRouteBatch;
import net.shiroha233.roadweaver.planning.terrain.RoadTerrainPlanningPort;
import net.shiroha233.roadweaver.planning.terrain.TerrainSamplingSessions;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.util.ComputeService;
import net.shiroha233.roadweaver.util.TaskFailures;
import net.shiroha233.roadweaver.util.TaskFutures;

/** 精修已规划路线并收集可交付结果，失败范围与取消由入口契约区分。 */
public final class RouteRefinementOps {
    /** 读取当前连接恢复预算，供规划子包复用同一截止时间。 */
    public static long remainingRecoveryNanos() {
        return ConnectionRecoveryBudget.remainingNanos();
    }

    /** 判断当前连接恢复预算是否仍可继续执行。 */
    public static boolean hasRecoveryTime() {
        return ConnectionRecoveryBudget.hasTime();
    }

    /** 同一批次内，粗档所有切片均无路时保留最后一份有效底稿，供逐格拼接取用。 */
    public static final class UnitRetryDrafts {
        record Draft(List<BlockPos> path, List<LocalSamplingWindow> pending) {}

        private final Map<PlannedPathKey, Draft> drafts = new ConcurrentHashMap<>();
        private final ConnectionRecoveryBudget.Ledger recoveryBudgets;

        public UnitRetryDrafts() { this(new ConnectionRecoveryBudget.Ledger()); }

        public UnitRetryDrafts(ConnectionRecoveryBudget.Ledger recoveryBudgets) {
            this.recoveryBudgets = recoveryBudgets;
        }

        boolean retain(PlannedPathKey key, List<BlockPos> path, int step, ProfileConflict conflict,
                       List<LocalSamplingWindow> pending) {
            if (step <= 1 || pending.isEmpty()) return false;
            if (!pending.getFirst().protectedGap() && (conflict == null || !conflict.allowsUnitRepair())) {
                return false;
            }
            drafts.put(key, new Draft(PlannedRoute.freeze(path), List.copyOf(pending)));
            return true;
        }

        public boolean contains(PlannedPathKey key) {
            return drafts.containsKey(key);
        }

        Draft take(PlannedPathKey key) {
            return drafts.remove(key);
        }
    }

    /** 只有实际搜完所有切片才有这个结果，缺少出入口、采样失败和任务异常不重试。 */
    private static final class NoSplicePath extends IllegalStateException {
        final ProfileConflict conflict;
        final LocalSamplingWindow window;

        NoSplicePath(ProfileConflict conflict, LocalSamplingWindow window, String message) {
            super(message);
            this.conflict = conflict;
            this.window = window;
        }
    }

    /** 新候补边需要和常规规划一样先认出村庄边界，进度仍留在道路补边。 */
    public static CompletableFuture<Void> prepareConnectivityCandidates(ServerLevel level, List<StructureConnection> candidates) {
        if (level == null || candidates == null || !ConfigService.routeSettings().structureAvoidanceEnabled()) {
            return CompletableFuture.completedFuture(null);
        }
        // 建筑快照按端点对独立准备。全部命中时省去一次服务端调度和结构存档读取。
        var missing = candidates.stream().filter(edge -> !StructureAvoidanceService.hasPlanningSnapshot(level, edge)).toList();
        return SnapshotOrchestrator.preparePlanningSnapshotsAsync(level, missing, null, false);
    }

    /** 逐路直搜跳过粗稿查询。粗采缺稿时只补相互影响的走廊，整区精采沿用完整范围。 */
    public static CompletableFuture<Void> prepareDeferredRoutes(ServerLevel level, List<StructureConnection> tasks,
                                                                BooleanSupplier draftsReady) {
        var settings = ConfigService.captureRouteSettings();
        if (!usesBatchTerrain(settings) || draftsReady.getAsBoolean()) return prepareConnectivityCandidates(level, tasks);
        long epoch = ThreadPoolManager.currentEpoch();
        return TaskFutures.compose(prepareConnectivityCandidates(level, tasks), ignored -> {
            ThreadPoolManager.requireCurrentEpoch(epoch);
            try (var scope = ConfigService.useRouteSettings(settings)) {
                return refineInitialBatchAsync(level, ConflictWindowOps.initialSamplingBounds(level, tasks), tasks,
                        settings.pathfindingCost().effectivePathGridStep(), RoadTerrainPlanningPort.InitialSolvePass.CAPTURE);
            }
        });
    }

    private static boolean usesBatchTerrain(ModConfig settings) {
        var mode = settings.planning().terrainSamplingMode();
        return mode != null && mode != TerrainSamplingMode.LEGACY_DIRECT;
    }

    public static CompletableFuture<Void> refineInitialRoutesAsync(
            ServerLevel level,
            List<StructureConnection> connections,
            int step) {
        return refineInitialRoutesAsync(level, connections, step, step, Map.of());
    }
    public static CompletableFuture<Void> refineInitialRoutesAsync(ServerLevel level,
            List<StructureConnection> connections, int sourceStep, int step,
            Map<PlannedPathKey, ProfileConflict> profileFailures) {
        return refineInitialRoutesAsync(level, connections, sourceStep, step, profileFailures, null);
    }

    public static CompletableFuture<Void> refineInitialRoutesAsync(ServerLevel level,
            List<StructureConnection> connections, int sourceStep, int step,
            Map<PlannedPathKey, ProfileConflict> profileFailures, UnitRetryDrafts drafts) {
        if (level == null || connections == null || connections.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        ModConfig config = ConfigService.captureRouteSettings();
        try (var scope = ConfigService.useRouteSettings(config)) {
            return scheduleRouteWindows(level, connections, sourceStep, step, profileFailures, config, drafts);
        }
    }

    private static CompletableFuture<Void> scheduleRouteWindows(ServerLevel level,
            List<StructureConnection> connections, int sourceStep, int step,
            Map<PlannedPathKey, ProfileConflict> profileFailures, ModConfig config, UnitRetryDrafts drafts) {
        // 圆窗半径独立于网格间距；精度改变只增加或减少窗内采点，不扩大精采范围。
        int padding = config.planning().localConflictRadiusBlocks();
        var mode = TerrainSamplingSessions.forLevel(level).effectiveMode();
        var repairConfig = config.pathfindingCost().withPathGridStep(step);
        var sourceConfig = sourceStep == step ? repairConfig : config.pathfindingCost().withPathGridStep(sourceStep);
        var recoveryBudgets = drafts == null ? new ConnectionRecoveryBudget.Ledger()
                : drafts.recoveryBudgets;
        List<CompletableFuture<?>> refinements = new ArrayList<>();
        Map<StructureConnection, List<BlockPos>> originalPaths = new LinkedHashMap<>();
        Map<StructureConnection, List<LocalSamplingWindow>> windowsByConnection = new LinkedHashMap<>();
        for (StructureConnection connection : connections) {
            if (connection == null) continue;
            var key = PlannedPathKey.of(connection);
            if (!recoveryBudgets.hasLocalWindowTime(connection)) {
                RoadPlanningService.LOGGER.info("【拼接预算已耗尽，保留现有路线交回定稿】 [ROAD-CONNECTION-BUDGET] phase=local_windows connection={}->{} action=skip_search",
                        connection.from(), connection.to());
                continue;
            }
            var retained = step == 1 && drafts != null ? drafts.take(key) : null;
            List<BlockPos> originalPath = retained != null ? retained.path() : repairSourcePath(sourceConfig, repairConfig,
                    fingerprintConfig -> PlannedPathCache.find(level, connection, mode, fingerprintConfig));
            if (originalPath.size() < 3) {
                RoadPlanningService.consumeProtectedGapHints(level, connection);
                RoadPlanningService.LOGGER.warn("【缺少持久化路径，跳过局部路线精修】 " + "RoadWeaver local route refinement skipped: missing persisted route path "
                                + "connection={}->{}", connection.from(), connection.to());
                continue;
            }
            var failure = profileFailures.get(key);
            // 提示只消费一次。逐格重试从失败窗接续，保留先前窗口已经拼好的路段。
            List<LocalSamplingWindow> localWindows = retained != null ? retained.pending()
                    : ConflictWindowOps.conflictSamplingWindows(level, connection, padding,
                            originalPath, failure == null ? null : failure.repairCenter());
            if (localWindows.isEmpty()) {
                RoadPlanningService.LOGGER.warn("【没有识别出局部冲突，保留粗稿交回定稿复核】 " + "RoadWeaver local route refinement skipped broad endpoint scan: "
                                + "no local conflict was identified action=retain_draft connection={}->{}",
                        connection.from(), connection.to());
                // 未定位冲突不能证明粗稿无效，后续生成仍按正式施工约束复核。
                continue;
            }
            originalPaths.put(connection, PlannedRoute.freeze(originalPath));
            windowsByConnection.put(connection, localWindows);
        }

        // 先汇总并去重全部冲突点，统一加速精采，再让不同路线基于共享样本独立拼接局部路径。

        long epoch = ThreadPoolManager.currentEpoch();
        var sharedConflictPrefetch = prefetchConflictWindowsAsync(level, windowsByConnection, step)
                .handle((ignored, failure) -> {
                    ThreadPoolManager.requireCurrentEpoch(epoch);
                    if (failure == null) return true;
                    TaskFailures.rethrowIfCancelledOrFatal(failure);
                    if (TaskFailures.unwrap(failure) instanceof java.util.concurrent.RejectedExecutionException rejected)
                        throw rejected;
                    RoadPlanningService.LOGGER.warn("【共享精采未完成，按冲突窗口补采缺列】 routes={} step={}",
                            windowsByConnection.size(), step, failure);
                    return false;
                });
        RoadPlanningService.LOGGER.info("【局部冲突窗口预取任务已提交】 " + "RoadWeaver local conflict prefetch scheduled: routes={} windows={} step={} radius={} ",
                windowsByConnection.size(),
                windowsByConnection.values().stream().mapToInt(List::size).sum(),
                Math.max(1, step), padding);

        for (Map.Entry<StructureConnection, List<LocalSamplingWindow>> entry : windowsByConnection.entrySet()) {
            StructureConnection connection = entry.getKey();
            var key = PlannedPathKey.of(connection);
            var profileFailure = profileFailures.get(key);
            List<LocalSamplingWindow> localWindows = entry.getValue();
            java.util.concurrent.atomic.AtomicReference<List<BlockPos>> currentPath =
                    new java.util.concurrent.atomic.AtomicReference<>(originalPaths.get(connection));
            CompletableFuture<Boolean> routeRefinement = sharedConflictPrefetch;
            for (int windowIndex = 0; windowIndex < localWindows.size(); windowIndex++) {
                LocalSamplingWindow localWindow = localWindows.get(windowIndex);
                int[] localBounds = localWindow.bounds();
                RoadPlanningService.LOGGER.info("【当前局部精修窗口与采样精度】 " + "RoadWeaver local route refinement window: step={} padding={} index={}/{} "
                                + "bounds=[{},{} -> {},{}] connection={}->{}",
                        step, padding, windowIndex + 1, localWindows.size(),
                        localBounds[0], localBounds[1], localBounds[2], localBounds[3],
                        connection.from(), connection.to());
                // 同一路线的多个窗口顺序处理，避免同键路径缓存并发改写，不同路线仍可并行。

                boolean profileWindow = profileFailure != null && profileFailure.repairCenter() != null
                        && RoadPlanningService.horizontalDistanceSquared(profileFailure.repairCenter(), localWindow.center())
                        <= (long) localWindow.radius() * localWindow.radius();
                // 共享预取失败时，每窗最多补采一次。采样器沿用已命中的列，缺列仅影响本路。
                routeRefinement = routeRefinement.thenCompose(prefetched -> {
                    // 前窗已用完拼接时间时，沿用最后一份有效稿，后窗也不再补采。
                    if (!recoveryBudgets.hasLocalWindowTime(connection)) return CompletableFuture.completedFuture(prefetched);
                    return readyForWindow(prefetched, level, connection, localWindow, step, config, epoch)
                        .thenCompose(ignored -> {
                            ThreadPoolManager.requireCurrentEpoch(epoch);
                            try (var scope = ConfigService.useRouteSettings(config)) {
                                return refineLocalRouteWindowAsync(level, connection, currentPath, localWindow, step,
                                        profileWindow ? profileFailure : null, config, recoveryBudgets);
                            }
                        }).thenApply(ignored -> prefetched);
                });
            }
            // 普通局部精采失败只淘汰该路候选，取消和致命错误继续向上结束相应生命周期。

            refinements.add(routeRefinement.exceptionally(failure -> {
                TaskFailures.rethrowIfCancelledOrFatal(failure);
                if (TaskFailures.unwrap(failure) instanceof java.util.concurrent.RejectedExecutionException rejected)
                    throw rejected;
                if (drafts != null && TaskFailures.unwrap(failure) instanceof NoSplicePath miss
                        && drafts.retain(key, currentPath.get(), step, miss.conflict,
                                localWindows.subList(localWindows.indexOf(miss.window), localWindows.size()))) {
                    RoadPlanningService.LOGGER.info("【局部拼接无路，保留底稿逐格重试】 step={} connection={}->{}",
                            step, connection.from(), connection.to());
                    return null;
                }
                PlannedPathCache.discard(level, key);
                RoadPlanningService.LOGGER.warn("【精确局部修复失败，拒绝扩大范围并交候补处理】 " + "RoadWeaver local exact repair failed; refusing broad fallback "
                                + "and leaving route for candidate handling connection={}->{}",
                        connection.from(), connection.to(), failure);
                return null;
            }));
        }
        return CompletableFuture.allOf(refinements.toArray(CompletableFuture[]::new));
    }

    private static CompletableFuture<Void> readyForWindow(boolean prefetched, ServerLevel level,
            StructureConnection connection, LocalSamplingWindow window, int step, ModConfig config, long epoch) {
        if (prefetched) return CompletableFuture.completedFuture(null);
        ThreadPoolManager.requireCurrentEpoch(epoch);
        try (var scope = ConfigService.useRouteSettings(config)) {
            return prefetchConflictWindowsAsync(level, Map.of(connection, List.of(window)), step);
        }
    }

    /** 优先沿用已拼接的路线；原档位只用于取底稿，不能充作精修后的产物。 */
    static List<BlockPos> repairSourcePath(PathfindingCostConfig source, PathfindingCostConfig repair,
            java.util.function.Function<PathfindingCostConfig, Optional<List<BlockPos>>> lookup) {
        var rebound = lookup.apply(repair);
        if (source.effectivePathGridStep() == repair.effectivePathGridStep()) {
            return rebound.orElseGet(List::of);
        }
        return rebound.or(() -> lookup.apply(source)).orElseGet(List::of);
    }
    public static CompletableFuture<Void> refineLocalRouteWindowAsync(ServerLevel level, StructureConnection connection,
            java.util.concurrent.atomic.AtomicReference<List<BlockPos>> currentPath, LocalSamplingWindow window, int step) {
        return refineLocalRouteWindowAsync(level, connection, currentPath, window, step, null,
                ConfigService.captureRouteSettings(), new ConnectionRecoveryBudget.Ledger());
    }

    /** 普通锁高按中心线接坡。端点坡窗仍受限时，逐格重搜额外核对宽路两侧的支承。 */
    static PathfindingCostConfig localSearchConfig(PathfindingCostConfig base, int step,
            ProfileConflict failure, StructureConnection connection) {
        if (step != 1 || failure == null || !failure.prefersPinnedGrade(connection.from(), connection.to())) {
            return base.withPathGridStep(step);
        }
        return base.forPinnedGradeRetry(failure.reason() == ProfileConflict.Reason.SLOPE_WINDOW
                ? PathfindingCostConfig.GradeGuide.FOOTPRINT : PathfindingCostConfig.GradeGuide.CENTER);
    }

    /** 回头弯可能多次经过同一圆窗，只重接包含缺口站的那一段。 */
    static List<LocalRouteSlice> slicesForWindow(List<BlockPos> path, LocalSamplingWindow window,
                                                 ProfileConflict failure) {
        var slices = RoadPlanningService.localRouteSlices(path, window.center(), window.radius(),
                failure != null || window.protectedGap());
        if (!window.protectedGap()) return slices;
        int station = path.indexOf(window.center());
        if (station < 0) return slices;
        return slices.stream().filter(slice -> slice.startIndex() <= station && station <= slice.endIndex()).toList();
    }

    private static CompletableFuture<Void> refineLocalRouteWindowAsync(
            ServerLevel level,
            StructureConnection connection,
            java.util.concurrent.atomic.AtomicReference<List<BlockPos>> currentPath,
            LocalSamplingWindow window,
            int step, ProfileConflict profileFailure, ModConfig config,
            ConnectionRecoveryBudget.Ledger recoveryBudgets) {
        List<BlockPos> originalPath = currentPath.get();
        List<LocalRouteSlice> slices = slicesForWindow(originalPath, window, profileFailure);
        if (slices.isEmpty()) {
            RoadPlanningService.LOGGER.warn("【冲突在当前半径内没有内部出入口，跳过局部拼接】 " + "RoadWeaver local route splice skipped: conflict has no interior entry/exit "
                            + "within radius={} connection={}->{}",
                    window.radius(), connection.from(), connection.to());
            PlannedPathCache.discard(level, PlannedPathKey.of(connection));
            return CompletableFuture.failedFuture(
                    new IllegalStateException("no local interior entry/exit"));
        }
        int[] bounds = window.bounds();
        int localStep = Math.max(1, step);
        var pathfinding = localSearchConfig(config.pathfindingCost(), localStep, profileFailure, connection);

        // 一次准备覆盖整个拼接窗口的结构证据，所有候选都按原道路读取这份快照。
        var prepared = SnapshotOrchestrator.preparePlanningSnapshotForSearchWindow(level, connection, window.center(), window.radius());
        return prepared.thenCompose(ignored -> submitLocalWork(config, () -> {
            try (var recovery = recoveryBudgets.openLocalWindow(connection)) {
                RoadTerrainPlanningPort.Bounds localBounds =
                        new RoadTerrainPlanningPort.Bounds(bounds[0], bounds[1], bounds[2], bounds[3]);
                int candidateIndex = 0;
                long lastPlanMillis = 0L;
                long totalPlanMillis = 0L;
                for (LocalRouteSlice slice : slices) {
                    if (!ConnectionRecoveryBudget.hasTime()) break;
                    candidateIndex++;
                    StructureConnection localConnection = new StructureConnection(
                            slice.start(), slice.end(), ConnectionStatus.PLANNED);
                    RoadTerrainPlanningPort.Request request = RoadTerrainPlanningPort.Request.localSplice(
                            level, localBounds, localConnection, pathfinding,
                            window.center(), window.radius(), connection);
                    RoadPlanningService.LOGGER.info("【正在尝试局部路径拼接】 " + "RoadWeaver local splice attempt: candidate={}/{} step={} radius={} center={} "
                                    + "slice={}..{} nodes={} connection={}->{}",
                            candidateIndex, slices.size(), localStep, window.radius(), window.center(),
                            slice.startIndex(), slice.endIndex(), slice.path().size(),
                            connection.from(), connection.to());
                    RoadTerrainPlanningPort.Result result;
                    long planStartedAt = System.nanoTime();
                    try {
                        result = RoadPlanningService.TERRAIN_PLANNING.plan(request);
                    } finally {
                        lastPlanMillis = (System.nanoTime() - planStartedAt) / 1_000_000L;
                        totalPlanMillis += lastPlanMillis;
                    }
                    List<BlockPos> localPath = result.paths().get(localConnection);
                    if (localPath == null || localPath.size() < 2) {
                        RoadPlanningService.LOGGER.info("【局部拼接未找到路径，拒绝该候选】 " + "RoadWeaver local splice rejected no_path candidate={}/{} step={} radius={} "
                                        + "bounds=[{},{} -> {},{}] slice={}..{} localEndpoints={}->{} planMs={} totalPlanMs={} connection={}->{}",
                                candidateIndex, slices.size(), localStep, window.radius(),
                                bounds[0], bounds[1], bounds[2], bounds[3],
                                slice.startIndex(), slice.endIndex(), slice.start(), slice.end(),
                                lastPlanMillis, totalPlanMillis, connection.from(), connection.to());
                        continue;
                    }
                    List<BlockPos> merged = RoadPlanningService.spliceRouteSlice(originalPath, slice.startIndex(),
                            slice.endIndex(), localPath);
                    // 局部精修路径按世界当前有效采样模式登记，圆窗精采返回的模式可能不同，生成重试的指纹必须与读取模式一致。

                    PlannedPathCache.register(level, RoadPlanningService.resultMode(level), pathfinding,
                            Map.of(connection, merged));
                    currentPath.set(merged);
                    RoadPlanningService.LOGGER.info("【局部路径拼接已接受】 " + "RoadWeaver local splice accepted: candidate={}/{} step={} radius={} "
                                    + "localNodes={} routeNodes={} -> {} planMs={} totalPlanMs={} connection={}->{}",
                            candidateIndex, slices.size(), localStep, window.radius(), localPath.size(),
                            originalPath.size(), merged.size(), lastPlanMillis, totalPlanMillis,
                            connection.from(), connection.to());
                    return;
                }
                // 超时仍保留前窗已拼好的路段，给原有正式重算入口继续定高。
                if (!ConnectionRecoveryBudget.hasTime()) return;
                throw new NoSplicePath(profileFailure, window, "local splice planner returned no usable candidate path"
                        + " center=" + window.center() + " radius=" + window.radius()
                        + " attempted=" + candidateIndex + "/" + slices.size() + " totalPlanMs=" + totalPlanMillis
                        + " bounds=" + java.util.Arrays.toString(bounds)
                        + " connection=" + connection.from() + "->" + connection.to());
            }
        })).thenCompose(planned -> {
            // 重新确认草稿仍在缓存中，取消或替换的旧草稿不再准备结构快照。
            List<BlockPos> merged;
            try (var scope = ConfigService.useRouteSettings(config)) {
                merged = PlannedPathCache.find(level, connection, RoadPlanningService.resultMode(level), pathfinding)
                        .orElse(List.of());
                return merged.isEmpty()
                        ? CompletableFuture.completedFuture(null)
                        : SnapshotOrchestrator.preparePlanningSnapshotsForPathsAsync(
                                level, Map.of(connection, merged), ThreadPoolManager.TaskRole.INITIAL);
            }
        });
    }

    /** 同一路的窗口依次排队，后续窗口仍沿用读取底稿时的配置。 */
    private static CompletableFuture<Void> submitLocalWork(ModConfig settings, Runnable splice) {
        return ComputeService.supplyAsync(ThreadPoolManager.TaskRole.INITIAL, () -> {
            try (var scope = ConfigService.useRouteSettings(settings)) {
                splice.run();
                return null;
            }
        });
    }

    public static CompletableFuture<Void> refineInitialBatchAsync(
            ServerLevel level,
            int[] samplingBounds,
            List<StructureConnection> connectionsToPlan,
            int step) {
        return refineInitialBatchAsync(level, samplingBounds, connectionsToPlan, step,
                RoadTerrainPlanningPort.InitialSolvePass.REPLAY);
    }

    /** 对应采样器 256×256 的认领瓦片。位图跨窗去重，16 位局部列号保留瓦片内首次遇到的顺序。 */
    private static final class PrefetchTile {
        static final int SIDE = 256;
        static final int CAPACITY = SIDE * SIDE;
        private final BitSet seen = new BitSet(CAPACITY);
        private final ShortArrayList columns = new ShortArrayList();

        void add(int x, int z) {
            int index = Math.floorMod(z, SIDE) * SIDE + Math.floorMod(x, SIDE);
            if (seen.get(index)) return;
            seen.set(index);
            columns.add((short) index);
        }

        void appendTo(long tileKey, List<BlockPos> positions) {
            int originX = ChunkPos.getX(tileKey) * SIDE;
            int originZ = ChunkPos.getZ(tileKey) * SIDE;
            for (int i = 0; i < columns.size(); i++) {
                int index = Short.toUnsignedInt(columns.getShort(i));
                positions.add(new BlockPos(originX + index % SIDE, 0, originZ + index / SIDE));
            }
        }
    }

    /** 只带不可变圆心和半径进工作线程，主线程无需先展开全部冲突列。 */
    private record ConflictMask(BlockPos center, int radius) {
        void collect(int step, Long2ObjectLinkedOpenHashMap<PrefetchTile> tiles) {
            int minX = PlanningBoundsOps.saturatingAdd(center.getX(), -radius);
            int maxX = PlanningBoundsOps.saturatingAdd(center.getX(), radius);
            int minZ = PlanningBoundsOps.saturatingAdd(center.getZ(), -radius);
            int maxZ = PlanningBoundsOps.saturatingAdd(center.getZ(), radius);
            var bounds = AccurateTerrainRegionSampler.alignedBounds(minX, minZ, maxX, maxZ, step);
            // 离网接点由实际切片按原坐标补采。
            AccurateTerrainRegionSampler.forEachMaskedColumn(bounds, center, radius, (x, z) -> {
                long key = net.shiroha233.roadweaver.pathfinding.sampling.SamplerStatics.tileKey(x, z);
                tiles.computeIfAbsent(key, ignored -> new PrefetchTile()).add(x, z);
            });
        }
    }

    public static CompletableFuture<Void> prefetchConflictWindowsAsync(
            ServerLevel level,
            Map<StructureConnection, List<LocalSamplingWindow>> windowsByConnection,
            int step) {
        if (level == null || windowsByConnection == null || windowsByConnection.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        int routes = windowsByConnection.size();
        var masks = new ArrayList<ConflictMask>();
        for (List<LocalSamplingWindow> windows : windowsByConnection.values()) {
            if (windows == null) continue;
            for (LocalSamplingWindow window : windows) {
                if (window == null || window.center() == null || window.radius() <= 0) continue;
                masks.add(new ConflictMask(window.center().immutable(), window.radius()));
            }
        }
        if (masks.isEmpty()) return CompletableFuture.completedFuture(null);
        TaskFailures.throwIfInterrupted();
        int localStep = Math.max(1, step);
        long epoch = ThreadPoolManager.currentEpoch();
        var config = ConfigService.captureRouteSettings();
        return submitLocalWork(config, () -> {
            var tiles = new Long2ObjectLinkedOpenHashMap<PrefetchTile>();
            for (var mask : masks) {
                ThreadPoolManager.requireCurrentEpoch(epoch);
                mask.collect(localStep, tiles);
            }
            ThreadPoolManager.requireCurrentEpoch(epoch);
            if (tiles.isEmpty()) return;
            long uniqueColumns = tiles.values().stream().mapToLong(tile -> tile.columns.size()).sum();
            AccurateHeightSampler sampler = AccurateHeightSampler.create(level);
            long started = System.nanoTime();
            sampleConflictTiles(sampler, tiles, uniqueColumns, epoch);
            RoadPlanningService.LOGGER.info("【统一局部冲突采样完成】 " + "RoadWeaver unified local conflict sampling complete: routes={} windows={} uniqueColumns={} step={} elapsedMs={} backend={} device={}",
                    routes, masks.size(), uniqueColumns, localStep, (System.nanoTime() - started) / 1_000_000L,
                    sampler.backendName(), sampler.deviceName());
        });
    }

    /** 一批最多容纳一整张满瓦片。相邻稀疏瓦片合批，同一瓦片只认领、计算和保存一次。 */
    private static void sampleConflictTiles(AccurateHeightSampler sampler,
            Long2ObjectLinkedOpenHashMap<PrefetchTile> tiles, long total, long epoch) {
        var positions = new ArrayList<BlockPos>((int) Math.min(total, PrefetchTile.CAPACITY));
        long completed = 0;
        while (!tiles.isEmpty()) {
            positions.clear();
            while (!tiles.isEmpty()) {
                long key = tiles.firstLongKey();
                var tile = tiles.get(key);
                if (positions.size() + tile.columns.size() > PrefetchTile.CAPACITY) break;
                tiles.removeFirst();
                tile.appendTo(key, positions);
            }
            ThreadPoolManager.requireCurrentEpoch(epoch);
            sampler.samplePositions(positions);
            ThreadPoolManager.requireCurrentEpoch(epoch);
            completed += positions.size();
            RoadPlanningService.LOGGER.debug(
                    "【统一局部冲突采样批次进度】 " + "RoadWeaver unified local conflict sampling progress: completed={} total={} batch={} backend={} device={}",
                    completed, total, positions.size(), sampler.backendName(), sampler.deviceName());
        }
    }

    /** 借道由多个接点组成，一个接点超时不能让其它接点失去终验机会。 */
    public static CompletableFuture<Void> refineInitialAttachmentBatchAsync(
            ServerLevel level, int[] samplingBounds, List<StructureConnection> connectionsToPlan, int step) {
        return refineInitialBatchAsync(level, samplingBounds, connectionsToPlan, step,
                RoadTerrainPlanningPort.InitialSolvePass.SUPPLEMENT);
    }
    private static CompletableFuture<Void> refineInitialBatchAsync(
            ServerLevel level, int[] samplingBounds, List<StructureConnection> connectionsToPlan,
            int step, RoadTerrainPlanningPort.InitialSolvePass pass) {
        if (level == null || !Level.OVERWORLD.equals(level.dimension())
                || connectionsToPlan == null || connectionsToPlan.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        ModConfig config = ConfigService.captureRouteSettings();
        if (!usesBatchTerrain(config)) {
            return CompletableFuture.completedFuture(null);
        }
        int[] bounds = PlanningBoundsOps.normalizedBounds(
                samplingBounds == null ? 0 : samplingBounds[0],
                samplingBounds == null ? 0 : samplingBounds[1],
                samplingBounds == null ? 0 : samplingBounds[2],
                samplingBounds == null ? 0 : samplingBounds[3]);
        PathfindingCostConfig pathfinding = config.pathfindingCost().withPathGridStep(step);
        long epoch = ThreadPoolManager.currentEpoch();
        List<StructureConnection> tasks = List.copyOf(connectionsToPlan);
        var planned = ComputeService.supplyAsync(ThreadPoolManager.TaskRole.INITIAL, () -> {
            ThreadPoolManager.requireCurrentEpoch(epoch);
            try (var scope = ConfigService.useRouteSettings(config)) {
                var request = DeferredRouteBatch.select(new RoadTerrainPlanningPort.Request(level,
                        new RoadTerrainPlanningPort.Bounds(bounds[0], bounds[1], bounds[2], bounds[3]),
                        tasks, pathfinding, null, 0, pass));
                var area = request.bounds();
                RoadPlanningService.LOGGER.info("【初始精修批次已调度】 RoadWeaver initial refinement batch scheduled: step={} bounds=[{},{} -> {},{}] "
                                + "samplingMask=false center=null radius=0 connections={} pass={} retained={}",
                        pathfinding.effectivePathGridStep(), area.minX(), area.minZ(), area.maxX(), area.maxZ(),
                        request.connections().size(), pass, tasks.size() - request.connections().size());
                var result = PlanningBoundsOps.planRoadTerrainWithPreparedSnapshots(request, config, epoch, null);
                if (result != null && !result.paths().isEmpty()) {
                    RoadPlanningService.LOGGER.info("【初始精修批次规划结束】 RoadWeaver initial refinement batch planned: step={} requested={} resolvedPaths={}",
                            pathfinding.effectivePathGridStep(), request.connections().size(), result.paths().size());
                }
                return pass == RoadTerrainPlanningPort.InitialSolvePass.CAPTURE
                        ? DeferredRouteBatch.includeRetainedForSnapshots(level, result) : result;
            }
        });
        return TaskFutures.compose(planned, result -> {
            ThreadPoolManager.requireCurrentEpoch(epoch);
            try (var scope = ConfigService.useRouteSettings(config)) {
                return result == null || result.paths().isEmpty()
                        ? CompletableFuture.completedFuture(null)
                        : RoadPlanningService.prepareLocalSnapshotsAndPaths(level, result, null, 0);
            }
        });
    }
}
