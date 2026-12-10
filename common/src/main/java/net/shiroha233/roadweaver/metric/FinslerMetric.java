/* 文件职责：把水平长度、方向坡度与障碍势折成路径搜索使用的方向边代价。 */
package net.shiroha233.roadweaver.metric;

/**
 * 为地形路径搜索计算方向相关的局部移动代价。
 *
 * <p>沿位置 {@code (x, z)} 的单位方向 {@code d} 行进时，局部代价倍率为
 * {@code 1 + gradeWeight * (gradient · d)^2 + obstacleWeight * max(0, potential)}，
 * 再乘可选的位置倍率。梯度单位是每个方块的高度变化率。</p>
 *
 * <p>离散边代价取边两端的方向代价平均值，再乘水平边长。{@link FastMarchingSolver}
 * 在八邻接网格上用这些边代价运行最短路传播；该网格解是方向代价模型的离散近似，
 * 不等同于连续空间测地线的精确解。</p>
 *
 * <p>软障碍通过势值增加代价。硬禁行点和边由 {@link #isPassable(int, int)} 与
 * {@link #blocksEdge(int, int, int, int)} 单独表达，求解器不会把它们当作高代价路线。</p>
 *
 * <h2>方向代价</h2>
 * <pre>
 * c(x, d) = (1 + λ_grade·(∇h(x)·d)² + λ_obs·max(0, V(x))) · S(x)
 * </pre>
 * <ul>
 *   <li>{@code d} 是单位水平行进方向；坡度惩罚取方向分量，不取梯度模长；</li>
 *   <li>{@code V(x)} 是软障碍势，负值不提供通行优惠；</li>
 *   <li>{@code S(x)} 是可选的位置倍率，未提供时为 {@code 1}。</li>
 * </ul>
 *
 * <h2>两个权重</h2>
 * <ul>
 *   <li>{@code gradeWeight} 越大越倾向避开方向坡度较大的路段；平方项对上坡与下坡对称计罚；</li>
 *   <li>{@code obstacleWeight} 越大越不愿经过正势值区域，但不会改变硬净空边界。</li>
 * </ul>
 * <p>权重控制软代价，不替代硬禁行点和边。硬约束由本类的可通行查询及求解器的边检查处理；
 * 路线后续的平滑与施工验收还会按各自输入执行约束检查。</p>
 *
 * @see FastMarchingSolver
 * @see TerrainField
 * @see ObstacleField
 */
public final class FinslerMetric {

    /** 出厂坡罚权重。经验起点，真机标定后再调。 */
    public static final double DEFAULT_GRADE_WEIGHT = 1.0;
    /** 出厂避障权重。 */
    public static final double DEFAULT_OBSTACLE_WEIGHT = 4.0;

    private final TerrainField terrain;
    private final ObstacleField obstacles;
    private final double gradeWeight;
    private final double obstacleWeight;
    private final CostScale costScale;
    private final EdgeBlock edgeBlock;

    /** 位置代价倍率：给桥位共用这类软偏好留端口，度量层无需认识配置或世界。 */
    @FunctionalInterface
    public interface CostScale {
        double at(int x, int z);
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
        if (terrain == null) throw new IllegalArgumentException("terrain 不能为 null");
        this.terrain = terrain;
        this.obstacles = obstacles == null ? ObstacleField.NONE : obstacles;
        this.gradeWeight = Math.max(0.0, gradeWeight);
        this.obstacleWeight = Math.max(0.0, obstacleWeight);
        this.costScale = costScale;
        this.edgeBlock = edgeBlock;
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
        return length * (from + to) * 0.5;
    }

    /** 将方向代价写为二次型系数，供八邻格传播按需计算任意边方向。 */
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

    /**
     * 该点是否可通行（＝障碍场没把它标成绝对不可通行）。
     *
     * <p>求解器必须先问这个再看代价 —— 不可通行的格子<b>不进队列</b>，
     * 而不是给一个很大的代价。这样「连通性」才是真的连通性。</p>
     */
    public boolean isPassable(int x, int z) {
        return !obstacles.impassable(x, z);
    }

    /** 没配置禁行走廊时不需要预计算边掩码。 */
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
