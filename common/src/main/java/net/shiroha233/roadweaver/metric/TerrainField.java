/* 文件职责：度量层的地形输入端口，提供方块坐标的高度与方向坡度。 */
package net.shiroha233.roadweaver.metric;

/**
 * 为 {@link FinslerMetric} 提供方块坐标下的地形高度与梯度。道路规划通过
 * {@code StridedTerrainField} 接入粗网格采样，求解器按步长与区域边界确定网格规模。
 * 软障碍和硬禁行由独立的 {@link ObstacleField} 及边查询提供。
 */
public interface TerrainField {

    /** 该点的地形高度（格）。 */
    int height(int x, int z);

    /**
     * 返回沿水平两轴每格的高度变化率 {@code [dh/dx, dh/dz]}。默认取相邻方块做中心差分，
     * 边界处按实际可用距离做单侧差分，某轴仅含一格时对应分量为零。
     */
    default double[] gradient(int x, int z) {
        int xm = Math.max(minX(), x - 1);
        int xp = Math.min(maxX(), x + 1);
        int zm = Math.max(minZ(), z - 1);
        int zp = Math.min(maxZ(), z + 1);

        double gx = (xp == xm) ? 0.0
                : (height(xp, z) - height(xm, z)) / (double) (xp - xm);
        double gz = (zp == zm) ? 0.0
                : (height(x, zp) - height(x, zm)) / (double) (zp - zm);
        return new double[]{gx, gz};
    }

    /** 可行区域的最小 x（含）。 */
    int minX();

    /** 可行区域的最大 x（含）。 */
    int maxX();

    /** 可行区域的最小 z（含）。 */
    int minZ();

    /** 可行区域的最大 z（含）。 */
    int maxZ();

    /** 相邻采样点的水平间距，默认一格。高度和梯度查询始终接收方块坐标。 */
    default int step() {
        return 1;
    }

    /** 沿 x 的采样点数 = ⌊(maxX−minX)/step⌋ + 1。 */
    default int columns() {
        // 方块差值先升 long；世界坐标跨越零点时也不能把大跨度算成负数。
        return Math.toIntExact(((long) maxX() - minX()) / step() + 1);
    }

    /** 沿 z 的采样点数 = ⌊(maxZ−minZ)/step⌋ + 1。 */
    default int rows() {
        return Math.toIntExact(((long) maxZ() - minZ()) / step() + 1);
    }

    /** 可行区域宽度（格，含两端）。 */
    default int width() {
        return Math.toIntExact((long) maxX() - minX() + 1);
    }

    /** 沿 Z 轴的方块数，含两端。 */
    default int depth() {
        return Math.toIntExact((long) maxZ() - minZ() + 1);
    }

    /** 点是否在可行区域内。 */
    default boolean contains(int x, int z) {
        return x >= minX() && x <= maxX() && z >= minZ() && z <= maxZ();
    }
}
