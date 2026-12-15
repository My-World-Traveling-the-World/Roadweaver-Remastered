/* 文件职责：客户端地图快照的本地存储与增量维护。 */
package net.shiroha233.roadweaver.client.map.data;

import net.shiroha233.roadweaver.map.snapshot.MapRequestRect;

import net.shiroha233.roadweaver.map.snapshot.MapSnapshot;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshotPatch;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.map.snapshot.MapLoadPhase;
import net.shiroha233.roadweaver.client.map.MapViewportController;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.core.model.CoordKeys;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshotPatch.RoadPolylinePatch;
import net.shiroha233.roadweaver.map.search.MapStructureSource;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 客户端地图数据仓库。
 *
 * 负责把多次视口请求返回的数据沉淀为一个可复用快照，并记录每个加载阶段已经覆盖的区域。
 */
public final class MapSnapshotStore {
    private final LinkedHashMap<Long, BlockPos> structuresByPos = new LinkedHashMap<>();
    private final LinkedHashMap<Long, String> structureNamesByPos = new LinkedHashMap<>();
    private final LinkedHashMap<Long, Integer> structureSourcesByPos = new LinkedHashMap<>();
    private final LinkedHashMap<ConnectionKey, StructureConnection> connectionsByKey = new LinkedHashMap<>();
    private final LinkedHashMap<Long, MapSnapshotPatch.RoadPolylinePatch> roadsByKey = new LinkedHashMap<>();
    private final Map<Long, Set<Long>> partsByEdge = new HashMap<>();
    private final Map<Long, Long> edgeByPart = new HashMap<>();
    private long currentEdge;
    private int currentPart = -1;
    private final EnumMap<MapLoadPhase, List<MapRequestRect>> loadedRects = new EnumMap<>(MapLoadPhase.class);
    private final MapSnapshotPatch.Assembly patchAssembly = new MapSnapshotPatch.Assembly();
    private MapSnapshot cachedSnapshot;

    public MapSnapshotStore() {
        for (MapLoadPhase phase : MapLoadPhase.values()) {
            loadedRects.put(phase, new ArrayList<>());
        }
    }

    public static MapSnapshotStore fromSnapshot(MapSnapshot snapshot) {
        MapSnapshotStore store = new MapSnapshotStore();
        store.mergeData(snapshot);
        return store;
    }

    public synchronized void merge(MapLoadPhase phase,
                                   MapRequestRect loadedRect,
                                   MapSnapshot snapshot) {
        // 阶段响应覆盖请求矩形；应用服务端快照前清除此区域旧缓存，补回地图关闭时遗漏的补丁。

        clearPhaseData(phase, loadedRect);
        mergeData(snapshot);
        markLoaded(phase, loadedRect);
    }

    /** 随存档和维度隔离，关掉地图后仍可接收同一批增量。 */
    public synchronized MapSnapshotPatch assemblePatch(MapSnapshotPatch.Part part) {
        return patchAssembly.accept(part);
    }

    /** 丢失的分包可能含任何图层；保留旧图显示，下一次视口查询重新确认覆盖范围。 */
    public synchronized boolean retryIncompletePatch(long nowMs) {
        if (!patchAssembly.takeRefreshRequest(nowMs)) return false;
        invalidateAllLoadedRects();
        return true;
    }

    public synchronized void apply(MapSnapshotPatch patch) {
        if (patch == null) return;
        patchAssembly.discard();
        cachedSnapshot = null;
        mergeStructureInfos(patch.structures(), patch.structureSources());
        removeConnections(patch.removedConnections());
        removeRoadPatches(patch.removedRoadKeys());
        replaceConnections(patch.connections());
        mergeRoadPatches(patch.roads());
        for (MapSnapshotPatch.LoadedRect loadedRect : patch.loadedRects()) {
            if (loadedRect != null) {
                markLoaded(loadedRect.phase(), loadedRect.rect());
            }
        }
    }

    /** 道路按请求区域重新生成。结构点和规划连线不受施工缺口影响。 */
    public synchronized void clearRoadLayer() {
        patchAssembly.discard();
        if (!roadsByKey.isEmpty()) cachedSnapshot = null;
        roadsByKey.clear();
        partsByEdge.clear();
        edgeByPart.clear();
        currentPart = -1;
        loadedRects.get(MapLoadPhase.ROADS).clear();
    }

    public synchronized void mergeData(MapSnapshot snapshot) {
        if (snapshot == null) return;
        cachedSnapshot = null;
        mergeStructures(snapshot);
        mergeConnections(snapshot.connections());
        mergeRoadPatches(snapshot.roadPatches());
    }

    /** 分包按到达顺序修改仓库，下一次读取才为这一帧构造整图。 */
    public synchronized MapSnapshot snapshot() {
        if (cachedSnapshot != null) return cachedSnapshot;
        ArrayList<BlockPos> structures = new ArrayList<>(structuresByPos.values());
        ArrayList<StructureConnection> connections = new ArrayList<>(connectionsByKey.values());
        ArrayList<StructureInfo> infos = new ArrayList<>(structureNamesByPos.size());
        LinkedHashMap<BlockPos, Integer> sources = new LinkedHashMap<>();
        for (Map.Entry<Long, String> entry : structureNamesByPos.entrySet()) {
            BlockPos pos = structuresByPos.get(entry.getKey());
            if (pos != null && entry.getValue() != null && !entry.getValue().isBlank()) {
                infos.add(new StructureInfo(pos, entry.getValue()));
            }
        }
        for (Map.Entry<Long, BlockPos> entry : structuresByPos.entrySet()) {
            Integer source = structureSourcesByPos.get(entry.getKey());
            if (source != null) sources.put(entry.getValue(), source);
        }
        cachedSnapshot = MapSnapshot.withRoadPatches(structures, connections, infos,
                new ArrayList<>(roadsByKey.values()), sources);
        return cachedSnapshot;
    }

    public synchronized List<MapRequestRect> loadedRects(MapLoadPhase phase) {
        List<MapRequestRect> rects = loadedRects.get(phase);
        if (rects == null || rects.isEmpty()) return List.of();
        return new ArrayList<>(rects);
    }

    public synchronized void invalidate(MapLoadPhase phase, MapRequestRect dirtyRect) {
        if (phase == null || dirtyRect == null) return;
        List<MapRequestRect> rects = loadedRects.get(phase);
        if (rects == null || rects.isEmpty()) return;
        ArrayList<MapRequestRect> next = new ArrayList<>();
        for (MapRequestRect rect : rects) {
            next.addAll(MapViewportController.subtract(rect, dirtyRect));
        }
        loadedRects.put(phase, next);
    }

    public synchronized void clearRect(MapLoadPhase phase, MapRequestRect rect) {
        if (phase == null || rect == null) return;
        invalidate(phase, rect);
        clearPhaseData(phase, rect);
    }

    private void clearPhaseData(MapLoadPhase phase, MapRequestRect rect) {
        if (phase == null || rect == null) return;
        cachedSnapshot = null;
        switch (phase) {
            case STRUCTURES -> {
                var iterator = structuresByPos.entrySet().iterator();
                while (iterator.hasNext()) {
                    Map.Entry<Long, BlockPos> entry = iterator.next();
                    if (inside(entry.getValue(), rect)) {
                        iterator.remove();
                        structureNamesByPos.remove(entry.getKey());
                        structureSourcesByPos.remove(entry.getKey());
                    }
                }
            }
            case CONNECTIONS -> connectionsByKey.entrySet().removeIf(entry -> intersects(entry.getValue(), rect));
            case ROADS -> roadsByKey.values().removeIf(road -> {
                if (!intersects(road.points(), rect)) return false;
                Long edge = edgeByPart.remove(road.key());
                if (edge != null) {
                    var parts = partsByEdge.get(edge);
                    parts.remove(road.key());
                    if (parts.isEmpty()) partsByEdge.remove(edge);
                }
                return true;
            });
        }
    }

    public synchronized void invalidateAllLoadedRects() {
        for (MapLoadPhase phase : MapLoadPhase.values()) {
            loadedRects.get(phase).clear();
        }
    }

    private void markLoaded(MapLoadPhase phase, MapRequestRect loadedRect) {
        if (phase == null || loadedRect == null) return;
        List<MapRequestRect> rects = loadedRects.computeIfAbsent(phase, ignored -> new ArrayList<>());
        if (!rects.contains(loadedRect)) rects.add(loadedRect);
    }

    private void mergeStructures(MapSnapshot snapshot) {
        for (BlockPos pos : snapshot.structures()) {
            if (pos == null) continue;
            BlockPos normalized = normalize(pos);
            long key = posKey(normalized);
            structuresByPos.putIfAbsent(key, normalized);
            mergeStructureSource(key, snapshot.structureSource(pos));
            String name = snapshot.structureName(pos);
            mergeStructureName(key, name);
        }
    }

    private void mergeStructureInfos(List<StructureInfo> infos, Map<BlockPos, Integer> sources) {
        if (infos == null || infos.isEmpty()) return;
        for (StructureInfo info : infos) {
            if (info == null || info.pos() == null) continue;
            BlockPos normalized = normalize(info.pos());
            long key = posKey(normalized);
            structuresByPos.putIfAbsent(key, normalized);
            int source = sources == null
                    ? MapStructureSource.UNKNOWN.id()
                    : sources.getOrDefault(normalized, MapStructureSource.UNKNOWN.id());
            mergeStructureSource(key, source);
            String name = info.structureId();
            mergeStructureName(key, name);
        }
    }

    private void mergeStructureName(long key, String name) {
        if (name == null || name.isBlank()) return;
        String previous = structureNamesByPos.get(key);
        if (previous == null || previous.isBlank()
                || (!StructureInfo.isKnownId(previous) && StructureInfo.isKnownId(name))) {
            structureNamesByPos.put(key, name);
        }
    }

    private void mergeStructureSource(long key, int source) {
        Integer previous = structureSourcesByPos.get(key);
        if (previous == null || source != MapStructureSource.UNKNOWN.id()) {
            structureSourcesByPos.put(key, source);
        }
    }

    private void mergeConnections(List<StructureConnection> connections) {
        if (connections == null || connections.isEmpty()) return;
        for (StructureConnection connection : connections) {
            if (connection == null || connection.from() == null || connection.to() == null) continue;
            StructureConnection normalized = normalize(connection);
            ensureStructurePresent(normalized.from());
            ensureStructurePresent(normalized.to());
            ConnectionKey key = ConnectionKey.of(normalized);
            StructureConnection previous = connectionsByKey.get(key);
            if (previous == null || ConnectionStatus.mergePriority(normalized.status()) >= ConnectionStatus.mergePriority(previous.status())) {
                connectionsByKey.put(key, normalized);
            }
        }
    }

    private void replaceConnections(List<StructureConnection> connections) {
        if (connections == null || connections.isEmpty()) return;
        for (StructureConnection connection : connections) {
            if (connection == null || connection.from() == null || connection.to() == null) continue;
            StructureConnection normalized = normalize(connection);
            ensureStructurePresent(normalized.from());
            ensureStructurePresent(normalized.to());
            connectionsByKey.put(ConnectionKey.of(normalized), normalized);
        }
    }

    private void removeConnections(List<StructureConnection> connections) {
        if (connections == null || connections.isEmpty()) return;
        for (StructureConnection connection : connections) {
            if (connection == null || connection.from() == null || connection.to() == null) continue;
            connectionsByKey.remove(ConnectionKey.of(normalize(connection)));
            removeRoad(CoordKeys.edgeKey(connection.from(), connection.to()));
        }
    }

    private void removeRoadPatches(List<Long> keys) {
        if (keys == null || keys.isEmpty()) return;
        for (Long key : keys) {
            if (key != null) removeRoad(key);
        }
    }

    private void removeRoad(long key) {
        long edge = edgeByPart.getOrDefault(key, key);
        if (edge == currentEdge) currentPart = -1;
        roadsByKey.remove(edge);
        var parts = partsByEdge.remove(edge);
        if (parts == null) return;
        for (long partKey : parts) {
            roadsByKey.remove(partKey);
            edgeByPart.remove(partKey);
        }
    }

    /** 缓存非手绘连接的端点，显示设置在客户端筛选时即时应用。 */
    private void ensureStructurePresent(BlockPos pos) {
        if (pos == null || isPlayerRouteEndpoint(pos)) return;
        BlockPos normalized = normalize(pos);
        structuresByPos.putIfAbsent(posKey(normalized), normalized);
        structureSourcesByPos.putIfAbsent(posKey(normalized), MapStructureSource.UNKNOWN.id());
    }

    /**
     * 该位置是否是**手绘路线**的连接端点。
     *
     * <p>复用 {@code MapStructureCollector} 的判定口径 ——
     * 连接表的 from/to 是否与某条手绘路线的相邻控制点对重合（只比 XZ）。</p>
     */
    private static boolean isPlayerRouteEndpoint(BlockPos pos) {
        for (var route : net.shiroha233.roadweaver.client.route.editor.RouteEditorSession.get().allRoutes()) {
            for (var point : route.points()) {
                if (point.pos().getX() == pos.getX() && point.pos().getZ() == pos.getZ()) return true;
            }
        }
        return false;
    }

    private void mergeRoadPatches(List<MapSnapshotPatch.RoadPolylinePatch> roads) {
        if (roads == null || roads.isEmpty()) return;
        // 旧端和超大快照按序逐包交付。同一条路可跨包，只为额外的可见段建立归属索引。
        for (MapSnapshotPatch.RoadPolylinePatch road : roads) {
            if (road == null || road.points().size() < 2) continue;
            if (currentPart >= 0 && road.key() == RoadPolylinePatch.partKey(currentEdge, currentPart + 1)) {
                currentPart++;
                partsByEdge.computeIfAbsent(currentEdge, ignored -> new HashSet<>()).add(road.key());
                edgeByPart.put(road.key(), currentEdge);
            } else {
                currentEdge = road.key();
                currentPart = 0;
            }
            roadsByKey.put(road.key(), flatten(road));
        }
    }

    /** 网络折线通常已经投影到地图平面。只有带高度或可变坐标的输入才需要另存副本。 */
    private static MapSnapshotPatch.RoadPolylinePatch flatten(MapSnapshotPatch.RoadPolylinePatch road) {
        for (var point : road.points()) {
            if (point.getY() != 0 || point instanceof BlockPos.MutableBlockPos) {
                return new MapSnapshotPatch.RoadPolylinePatch(road.key(),
                        road.points().stream().map(MapSnapshotStore::normalize).toList());
            }
        }
        return road;
    }

    private static BlockPos normalize(BlockPos pos) {
        return new BlockPos(pos.getX(), 0, pos.getZ());
    }

    private static StructureConnection normalize(StructureConnection connection) {
        return new StructureConnection(normalize(connection.from()), normalize(connection.to()), connection.status());
    }

    private static long posKey(BlockPos pos) {
        return (((long) pos.getX()) << 32) ^ (pos.getZ() & 0xffffffffL);
    }

    private static boolean inside(BlockPos pos, MapRequestRect rect) {
        return pos != null
                && pos.getX() >= rect.minX() && pos.getX() <= rect.maxX()
                && pos.getZ() >= rect.minZ() && pos.getZ() <= rect.maxZ();
    }

    private static boolean intersects(StructureConnection connection, MapRequestRect rect) {
        if (connection == null || connection.from() == null || connection.to() == null) return false;
        int minX = Math.min(connection.from().getX(), connection.to().getX());
        int maxX = Math.max(connection.from().getX(), connection.to().getX());
        int minZ = Math.min(connection.from().getZ(), connection.to().getZ());
        int maxZ = Math.max(connection.from().getZ(), connection.to().getZ());
        return maxX >= rect.minX() && minX <= rect.maxX()
                && maxZ >= rect.minZ() && minZ <= rect.maxZ();
    }

    private static boolean intersects(List<BlockPos> road, MapRequestRect rect) {
        if (road == null || road.isEmpty()) return false;
        for (BlockPos pos : road) {
            if (inside(pos, rect)) return true;
        }
        for (int i = 1; i < road.size(); i++) {
            BlockPos previous = road.get(i - 1);
            BlockPos current = road.get(i);
            if (previous == null || current == null) continue;
            int minX = Math.min(previous.getX(), current.getX());
            int maxX = Math.max(previous.getX(), current.getX());
            int minZ = Math.min(previous.getZ(), current.getZ());
            int maxZ = Math.max(previous.getZ(), current.getZ());
            if (maxX >= rect.minX() && minX <= rect.maxX()
                    && maxZ >= rect.minZ() && minZ <= rect.maxZ()) return true;
        }
        return false;
    }

    private record ConnectionKey(long a, long b) {
        private static ConnectionKey of(StructureConnection connection) {
            long from = posKey(connection.from());
            long to = posKey(connection.to());
            return from <= to ? new ConnectionKey(from, to) : new ConnectionKey(to, from);
        }
    }
}
