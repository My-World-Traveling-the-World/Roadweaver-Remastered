/* 文件职责：离线测试使用正式拓扑选择，再回溯并平滑几何供质量对照。 */
package net.shiroha233.roadweaver.pipeline;

import java.util.*;
import net.shiroha233.roadweaver.band.*;
import net.shiroha233.roadweaver.metric.*;
import net.shiroha233.roadweaver.pipeline.ab.BandRouteSolver;
import net.shiroha233.roadweaver.topology.*;

public final class OfflineRoadPipeline {
    private OfflineRoadPipeline() {}

    /**
     * 跑完整条流水线。
     *
     * @param nodes 结构节点（至少 1 个）
     * @return 路网规划结果
     */
    public static RoadNetworkPlan run(RoadPipeline pipeline, List<RoadNode> nodes) {
        if (nodes == null || nodes.isEmpty()) {
            throw new IllegalArgumentException("节点列表不能为空");
        }

        // ① 度量 + 拓扑：N 次求解得到距离矩阵，再求最小生成树
        FinslerMetric metric = pipeline.metric();
        TopologyPlan topology = pipeline.planTopology(nodes);
        ElasticBandSolver bandSolver = ElasticBandSolver.defaults();

        // ② 几何：按「源节点」分组，每个源只求解一次
        FastMarchingSolver solver = new FastMarchingSolver(metric);
        List<RoadNetworkPlan.RoadEdge> edges = new ArrayList<>(topology.edgeCount());
        boolean[] connected = new boolean[nodes.size()];

        List<TopologyPlan.Edge> remaining = new ArrayList<>(topology.edges());
        remaining.sort((a, b) -> Integer.compare(a.from(), b.from()));

        int index = 0;
        while (index < remaining.size()) {
            int source = remaining.get(index).from();
            // 2026-11-14（审计「目标早停」）：本组边只需要「源点到这些终点」的 T 与回溯，
            // 求解到这些终点格全部冻结即停 —— 冻结值即最终值，回溯又只走更小的 T
            // （必然已冻结），所以路径与全场求解逐位相同，只是不铺无关格子。
            int groupStart = index;
            int groupEnd = index;
            while (groupEnd < remaining.size() && remaining.get(groupEnd).from() == source) {
                groupEnd++;
            }
            int[] targetXs = new int[groupEnd - groupStart];
            int[] targetZs = new int[groupEnd - groupStart];
            for (int k = groupStart; k < groupEnd; k++) {
                TopologyPlan.Edge edge = remaining.get(k);
                targetXs[k - groupStart] = nodes.get(edge.to()).x();
                targetZs[k - groupStart] = nodes.get(edge.to()).z();
            }
            ArrivalTimeField field = solver.solveReachingAll(
                    nodes.get(source).x(), nodes.get(source).z(), targetXs, targetZs);

            while (index < remaining.size() && remaining.get(index).from() == source) {
                TopologyPlan.Edge edge = remaining.get(index++);
                RoadNetworkPlan.RoadEdge road = buildEdge(nodes, edge, field, bandSolver);
                // 粗拓扑只证明采样格连通；短接线被挡时不能把一条无曲线的边计入产物。
                if (road.band().points().isEmpty()) continue;
                edges.add(road);
                connected[edge.from()] = true;
                connected[edge.to()] = true;
            }
        }

        List<Integer> isolated = new ArrayList<>();
        for (int i = 0; i < connected.length; i++) {
            if (!connected[i]) isolated.add(i);
        }
        return new RoadNetworkPlan(nodes, edges, isolated);
    }

    private static RoadNetworkPlan.RoadEdge buildEdge(List<RoadNode> nodes,
                                               TopologyPlan.Edge edge,
                                               ArrivalTimeField field, ElasticBandSolver bandSolver) {
        RoadNode from = nodes.get(edge.from());
        RoadNode to = nodes.get(edge.to());

        BandResult band = BandRouteSolver.trace(from, to, field, bandSolver, null);

        double straight = Math.hypot((double) to.x() - from.x(), (double) to.z() - from.z());
        return new RoadNetworkPlan.RoadEdge(edge.from(), edge.to(),
                edge.distance(), straight, band.points(), band);
    }

}
