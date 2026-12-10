/* 文件职责：计算粗路径的平面路段相交与路幅距离。 */
package net.shiroha233.roadweaver.planning.terrain;

final class CoarseRouteGeometry {
    private CoarseRouteGeometry() {}

    /** 用两个端点表示XZ平面上的一段中心线。 */
    record Segment(int fromX, int fromZ, int toX, int toZ) {}

    /** 只把严格穿越判为相交，共享端点或相切不算中心线互穿。 */
    static boolean crosses(Segment first, Segment second) {
        int c = sideOf(first, second.fromX(), second.fromZ());
        int d = sideOf(first, second.toX(), second.toZ());
        if (c * d >= 0) return false;
        return sideOf(second, first.fromX(), first.fromZ())
                * sideOf(second, first.toX(), first.toZ()) < 0;
    }

    /** 两条中心线间距落入给定路幅半径时返回真。 */
    static boolean withinWidth(Segment first, Segment second, int width) {
        double widthSquared = (double) width * width;
        return distanceSquared(second.toX(), second.toZ(), first) <= widthSquared
                || distanceSquared(second.fromX(), second.fromZ(), first) <= widthSquared
                || distanceSquared(first.fromX(), first.fromZ(), second) <= widthSquared
                || distanceSquared(first.toX(), first.toZ(), second) <= widthSquared;
    }

    private static int sideOf(Segment segment, int x, int z) {
        return Long.signum(((long) segment.toX() - segment.fromX()) * ((long) z - segment.fromZ())
                - ((long) segment.toZ() - segment.fromZ()) * ((long) x - segment.fromX()));
    }

    private static double distanceSquared(int x, int z, Segment segment) {
        double dx = (double) segment.toX() - segment.fromX();
        double dz = (double) segment.toZ() - segment.fromZ();
        double px = (double) x - segment.fromX();
        double pz = (double) z - segment.fromZ();
        double lengthSquared = dx * dx + dz * dz;
        if (lengthSquared == 0) return px * px + pz * pz;
        double progress = Math.clamp((px * dx + pz * dz) / lengthSquared, 0.0, 1.0);
        double offsetX = px - progress * dx;
        double offsetZ = pz - progress * dz;
        return offsetX * offsetX + offsetZ * offsetZ;
    }
}
