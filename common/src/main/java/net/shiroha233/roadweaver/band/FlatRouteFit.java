/* 文件职责：在平坦走廊内按实际端点生成等距控制点，逐列检查取整后的折线。 */
package net.shiroha233.roadweaver.band;

import java.util.ArrayList;
import java.util.List;
import net.shiroha233.roadweaver.band.BandResult.Point;

public final class FlatRouteFit {
    private FlatRouteFit() {}

    /** 细网格的拟合点至少相隔四格，避免逐格取整后又只能走八个方向。 */
    public static int intervals(long span, int step) {
        return (int) (span / Math.max(4, step));
    }

    /** 生成控制点后逐列验线。 */
    public static List<Point> fit(Point start, Point end, int step, ElasticBandSolver.BlockedCheck excluded) {
        if (start.x() > end.x() || start.x() == end.x() && start.z() > end.z()) {
            return fit(end, start, step, excluded).reversed();
        }
        long dx = (long) end.x() - start.x();
        long dz = (long) end.z() - start.z();
        long span = Math.max(Math.abs(dx), Math.abs(dz));
        int intervals = intervals(span, step);
        if (intervals < 2) return List.of();

        var points = new ArrayList<Point>(intervals + 1);
        points.add(start);
        // 先确定主轴整数坐标，再投影副轴。正反向共用同一次序的取整规则。
        for (int i = 1; i <= intervals; i++) {
            long offset = Math.round((double) span * i / intervals);
            var point = new Point(start.x() + (int) Math.round((double) dx * offset / span),
                    start.z() + (int) Math.round((double) dz * offset / span));
            var previous = points.getLast();
            if (BandEdgeClearance.blocked(previous.x(), previous.z(), point.x(), point.z(), excluded)) {
                return List.of();
            }
            points.add(point);
        }
        return points;
    }
}
