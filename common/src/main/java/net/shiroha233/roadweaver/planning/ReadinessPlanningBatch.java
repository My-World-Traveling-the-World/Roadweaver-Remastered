/* 文件职责：从待处理区域中选取连续矩形，共用一次带接边余量的道路规划。 */
package net.shiroha233.roadweaver.planning;

import net.shiroha233.roadweaver.planning.AdaptiveCandidateBounds.Rect;
import net.shiroha233.roadweaver.planning.RoadPlanningReadinessIndex.RegionKey;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import static net.shiroha233.roadweaver.planning.RoadPlanningReadinessIndex.REGION_CHUNKS;

final class ReadinessPlanningBatch {
    private static final int MAX_STRIP = 4;
    private static final int REGION_BLOCKS = REGION_CHUNKS * 16;

    private ReadinessPlanningBatch() {}

    /** 余量足够时先尝试六区紧凑矩形，每区仍占一个通道。长条最多合并四区。 */
    static List<RegionKey> select(RegionKey first, int lanes, Predicate<RegionKey> available) {
        if (lanes <= 1) return List.of(first);
        if (lanes >= 6) {
            var wide = rectangle(first, 3, 2, available);
            if (!wide.isEmpty()) return wide;
            var tall = rectangle(first, 2, 3, available);
            if (!tall.isEmpty()) return tall;
        }
        int limit = Math.min(lanes, MAX_STRIP);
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

    /** 队首也可能在长边中间。只认领全部位置均可用的矩形，避免填进未请求区域。 */
    private static List<RegionKey> rectangle(RegionKey first, int width, int height,
                                             Predicate<RegionKey> available) {
        for (int left = 0; left > -width; left--) {
            candidate:
            for (int top = 0; top > -height; top--) {
                var keys = new ArrayList<RegionKey>(width * height);
                keys.add(first);
                for (int x = left; x < left + width; x++) {
                    for (int z = top; z < top + height; z++) {
                        if (x == 0 && z == 0) continue;
                        RegionKey key = offset(first, x, z);
                        if (!available.test(key)) continue candidate;
                        keys.add(key);
                    }
                }
                return keys;
            }
        }
        return List.of();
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
