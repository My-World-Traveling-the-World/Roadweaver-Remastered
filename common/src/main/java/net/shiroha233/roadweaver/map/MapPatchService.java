/* 文件职责：地图增量补丁的生成与应用。 */
package net.shiroha233.roadweaver.map;

import net.minecraft.world.level.Level;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshotPatch;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.network.ServerMapPatchBridge;
import net.shiroha233.roadweaver.persistence.chunk.RoadSnapshot;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.core.model.CoordKeys;
import net.shiroha233.roadweaver.runtime.RoadLifecycle;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.util.TaskFailures;
import net.shiroha233.roadweaver.worldgen.road.RoadChunkPlanCompiler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * 地图局部更新发布服务。
 */
public final class MapPatchService {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");

    private MapPatchService() {}

    /** 同一批中的改线可能再次被替换。先按顺序结算二维连接，再按协议先删后加。 */
    public static final class ConnectionBatch {
        private final Map<PlannedPathKey, StructureConnection> updated = new LinkedHashMap<>();
        private final Map<PlannedPathKey, StructureConnection> removed = new LinkedHashMap<>();

        public void remove(StructureConnection connection) {
            var old = normalize(connection);
            var key = mapEdgeKey(old);
            updated.remove(key);
            removed.put(key, old);
        }

        public void add(StructureConnection connection) {
            var next = normalize(connection);
            updated.put(mapEdgeKey(next), next);
        }

        /** 改线可能与已有道路合并，也可能在同批互换端点。只回填本批涉及的平面边，状态沿用落盘结果。 */
        public void reconcile(List<StructureConnection> saved) {
            var affected = new LinkedHashSet<>(updated.keySet());
            affected.addAll(removed.keySet());
            updated.clear();
            for (var edge : saved) {
                var flat = normalize(edge);
                var key = mapEdgeKey(flat);
                if (affected.contains(key)) updated.put(key, flat);
            }
        }

        MapSnapshotPatch patch(ServerLevel level) {
            var endpoints = new LinkedHashSet<BlockPos>();
            for (var edge : updated.values()) {
                endpoints.add(edge.from());
                endpoints.add(edge.to());
            }
            var infos = new ArrayList<StructureInfo>(endpoints.size());
            for (var pos : endpoints) addEndpointInfo(level, pos, infos);
            var removedKeys = new ArrayList<Long>();
            for (var edge : removed.values()) removeOldParts(removedKeys, CoordKeys.edgeKey(edge.from(), edge.to()));
            return new MapSnapshotPatch(infos, collectSources(level, infos), List.copyOf(updated.values()),
                    List.of(), List.of(), List.copyOf(removed.values()), removedKeys);
        }

        public void publish(ServerLevel level, boolean includeRoads) {
            if (!isOverworld(level) || RoadLifecycle.isStopping()) return;
            var patch = patch(level);
            broadcast(level, patch);
            if (!includeRoads) return;
            var completed = patch.connections().stream().filter(edge -> edge.status() == ConnectionStatus.COMPLETED
                    || edge.status() == ConnectionStatus.PROTECTED_GAP).toList();
            if (!completed.isEmpty()) publishRoadsForConnectionsAsync(level, completed);
        }
    }

    public static void publishConnection(ServerLevel level, StructureConnection connection) {
        if (!isOverworld(level) || connection == null) return;
        var batch = new ConnectionBatch();
        batch.add(connection);
        batch.publish(level, false);
    }

    public static void publishStructures(ServerLevel level, List<StructureInfo> structures) {
        if (level == null || structures == null || structures.isEmpty()) return;
        ArrayList<StructureInfo> normalized = new ArrayList<>(structures.size());
        for (StructureInfo info : structures) {
            if (info == null || info.pos() == null || !StructureInfo.isKnownId(info.structureId())) continue;
            normalized.add(new StructureInfo(normalize(info.pos()), info.structureId()));
        }
        if (normalized.isEmpty()) return;
        broadcast(level, new MapSnapshotPatch(normalized, collectSources(level, normalized), List.of(), List.of(), List.of()));
    }

    public static void publishConnectionStatus(ServerLevel level, StructureConnection connection, ConnectionStatus status) {
        if (connection == null || status == null) return;
        publishConnection(level, new StructureConnection(connection.from(), connection.to(), status));
    }

    public static void publishConnectionReplacement(ServerLevel level,
                                                    StructureConnection removed,
                                                    StructureConnection replacement) {
        if (!isOverworld(level) || removed == null || replacement == null) return;
        var batch = new ConnectionBatch();
        batch.remove(removed);
        batch.add(replacement);
        batch.publish(level, false);
    }

    public static void publishConnectionRemoval(ServerLevel level, StructureConnection removed) {
        if (!isOverworld(level) || removed == null) return;
        var batch = new ConnectionBatch();
        batch.remove(removed);
        batch.publish(level, false);
    }

    public static void publishRoadForConnectionAsync(ServerLevel level, StructureConnection connection) {
        if (!isOverworld(level) || connection == null || RoadLifecycle.isStopping()) return;
        publishRoadsForConnectionsAsync(level, List.of(connection));
    }

    private static void publishRoadsForConnectionsAsync(ServerLevel level, List<StructureConnection> connections) {
        long epoch = ThreadPoolManager.currentEpoch();
        ThreadPoolManager.supplyAsync(ThreadPoolManager.TaskRole.MAP_READ, () ->
                        buildRoadPatch(RoadShardStorage.constructionSnapshot(level), connections))
                .thenAccept(patch -> {
                    if (ThreadPoolManager.isEpoch(epoch)) broadcast(level, patch);
                })
                .exceptionally(failure -> {
                    if (ThreadPoolManager.isEpoch(epoch) && !RoadLifecycle.isStopping()) {
                        LOGGER.warn("【异步地图补丁发布失败】 " + "RoadWeaver could not publish an asynchronous road map patch", failure);
                    }
                    return null;
                });
    }

    public static void publishRoads(ServerLevel level, List<RoadData> roads) {
        if (!isOverworld(level) || roads == null || roads.isEmpty() || RoadLifecycle.isStopping()) return;
        ArrayList<MapSnapshotPatch.RoadPolylinePatch> roadPatches = new ArrayList<>();
        ArrayList<Long> removedKeys = new ArrayList<>();
        List<RoadData> normalized = RoadChunkPlanCompiler.normalizeForPhysicalOwnership(roads);
        for (RoadData road : normalized) {
            if (road == null || !road.hasOwnerPair()) continue;
            long edgeKey = CoordKeys.edgeKey(road.ownerA2dKey(), road.ownerB2dKey());
            removeOldParts(removedKeys, edgeKey);
            appendRoad(roadPatches, road, edgeKey);
        }
        if (!roadPatches.isEmpty() || !removedKeys.isEmpty()) {
            broadcast(level, new MapSnapshotPatch(List.of(), Map.of(), List.of(), roadPatches,
                    List.of(), List.of(), removedKeys));
        }
    }

    private static void broadcast(ServerLevel level, MapSnapshotPatch patch) {
        if (level == null || patch == null || patch.isEmpty() || RoadLifecycle.isStopping()) return;
        long epoch = ThreadPoolManager.currentEpoch();
        var server = level.getServer();
        if (server != null) {
            server.execute(() -> {
                if (ThreadPoolManager.isEpoch(epoch) && !RoadLifecycle.isStopping()) {
                    ServerMapPatchBridge.broadcast(level, level.dimension().location(), patch);
                }
            });
        } else {
            if (ThreadPoolManager.isEpoch(epoch)) {
                ServerMapPatchBridge.broadcast(level, level.dimension().location(), patch);
            }
        }
    }

    /** 同批共用一份完整存储快照。逐边保留原邻域，复用路段要连同旧主路一起判断。 */
    static MapSnapshotPatch buildRoadPatch(RoadSnapshot snapshot, List<StructureConnection> connections) {
        if (snapshot == null) return MapSnapshotPatch.empty();
        var roadPatches = new ArrayList<MapSnapshotPatch.RoadPolylinePatch>();
        var removedKeys = new ArrayList<Long>();
        List<RoadData> previous = List.of(), normalized = List.of();
        for (var connection : connections) {
            TaskFailures.throwIfInterrupted();
            var from = connection.from();
            var to = connection.to();
            long edgeKey = CoordKeys.edgeKey(from, to);
            // 整条路线被共用时仍清除客户端的旧折线。
            removeOldParts(removedKeys, edgeKey);
            var roads = snapshot.queryRect(Math.min(from.getX(), to.getX()) - 256,
                    Math.min(from.getZ(), to.getZ()) - 256, Math.max(from.getX(), to.getX()) + 256,
                    Math.max(from.getZ(), to.getZ()) + 256);
            // 邻近边常命中完全相同的一组道路。快照固定了对象和顺序，只保留上一次结果。
            if (!roads.equals(previous)) {
                normalized = RoadChunkPlanCompiler.normalizeForPhysicalOwnership(roads);
                previous = roads;
            }
            for (var road : normalized) {
                if (road.hasOwnerPair() && CoordKeys.edgeKey(road.ownerA2dKey(), road.ownerB2dKey()) == edgeKey) {
                    appendRoad(roadPatches, road, edgeKey);
                }
            }
        }
        return new MapSnapshotPatch(List.of(), Map.of(), List.of(), roadPatches,
                List.of(), List.of(), removedKeys);
    }

    private static void appendRoad(List<MapSnapshotPatch.RoadPolylinePatch> roads, RoadData road, long edgeKey) {
        int part = 0;
        for (var polyline : RoadMapGeometry.visiblePolylines(road)) {
            if (polyline.size() < 2) continue;
            roads.add(new MapSnapshotPatch.RoadPolylinePatch(MapSnapshotPatch.RoadPolylinePatch.partKey(edgeKey, part), polyline));
            part++;
        }
    }

    private static void removeOldParts(List<Long> keys, long edgeKey) {
        // 旧客户端依赖逐键删除。新版另按实际收到的分段数清理任意长度的路线。
        for (int part = 0; part <= 16; part++) keys.add(MapSnapshotPatch.RoadPolylinePatch.partKey(edgeKey, part));
    }

    private static void addEndpointInfo(ServerLevel level, BlockPos endpoint, List<StructureInfo> out) {
        if (endpoint == null) return;
        int x = endpoint.getX();
        int z = endpoint.getZ();
        for (StructureInfo info : StructureFileStorage.queryRect(level, x, z, x, z)) {
            if (info == null || info.pos() == null || !StructureInfo.isKnownId(info.structureId())) continue;
            out.add(new StructureInfo(info.pos().immutable(), info.structureId()));
            return;
        }
    }

    /** 连接表按平面端点标识逻辑边，输出仍携带本次提交的真实高度。 */
    private static PlannedPathKey mapEdgeKey(StructureConnection edge) {
        return PlannedPathKey.of(edge.from().atY(0), edge.to().atY(0));
    }

    private static StructureConnection normalize(StructureConnection connection) {
        return new StructureConnection(
                normalize(connection.from()),
                normalize(connection.to()),
                connection.status());
    }

    private static BlockPos normalize(BlockPos pos) {
        return pos.immutable();
    }

    private static boolean isOverworld(ServerLevel level) {
        return level != null && Level.OVERWORLD.equals(level.dimension());
    }

    private static Map<BlockPos, Integer> collectSources(ServerLevel level, List<StructureInfo> structures) {
        if (level == null || structures == null || structures.isEmpty()) return Map.of();
        StructureFileStorage.StructureSnapshot snapshot = StructureFileStorage.getStructureSnapshot(level);
        LinkedHashMap<BlockPos, Integer> sources = new LinkedHashMap<>();
        for (StructureInfo info : structures) {
            if (info == null || info.pos() == null) continue;
            BlockPos pos = normalize(info.pos());
            sources.put(pos, snapshot.sourceAt(pos));
        }
        return sources;
    }
}
