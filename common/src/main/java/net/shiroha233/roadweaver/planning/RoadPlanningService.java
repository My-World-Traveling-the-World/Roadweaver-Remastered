/* 文件职责：协调结构发现、连接拓扑规划与道路地形规划用例。 */
package net.shiroha233.roadweaver.planning;
import net.shiroha233.roadweaver.pathlogic.structures.SnapshotOrchestrator;

import net.shiroha233.roadweaver.pathlogic.core.RoadSpanProfileOps;
import net.minecraft.world.level.Level;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.generation.IdleRoadGenerationService;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.config.sub.TerrainSamplingMode;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.planning.path.PlannedPathCache;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.planning.terrain.RoadTerrainPlanningPipeline;
import net.shiroha233.roadweaver.planning.terrain.RoadTerrainPlanningPort;
import net.shiroha233.roadweaver.planning.terrain.TerrainSamplingSessions;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.search.StructureIndexService;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import net.shiroha233.roadweaver.pathlogic.grade.UnknownEndpointHeightRegistry;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.CompletableFuture;

/** 协调区域拓扑、选线、端点预协商与动态规划。 */
public final class RoadPlanningService {
    private RoadPlanningService() {}

    static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    /** 生成前汇总未知节点全部来路的接近高度并定共同入口；出生点与村庄继续使用原锁高。 */
        public static void preplanUnknownEndpointHeights(ServerLevel level,
                                                      List<StructureConnection> tasks) {
        if (level == null || tasks == null || tasks.isEmpty()) return;
        Map<Long, List<StructureConnection>> byEndpoint = new HashMap<>();
        Map<Long, BlockPos> endpointPos = new HashMap<>();
        for (StructureConnection conn : tasks) {
            if (conn == null) continue;
            if (RoadSpanProfileOps.isUnknownStructureEndpoint(level, conn, true)) {
                long key = PlanningUtils.pos2dKey(conn.from());
                byEndpoint.computeIfAbsent(key, k -> new ArrayList<>()).add(conn);
                endpointPos.putIfAbsent(key, conn.from());
            }
            if (RoadSpanProfileOps.isUnknownStructureEndpoint(level, conn, false)) {
                long key = PlanningUtils.pos2dKey(conn.to());
                byEndpoint.computeIfAbsent(key, k -> new ArrayList<>()).add(conn);
                endpointPos.putIfAbsent(key, conn.to());
            }
        }
        if (byEndpoint.isEmpty()) return;
        TerrainSamplingMode mode = TerrainSamplingSessions.forLevel(level).effectiveMode();
        PathfindingCostConfig cfg = ConfigService.get().pathfindingCost();
        AccurateHeightSampler sampler = AccurateHeightSampler.create(level);
        for (Map.Entry<Long, List<StructureConnection>> entry : byEndpoint.entrySet()) {
            BlockPos ep = endpointPos.get(entry.getKey());
            if (ep == null) continue;
            String classification = classifyUnknownEndpoint(level, ep);
            var approaches = new UnknownEndpointApproaches();
            for (StructureConnection conn : entry.getValue()) {
                Optional<List<BlockPos>> planned = PlannedPathCache.find(level, conn, mode, cfg);
                if (planned.isEmpty()) continue;
                List<BlockPos> path = planned.get();
                if (path.size() < 2) continue;
                approaches.add(path, ep, point -> sampler.surfaceHeight(point.getX(), point.getZ()));
            }
            int[] shared = approaches.sharedProfile();
            if (shared != null) {
                int agreed = shared[0];
                UnknownEndpointHeightRegistry.forLevel(level).preplan(entry.getKey(), agreed, shared);
                LOGGER.info("【未知端点预规划共享高度已确定】 " + "RoadWeaver unknown endpoint preplanned agreed height={} endpoint=({},{}) "
                                + "incoming={} class={} windowLowest={} sharedStations={}",
                        agreed, ep.getX(), ep.getZ(), entry.getValue().size(),
                        classification, approaches.lowest(), shared.length);
            }
        }
    }

    /** 诊断从结构快照读取入口身份，不以位置近似替代持久身份。 */
    static String classifyUnknownEndpoint(ServerLevel level, BlockPos endpoint) {
        StructureFileStorage.StructureSnapshot snapshot =
                StructureFileStorage.getStructureSnapshot(level);
        if (snapshot != null && snapshot.locations() != null) {
            for (StructureInfo info : snapshot.locations().structureInfos()) {
                if (info == null || info.pos() == null) continue;
                if (info.pos().getX() == endpoint.getX()
                        && info.pos().getZ() == endpoint.getZ()) {
                    String id = info.structureId();
                    if (StructureInfo.isVillageId(id)) return "village";
                    if (StructureInfo.isKnownId(id)) return "known:" + id;
                    return "unknown-listed";
                }
            }
        }
        return "topology-only";
    }
    public static void rememberProtectedGapHints(ServerLevel level, StructureConnection connection, RoadData road) {
        if (connection == null || road == null || road.spans() == null || road.spans().isEmpty()) return;
        List<BlockPos> centers = new ArrayList<>();
        for (RoadSpan span : road.spans()) {
            if (span == null || span.type() != SpanType.PROTECTED_GAP) continue;
            BlockPos start = span.start();
            BlockPos end = span.end();
            if (start != null) centers.add(start);
            if (end != null) centers.add(end);
            if (start != null && end != null) {
                centers.add(new BlockPos(
                        Math.floorDiv(start.getX() + end.getX(), 2),
                        Math.floorDiv(start.getY() + end.getY(), 2),
                        Math.floorDiv(start.getZ() + end.getZ(), 2)));
            }
        }
        if (centers.isEmpty()) return;
        LinkedHashMap<Long, BlockPos> unique = new LinkedHashMap<>();
        for (BlockPos center : centers) {
            if (center != null) unique.putIfAbsent(center.asLong(), center);
        }
        if (!unique.isEmpty()) {
            PlanningWorkState.forLevel(level).protectedGapHints.put(PlannedPathKey.of(connection), List.copyOf(unique.values()));
            LOGGER.info("【保护缺口局部提示已持久化】 " + "RoadWeaver persisted protected-gap local hints centers={} radius={} connection={}->{}",
                    unique.size(), ConfigService.get().planning().localConflictRadiusBlocks(),
                    connection.from(), connection.to());
        }
    }

    static List<BlockPos> consumeProtectedGapHints(ServerLevel level, StructureConnection connection) {
        if (connection == null) return List.of();
        List<BlockPos> hints = PlanningWorkState.forLevel(level).protectedGapHints.remove(PlannedPathKey.of(connection));
        return hints == null ? List.of() : hints;
    }

    /** 保护交叉查询须使用注册或重绑路径时相同精度键，避免查错粗走廊。 */
    public static boolean hasBuildingConflict(ServerLevel level, StructureConnection connection, int step) {
        if (level == null || connection == null) return false;
        ModConfig config = ConfigService.get();
        List<BlockPos> path = PlannedPathCache.find(
                level, connection, TerrainSamplingSessions.forLevel(level).effectiveMode(),
                config.pathfindingCost().withPathGridStep(Math.max(1, step))).orElse(List.of());
        if (path.isEmpty()) return false;
        try (StructureAvoidanceService.PlanningScope ignored =
                     StructureAvoidanceService.activatePlanningSnapshot(level, connection)) {
            for (BlockPos point : path) {
                if (point != null && StructureAvoidanceService.shouldAvoidPlanning(point)) return true;
            }
            for (int i = 1; i < path.size(); i++) {
                if (ConflictWindowOps.pathEdgeConflicts(path, i)) return true;
            }
        }
        return false;
    }

    /** 将实际定稿站序登记为后续局部重试输入。 */
    public static void rebindGeneratedRouteForRetry(ServerLevel level,
                                                    StructureConnection connection,
                                                    RoadData road,
                                                    int step) {
        if (level == null || connection == null || road == null
                || road.roadSegmentList() == null || road.roadSegmentList().size() < 2) return;
        List<BlockPos> centers = new ArrayList<>(road.roadSegmentList().size());
        for (RoadSegmentPlacement segment : road.roadSegmentList()) {
            if (segment == null || segment.middlePos() == null) return;
            centers.add(segment.middlePos());
        }
        PathfindingCostConfig retryConfig = ConfigService.get().pathfindingCost()
                .withPathGridStep(Math.max(1, step));
        PlannedPathCache.register(level,
                TerrainSamplingSessions.forLevel(level).effectiveMode(),
                retryConfig,
                Map.of(connection, List.copyOf(centers)));
        LOGGER.info("【已将生成路线重新绑定供局部重试】 " + "RoadWeaver rebound generated route for local retry: step={} nodes={} connection={}->{}",
                retryConfig.effectivePathGridStep(), centers.size(), connection.from(), connection.to());
    }
    static final RoadTerrainPlanningPipeline TERRAIN_PLANNING = new RoadTerrainPlanningPipeline();



    public static void planAroundPlayer(ServerPlayer player) {
        IdleRoadGenerationService.tickPlayer(player);
    }



    static long elapsedMillis(long startedAt) {
        return (System.nanoTime() - startedAt) / 1_000_000L;
    }

    /**
     * 无世界入口供离线调用；工厂统一使用新版PIPELINE，旧算法键仅用于读取旧配置。
     * 长度上限仍取配置，但测地距离需要世界，生产应使用下面带世界的重载。
     */
    static List<StructureConnection> planPrimaryEdges(List<BlockPos> points, ModConfig cfg0) {
        return planPrimaryEdges(null, points, cfg0);
    }

    /**
     * 带世界的版本 —— {@code planningAlgorithm = PIPELINE} 需要它。
     *
     * <p>2026-11-13 加：测地距离规划器必须先采地形，而地形来自世界。
     * 真实规划缺少世界时明确失败；取消/采样失败也不转换为空集合或直线MST。</p>
     */
    static List<StructureConnection> planPrimaryEdges(ServerLevel level, List<BlockPos> points,
                                                      ModConfig cfg0) {
        NetworkPlanner planner = NetworkPlannerFactory.create(
                cfg0.planning().planningAlgorithm(), level);
        int maxEdge = cfg0.planning().planMaxEdgeLenBlocks();
        // 2026-11-13：旧 KNNPlanner 已删除（用户拍板「全用最新」）。
        // 工厂只产出 PipelinePlanner，这里不再需要 instanceof 分支。
        return planner.plan(points, maxEdge);
    }

    static long nanosToMillis(long nanos) {
        return Math.max(0L, nanos) / 1_000_000L;
    }

    static void collectStructurePointsInto(ServerLevel level, int minBlockX, int minBlockZ, int maxBlockX, int maxBlockZ, List<BlockPos> out, Set<Long> seenPos) {
        StructureIndexService.predictAndVerifyInRect(level, minBlockX, minBlockZ, maxBlockX, maxBlockZ);
        List<StructureInfo> cached = StructureFileStorage.queryRect(level, minBlockX, minBlockZ, maxBlockX, maxBlockZ);
        if (cached == null || cached.isEmpty()) return;
        for (StructureInfo info : cached) {
            if (info == null || info.pos() == null) continue;
            if (!isPlanningEndpointAllowed(level, info)) continue;
            BlockPos p = info.pos();
            int x = p.getX(), z = p.getZ();
            if (x < minBlockX || x > maxBlockX || z < minBlockZ || z > maxBlockZ) continue;
            BlockPos q = new BlockPos(x, 0, z);
            long key = PlanningUtils.pos2dKey(q);
            if (seenPos.add(key)) out.add(q);
        }
    }

    static boolean isPlanningEndpointAllowed(ServerLevel level, StructureInfo info) {
        return info != null && (StructureInfo.isVillageId(info.structureId())
                || isPlanningEndpointAllowed(level, info.pos()));
    }

    static boolean isPlanningEndpointAllowed(ServerLevel level, BlockPos pos) {
        if (level == null || pos == null) return false;
        BlockPos spawn = level.getSharedSpawnPos();
        return spawn != null && spawn.getX() == pos.getX() && spawn.getZ() == pos.getZ();
    }

    /** 筛选包含村庄或出生点的有效连接。 */


    static Set<Long> collectedEndpointKeys(ServerLevel level) {
        Set<Long> keep = new HashSet<>();
        if (level == null) return keep;
        BlockPos spawn = level.getSharedSpawnPos();
        if (spawn != null) {
            keep.add(PlanningUtils.pos2dKey(new BlockPos(spawn.getX(), 0, spawn.getZ())));
        }
        StructureFileStorage.StructureSnapshot snapshot =
                StructureFileStorage.getStructureSnapshot(level);
        if (snapshot != null && snapshot.locations() != null
                && snapshot.locations().structureInfos() != null) {
            for (StructureInfo info : snapshot.locations().structureInfos()) {
                if (info == null || info.pos() == null) continue;
                keep.add(PlanningUtils.pos2dKey(new BlockPos(info.pos().getX(), 0, info.pos().getZ())));
            }
        }
        return keep;
    }




    public static CompletableFuture<Void> initialPlanAsync(ServerLevel level) {
        if (level == null || !Level.OVERWORLD.equals(level.dimension())) return CompletableFuture.completedFuture(null);
        ModConfig cfg = ConfigService.get();
        int radiusChunks = Math.max(1, cfg.planning().initialPlanRadiusChunks());
        BlockPos spawn = level.getSharedSpawnPos();
        int cx = spawn.getX() >> 4;
        int cz = spawn.getZ() >> 4;
        int minX = (cx - radiusChunks) * 16;
        int maxX = (cx + radiusChunks) * 16;
        int minZ = (cz - radiusChunks) * 16;
        int maxZ = (cz + radiusChunks) * 16;
        // 开局在加载界面后使用专属线程池，运行期线程池继续服务玩家优先的后台工作。

        return AsyncPlanningOps.planRectAsync(
                level, minX, minZ, maxX, maxZ,
                ThreadPoolManager.TaskRole.INITIAL, false);
    }

    /** 只重规划未解决连接并共用一批地形，成功路线保持原路径。 */
    static CompletableFuture<Void> prepareLocalSnapshotsAndPaths(
            ServerLevel level,
            RoadTerrainPlanningPort.Result result,
            BlockPos samplingCenter,
            int samplingRadius) {
        CompletableFuture<Void> circle = CompletableFuture.completedFuture(null);
        if (samplingCenter != null && samplingRadius > 0 && result.paths().size() == 1) {
            StructureConnection connection = result.paths().keySet().iterator().next();
            circle = SnapshotOrchestrator.ensurePlanningSnapshotForCircleAsync(
                    level, connection, samplingCenter, samplingRadius);
        }
        return circle.thenCompose(ignored ->
                SnapshotOrchestrator.preparePlanningSnapshotsForPathsAsync(
                        level, result.paths(), ThreadPoolManager.TaskRole.INITIAL));
    }

    /** 与当前世界采样会话使用同一模式，避免缓存与后续读取的指纹不一致。 */
    static TerrainSamplingMode resultMode(ServerLevel level) {
        return TerrainSamplingSessions.forLevel(level).effectiveMode();
    }

    static LocalRouteSlice localRouteSlice(List<BlockPos> path, BlockPos center, int radius) {
        List<LocalRouteSlice> slices = localRouteSlices(path, center, radius);
        return slices.isEmpty() ? null : slices.getFirst();
    }

    /** 围绕冲突中心选择保留端点的局部路径切片。 */
    static List<LocalRouteSlice> localRouteSlices(List<BlockPos> path, BlockPos center, int radius) {
        if (path == null || path.size() < 3 || center == null) return List.of();
        int usableRadius = Math.max(8, radius - 8);
        long limit = (long) usableRadius * usableRadius;
        List<Integer> inside = new ArrayList<>();
        for (int index = 0; index < path.size(); index++) {
            BlockPos point = path.get(index);
            if (point != null && horizontalDistanceSquared(point, center) <= limit) inside.add(index);
        }
        if (inside.size() < 2) return List.of();
        List<int[]> runs = new ArrayList<>();
        int runStart = inside.getFirst();
        int previous = runStart;
        for (int index = 1; index < inside.size(); index++) {
            int current = inside.get(index);
            if (current != previous + 1) {
                runs.add(new int[]{runStart, previous});
                runStart = current;
            }
            previous = current;
        }
        runs.add(new int[]{runStart, previous});

        // 每段连续局部圆窗优先尝试靠近边界的站对，路径离开后再进入圆窗时分别切片。

        List<LocalRouteSlice> result = new ArrayList<>();
        for (int[] run : runs) {
            int first = run[0];
            int last = run[1];
            if (first == last || (first == 0 && last == path.size() - 1)) continue;
            int spread = Math.min(8, Math.max(1, last - first));
            for (int left = first; left <= Math.min(last - 1, first + spread); left++) {
                for (int right = Math.max(left + 1, last - spread); right <= last; right++) {
                    if (left == 0 && right == path.size() - 1) continue;
                    result.add(new LocalRouteSlice(left, right, List.copyOf(path.subList(left, right + 1))));
                }
            }
        }
        return List.copyOf(result);
    }

    static long horizontalDistanceSquared(BlockPos first, BlockPos second) {
        if (first == null || second == null) return Long.MAX_VALUE;
        long dx = (long) first.getX() - second.getX();
        long dz = (long) first.getZ() - second.getZ();
        return dx * dx + dz * dz;
    }

    static List<BlockPos> spliceRouteSlice(List<BlockPos> original, int start, int end,
                                                    List<BlockPos> replacement) {
        ArrayList<BlockPos> merged = new ArrayList<>(original.size() - (end - start + 1)
                + replacement.size());
        merged.addAll(original.subList(0, start));
        appendWithoutDuplicate(merged, replacement);
        for (BlockPos point : original.subList(end + 1, original.size())) {
            appendWithoutDuplicate(merged, List.of(point));
        }
        return List.copyOf(merged);
    }

    static void appendWithoutDuplicate(List<BlockPos> target, List<BlockPos> points) {
        for (BlockPos point : points) {
            if (point == null) continue;
            if (target.isEmpty() || !target.get(target.size() - 1).equals(point)) target.add(point);
        }
    }

    record LocalRouteSlice(int startIndex, int endIndex, List<BlockPos> path) {
        BlockPos start() { return path.getFirst(); }
        BlockPos end() { return path.getLast(); }
    }

    /** 按连续结构碰撞段提取窗口，避免长失败路把小修复变成百万格扫描。 */
    record LocalSamplingWindow(int[] bounds, BlockPos center, int radius) {
    }

}
