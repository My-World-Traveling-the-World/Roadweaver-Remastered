/* 文件职责：把水平长度、方向坡度与障碍势折成路径搜索使用的方向边代价。 */
package net.shiroha233.roadweaver.metric;

/**
 * {@link FastMarchingSolver} 在八邻域网格上按方向边代价传播。每条边取两端单位代价
 * 的均值乘水平边长，得到离散路径代价。
 *
 * <p>设 d 为单位行进方向，V 为软障碍势，S 为位置倍率。单位代价为
 * {@code (1 + gradeWeight × (∇h · d)² + obstacleWeight × max(0, V)) × S}。
 * 坡度只取沿行进方向的分量，上下坡对称计罚。位置倍率默认取一，可叠加水域代价和共桥优惠。</p>
 *
 * <p>硬禁行由 {@link #isPassable} 和 {@link #blocksEdge} 分别查询。
 * 单独调用 {@link #edgeCost} 只计算软代价，使用者还需检查通行条件。</p>
 */
public final class FinslerMetric {

    /** 工厂方法使用的默认坡罚权重，生产寻路从本轮配置取值。 */
    public static final double DEFAULT_GRADE_WEIGHT = 1.0;
    /** 出厂避障权重。 */
    public static final double DEFAULT_OBSTACLE_WEIGHT = 4.0;

    private final TerrainField terrain;
    private final ObstacleField obstacles;
    private final double gradeWeight;
    private final double obstacleWeight;
    private final CostScale costScale;
    private final EdgeBlock edgeBlock;
    private final CrossingCost crossingCost;

    /** 位置代价倍率：给桥位共用这类软偏好留端口，度量层无需认识配置或世界。 */
    @FunctionalInterface
    public interface CostScale {
        double at(int x, int z);
    }

    /** 由道路规划提供的附加边代价。正反向边使用同一口径。 */
    @FunctionalInterface
    public interface CrossingCost {
        double penalty(int x0, int z0, int x1, int z1, double length);
    }

    /** 绝对禁止通过的边：粗网格的两端可能合法，边本身仍可能穿过窄禁区。 */
    @FunctionalInterface
    public interface EdgeBlock {
        boolean blocks(int x0, int z0, int x1, int z1);
    }

    /** 地形与障碍权重共同定义方向代价，障碍势和硬禁行仍由调用方提供。
     *
     * @param terrain        地形场
     * @param obstacles      障碍势场（可用 {@link ObstacleField#NONE}）
     * @param gradeWeight    坡罚权重（&gt;= 0）
     * @param obstacleWeight 避障权重（&gt;= 0）
     */
    public FinslerMetric(TerrainField terrain, ObstacleField obstacles,
                         double gradeWeight, double obstacleWeight) {
        this(terrain, obstacles, gradeWeight, obstacleWeight, null, null);
    }

    public FinslerMetric(TerrainField terrain, ObstacleField obstacles,
                         double gradeWeight, double obstacleWeight, CostScale costScale, EdgeBlock edgeBlock) {
        this(terrain, obstacles, gradeWeight, obstacleWeight, costScale, edgeBlock, null);
    }

    public FinslerMetric(TerrainField terrain, ObstacleField obstacles, double gradeWeight,
                         double obstacleWeight, CostScale costScale, EdgeBlock edgeBlock, CrossingCost crossingCost) {
        if (terrain == null) throw new IllegalArgumentException("terrain 不能为 null");
        this.terrain = terrain;
        this.obstacles = obstacles == null ? ObstacleField.NONE : obstacles;
        this.gradeWeight = Math.max(0.0, gradeWeight);
        this.obstacleWeight = Math.max(0.0, obstacleWeight);
        this.costScale = costScale;
        this.edgeBlock = edgeBlock;
        this.crossingCost = crossingCost;
    }

    /** 用出厂权重构造。 */
    public static FinslerMetric of(TerrainField terrain, ObstacleField obstacles) {
        return new FinslerMetric(terrain, obstacles,
                DEFAULT_GRADE_WEIGHT, DEFAULT_OBSTACLE_WEIGHT);
    }

    /** 地形场（求解器需要它的边界）。 */
    public TerrainField terrain() { return terrain; }

    /**
     * 方向代价：沿 {@code (dirX, dirZ)} 走单位长度的相对代价。
     *
     * @return 正代价（启用优惠时允许小于 1）；方向为零向量时返回 1
     */
    public double cost(int x, int z, double dirX, double dirZ) {
        double len = Math.hypot(dirX, dirZ);
        if (len < 1e-12) return 1.0;
        double ux = dirX / len;
        double uz = dirZ / len;
        double[] g = terrain.gradient(x, z);
        double along = g[0] * ux + g[1] * uz;
        return Math.max(1e-9, (1.0 + gradeWeight * along * along + obstacleCost(x, z))
                * Math.max(1e-9, scaleAt(x, z)));
    }

    /** 两端方向代价取均值，沿实际边长计算离散路线代价。 */
    public double edgeCost(int x0, int z0, int x1, int z1) {
        double dx = (double) x1 - x0, dz = (double) z1 - z0;
        double length = Math.hypot(dx, dz);
        if (length < 1e-12) return 0.0;
        double from = cost(x0, z0, dx, dz);
        double to = cost(x1, z1, dx, dz);
        return length * (from + to) * 0.5 + crossingPenalty(x0, z0, x1, z1, length);
    }

    boolean hasCrossingCost() { return crossingCost != null; }

    double crossingPenalty(int x0, int z0, int x1, int z1, double length) {
        return crossingCost == null ? 0 : crossingCost.penalty(x0, z0, x1, z1, length);
    }

    /** 缓存单位方向的二次型系数。斜向边计算时须保留两倍交叉项，才能区分顺坡与沿等高线移动。 */
    void writeDirectionalCosts(int x, int z, int index, double[] costXX, double[] costZZ, double[] costXZ) {
        double[] g = terrain.gradient(x, z);
        double scale = Math.max(1e-9, scaleAt(x, z));
        double base = (1.0 + obstacleCost(x, z)) * scale;
        double grade = gradeWeight * scale;
        costXX[index] = Math.max(1e-9, base + grade * g[0] * g[0]);
        costZZ[index] = Math.max(1e-9, base + grade * g[1] * g[1]);
        costXZ[index] = grade * g[0] * g[1];
    }

    static double directionalCost(double ux, double uz, int index,
                                  double[] costXX, double[] costZZ, double[] costXZ) {
        return costXX[index] * ux * ux + costZZ[index] * uz * uz
                + 2.0 * costXZ[index] * ux * uz;
    }

    private double obstacleCost(int x, int z) {
        return obstacleWeight * Math.max(0.0, obstacles.potential(x, z));
    }

    private double scaleAt(int x, int z) {
        return costScale == null ? 1.0 : costScale.at(x, z);
    }

    /** 各向同性基线代价，用于测试对照；生产传播使用方向边代价。 */
    public double isotropicCost(int x, int z) {
        double[] g = terrain.gradient(x, z);
        double slope2 = g[0] * g[0] + g[1] * g[1];
        return (1.0 + gradeWeight * slope2 + obstacleCost(x, z)) * scaleAt(x, z);
    }

    /** 检查格点的硬禁行标记，两点之间的移动边另行检查。 */
    public boolean isPassable(int x, int z) {
        return !obstacles.impassable(x, z);
    }

    /** 平地直连只适用于无坡罚、无障碍势、无水域加价或借道优惠的列。各项分开判断以免相互抵消。 */
    public boolean isNeutralGround(int x, int z, int height) {
        return terrain.contains(x, z) && isPassable(x, z) && hasNeutralCost(x, z, height);
    }

    /** 接线已查真实占用。只在采样点本身沿用格点硬禁，避免把格间窄口吸附到墙上。 */
    public boolean isNeutralConnectorGround(int x, int z, int height) {
        int step = terrain.step();
        boolean onGrid = ((long) x - terrain.minX()) % step == 0 && ((long) z - terrain.minZ()) % step == 0;
        return terrain.contains(x, z) && (!onGrid || isPassable(x, z)) && hasNeutralCost(x, z, height);
    }

    private boolean hasNeutralCost(int x, int z, int height) {
        if (terrain.height(x, z) != height
                || obstacles.potential(x, z) > 0 || scaleAt(x, z) != 1.0) return false;
        double[] gradient = terrain.gradient(x, z);
        return gradient[0] == 0 && gradient[1] == 0;
    }

    /** 是否提供了独立的边禁行判据。 */
    public boolean hasEdgeBlock() {
        return edgeBlock != null;
    }

    public boolean blocksEdge(int x0, int z0, int x1, int z1) {
        return edgeBlock != null && edgeBlock.blocks(x0, z0, x1, z1);
    }

    /** 坡罚权重。 */
    public double gradeWeight() { return gradeWeight; }

    /** 避障权重。 */
    public double obstacleWeight() { return obstacleWeight; }
}
