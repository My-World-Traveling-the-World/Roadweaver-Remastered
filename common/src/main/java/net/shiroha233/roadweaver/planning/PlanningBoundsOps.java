/* 文件职责：计算规划边界，交付区域地形草稿并在服务器线程发布拓扑变化。 */
package net.shiroha233.roadweaver.planning;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.map.MapPatchService;
import net.shiroha233.roadweaver.persistence.WorldDataProvider;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.planning.path.PlannedPathCache;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.planning.path.SharedEndpointPathReuse;
import net.shiroha233.roadweaver.planning.terrain.DeferredRouteBatch;
import net.shiroha233.roadweaver.planning.terrain.RoadTerrainPlanningPort;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import java.util.*;
import java.util.concurrent.CompletableFuture;

/** 管理规划边界、范围标记与生命周期重置。 */
public final class PlanningBoundsOps {
    public static boolean containsAllPaths(
            List<StructureConnection> connections,
            Map<StructureConnection, List<BlockPos>> paths) {
        if (connections == null || connections.isEmpty()) return true;
        if (paths == null || paths.isEmpty()) return false;
        Set<PlannedPathKey> available = new HashSet<>();
        for (Map.Entry<StructureConnection, List<BlockPos>> entry : paths.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null && !entry.getValue().isEmpty()) {
                available.add(PlannedPathKey.of(entry.getKey()));
            }
        }
        for (StructureConnection connection : connections) {
            if (connection != null && !available.contains(PlannedPathKey.of(connection))) return false;
        }
        return true;
    }

    public static int[] expandedRuntimeCandidateBounds(
            int minBlockX,
            int minBlockZ,
            int maxBlockX,
            int maxBlockZ) {
        int[] normalized = normalizedBounds(minBlockX, minBlockZ, maxBlockX, maxBlockZ);
        int padding = configuredPlanMaxEdgeLenBlocks();
        return new int[]{
                saturatingAdd(normalized[0], -padding),
                saturatingAdd(normalized[1], -padding),
                saturatingAdd(normalized[2], padding),
                saturatingAdd(normalized[3], padding)
        };
    }

    /** 候选矩形外扩量使用当前主连边长度上限。 */
    public static int configuredPlanMaxEdgeLenBlocks() {
        return ConfigService.get().planning().planMaxEdgeLenBlocks();
    }

    public static boolean edgeTouchesRect(
            StructureConnection connection,
            int minBlockX,
            int minBlockZ,
            int maxBlockX,
            int maxBlockZ) {
        if (connection == null) return false;
        double x = connection.from().getX();
        double z = connection.from().getZ();
        double dx = (double) connection.to().getX() - x;
        double dz = (double) connection.to().getZ() - z;
        double enter = 0;
        double exit = 1;
        if (dx == 0) {
            if (x < minBlockX || x > maxBlockX) return false;
        } else {
            double first = (minBlockX - x) / dx;
            double second = (maxBlockX - x) / dx;
            if (first > second) {
                double swap = first;
                first = second;
                second = swap;
            }
            enter = Math.max(enter, first);
            exit = Math.min(exit, second);
            if (enter > exit) return false;
        }
        if (dz == 0) return z >= minBlockZ && z <= maxBlockZ;
        double first = (minBlockZ - z) / dz;
        double second = (maxBlockZ - z) / dz;
        if (first > second) {
            double swap = first;
            first = second;
            second = swap;
        }
        return Math.max(enter, first) <= Math.min(exit, second);
    }

    public static int[] boundsIncludingConnections(
            int minBlockX,
            int minBlockZ,
            int maxBlockX,
            int maxBlockZ,
            List<StructureConnection> connections) {
        int[] bounds = normalizedBounds(minBlockX, minBlockZ, maxBlockX, maxBlockZ);
        if (connections == null) return bounds;
        for (StructureConnection connection : connections) {
            if (connection == null) continue;
            BlockPos from = connection.from();
            BlockPos to = connection.to();
            if (from != null) {
                bounds[0] = Math.min(bounds[0], from.getX());
                bounds[1] = Math.min(bounds[1], from.getZ());
                bounds[2] = Math.max(bounds[2], from.getX());
                bounds[3] = Math.max(bounds[3], from.getZ());
            }
            if (to != null) {
                bounds[0] = Math.min(bounds[0], to.getX());
                bounds[1] = Math.min(bounds[1], to.getZ());
                bounds[2] = Math.max(bounds[2], to.getX());
                bounds[3] = Math.max(bounds[3], to.getZ());
            }
        }
        return bounds;
    }

    public static int[] normalizedBounds(int minX, int minZ, int maxX, int maxZ) {
        return new int[]{Math.min(minX, maxX), Math.min(minZ, maxZ),
                Math.max(minX, maxX), Math.max(minZ, maxZ)};
    }

    public static int saturatingAdd(int value, int delta) {
        long result = (long) value + delta;
        return result < Integer.MIN_VALUE ? Integer.MIN_VALUE
                : result > Integer.MAX_VALUE ? Integer.MAX_VALUE
                : (int) result;
    }

    public static CompletableFuture<Void> publishIncomingConnectionsAsync(
            ServerLevel level, long epoch, List<StructureConnection> incoming) {
        ThreadPoolManager.requireCurrentEpoch(epoch);
        if (level == null || incoming == null || incoming.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        var server = level.getServer();
        if (server == null) return CompletableFuture.completedFuture(null);
        final List<StructureConnection> snapshot = List.copyOf(
                StructureFileStorage.filterSuppressedConnections(level, incoming));
        if (snapshot.isEmpty()) return CompletableFuture.completedFuture(null);
        CompletableFuture<Void> published = new CompletableFuture<>();
        Runnable task = () -> {
            try {
                ThreadPoolManager.requireCurrentEpoch(epoch);
                WorldDataProvider provider = WorldDataProvider.getInstance();
                List<StructureConnection> existing = provider.getStructureConnections(level);
                ConnectionTopologyReconciler.Result reconciled =
                        ConnectionTopologyReconciler.reconcile(level, existing, snapshot);
                if (reconciled.changed()) {
                    provider.setStructureConnections(level, reconciled.connections());
                    publishTopologyChanges(level, reconciled);
                }
                published.complete(null);
            } catch (Throwable failure) {
                published.completeExceptionally(failure);
            }
        };
        if (server.isSameThread()) task.run();
        else server.execute(task);
        return published;
    }

    public static void publishTopologyChanges(ServerLevel level,
                                               ConnectionTopologyReconciler.Result result) {
        if (level == null || result == null) return;
        for (StructureConnection removed : result.removed()) {
            RoadPlanningService.LOGGER.info("【已移除冗余待处理拓扑边】 " + "RoadWeaver pruned redundant pending topology edge: {} -> {} status={}",
                    removed.from(), removed.to(), removed.status());
        }
        if (level.players().isEmpty()) return;
        var patches = new MapPatchService.ConnectionBatch();
        result.removed().forEach(patches::remove);
        result.added().forEach(patches::add);
        patches.publish(level, false);
    }

    /** 兼容按矩形坐标调用的外部入口，仓内批次直接传入已冻结的规划请求。 */
    public static RoadTerrainPlanningPort.Result planRoadTerrainWithPreparedSnapshots(
            ServerLevel level, int minX, int minZ, int maxX, int maxZ,
            List<StructureConnection> connections, long epoch) {
        return planRoadTerrainWithPreparedSnapshots(level, minX, minZ, maxX, maxZ, connections, epoch, null, false);
    }

    public static RoadTerrainPlanningPort.Result planRoadTerrainWithPreparedSnapshots(
            ServerLevel level, int minX, int minZ, int maxX, int maxZ,
            List<StructureConnection> connections, long epoch, long[] partsOut, boolean captureInitialSolve) {
        ThreadPoolManager.requireCurrentEpoch(epoch);
        if (level == null || connections == null || connections.isEmpty()) return null;
        var settings = ConfigService.captureRouteSettings();
        var request = new RoadTerrainPlanningPort.Request(level, new RoadTerrainPlanningPort.Bounds(minX, minZ, maxX, maxZ),
                connections, settings.pathfindingCost(), null, 0,
                captureInitialSolve ? RoadTerrainPlanningPort.InitialSolvePass.CAPTURE
                        : RoadTerrainPlanningPort.InitialSolvePass.NONE);
        return planRoadTerrainWithPreparedSnapshots(request, settings, epoch, partsOut);
    }

    /**
     * 开局精修和扩域共用已准备的结构快照，求解后再次确认纪元，再交付仍允许生成的草稿。
     * @param partsOut 可选耗时，前两项依次为求解和交付所用的纳秒数。
     */
    static RoadTerrainPlanningPort.Result planRoadTerrainWithPreparedSnapshots(
            RoadTerrainPlanningPort.Request request, ModConfig settings, long epoch, long[] partsOut) {
        return planRoadTerrainWithPreparedSnapshots(request, settings, epoch, partsOut, RoadPlanningService.TERRAIN_PLANNING);
    }

    static RoadTerrainPlanningPort.Result planRoadTerrainWithPreparedSnapshots(
            RoadTerrainPlanningPort.Request request, ModConfig settings, long epoch, long[] partsOut,
            RoadTerrainPlanningPort planner) {
        // 登记路径时仍要使用求解时的路宽、坡限和桥涵设置。菜单可能已发布另一份配置。
        try (var scope = ConfigService.useRouteSettings(settings)) {
            return planAndRegister(request, epoch, partsOut, planner);
        }
    }

    private static RoadTerrainPlanningPort.Result planAndRegister(
            RoadTerrainPlanningPort.Request request, long epoch, long[] partsOut, RoadTerrainPlanningPort planner) {
        ThreadPoolManager.requireCurrentEpoch(epoch);
        if (request.connections().isEmpty()) return null;
        long phaseStartedAt = partsOut == null ? 0 : System.nanoTime();
        RoadTerrainPlanningPort.Result result = planner.plan(request);
        if (partsOut != null && partsOut.length > 0) {
            partsOut[0] = System.nanoTime() - phaseStartedAt;
        }
        ThreadPoolManager.requireCurrentEpoch(epoch);
        long tailStartedAt = partsOut == null ? 0 : System.nanoTime();
        ServerLevel level = request.level();
        result = filterSuppressedPaths(level, result);
        if (result != null && !result.paths().isEmpty()) {
            result = SharedEndpointPathReuse.reuseSharedEndpointTails(
                    level, result, request.pathfinding().effectivePathGridStep());
            PlannedPathCache.register(level, result.mode(), request.pathfinding(), result.paths());
            if (request.initialSolvePass() == RoadTerrainPlanningPort.InitialSolvePass.CAPTURE) {
                DeferredRouteBatch.published(request, result);
            }
        }
        if (partsOut != null && partsOut.length > 1) {
            partsOut[1] = System.nanoTime() - tailStartedAt;
        }
        return result;
    }

    public static RoadTerrainPlanningPort.Result filterSuppressedPaths(
            ServerLevel level, RoadTerrainPlanningPort.Result result) {
        if (result == null || result.paths() == null || result.paths().isEmpty()) return result;
        List<StructureConnection> allowedConnections = StructureFileStorage.filterSuppressedConnections(
                level, new ArrayList<>(result.paths().keySet()));
        Set<PlannedPathKey> allowedKeys = new HashSet<>();
        for (StructureConnection connection : allowedConnections) {
            allowedKeys.add(PlannedPathKey.of(connection));
        }
        Map<StructureConnection, List<BlockPos>> allowed = new LinkedHashMap<>();
        for (Map.Entry<StructureConnection, List<BlockPos>> entry : result.paths().entrySet()) {
            StructureConnection connection = entry.getKey();
            if (connection != null && allowedKeys.contains(PlannedPathKey.of(connection))) {
                allowed.put(connection, entry.getValue());
            }
        }
        return new RoadTerrainPlanningPort.Result(result.mode(), allowed);
    }

    public static ArrayList<BlockPos> collectComponentPoints(List<BlockPos> seed,
                                                              List<StructureConnection> existingInRect,
                                                              List<StructureConnection> incomingEdges) {
        ArrayList<BlockPos> out = new ArrayList<>();
        HashSet<Long> seen = new HashSet<>();
        if (seed != null) {
            for (BlockPos p : seed) addUnique2d(out, seen, p);
        }
        if (existingInRect != null) {
            for (StructureConnection c : existingInRect) {
                if (c == null) continue;
                addUnique2d(out, seen, c.from());
                addUnique2d(out, seen, c.to());
            }
        }
        if (incomingEdges != null) {
            for (StructureConnection c : incomingEdges) {
                if (c == null) continue;
                addUnique2d(out, seen, c.from());
                addUnique2d(out, seen, c.to());
            }
        }
        return out;
    }

    public static void addUnique2d(List<BlockPos> out, Set<Long> seen, BlockPos p) {
        if (p == null) return;
        BlockPos q = new BlockPos(p.getX(), 0, p.getZ());
        long k = PlanningUtils.pos2dKey(q);
        if (seen.add(k)) out.add(q);
    }

    public static boolean inRect2d(BlockPos p, int minX, int minZ, int maxX, int maxZ) {
        if (p == null) return false;
        int x = p.getX();
        int z = p.getZ();
        return x >= minX && x <= maxX && z >= minZ && z <= maxZ;
    }

    public static int floorDiv(int a, int b) {
        int r = a / b;
        if ((a ^ b) < 0 && (r * b != a)) r--;
        return r;
    }

    public static Set<Long> getPlannedTiles(ServerLevel level) {
        Set<Long> s = WorldDataProvider.getInstance().getPlannedTileKeys(level);
        return s == null ? Set.of() : Set.copyOf(s);
    }

    public static Map<Long, Long> getPlannedTileCenters(ServerLevel level) {
        Map<Long, Long> m = WorldDataProvider.getInstance().getPlannedTileCenters(level);
        if (m == null || m.isEmpty()) return Map.of();
        return Map.copyOf(m);
    }

    public static int getStrideTileSizeChunks() {
        ModConfig cfg = ConfigService.get();
        int stride = Math.max(1, cfg.planning().dynamicPlanStrideChunks());
        return Math.max(RoadConstants.PLAN_TILE_MIN, Math.min(RoadConstants.PLAN_TILE_MAX, stride));
    }

    public static int getDynamicPlanRadiusChunks() {
        ModConfig cfg = ConfigService.get();
        return Math.max(1, cfg.planning().dynamicPlanRadiusChunks());
    }

    public static void resetAll() {
        PlanningWorkState.clearAll();

    }
}
