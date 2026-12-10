/* 文件职责：统一平滑、施工和预览的控制点区间类型判定。 */
package net.shiroha233.roadweaver.route;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;

/**
 * 控制点i到i+1之间的区间类型取控制点i，交界点等距时保留较早区间。
 * 按XZ投影选择区间；按路线顺序读取时可使用单调游标，累计扫描为线性复杂度。
 */
public final class RouteKindResolver {

    private RouteKindResolver() {
    }

    /**
     * 单调前移的段游标。
     *
     * <p>{@link #advance} 传入的点必须沿路径**单调前进**（施工中心、渲染路径点
     * 都满足）。若传入顺序错乱的点，游标会停在当前位置 —— 结果退化为
     * 「沿用上一次的段」，而不是抛异常。</p>
     */
    public static final class Cursor {

        private int segment;

        public Cursor() {
            this(0);
        }

        public Cursor(int startSegment) {
            this.segment = Math.max(0, startSegment);
        }

        /** 当前段下标。 */
        public int segmentIndex() {
            return segment;
        }

        /** 当前段的参数（投影在段内的 0..1 位置）。 */
        public double lastT() {
            return lastT;
        }

        private double lastT;

        /**
         * 推进到「包含 {@code at} 的那一段」并返回其类型。
         *
         * @return 段类型；路线不足两点时返回 {@link RouteKind#ROAD}
         */
        public RouteKind advance(PlayerRoute route, BlockPos at) {
            if (route == null || at == null) {
                return RouteKind.ROAD;
            }
            int n = route.segmentCount();
            if (n <= 0) {
                return RouteKind.ROAD;
            }
            if (segment >= n) {
                segment = n - 1;
            }
            // 只前进：下一个区间更近才走。因为点沿路径单调前进，
            // 这样收敛到的就是「该点所在的段」，且总体是线性的。
            double current = distanceSqToSegment(route, segment, at);
            while (segment + 1 < n) {
                double next = distanceSqToSegment(route, segment + 1, at);
                if (next < current) {
                    segment++;
                    current = next;
                } else {
                    break;
                }
            }
            lastT = projectionT(route, segment, at);
            // ★ 规则 A：段类型 = 该段**起点**控制点的 kind
            return route.kindOfSegment(segment);
        }

        /** 手工跳回某一段（用于「每段独立重算」的场景）。 */
        public void reset(int startSegment) {
            this.segment = Math.max(0, startSegment);
        }
    }

    /**
     * 一次算完：为给定点求它所在的段下标（无游标）。
     *
     * <p>用于点数很少的场合（如单段校验）；大批量请用 {@link Cursor}。</p>
     */
    public static int segmentIndexAt(PlayerRoute route, BlockPos at) {
        if (route == null || at == null || route.segmentCount() <= 0) {
            return -1;
        }
        int best = -1;
        double bestD2 = Double.MAX_VALUE;
        for (int i = 0; i < route.segmentCount(); i++) {
            double d2 = distanceSqToSegment(route, i, at);
            if (d2 < bestD2) {
                bestD2 = d2;
                best = i;
            }
        }
        return best;
    }

    /** 点所在的段类型（规则 A）。 */
    public static RouteKind kindAt(PlayerRoute route, BlockPos at) {
        int idx = segmentIndexAt(route, at);
        return idx < 0 ? RouteKind.ROAD : route.kindOfSegment(idx);
    }

    /**
     * 为整条路径逐点算段类型。
     *
     * <p>渲染器只需要它（不需要投影参数），所以单独给一个便捷方法。</p>
     */
    public static List<RouteKind> kindsAlong(PlayerRoute route, List<BlockPos> path) {
        List<RouteKind> out = new ArrayList<>();
        if (route == null || path == null || path.isEmpty() || route.segmentCount() <= 0) {
            return out;
        }
        Cursor cursor = new Cursor();
        for (BlockPos p : path) {
            out.add(cursor.advance(route, p));
        }
        return out;
    }

    // ─────────────────── 几何 ───────────────────

    /** 点到「控制点 i → i+1」这段线段的 XZ 距离平方。 */
    static double distanceSqToSegment(PlayerRoute route, int index, BlockPos at) {
        if (route == null || index < 0 || index + 1 >= route.pointCount()) {
            return Double.MAX_VALUE;
        }
        BlockPos a = route.point(index).pos();
        BlockPos b = route.point(index + 1).pos();
        double ax = a.getX(), az = a.getZ();
        double dx = b.getX() - ax, dz = b.getZ() - az;
        double len2 = dx * dx + dz * dz;
        double t = len2 < 1e-6 ? 0
                : ((at.getX() - ax) * dx + (at.getZ() - az) * dz) / len2;
        t = Math.max(0, Math.min(1, t));
        double px = ax + dx * t;
        double pz = az + dz * t;
        return (px - at.getX()) * (px - at.getX()) + (pz - at.getZ()) * (pz - at.getZ());
    }

    /** 点在「控制点 i → i+1」段内的投影参数（0..1，已钳制）。 */
    static double projectionT(PlayerRoute route, int index, BlockPos at) {
        if (route == null || index < 0 || index + 1 >= route.pointCount()) {
            return 0;
        }
        BlockPos a = route.point(index).pos();
        BlockPos b = route.point(index + 1).pos();
        double ax = a.getX(), az = a.getZ();
        double dx = b.getX() - ax, dz = b.getZ() - az;
        double len2 = dx * dx + dz * dz;
        if (len2 < 1e-6) {
            return 0;
        }
        double t = ((at.getX() - ax) * dx + (at.getZ() - az) * dz) / len2;
        return Math.max(0, Math.min(1, t));
    }
}
