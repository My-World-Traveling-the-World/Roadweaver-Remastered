/* 文件职责：路径度量与小工具 —— 指纹、快照等待超时、坡度记录、最近站、直连 A*。 */
package net.shiroha233.roadweaver.pathlogic.pathcalc;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator.DirectRouteConnections;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator.PathCalculationResult;
import net.shiroha233.roadweaver.pathlogic.structures.ObstacleJudge;
import net.shiroha233.roadweaver.pathlogic.structures.ProtectedGapEvaluator;
import net.shiroha233.roadweaver.pathlogic.structures.SnapshotOrchestrator;
import net.shiroha233.roadweaver.core.model.CoordKeys;

import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.config.sub.RoadGenerationConfig;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.planning.terrain.RoadTerrainPlanningPort;
import net.shiroha233.roadweaver.planning.terrain.AccurateGradeRepairPlanner;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder;
import net.shiroha233.roadweaver.pathlogic.tunnel.RoadTunnelBuilder;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.MinecraftServer;
import net.shiroha233.roadweaver.generation.DetailedRoadGenerationStats;
import net.shiroha233.roadweaver.util.RoadPlanningTimeoutException;
import java.util.List;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathWidthRasterizer;
import net.shiroha233.roadweaver.util.TaskFailures;
import net.shiroha233.roadweaver.runtime.RuntimeLoadPolicy;

/**
 * 提供路径指纹、有界快照等待和单路精确规划入口。
 * 无缓存草图时准备结构快照，执行地形走廊规划与完整后处理，返回可继续定稿的路径及地形上下文。
 */
public final class PathMetricsOps {
    private static final boolean LAND_RELAX_SHADOW =
            "on".equalsIgnoreCase(System.getProperty("roadweaver.landRelaxShadow"));

    public static int pathFingerprint(List<BlockPos> path) {
        return path == null ? 0 : path.hashCode();
    }

    /** 结构预测保持有界等待，具体预算与圆窗共用同一派生值。 */
    public static long snapshotWaitTimeoutMs() {
        return ConfigService.routeSettings().planning().structureSnapshotWaitTimeoutMs();
    }

    public static <T> T awaitPlanningSnapshot(CompletableFuture<T> future) {
        return awaitPlanningSnapshot(future, null);
    }

    /** 服务端线程等待时仍要处理后台回投的快照任务，直接 get 会阻塞它自己的完成条件。 */
    public static <T> T awaitPlanningSnapshot(CompletableFuture<T> future, MinecraftServer server) {
        long startedAt = System.nanoTime();
        long budgetMs = snapshotWaitTimeoutMs();
        boolean serverThread = server != null && server.isSameThread();
        String result = "ready";
        try {
            // 快照等待有时间上限，专用线程停滞时交回拓扑回退，防止永久占住道路工作线程。

            if (serverThread && !future.isDone()) {
                long deadline = startedAt + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(budgetMs);
                server.managedBlock(() -> future.isDone() || Thread.currentThread().isInterrupted() || System.nanoTime() >= deadline);
            }
            if (!serverThread && server != null && !future.isDone()) {
                return RuntimeLoadPolicy.awaitBackground(future, budgetMs);
            }
            long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L;
            return future.get(Math.max(0L, budgetMs - elapsedMs), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException timedOut) {
            result = "timeout";
            future.cancel(true);
            throw new RoadPlanningTimeoutException("道路结构走廊快照等待超时");
        } catch (InterruptedException interrupted) {
            result = "interrupted";
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new CancellationException("Road structure-corridor wait interrupted");
        } catch (ExecutionException failure) {
            result = "failed";
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            Throwable cause = TaskFailures.unwrap(failure);
            if (cause instanceof RuntimeException runtime) throw runtime;
            throw new IllegalStateException("Road structure-corridor preparation failed", cause);
        } catch (CancellationException cancelled) {
            result = "cancelled";
            throw cancelled;
        } finally {
            long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L;
            if (elapsedMs >= 1000 || !"ready".equals(result)) {
                RoadPathCalculator.LOGGER.info("【结构走廊快照等待结果】 [ROAD-STRUCTURE-WAIT] result={} elapsedMs={} budgetMs={} futureDone={} thread={} serverThread={}",
                        result, elapsedMs, budgetMs, future.isDone(), Thread.currentThread().getName(), serverThread);
            }
        }
    }

    public static List<BlockPos> repairAndRecordGrade(List<BlockPos> path,
                                                       ServerLevel level,
                                                       AccurateHeightSampler accurate,
                                                       PathfindingCostConfig pathCfg,
                                                       StructureConnection connection) {
        long startedAt = System.nanoTime();
        try {
            // 局修阶段复用已记录的高度冲突，仅重搜周围五十格；成功拼回，失败保留原路。

            BlockPos hinted = RoadPathCalculator.consumeConstructionConflictHint(connection);
            if (hinted != null && path != null && path.size() >= 3) {
                int segment = nearestSegmentIndex(path, hinted);
                if (canDetour(segment, path.size())) {
                    RoadPathCalculator.LOGGER.info("【已读取局部修复的持久冲突提示】 " + "RoadWeaver local-repair conflict-hint consumed connection={}->{} hint={},{} segment={} nodes={}",
                            connection == null ? "?" : connection.from(),
                            connection == null ? "?" : connection.to(),
                            hinted.getX(), hinted.getZ(), segment, path.size());
                    ArrayList<BlockPos> rerouted = new ArrayList<>(
                            AccurateGradeRepairPlanner.rerouteConstructionHeightConflict(
                                    path, segment, level, accurate, pathCfg, connection));
                    if (!rerouted.equals(path)) {
                        RoadPathCalculator.LOGGER.info("【冲突局部绕行已拼回原路线】 " + "RoadWeaver local-repair conflict reroute MERGED segment={} nodes={} -> {}",
                                segment, path.size(), rerouted.size());
                        return List.copyOf(rerouted);
                    }
                    RoadPathCalculator.LOGGER.warn("【局部绕行未避开冲突，保留原保护缺口】 " + "RoadWeaver local-repair conflict reroute could not bypass, keeping original gap "
                                    + "connection={}->{} hint={},{} segment={}",
                            connection == null ? "?" : connection.from(),
                            connection == null ? "?" : connection.to(),
                            hinted.getX(), hinted.getZ(), segment);
                }
            }
            if (hinted != null) {
                RoadPathCalculator.LOGGER.info("【冲突提示没有可用局部段，转入整路修复】 " + "RoadWeaver local-repair hint found but no usable segment, falling back to whole-path repair "
                                + "connection={}->{} hint={},{}",
                        connection == null ? "?" : connection.from(),
                        connection == null ? "?" : connection.to(),
                        hinted.getX(), hinted.getZ());
            }
            RoadPathCalculator.LOGGER.info("【开始整路纵坡修复】 " + "RoadWeaver whole-path grade repair connection={}->{} nodes={}",
                    connection == null ? "?" : connection.from(),
                    connection == null ? "?" : connection.to(),
                    path == null ? 0 : path.size());
            return AccurateGradeRepairPlanner.repair(path, level, accurate, pathCfg, connection);
        } finally {
            DetailedRoadGenerationStats.recordGradeRepair(System.nanoTime() - startedAt);
        }
    }

    /** 局部改线固定两端。命中首尾站时留给正式锁高和施工体积核验，避免沿草稿端高重搜同一站。 */
    public static boolean canDetour(int station, int size) {
        return station > 0 && station < size - 1;
    }

    public static int nearestSegmentIndex(List<BlockPos> path, BlockPos target) {
        if (path == null || target == null) return -1;
        int nearest = -1;
        long best = Long.MAX_VALUE;
        for (int i = 0; i < path.size(); i++) {
            BlockPos pos = path.get(i);
            if (pos == null) continue;
            long dx = (long) pos.getX() - target.getX();
            long dz = (long) pos.getZ() - target.getZ();
            long dist = dx * dx + dz * dz;
            if (dist < best) {
                best = dist;
                nearest = i;
            }
        }
        return nearest;
    }

    public static long routeSignature(List<BlockPos> path) {
        long hash = 0xcbf29ce484222325L;
        if (path == null) return hash;
        for (BlockPos pos : path) {
            if (pos == null) continue;
            hash ^= pos.asLong();
            hash *= 0x100000001b3L;
        }
        hash ^= path.size();
        return hash;
    }

    /** 几何观测用的连接标识（与其它 AB 日志同口径）。 */
    private static String geometryTag(StructureConnection connection) {
        return connection == null ? "?" : connection.from() + "->" + connection.to();
    }

    /** 成段失败的细分原因，只供诊断，由 {@link RoadPathCalculator#consumeRebuildFailureReason()} 消费。 */
    public static final ThreadLocal<String> LAST_SEGMENT_FAILURE = new ThreadLocal<>();

    public static String consumeSegmentFailureReason() {
        String reason = LAST_SEGMENT_FAILURE.get();
        LAST_SEGMENT_FAILURE.remove();
        return reason == null ? "unknown" : reason;
    }

    public static List<RoadSegmentPlacement> buildSegments(List<BlockPos> path,
                                                             int width,
                                                             ServerLevel level,
                                                             TerrainSamplingCache cache,
                                                             PathTerrainField terrain,
                                                             AccurateHeightSampler accurate,
                                                             StructureConnection connection) {
        // ── 几何漂移观测（批 5 前置，默认关闭）────────────────────────────
        // 入参 path 是**弹性带平滑之后**的路径；下面 PathPostProcessor 会再平滑一遍。
        // 两处各打一份指标，才能回答「谁把路形改了多少」。
        // 开关：-Droadweaver.geometryAb=on
        boolean observeDrift = GeometryDriftObserver.enabled();
        boolean observeRelax = LAND_RELAX_SHADOW && connection != null;
        String geometryTag = observeDrift || observeRelax ? geometryTag(connection) : null;
        GeometryDriftObserver.Metrics bandMetrics = null;
        if (observeDrift) {
            bandMetrics = GeometryDriftObserver.measure(path);
            GeometryDriftObserver.observe(geometryTag, "band", path);
        }
        int bridgeMinWaterDepth = PathPostProcessor.configuredBridgeMinWaterDepth();
        List<RoadSegmentPlacement> curved = PathPostProcessor.processWithLandRelaxShadow(
                path,
                width,
                level,
                cache,
                terrain,
                bridgeMinWaterDepth,
                net.shiroha233.roadweaver.pathlogic.postprocess.SplineHelper.CurveMode.CATMULL_ROM,
                accurate,
                observeRelax ? (base, shadow) -> reportLandRelax(geometryTag, level, connection, base, shadow) : null);
        if (observeDrift) {
            var postCenters = GeometryDriftObserver.centersOf(curved);
            var postMetrics = GeometryDriftObserver.measure(postCenters);
            GeometryDriftObserver.observe(geometryTag, "post", postCenters);
            GeometryDriftObserver.report(geometryTag, bandMetrics, postMetrics);
        }
        return chooseGeometry(curved, () -> PathPostProcessor.processUnrelaxedLinear(
                        path, width, level, cache, terrain,
                        bridgeMinWaterDepth, accurate),
                connection,
                new GeometryProtection(segments -> ProtectedGapEvaluator.intersectsPreparedRoute(level, connection, segments),
                        segments -> ProtectedGapEvaluator.protectedGapSpans(level, connection, segments).size(),
                        PathMetricsOps::preferUnsmoothedOnProtectionGap));
    }

    private static void reportLandRelax(String tag, ServerLevel level, StructureConnection connection,
                                        List<RoadSegmentPlacement> base, List<RoadSegmentPlacement> shadow) {
        var baseCenters = GeometryDriftObserver.centersOf(base);
        var shadowCenters = GeometryDriftObserver.centersOf(shadow);
        Set<Long> before = occupiedColumns(base), after = occupiedColumns(shadow);
        long added = after.stream().filter(p -> !before.contains(p)).count();
        long removed = before.stream().filter(p -> !after.contains(p)).count();
        // 比较真正铺装的唯一列与站距；站数相同也可能挤进保护区或漏一列。
        RoadPathCalculator.LOGGER.info("【第二次陆地松弛的影子产物对照】 " + "[LAND-RELAX-SHADOW] tag={} changed={} base={} withRelaxProtection={} "
                        + "shadow={} withoutRelaxProtection={} maxStep={}->{} columns={}->{} added={} removed={}",
                tag, !base.equals(shadow), GeometryDriftObserver.measure(baseCenters),
                ProtectedGapEvaluator.describePreparedProtection(level, connection, base), GeometryDriftObserver.measure(shadowCenters),
                ProtectedGapEvaluator.describePreparedProtection(level, connection, shadow),
                maxStep(baseCenters), maxStep(shadowCenters), before.size(), after.size(), added, removed);
    }

    private static Set<Long> occupiedColumns(List<RoadSegmentPlacement> road) {
        Set<Long> columns = new HashSet<>();
        for (var station : road) {
            for (var pos : station.positions()) columns.add(BlockPos.asLong(pos.getX(), 0, pos.getZ()));
        }
        return columns;
    }

    private static int maxStep(List<BlockPos> centers) {
        int max = 0;
        for (int i = 1; i < centers.size(); i++) {
            var a = centers.get(i - 1);
            var b = centers.get(i);
            max = Math.max(max, Math.max(Math.abs(a.getX() - b.getX()), Math.abs(a.getZ() - b.getZ())));
        }
        return max;
    }

    // 保护判据在平滑之后执行，离线可用真实路面列验证哪种几何能被下发。
    record GeometryProtection(Predicate<List<RoadSegmentPlacement>> intersects,
                              ToIntFunction<List<RoadSegmentPlacement>> gapCount,
                              BooleanSupplier preferUnsmoothed) {}

    static List<RoadSegmentPlacement> chooseGeometry(
            List<RoadSegmentPlacement> curved, Supplier<List<RoadSegmentPlacement>> unrelaxed,
            StructureConnection connection, GeometryProtection protection) {
        if (curved == null || curved.size() < 2) {
            curved = null;
            LAST_SEGMENT_FAILURE.set("curved_null");
        }
        if (curved != null && (connection == null
                || !protection.intersects().test(curved))) {
            return curved;
        }
        int curvedGaps = curved == null || connection == null
                ? 0 : protection.gapCount().applyAsInt(curved);
        if (curvedGaps > 0) {
            // 平滑可能将已避开的折线推回建筑，保护缺口更少时交付未平滑候选。
            // 站点密化和有效绕行都可能增加站数，完整纵坡、结构及施工验收仍由后续入口执行。
            if (protection.preferUnsmoothed().getAsBoolean()) {
                List<RoadSegmentPlacement> unsmoothed = unrelaxed.get();
                if (unsmoothed != null && unsmoothed.size() >= 3) {
                    int unsmoothedGaps = protection.gapCount().applyAsInt(unsmoothed);
                    if (unsmoothedGaps < curvedGaps) {
                        RoadPathCalculator.LOGGER.info("【未平滑路线保护缺口更少，采用未平滑产物】 " + "RoadWeaver preferred unsmoothed route: protection gaps {} -> {} "
                                        + "curvedSegments={} unsmoothedSegments={} connection={}->{}",
                                curvedGaps, unsmoothedGaps, curved.size(), unsmoothed.size(),
                                connection.from(), connection.to());
                        return unsmoothed;
                    }
                }
            }
            RoadPathCalculator.LOGGER.warn("【保留含内部建筑保护缺口的路线】 " + "RoadWeaver retained route with internal building protection gap gaps={} connection={}->{}",
                    curvedGaps, connection.from(), connection.to());
            return curved;
        }

        List<RoadSegmentPlacement> linear = unrelaxed.get();
        if (linear == null || linear.size() < 2) {
            LAST_SEGMENT_FAILURE.set("linear_null");
        }
        if (linear != null && linear.size() >= 2
                && !protection.intersects().test(linear)) {
            RoadPathCalculator.LOGGER.info("【为保护建筑保留未平滑路线】 " + "RoadWeaver retained unsmoothed route to preserve a structure connection={}->{}",
                    connection.from(), connection.to());
            return linear;
        }
        if (linear != null && linear.size() >= 3 && connection != null
                && protection.gapCount().applyAsInt(linear) > 0) {
            RoadPathCalculator.LOGGER.warn("【保留含内部建筑保护缺口的线性路线】 " + "RoadWeaver retained linear route with internal building protection gap connection={}->{}",
                    connection.from(), connection.to());
            return linear;
        }
        LAST_SEGMENT_FAILURE.set("still_intersects_protected_structure");
        RoadPathCalculator.LOGGER.warn("【后处理后仍侵入保护建筑，拒绝路线】 " + "RoadWeaver rejected post-processed route that still intersects a protected structure connection={}->{}",
                connection.from(), connection.to());
        return null;
    }

    /** 平滑路径出现保护缺口时，是否先试未平滑版本并择优。 */
    public static boolean preferUnsmoothedOnProtectionGap() {
        return ConfigService.routeSettings().planning().preferUnsmoothedOnProtectionGap();
    }

    public static int searchMargin(BlockPos start, BlockPos end) {
        // 单边首轮与批量粗规划用同一宽度；困难边由粗规划器按需补瓦片。
        return 256;
    }

    /**
     * 搜索外扩上限跟随「主连边长度上限」配置（默认 2048，与出厂常量一致）。
     */
    public static int configuredPlanMaxEdgeLenBlocks() {
        return ConfigService.routeSettings().planning().planMaxEdgeLenBlocks();
    }

    public static double horizontalDistance(BlockPos a, BlockPos b) {
        if (a == null || b == null) return 0.0D;
        long dx = (long) b.getX() - a.getX();
        long dz = (long) b.getZ() - a.getZ();
        return Math.sqrt((double) dx * dx + (double) dz * dz);
    }

    public static long xzKey(BlockPos pos) {
        return CoordKeys.blockXz(pos);
    }

    public static List<RoadSegmentPlacement> calculateAStarRoadPath(BlockPos startIn,
                                                                    BlockPos endIn,
                                                                    int width,
                                                                    ServerLevel level,
                                                                    TerrainSamplingCache cache,
                                                                    RoadGenerationConfig cfg) {
        PathCalculationResult result = calculateAStarRoadPathDetailed(startIn, endIn, width, level, cache, cfg);
        try {
            return result.segments();
        } finally {
            if (result.terrain() != null) {
                result.terrain().dispose();
            }
        }
    }

    public static PathCalculationResult calculateAStarRoadPathDetailed(BlockPos startIn,
                                                                       BlockPos endIn,
                                                                       int width,
                                                                       ServerLevel level,
                                                                       TerrainSamplingCache cache,
                                                                       RoadGenerationConfig cfg) {
        return calculateAStarRoadPathDetailed(startIn, endIn, width, level, cache, cfg, null);
    }

    /** 带可选走廊禁令的完整单路重算，沿用结构快照、地形规划和统一后处理；更大绕行仅补当前连接的走廊。 */
    public static PathCalculationResult calculateAStarRoadPathDetailed(BlockPos startIn,
                                                                       BlockPos endIn,
                                                                       int width,
                                                                       ServerLevel level,
                                                                       TerrainSamplingCache cache,
                                                                       RoadGenerationConfig cfg,
                                                                       net.shiroha233.roadweaver.pathfinding.impl.CorridorBan corridorBan) {
        if (startIn == null || endIn == null || level == null || cache == null || cfg == null) {
            return PathCalculationResult.failure();
        }
        PathfindingCostConfig pathCfg = cfg.pathfinding().snapshot();
        pathCfg.sanitize();
        // 仅用显式禁令覆盖快照；普通重载传 null，不能清掉作用域已捕获的改道禁令。
        if (corridorBan != null) pathCfg.setCorridorBan(corridorBan);
        var connections = directRouteConnections(startIn, endIn);
        var rawPath = planDirectPath(level, connections, pathCfg);
        return PathFinalizeOps.finalizePath(rawPath, width, level, cache, null, pathCfg, connections.ownerConnection());
    }

    /** 直连粗搜与缓存草图共用后续候选选择，走廊在精采前准备完毕。 */
    public static List<BlockPos> planDirectPath(ServerLevel level, StructureConnection connection,
                                                  PathfindingCostConfig pathCfg) {
        var connections = directRouteConnections(connection.from(), connection.to());
        return planDirectPath(level, connections, pathCfg);
    }

    private static List<BlockPos> planDirectPath(ServerLevel level, DirectRouteConnections connections,
                                                 PathfindingCostConfig pathCfg) {
        StructureConnection planningConnection = connections.planningConnection();
        StructureConnection ownerConnection = connections.ownerConnection();
        int dGrid = pathCfg.effectivePathGridStep();
        BlockPos start = planningConnection.from();
        BlockPos end = planningConnection.to();

        int margin = searchMargin(start, end);
        RoadTerrainPlanningPort.Result planned;
        try {
            // 粗搜也要看到端点村盒。等待最终路径后才准备会让重试绕过村界和建筑保护。
            long snapshotStarted = System.nanoTime();
            awaitPlanningSnapshot(SnapshotOrchestrator.preparePlanningSnapshotsAsync(level, List.of(ownerConnection), null, false),
                    level.getServer());
            try (var ignored = StructureAvoidanceService.activatePlanningSnapshot(level, ownerConnection)) {
                RoadPathCalculator.LOGGER.info("【完整粗候选的村界快照】 [ROAD-DIRECT-PLAN] connection={}->{} step={} phase=coarse "
                                + "fromVillage={} toVillage={} snapshotMs={}", ownerConnection.from(), ownerConnection.to(),
                        dGrid, ObstacleJudge.activeVillageApproachBox(ownerConnection, true), ObstacleJudge.activeVillageApproachBox(ownerConnection, false),
                        (System.nanoTime() - snapshotStarted) / 1_000_000L);
            }
            planned = RoadPathCalculator.TERRAIN_PLANNING.plan(new RoadTerrainPlanningPort.Request(
                    level,
                    new RoadTerrainPlanningPort.Bounds(
                            Math.min(start.getX(), end.getX()) - margin,
                            Math.min(start.getZ(), end.getZ()) - margin,
                            Math.max(start.getX(), end.getX()) + margin,
                            Math.max(start.getZ(), end.getZ()) + margin),
                    List.of(planningConnection),
                    pathCfg));
        } catch (RuntimeException failure) {
            recordDirectPlanningFailure(ownerConnection, dGrid, failure);
            return null;
        }
        List<BlockPos> rawPath = planned.paths().get(planningConnection);
        if (rawPath == null || rawPath.isEmpty()) {
            return null;
        }
        // 拓扑回退可能绕过批量走廊准备，直接寻路前补齐快照，供村界裁切和结构修复使用。

        try {
            awaitPlanningSnapshot(
                    SnapshotOrchestrator.ensurePlanningSnapshotForPathAsync(level, ownerConnection, rawPath), level.getServer());
        } catch (RuntimeException snapshotFailure) {
            TaskFailures.rethrowIfCancelledOrFatal(snapshotFailure);
            RoadPathCalculator.LOGGER.warn("【无法为直连路线准备结构走廊】 " + "RoadWeaver could not prepare a structure corridor for direct route connection={}->{}",
                    ownerConnection.from(), ownerConnection.to(), snapshotFailure);
            return null;
        }
        return rawPath;
    }

    /** 缺稿重搜沿用原连接预算。该路耗尽时限可结案，其它取消仍须终止所属任务。 */
    public static void recordDirectPlanningFailure(StructureConnection connection, int step,
                                                   RuntimeException failure) {
        if (TaskFailures.unwrap(failure) instanceof RoadTerrainPlanningPort.CoarsePathTimeout timeout) {
            timeout.recordDirectTimeout();
            RoadPathCalculator.LOGGER.warn("【直连粗搜超时】 [ROAD-DIRECT-PLAN] connection={}->{} step={} result=timeout reason={}",
                    connection.from(), connection.to(), step, timeout.getMessage());
            return;
        }
        TaskFailures.rethrowIfCancelledOrFatal(failure);
        RoadPathCalculator.LOGGER.warn("【完整粗候选准备或搜索失败】 [ROAD-DIRECT-PLAN] connection={}->{} step={} result=failed",
                connection.from(), connection.to(), step, failure);
    }

    public static DirectRouteConnections directRouteConnections(BlockPos startIn, BlockPos endIn) {
        // 搜索器内部负责网格吸附；连接键保留真实端点，才能复用同一份村界与路口定稿约束。
        var owner = new StructureConnection(startIn, endIn, ConnectionStatus.PLANNED);
        return new DirectRouteConnections(owner, owner);
    }

    /** 局部替代必须使用正式道路站距和横截面；失配时不交付半份结果。 */
    public static List<RoadSegmentPlacement> rasterizeLocalRepair(List<BlockPos> candidate, int width) {
        return rasterizeLocalRepair(candidate, width, 2);
    }

    /** 让短接坡可以逐格保留高程自由度，其他局部修线沿用原站距。 */
    public static List<RoadSegmentPlacement> rasterizeLocalRepair(List<BlockPos> candidate, int width, int maxStationStep) {
        var dense = PathPostProcessor.densifyStationGaps(candidate, maxStationStep);
        var rebuilt = PathPostProcessor.rasterizeStations(dense, width);
        return rebuilt == null || rebuilt.size() != dense.size() ? List.of() : rebuilt;
    }

    public record LocalFoldClash(BlockPos column, int earlier, int later, long separation, boolean tunnel,
            String deferredReason) {
        public boolean deferred() { return deferredReason != null; }
    }

    private record LocalSection(Map<Long, BlockPos> columns, String deferredReason) { }

    /**
     * 一趟局搜内复用相同局部站序的纯断面，退出搜索即释放。
     * 洞壳覆土和采样证据每次重查，不能把暂缺采样或旧配置的裁决保存成拒路事实。
     */
    public static final class LocalFoldCache {
        private static final int MAX_SECTIONS = 4096;
        private record Key(List<BlockPos> centers, int station, boolean tunnel) { }
        private record Geometry(Map<Long, BlockPos> columns, List<BlockPos> shell) { }
        private final int width;
        private final Map<Long, AccurateHeightSample> samples;
        private final Map<Long, Integer> terrainHeights;
        private final java.util.LinkedHashMap<Key, Geometry> sections =
                new java.util.LinkedHashMap<>(128, 0.75F, true);

        public LocalFoldCache(int width, Map<Long, AccurateHeightSample> samples, Map<Long, Integer> terrainHeights) {
            this.width = width;
            this.samples = samples;
            this.terrainHeights = terrainHeights;
        }

        public LocalFoldClash find(List<BlockPos> raw, boolean[] rawTunnel) {
            return findStableLocalFold(raw, width, rawTunnel, samples, terrainHeights, this);
        }

        public CandidateBuffer candidateBuffer() {
            return new CandidateBuffer(width, samples, terrainHeights, this);
        }

        private Geometry geometry(int station, List<BlockPos> centers, boolean tunnel) {
            // 单站落列最远读取两倍投影半径再加一站；截取时保留端点身份和完整高度。
            int reach = PathWidthRasterizer.followingStationsForOwnership(width);
            int first = Math.max(0, station - reach);
            int last = Math.min(centers.size(), station + reach + 1);
            // 查找期间父链不会变化。只有插入时才冻结站序，缓存绝不持有下一轮会改写的视图。
            var local = centers.subList(first, last);
            var cached = sections.get(new Key(local, station - first, tunnel));
            if (cached != null) return cached;
            var key = new Key(List.copyOf(local), station - first, tunnel);
            int[] profile = new int[local.size()];
            for (int i = 0; i < profile.length; i++) profile[i] = local.get(i).getY();
            var result = sectionGeometry(key.station(), key.centers(), profile, tunnel, width);
            if (sections.size() == MAX_SECTIONS) sections.pollFirstEntry();
            sections.put(key, result);
            return result;
        }
    }

    /** 同一父节点的折返候选共享稠密中心、纵断面、洞标记和累计距离。 */
    public static final class CandidateBuffer {
        private final int width;
        private final Map<Long, AccurateHeightSample> samples;
        private final Map<Long, Integer> terrainHeights;
        private final LocalFoldCache cache;
        private final List<BlockPos> centers = new ArrayList<>();
        private final Map<Integer, LocalSection> sections = new HashMap<>();
        private int[] profile = new int[0];
        private int[] candidateProfile = new int[0];
        private boolean[] tunnel = new boolean[0];
        private double[] distance = new double[0];
        private int baseSize;
        private boolean modesValid;
        private boolean cacheCompatible;
        private boolean lastRawTunnel;

        private CandidateBuffer(int width, Map<Long, AccurateHeightSample> samples,
                Map<Long, Integer> terrainHeights, LocalFoldCache cache) {
            this.width = width;
            this.samples = samples;
            this.terrainHeights = terrainHeights;
            this.cache = cache;
        }

        public void prepareParent(List<BlockPos> raw, boolean[] rawTunnel) {
            centers.clear();
            baseSize = 0;
            if (raw == null || raw.isEmpty()) return;
            modesValid = rawTunnel != null && rawTunnel.length == raw.size();
            lastRawTunnel = modesValid && rawTunnel[raw.size() - 1];
            cacheCompatible = true;
            ensureCapacity(raw.size());
            BlockPos first = raw.getFirst();
            centers.add(first);
            profile[0] = first.getY();
            tunnel[0] = false;
            distance[0] = 0.0D;
            for (int edge = 1; edge < raw.size(); edge++) {
                BlockPos before = raw.get(edge - 1);
                BlockPos after = raw.get(edge);
                boolean deep = modesValid && rawTunnel[edge - 1] && rawTunnel[edge];
                if (edge == 1) tunnel[0] = deep;
                appendEdge(before, after, deep);
            }
            baseSize = centers.size();
            for (int index = 1; index < baseSize; index++) {
                BlockPos before = centers.get(index - 1);
                BlockPos after = centers.get(index);
                if (before.getX() == after.getX() && before.getZ() == after.getZ()) {
                    cacheCompatible = false;
                    break;
                }
            }
        }

        public LocalFoldClash findCandidate(BlockPos endpoint, boolean endpointTunnel) {
            if (baseSize == 0 || endpoint == null) return null;
            centers.subList(baseSize, centers.size()).clear();
            sections.clear();
            BlockPos before = centers.get(baseSize - 1);
            boolean deep = modesValid && lastRawTunnel && endpointTunnel;
            int lastParts = horizontalParts(before, endpoint);
            if (baseSize == 1) tunnel[0] = deep;
            appendEdge(before, endpoint, deep);
            boolean repeatedColumn = before.getX() == endpoint.getX() && before.getZ() == endpoint.getZ();
            LocalFoldCache usableCache = cacheCompatible && !repeatedColumn ? cache : null;
            // 插值和洞壳要求高程与站数严格对应，预留容量会被当成无效输入并误回落到起点高度。
            // 相同站数的兄弟分支复用紧凑数组，追加末段后覆盖本次有效高程。
            if (candidateProfile.length != centers.size()) candidateProfile = new int[centers.size()];
            System.arraycopy(profile, 0, candidateProfile, 0, centers.size());
            return findStableLocalFoldPrepared(centers, candidateProfile, tunnel, distance, lastParts, width,
                    samples, terrainHeights, usableCache, sections);
        }

        private void appendEdge(BlockPos before, BlockPos after, boolean deep) {
            int dx = after.getX() - before.getX();
            int dy = after.getY() - before.getY();
            int dz = after.getZ() - before.getZ();
            int parts = Math.max(1, Math.max(Math.abs(dx), Math.abs(dz)));
            for (int part = 1; part <= parts; part++) {
                BlockPos point = part == parts ? after : new BlockPos(
                        before.getX() + Math.round((float) dx * part / parts),
                        before.getY() + Math.round((float) dy * part / parts),
                        before.getZ() + Math.round((float) dz * part / parts));
                append(point, deep);
            }
        }

        private void append(BlockPos point, boolean deep) {
            int index = centers.size();
            ensureCapacity(index + 1);
            BlockPos before = index == 0 ? null : centers.get(index - 1);
            centers.add(point);
            profile[index] = point.getY();
            tunnel[index] = deep;
            distance[index] = index == 0 ? 0.0D
                    : distance[index - 1] + horizontalDistance(before, point);
        }

        private void ensureCapacity(int requested) {
            if (profile.length >= requested) return;
            int capacity = Math.max(requested, Math.max(16, profile.length * 2));
            profile = java.util.Arrays.copyOf(profile, capacity);
            tunnel = java.util.Arrays.copyOf(tunnel, capacity);
            distance = java.util.Arrays.copyOf(distance, capacity);
        }
    }

    /** 洞身覆土要连同下一站的洞壳一起核对，最远依赖比单站铺面再远一站。 */
    public static int localFoldTail(int width) {
        return PathWidthRasterizer.followingStationsForOwnership(width) + 1;
    }

    /** 只检查本次延伸后已稳定的断面，未定尾部继续交给整条候选终验。 */
    public static LocalFoldClash findStableLocalFold(List<BlockPos> raw, int width, boolean[] rawTunnel) {
        return findStableLocalFold(raw, width, rawTunnel, null, null);
    }

    /** 已采断面不足时只报告风险，不能把尚未分类的洞壳提案当成施工事实。 */
    public static LocalFoldClash findStableLocalFold(List<BlockPos> raw, int width, boolean[] rawTunnel,
            Map<Long, AccurateHeightSample> samples, Map<Long, Integer> terrainHeights) {
        return findStableLocalFold(raw, width, rawTunnel, samples, terrainHeights, null);
    }

    private static LocalFoldClash findStableLocalFold(List<BlockPos> raw, int width, boolean[] rawTunnel,
            Map<Long, AccurateHeightSample> samples, Map<Long, Integer> terrainHeights, LocalFoldCache cache) {
        if (raw == null || raw.size() < 2) return null;
        var centers = PathPostProcessor.densifyStationGaps(raw, 1);
        // 零长边会影响正式累计距离的落列提示，保留全路径兼容入口。
        for (int i = 1; cache != null && i < centers.size(); i++) {
            var before = centers.get(i - 1);
            var after = centers.get(i);
            if (before.getX() == after.getX() && before.getZ() == after.getZ()) cache = null;
        }
        int lastParts = horizontalParts(raw.get(raw.size() - 2), raw.get(raw.size() - 1));
        int[] profile = centers.stream().mapToInt(BlockPos::getY).toArray();
        boolean[] tunnel = new boolean[centers.size()];
        int denseIndex = 0;
        for (int edge = 1; edge < raw.size(); edge++) {
            int parts = horizontalParts(raw.get(edge - 1), raw.get(edge));
            boolean deep = rawTunnel != null && rawTunnel.length == raw.size()
                    && rawTunnel[edge - 1] && rawTunnel[edge];
            if (edge == 1) tunnel[0] = deep;
            for (int part = 1; part <= parts; part++) tunnel[++denseIndex] = deep;
        }
        double[] distance = new double[centers.size()];
        for (int i = 1; i < centers.size(); i++) {
            distance[i] = distance[i - 1] + horizontalDistance(centers.get(i - 1), centers.get(i));
        }
        return findStableLocalFoldPrepared(centers, profile, tunnel, distance, lastParts, width,
                samples, terrainHeights, cache, new HashMap<>());
    }

    private static LocalFoldClash findStableLocalFoldPrepared(List<BlockPos> centers, int[] profile, boolean[] tunnel,
            double[] distance, int lastParts, int width, Map<Long, AccurateHeightSample> samples,
            Map<Long, Integer> terrainHeights, LocalFoldCache cache, Map<Integer, LocalSection> sections) {
        int last = centers.size() - 1 - localFoldTail(width);
        int first = Math.max(0, last - lastParts + 1);
        if (first > last) return null;
        double reach = width + 14.0D;
        for (int later = first; later <= last; later++) {
            LocalSection nextSection = null;
            var b = centers.get(later);
            for (int earlier = 0; earlier < later; earlier++) {
                var a = centers.get(earlier);
                if (Math.abs((long) a.getX() - b.getX()) > reach
                        || Math.abs((long) a.getZ() - b.getZ()) > reach) continue;
                if (nextSection == null) {
                    nextSection = localSection(later, centers, profile, tunnel, width, sections, samples, terrainHeights, cache);
                }
                var oldSection = sections.get(earlier);
                int sectionWidth = tunnel[earlier] || tunnel[later] ? width + 4 : width;
                for (var column : nextSection.columns().entrySet()) {
                    // 已有旧断面时只需检查共列。首次遇到须核对的高度差再计算旧断面。
                    var oldColumn = oldSection == null ? null : oldSection.columns().get(column.getKey());
                    if (oldSection != null && oldColumn == null) continue;
                    var position = column.getValue();
                    int oldY = oldColumn != null ? oldColumn.getY() : tunnel[earlier] ? RoadHeightInterpolator.getInterpolatedYNear(
                            position.getX(), position.getZ(), centers, profile, earlier, 2) : profile[earlier];
                    long separation = Math.abs((long) position.getY() - oldY);
                    if (separation < 2 || RoadDataValidator.clearsLowerTunnel(
                            oldY, tunnel[earlier], position.getY(), tunnel[later])) continue;
                    if (RoadDataValidator.sharesApproach(centers, distance, position, earlier, later, sectionWidth)) continue;
                    if (oldSection == null) {
                        oldSection = localSection(earlier, centers, profile, tunnel, width, sections, samples, terrainHeights, cache);
                        if (!oldSection.columns().containsKey(column.getKey())) continue;
                    }
                    String reason = nextSection.deferredReason() != null
                            ? nextSection.deferredReason() : oldSection.deferredReason();
                    return new LocalFoldClash(position, earlier, later, separation, tunnel[earlier] || tunnel[later], reason);
                }
            }
        }
        return null;
    }

    private static int horizontalParts(BlockPos a, BlockPos b) {
        return Math.max(1, Math.max(Math.abs(b.getX() - a.getX()), Math.abs(b.getZ() - a.getZ())));
    }

    private static LocalSection localSection(int station, List<BlockPos> centers, int[] profile,
            boolean[] tunnel, int width, Map<Integer, LocalSection> sections,
            Map<Long, AccurateHeightSample> samples, Map<Long, Integer> terrainHeights, LocalFoldCache cache) {
        var existing = sections.get(station);
        if (existing != null) return existing;

        var geometry = cache == null ? sectionGeometry(station, centers, profile, tunnel[station], width)
                : cache.geometry(station, centers, tunnel[station]);
        String reason = null;
        if (tunnel[station] && (samples != null || terrainHeights != null)) {
            reason = geometry.shell() == null ? "missing_section"
                    : sampledTunnelEvidence(geometry.shell(), samples, terrainHeights);
            if (reason == null && (station == 0 || station == centers.size() - 1)) reason = "core_endpoint";
            // 低位洞身需要连续三站，孤立安全列不能提前授权一个尚未成立的洞壳。
            for (int neighbor = station - 1; reason == null && neighbor <= station + 1; neighbor += 2) {
                if (!tunnel[neighbor]) { reason = "isolated_core"; break; }
                var adjacent = cache == null ? sectionGeometry(neighbor, centers, profile, true, width)
                        : cache.geometry(neighbor, centers, true);
                reason = adjacent.shell() == null ? "missing_section"
                        : sampledTunnelEvidence(adjacent.shell(), samples, terrainHeights);
            }
        }
        var section = new LocalSection(geometry.columns(), reason);
        sections.put(station, section);
        return section;
    }

    private static LocalFoldCache.Geometry sectionGeometry(int station, List<BlockPos> centers,
            int[] profile, boolean tunnel, int width) {
        var placement = PathWidthRasterizer.rasterizeStation(centers, width, station);
        var section = tunnel ? PlannedSectionBuilder.plannedSection(placement, station, centers, profile, station) : null;
        var columns = section == null ? placement.positions() : section.shell();
        // 固定断面每列只生成一次投影坐标，比较各个祖先时直接复用。
        Map<Long, BlockPos> positions = new HashMap<>();
        for (var column : columns) {
            int y = tunnel ? RoadHeightInterpolator.getInterpolatedYNear(
                    column.getX(), column.getZ(), centers, profile, station, 2) : profile[station];
            positions.put(xzKey(column), column.atY(y));
        }
        return new LocalFoldCache.Geometry(positions, section == null ? null : section.shell());
    }

    private static String sampledTunnelEvidence(List<BlockPos> shell, Map<Long, AccurateHeightSample> samples,
            Map<Long, Integer> terrainHeights) {
        int cover = Math.max(ConfigService.routeSettings().planning().mountainOverburdenBlocks(), RoadTunnelBuilder.minOverburden());
        for (var column : shell) {
            long key = AccurateHeightSample.key(column.getX(), column.getZ());
            var sample = samples == null ? null : samples.get(key);
            Integer surface = terrainHeights == null ? null : terrainHeights.get(key);
            if (sample == null || surface == null) return "missing_shell_sample";
            if (sample.worldSurfaceWg() > sample.oceanFloorWg()) return "wet_shell";
            if ((long) Math.min(surface, sample.oceanFloorWg()) - column.getY() < cover) return "shallow_shell";
        }
        return null;
    }
}
