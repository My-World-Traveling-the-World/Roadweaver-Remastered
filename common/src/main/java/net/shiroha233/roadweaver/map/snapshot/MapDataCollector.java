/* 文件职责：汇总结构、连接与道路数据，生成地图快照。 */
package net.shiroha233.roadweaver.map.snapshot;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.StructureInfo;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/**
 * 地图快照装配器。
 */
public final class MapDataCollector {
    private MapDataCollector() {}

    public static final int MAX_SNAPSHOT_STRUCTURES = MapSnapshotPatch.MAX_STRUCTURES;
    public static final int MAX_SNAPSHOT_CONNECTIONS = MapSnapshotPatch.MAX_CONNECTIONS;
    public static final int MAX_SNAPSHOT_ROAD_POLYLINES = MapSnapshotPatch.MAX_ROADS;
    public static final int MAX_SNAPSHOT_ROAD_POINTS = MapSnapshotPatch.MAX_ROAD_POINTS;
    public static final int INCREMENTAL_RESPONSE_COUNT = 3;

    public static MapSnapshot build(ServerLevel level, int minBlockX, int minBlockZ, int maxBlockX, int maxBlockZ) {
        MapStructureCollector.Result structureResult = MapStructureCollector.collect(level, minBlockX, minBlockZ, maxBlockX, maxBlockZ);
        List<StructureConnection> connections = MapConnectionCollector.collect(level, minBlockX, minBlockZ, maxBlockX, maxBlockZ);
        List<MapSnapshotPatch.RoadPolylinePatch> roads = MapRoadCollector.collectPatches(
                level, minBlockX, minBlockZ, maxBlockX, maxBlockZ);
        return composeSnapshot(structureResult, connections, roads);
    }

    public static MapSnapshot buildStructuresSnapshot(ServerLevel level,
                                                      int minBlockX,
                                                       int minBlockZ,
                                                       int maxBlockX,
                                                       int maxBlockZ) {
        MapStructureCollector.Result structureResult = MapStructureCollector.collect(level, minBlockX, minBlockZ, maxBlockX, maxBlockZ);
        List<BlockPos> structures = limitList(structureResult.structures(), MAX_SNAPSHOT_STRUCTURES);
        return new MapSnapshot(
                structures,
                List.of(),
                matchingStructureInfos(structures, structureResult.infos()),
                List.of(),
                structureResult.sources());
    }

    public static MapSnapshot buildRoadsSnapshot(ServerLevel level,
                                                 int minBlockX,
                                                  int minBlockZ,
                                                  int maxBlockX,
                                                  int maxBlockZ) {
        List<MapSnapshotPatch.RoadPolylinePatch> roads = MapRoadCollector.collectPatches(
                level, minBlockX, minBlockZ, maxBlockX, maxBlockZ);
        // 请求矩形只在收齐后标为已加载；按包限制截断会使后面的整路或尾段永久丢失。
        return MapSnapshot.withRoadPatches(List.of(), List.of(), List.of(), roads, java.util.Map.of());
    }

    public static MapSnapshot buildConnectionsSnapshot(ServerLevel level,
                                                       int minBlockX,
                                                        int minBlockZ,
                                                        int maxBlockX,
                                                        int maxBlockZ) {
        List<StructureConnection> connections = MapConnectionCollector.collect(level, minBlockX, minBlockZ, maxBlockX, maxBlockZ);
        return new MapSnapshot(List.of(), limitList(connections, MAX_SNAPSHOT_CONNECTIONS), List.of(), List.of());
    }

    private static MapSnapshot composeSnapshot(MapStructureCollector.Result structureResult,
                                               List<StructureConnection> connections,
                                               List<MapSnapshotPatch.RoadPolylinePatch> roads) {
        List<BlockPos> structures = limitList(structureResult.structures(), MAX_SNAPSHOT_STRUCTURES);
        return MapSnapshot.withRoadPatches(
                structures,
                limitList(connections, MAX_SNAPSHOT_CONNECTIONS),
                matchingStructureInfos(structures, structureResult.infos()),
                roads,
                structureResult.sources());
    }

    private static List<StructureInfo> matchingStructureInfos(List<BlockPos> structures, List<StructureInfo> infos) {
        if (structures == null || structures.isEmpty() || infos == null || infos.isEmpty()) return List.of();
        HashMap<Long, StructureInfo> byPos = new HashMap<>();
        for (StructureInfo info : infos) {
            if (info != null && info.pos() != null) byPos.put(posKey(info.pos()), info);
        }
        ArrayList<StructureInfo> out = new ArrayList<>(structures.size());
        for (BlockPos structure : structures) {
            StructureInfo info = byPos.get(posKey(structure));
            if (info != null) out.add(info);
        }
        return out;
    }

    private static long posKey(BlockPos pos) {
        return (((long) pos.getX()) << 32) ^ (pos.getZ() & 0xffffffffL);
    }

    private static <T> List<T> limitList(List<T> input, int maxSize) {
        if (input == null || input.isEmpty()) return List.of();
        int limit = Math.max(0, maxSize);
        if (input.size() <= limit) return input;
        return new ArrayList<>(input.subList(0, limit));
    }

}
