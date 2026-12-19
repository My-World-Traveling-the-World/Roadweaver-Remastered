/* 文件职责：地图局部更新包。 */
package net.shiroha233.roadweaver.map.snapshot;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.StructureInfo;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 地图局部更新包。
 */
public record MapSnapshotPatch(
        List<StructureInfo> structures,
        Map<BlockPos, Integer> structureSources,
        List<StructureConnection> connections,
        List<RoadPolylinePatch> roads,
        List<LoadedRect> loadedRects,
        List<StructureConnection> removedConnections,
        List<Long> removedRoadKeys
) {
    // 这些限制针对单包。服务端拆包与客户端读取使用同一组边界。
    public static final int MAX_STRUCTURES = 2048;
    public static final int MAX_CONNECTIONS = 4096;
    public static final int MAX_ROADS = 4096;
    public static final int MAX_ROAD_POINTS = 262144;
    public static final int MAX_RECTS = 1024;
    public static final int MAX_REMOVED_ROADS = 8192;

    public MapSnapshotPatch {
        structures = structures != null ? List.copyOf(structures) : List.of();
        structureSources = structureSources != null ? Map.copyOf(structureSources) : Map.of();
        connections = connections != null ? List.copyOf(connections) : List.of();
        roads = roads != null ? List.copyOf(roads) : List.of();
        loadedRects = loadedRects != null ? List.copyOf(loadedRects) : List.of();
        removedConnections = removedConnections != null ? List.copyOf(removedConnections) : List.of();
        removedRoadKeys = removedRoadKeys != null ? List.copyOf(removedRoadKeys) : List.of();
    }

    public MapSnapshotPatch(List<StructureInfo> structures,
                            Map<BlockPos, Integer> structureSources,
                            List<StructureConnection> connections,
                            List<RoadPolylinePatch> roads,
                            List<LoadedRect> loadedRects) {
        this(structures, structureSources, connections, roads, loadedRects, List.of(), List.of());
    }

    public MapSnapshotPatch(List<StructureInfo> structures,
                            Map<BlockPos, Integer> structureSources,
                            List<StructureConnection> connections,
                            List<RoadPolylinePatch> roads,
                            List<LoadedRect> loadedRects,
                            List<StructureConnection> removedConnections) {
        this(structures, structureSources, connections, roads, loadedRects, removedConnections, List.of());
    }

    public static MapSnapshotPatch empty() {
        return new MapSnapshotPatch(List.of(), Map.of(), List.of(), List.of(), List.of(), List.of(), List.of());
    }

    public boolean isEmpty() {
        return structures.isEmpty() && connections.isEmpty() && roads.isEmpty()
                && loadedRects.isEmpty() && removedConnections.isEmpty() && removedRoadKeys.isEmpty();
    }

    public record RoadPolylinePatch(long key, List<BlockPos> points, List<MapRoadSurface> surfaces) {
        public RoadPolylinePatch {
            points = points != null ? List.copyOf(points) : List.of();
            surfaces = surfaces != null ? List.copyOf(surfaces) : List.of();
            if (!surfaces.isEmpty() && surfaces.size() != points.size()) {
                throw new IllegalArgumentException("地图铺面数量须与站点一致");
            }
            // 旧调用者省略的普通整格铺面与网络解码结果采用同一表示。
            if (surfaces.stream().allMatch(surface -> surface == MapRoadSurface.ROAD)) surfaces = List.of();
        }

        public RoadPolylinePatch(long key, List<BlockPos> points) {
            this(key, points, List.of());
        }

        public MapRoadSurface surface(int index) {
            return surfaces.isEmpty() ? MapRoadSurface.ROAD : surfaces.get(index);
        }

        public RoadPolylinePatch slice(int start, int end) {
            return new RoadPolylinePatch(key, points.subList(start, end),
                    surfaces.isEmpty() ? List.of() : surfaces.subList(start, end));
        }

        /** 快照、改线和删路共用既有分段键。第一段沿用连接键。 */
        public static long partKey(long edge, int part) {
            if (part == 0) return edge;
            long mixed = edge ^ (0x9E3779B97F4A7C15L * (part + 1L));
            mixed ^= mixed >>> 30;
            mixed *= 0xBF58476D1CE4E5B9L;
            mixed ^= mixed >>> 27;
            return mixed ^ (mixed >>> 31);
        }
    }

    public record LoadedRect(MapLoadPhase phase, MapRequestRect rect) {}

    /** 仅首条折线可以接续上一包尾线，同键的独立更新仍按原顺序覆盖。 */
    public record Part(long batch, int index, int count, boolean continuesRoad, MapSnapshotPatch data) {
        public static final int MAX_PARTS = 256;

        public Part {
            if (batch <= 0 || count < 2 || count > MAX_PARTS || index < 0 || index >= count
                    || data == null || data.isEmpty() || (continuesRoad && (index == 0 || data.roads().isEmpty()))) {
                throw new IllegalArgumentException("地图分包编号或内容无效");
            }
        }
    }

    /** 一个请求矩形或一个维度的增量各自收包。新批次替换未收齐的旧批次，重放不会重复提交。 */
    public static final class Assembly {
        public static final long RETRY_AFTER_MS = 15_000;
        private long batch;
        private Part[] parts;
        private int received;
        private long lastProgressMs;
        private boolean missedBatch;

        public MapSnapshotPatch accept(Part part) {
            if (part.batch > batch) {
                if (parts != null) missedBatch = true;
                batch = part.batch;
                parts = new Part[part.count];
                received = 0;
            }
            if (part.batch != batch || parts == null || part.count != parts.length || parts[part.index] != null) {
                return null;
            }
            parts[part.index] = part;
            lastProgressMs = System.currentTimeMillis();
            if (++received < parts.length) return null;
            Part[] complete = parts;
            parts = null;
            var data = join(complete);
            if (data == null) missedBatch = true;
            return data;
        }

        /** 作废在途的分片并记住批号，避免晚到的尾包重新开启这批更新。 */
        public void discard() {
            if (parts != null) missedBatch = true;
            parts = null;
        }

        /** 无请求号的增量一旦缺包，由可见矩形重取现值，不能只重放后续的更新。 */
        public boolean takeRefreshRequest(long nowMs) {
            if (parts != null && nowMs - lastProgressMs >= RETRY_AFTER_MS) discard();
            boolean refresh = missedBatch;
            missedBatch = false;
            return refresh;
        }

        /** 过期和重复分片不推迟下一次重试。 */
        public long lastProgressMs() {
            return lastProgressMs;
        }

        private static MapSnapshotPatch join(Part[] parts) {
            var structures = new ArrayList<StructureInfo>();
            var sources = new HashMap<BlockPos, Integer>();
            var connections = new ArrayList<StructureConnection>();
            var roads = new ArrayList<RoadPolylinePatch>();
            var rects = new ArrayList<LoadedRect>();
            var removedConnections = new ArrayList<StructureConnection>();
            var removedKeys = new ArrayList<Long>();
            ArrayList<BlockPos> continued = null;
            ArrayList<MapRoadSurface> continuedSurfaces = null;
            long continuedKey = 0;
            for (int i = 0; i < parts.length; i++) {
                Part part = parts[i];
                MapSnapshotPatch data = part.data;
                structures.addAll(data.structures);
                sources.putAll(data.structureSources);
                connections.addAll(data.connections);
                rects.addAll(data.loadedRects);
                removedConnections.addAll(data.removedConnections);
                removedKeys.addAll(data.removedRoadKeys);
                boolean continuesNext = i + 1 < parts.length && parts[i + 1].continuesRoad;
                if (continuesNext && data.roads.isEmpty()) return null;
                for (int j = 0; j < data.roads.size(); j++) {
                    RoadPolylinePatch road = data.roads.get(j);
                    boolean more = continuesNext && j == data.roads.size() - 1;
                    if (j == 0 && part.continuesRoad) {
                        if (continued == null || continuedKey != road.key) return null;
                        continued.addAll(road.points);
                        for (int k = 0; k < road.points.size(); k++) continuedSurfaces.add(road.surface(k));
                        if (!more) {
                            roads.add(new RoadPolylinePatch(continuedKey, continued, continuedSurfaces));
                            continued = null;
                        }
                    } else if (more) {
                        continuedKey = road.key;
                        continued = new ArrayList<>(road.points);
                        continuedSurfaces = new ArrayList<>();
                        for (int k = 0; k < road.points.size(); k++) continuedSurfaces.add(road.surface(k));
                    } else {
                        roads.add(road);
                    }
                }
            }
            return new MapSnapshotPatch(structures, sources, connections, roads, rects, removedConnections, removedKeys);
        }
    }
}
