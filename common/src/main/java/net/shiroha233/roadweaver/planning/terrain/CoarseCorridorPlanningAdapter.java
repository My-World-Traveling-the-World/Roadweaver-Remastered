/* 文件职责：使用粗地形高度场规划道路，避免在线阶段重复构造原版 NoiseChunk。 */
package net.shiroha233.roadweaver.planning.terrain;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.TerrainSamplingMode;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.runtime.progress.InitialGenerationCoarseSamplingProgress;
import net.shiroha233.roadweaver.runtime.progress.SamplingTelemetry;
import net.shiroha233.roadweaver.runtime.progress.InitialGenerationStage;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.impl.CorridorAttract;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainRegion;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainRegionSampler;
import net.shiroha233.roadweaver.planning.RouteProfileTendency;
import net.shiroha233.roadweaver.planning.path.PlannedPathCache;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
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
    private static final int FIRST_RADIUS = 256;
    private static final int RETRY_RADIUS = 640;
    private static final int FINE_RETRY_RADIUS = 128;
    private static final int MAX_FRONTIER_TILES = 6;

    @Override
    public Result plan(Request request) {
        if (request.connections().isEmpty()) {
            return Result.empty(TerrainSamplingMode.COARSE_CORRIDOR);
        }
        var connections = request.connections().stream().distinct().toList();
        var cancelled = CoarsePathTasks.captureCancellation();

        // 候选已被取消时，实际线程仍可能在读取地形。让这些局部对象随任务退出回收，
        // 不能在协调线程提前 dispose 地形数组或重置采样器。
        var cache = new TerrainSamplingCache();
        Bounds bounds = request.bounds();
        int step = request.pathfinding().effectivePathGridStep();
        long startedAt = System.nanoTime();
        var terrain = CoarseTerrainRegionSampler.sampleRoadDisks(
                request.level(), bounds.minX(), bounds.minZ(), bounds.maxX(), bounds.maxZ(), step,
                InitialGenerationCoarseSamplingProgress.INSTANCE,
                connections.stream().map(CoarseCorridorPlanningAdapter::corridor).toList(), FIRST_RADIUS);
        // 首稿、复核与共桥都消费同一份圆形粗地形，精修使用原请求配置。
        var coarseConfig = request.pathfinding().forCoarseDetourDisk();
        long samplingMillis = elapsedMillis(startedAt);
        checkActive(cancelled);
        SamplingTelemetry.enterStage(InitialGenerationStage.COARSE_PATHING, "computing_coarse_paths");
        SamplingTelemetry.setCoarsePathPlan(connections.size(), "computing_coarse_paths");

        boolean replay = request.initialSolvePass() == InitialSolvePass.REPLAY;
        boolean opening = request.initialSolvePass() != InitialSolvePass.NONE;
        var checkpoints = new LinkedHashMap<StructureConnection, DraftCheckpoint>();
        var timedOutDrafts = new LinkedHashMap<StructureConnection, RouteProfileTendency.Draft<RawPathSearch.Draft>>();
        var startup = TerrainSamplingSessions.forLevel(request.level()).initialBand(request.initialSolvePass());
        // 批次共用地形与配置身份，避免每条连接重扫瓦片和序列化配置。
        var terrainIdentity = startup == null ? null : terrain.solveTerrain();
        String replayInputs = startup == null ? null : ConfigService.coarseReplayInputs(request.pathfinding());
        long pathfindingStartedAt = System.nanoTime();
        var pendingProgress = new HashSet<>(connections);
        Consumer<StructureConnection> settleProgress = connection -> {
            synchronized (pendingProgress) {
                // 后提交但先完成的路线也及时推进进度。超时后退出的任务不会重复计数。
                if (pendingProgress.remove(connection) && !cancelled.getAsBoolean()) {
                    SamplingTelemetry.recordCoarsePathDone();
                }
            }
        };
        var pathFutures = new LinkedHashMap<StructureConnection, Future<RouteProfileTendency.Draft<RawPathSearch.Draft>>>();
        CoarsePathTasks.Batch<StructureConnection, RouteProfileTendency.Draft<RawPathSearch.Draft>> batch;
        try {
            for (StructureConnection connection : connections) {
                DraftCheckpoint checkpoint = opening ? new DraftCheckpoint() : null;
                if (checkpoint != null) checkpoints.put(connection, checkpoint);
                // 快照复核仍独立并行。只交付协调线程选中的候选和桥隧倾向。
                pathFutures.put(connection, CoarsePathTasks.DEFAULT.submit(() -> {
                    var candidate = RouteProfileTendency.evaluate(connection, () -> {
                        Supplier<List<BlockPos>> search = () -> RawPathSearch.find(
                                request.level(), connection, coarseConfig, cache, terrain, 0, null, checkpoint);
                        Supplier<List<BlockPos>> draftSearch = () -> startup == null ? search.get()
                                : startup.inPass(replay, terrain, terrainIdentity, replayInputs, search);
                        var missing = terrain.new MissingTiles(MAX_FRONTIER_TILES);
                        var first = request.initialSolvePass() == InitialSolvePass.CAPTURE
                                ? RawPathSearch.measure(draftSearch) : RawPathSearch.measure(draftSearch, missing::note);
                        // 复用草稿和没有村界的路线也能从当前轮正常交接，并保留本轮继续扩廊的机会。
                        if (checkpoint != null) checkpoint.offer(first, RouteProfileTendency.get(connection));
                        // 开局第一轮只做初稿，补扫结构之后才为接不上坡的连接扩廊。
                        if (request.initialSolvePass() == InitialSolvePass.CAPTURE || !first.needsWiderSearch()) return first;
                        return retryWider(request, cache, connection, first, checkpoint, missing);
                    });
                    settleProgress.accept(connection);
                    return candidate;
                }));
            }
            batch = CoarsePathTasks.collectInitialPass(pathFutures, coarsePathWaitTimeoutMs(), request.initialSolvePass(),
                    parallelWaitEnabled(), connection -> {
                        var ready = checkpoints.get(connection).seal();
                        if (ready != null) timedOutDrafts.put(connection, ready);
                        settleProgress.accept(connection);
                    });
        } catch (RuntimeException failure) {
            CoarsePathTasks.cancelAll(pathFutures);
            throw failure;
        } finally {
            // 全批取消后收口，避免遗留线程把下一批的进度推进一格。
            synchronized (pendingProgress) {
                pendingProgress.clear();
            }
        }
        checkActive(cancelled);
        var paths = new LinkedHashMap<StructureConnection, List<BlockPos>>();
        var found = new LinkedHashMap<StructureConnection, RawPathSearch.Draft>();
        var tendencies = new LinkedHashMap<StructureConnection, RouteProfileTendency.Tendency>();
        batch.finished().forEach((connection, candidate) -> {
            var draft = candidate.result();
            if (draft.path() == null || draft.path().isEmpty()) return;
            found.put(connection, draft);
            paths.put(connection, draft.path());
            tendencies.put(connection, candidate.tendency());
        });
        restoreFailedDrafts(paths, found, tendencies, batch.failed(), checkpoints);
        if (replay) {
            LOGGER.info("【开局粗寻路复用】 routes={} captured={} reusedDrafts={} reusedSolves={} recomputedSolves={} timedOut={}",
                    connections.size(), startup != null, startup == null ? 0 : startup.draftHits(),
                    startup == null ? 0 : startup.hits(), startup == null ? 0 : startup.misses(), batch.timedOut().size());
        }
        // 只拿完成复核的路径协商共桥。给定共享过河点后仍按连接独立重算。
        CrossingNegotiation.Agreement agreement = CrossingNegotiation.agree(
                connections, paths, terrain, request.pathfinding());
        if (agreement != null) {
            rerouteAttracted(request, cache, terrain, agreement, paths, found, tendencies);
            logPathReuse(CrossingNegotiation.stats(agreement, paths));
        }
        checkActive(cancelled);
        restoreTimedOutDrafts(paths, tendencies, batch.timedOut(), timedOutDrafts, request.initialSolvePass(), replay
                ? connection -> PlannedPathCache.find(
                        request.level(), connection, TerrainSamplingMode.COARSE_CORRIDOR, request.pathfinding())
                : null);
        LOGGER.info("【粗规划采样与寻路阶段耗时】 " + "RoadWeaver coarse planning timing: dimension={} step={} samples={} connections={} resolvedPaths={} samplingMs={} pathfindingMs={} totalMs={}",
                request.level().dimension().location(), step, terrain.bounds().sampleCount(),
                connections.size(), paths.size(), samplingMillis, elapsedMillis(pathfindingStartedAt),
                elapsedMillis(startedAt));
        // 粗稿和倾向同时交给精采。停服或换世界后，已经结束的候选也不能回写。
        checkActive(cancelled);
        tendencies.forEach(RouteProfileTendency::set);
        return new Result(TerrainSamplingMode.COARSE_CORRIDOR, paths);
    }

    /** 任务内只交接当前最好的有模式草稿，协调线程在该路超时后关闭写入。 */
    static final class DraftCheckpoint {
        private RouteProfileTendency.Draft<RawPathSearch.Draft> best;
        private boolean sealed;

        synchronized void offer(RawPathSearch.Draft draft, RouteProfileTendency.Tendency tendency) {
            // 村口草稿已经是不可变 PlannedRoute。只递交整条草稿，避免并发复制时拆掉施工模式。
            if (sealed || Thread.currentThread().isInterrupted() || draft.path() == null
                    || draft.path().size() < 2 || !Double.isFinite(draft.deficit())) return;
            if (best == null || draft.deficit() < best.result().deficit()) {
                best = new RouteProfileTendency.Draft<>(draft, tendency);
            }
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

    private static RawPathSearch.Draft retryWider(Request request, TerrainSamplingCache cache,
            StructureConnection edge, RawPathSearch.Draft first, DraftCheckpoint checkpoint,
            CoarseTerrainRegion.MissingTiles missing) {
        if (Thread.currentThread().isInterrupted()) throw new CancellationException();
        var tendency = RouteProfileTendency.get(edge);
        long started = System.nanoTime();
        var targeted = CoarseTerrainRegionSampler.sampleMissing(request.level(), missing);
        if (targeted != null) {
            var result = retryOnTerrain(request, cache, edge, first, checkpoint, targeted,
                    missing.size(), Math.min(RETRY_RADIUS, 128 * targeted.step()), "searched_frontier", started);
            if (result != first) return result;
            RouteProfileTendency.set(edge, tendency);
        }
        // 高山草稿优先补坡长。有边界见证时上面已补瓦片，普通接缝保留已实测有效的局部扩廊。
        if (first.path() != null && first.deficit() >= CoarseHeightAwarePlanner.MIN_CLIMB_RESERVE_DEFICIT) {
            LOGGER.info("【粗规划沿用现有采样走廊】 from={} to={} remainingDeficit={} frontierTiles={}",
                    edge.from(), edge.to(), first.deficit(), missing.size());
            return first;
        }
        // 首稿没有可用路径时继续按原范围寻路。整稿复用和平面寻路目前没有边界见证。
        var c = corridor(edge);
        int step = request.pathfinding().effectivePathGridStep();
        started = System.nanoTime();
        var wide = CoarseTerrainRegionSampler.sampleRoadDisks(request.level(),
                Math.min(c.fromX(), c.toX()) - RETRY_RADIUS, Math.min(c.fromZ(), c.toZ()) - RETRY_RADIUS,
                Math.max(c.fromX(), c.toX()) + RETRY_RADIUS, Math.max(c.fromZ(), c.toZ()) + RETRY_RADIUS,
                step, null, List.of(c), RETRY_RADIUS);
        var result = retryOnTerrain(request, cache, edge, first, checkpoint, wide,
                missing.size(), Math.min(RETRY_RADIUS, 128 * wide.step()), "full_corridor", started);
        if (result != first) return result;
        RouteProfileTendency.set(edge, tendency);
        if (first.path() != null) return first;
        return retryAtFinerGrid(request, cache, edge, first, checkpoint, missing.size(), tendency);
    }

    /** 同步精度只在全走廊仍无路时触发，并限制在端点连线周围局部加密。 */
    private static RawPathSearch.Draft retryAtFinerGrid(Request request, TerrainSamplingCache cache,
            StructureConnection edge, RawPathSearch.Draft first, DraftCheckpoint checkpoint,
            int frontierTiles, RouteProfileTendency.Tendency tendency) {
        int step = request.pathfinding().effectivePathGridStep();
        if (step <= 1) return first;

        var c = corridor(edge);
        while (step > 1) {
            if (Thread.currentThread().isInterrupted()) throw new CancellationException();
            step = nextFineStep(step);
            long started = System.nanoTime();
            var fine = CoarseTerrainRegionSampler.sampleRoadDisks(request.level(),
                    Math.min(c.fromX(), c.toX()) - FINE_RETRY_RADIUS,
                    Math.min(c.fromZ(), c.toZ()) - FINE_RETRY_RADIUS,
                    Math.max(c.fromX(), c.toX()) + FINE_RETRY_RADIUS,
                    Math.max(c.fromZ(), c.toZ()) + FINE_RETRY_RADIUS,
                    step, null, List.of(c), FINE_RETRY_RADIUS);
            var result = retryOnTerrain(request, cache, edge, first, checkpoint, fine,
                    frontierTiles, FINE_RETRY_RADIUS, "fine_grid_step_" + step, started);
            if (result != first) return result;
            RouteProfileTendency.set(edge, tendency);
        }
        return first;
    }

    static int nextFineStep(int step) {
        return Math.max(1, step / 2);
    }

    private static RawPathSearch.Draft retryOnTerrain(Request request, TerrainSamplingCache cache,
            StructureConnection edge, RawPathSearch.Draft first, DraftCheckpoint checkpoint,
            CoarseTerrainRegion terrain, int frontierTiles, int searchPadding, String sampling, long started) {
        try {
            var extended = request.pathfinding().withPathGridStep(terrain.step()).forCoarseDetourDisk();
            // 扩瓦片同时扩寻路窗口，保证新增地形确实进入寻路。
            // 细网格的稠密 BAND 数组有面积成本。大范围只在粗档展开，精档保留窄窗口。
            extended.setCoarseSearchPadding(searchPadding);
            var wider = RawPathSearch.measure(() ->
                    RawPathSearch.find(request.level(), edge, extended, cache, terrain, 0, null, checkpoint));
            boolean accepted = wider.path() != null
                    && (first.path() == null || wider.deficit() < first.deficit());
            LOGGER.info("【粗规划扩大走廊】 [ROAD-COARSE-RETRY] from={} to={} firstHasPath={} initialDeficit={} "
                            + "expandedDeficit={} accepted={} frontierTiles={} sampling={} gridStep={} searchPadding={} elapsedMs={} diameterDisk=true",
                    edge.from(), edge.to(), first.path() != null, first.deficit(), wider.deficit(), accepted,
                    frontierTiles, sampling, terrain.step(), searchPadding, elapsedMillis(started));
            return accepted ? wider : first;
        } finally {
            terrain.dispose();
        }
    }

    /**
     * ③ 第二遍并行规划 —— 只重算「协商后拿到共享过河点」的路。
     *
     * <p>与第一遍共用提交器：每条被吸引的连接仍是独立任务，物理池与预算由提交方上下文决定。
     * 吸引器是按路生成的不可变实例，不从别路的产出中累积；
     * 因此执行预算只限制实际搜索并发，不改变共享过河点的协商输入。</p>
     *
     * <p>三条质量约束：</p>
     * <ul>
     *   <li>没拿到吸引的路<b>一个字节都不动</b>（保持第一遍的产出）；</li>
     *   <li>第二遍某条路算不出路径时<b>保留第一遍的结果</b>，绝不把一条已经能建的路弄丢；</li>
     *   <li>第二遍整体失败（任务抛错）只吞掉这一次「优化尝试」并保留第一遍产出，
     *       但<b>中断照常向上传播</b> —— 取消语义不能被降级成警告。</li>
     * </ul>
     *
     * <p>进度计数只在第一遍记（{@code recordCoarsePathDone}）；第二遍是同一条路的
     * 第二次尝试，再记一次会把规划进度推到 200%。</p>
     */
    private static void rerouteAttracted(Request request,
                                         TerrainSamplingCache cache,
                                         CoarseTerrainRegion terrain,
                                         CrossingNegotiation.Agreement agreement,
                                         LinkedHashMap<StructureConnection, List<BlockPos>> paths,
                                         Map<StructureConnection, RawPathSearch.Draft> firstDrafts,
                                         Map<StructureConnection, RouteProfileTendency.Tendency> tendencies) {
        var futures = new LinkedHashMap<StructureConnection, Future<RouteProfileTendency.Draft<List<BlockPos>>>>();
        try {
            for (StructureConnection connection : firstDrafts.keySet()) {
                CorridorAttract attract = agreement.attractFor(connection);
                if (attract == null || attract.isEmpty()) continue;
                // 显式配置与线程作用域分别服务于两种吸引器读取入口。
                var routeConfig = request.pathfinding().forCoarseDetourDisk();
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
            batch = CoarsePathTasks.collect(futures, coarsePathWaitTimeoutMs(), true, parallelWaitEnabled(), ignored -> {});
        } catch (IllegalStateException failure) {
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

    /**
     * {@code [PATH-REUSE]} 诊断行。
     *
     * <p>0.9.057 起扩展成三段式的全套指标：{@code clusters}（协商出几簇）、
     * {@code sharedPoints}（被并进共享点的过河点总数）、{@code roads}（最终产出几条路）、
     * {@code attractedStations / totalStations / ratio}（有多少站真的落在优惠带里）。</p>
     *
     * <p>0.9.058 再加 {@code sharedDeckY(min..max)}：协商出来的共享甲板高度区间。
     * 全部成簇但甲板未知时打 {@code n/a}。这一格是缺陷 B 的验收位 ——
     * 两个不同的数字说明两条路<b>不会</b>再各架各的桥。</p>
     */
    static void logPathReuse(CrossingNegotiation.Stats stats) {
        LOGGER.info("【道路复用共用桥面和吸引站数统计】 " + "[PATH-REUSE] clusters={} sharedPoints={} sharedDeckY(min..max)={} roads={} "
                        + "attractedStations={} totalStations={} ratio={}",
                stats.clusters(), stats.sharedPoints(), stats.sharedDeckRange(),
                stats.roads(), stats.attractedStations(), stats.totalStations(),
                String.format("%.3f", stats.ratio()));
    }

    /** 两个历史配置共用收集入口，直接取消时仍各自保留原有中断标记。 */
    private static boolean parallelWaitEnabled() {
        try {
            return net.shiroha233.roadweaver.config.ConfigService.get()
                    .planning().pathfindingParallelWait();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 粗规划路径等待超时（毫秒）。读配置失败时给一个保守默认值
     * （3 分钟 ≈ 正常耗时 2 倍余量），绝不因为读配置异常而退化成"无限等"。
     */
    private static long coarsePathWaitTimeoutMs() {
        try {
            return net.shiroha233.roadweaver.config.ConfigService.get()
                    .planning().coarsePathWaitTimeoutMs();
        } catch (Throwable ignored) {
            return 180_000L;
        }
    }

}
