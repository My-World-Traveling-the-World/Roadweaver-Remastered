/* 文件职责：到达时间场的只读快照，以及沿一致的八邻边代价回溯路径。 */
package net.shiroha233.roadweaver.metric;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 到达时间场：从某个源点出发，走到每一点的最小代价。
 *
 * <h2>它能回答什么</h2>
 * <ul>
 *   <li>{@link #at} —— 到某点的最小代价（＝测地距离）</li>
 *   <li>{@link #pathTo} —— 到某点最近采样格的最短边路径</li>
 * </ul>
 *
 * <h2>一次求解，多个终点</h2>
 * <p>这是相对旧实现最大的结构优势：旧实现每对端点跑一次 A*，
 * 23 条连接花了 215 秒；这里同一个源点可以问任意多个终点。
 * 拓扑层（{@code topology}）因此可以直接用 N 次求解得到完整的两两距离矩阵。</p>
 *
 * <p>回溯的点都在网格上，曲线平滑和真实端点接线由上层负责。这样高度、障碍和下降方向
 * 读到的是同一组坐标，不会因为查询点离网格有几格就平移整条线。</p>
 *
 * @see FastMarchingSolver
 */
public final class ArrivalTimeField {

    private static final int[] DX = {1, -1, 0, 0, 1, 1, -1, -1};
    private static final int[] DZ = {0, 0, 1, -1, 1, -1, 1, -1};

    // null 只表示已验证布局的全不可达常量场，避免为无结果的请求创建网格存储。
    private final FmmValues times;
    private final GridLayout grid;
    private final FinslerMetric metric;
    private final FmmCostCache costs;
    private final int sourceIndex;

    ArrivalTimeField(double[] times, int minX, int minZ,
                     int width, int depth, int step, FinslerMetric metric) {
        this(times == null ? null : new FmmValues(times), new GridLayout(minX, minZ, width, depth, Math.max(1, step)),
                metric, null, denseSource(times));
    }

    // 只有手工构造的稠密参考场缺少源格。生产快照直接接收求解时的下标，避免扫描分页场。
    private static int denseSource(double[] times) {
        if (times == null) return -1;
        int source = -1;
        for (int i = 0; i < times.length; i++) {
            if (times[i] != 0.0) continue;
            if (source >= 0) return -1;
            source = i;
        }
        return source;
    }

    private ArrivalTimeField(FmmValues times, GridLayout grid, FinslerMetric metric,
                             FmmCostCache costs, int sourceIndex) {
        this.times = times;
        this.grid = grid;
        this.metric = metric;
        this.costs = costs;
        this.sourceIndex = sourceIndex;
    }

    /** 每次求解独占 values；后续源点新建工作区，不能清空已返回快照的页。 */
    static ArrivalTimeField snapshot(FmmValues times, GridLayout grid, FinslerMetric metric,
                                     FmmCostCache costs, int sourceIndex) {
        return new ArrivalTimeField(times, grid, metric, costs, sourceIndex);
    }

    /**
     * 全不可达的时间场。
     *
     * <p>源点落在硬障碍格或采样区域外时，{@link FastMarchingSolver#solve} 不抛异常，
     * 而是返回这个场：每格 at() 都是 ∞，上层按既有「不可达」路径优雅降级。</p>
     */
    public static ArrivalTimeField unreachable(int minX, int minZ, int width, int depth,
                                               int step, FinslerMetric metric) {
        // 即使源点不可达，也必须先验证布局，不能靠数组长度溢出返回伪快照。
        var grid = new GridLayout(minX, minZ, width, depth, Math.max(1, step));
        grid.arrayLength();
        return new ArrivalTimeField(null, grid, metric, null, -1);
    }

    /** 到该点的最小代价；不可达返回 {@link Double#POSITIVE_INFINITY}。 */
    public double at(int x, int z) {
        if (times == null || !contains(x, z)) return Double.POSITIVE_INFINITY;
        return times.get(indexOf(x, z));
    }

    /** 采样步长（格）。 */
    public int step() { return grid.step(); }

    /** 是否可达。 */
    public boolean reachable(int x, int z) {
        return Double.isFinite(at(x, z));
    }

    /** 点是否在场内。 */
    public boolean contains(int x, int z) {
        // 半开区间保持原语义，端点乘加升 long 避免靠近 int 边界时误判。
        return x >= minX() && x < (long) minX() + (long) width() * step()
                && z >= minZ() && z < (long) minZ() + (long) depth() * step();
    }

    /** 场宽（采样点数）。 */
    public int width() { return grid.columns(); }

    /** 场高（采样点数）。 */
    public int depth() { return grid.rows(); }

    /** 最小 x。 */
    public int minX() { return grid.minX(); }

    /** 最小 z。 */
    public int minZ() { return grid.minZ(); }

    /**
     * 回溯到指定点的路径。
     *
     * <p>每步选择满足 {@code T前驱 + 边代价 = T当前} 的邻格，传播与回溯共享
     * 同一个方向代价，避免用欧氏梯度重构出另一条路线。</p>
     *
     * <p>单源场有多条等价路径时，优先贴近吸附后的首尾连线，避免把轴向步和斜步
     * 分别堆在两端。多入口场没有唯一连线，按原有顺序回到可接入的零值格。</p>
     *
     * @return 从源格到目标格的方块坐标（含两格）；不可达或无法回到源格时返回空列表
     */
    public List<int[]> pathTo(int targetX, int targetZ) {
        if (times == null || !contains(targetX, targetZ)) return List.of();
        int index = indexOf(targetX, targetZ);
        if (!Double.isFinite(times.get(index))) return List.of();

        // 世界坐标只参与一次吸附；用网格索引走，禁行边和场值便不会检查不同的线。
        List<int[]> reversed = new ArrayList<>();
        int width = grid.columns(), depth = grid.rows(), step = grid.step();
        int minX = grid.minX(), minZ = grid.minZ();
        int ix = index % width, iz = index / width;
        var line = sourceIndex < 0 ? null : new TraceLine(ix, iz, sourceIndex % width - ix, sourceIndex / width - iz);
        for (int guard = times.size(); guard > 0; guard--) {
            int x = minX + ix * step, z = minZ + iz * step;
            reversed.add(new int[]{x, z});
            double current = times.get(ix + iz * width);
            if (current == 0.0) {
                Collections.reverse(reversed);
                return reversed;
            }
            int bestDirection = -1;
            double bestDifference = Double.POSITIVE_INFINITY;
            long bestOffset = Long.MAX_VALUE;
            double rounding = 2 * Math.ulp(current);
            for (int dir = 0; dir < DX.length; dir++) {
                int nx = ix + DX[dir], nz = iz + DZ[dir];
                if (nx < 0 || nx >= width || nz < 0 || nz >= depth) continue;
                double next = times.get(nx + nz * width);
                if (!(next < current)) continue;
                int nextX = minX + nx * step, nextZ = minZ + nz * step;
                if (blockedEdge(nextX, nextZ, x, z)) continue;
                if (DX[dir] != 0 && DZ[dir] != 0
                        && (!metric.isPassable(nextX, z) || !metric.isPassable(x, nextZ))) continue;
                double arrival = next + edgeCost(nx + nz * width, ix + iz * width, nextX, nextZ, x, z);
                double difference = Math.abs(arrival - current);
                // 等价轴步、斜步的累加顺序会影响末位。只合并舍入误差，不能把验收容差当作免费绕路额度。
                long offset = 0;
                if (line != null && difference <= rounding) {
                    difference = 0;
                    offset = line.offsetRank(nx, nz);
                }
                if (difference < bestDifference || (difference == bestDifference && offset < bestOffset)) {
                    bestOffset = offset;
                    bestDifference = difference;
                    bestDirection = dir;
                }
            }
            double tolerance = 1e-9 * Math.max(1.0, current);
            // 早停场中更远的格可能仍是暂定值；仅沿能重构当前冻结代价的边回溯。
            if (bestDirection < 0 || bestDifference > tolerance) break;
            ix += DX[bestDirection];
            iz += DZ[bestDirection];
        }
        return List.of();
    }

    private record TraceLine(int x, int z, long dx, long dz) {
        long offsetRank(int nx, int nz) {
            // 叉积与垂距成正比。恰好半格时按网格奇偶取同一侧，反向回溯也选同一个格。
            long cross = (nx - x) * dz - (nz - z) * dx;
            return 2 * Math.abs(cross) + ((nx + nz) & 1);
        }
    }

    private boolean blockedEdge(int x0, int z0, int x1, int z1) {
        return x1 > x0 || (x1 == x0 && z1 > z0)
                ? metric.blocksEdge(x0, z0, x1, z1)
                : metric.blocksEdge(x1, z1, x0, z0);
    }

    private double edgeCost(int from, int to, int x0, int z0, int x1, int z1) {
        return costs == null ? metric.edgeCost(x0, z0, x1, z1) : costs.edgeCost(from, to);
    }

    /**
     * 供历史算例比较八邻域的单位弧长下降量。生产回溯由 {@link #pathTo} 核对边代价。
     *
     * @param neighborTimes 8 邻域的 T，顺序与 {@code DX}/{@code DZ} 一致
     * @return 方向下标；没有任何严格下降的邻居时返回 {@code -1}
     */
    static int bestDescentDirection(double current, double[] neighborTimes) {
        int bestDir = -1;
        double bestRate = 0.0;
        for (int dir = 0; dir < 8; dir++) {
            double nt = neighborTimes[dir];
            if (!(nt < current - 1e-12)) continue;        // 必须严格下降，避免平台死循环
            double arc = (dir < 4) ? 1.0 : Math.sqrt(2.0); // 以 step 为单位的弧长
            double rate = (current - nt) / arc;
            if (rate > bestRate + 1e-15) {
                bestRate = rate;
                bestDir = dir;
            }
        }
        return bestDir;
    }

    /** 度量（供上层计算路径代价）。 */
    public FinslerMetric metric() { return metric; }

    /** 方块坐标 → 场下标（按步长就近吸附到最近的采样点）。 */
    private int indexOf(int x, int z) {
        return grid.snapX(x) + grid.snapZ(z) * grid.columns();
    }
}
