/* 文件职责：从待处理区域中选取连续矩形，共用一次带接边余量的道路规划。 */
package net.shiroha233.roadweaver.planning;

import net.shiroha233.roadweaver.planning.AdaptiveCandidateBounds.Rect;
import net.shiroha233.roadweaver.planning.RoadPlanningReadinessIndex.RegionKey;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import static net.shiroha233.roadweaver.planning.RoadPlanningReadinessIndex.REGION_CHUNKS;

final class ReadinessPlanningBatch {
    private static final int MAX_REGIONS = 4;
    private static final int REGION_BLOCKS = REGION_CHUNKS * 16;

    private ReadinessPlanningBatch() {}

    /** 优先凑齐 2×2，否则沿较长的连续轴合并。遇到空洞、拐角或已就绪区域就分批。 */
    static List<RegionKey> select(RegionKey first, int lanes, Predicate<RegionKey> available) {
        int limit = Math.min(lanes, MAX_REGIONS);
        if (limit <= 1) return List.of(first);
        if (limit == 4) {
            for (int dx = 1; dx >= -1; dx -= 2) {
                RegionKey across = offset(first, dx, 0);
                if (!available.test(across)) continue;
                for (int dz = 1; dz >= -1; dz -= 2) {
                    RegionKey next = offset(first, 0, dz);
                    RegionKey corner = offset(first, dx, dz);
                    if (available.test(next) && available.test(corner)) return List.of(first, across, next, corner);
                }
            }
        }
        var horizontal = strip(first, 1, 0, limit, available);
        if (horizontal.size() == limit) return horizontal;
        var vertical = strip(first, 0, 1, limit, available);
        return vertical.size() > horizontal.size() ? vertical : horizontal;
    }

    private static List<RegionKey> strip(RegionKey first, int dx, int dz, int limit, Predicate<RegionKey> available) {
        var keys = new ArrayList<RegionKey>(limit);
        keys.add(first);
        for (int sign = 1; sign >= -1; sign -= 2) {
            RegionKey cursor = first;
            while (keys.size() < limit) {
                cursor = offset(cursor, sign * dx, sign * dz);
                if (!available.test(cursor)) break;
                keys.add(cursor);
            }
        }
        return keys;
    }

    private static RegionKey offset(RegionKey key, int dx, int dz) {
        return new RegionKey(key.world(), key.regionX() + dx, key.regionZ() + dz);
    }

    /** 单区直接沿用原规划；合批时保留每个成员原有的选边窗口。 */
    static List<Rect> topologyCores(List<RegionKey> keys) {
        if (keys.size() == 1) return List.of();
        return keys.stream().map(key -> bounds(List.of(key))).toList();
    }

    /** 每边保留原来一个区域的接边余量，返回方块闭区间。只用于规划，余量不登记 READY。 */
    static Rect bounds(List<RegionKey> keys) {
        int minX = keys.getFirst().regionX(), maxX = minX;
        int minZ = keys.getFirst().regionZ(), maxZ = minZ;
        for (RegionKey key : keys) {
            minX = Math.min(minX, key.regionX());
            minZ = Math.min(minZ, key.regionZ());
            maxX = Math.max(maxX, key.regionX());
            maxZ = Math.max(maxZ, key.regionZ());
        }
        return new Rect((minX - 1) * REGION_BLOCKS, (minZ - 1) * REGION_BLOCKS,
                (maxX + 2) * REGION_BLOCKS - 1, (maxZ + 2) * REGION_BLOCKS - 1);
    }
}
