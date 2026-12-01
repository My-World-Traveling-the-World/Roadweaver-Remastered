/* 文件职责：使用粗地形高度场规划道路，避免在线阶段重复构造原版 NoiseChunk。 */
package net.shiroha233.roadweaver.planning.terrain;

// 日志保留原诊断标记与字段以兼容分析工具；中文主说明使用编译期常量，避免热路径翻译开销。

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.config.sub.TerrainSamplingMode;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.generation.progress.InitialGenerationCoarseSamplingProgress;
import net.shiroha233.roadweaver.generation.progress.InitialGenerationProgressTracker;
import net.shiroha233.roadweaver.generation.progress.InitialGenerationStage;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.impl.CorridorAttract;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainRegion;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainRegionSampler;
import net.shiroha233.roadweaver.planning.RouteProfileTendency;
import net.shiroha233.roadweaver.pathlogic.junction.CrossingNegotiator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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

    @Override
    public Result plan(Request request) {
        if (request.connections().isEmpty()) {
            return Result.empty(TerrainSamplingMode.COARSE_CORRIDOR);
        }

        final TerrainSamplingCache cache = new TerrainSamplingCache();
        CoarseTerrainRegion terrain = null;
        try {
            Bounds bounds = request.bounds();
            int step = request.pathfinding().effectivePathGridStep();
            long startedAt = System.nanoTime();
            terrain = CoarseTerrainRegionSampler.sampleCorridors(
                    request.level(), bounds.minX(), bounds.minZ(), bounds.maxX(), bounds.maxZ(), step,
                    InitialGenerationCoarseSamplingProgress.INSTANCE,
                    request.connections().stream().map(CoarseCorridorPlanningAdapter::corridor).toList(), FIRST_RADIUS);
            long samplingMillis = elapsedMillis(startedAt);
            InitialGenerationProgressTracker.enterStage(
                    InitialGenerationStage.COARSE_PATHING, "computing_coarse_paths");
            InitialGenerationProgressTracker.setCoarsePathPlan(
                    request.connections().size(), "computing_coarse_paths");

            final CoarseTerrainRegion finalTerrain = terrain;
            boolean replay = request.initialSolvePass() == InitialSolvePass.REPLAY;
            var startup = TerrainSamplingSessions.forLevel(request.level()).initialBand(request.initialSolvePass());
            // 批次只准备一次轻量地形身份，工作线程不需要重扫一遍所有瓦片。
            var terrainIdentity = startup == null ? null : terrain.solveTerrain();
            // 同一批共享配置身份，避免每条连接各序列化一次。
            String replayInputs = startup == null ? null : ConfigService.coarseReplayInputs(request.pathfinding());
            LinkedHashMap<StructureConnection, List<BlockPos>> paths = new LinkedHashMap<>();
            long pathfindingStartedAt = System.nanoTime();
            // ════════════════════════════════════════════════════════════════════
            // ① 第一遍仍为每条连接独立搜索，由提交器选择独立子池并取得执行许可。
            //    普通父用 INITIAL 子池；INITIAL 父借已有公共池，不能占唯一线程等自己。
            //    各路不依次读取别路的结果，避免把预算控制变成改变联动几何的串行算法。
            // ════════════════════════════════════════════════════════════════════
            List<java.util.concurrent.Future<List<BlockPos>>> pathFutures = new ArrayList<>();
            Map<StructureConnection, RawPathSearch.Draft> found =
                    new java.util.concurrent.ConcurrentHashMap<>();
            for (StructureConnection connection : request.connections()) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new java.util.concurrent.CancellationException("coarse planning interrupted");
                }
                final StructureConnection routeConnection = connection;
                pathFutures.add(CoarsePathTasks.DEFAULT.submit(() -> {
                    java.util.function.Supplier<List<BlockPos>> search = () -> RawPathSearch.find(
                            request.level(), routeConnection, request.pathfinding(), cache, finalTerrain);
                    var first = RawPathSearch.measure(() -> startup == null ? search.get()
                            : startup.inPass(replay, finalTerrain, terrainIdentity, replayInputs, search));
                    // 首轮有坡度缺口时只扩当前边，归入同一粗瓦片缓存。开局第一遍留给补扫后的第二遍扩廊。
                    if (first.needsWiderSearch() && request.initialSolvePass() != InitialSolvePass.CAPTURE) {
                        first = retryWider(request, cache, routeConnection, first);
                    }
                    List<BlockPos> path = first.path();
                    if (path != null && !path.isEmpty()) {
                        found.put(routeConnection, new RawPathSearch.Draft(List.copyOf(path), first.deficit()));
                    }
                    InitialGenerationProgressTracker.recordCoarsePathDone();
                    return path;
                }));
            }
            // 保留两种等待入口及原配置；提交和等待都共用同一执行边界。
            // 许可等待与实际搜索分开计时，失败或取消都撤销兄弟任务，
            // 最后仍按请求连接的原顺序组装结果，不让调度完成次序影响路网。
            if (parallelWaitEnabled()) {
                awaitAllPathsParallel(pathFutures);
            } else {
                for (java.util.concurrent.Future<List<BlockPos>> future : pathFutures) {
                    awaitOnePath(future, pathFutures);
                }
            }
            for (StructureConnection connection : request.connections()) {
                var draft = found.get(connection);
                if (draft != null) paths.put(connection, draft.path());
            }
            if (replay) {
                LOGGER.info("【开局粗寻路复用】 routes={} captured={} reusedDrafts={} reusedSolves={} recomputedSolves={}",
                        request.connections().size(), startup != null, startup == null ? 0 : startup.draftHits(),
                        startup == null ? 0 : startup.hits(),
                        startup == null ? 0 : startup.misses());
            }
            // ════════════════════════════════════════════════════════════════════
            // ② 协商（单线程纯函数，微秒级）→ ③ 第二遍并行（只重算被吸引的路）
            //
            // 真机 (236,-170)：出生点 (32,-64) 分出两条连接各去一个村庄，两条路各自
            // 看见水就各自架桥（甲板 Y=48 / Y=65，差 17 格，生成后处理合不回来）。
            // 现在两条路先各自跑完第一遍，把「过河点」交上来，由
            // CrossingNegotiator 聚簇选出共享过河点，再让簇内的路朝那个点打折重算 ——
            // 全程没有一条路等另一条路算完，第一遍与第二遍都是并行提交。
            //
            // 关掉时（corridorAttractRadius<=0 / corridorAttractFactor>=1.0）
            // agree() 返回 null：第二遍不跑、日志不打，行为与 0.9.055 逐位相同。
            // ════════════════════════════════════════════════════════════════════
            CrossingNegotiation.Agreement agreement = CrossingNegotiation.agree(
                    request.connections(), paths, finalTerrain, request.pathfinding());
            if (agreement != null) {
                rerouteAttracted(request, cache, finalTerrain, agreement, paths, found);
                logPathReuse(CrossingNegotiation.stats(agreement, paths));
            }
            long pathfindingMillis = elapsedMillis(pathfindingStartedAt);
            LOGGER.info("【粗规划采样与寻路阶段耗时】 " + "RoadWeaver coarse planning timing: dimension={} step={} samples={} connections={} resolvedPaths={} samplingMs={} pathfindingMs={} totalMs={}",
                    request.level().dimension().location(),
                    step,
                    terrain.bounds().sampleCount(),
                    request.connections().size(),
                    paths.size(),
                    samplingMillis,
                    pathfindingMillis,
                    elapsedMillis(startedAt));
            return new Result(TerrainSamplingMode.COARSE_CORRIDOR, paths);
        } finally {
            if (terrain != null) terrain.dispose();
            cache.clear();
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
            StructureConnection edge, RawPathSearch.Draft first) {
        if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
        var c = corridor(edge);
        var tendency = net.shiroha233.roadweaver.planning.RouteProfileTendency.get(edge);
        var terrain = CoarseTerrainRegionSampler.sampleCorridors(request.level(),
                Math.min(c.fromX(), c.toX()) - RETRY_RADIUS, Math.min(c.fromZ(), c.toZ()) - RETRY_RADIUS,
                Math.max(c.fromX(), c.toX()) + RETRY_RADIUS, Math.max(c.fromZ(), c.toZ()) + RETRY_RADIUS,
                request.pathfinding().effectivePathGridStep(), null, List.of(c), RETRY_RADIUS);
        try {
            var extended = request.pathfinding().snapshot();
            // 扩瓦片同时扩寻路窗口，保证新增地形确实进入寻路。
            // 细网格的稠密 BAND 数组有面积成本。大范围只在粗档展开，精档保留窄窗口。
            extended.setCoarseSearchPadding(Math.min(RETRY_RADIUS,
                    128 * request.pathfinding().effectivePathGridStep()));
            var wider = RawPathSearch.measure(() ->
                    RawPathSearch.find(request.level(), edge, extended, cache, terrain));
            boolean accepted = wider.path() != null
                    && (first.path() == null || wider.deficit() < first.deficit());
            LOGGER.info("【粗规划扩大走廊】 from={} to={} initialDeficit={} expandedDeficit={} accepted={}",
                    edge.from(), edge.to(), first.deficit(), wider.deficit(), accepted);
            if (accepted) return wider;
            net.shiroha233.roadweaver.planning.RouteProfileTendency.set(edge, tendency);
            return first;
        } finally {
            terrain.dispose();
        }
    }

    /**
     * 0.9.057：③ 第二遍并行规划 —— 只重算「协商后拿到共享过河点」的路。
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
                                         Map<StructureConnection, RawPathSearch.Draft> firstDrafts) {
        List<java.util.concurrent.Future<List<BlockPos>>> futures = new ArrayList<>();
        Map<StructureConnection, SharedDraft> replanned =
                new java.util.concurrent.ConcurrentHashMap<>();
        for (StructureConnection connection : request.connections()) {
            CorridorAttract attract = agreement.attractFor(connection);
            if (attract == null || attract.isEmpty()) continue;
            if (Thread.currentThread().isInterrupted()) {
                throw new java.util.concurrent.CancellationException("coarse planning interrupted");
            }
            final StructureConnection routeConnection = connection;
            final CorridorAttract routeAttract = attract;
            // 逐路快照 + 显式挂吸引：Request 的紧凑构造器已经快照过一份配置，那份里
            // corridorAttract 恒 null（吸引器是第一遍之后才协商出来的）；显式赋值管
            // 「这一次请求自己带过去的快照」，withScoped 管「这次规划里所有读 ThreadLocal
            // 的代码」，两条都给上，缺一条都会静默丢吸引。
            final PathfindingCostConfig routeConfig = request.pathfinding().snapshot();
            routeConfig.setCorridorAttract(routeAttract);
            futures.add(CoarsePathTasks.DEFAULT.submit(() -> {
                var firstTendency = RouteProfileTendency.get(routeConnection);
                try {
                    var draft = RawPathSearch.measure(() -> CorridorAttract.withScoped(routeAttract,
                            () -> RawPathSearch.find(request.level(), routeConnection, routeConfig, cache, terrain)));
                    var resolved = chooseSharedDraft(firstDrafts.get(routeConnection), draft,
                            agreement.clusterFor(routeConnection), terrain.step());
                    if (resolved != null) replanned.put(routeConnection,
                            new SharedDraft(resolved, RouteProfileTendency.get(routeConnection)));
                    return resolved;
                } finally {
                    // 批次整体失败时保留原路及其精修倾向，只有最终入选才更新。
                    RouteProfileTendency.set(routeConnection, firstTendency);
                }
            }));
        }
        if (futures.isEmpty()) return;
        try {
            if (parallelWaitEnabled()) {
                awaitAllPathsParallel(futures);
            } else {
                for (java.util.concurrent.Future<List<BlockPos>> future : futures) {
                    awaitOnePath(future, futures);
                }
            }
        } catch (IllegalStateException failure) {
            // 第二遍只是「优化尝试」：它失败不该把一整批已经能建的路拖垮。
            // CancellationException 不走这里，中断仍然向上传播。
            cancelAll(futures);
            LOGGER.warn("【道路复用第二轮已中止，保留首轮路径】 " + "[PATH-REUSE] second pass aborted, keeping first-pass paths", failure);
            return;
        }
        for (StructureConnection connection : request.connections()) {
            SharedDraft draft = replanned.get(connection);
            if (draft != null) {
                paths.put(connection, draft.path());
                RouteProfileTendency.set(connection, draft.tendency());
            }
        }
    }

    private record SharedDraft(List<BlockPos> path, RouteProfileTendency.Tendency tendency) {}

    static List<BlockPos> chooseSharedDraft(RawPathSearch.Draft first, RawPathSearch.Draft candidate,
            CrossingNegotiator.Cluster cluster, int terrainStep) {
        var path = candidate.path();
        // 共桥属于优化尝试。粗搜已经知道接不上坡时，不能顶替缺口更小的原路。
        if (path == null || path.size() < 2 || !Double.isFinite(candidate.deficit())
                || first != null && candidate.deficit() > first.deficit()) return null;
        var pressed = CrossingNegotiation.pressToSharedDeck(path, cluster, terrainStep);
        if (pressed == path) return path;
        // 压坡必须保留已选入口。只检查新增的陡坎，草稿原有高度随后仍需精修。
        if (!pressed.getFirst().equals(path.getFirst()) || !pressed.getLast().equals(path.getLast())) return null;
        var appearance = ConfigService.get().roadAppearance();
        boolean arc = !appearance.slopeLimitEnabled() || appearance.slopeByArcLength();
        double grade = CoarseHeightAwarePlanner.maxGradeFraction();
        if (appearance.slopeLimitEnabled())
            grade = Math.min(grade, Math.max(1, appearance.maxSlopeStepPerTwoSegments()) / 2.0D);
        for (int i = 1; i < path.size(); i++) {
            int rise = Math.abs(pressed.get(i).getY() - pressed.get(i - 1).getY());
            int before = Math.abs(path.get(i).getY() - path.get(i - 1).getY());
            if (rise > before && rise > Math.ceil(grade
                    * CoarseRouteSketch.gradeDistance(path.get(i - 1), path.get(i), arc))) return null;
            if (i > 1 && terrainStep == 1 && appearance.slopeLimitEnabled()) {
                int riseOverTwo = Math.abs(pressed.get(i).getY() - pressed.get(i - 2).getY());
                int beforeOverTwo = Math.abs(path.get(i).getY() - path.get(i - 2).getY());
                if (riseOverTwo > beforeOverTwo
                        && riseOverTwo > Math.max(1, appearance.maxSlopeStepPerTwoSegments())) return null;
            }
        }
        return pressed;
    }

    /**
     * {@code [PATH-REUSE]} 诊断行（0.9.056 起）。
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

    /**
     * 0.8.340：是否用「一起等」代替「逐个等」。配置 {@code planning.pathfindingParallelWait}，
     * 默认 <b>false</b>（保留旧行为），出问题改配置即可回退，无需换 jar。
     */
    private static boolean parallelWaitEnabled() {
        try {
            return net.shiroha233.roadweaver.config.ConfigService.get()
                    .planning().pathfindingParallelWait();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 0.8.340：并发等待全部路径任务。语义与逐个 {@code get()} 严格等价：
     * <ul>
     *   <li>任一任务抛出 → 立即取消其余任务并抛 {@link IllegalStateException}（与旧实现同为
     *       "coarse path planning failed"）；</li>
     *   <li>线程被中断 → 取消其余任务、恢复中断位并抛 {@link java.util.concurrent.CancellationException}；</li>
     *   <li>全部成功 → 正常返回，结果由各任务自行写入 {@code found}（{@code ConcurrentHashMap}）。</li>
     * </ul>
     * 不改变任务数量、提交顺序、输入与产出，只缩短主线程的空等时间。
     */
    private static void awaitAllPathsParallel(
            List<java.util.concurrent.Future<List<BlockPos>>> futures) {
        boolean interrupted = false;
        for (java.util.concurrent.Future<List<BlockPos>> future : futures) {
            try {
                getBounded(future);
            } catch (java.util.concurrent.ExecutionException execution) {
                cancelAll(futures);
                // 内部许可等待的取消会被 Future 包装，不能让第二轮把它当普通失败后保留旧路。
                if (execution.getCause() instanceof java.util.concurrent.CancellationException cancelled) throw cancelled;
                throw new IllegalStateException("coarse path planning failed", execution.getCause());
            } catch (java.util.concurrent.TimeoutException timedOut) {
                // ★ 审计 P1-1：超时同样取消其余任务。
                // 不能只放过这一条 —— 同一个 region 的其它路径任务多半也在等同一批队列，
                // 留着它们只会让后续 get() 继续超时，白耗时间。
                cancelAll(futures);
                throw new java.util.concurrent.CancellationException(
                        "coarse path planning timed out after " + coarsePathWaitTimeoutMs()
                                + "ms (waiting for " + futures.size() + " path task(s))");
            } catch (InterruptedException e) {
                interrupted = true;
                cancelAll(futures);
                break;
            } catch (java.util.concurrent.CancellationException cancelled) {
                // A cancelled sibling only happens on shutdown/cancel paths; treat
                // it exactly like an interruption so callers keep their contract.
                cancelAll(futures);
                interrupted = true;
                break;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
            throw new java.util.concurrent.CancellationException("coarse planning interrupted");
        }
    }

    /**
     * 逐个等待路径任务（{@code pathfindingParallelWait=false} 时的旧路径）。
     *
     * <p>审计 P1-1：原实现直接 {@code future.get()} 无超时。真机转储显示
     * {@code RW-Worker-*} 曾在同一个 {@code FutureTask} 上等 ≥14 分钟，
     * 而 INITIAL 池大部分线程空闲 —— 子任务排在队列后轮不到（护航效应），
     * 观感等同死锁。这里改为有界等待，超时就走该 region 的 attempt=2/3 重试。</p>
     */
    private static void awaitOnePath(java.util.concurrent.Future<List<BlockPos>> future,
                                     List<java.util.concurrent.Future<List<BlockPos>>> all) {
        try {
            getBounded(future);
        } catch (java.util.concurrent.ExecutionException execution) {
            cancelAll(all);
            // 顺序等待也要释放兄弟任务，否则外层已处置地形时它们仍在读同一视图。
            if (execution.getCause() instanceof java.util.concurrent.CancellationException cancelled) throw cancelled;
            throw new IllegalStateException("coarse path planning failed", execution.getCause());
        } catch (java.util.concurrent.TimeoutException timedOut) {
            cancelAll(all);
            throw new java.util.concurrent.CancellationException(
                    "coarse path planning timed out after " + coarsePathWaitTimeoutMs() + "ms");
        } catch (java.util.concurrent.CancellationException cancelled) {
            cancelAll(all);
            throw cancelled;
        } catch (InterruptedException interrupted) {
            cancelAll(all);
            Thread.currentThread().interrupt();
            throw new java.util.concurrent.CancellationException("coarse planning interrupted");
        }
    }

    /**
     * 有界等待单个 future。
     *
     * <p>超时阈值来自 {@code planning.coarsePathWaitTimeoutMs}，
     * {@code 0} 表示不限时，但仍处理停止、换世界与中断，不能退化成无法取消的等待。
     * 实际搜索与物理队列各有期限，主动等待游玩许可不消耗搜索期限；停止/换世界仍可取消。
     * 超时 → 抛 {@code TimeoutException}，由调用方 {@code cancel(true)} 并转成
     * {@code CancellationException}。</p>
     */
    private static void getBounded(java.util.concurrent.Future<List<BlockPos>> future)
            throws java.util.concurrent.ExecutionException,
            java.util.concurrent.TimeoutException,
            InterruptedException {
        // 搜索期限不包含主动等预算的时间，避免开着界面就耗尽 region 的重试次数。
        CoarsePathTasks.await(future, coarsePathWaitTimeoutMs());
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

    private static void cancelAll(List<java.util.concurrent.Future<List<BlockPos>>> futures) {
        for (java.util.concurrent.Future<List<BlockPos>> future : futures) {
            if (future != null) future.cancel(true);
        }
    }
}
