/* 文件职责：按候选边计算网格测地权重，为拓扑选边提供稠密或稀疏矩阵。 */
package net.shiroha233.roadweaver.topology;

import java.util.Arrays;
import java.util.BitSet;
import java.util.List;

import net.shiroha233.roadweaver.metric.ArrivalTimeField;
import net.shiroha233.roadweaver.metric.FastMarchingSolver;
import net.shiroha233.roadweaver.metric.FinslerMetric;

/**
 * 每个源点至多求解一次到达时间场，同一行的目标共用传播结果。
 * 端点按地形步长吸附到网格，边权取两向离散到达时间的较小值，不含真实端点的短接代价。
 * 半径和端点准入条件只筛选候选边，传播仍可在地形网格内绕行。
 * <p>保留所有输入节点。未获准入和不可达的异点对均以正无穷表示，选树只访问有限边。</p>
 *
 * @see MinimumSpanningTree
 */
public final class GeodesicMatrix {

    private final List<RoadNode> nodes;
    private final double[][] distances;
    // 稀疏行的目标下标与权重逐项对应，稠密行直接按节点列表下标访问。
    private final int[][] targets;

    private GeodesicMatrix(List<RoadNode> nodes, double[][] distances, int[][] targets) {
        this.nodes = List.copyOf(nodes);
        this.distances = distances;
        this.targets = targets;
    }

    /**
     * 对每个节点求解并填满矩阵。
     *
     * @param metric 度量（内含地形与障碍）
     * @param nodes  节点列表（至少 1 个）
     */
    public static GeodesicMatrix build(FinslerMetric metric, List<RoadNode> nodes) {
        return build(metric, nodes, null);
    }

    /** 只等待可能入选的终点冻结，候选限制允许传播经过其他格子。 */
    public static GeodesicMatrix build(FinslerMetric metric, List<RoadNode> nodes,
                                       MinimumSpanningTree.EdgeFilter allowed) {
        validate(metric, nodes);
        return measure(metric, nodes, null, allowed == null ? null : candidateTargets(nodes.size(), allowed));
    }

    /** 只为有限半径的稀疏图省去全量枚举；精确的三维判据由端点所有方传入。 */
    public static GeodesicMatrix buildWithin(FinslerMetric metric, List<RoadNode> nodes,
                                             int radius, MinimumSpanningTree.EdgeFilter allowed) {
        validate(metric, nodes);
        if (radius <= 0 || allowed == null) return build(metric, nodes, allowed);
        int[][] nearby = TopologyCandidates.nearby(nodes, radius, allowed);
        return nearby == null ? build(metric, nodes, allowed) : measure(metric, nodes, nearby, null);
    }

    private static void validate(FinslerMetric metric, List<RoadNode> nodes) {
        if (metric == null) throw new IllegalArgumentException("metric 不能为 null");
        if (nodes == null || nodes.isEmpty()) throw new IllegalArgumentException("节点列表不能为空");
    }

    private static GeodesicMatrix measure(FinslerMetric metric, List<RoadNode> nodes,
                                           int[][] candidates, BitSet[] denseCandidates) {
        boolean sparse = candidates != null;
        int n = nodes.size();
        double[][] d = new double[n][];
        FastMarchingSolver solver = new FastMarchingSolver(metric);

        // 预存节点坐标供不同源点复用。目标格全部冻结或传播队列耗尽时结束当前行。
        int[] nodeXs = new int[n];
        int[] nodeZs = new int[n];
        for (int j = 0; j < n; j++) {
            nodeXs[j] = nodes.get(j).x();
            nodeZs[j] = nodes.get(j).z();
        }

        for (int i = 0; i < n; i++) {
            RoadNode from = nodes.get(i);
            // 密集受限图只解包当前行，避免同时保留整份整数邻接表和稠密权重。
            int[] selected = sparse ? candidates[i]
                    : denseCandidates == null ? null : denseCandidates[i].stream().toArray();
            int count = selected == null ? n : selected.length;
            double[] row = d[i] = new double[sparse ? count : n];
            Arrays.fill(row, Double.POSITIVE_INFINITY);
            if (!sparse) row[i] = 0.0;
            // 无合法邻居的节点没有任何可用边，不必初始化场或扫整幅地图。
            if (count == 0 || !metric.terrain().contains(from.x(), from.z())) continue;

            int[] xs = nodeXs, zs = nodeZs;
            if (selected != null && count < n - 1) {
                xs = new int[count];
                zs = new int[count];
                for (int k = 0; k < count; k++) {
                    xs[k] = nodeXs[selected[k]];
                    zs[k] = nodeZs[selected[k]];
                }
            }
            // 每行独立求解，保留离散格式里可能不同的正反向权重。
            ArrivalTimeField field = solver.solveReachingAll(from.x(), from.z(), xs, zs);
            for (int k = 0; k < count; k++) {
                int j = selected == null ? k : selected[k];
                if (i != j) row[sparse ? k : j] = field.at(nodeXs[j], nodeZs[j]);
            }
        }

        // 选树使用无向边，两个方向只要有一个有限值就能提供边权。
        for (int i = 0; i < n; i++) {
            if (sparse) {
                for (int k = 0; k < candidates[i].length; k++) {
                    int j = candidates[i][k];
                    if (j <= i) continue;
                    int reverse = Arrays.binarySearch(candidates[j], i);
                    double min = Math.min(d[i][k], d[j][reverse]);
                    d[i][k] = min;
                    d[j][reverse] = min;
                }
            } else {
                for (int j = i + 1; j < n; j++) {
                    double min = Math.min(d[i][j], d[j][i]);
                    d[i][j] = min;
                    d[j][i] = min;
                }
            }
        }
        return new GeodesicMatrix(nodes, d, sparse ? candidates : null);
    }

    private static BitSet[] candidateTargets(int size, MinimumSpanningTree.EdgeFilter allowed) {
        BitSet[] targets = new BitSet[size];
        for (int i = 0; i < size; i++) targets[i] = new BitSet(size);
        // 沿用 Kruskal 的 (较小下标, 较大下标) 契约，只调用一次准入条件。
        for (int from = 0; from < size; from++) {
            for (int to = from + 1; to < size; to++) {
                if (!allowed.allows(from, to)) continue;
                targets[from].set(to);
                targets[to].set(from);
            }
        }
        return targets;
    }

    /** 节点列表（不可变）。 */
    public List<RoadNode> nodes() { return nodes; }

    /** 节点数。 */
    public int size() { return nodes.size(); }

    /** 对角线为零，未准入或双向均不可达的异点对返回正无穷。 */
    public double distance(int i, int j) {
        if (targets == null) return distances[i][j];
        if (i == j) return 0.0;
        int slot = Arrays.binarySearch(targets[i], j);
        return slot < 0 ? Double.POSITIVE_INFINITY : distances[i][slot];
    }

    @FunctionalInterface
    public interface FiniteEdgeConsumer {
        void accept(int from, int to, double weight);
    }

    /** 仅访问有限权重的无向边；按 (from,to) 保序以维持同权决策。 */
    public void forEachFiniteEdge(FiniteEdgeConsumer consumer) {
        for (int i = 0; i < distances.length; i++) {
            double[] row = distances[i];
            if (targets == null) {
                for (int j = i + 1; j < row.length; j++) {
                    if (Double.isFinite(row[j])) consumer.accept(i, j, row[j]);
                }
            } else {
                for (int k = 0; k < row.length; k++) {
                    int j = targets[i][k];
                    if (j > i && Double.isFinite(row[k])) consumer.accept(i, j, row[k]);
                }
            }
        }
    }

    /** 两节点在矩阵中是否有有限权重，节点自身也返回真。 */
    public boolean reachable(int i, int j) {
        // 稀疏行的槽位不是节点编号；沿用距离查询对未准入边和对角线的定义。
        return Double.isFinite(distance(i, j));
    }

    /** 某节点是否与至少一个其他节点连通。 */
    public boolean hasAnyConnection(int i) {
        if (targets != null) {
            for (double weight : distances[i]) if (Double.isFinite(weight)) return true;
            return false;
        }
        for (int j = 0; j < nodes.size(); j++) {
            if (i != j && reachable(i, j)) return true;
        }
        return false;
    }

    /** 全部输入节点中，与任何其他节点均无有限边相连的节点总数。 */
    public int isolatedCount() {
        int count = 0;
        for (int i = 0; i < nodes.size(); i++) {
            if (!hasAnyConnection(i)) count++;
        }
        return count;
    }
}
