/* 文件职责：对同高直路按主轴逐格取站，避免把一次斜向移动拆成两个直角步。 */
package net.shiroha233.roadweaver.pathlogic.postprocess;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.postprocess.SplineHelper.Vec2d;

final class StraightRoadRasterizer {
    private StraightRoadRasterizer() {}

    /** 所有原始点都须落在端点直线取整后的站位上。桥头、变坡、回头弯仍使用曲线采样。 */
    static boolean matches(List<BlockPos> path, boolean[] bridgeMask) {
        for (boolean bridge : bridgeMask) if (bridge) return false;
        BlockPos start = path.getFirst(), end = path.getLast();
        long dx = (long) end.getX() - start.getX(), dz = (long) end.getZ() - start.getZ();
        if (dx == 0 || dz == 0) return false;
        long span = Math.max(Math.abs(dx), Math.abs(dz));
        long previous = -1;
        long previousMinor = 0;
        boolean alongX = Math.abs(dx) >= Math.abs(dz);
        for (BlockPos point : path) {
            long x = (long) point.getX() - start.getX(), z = (long) point.getZ() - start.getZ();
            long offset = alongX ? x * Long.signum(dx) : z * Long.signum(dz);
            long minor = alongX ? z * Long.signum(dz) : x * Long.signum(dx);
            if (point.getY() != start.getY() || offset <= previous || offset > span
                    || minor < previousMinor || minor - previousMinor > offset - previous
                    || Math.abs(x * dz - z * dx) > span / 2) return false;
            previous = offset;
            previousMinor = minor;
        }
        return true;
    }

    /** 保留已经过查障的折线作路幅边界，只有施工中心取整。浮点里程用于分配铺面列。 */
    static List<RoadSegmentPlacement> rasterize(List<BlockPos> path, int width) {
        var points = new ArrayList<Vec2d>();
        var centers = new ArrayList<BlockPos>();
        var distances = new ArrayList<Double>();
        var start = path.getFirst();
        points.add(new Vec2d(start.getX(), start.getZ()));
        centers.add(start);
        distances.add(0.0);
        double distance = 0;
        for (int i = 1; i < path.size(); i++) {
            BlockPos a = path.get(i - 1), b = path.get(i);
            int dx = b.getX() - a.getX(), dz = b.getZ() - a.getZ();
            int steps = Math.max(Math.abs(dx), Math.abs(dz));
            for (int j = 1; j <= steps; j++) {
                double x = a.getX() + (double) dx * j / steps;
                double z = a.getZ() + (double) dz * j / steps;
                var point = new Vec2d(x, z);
                distance += point.dist(points.getLast());
                points.add(point);
                centers.add(new BlockPos((int) Math.round(x), start.getY(), (int) Math.round(z)));
                distances.add(distance);
            }
        }
        return PathWidthRasterizer.rasterizeSegments(points, centers, distances, width);
    }
}
