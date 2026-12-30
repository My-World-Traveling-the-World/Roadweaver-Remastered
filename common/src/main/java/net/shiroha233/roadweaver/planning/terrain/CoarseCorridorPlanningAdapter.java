/* 文件职责：使用粗地形高度场规划道路，避免在线阶段重复构造原版 NoiseChunk。 */
package net.shiroha233.roadweaver.planning.terrain;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.config.sub.TerrainSamplingMode;
import net.shiroha233.roadweaver.core.model.PlannedRoute;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.generation.InitialGenManager;
import net.shiroha233.roadweaver.runtime.progress.InitialGenerationCoarseSamplingProgress;
import net.shiroha233.roadweaver.runtime.progress.SamplingTelemetry;
import net.shiroha233.roadweaver.runtime.progress.InitialGenerationStage;
import net.shiroha233.roadweaver.runtime.ConnectionRecoveryBudget;
import net.shiroha233.roadweaver.pathfinding.sampling.FastHeightSampler;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.impl.CorridorAttract;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseRegionBounds;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainRegion;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainRegionSampler;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainTileCache;
import net.shiroha233.roadweaver.planning.RouteProfileTendency;
import net.shiroha233.roadweaver.planning.path.PlannedPathCache;
import net.shiroha233.roadweaver.solverbridge.InitialBandSolveReuse;
import net.shiroha233.roadweaver.util.TaskFailures;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 粗地形道路规划器。
 *
 * <p>粗高度场与原版 preliminary surface 使用相同的噪声语义。路径的最终切填高度由
 * RoadChunkPlan 在区块生成前编译，不在规划线程重新执行一次完整区块噪声生成。</p>
 */
final class CoarseCorridorPlanningAdapter implements RoadTerrainPlanningPort {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final boolean DRAFT_TIMINGS = Boolean.getBoolean("roadweaver.draftTimings");
    static final int FIRST_RADIUS = 256;
    static final int RETRY_RADIUS = 640;
    private static final int MAX_FRONTIER_TILES = 6;

    /** 冷采只依赖端点、边界和精度。视图交给同一份请求，保护快照就绪后才会进入 plan。 */
    CoarseTerrainRegion prepareInitial(Request request, BooleanSupplier snapshotsReady) {
        long started = System.nanoTime();
        var corridors = request.connections().stream().distinct().map(CoarseCorridorPlanningAdapter::corridor).toList();
        var sampled = CoarseTerrainRegionSampler.sampleRoadDisks(request.level(), window(request),
                InitialGenerationCoarseSamplingProgress.alongsideStructures(snapshotsReady), corridors, FIRST_RADIUS);
        LOGGER.info("【开局粗采样预取】 connections={} elapsedMs={} snapshotsReady={}",
                corridors.size(), elapsedMillis(started), snapshotsReady.getAsBoolean());
        return sampled;
    }

    @Override
    public Result plan(Request request) {
        return plan(request, null);
    }

    Result plan(Request request, CoarseTerrainRegion prepared) {
        if (request.connections().isEmpty()) {
            return Result.empty(TerrainSamplingMode.COARSE_CORRIDOR);
        }
        var connections = request.connections().stream().distinct().toList();
        var cancelled = CoarsePathTasks.captureCancellation();

        // 取消后工作线程仍可能读取共享地形和缓存，由最后退出的任务释放引用。
        var cache = new TerrainSamplingCache();
        long startedAt = System.nanoTime();
        var corridors = connections.stream().map(CoarseCorridorPlanningAdapter::corridor).toList();
        if (prepared != null) SamplingTelemetry.enterStage(InitialGenerationStage.COARSE_SAMPLING, "sampling_coarse_tiles");
        var sampled = prepared != null ? prepared : CoarseTerrainRegionSampler.sampleRoadDisks(request.level(),
                window(request), InitialGenerationCoarseSamplingProgress.INSTANCE, corridors, FIRST_RADIUS);
        var coarseConfig = initialSearchConfig(request.pathfinding());
        long samplingMillis = elapsedMillis(startedAt);
        checkActive(cancelled);
        SamplingTelemetry.enterStage(InitialGenerationStage.COARSE_PATHING, "computing_coarse_paths");
        long progressPlan = SamplingTelemetry.setCoarsePathPlan(connections.size(), "computing_coarse_paths");
        SamplingTelemetry.setCurrentSamplingStep(sampled.bounds().step());

        boolean replay = request.initialSolvePass() == InitialSolvePass.REPLAY;
        var session = TerrainSamplingSessions.forLevel(request.level());
        var startup = session.initialBand(request.initialSolvePass());
        // 批次共用地形与配置身份，避免每条连接重扫瓦片和序列化配置。
        String replayInputs = startup == null ? null : replayInputs(request.pathfinding()) + ":" + sampled.verticalSampleStep();
        var captured = startup == null ? null : startup.capturedTerrain(connections, replayInputs);
        var terrain = captured == null ? sampled
                : CoarseTerrainTileCache.restoreCoveringView(sampled, captured, corridors, FIRST_RADIUS);
        var terrainIdentity = startup == null ? null : terrain.solveTerrain();
        if (terrain != sampled) {
            LOGGER.info("【开局拆批地形复用】 routes={} capturedTiles={}", connections.size(), captured.tileRevisions().size());
        }
        long pathfindingStartedAt = System.nanoTime();
        var planning = ConfigService.routeSettings().planning();
        var progress = new FirstPassProgress(connections, request.initialSolvePass(), cancelled);
        var pathFutures = new LinkedHashMap<StructureConnection, Future<RouteProfileTendency.Draft<RawPathSearch.Draft>>>();
        CoarsePathTasks.Batch<StructureConnection, RouteProfileTendency.Draft<RawPathSearch.Draft>> batch;
        try {
            for (StructureConnection connection : connections) {
                var checkpoint = progress.checkpoints.get(connection);
                var route = new RouteSearch(request, cache, connection, checkpoint);
                Supplier<List<BlockPos>> search = () -> RawPathSearch.find(
                        request.level(), connection, coarseConfig, cache, terrain, 0, null, checkpoint);
                Supplier<List<BlockPos>> draftSearch = startup == null ? search
                        : () -> startup.inPass(replay, terrain, terrainIdentity, replayInputs, checkpoint.trace, search);
                pathFutures.put(connection, CoarsePathTasks.DEFAULT.submit(() -> {
                    SamplingTelemetry.coarsePathWorkerStarted(progressPlan);
                    try {
                        var candidate = RouteProfileTendency.evaluate(connection, () -> route.solve(terrain, draftSearch));
                        progress.settle(connection);
                        return candidate;
                    } finally {
                        SamplingTelemetry.coarsePathWorkerFinished(progressPlan);
                    }
                }));
            }
            batch = CoarsePathTasks.collectInitialPass(pathFutures, planning.coarsePathWaitTimeoutMs(), request.initialSolvePass(),
                    planning.pathfindingParallelWait(), progress::timeout);
        } catch (RuntimeException failure) {
            CoarsePathTasks.cancelAll(pathFutures);
            throw failure;
        } finally {
            progress.finish();
        }
        checkActive(cancelled);
        if (replay || request.initialSolvePass() == InitialSolvePass.CAPTURE) {
            progress.logReuse(request.initialSolvePass(), startup, batch, elapsedMillis(pathfindingStartedAt));
        }
        var selected = new SelectedDrafts(batch, progress.checkpoints);
        var deferred = session.deferred();
        if (request.initialSolvePass() == InitialSolvePass.CAPTURE && deferred != null) deferred.checkContact(selected.paths);
        selected.negotiate(request, connections, cache, terrain);
        checkActive(cancelled);
        // 超时草稿供后续精修使用，不能参与本轮共桥协商。
        restoreTimedOutDrafts(selected.paths, selected.tendencies, batch.timedOut(), progress.timedOutDrafts,
                request.initialSolvePass(), replay ? connection -> PlannedPathCache.find(
                        request.level(), connection, TerrainSamplingMode.COARSE_CORRIDOR, request.pathfinding()) : null);
        LOGGER.info("【粗规划采样与寻路阶段耗时】 " + "RoadWeaver coarse planning timing: dimension={} step={} samples={} connections={} resolvedPaths={} samplingMs={} pathfindingMs={} totalMs={} tilesPrepared={}",
                request.level().dimension().location(), terrain.step(), terrain.bounds().sampleCount(),
                connections.size(), selected.paths.size(), samplingMillis, elapsedMillis(pathfindingStartedAt),
                elapsedMillis(startedAt), prepared != null);
        // 粗稿和倾向同时交给精采。停服或换世界后，已经结束的候选也不能回写。
        checkActive(cancelled);
        if (request.initialSolvePass() == InitialSolvePass.CAPTURE) {
            batch.failed().forEach(session::requireReview);
            batch.timedOut().forEach(session::requireReview);
            batch.finished().forEach((edge, candidate) -> {
                if (candidate.result().needsWiderSearch() || !progress.checkpoints.get(edge).trace.completeDraft()) {
                    session.requireReview(edge);
                }
            });
            session.capture(request, terrainIdentity, replayInputs);
        }
        selected.tendencies.forEach(RouteProfileTendency::set);
        return new Result(TerrainSamplingMode.COARSE_CORRIDOR, selected.paths);
    }

    private static PathfindingCostConfig initialSearchConfig(PathfindingCostConfig cost) {
        var coarse = cost.forCoarseDetourDisk();
        // 首轮只选主走廊，原采样步长仍用于窄口失败后的细化。
        return coarse.withPathGridStep(Math.max(8, coarse.effectivePathGridStep()));
    }

    /** 搜索边距、临时锁坡和细网格重试不参与持久配置序列化，但会改变候选。 */
    static String replayInputs(PathfindingCostConfig cost) {
        return ConfigService.coarseReplayInputs(cost) + ":" + cost.coarseSearchPadding()
                + ":" + cost.gradeGuide() + ":" + cost.obstacleGridRetry();
    }

    private static CoarseRegionBounds window(Request request) {
        Bounds bounds = request.bounds();
        return CoarseTerrainRegionSampler.alignedBounds(request.level(),
                bounds.minX(), bounds.minZ(), bounds.maxX(), bounds.maxZ(), request.pathfinding().effectivePathGridStep());
    }

    static boolean unchanged(Request request, CoarseTerrainRegion.SolveTerrain terrain, String inputs) {
        var level = request.level();
        return terrain.seaLevel() == level.getSeaLevel()
                && inputs.equals(replayInputs(request.pathfinding()) + ":" + FastHeightSampler.verticalSampleStep(level))
                && CoarseTerrainTileCache.matchesRoadDisks(terrain, window(request),
                        request.connections().stream().map(CoarseCorridorPlanningAdapter::corridor).toList(), FIRST_RADIUS);
    }

    /** 工作线程和超时回调可能同时结算同一条路。只有最先移除待办的一方可推进进度。 */
    private static final class FirstPassProgress {
        private final Set<StructureConnection> pending;
        private final BooleanSupplier cancelled;
        private final Map<StructureConnection, DraftCheckpoint> checkpoints = new LinkedHashMap<>();
        private final Map<StructureConnection, RouteProfileTendency.Draft<RawPathSearch.Draft>> timedOutDrafts =
                new LinkedHashMap<>();

        FirstPassProgress(List<StructureConnection> connections, InitialSolvePass pass, BooleanSupplier cancelled) {
            this.pending = new HashSet<>(connections);
            this.cancelled = cancelled;
            if (pass != InitialSolvePass.NONE) {
                for (var connection : connections) checkpoints.put(connection, new DraftCheckpoint());
            }
        }

        void timeout(StructureConnection connection) {
            var ready = checkpoints.get(connection).seal();
            if (ready != null) timedOutDrafts.put(connection, ready);
            settle(connection);
        }

        synchronized void settle(StructureConnection connection) {
            if (pending.remove(connection) && !cancelled.getAsBoolean()) SamplingTelemetry.recordCoarsePathDone();
        }

        synchronized void finish() {
            // 批次结束后，迟到的任务不能推进下一批的进度。
            pending.clear();
        }

        void logReuse(InitialSolvePass pass, InitialBandSolveReuse startup,
                      CoarsePathTasks.Batch<StructureConnection, ?> batch, long wallMillis) {
            var reasons = new EnumMap<InitialBandSolveReuse.Decision, Integer>(InitialBandSolveReuse.Decision.class);
            var replayMisses = new EnumMap<InitialBandSolveReuse.Decision, Integer>(InitialBandSolveReuse.Decision.class);
            int searches = startup == null ? -1 : 0, reusedLandings = 0, supplementedTiles = 0;
            long workerMillis = 0;
            // 只读已经正常返回的工作线程。其余任务单列统计，避免取到未完成的计数。
            for (var edge : batch.finished().keySet()) {
                var checkpoint = checkpoints.get(edge);
                var trace = checkpoint.trace;
                reasons.merge(trace.decision(), 1, Integer::sum);
                if (trace.replayMiss() != null) replayMisses.merge(trace.replayMiss(), 1, Integer::sum);
                searches += trace.searches();
                reusedLandings += trace.reusedLandings();
                workerMillis += checkpoint.firstMillis;
                supplementedTiles += checkpoint.supplementedTiles;
                // 大范围开局默认只写批次汇总，定位个别重搜时再输出逐路明细。
                if (!DRAFT_TIMINGS) continue;
                LOGGER.info("【开局单路粗稿交接】 pass={} from={} to={} decision={} firstSearches={} reusedLandings={} "
                                + "firstMs={} frontierTiles={} supplementedTiles={}", pass, edge.from(), edge.to(),
                        trace.decision(), startup == null ? -1 : trace.searches(), trace.reusedLandings(), checkpoint.firstMillis,
                        checkpoint.frontierTiles, checkpoint.supplementedTiles);
            }
            LOGGER.info("【开局粗寻路复用】 routes={} captured={} reusedDrafts={} reusedSolves={} recomputedSolves={} timedOut={} "
                            + "pass={} decisions={} failed={} firstSearches={} reusedLandings={} firstWorkerMs={} "
                            + "supplementedTiles={} wallMs={} reuseCache={} replayMisses={}", checkpoints.size(), startup != null,
                    startup == null ? 0 : startup.draftHits(), startup == null ? 0 : startup.hits(),
                    startup == null ? 0 : startup.misses(), batch.timedOut().size(), pass, reasons, batch.failed().size(),
                    searches, reusedLandings, workerMillis, supplementedTiles, wallMillis,
                    startup == null ? null : startup.cacheStats(), replayMisses);
        }
    }

    /** 协调线程按同一条连接保存路径、坡度缺口和桥隧倾向，工作线程只提交候选。 */
    private static final class SelectedDrafts {
        private final LinkedHashMap<StructureConnection, List<BlockPos>> paths = new LinkedHashMap<>();
        private final Map<StructureConnection, RawPathSearch.Draft> found = new LinkedHashMap<>();
        private final Map<StructureConnection, RouteProfileTendency.Tendency> tendencies = new LinkedHashMap<>();

        SelectedDrafts(CoarsePathTasks.Batch<StructureConnection, RouteProfileTendency.Draft<RawPathSearch.Draft>> batch,
                Map<StructureConnection, DraftCheckpoint> checkpoints) {
            batch.finished().forEach((connection, candidate) -> {
                var draft = candidate.result();
                if (draft.path() == null || draft.path().isEmpty()) return;
                found.put(connection, draft);
                paths.put(connection, draft.path());
                tendencies.put(connection, candidate.tendency());
            });
            restoreFailedDrafts(paths, found, tendencies, batch.failed(), checkpoints);
        }

        void negotiate(Request request, List<StructureConnection> connections, TerrainSamplingCache cache,
                CoarseTerrainRegion terrain) {
            var agreement = CrossingNegotiation.agree(connections, paths, terrain, request.pathfinding());
            if (agreement == null) return;
            if (request.initialSolvePass() == InitialSolvePass.CAPTURE && !agreement.isEmpty()) {
                // 吸引带可能改变沿途查过的水文列，独立首稿的证据不能替代这次重搜。
                var session = TerrainSamplingSessions.forLevel(request.level());
                agreement.byRoad().keySet().forEach(session::requireReview);
            }
            rerouteAttracted(request, cache, terrain, agreement, paths, found, tendencies);
            logPathReuse(CrossingNegotiation.stats(agreement, paths));
        }
    }

    /** 任务内只交接当前最好的有模式草稿，协调线程在该路超时后关闭写入。 */
    static final class DraftCheckpoint {
        final InitialBandSolveReuse.Trace trace = new InitialBandSolveReuse.Trace();
        private long firstMillis;
        private int frontierTiles;
        private int supplementedTiles;
        private PlannedRoute expansionBase;
        private RouteProfileTendency.Draft<RawPathSearch.Draft> best;
        private boolean sealed;

        /** 仅完整试过各方向、已有无建筑冲突的施工模式且无缺片时，扩廊才能按剩余额度收口。 */
        boolean beginExpansion(RawPathSearch.Draft first, int missingTiles) {
            expansionBase = missingTiles == 0 && trace.comparedClearLandings()
                    && first.path() instanceof PlannedRoute route && route.size() >= 2 && Double.isFinite(first.deficit())
                    ? route : null;
            return expansionBase != null;
        }

        boolean expansionExpired() {
            return expansionBase != null && !ConnectionRecoveryBudget.hasTime();
        }

        /** 扩廊只比完一部分入口就收口时，改善后的主稿仍携带首轮备选，供精修失败后换口。 */
        RawPathSearch.Draft retainFirstChoices(RawPathSearch.Draft wider) {
            return retainChoices(wider, expansionBase);
        }

        static RawPathSearch.Draft retainChoices(RawPathSearch.Draft wider, List<BlockPos> first) {
            if (!(first instanceof PlannedRoute base) || !(wider.path() instanceof PlannedRoute route)) return wider;
            var choices = new LinkedHashSet<>(PlannedRoute.alternativesOf(route));
            choices.add(base);
            choices.addAll(PlannedRoute.alternativesOf(base));
            choices.remove(route);
            return new RawPathSearch.Draft(route.withAlternatives(List.copyOf(choices)), wider.score());
        }

        void offer(RawPathSearch.Draft draft, RouteProfileTendency.Tendency tendency) {
            offer(draft, tendency, false);
        }

        synchronized void offer(RawPathSearch.Draft draft, RouteProfileTendency.Tendency tendency, boolean selected) {
            // 村口草稿已经是不可变 PlannedRoute。只递交整条草稿，避免并发复制时拆掉施工模式。
            if (sealed || Thread.currentThread().isInterrupted() || draft.path() == null
                    || expansionBase != null && draft.score().blocked()
                    || draft.path().size() < 2 || !Double.isFinite(draft.deficit())) return;
            if (best != null) {
                var previous = best.result();
                int comparison = draft.score().compare(previous.score());
                if (comparison > 0) return;
                // 保护、纵坡和涉水代价都相同时，只接受带着原稿的最终交接。
                if (comparison == 0) {
                    if (!selected) return;
                    if (!draft.path().equals(previous.path())
                            && !PlannedRoute.alternativesOf(draft.path()).contains(previous.path())) return;
                }
                if (draft.score().surveyedBank() && previous.score().blocked() == draft.score().blocked()
                        && draft.path() != previous.path()) {
                    draft = retainChoices(draft, previous.path());
                }
            }
            best = new RouteProfileTendency.Draft<>(draft, tendency);
        }

        synchronized RouteProfileTendency.Draft<RawPathSearch.Draft> seal() {
            sealed = true;
            return best;
        }
    }

    /** 仅协调线程交接超时结果，后续走廊补扫和精采仍须完成终验。 */
    static void restoreTimedOutDrafts(Map<StructureConnection, List<BlockPos>> paths,
            Map<StructureConnection, RouteProfileTendency.Tendency> tendencies, Set<StructureConnection> timedOut,
            Map<StructureConnection, RouteProfileTendency.Draft<RawPathSearch.Draft>> timedOutDrafts,
            InitialSolvePass pass, Function<StructureConnection, Optional<List<BlockPos>>> initialPath) {
        for (var connection : timedOut) {
            var checkpoint = timedOutDrafts.get(connection);
            if (checkpoint != null) {
                paths.put(connection, checkpoint.result().path());
                tendencies.put(connection, checkpoint.tendency());
                LOGGER.warn("【开局单路粗搜超时，交接已选粗稿供精修】 from={} to={} pass={} stations={} slopeDeficit={}",
                        connection.from(), connection.to(), pass,
                        checkpoint.result().path().size(), checkpoint.result().deficit());
                continue;
            }
            if (initialPath == null) {
                LOGGER.warn("【开局单路粗搜超时且暂无草稿，继续其余路线】 from={} to={} pass={}",
                        connection.from(), connection.to(), pass);
                continue;
            }
            var fallback = initialPath.apply(connection);
            fallback.ifPresent(path -> paths.put(connection, path));
            LOGGER.warn("【开局粗复核单路超时】 from={} to={} reusedInitialDraft={}",
                    connection.from(), connection.to(), fallback.isPresent());
        }
    }

    static void restoreFailedDrafts(Map<StructureConnection, List<BlockPos>> paths,
            Map<StructureConnection, RawPathSearch.Draft> drafts,
            Map<StructureConnection, RouteProfileTendency.Tendency> tendencies,
            Set<StructureConnection> failed, Map<StructureConnection, DraftCheckpoint> checkpoints) {
        for (var connection : failed) {
            var checkpoint = checkpoints.get(connection);
            var recovered = checkpoint == null ? null : checkpoint.seal();
            if (recovered == null) continue;
            var draft = recovered.result();
            paths.put(connection, draft.path());
            drafts.put(connection, draft);
            tendencies.put(connection, recovered.tendency());
            LOGGER.warn("【开局单路粗搜失败，交接已接纳草稿】 from={} to={} stations={} slopeDeficit={}",
                    connection.from(), connection.to(), draft.path().size(), draft.deficit());
        }
    }

    private static void checkActive(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) {
            throw new CancellationException("粗寻路批次已取消");
        }
    }

    private static long elapsedMillis(long startedAt) {
        return (System.nanoTime() - startedAt) / 1_000_000L;
    }

    private static CoarseTerrainRegionSampler.Corridor corridor(StructureConnection edge) {
        return new CoarseTerrainRegionSampler.Corridor(edge.from().getX(), edge.from().getZ(),
                edge.to().getX(), edge.to().getZ());
    }

    /** 每条连接独立保存首稿和重试所用的入口，临时地形在本次尝试结束后释放。 */
    private record RouteSearch(Request request, TerrainSamplingCache cache,
            StructureConnection edge, DraftCheckpoint checkpoint) {
        RawPathSearch.Draft solve(CoarseTerrainRegion terrain, Supplier<List<BlockPos>> search) {
            // 换村口、粗接坡和扩廊共用粗选余额，精修留给带实测高程与洞壳的正式路线。
            boolean startup = request.initialSolvePass() != InitialSolvePass.NONE
                    || InitialGenManager.isActive();
            try (var recovery = startup
                    ? TerrainSamplingSessions.forLevel(request.level()).recoveryBudgets().openCoarse(edge)
                    : ConnectionRecoveryBudget.begin()) {
                boolean capture = request.initialSolvePass() == InitialSolvePass.CAPTURE;
                var missing = terrain.new MissingTiles(MAX_FRONTIER_TILES);
                long started = System.nanoTime();
                var first = RawPathSearch.measure(search, missing);
                // 复用的草稿也要交给本轮检查点。开局初稿等结构补扫完成后再扩廊。
                if (checkpoint != null) {
                    checkpoint.firstMillis = elapsedMillis(started);
                    checkpoint.frontierTiles = missing.size();
                    checkpoint.offer(first, RouteProfileTendency.get(edge));
                }
                return capture || !first.needsWiderSearch() ? first : retryWider(first, missing, terrain);
            }
        }

        private RawPathSearch.Draft retryWider(RawPathSearch.Draft first, CoarseTerrainRegion.MissingTiles missing,
                CoarseTerrainRegion terrain) {
            if (Thread.currentThread().isInterrupted()) throw new CancellationException();
            // 已有可精修草稿时，恢复预算耗尽就停止补采和重搜，精修仍可接手。
            if (first.path() != null && !ConnectionRecoveryBudget.hasTime()) return first;
            var frontier = missing.keys();
            boolean retainClimbDraft = first.path() instanceof PlannedRoute
                    && Double.isFinite(first.deficit())
                    && first.deficit() >= CoarseHeightAwarePlanner.MIN_CLIMB_RESERVE_DEFICIT;
            if (retainClimbDraft && !CoarseFrontierRetry.touchesDraft(
                    (PlannedRoute) first.path(), frontier, FIRST_RADIUS)) {
                // 只有缺片能覆盖局部接坡走廊时才补采，原有整路草稿仍交给精修。
                LOGGER.info("【补片没有可拼接的局部走廊】 [ROAD-COARSE-FRONTIER] from={} to={} deficit={} tiles={}",
                        edge.from(), edge.to(), first.deficit(), frontier);
                return first;
            }
            long started = System.nanoTime();
            var targeted = CoarseTerrainRegionSampler.sampleMissing(request.level(), missing);
            if (targeted != null) {
                try {
                    if (checkpoint != null) checkpoint.supplementedTiles = missing.resolvedIn(targeted);
                    var splice = CoarseFrontierRetry.trySplice(request.level(), edge, request.pathfinding(),
                            cache, first, targeted, frontier, FIRST_RADIUS);
                    if (splice != first || retainClimbDraft) return splice;
                    var result = retryOnTerrain(first, targeted, missing.size(), targeted.step(),
                            Math.min(RETRY_RADIUS, 128 * targeted.step()), "searched_frontier", started);
                    if (result != first) return result;
                } finally {
                    targeted.dispose();
                }
            }
            // 已知坡长不足交给精修。未知坡度仍可走原有整路补搜。
            if (retainClimbDraft) {
                LOGGER.info("【粗规划沿用现有采样走廊】 from={} to={} remainingDeficit={} frontierTiles={}",
                        edge.from(), edge.to(), first.deficit(), missing.size());
                return first;
            }
            // 首轮已核对全部村口时，先在原地形上只加密缺坡段。触边、缺片或未改善仍走原宽廊。
            if (checkpoint != null && checkpoint.beginExpansion(first, missing.size())) {
                var splice = CoarseFrontierRetry.tryGradeSplice(request.level(), edge, request.pathfinding(),
                        cache, first, terrain, FIRST_RADIUS);
                if (splice != first) return splice;
                TaskFailures.throwIfInterrupted();
                if (checkpoint.expansionExpired()) return first;
            }
            var corridor = corridor(edge);
            int step = request.pathfinding().effectivePathGridStep();
            started = System.nanoTime();
            var wide = CoarseTerrainRegionSampler.sampleRoadDisk(request.level(), corridor, step, RETRY_RADIUS);
            try {
                if (checkpoint != null && checkpoint.expansionExpired()) return first;
                var result = retryOnTerrain(first, wide, missing.size(), step, RETRY_RADIUS, "full_corridor", started);
                if (result.path() != null) return result;
                return refineCorridor(step, first, (gridStep, radius) -> {
                    long attempt = System.nanoTime();
                    // 远端沿用已采的宽走廊，只加密避障节点。新路线仍由后续精采确认高程。
                    if (radius == RETRY_RADIUS) {
                        return retryOnTerrain(first, wide, missing.size(), gridStep, radius, "wide_grid", attempt);
                    }
                    var fine = CoarseTerrainRegionSampler.sampleRoadDisk(request.level(), corridor, gridStep, radius);
                    try {
                        return retryOnTerrain(first, fine, missing.size(), gridStep, radius, "fine_grid_step_" + gridStep, attempt);
                    } finally {
                        fine.dispose();
                    }
                });
            } finally {
                wide.dispose();
            }
        }

        private RawPathSearch.Draft retryOnTerrain(RawPathSearch.Draft first, CoarseTerrainRegion terrain,
                int frontierTiles, int gridStep, int searchPadding, String sampling, long started) {
            var tendency = RouteProfileTendency.get(edge);
            var extended = request.pathfinding().forCoarseRetry(terrain.step(), gridStep, searchPadding);
            var wider = RawPathSearch.measure(() ->
                    RawPathSearch.find(request.level(), edge, extended, cache, terrain, 0, null, checkpoint));
            var chosen = chooseWider(first, wider);
            boolean accepted = chosen != first;
            LOGGER.info("【粗规划扩大走廊】 [ROAD-COARSE-RETRY] from={} to={} firstHasPath={} initialDeficit={} "
                            + "expandedDeficit={} accepted={} frontierTiles={} sampling={} gridStep={} searchPadding={} elapsedMs={} diameterDisk=true",
                    edge.from(), edge.to(), first.path() != null, first.deficit(), wider.deficit(), accepted,
                    frontierTiles, sampling, gridStep, searchPadding, elapsedMillis(started));
            if (accepted) return chosen;
            RouteProfileTendency.set(edge, tendency);
            return first;
        }
    }

    /** 复用首稿、补片重搜和整幅扩廊都以实际选中的村口质量比较，远端同样受阻时仍保留已验陆路。 */
    static RawPathSearch.Draft chooseWider(RawPathSearch.Draft first, RawPathSearch.Draft wider) {
        if (wider.path() == null) return first;
        if (first.path() == null) return wider;
        if (!Double.isFinite(wider.deficit())) return first;
        if (wider.score().compare(first.score()) >= 0) return first;
        if (first.score().blocked() && !wider.score().blocked()) return wider;
        return DraftCheckpoint.retainChoices(wider, first.path());
    }

    /** 细化至少保留首轮粗网格范围，附近逐格仍不通才回到已采的远端走廊。 */
    static RawPathSearch.Draft refineCorridor(int initialStep, RawPathSearch.Draft first,
            java.util.function.BiFunction<Integer, Integer, RawPathSearch.Draft> search) {
        for (int radius : new int[]{FIRST_RADIUS, RETRY_RADIUS}) {
            int step = initialStep;
            while (step > 1) {
                if (Thread.currentThread().isInterrupted()) throw new CancellationException();
                step = nextFineStep(step);
                var result = search.apply(step, radius);
                if (result.path() != null) return result;
            }
        }
        return first;
    }

    static int nextFineStep(int step) {
        return Math.max(1, step / 2);
    }

    /**
     * 只重算协商到共享过河点的连接。每条路使用独立的吸引带，沿用首轮提交器和执行预算。
     * 单路失败或超时保留首稿，整批取消继续向上传播。进度已在首轮结算。
     */
    private static void rerouteAttracted(Request request,
                                         TerrainSamplingCache cache,
                                         CoarseTerrainRegion terrain,
                                         CrossingNegotiation.Agreement agreement,
                                         LinkedHashMap<StructureConnection, List<BlockPos>> paths,
                                         Map<StructureConnection, RawPathSearch.Draft> firstDrafts,
                                         Map<StructureConnection, RouteProfileTendency.Tendency> tendencies) {
        var planning = ConfigService.routeSettings().planning();
        var futures = new LinkedHashMap<StructureConnection, Future<RouteProfileTendency.Draft<List<BlockPos>>>>();
        try {
            for (StructureConnection connection : firstDrafts.keySet()) {
                CorridorAttract attract = agreement.attractFor(connection);
                if (attract == null || attract.isEmpty()) continue;
                // 显式配置与线程作用域分别服务于两种吸引器读取入口。
                var routeConfig = initialSearchConfig(request.pathfinding());
                routeConfig.setCorridorAttract(attract);
                var firstTendency = tendencies.get(connection);
                futures.put(connection, CoarsePathTasks.DEFAULT.submit(() ->
                        RouteProfileTendency.evaluate(connection, firstTendency, () -> {
                            var draft = RawPathSearch.measure(() -> CorridorAttract.withScoped(attract,
                                    () -> RawPathSearch.find(request.level(), connection, routeConfig, cache, terrain)));
                            return CrossingNegotiation.chooseSharedDraft(firstDrafts.get(connection), draft,
                                    agreement.clusterFor(connection), terrain.step());
                        })));
            }
        } catch (RuntimeException failure) {
            CoarsePathTasks.cancelAll(futures);
            throw failure;
        }
        CoarsePathTasks.Batch<StructureConnection, RouteProfileTendency.Draft<List<BlockPos>>> batch;
        try {
            // 共桥已有独立路线可用，任何阶段的单路超时都继续使用该条独立结果。
            batch = CoarsePathTasks.collect(futures, planning.coarsePathWaitTimeoutMs(), true,
                    planning.pathfindingParallelWait(), ignored -> {});
        } catch (IllegalStateException failure) {
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            // 可选的共桥优化抛错时沿用独立搜索，生命周期取消继续向上传播。
            LOGGER.warn("【道路复用第二轮已中止，保留首轮路径】 " + "[PATH-REUSE] second pass aborted, keeping first-pass paths", failure);
            return;
        }
        if (!batch.timedOut().isEmpty()) {
            LOGGER.warn("【共桥重搜单路超时，保留独立走廊】 timedOut={}", batch.timedOut().size());
        }
        batch.finished().forEach((connection, candidate) -> {
            if (candidate.result() == null) return;
            paths.put(connection, candidate.result());
            tendencies.put(connection, candidate.tendency());
        });
    }

    /** 汇总协商出的共享桥面高度范围和最终路径落在吸引带内的站数。 */
    static void logPathReuse(CrossingNegotiation.Stats stats) {
        LOGGER.info("【道路复用共用桥面和吸引站数统计】 " + "[PATH-REUSE] clusters={} sharedPoints={} sharedDeckY(min..max)={} roads={} "
                        + "attractedStations={} totalStations={} ratio={}",
                stats.clusters(), stats.sharedPoints(), stats.sharedDeckRange(),
                stats.roads(), stats.attractedStations(), stats.totalStations(),
                String.format("%.3f", stats.ratio()));
    }
}
