/* 文件职责：路面段的网格索引 —— 把「附近有哪些段」的暴力查找换成网格查表。 */
package net.shiroha233.roadweaver.pathlogic.postprocess;

import net.minecraft.core.BlockPos;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 网格只索引中心列。同列上下层均保留，按本次查询的定稿高程选择邻站。 */
class SegmentGrid {
    private final Map<Long, List<IndexedPos>> cells = new HashMap<>();

    void add(long key, int segmentIndex, BlockPos pos) {
        cells.computeIfAbsent(key, ignored -> new ArrayList<>()).add(new IndexedPos(segmentIndex, pos));
    }

    NearestResult findNearest(BlockPos target, List<Integer> heights, int clearance) {
        int gridX = target.getX() >> RoadSnapService.GRID_SHIFT;
        int gridZ = target.getZ() >> RoadSnapService.GRID_SHIFT;
        int bestIndex = -1;
        long bestDistance = Long.MAX_VALUE;
        for (int dx = -RoadSnapService.GRID_SEARCH_RADIUS; dx <= RoadSnapService.GRID_SEARCH_RADIUS; dx++) {
            for (int dz = -RoadSnapService.GRID_SEARCH_RADIUS; dz <= RoadSnapService.GRID_SEARCH_RADIUS; dz++) {
                List<IndexedPos> cell = cells.get(RoadSnapService.gridKey(gridX + dx, gridZ + dz));
                if (cell == null) continue;
                for (IndexedPos indexed : cell) {
                    long distance = RoadSnapService.dist2XZ(target, indexed.pos());
                    if (distance >= bestDistance) continue;
                    int y = indexed.index() < heights.size() ? heights.get(indexed.index()) : indexed.pos().getY();
                    if (Math.abs((long) target.getY() - y) >= clearance) continue;
                    bestDistance = distance;
                    bestIndex = indexed.index();
                }
            }
        }
        return bestIndex >= 0 ? new NearestResult(bestIndex, bestDistance) : null;
    }

    private record IndexedPos(int index, BlockPos pos) {
    }
}
