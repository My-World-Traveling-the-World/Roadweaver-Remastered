/* 文件职责：道路折线快照收集。 */
package net.shiroha233.roadweaver.map.snapshot;

import net.minecraft.world.level.Level;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.core.model.CoordKeys;
import net.shiroha233.roadweaver.map.RoadMapGeometry;
import net.shiroha233.roadweaver.worldgen.road.RoadChunkPlanCompiler;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 道路折线快照收集。
 */
public final class MapRoadCollector {
    private MapRoadCollector() {}

    public static List<List<BlockPos>> collect(ServerLevel level, int minBlockX, int minBlockZ, int maxBlockX, int maxBlockZ) {
        return collectPatches(level, minBlockX, minBlockZ, maxBlockX, maxBlockZ).stream()
                .map(MapSnapshotPatch.RoadPolylinePatch::points)
                .toList();
    }

    public static List<MapSnapshotPatch.RoadPolylinePatch> collectPatches(
            ServerLevel level, int minBlockX, int minBlockZ, int maxBlockX, int maxBlockZ) {
        if (level == null || !Level.OVERWORLD.equals(level.dimension())) return List.of();
        List<RoadData> roadDataList = RoadShardStorage.queryRect(level, minBlockX, minBlockZ, maxBlockX, maxBlockZ);
        if (roadDataList == null || roadDataList.isEmpty()) return List.of();
        roadDataList = new ArrayList<>(RoadChunkPlanCompiler.normalizeForPhysicalOwnership(roadDataList));
        roadDataList.sort(Comparator.comparingLong(MapRoadCollector::stableRoadKey));
        ArrayList<MapSnapshotPatch.RoadPolylinePatch> roads = new ArrayList<>();
        Set<EdgeKey> emittedEdges = new HashSet<>();
        for (RoadData rd : roadDataList) {
            List<RoadSegmentPlacement> segs = rd.roadSegmentList();
            if (segs == null || segs.isEmpty()) continue;
            long key = stableRoadKey(rd);
            int part = 0;
            for (var patch : RoadMapGeometry.visiblePatches(rd, key)) {
                var visible = patch.points();
                int start = 0;
                for (int i = 1; i < visible.size(); i++) {
                    EdgeKey edge = EdgeKey.of(visible.get(i - 1), patch.surface(i - 1), visible.get(i), patch.surface(i));
                    if (!emittedEdges.add(edge)) {
                        part = appendVisibleRun(roads, patch, start, i, key, part);
                        start = i;
                    }
                }
                part = appendVisibleRun(roads, patch, start, visible.size(), key, part);
            }
        }
        return roads;
    }

    private static int appendVisibleRun(List<MapSnapshotPatch.RoadPolylinePatch> output,
            MapSnapshotPatch.RoadPolylinePatch patch, int start, int end, long key, int part) {
        if (end - start < 2) return part;
        var slice = patch.slice(start, end);
        output.add(new MapSnapshotPatch.RoadPolylinePatch(MapSnapshotPatch.RoadPolylinePatch.partKey(key, part),
                slice.points(), slice.surfaces()));
        return part + 1;
    }

    private static long stableRoadKey(RoadData road) {
        return road.hasOwnerPair()
                ? CoordKeys.edgeKey(road.ownerA2dKey(), road.ownerB2dKey())
                : RoadShardStorage.computeFingerprint(road);
    }

    /** 相同平面投影的桥、地面和隧道仍是独立物理路层。 */
    private record EdgeKey(BlockPos first, int firstHalf, BlockPos second, int secondHalf) {
        private static EdgeKey of(BlockPos first, MapRoadSurface a, BlockPos second, MapRoadSurface b) {
            int compare = first.compareTo(second);
            return compare < 0 || compare == 0 && a.halfOffset() <= b.halfOffset()
                    ? new EdgeKey(first.immutable(), a.halfOffset(), second.immutable(), b.halfOffset())
                    : new EdgeKey(second.immutable(), b.halfOffset(), first.immutable(), a.halfOffset());
        }
    }
}
