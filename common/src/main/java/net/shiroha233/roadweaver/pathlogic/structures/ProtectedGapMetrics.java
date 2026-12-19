/* 文件职责：沿施工站序合并保护缺口，给开局局修、候选比较与补边提供同一组区间。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import java.util.ArrayList;
import java.util.List;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps;

/** 长度按中心线水平里程累计，单站缺口至少占一格。 */
public record ProtectedGapMetrics(List<Range> ranges, double totalBlocks, double longest,
                                  int internalRuns, double longestInternal) {
    private static final ProtectedGapMetrics EMPTY = new ProtectedGapMetrics(List.of(), 0, 0, 0, 0);

    /** 首尾站号均包含在内。端点缺口整段须位于同一端的接入里程内。 */
    public record Range(int from, int to, double blocks, boolean endpoint) {}

    public ProtectedGapMetrics {
        ranges = List.copyOf(ranges);
    }

    /** 比较总断开里程、最长连续断口和独立断口数，平局时沿用修复稿。 */
    public boolean leavesFewerGapsThan(ProtectedGapMetrics other) {
        double change = totalBlocks - other.totalBlocks;
        if (Math.abs(change) > 1e-7) return change < 0;
        double longestChange = longest - other.longest;
        if (Math.abs(longestChange) > 1e-7) return longestChange < 0;
        return ranges.size() < other.ranges.size();
    }

    public static ProtectedGapMetrics of(RoadData road) {
        return of(road, i -> false);
    }

    /** 局修可排除明确允许的缺口，存档和连通性统计仍使用完整掩码。 */
    static ProtectedGapMetrics of(RoadData road, java.util.function.IntPredicate excludedStation) {
        if (road == null || !road.hasProtectedGap()) return EMPTY;
        var stations = road.roadSegmentList();
        var masks = ConstructionSpanMasks.of(road, ConfigService.routeSettings().bridgeRampSegments());
        int last = stations.size() - 1;
        if (last < 0 || masks.protectedGapCount() == 0) return EMPTY;

        // 按里程截取首尾接入段，山路绕回起点附近时不能重新取得端点豁免。
        double[] distance = new double[stations.size()];
        for (int i = 1; i <= last; i++) {
            distance[i] = distance[i - 1] + PathMetricsOps.horizontalDistance(
                    stations.get(i - 1).middlePos(), stations.get(i).middlePos());
        }
        var ranges = new ArrayList<Range>();
        double total = 0, longest = 0, longestInternal = 0;
        int internalRuns = 0;
        int radius = StructureAvoidanceService.ENDPOINT_PROTECTED_GAP_RADIUS_BLOCKS;
        // 施工掩码已按路层定位，反向、重叠和相邻跨度在此只计一次。
        for (int i = 0; i <= last; i++) {
            if (!masks.protectedGapAt(i) || excludedStation.test(i)) continue;
            int from = i;
            while (i < last && masks.protectedGapAt(i + 1) && !excludedStation.test(i + 1)) i++;
            double blocks = Math.max(1, distance[i] - distance[from]);
            boolean endpoint = (from != 0 || i != last)
                    && (distance[i] <= radius || distance[last] - distance[from] <= radius);
            ranges.add(new Range(from, i, blocks, endpoint));
            total += blocks;
            longest = Math.max(longest, blocks);
            if (!endpoint) {
                internalRuns++;
                longestInternal = Math.max(longestInternal, blocks);
            }
        }
        return new ProtectedGapMetrics(ranges, total, longest, internalRuns, longestInternal);
    }
}
