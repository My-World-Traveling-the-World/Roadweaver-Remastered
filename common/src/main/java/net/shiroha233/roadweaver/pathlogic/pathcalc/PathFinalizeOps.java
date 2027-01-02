/* 文件职责：将规划路径定稿为施工站序列，并按最新走廊快照处理结构和水域冲突。 */
package net.shiroha233.roadweaver.pathlogic.pathcalc;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator.PathCalculationResult;
import net.shiroha233.roadweaver.pathlogic.structures.ObstacleJudge;
import net.shiroha233.roadweaver.pathlogic.structures.ProtectedGapEvaluator;
import net.shiroha233.roadweaver.pathlogic.structures.SnapshotOrchestrator;

import net.shiroha233.roadweaver.planning.terrain.StructureRepair.ExactStructureRepairOutcome;
import net.shiroha233.roadweaver.planning.terrain.LakeRiverRepair;
import net.shiroha233.roadweaver.planning.terrain.StructureRepair;

import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.config.sub.RoadGenerationConfig;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.pathfinding.sampling.AccuratePathHeightResolver;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.planning.terrain.AccurateGradeRepairPlanner;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.generation.DetailedRoadGenerationStats;
import net.shiroha233.roadweaver.generation.InitialGenManager;
import net.shiroha233.roadweaver.generation.RoutePrecisionRetryPolicy;
import net.shiroha233.roadweaver.runtime.RuntimeLoadPolicy;
import net.shiroha233.roadweaver.runtime.progress.SamplingTelemetry;
import net.shiroha233.roadweaver.util.TaskFailures;
import java.util.List;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.BitSet;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import java.util.concurrent.CompletableFuture;

/**
 * 组织精确采样、坡度修复、结构与水域绕行，以及施工站序列定稿。
 * 每次局部改线后都按新路径刷新规划快照。施工中心修高后，只在平面站位改变时重建道路站形。
 */
public final class PathFinalizeOps {
    private static final int DETOUR_APPROACH_STATIONS = 32;

    /** 横移后只允许重拟合受影响的普通路幅与接坡。 */
    public static RoadData fitDetourProfile(RoadData original, RoadData detour, ServerLevel level, TerrainSamplingCache cache) {
        var continuity = RoadPathCalculator.inspectConstructionContinuity(detour, level, cache, false);
        if (RoadPathCalculator.isBuildableContinuity(continuity)) return detour;
        if (!continuity.unsafeSideFill()) return null;
        return RoadPathCalculator.repairSideFillProfile(detour, continuity, detourFixedStations(original, detour),
                candidate -> RoadPathCalculator.inspectConstructionContinuity(candidate, level, cache, false));
    }

    static boolean[] detourFixedStations(RoadData original, RoadData detour) {
        var masks = ConstructionSpanMasks.of(detour, ConfigService.routeSettings().bridgeRampSegments());
        boolean[] fixed = new boolean[masks.size()];
        var editable = new BitSet(fixed.length);
        // 下降的旁路需要留坡长接回定稿。物理跨度和窗口外的原路保持锁高。
        for (int station = 1; station < fixed.length - 1; station++) {
            if (original.roadSegmentList().get(station).equals(detour.roadSegmentList().get(station))) continue;
            editable.set(Math.max(1, station - DETOUR_APPROACH_STATIONS),
                    Math.min(fixed.length - 1, station + DETOUR_APPROACH_STATIONS + 1));
        }
        for (int station = 0; station < fixed.length; station++) {
            fixed[station] = masks.fixedGradeAt(station) || !editable.get(station);
        }
        return fixed;
    }

    public static PathCalculationResult calculateFromPlannedPath(List<BlockPos> plannedPath,
                                                                  int width,
                                                                  ServerLevel level,
                                                                  TerrainSamplingCache cache,
                                                                  RoadGenerationConfig cfg,
                                                                  StructureConnection connection) {
        if (plannedPath == null || plannedPath.isEmpty()) {
            return PathCalculationResult.failure();
        }
        PathfindingCostConfig pathCfg = cfg != null ? cfg.pathfinding().snapshot() : null;
        if (pathCfg != null) pathCfg.sanitize();
        return finalizePath(plannedPath, width, level, cache, null, pathCfg, connection);
    }

    public static PathCalculationResult calculateFromPlannedPath(List<BlockPos> plannedPath,
                                                                  int width,
                                                                  ServerLevel level,
                                                                  TerrainSamplingCache cache) {
        return calculateFromPlannedPath(plannedPath, width, level, cache, null, null);
    }

    public static PathCalculationResult finalizePath(List<BlockPos> rawPath,
                                                      int width,
                                                      ServerLevel level,
                                                      TerrainSamplingCache cache,
                                                      PathTerrainField terrain,
                                                      PathfindingCostConfig pathCfg,
                                                      StructureConnection connection) {
        if (rawPath == null || rawPath.size() < 2) {
            return PathCalculationResult.failure();
        }
        try (var settings = ConfigService.useRouteWidth(width)) {
            return new FinalizationRun(width, level, cache, terrain, pathCfg, connection).run(rawPath);
        }
    }

    private static final class FinalizationRun {
        private final int width;
        private final ServerLevel level;
        private final TerrainSamplingCache cache;
        private final PathTerrainField terrain;
        private final PathfindingCostConfig pathCfg;
        private final StructureConnection connection;
        private final AccurateHeightSampler accurate;
        private List<BlockPos> upstreamFallbackPath;
        private List<BlockPos> finalPath;
        private List<RoadSegmentPlacement> segments;

        private FinalizationRun(int width, ServerLevel level, TerrainSamplingCache cache,
                                PathTerrainField terrain, PathfindingCostConfig pathCfg,
                                StructureConnection connection) {
            this.width = width;
            this.level = level;
            this.cache = cache;
            this.terrain = terrain;
            this.pathCfg = pathCfg;
            this.connection = connection;
            this.accurate = cache.getAccurateSampler(level);
        }

        private PathCalculationResult run(List<BlockPos> rawPath) {
            if (!prepareCenterline(rawPath) || !buildInitialSegments() || !repairConstructionHeight()) {
                return PathCalculationResult.failure();
            }
            buildFallbackSegments();
            return finish();
        }

        private boolean prepareCenterline(List<BlockPos> rawPath) {
            SamplingTelemetry.advanceCurrentRoadTask(50, "road_exact_height");
            long startedAt = System.nanoTime();
            // 首轮精采只刷新稀疏走廊，逐格施工限坡在站点加密后执行。
            upstreamFallbackPath = AccuratePathHeightResolver.resolve(rawPath, terrain, accurate, true,
                    DetailedRoadGenerationStats::recordExactColumns,
                    DetailedRoadGenerationStats::recordExactGrade);
            DetailedRoadGenerationStats.recordExactHeight(System.nanoTime() - startedAt);
            SamplingTelemetry.advanceCurrentRoadTask(220, "road_grade_repair");
            finalPath = upstreamFallbackPath;
            if (pathCfg == null) return true;

            finalPath = PathMetricsOps.repairAndRecordGrade(finalPath, level, accurate, pathCfg, connection);
            finalPath = repairStructureIntersectionsWithCorridorRefresh(
                    finalPath, level, accurate, pathCfg, connection);
            List<BlockPos> beforeWater = finalPath;
            List<BlockPos> afterRiver = repairRiverIntersectionsWithCorridorRefresh(
                    finalPath, width, level, accurate, pathCfg, connection);
            List<BlockPos> afterLake = afterRiver == null ? null
                    : repairLakeIntersectionsWithCorridorRefresh(
                    afterRiver, width, level, accurate, pathCfg, connection);
            finalPath = afterLake;
            // 水域修复原样返回时，路径几何和走廊快照都未变化，无需重复检查结构。
            if (finalPath != null && (afterRiver != beforeWater || afterLake != afterRiver)) {
                finalPath = repairStructureIntersectionsWithCorridorRefresh(
                        finalPath, level, accurate, pathCfg, connection);
            }
            if (finalPath != null) return true;

            RoadPathCalculator.LOGGER.warn("【局部建筑和湖泊绕行耗尽，拒绝当前连接并交候补处理】 " + "RoadWeaver local structure/lake detours exhausted; rejecting connection for topology fallback connection={}->{}",
                    connection == null ? null : connection.from(), connection == null ? null : connection.to());
            return false;
        }

        private boolean buildInitialSegments() {
            SamplingTelemetry.advanceCurrentRoadTask(600, "road_segment_build");
            segments = buildSegments(finalPath, terrain, connection);
            return applyConnectionStops();
        }

        private boolean repairConstructionHeight() {
            SamplingTelemetry.advanceCurrentRoadTask(760, "road_construction_height");
            if (segments == null || pathCfg == null || segments.size() < 3) return true;

            long startedAt = System.nanoTime();
            List<BlockPos> constructionCenters = new ArrayList<>(segments.size());
            for (RoadSegmentPlacement segment : segments) constructionCenters.add(segment.middlePos());
            DetailedRoadGenerationStats.recordConstructionSetup(System.nanoTime() - startedAt);

            startedAt = System.nanoTime();
            List<BlockPos> constructionTerrain = AccuratePathHeightResolver.resolve(
                    constructionCenters, null, accurate, false,
                    DetailedRoadGenerationStats::recordExactColumns,
                    DetailedRoadGenerationStats::recordExactGrade);
            DetailedRoadGenerationStats.recordExactHeight(System.nanoTime() - startedAt);
            SamplingTelemetry.advanceCurrentRoadTask(840, "road_construction_repair");

            List<BlockPos> repaired = PathMetricsOps.repairAndRecordGrade(
                    constructionTerrain, level, accurate, pathCfg, connection);
            repaired = repairStructureIntersectionsWithCorridorRefresh(
                    repaired, level, accurate, pathCfg, connection);
            List<BlockPos> beforeWater = repaired;
            List<BlockPos> afterRiver = repairRiverIntersectionsWithCorridorRefresh(
                    repaired, width, level, accurate, pathCfg, connection);
            List<BlockPos> afterLake = afterRiver == null ? null
                    : repairLakeIntersectionsWithCorridorRefresh(
                    afterRiver, width, level, accurate, pathCfg, connection);
            repaired = afterLake;
            // 水域修复未更换路径对象时，沿用前面的结构检查结果。
            if (repaired != null && (afterRiver != beforeWater || afterLake != afterRiver)) {
                repaired = repairStructureIntersectionsWithCorridorRefresh(
                        repaired, level, accurate, pathCfg, connection);
            }
            if (repaired == null) {
                RoadPathCalculator.LOGGER.warn("【精确湖泊或建筑修复后中心线仍不可施工，拒绝路线】 " + "RoadWeaver rejected construction-center route after exact lake/structure repair connection={}->{}",
                        connection == null ? null : connection.from(), connection == null ? null : connection.to());
                return false;
            }

            var previous = segments;
            var adjusted = applyVerticalRepair(previous, repaired);
            if (adjusted == previous) return true;
            segments = adjusted == null ? buildSegments(repaired, null, connection) : adjusted;
            if (applyConnectionStops() && segments != null) return true;

            // 二次改线无法栅格化或被端点建筑完全裁掉时，首稿仍可进入正式求坡、桥隧与保护缺口处理。
            segments = previous;
            if (connection != null) {
                refreshPlanningSnapshot(level, connection, constructionCenters);
            }
            RoadPathCalculator.LOGGER.warn("【施工中心线改线成段失败，恢复首稿继续定稿】 [ROAD-CONSTRUCTION-ROLLBACK] stations={} connection={}",
                    previous.size(), connection);
            return true;
        }

        private void buildFallbackSegments() {
            if (segments != null || upstreamFallbackPath == null || upstreamFallbackPath.size() < 2
                    || connection != null) return;
            List<BlockPos> fallback = pathCfg == null
                    ? upstreamFallbackPath
                    : PathMetricsOps.repairAndRecordGrade(
                            upstreamFallbackPath, level, accurate, pathCfg, null);
            segments = buildSegments(fallback, terrain, null);
            if (segments != null) {
                RoadPathCalculator.LOGGER.warn("【保留当前施工安全约束，接受路径级上游结果】 " + "RoadWeaver accepted path-level upstream fallback while retaining current construction safety connection={}->{}",
                        null, null);
            }
        }

        private boolean applyConnectionStops() {
            if (connection == null || segments == null) return true;
            // 村界接入先收窄触楼的路肩，仍有实物占用的端点才需要整站后退。
            segments = ObstacleJudge.stopAtVillageBuilding(level, connection, segments);
            if (segments == null) return false;
            segments = ObstacleJudge.stopAtEndpointBuilding(level, connection, segments);
            return segments != null;
        }

        private List<RoadSegmentPlacement> buildSegments(List<BlockPos> path, PathTerrainField pathTerrain,
                                                         StructureConnection owner) {
            long startedAt = System.nanoTime();
            List<RoadSegmentPlacement> result = PathMetricsOps.buildSegments(
                    path, width, level, cache, pathTerrain, accurate, owner);
            DetailedRoadGenerationStats.recordSegmentBuild(System.nanoTime() - startedAt);
            return result;
        }

        private PathCalculationResult finish() {
            if (segments == null) return PathCalculationResult.failure();
            if (connection != null
                    && ProtectedGapEvaluator.intersectsPreparedRoute(level, connection, segments)) {
                RoadPathCalculator.LOGGER.info("【保留已确认建筑的保护缺口，施工跳过重叠列】 " + "RoadWeaver retained verified structure protection gaps connection={}->{}; construction will skip only overlapping columns",
                        connection.from(), connection.to());
            }
            SamplingTelemetry.advanceCurrentRoadTask(980, "road_finalizing");
            return new PathCalculationResult(segments, terrain);
        }
    }

    /** 只改高程时保留已定稿的站距和宽度，避免再过样条时削掉盘山站。 */
    static List<RoadSegmentPlacement> applyVerticalRepair(List<RoadSegmentPlacement> segments, List<BlockPos> centers) {
        if (segments.size() != centers.size()) return null;
        ArrayList<RoadSegmentPlacement> adjusted = null;
        for (int i = 0; i < centers.size(); i++) {
            var old = segments.get(i);
            BlockPos before = old.middlePos(), after = centers.get(i);
            if (before.getX() != after.getX() || before.getZ() != after.getZ()) return null;
            int dy = after.getY() - before.getY();
            if (dy == 0) continue;
            if (adjusted == null) adjusted = new ArrayList<>(segments);
            adjusted.set(i, new RoadSegmentPlacement(after, old.positions().stream()
                    .map(column -> column.offset(0, dy, 0)).toList(), old.steepGrade(), old.openTunnelSide()));
        }
        return adjusted == null ? segments : adjusted;
    }

    public static List<BlockPos> repairStructureIntersectionsWithCorridorRefresh(
            List<BlockPos> path,
            ServerLevel level,
            AccurateHeightSampler accurate,
            PathfindingCostConfig pathCfg,
            StructureConnection connection) {
        if (path == null || path.isEmpty() || connection == null) return path;
        var server = level == null ? null : level.getServer();
        if (server == null) return null;
        if (server.isSameThread()) {
            RoadPathCalculator.LOGGER.error("【拒绝在服务端线程同步解析结构走廊】 " + "RoadWeaver refused synchronous corridor resolution on the server thread connection={}->{}",
                    connection.from(), connection.to());
            return null;
        }

        return repairStructureIntersections(path, connection, new StructureDetourAccess() {
            @Override
            public void refresh(List<BlockPos> candidate) {
                refreshPlanningSnapshot(level, connection, candidate);
            }

            @Override
            public ExactStructureRepairOutcome repair(List<BlockPos> candidate, int radius) {
                return StructureRepair.repairStructureIntersectionsAtExactClearanceDetailed(
                        candidate, level, accurate, pathCfg, connection, radius);
            }

            @Override
            public boolean intersects(List<BlockPos> candidate) {
                return ProtectedGapEvaluator.intersectsPreparedPath(level, connection, candidate);
            }

            @Override
            public boolean shouldDefer() {
                return !InitialGenManager.isActive() && RuntimeLoadPolicy.isGameplayForegroundProtected();
            }
        });
    }

    /** 半径升级只依赖本轮修复与最新走廊证据，便于离线重放实际候选接纳流程。 */
    interface StructureDetourAccess {
        void refresh(List<BlockPos> path);
        ExactStructureRepairOutcome repair(List<BlockPos> path, int radius);
        boolean intersects(List<BlockPos> path);
        boolean shouldDefer();
    }

    static List<BlockPos> repairStructureIntersections(List<BlockPos> path, StructureConnection connection,
                                                      StructureDetourAccess access) {
        List<BlockPos> working = List.copyOf(path);
        try {
            BlockPos previousRejectedCenter = null;
            int previousRejectedRadius = -1;
            int identicalConflictStreak = 0;
            for (int localRepairRadius : RoadPathCalculator.LOCAL_STRUCTURE_DETOUR_BLOCKS) {
                SamplingTelemetry.advanceCurrentRoadTask(
                        360, "road_structure_local_detour_" + localRepairRadius);
                RoadPathCalculator.LOGGER.info("【开始单处建筑的精细局部修复】 " + "RoadWeaver starting single building local repair radius={} fine-precision connection={}->{}",
                        localRepairRadius, connection.from(), connection.to());
                access.refresh(working);
                ExactStructureRepairOutcome outcome = access.repair(working, localRepairRadius);
                List<BlockPos> exact = outcome.path();
                if (exact != null && !exact.isEmpty()) {
                    // 局部搜索已有半径、状态和时间预算。安全候选按实际净空接纳，站数密化或绕远不能恢复建筑缺口。
                    access.refresh(exact);
                    if (!access.intersects(exact)) {
                        RoadPathCalculator.LOGGER.info("【单处建筑精细局部修复已接受】 " + "RoadWeaver accepted single building local repair radius={} fine-precision connection={}->{}",
                                localRepairRadius, connection.from(), connection.to());
                        return exact;
                    }
                    working = List.copyOf(exact);
                }
                if (outcome.budgetExhausted()) break;
                if ("occupied_fixed_endpoint".equals(outcome.lastRejectionReason())
                        || "endpoint_clearance".equals(outcome.lastRejectionReason())) return working;
                if (!access.intersects(working)) {
                    RoadPathCalculator.LOGGER.info("【建筑局部修复后保留已确认的保护缺口】 " + "RoadWeaver accepted verified structure protection gap after building radius={} connection={}->{}",
                            localRepairRadius, connection.from(), connection.to());
                    return working;
                }
                // 冲突中心连续不变时按端点位置决定是否继续扩大搜索圆。

                BlockPos rejectedCenter = outcome.lastRejectedCenter();
                int rejectedIndex = outcome.lastRejectedIndex();
                boolean endpointApproach = rejectedIndex >= 0
                        && (rejectedIndex <= RoadPathCalculator.ENDPOINT_APPROACH_STATIONS
                        || rejectedIndex >= working.size() - 1 - RoadPathCalculator.ENDPOINT_APPROACH_STATIONS);
                if (rejectedCenter != null && previousRejectedCenter != null
                        && rejectedCenter.getX() == previousRejectedCenter.getX()
                        && rejectedCenter.getZ() == previousRejectedCenter.getZ()) {
                    identicalConflictStreak++;
                } else {
                    identicalConflictStreak = 1;
                }
                if (rejectedCenter != null
                        && RoutePrecisionRetryPolicy.shouldStopIdenticalConflictStreak(identicalConflictStreak, endpointApproach)) {
                    RoadPathCalculator.LOGGER.warn("【同一冲突中心连续修复失败，停止扩大并保留保护缺口】 " + "RoadWeaver building local detour stopped early: identical conflict center=({},{}) "
                                    + "failed at {} consecutive radius steps (last {} -> {}); endpointApproach={}; "
                                    + "retaining route with building protection gap connection={}->{}",
                            rejectedCenter.getX(), rejectedCenter.getZ(), identicalConflictStreak,
                            previousRejectedRadius, localRepairRadius, endpointApproach,
                            connection.from(), connection.to());
                    break;
                }
                previousRejectedCenter = rejectedCenter;
                previousRejectedRadius = localRepairRadius;
                // 玩家移动造成游戏负载时让出扩大绕行的预算；加载屏幕中的开局规划继续执行。

                if (access.shouldDefer()) {
                    RoadPathCalculator.LOGGER.info("【游玩负载较高，延后扩大建筑局部绕行范围】 " + "RoadWeaver deferred building local detour escalation under gameplay pressure "
                                    + "completedRadius={} connection={}->{}",
                            localRepairRadius, connection.from(), connection.to());
                    break;
                }
            }
            // 绕行半径耗尽后恢复原路径，由真实建筑碰撞生成保护缺口。

            RoadPathCalculator.LOGGER.warn("【建筑局部绕行耗尽，保留保护缺口】 " + "RoadWeaver building local detours exhausted; retaining route with building protection gap connection={}->{}",
                    connection.from(), connection.to());
            return working;
        } catch (RuntimeException failure) {
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            RoadPathCalculator.LOGGER.error("【精确结构走廊解析失败】 " + "RoadWeaver failed to resolve the exact structure corridor connection={}->{}",
                    connection.from(), connection.to(), failure);
            throw failure;
        }
    }

    public static List<BlockPos> repairLakeIntersectionsWithCorridorRefresh(
            List<BlockPos> path,
            int width,
            ServerLevel level,
            AccurateHeightSampler accurate,
            PathfindingCostConfig pathCfg,
            StructureConnection connection) {
        if (path == null || path.isEmpty() || connection == null) return path;
        StreamsReflowingCompat.SamplingSession streams = StreamsReflowingCompat.openSession(level);
        if ((!streams.isAvailable() && !streams.isFailed())
                || !AccurateGradeRepairPlanner.intersectsLakeConstraints(
                path, width, accurate, streams)) return path;

        List<BlockPos> working = List.copyOf(path);
        PathfindingCostConfig finePathCfg = pathCfg.withPathGridStep(2);
        Set<Long> routeSignatures = new HashSet<>();
        routeSignatures.add(PathMetricsOps.routeSignature(working));
        for (int detour : RoadPathCalculator.LOCAL_LAKE_DETOUR_BLOCKS) {
            for (int cycle = 0; cycle < RoadPathCalculator.MAX_EXACT_CONSTRAINT_CYCLES; cycle++) {
                if (!AccurateGradeRepairPlanner.intersectsLakeConstraints(
                        working, width, accurate, streams)) return working;
                List<BlockPos> repaired = LakeRiverRepair.repairLakeIntersections(
                        working, level, accurate, finePathCfg, connection, streams, width, detour);
                if (repaired == null || repaired.isEmpty() || repaired.equals(working)) break;
                long signature = PathMetricsOps.routeSignature(repaired);
                if (!routeSignatures.add(signature)) break;
                working = List.copyOf(repaired);

                refreshPlanningSnapshot(level, connection, working);
                working = PathMetricsOps.repairAndRecordGrade(working, level, accurate, pathCfg, connection);
                working = repairStructureIntersectionsWithCorridorRefresh(
                        working, level, accurate, pathCfg, connection);
                if (working == null || working.isEmpty()) return null;
                signature = PathMetricsOps.routeSignature(working);
                if (!routeSignatures.add(signature)
                        && AccurateGradeRepairPlanner.intersectsLakeConstraints(
                        working, width, accurate, streams)) break;
            }
            if (!AccurateGradeRepairPlanner.intersectsLakeConstraints(
                    working, width, accurate, streams)) return working;
        }
        // 湖泊绕行耗尽后先尝试架桥，无法架桥时由最终水域检查标出实际湿站缺口。

        RoadPathCalculator.LOGGER.warn("【湖泊局部绕行耗尽，保留路线供桥梁或水域缺口处理】 " + "RoadWeaver exhausted local lake detours; retaining route for bridge/water gap fallback connection={}->{}",
                connection.from(), connection.to());
        return working;
    }

    public static List<BlockPos> repairRiverIntersectionsWithCorridorRefresh(
            List<BlockPos> path,
            int width,
            ServerLevel level,
            AccurateHeightSampler accurate,
            PathfindingCostConfig pathCfg,
            StructureConnection connection) {
        if (path == null || path.isEmpty() || connection == null || pathCfg == null) return path;
        // 粗线与加密线此时都尚未提取桥跨。允许架桥时等定稿水验，再对无法过水的走廊绕行一次。
        var settings = ConfigService.routeSettings();
        if (settings.bridgeEnabled() && !settings.bridgeUseBuoysInstead()) return path;
        StreamsReflowingCompat.SamplingSession streams = StreamsReflowingCompat.openSession(level);
        if ((!streams.isAvailable() && !streams.isFailed())
                || !AccurateGradeRepairPlanner.intersectsRiver(path, width, streams)) return path;

        RoadPathCalculator.LOGGER.info("【开始河流局部修复】 " + "RoadWeaver starting river local repair window={} connection={}->{}",
                RoadPathCalculator.RIVER_LOCAL_DETOUR_BLOCKS, connection.from(), connection.to());
        List<BlockPos> repaired = LakeRiverRepair.repairRiverIntersections(
                path, level, accurate, pathCfg.withPathGridStep(1), connection, streams,
                width, RoadPathCalculator.RIVER_LOCAL_DETOUR_BLOCKS);
        if (repaired != null && !repaired.equals(path)
                && !AccurateGradeRepairPlanner.intersectsRiver(repaired, width, streams)) {
            refreshPlanningSnapshot(level, connection, repaired);
            RoadPathCalculator.LOGGER.info("【河流局部修复已接受】 " + "RoadWeaver accepted river local repair connection={}->{}",
                    connection.from(), connection.to());
            return repaired;
        }
        // 保留原走廊，由最终水域检查只标记实际失败站点的保护缺口。

        RoadPathCalculator.LOGGER.info("【局部绕河未改线，交由桥涵与最终水验处理】 RoadWeaver river route pending water validation "
                        + "connection={}->{}", connection.from(), connection.to());
        return path;
    }

    /** 仅在跨度提取后的水冲突失败时局部改线，不能主动把可行桥梁全部绕走。 */
    public static List<RoadSegmentPlacement> repairRiverRouteSegments(
            List<RoadSegmentPlacement> existing,
            int width,
            ServerLevel level,
            TerrainSamplingCache cache,
            RoadGenerationConfig cfg,
            StructureConnection connection) {
        if (existing == null || existing.size() < 3 || level == null || cache == null
                || cfg == null || connection == null) return existing;
        List<BlockPos> path = new ArrayList<>(existing.size());
        for (RoadSegmentPlacement segment : existing) {
            if (segment == null || segment.middlePos() == null) return existing;
            path.add(segment.middlePos());
        }
        StreamsReflowingCompat.SamplingSession streams = StreamsReflowingCompat.openSession(level);
        if (!streams.isAvailable()
                || !AccurateGradeRepairPlanner.intersectsRiver(path, width, streams)) return existing;
        PathfindingCostConfig pathCfg = cfg.pathfinding().snapshot();
        pathCfg.setPathGridStep(1);
        pathCfg.sanitize();
        List<BlockPos> repaired = LakeRiverRepair.repairRiverIntersections(
                path, level, cache.getAccurateSampler(level), pathCfg, connection, streams,
                width, RoadPathCalculator.RIVER_LOCAL_DETOUR_BLOCKS);
        if (repaired == null || repaired.equals(path)
                || AccurateGradeRepairPlanner.intersectsRiver(repaired, width, streams)) return existing;
        refreshPlanningSnapshot(level, connection, repaired);
        List<RoadSegmentPlacement> rebuilt = PathMetricsOps.buildSegments(
                repaired, width, level, cache, null, cache.getAccurateSampler(level), connection);
        if (rebuilt == null || rebuilt.size() < 3 || rebuilt.equals(existing)) {
            // 已切换到绕行走廊，栅格化未留下新路时仍须恢复原线的结构证据。
            refreshPlanningSnapshot(level, connection, path);
            return existing;
        }
        RoadPathCalculator.LOGGER.info("【河流局部修复后已重建道路】 " + "RoadWeaver rebuilt road after river local repair connection={}->{} nodes={} -> {}",
                connection.from(), connection.to(), existing.size(), rebuilt.size());
        return rebuilt;
    }

    public static void refreshPlanningSnapshot(ServerLevel level,
                                                StructureConnection connection,
                                                List<BlockPos> path) {
        long startedAt = System.nanoTime();
        try {
            // 真实快照按世界和走廊覆盖范围复用，淘汰后由同一入口重建。
            SamplingTelemetry.reportRoadTaskWaiting("STRUCTURE_SNAPSHOT_FUTURE");
            CompletableFuture<Void> future =
                    SnapshotOrchestrator.ensurePlanningSnapshotForPathAsync(level, connection, path);
            PathMetricsOps.awaitPlanningSnapshot(future, level.getServer());
        } finally {
            SamplingTelemetry.advanceCurrentRoadTask(370, "road_structure_snapshot_ready");
            DetailedRoadGenerationStats.recordStructureCorridor(System.nanoTime() - startedAt);
        }
    }
}
