/* 文件职责：记录已求得剖面的相邻站高差与桥岸边界跳变。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.List;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathlogic.core.RoadSpanProfileOps.SpanRange;

/** 读取本轮最终高度，输出站点和跨水边界诊断。 */
final class TargetProfileDiagnostics {
    private TargetProfileDiagnostics() {}

    static void logHeightSteps(List<BlockPos> centers, int[] terrainY, int[] smoothed,
            boolean[] isCrossing, List<SpanRange> crossingRanges, StructureConnection connection) {
        int n = smoothed.length;
        // 记录残留的大站间高差和跨水边界断层，供定位桥头与交叉桥接缝。

        int stepCount = 0;
        for (int i = 1; i < n; i++) {
            int delta = Math.abs(smoothed[i] - smoothed[i - 1]);
            if (delta > 1 && !(isCrossing[i] && isCrossing[i - 1])) {
                if (stepCount < 8) {
                    BlockPos a = centers.get(i - 1);
                    BlockPos b = centers.get(i);
                    Road.LOGGER.info("【纵断面相邻站点高度突变】 " + "RoadWeaver profile height step idx={} delta={} pos=({},{})y{}->({},{})y{} inWaterSpan={}",
                            i, delta,
                            a.getX(), a.getZ(), smoothed[i - 1],
                            b.getX(), b.getZ(), smoothed[i],
                            isCrossing[i - 1] && isCrossing[i]);
                }
                stepCount++;
            }
        }
        if (stepCount > 0) {
            Road.LOGGER.info("【纵断面高度突变数量汇总】 " + "RoadWeaver profile height steps total={} stations={} connection={}->{}",
                    stepCount, n,
                    connection == null ? "?" : connection.from(),
                    connection == null ? "?" : connection.to());
        }
        for (SpanRange range : crossingRanges) {
            int before = Math.max(0, range.start() - 1);
            int after = Math.min(n - 1, range.end() + 1);
            int yBefore = smoothed[before];
            int yStart = smoothed[range.start()];
            int yEnd = smoothed[range.end()];
            int yAfter = smoothed[after];
            if (Math.abs(yStart - yBefore) > 1 || Math.abs(yAfter - yEnd) > 1) {
                Road.LOGGER.info("【水域跨度与岸边存在高度跳变】 " + "RoadWeaver water-span boundary height jump range={}..{} "
                                + "bankY=({}|{}) spanY=({}|{}) terrainY=({}|{}) connection={}->{}",
                        range.start(), range.end(), yBefore, yAfter, yStart, yEnd,
                        terrainY[before] + "|" + terrainY[after],
                        terrainY[range.start()] + "|" + terrainY[range.end()],
                        connection == null ? "?" : connection.from(),
                        connection == null ? "?" : connection.to());
            }
        }
    }
}
