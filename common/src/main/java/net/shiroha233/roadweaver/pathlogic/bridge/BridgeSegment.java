/* 文件职责：桥梁段数据结构。 */
package net.shiroha233.roadweaver.pathlogic.bridge;

import net.minecraft.world.phys.Vec3;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.util.Line;
import net.shiroha233.roadweaver.core.constants.RoadConstants;

import java.util.*;
import java.util.function.Consumer;

/**
 * 桥梁段数据结构
 */
public class BridgeSegment {
    // 每站只存曲线引用；运行期掩码由区块持有，不跨区块缓存可变结果。
    private final Line[] linesByStation;
    private final boolean[] landing;

    public BridgeSegment(boolean[] isBridge, List<RoadSegmentPlacement> segments) {
        this(isBridge, segments, null);
    }

    public BridgeSegment(boolean[] isBridge, List<RoadSegmentPlacement> segments, int[] targetY) {
        linesByStation = new Line[segments.size()];
        landing = new boolean[segments.size()];
        for (int i = 0; i < segments.size();) {
            if (!isBridge[i]) { i++; continue; }
            int first = i;
            while (i < segments.size() && isBridge[i]) i++;
            int last = i - 1;
            var line = spanLine(center(segments, targetY, first), center(segments, targetY, last));
            // 连续桥段共享同一条曲线，查询不再遍历所有桥段或装箱站号。
            Arrays.fill(linesByStation, first, last + 1, line);
            landing[first] = true;
            landing[last] = true;
        }
    }

    /** 覆盖索引和手绘回填也认弯后实际甲板，避免邻块查询不到任何未完工道路。 */
    public static void visitPlannedCurveColumns(RoadData road, Consumer<BlockPos> visitor) {
        visitCurveColumns(road, visitor, false);
    }

    /** 区块索引比实时配置活得久，预留每种合并间隔可能生成的弯曲列。 */
    public static void visitIndexedCurveColumns(RoadData road, Consumer<BlockPos> visitor) {
        visitCurveColumns(road, visitor, true);
    }

    private static void visitCurveColumns(RoadData road, Consumer<BlockPos> visitor, boolean forIndex) {
        if (road.spans().stream().noneMatch(span -> span.type() == SpanType.BRIDGE)) return;
        var segments = road.roadSegmentList();
        var centers = segments.stream().map(RoadSegmentPlacement::middlePos).toList();
        var ranges = forIndex ? BridgeRangeCalculator.indexRanges(centers, road.spans())
                : BridgeRangeCalculator.compute(centers, road.spans()).mergedRanges();
        for (int[] range : ranges) {
            var line = spanLine(centers.get(range[0]).getCenter(), centers.get(range[1]).getCenter());
            if (!line.isCurved()) continue;
            // 路幅原列已经在索引中。这里只补正弦偏移带真实落点。
            for (int i = range[0]; i <= range[1]; i++) {
                for (BlockPos pos : segments.get(i).positions()) {
                    BlockPos mapped = line.mapRoadPosition(pos);
                    if (!mapped.equals(pos)) visitor.accept(mapped);
                }
            }
        }
    }

    private static Line spanLine(Vec3 start, Vec3 end) {
        double dx = end.x - start.x, dz = end.z - start.z;
        double length = Math.sqrt(dx * dx + dz * dz);
        double offset = 0.0D;
        if (length >= RoadConstants.BRIDGE_CURVE_MIN_LENGTH_BLOCKS) {
            long hash = Double.doubleToLongBits(start.x) * 31L
                    + Double.doubleToLongBits(start.z) * 17L
                    + Double.doubleToLongBits(end.x) * 13L
                    + Double.doubleToLongBits(end.z);
            offset = (hash & 1L) == 0L ? RoadConstants.BRIDGE_CURVE_MAX_OFFSET_BLOCKS
                    : -RoadConstants.BRIDGE_CURVE_MAX_OFFSET_BLOCKS;
        }
        return Line.withHorizontalBend(start, end, offset);
    }

    /**
     * 通过索引获取桥梁曲线
     * 
     * @param index 路段索引
     * @return 对应的桥梁曲线，如果不存在则返回 null
     */
    public Line getLine(int index) {
        return index >= 0 && index < linesByStation.length ? linesByStation[index] : null;
    }

    public boolean isLanding(int index) {
        return index >= 0 && index < landing.length && landing[index];
    }
    /** 保留旧中心点与短目标数组的逐站替换语义，不能把方块中心Y偏移混进持久目标Y。 */
    private static Vec3 center(List<RoadSegmentPlacement> segments, int[] targetY, int i) {
        Vec3 point = segments.get(i).middlePos().getCenter();
        return targetY != null && i < targetY.length ? new Vec3(point.x, targetY[i], point.z) : point;
    }

}
