/* 文件职责：按方块列核对网格边、平滑线和端点接边的实际占用。 */
package net.shiroha233.roadweaver.band;

public final class BandEdgeClearance {
    private BandEdgeClearance() {}

    /** 从方块中心走到中心，以半格比较过界时刻，经过公共角时同时检查两侧列。 */
    public static boolean blocked(int x, int z, int endX, int endZ, ElasticBandSolver.BlockedCheck obstacle) {
        int sx = Integer.compare(endX, x), sz = Integer.compare(endZ, z);
        long dx = Math.abs((long) endX - x), dz = Math.abs((long) endZ - z);
        for (long nextX = 1, nextZ = 1; ; ) {
            if (obstacle.blocked(x, z)) return true;
            if (x == endX && z == endZ) return false;
            int order = x == endX ? 1 : z == endZ ? -1 : Long.compare(nextX * dz, nextZ * dx);
            if (order == 0 && (obstacle.blocked(x + sx, z) || obstacle.blocked(x, z + sz))) return true;
            if (order <= 0) {
                x += sx;
                nextX += 2;
            }
            if (order >= 0) {
                z += sz;
                nextZ += 2;
            }
        }
    }
}
