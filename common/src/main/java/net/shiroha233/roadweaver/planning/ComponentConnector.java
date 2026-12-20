/* 文件职责：按长度、夹角和连接度约束，为不同路网连通块补边。 */
package net.shiroha233.roadweaver.planning;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;

/**
 * 区域规划在主拓扑之后调用，沿用现有有效连接并按距离从短到长尝试跨连通块的候选。
 * 端点按二维坐标匹配，过滤、失败和保护缺口状态不作为连通依据。
 * 每次补边仍受长度、与已有连接的最小夹角以及无向连接度上限约束。
 */
public final class ComponentConnector {

    private ComponentConnector() {}

    /**
     * 连通块补边。
     *
     * @param points          结构点及已有边和主拓扑插入的中间节点，按二维坐标去重
     * @param base            已有的边（这些边已经把一些点连起来了）
     * @param maxJoinLenBlocks 补边的最大长度（格）
     * @param minAngleDeg     补边与已有边的最小夹角（度）
     * @param degreeCap       每个点的最大无向连接度
     * @return 新增的边（不含已有的）
     */
    public static List<StructureConnection> connectComponents(List<BlockPos> points,
                                                               List<StructureConnection> base,
                                                               int maxJoinLenBlocks,
                                                               double minAngleDeg,
                                                               int degreeCap) {
        return connectComponents(points, base, maxJoinLenBlocks, minAngleDeg, degreeCap, edge -> true, edge -> true);
    }

    /** 只创建穿过本区的补边，玩家禁用的边也不参与合并。 */
    static List<StructureConnection> connectComponents(List<BlockPos> points, List<StructureConnection> base,
            int maxJoinLenBlocks, double minAngleDeg, int degreeCap, Predicate<StructureConnection> touchesCore,
            Predicate<StructureConnection> allowed) {
        int n = points != null ? points.size() : 0;
        if (n < 2) return List.of();
        long maxD2 = maxJoinLenBlocks > 0 ? (long) maxJoinLenBlocks * (long) maxJoinLenBlocks : Long.MAX_VALUE;
        double minCos = Math.cos(Math.toRadians(Math.max(0.0, Math.min(89.0, minAngleDeg))));

        List<List<Integer>> adj = new ArrayList<>(n);
        for (int i = 0; i < n; i++) adj.add(new ArrayList<>());

        int[] parent = new int[n];
        for (int i = 0; i < n; i++) parent[i] = i;
        java.util.HashMap<Long, Integer> index = new java.util.HashMap<>(n * 2);
        for (int i = 0; i < n; i++) {
            index.put(PlanningUtils.pos2dKey(points.get(i)), i);
        }

        java.util.function.IntUnaryOperator find = new java.util.function.IntUnaryOperator() {
            @Override public int applyAsInt(int x) { while (parent[x] != x) { parent[x] = parent[parent[x]]; x = parent[x]; } return x; }
        };
        java.util.function.BiConsumer<Integer, Integer> unite = (a, b) -> {
            int ra = find.applyAsInt(a);
            int rb = find.applyAsInt(b);
            if (ra != rb) parent[rb] = ra;
        };

        Set<Long> unavailable = new HashSet<>();
        if (base != null) {
            for (StructureConnection c : base) {
                Integer ia = index.get(PlanningUtils.pos2dKey(c.from()));
                Integer ib = index.get(PlanningUtils.pos2dKey(c.to()));
                if (ia == null || ib == null) continue;
                // 发布时按二维端点去重。失效边仍占键，不能用来证明连通，也不能再次选中。
                if (c.status() == ConnectionStatus.PROTECTED_GAP || c.status() == ConnectionStatus.FILTERED
                        || c.status() == ConnectionStatus.FAILED) {
                    unavailable.add(pairKey(Math.min(ia, ib), Math.max(ia, ib)));
                    continue;
                }
                unite.accept(ia, ib);
                adj.get(ia).add(ib);
                adj.get(ib).add(ia);
            }
        }

        record Pair(int a, int b, long d2, StructureConnection edge) {}
        List<Pair> cand = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            for (int j = i + 1; j < n; j++) {
                if (find.applyAsInt(i) == find.applyAsInt(j)) continue;
                long d2 = dist2(points.get(i), points.get(j));
                if (d2 > maxD2 || unavailable.contains(pairKey(i, j))) continue;
                var edge = new StructureConnection(points.get(i), points.get(j));
                if (touchesCore.test(edge)) cand.add(new Pair(i, j, d2, edge));
            }
        }
        cand.sort((p, q) -> Long.compare(p.d2, q.d2));

        List<StructureConnection> added = new ArrayList<>();
        for (Pair p : cand) {
            int ra = find.applyAsInt(p.a);
            int rb = find.applyAsInt(p.b);
            if (ra == rb) continue;
            if (adj.get(p.a).size() >= degreeCap || adj.get(p.b).size() >= degreeCap) continue;
            if (!angleOk(points, adj.get(p.a), p.a, p.b, minCos)) continue;
            if (!angleOk(points, adj.get(p.b), p.b, p.a, minCos)) continue;
            if (!allowed.test(p.edge)) continue;
            added.add(p.edge);
            adj.get(p.a).add(p.b);
            adj.get(p.b).add(p.a);
            unite.accept(p.a, p.b);
        }
        return added;
    }

    private static long pairKey(int lower, int upper) {
        return (long) lower << 32 | upper;
    }

    private static long dist2(BlockPos a, BlockPos b) {
        long dx = (long) a.getX() - b.getX();
        long dz = (long) a.getZ() - b.getZ();
        return dx * dx + dz * dz;
    }

    private static boolean angleOk(List<BlockPos> pts, List<Integer> neighbors, int i, int j, double minCos) {
        if (neighbors.isEmpty()) return true;
        BlockPos a = pts.get(i);
        BlockPos b = pts.get(j);
        long abx = (long) b.getX() - a.getX();
        long abz = (long) b.getZ() - a.getZ();
        double abLen = Math.hypot((double) abx, (double) abz);
        if (abLen == 0) return false;
        double abxN = abx / abLen;
        double abzN = abz / abLen;
        for (int nb : neighbors) {
            BlockPos c = pts.get(nb);
            long acx = (long) c.getX() - a.getX();
            long acz = (long) c.getZ() - a.getZ();
            double acLen = Math.hypot((double) acx, (double) acz);
            if (acLen == 0) continue;
            double acxN = acx / acLen;
            double aczN = acz / acLen;
            double cos = abxN * acxN + abzN * aczN;
            if (cos > minCos) return false;
        }
        return true;
    }
}
