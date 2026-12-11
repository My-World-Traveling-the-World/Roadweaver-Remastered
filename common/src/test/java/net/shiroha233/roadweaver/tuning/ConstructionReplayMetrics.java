/* 文件职责：汇总正式施工体积的去重占地、地层交集和给定障碍交集，供新旧路线共用。 */
package net.shiroha233.roadweaver.tuning;

import net.shiroha233.roadweaver.core.model.CoordKeys;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.pathlogic.construction.RoadConstructionVolumePlanner;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 分别统计计划施工体积和落块检查带，实际挖填量还取决于逐块材料与施工结果。 */
final class ConstructionReplayMetrics {
    record Obstacle(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        Obstacle {
            if (minX > maxX || minY > maxY || minZ > maxZ) {
                throw new IllegalArgumentException("障碍体积上下界倒置");
            }
        }
    }

    record Result(boolean complete, int columns, long blocks, long solidBlocks,
                  long waterBlocks, long airBlocks, long obstacleBlocks, long fallingCapScanBlocks) {}

    private record Interval(int min, int max) {}

    private ConstructionReplayMetrics() {}

    static Result measure(RoadData road, RoadConstructionVolumePlanner.Context context,
                          List<Obstacle> obstacles) {
        Map<Long, List<Interval>> columns = new HashMap<>();
        Map<Long, List<Interval>> fallingCaps = new HashMap<>();
        boolean complete = RoadConstructionVolumePlanner.visit(road, context, volume -> {
            long key = CoordKeys.blockXz(volume.x(), volume.z());
            var target = volume.kind() == RoadConstructionVolumePlanner.Kind.ROAD_FALLING_CAP
                    || volume.kind() == RoadConstructionVolumePlanner.Kind.BRIDGE_FALLING_CAP ? fallingCaps : columns;
            target.computeIfAbsent(key, ignored -> new ArrayList<>())
                    .add(new Interval(volume.minY(), volume.maxY()));
            return true;
        });
        long blocks = 0, solid = 0, water = 0, obstacleBlocks = 0;
        for (var column : columns.entrySet()) {
            int x = (int) (column.getKey() >> 32);
            int z = (int) (long) column.getKey();
            int floor = context.foundation().sample(x, z);
            int surface = context.terrain().sample(x, z);
            var hits = new ArrayList<Interval>();
            for (var range : union(column.getValue())) {
                blocks += (long) range.max() - range.min() + 1;
                // 高度样本按首个空气格计，水位和河床之间为液体。
                solid += overlap(range, Integer.MIN_VALUE, (long) floor - 1);
                water += overlap(range, floor, (long) surface - 1);
                for (var obstacle : obstacles) {
                    if (x < obstacle.minX() || x > obstacle.maxX()
                            || z < obstacle.minZ() || z > obstacle.maxZ()) continue;
                    int low = Math.max(range.min(), obstacle.minY());
                    int high = Math.min(range.max(), obstacle.maxY());
                    if (low <= high) hits.add(new Interval(low, high));
                }
            }
            // 同列多站、桥洞体积重叠和重复障碍均只计一次。
            for (var hit : union(hits)) obstacleBlocks += (long) hit.max() - hit.min() + 1;
        }
        long scanBlocks = 0;
        for (var ranges : fallingCaps.values()) {
            for (var range : union(ranges)) scanBlocks += (long) range.max() - range.min() + 1;
        }
        return new Result(complete, columns.size(), blocks, solid, water, blocks - solid - water, obstacleBlocks, scanBlocks);
    }

    private static long overlap(Interval range, long low, long high) {
        return Math.max(0L, Math.min(range.max(), high) - Math.max(range.min(), low) + 1);
    }

    private static List<Interval> union(List<Interval> ranges) {
        if (ranges.isEmpty()) return List.of();
        ranges.sort(Comparator.comparingInt(Interval::min).thenComparingInt(Interval::max));
        var result = new ArrayList<Interval>();
        int low = ranges.getFirst().min(), high = ranges.getFirst().max();
        for (int index = 1; index < ranges.size(); index++) {
            var range = ranges.get(index);
            if (range.min() <= (long) high + 1) {
                high = Math.max(high, range.max());
            } else {
                result.add(new Interval(low, high));
                low = range.min();
                high = range.max();
            }
        }
        result.add(new Interval(low, high));
        return result;
    }
}
