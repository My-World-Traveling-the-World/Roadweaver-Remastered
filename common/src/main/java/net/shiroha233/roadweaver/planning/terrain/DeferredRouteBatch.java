/* 文件职责：为缺稿批次选出需要共同求解的路线，并把同一份选择交给开局复核。 */
package net.shiroha233.roadweaver.planning.terrain;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.TerrainSamplingMode;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathlogic.construction.HugeTreeReservation;
import net.shiroha233.roadweaver.pathlogic.structures.ObstacleJudge;
import net.shiroha233.roadweaver.pathlogic.structures.PlanningSnapshot;
import net.shiroha233.roadweaver.pathlogic.structures.ProtectedGapEvaluator;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import net.shiroha233.roadweaver.planning.ConflictWindowOps;
import net.shiroha233.roadweaver.planning.path.PlannedJunctionPins;
import net.shiroha233.roadweaver.planning.path.PlannedPathCache;
import net.shiroha233.roadweaver.solverbridge.BandPathfinder;
import net.shiroha233.roadweaver.util.TaskFailures;

import net.shiroha233.roadweaver.planning.terrain.RoadTerrainPlanningPort.Bounds;
import net.shiroha233.roadweaver.planning.terrain.RoadTerrainPlanningPort.InitialSolvePass;
import net.shiroha233.roadweaver.planning.terrain.RoadTerrainPlanningPort.Request;
import net.shiroha233.roadweaver.planning.terrain.RoadTerrainPlanningPort.Result;

/** 独立旧稿只补查真实路径上的建筑。共桥、村口借道及其间接依赖仍一起交给两轮规划。 */
public final class DeferredRouteBatch {
    private final List<StructureConnection> tasks;
    private final Map<StructureConnection, PlannedPathCache.Draft> retained;
    private final Map<StructureConnection, PlanningSnapshot> protection;
    private final String config;
    private final long trees;

    private DeferredRouteBatch(Request request, Map<StructureConnection, PlannedPathCache.Draft> retained,
                               Map<StructureConnection, PlanningSnapshot> protection, long trees) {
        this.tasks = request.connections();
        this.retained = retained;
        this.protection = protection;
        this.config = CoarseCorridorPlanningAdapter.replayInputs(request.pathfinding());
        this.trees = trees;
    }

    /** 仅处理续建缺稿。自适应全网规划、局修、借道候补和整区精采仍按各自的采样范围执行。 */
    public static Request select(Request request) {
        var session = TerrainSamplingSessions.forLevel(request.level());
        if (request.initialSolvePass() == InitialSolvePass.SUPPLEMENT) return request;
        var previous = session.exchangeDeferred(null);
        if (session.effectiveMode() != TerrainSamplingMode.COARSE_CORRIDOR) return request;
        var tasks = request.connections();
        if (request.initialSolvePass() == InitialSolvePass.REPLAY) {
            if (previous == null || !previous.tasks.equals(tasks) || !previous.current(request, session)) return request;
            return subset(request, tasks.stream().filter(edge -> !previous.retained.containsKey(edge)).toList());
        }
        if (request.initialSolvePass() != InitialSolvePass.CAPTURE || tasks.size() < 2) return request;
        var level = request.level();
        var drafts = PlannedPathCache.drafts(level, tasks, session.effectiveMode(), request.pathfinding());
        if (drafts.isEmpty() || drafts.size() == tasks.size()) return request;
        var protection = new HashMap<StructureConnection, PlanningSnapshot>();
        var ready = new LinkedHashMap<StructureConnection, List<BlockPos>>();
        long trees = HugeTreeReservation.routingRevision();
        var rivers = StreamsReflowingCompat.openSession(level);
        drafts.forEach((edge, draft) -> {
            TaskFailures.throwIfInterrupted();
            var snapshot = snapshot(level, edge);
            if (PlannedJunctionPins.end(level, edge) != null || session.needsReview(edge, snapshot, trees, rivers)) return;
            if (ConfigService.routeSettings().structureAvoidanceEnabled() && (snapshot == PlanningSnapshot.EMPTY
                    || !snapshot.boxes().isEmpty() && ProtectedGapEvaluator.intersectsPreparedPath(level, edge, draft.path()))) return;
            if (blockedByTrees(level, edge, draft.path())) return;
            protection.put(edge, snapshot);
            ready.put(edge, draft.path());
        });
        int radius = CrossingNegotiation.shareRadius(request.pathfinding());
        var selected = affected(tasks, ready, radius);
        if (selected.size() == tasks.size()) return request;
        selected.forEach(drafts::remove);
        protection.keySet().retainAll(drafts.keySet());
        var reduced = subset(request, selected);
        TaskFailures.throwIfInterrupted();
        session.exchangeDeferred(new DeferredRouteBatch(request, drafts, protection, trees));
        return reduced;
    }

    private static Request subset(Request request, List<StructureConnection> selected) {
        var bounds = ConflictWindowOps.initialSamplingBounds(request.level(), selected);
        return new Request(request.level(), new Bounds(bounds[0], bounds[1], bounds[2], bounds[3]),
                selected, request.pathfinding(), null, 0, request.initialSolvePass());
    }

    private static PlanningSnapshot snapshot(ServerLevel level, StructureConnection edge) {
        try (var scope = StructureAvoidanceService.activatePlanningSnapshot(level, edge)) {
            return ObstacleJudge.activeRoutingSnapshot();
        }
    }

    private static boolean blockedByTrees(ServerLevel level, StructureConnection edge, List<BlockPos> path) {
        var area = Extent.of(edge, path);
        var mask = HugeTreeReservation.planningMask(level, area.minX, area.minZ, area.maxX, area.maxZ,
                ObstacleJudge.planningRoadRadius());
        if (mask.isEmpty()) return false;
        var start = path.getFirst();
        for (var end : path) {
            if (mask.intersects(start.getX(), start.getZ(), end.getX(), end.getZ())) return true;
            start = end;
        }
        return false;
    }

    private boolean current(Request request, TerrainSamplingSession session) {
        if (trees != HugeTreeReservation.routingRevision()
                || !config.equals(CoarseCorridorPlanningAdapter.replayInputs(request.pathfinding()))) return false;
        var level = request.level();
        var rivers = StreamsReflowingCompat.openSession(level);
        for (var entry : retained.entrySet()) {
            TaskFailures.throwIfInterrupted();
            var edge = entry.getKey();
            var current = snapshot(level, edge);
            if (entry.getValue().revision() != PlannedPathCache.revision(level, PlannedPathKey.of(edge))
                    || current == PlanningSnapshot.EMPTY && ConfigService.routeSettings().structureAvoidanceEnabled()
                    || !protection.get(edge).sameRoutingObstacles(current)
                    || session.needsReview(edge, current, trees, rivers)
                    || PlannedJunctionPins.end(level, edge) != null) return false;
        }
        return true;
    }

    /** 旧稿不重复登记。实际走廊仍须补查建筑，新增占地时下一轮重新协商。 */
    public static Result includeRetainedForSnapshots(ServerLevel level, Result result) {
        var batch = TerrainSamplingSessions.forLevel(level).deferred();
        if (batch == null) return result;
        var paths = new LinkedHashMap<StructureConnection, List<BlockPos>>();
        batch.retained.forEach((edge, draft) -> paths.put(edge, draft.path()));
        if (result != null) paths.putAll(result.paths());
        return new Result(TerrainSamplingMode.COARSE_CORRIDOR, paths);
    }

    /** 从缺稿边向外递推。保留原任务顺序，避免改变共桥主路的选择顺序。 */
    static List<StructureConnection> affected(List<StructureConnection> tasks,
            Map<StructureConnection, List<BlockPos>> reusable, int shareRadius) {
        var pending = new ArrayDeque<Extent>();
        var saved = new LinkedHashMap<StructureConnection, Extent>();
        for (var edge : tasks) {
            TaskFailures.throwIfInterrupted();
            var path = reusable.getOrDefault(edge, List.of());
            var extent = Extent.of(edge, path);
            if (path.size() < 2) pending.add(extent.searchArea(edge));
            else saved.put(edge, extent);
        }
        int reach = Math.max(shareRadius, RoadConstants.ROAD_SNAP_THRESHOLD);
        while (!pending.isEmpty() && !saved.isEmpty()) {
            TaskFailures.throwIfInterrupted();
            var source = pending.removeFirst();
            var iterator = saved.entrySet().iterator();
            while (iterator.hasNext()) {
                var neighbor = iterator.next();
                if (source.near(neighbor.getValue(), reach)) {
                    pending.addLast(neighbor.getValue().searchArea(neighbor.getKey()));
                    iterator.remove();
                }
            }
        }
        return tasks.stream().filter(edge -> !saved.containsKey(edge)).toList();
    }

    /** 已有草稿按端点和真实走线参与共桥与借道。只有被拉回重搜的路线才可能改道到宽走廊。 */
    private record Extent(int minX, int minZ, int maxX, int maxZ) {
        static Extent of(StructureConnection edge, List<BlockPos> path) {
            var a = edge.from();
            var b = edge.to();
            int minX = Math.min(a.getX(), b.getX()), minZ = Math.min(a.getZ(), b.getZ());
            int maxX = Math.max(a.getX(), b.getX()), maxZ = Math.max(a.getZ(), b.getZ());
            for (var point : path) {
                minX = Math.min(minX, point.getX());
                minZ = Math.min(minZ, point.getZ());
                maxX = Math.max(maxX, point.getX());
                maxZ = Math.max(maxZ, point.getZ());
            }
            return new Extent(minX, minZ, maxX, maxZ);
        }

        Extent searchArea(StructureConnection edge) {
            var a = edge.from();
            var b = edge.to();
            int padding = BandPathfinder.searchPadding(a, b, CoarseCorridorPlanningAdapter.RETRY_RADIUS);
            double r = Math.hypot((double) a.getX() - b.getX(), (double) a.getZ() - b.getZ()) / 2;
            double x = ((double) a.getX() + b.getX()) / 2;
            double z = ((double) a.getZ() + b.getZ()) / 2;
            return new Extent(Math.min(minX - padding, (int) Math.floor(x - r)),
                    Math.min(minZ - padding, (int) Math.floor(z - r)),
                    Math.max(maxX + padding, (int) Math.ceil(x + r)),
                    Math.max(maxZ + padding, (int) Math.ceil(z + r)));
        }

        boolean near(Extent other, int reach) {
            return minX <= other.maxX + reach && minZ <= other.maxZ + reach
                    && other.minX <= maxX + reach && other.minZ <= maxZ + reach;
        }
    }
}
