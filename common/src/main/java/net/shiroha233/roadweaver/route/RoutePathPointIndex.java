/* 文件职责：为手绘平滑路径建立二维最近点索引，保留等距时的原始站序。 */
package net.shiroha233.roadweaver.route;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import net.minecraft.core.BlockPos;

/** 平面坐标重复时保留最早站点，查询结果与原线性扫描一致。 */
final class RoutePathPointIndex {
    private record Point(BlockPos pos, int index) {}
    private record Node(Point point, boolean xAxis, Node low, Node high) {}
    private final Node root;

    RoutePathPointIndex(List<BlockPos> path) {
        var unique = new HashMap<Long, Point>();
        if (path != null) for (int i = 0; i < path.size(); i++) {
            BlockPos point = path.get(i);
            long key = ((long) point.getX() << 32) | (point.getZ() & 0xffffffffL);
            unique.putIfAbsent(key, new Point(point, i));
        }
        root = build(new ArrayList<>(unique.values()), true);
    }

    int nearest(BlockPos at) {
        Point point = nearest(root, at, null);
        return point == null ? -1 : point.index();
    }

    private static Node build(List<Point> points, boolean xAxis) {
        if (points.isEmpty()) return null;
        points.sort(Comparator.comparingInt((Point p) -> coordinate(p.pos(), xAxis))
                .thenComparingInt(Point::index));
        int middle = points.size() / 2;
        return new Node(points.get(middle), xAxis,
                build(points.subList(0, middle), !xAxis),
                build(points.subList(middle + 1, points.size()), !xAxis));
    }

    private static Point nearest(Node node, BlockPos at, Point best) {
        if (node == null) return best;
        Point point = node.point();
        double distance = distanceSquared(point, at);
        double previous = best == null ? Double.POSITIVE_INFINITY : distanceSquared(best, at);
        if (distance < previous || distance == previous && point.index() < best.index()) best = point;
        double offset = (double) coordinate(at, node.xAxis()) - coordinate(point.pos(), node.xAxis());
        best = nearest(offset < 0 ? node.low() : node.high(), at, best);
        if (offset * offset <= distanceSquared(best, at)) {
            best = nearest(offset < 0 ? node.high() : node.low(), at, best);
        }
        return best;
    }

    private static int coordinate(BlockPos point, boolean xAxis) {
        return xAxis ? point.getX() : point.getZ();
    }

    private static double distanceSquared(Point point, BlockPos at) {
        double dx = (double) point.pos().getX() - at.getX();
        double dz = (double) point.pos().getZ() - at.getZ();
        return dx * dx + dz * dz;
    }
}
