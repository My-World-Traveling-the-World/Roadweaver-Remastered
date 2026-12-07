/* 文件职责：规划范围计算 —— 候选边界扩展、边长上限、矩形相交判定。 */
package net.shiroha233.roadweaver.planning;

import static net.shiroha233.roadweaver.pathlogic.structures.SnapshotOrchestrator.*;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.map.MapPatchService;
import net.shiroha233.roadweaver.persistence.WorldDataProvider;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.config.sub.TerrainSamplingMode;
import net.shiroha233.roadweaver.planning.path.PlannedPathCache;
import net.shiroha233.roadweaver.planning.path.PlannedPathKey;
import net.shiroha233.roadweaver.planning.path.SharedEndpointPathReuse;
import net.shiroha233.roadweaver.planning.terrain.RoadTerrainPlanningPort;
import net.shiroha233.roadweaver.planning.terrain.AutomaticPlanningSamplingActivities;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.util.ComputeService;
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

    /**
     * 0.8.421：候选矩形外扩量跟随「主连边长度上限」。读不到配置（离线/测试环境）时
     * 回落到出厂常量，保证任何调用时机都不会因配置缺失而抛异常。
     */
    public static int configuredPlanMaxEdgeLenBlocks() {
        try {
            return ConfigService.get().planning().planMaxEdgeLenBlocks();
        } catch (Throwable ignored) {
            return RoadConstants.DEFAULT_PLAN_MAX_EDGE_LEN_BLOCKS;
        }
    }

    public static boolean edgeTouchesRect(
            StructureConnection connection,
            int minBlockX,
            int minBlockZ,
            int maxBlockX,
            int maxBlockZ) {
        return connection != null && (inRect2d(
                connection.from(), minBlockX, minBlockZ, maxBlockX, maxBlockZ)
                || inRect2d(connection.to(), minBlockX, minBlockZ, maxBlockX, maxBlockZ));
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
        if (level == null || incoming == null || incoming.isEmpty() || !ThreadPoolManager.isEpoch(epoch)) {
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
                if (ThreadPoolManager.isEpoch(epoch)) {
                    WorldDataProvider provider = WorldDataProvider.getInstance();
                    List<StructureConnection> existing = provider.getStructureConnections(level);
                    ConnectionTopologyReconciler.Result reconciled =
                            ConnectionTopologyReconciler.reconcile(existing, snapshot);
                    if (reconciled.changed()) {
                        provider.setStructureConnections(level, reconciled.connections());
                        publishTopologyChanges(level, reconciled);
                    }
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
            MapPatchService.publishConnectionRemoval(level, removed);
            RoadPlanningService.LOGGER.info("【已移除冗余待处理拓扑边】 " + "RoadWeaver pruned redundant pending topology edge: {} -> {} status={}",
                    removed.from(), removed.to(), removed.status());
        }
        for (StructureConnection added : result.added()) {
            MapPatchService.publishConnection(level, added);
        }
    }

    public static void planRoadTerrain(ServerLevel level,
                                        int minBlockX,
                                        int minBlockZ,
                                        int maxBlockX,
                                        int maxBlockZ,
                                        List<StructureConnection> connections) {
        if (level == null || connections == null || connections.isEmpty()) return;
        ModConfig config = ConfigService.get();
        TerrainSamplingMode mode = config.planning().terrainSamplingMode();
        if (mode == null || mode == TerrainSamplingMode.LEGACY_DIRECT) {
            return;
        }
        long epoch = ThreadPoolManager.currentEpoch();
        ComputeService.supplyAsync(() -> planRoadTerrainWithPreparedSnapshots(
                        level, minBlockX, minBlockZ, maxBlockX, maxBlockZ, connections, epoch))
                .thenCompose(result -> result == null || result.paths().isEmpty()
                                || !ThreadPoolManager.isEpoch(epoch)
                        ? CompletableFuture.completedFuture(null)
                        : preparePlanningSnapshotsForPathsAsync(
                                level, result.paths()))
                .exceptionally(failure -> {
                    if (ThreadPoolManager.isEpoch(epoch)) {
                        RoadPlanningService.LOGGER.error("【地形或路径走廊结构准备失败】 " + "RoadWeaver terrain or path-corridor structure preparation failed", failure);
                    }
                    return null;
                });
    }

    public static RoadTerrainPlanningPort.Result planRoadTerrainWithPreparedSnapshots(
                                                              ServerLevel level,
                                                              int minBlockX,
                                                              int minBlockZ,
                                                              int maxBlockX,
                                                              int maxBlockZ,
                                                              List<StructureConnection> connections,
                                                              long epoch) {
        return planRoadTerrainWithPreparedSnapshots(level, minBlockX, minBlockZ, maxBlockX, maxBlockZ,
                connections, epoch, null, false);
    }

    /**
     * 复用已准备的快照规划地形，并完成过滤、端点共享和缓存交付。
     *
     * @param partsOut 可选，长度 ≥2 的 long[]：{@code [0]=coreNanos}（{@code TERRAIN_PLANNING.plan} 本体）、
     *                 {@code [1]=tailNanos}（过滤 + 共享端点复用 + 缓存登记）。0.9.038 只读观测。
     */
    public static RoadTerrainPlanningPort.Result planRoadTerrainWithPreparedSnapshots(
                                                              ServerLevel level,
                                                              int minBlockX,
                                                              int minBlockZ,
                                                              int maxBlockX,
                                                              int maxBlockZ,
                                                              List<StructureConnection> connections,
                                                              long epoch,
                                                              long[] partsOut,
                                                              boolean captureInitialSolve) {
        if (level == null || connections == null || connections.isEmpty()
                || !ThreadPoolManager.isEpoch(epoch)) return null;
        ModConfig config = ConfigService.get();
        TerrainSamplingMode mode = config.planning().terrainSamplingMode();
        if (mode == null || mode == TerrainSamplingMode.LEGACY_DIRECT) return null;
        RoadTerrainPlanningPort.Request request = new RoadTerrainPlanningPort.Request(
                level,
                new RoadTerrainPlanningPort.Bounds(minBlockX, minBlockZ, maxBlockX, maxBlockZ),
                connections,
                config.pathfindingCost(), null, 0,
                captureInitialSolve ? RoadTerrainPlanningPort.InitialSolvePass.CAPTURE
                        : RoadTerrainPlanningPort.InitialSolvePass.NONE);
        long phaseStartedAt = System.nanoTime();
        RoadTerrainPlanningPort.Result result = RoadPlanningService.TERRAIN_PLANNING.plan(request);
        if (partsOut != null && partsOut.length > 0) {
            partsOut[0] = System.nanoTime() - phaseStartedAt;
        }
        if (!ThreadPoolManager.isEpoch(epoch)) return null;
        long tailStartedAt = System.nanoTime();
        result = filterSuppressedPaths(level, result);
        if (result != null && !result.paths().isEmpty()) {
            result = SharedEndpointPathReuse.reuseSharedEndpointTails(
                    level, result, config.pathfindingCost().effectivePathGridStep());
            PlannedPathCache.register(level, result.mode(), config.pathfindingCost(), result.paths());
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
        AutomaticPlanningSamplingActivities.clearAll();
    }
}
