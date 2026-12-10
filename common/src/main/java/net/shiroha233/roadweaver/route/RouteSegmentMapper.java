/* 文件职责：手绘路线 → 施工参数的**逐段映射**。 */
package net.shiroha233.roadweaver.route;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;

/**
 * 按控制点所在区间映射施工站类型，区间类型取起点控制点。
 * 桥隧高程在该区间插值，普通路高程取XZ最近的平滑点，等距时保留较早路径点。
 */
public final class RouteSegmentMapper {

    private RouteSegmentMapper() {
    }

    /**
     * 一段施工分段的映射结果。
     *
     * @param kind    该段应该建成什么
     * @param targetY 玩家目标高度，普通路段由调用方再与管线高程取较低值
     */
    public record MappedSegment(RouteKind kind, int targetY, boolean heightFromPlayer) {
    }

    /**
     * 把施工分段的中心点逐个映射到玩家意图。
     *
     * @param segmentCenters 施工管线产出的分段中心（按顺序）
     * @param smoothedPath   玩家路线的平滑路径点（由
     *                       {@link RouteSmoother#smooth} 产出，与 centers 点数不一定相同）
     * @param route          原始手绘路线（取 kind 用）
     * @return 与 {@code segmentCenters} 等长的映射结果
     */
    public static List<MappedSegment> map(List<BlockPos> segmentCenters,
                                          List<BlockPos> smoothedPath,
                                          PlayerRoute route) {
        List<MappedSegment> out = new ArrayList<>();
        if (segmentCenters == null || segmentCenters.isEmpty()) {
            return out;
        }

        // 类型游标只向前推进，最近平滑点查询共用一次建立的空间索引。
        RouteKindResolver.Cursor cursor = new RouteKindResolver.Cursor();
        RoutePathPointIndex pathIndex = new RoutePathPointIndex(smoothedPath);

        // 逐段找最近的玩家路径点（只比较 XZ，因为高度本来就要覆盖）
        for (BlockPos center : segmentCenters) {
            RouteKind kind = cursor.advance(route, center);
            boolean fromPlayer = kind == RouteKind.BRIDGE || kind == RouteKind.TUNNEL;
            int height;
            // 桥隧使用控制点插值，无需先扫描所有平滑点再覆盖算出的高度。
            if (fromPlayer) {
                height = interpolatePlayerHeight(route, cursor.segmentIndex(), center);
            } else {
                int nearest = pathIndex.nearest(center);
                height = nearest >= 0 ? smoothedPath.get(nearest).getY() : center.getY();
            }

            out.add(new MappedSegment(kind, height, fromPlayer));
        }
        return out;
    }

    /** 在游标选定的控制点区间内插值，类型与高程使用同一区间。 */
    private static int interpolatePlayerHeight(PlayerRoute route, int segmentIdx,
                                               BlockPos at) {
        List<RoutePoint> pts = route.points();
        if (pts.isEmpty()) {
            return at.getY();
        }
        if (pts.size() == 1) {
            return pts.get(0).pos().getY();
        }

        int seg = segmentIdx;
        if (seg < 0 || seg + 1 >= pts.size()) {
            // 游标没给出有效段（例如空路线或越界）→ 退回全局最近段
            seg = nearestSegmentIndex(route, at);
        }
        if (seg < 0 || seg + 1 >= pts.size()) {
            return pts.get(0).pos().getY();
        }
        double t = RouteKindResolver.projectionT(route, seg, at);
        int ya = pts.get(seg).pos().getY();
        int yb = pts.get(seg + 1).pos().getY();
        return (int) Math.round(ya + (yb - ya) * t);
    }

    /** 全局最近段（仅在游标不可用时作为兜底）。 */
    private static int nearestSegmentIndex(PlayerRoute route, BlockPos at) {
        int best = -1;
        double bestD2 = Double.MAX_VALUE;
        for (int i = 0; i + 1 < route.pointCount(); i++) {
            double d2 = RouteKindResolver.distanceSqToSegment(route, i, at);
            if (d2 < bestD2) {
                bestD2 = d2;
                best = i;
            }
        }
        return best;
    }

}
