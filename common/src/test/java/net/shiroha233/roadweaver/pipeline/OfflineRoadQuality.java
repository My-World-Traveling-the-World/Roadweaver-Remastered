/* 文件职责：离线几何对照使用的端点、曲率及拓扑质量检查。 */
package net.shiroha233.roadweaver.pipeline;

import java.util.*;
import net.shiroha233.roadweaver.pipeline.QualityGate.Report;
import net.shiroha233.roadweaver.pipeline.QualityGate.Thresholds;

public final class OfflineRoadQuality {
    private OfflineRoadQuality() {}

    /**
     * 评估一个路网方案。
     */
    public static Report evaluate(RoadNetworkPlan plan, Thresholds thresholds) {
        if (plan == null) throw new IllegalArgumentException("plan 不能为 null");
        Thresholds limits = thresholds == null ? Thresholds.defaults() : thresholds;

        List<String> failures = new ArrayList<>();
        List<String> metrics = new ArrayList<>();

        metrics.add("nodes=" + plan.nodes().size());
        metrics.add("edges=" + plan.edgeCount());
        metrics.add("isolated=" + plan.isolatedNodes().size());
        metrics.add(String.format(java.util.Locale.ROOT,
                "weightedDetour=%.3f", plan.weightedDetourRatio()));

        // ① 连通性
        if (!limits.allowIsolatedNodes() && !plan.isolatedNodes().isEmpty()) {
            failures.add("有 " + plan.isolatedNodes().size()
                    + " 个孤立节点（下标 " + plan.isolatedNodes() + "）—— 这些端点连不上");
        }

        // ② 绕行比
        double detour = plan.weightedDetourRatio();
        if (detour > limits.maxDetourRatio()) {
            failures.add(String.format(java.util.Locale.ROOT,
                    "加权绕行比 %.3f 超过阈值 %.3f（旧实现真机基线 2.93，目标 ≤1.5）",
                    detour, limits.maxDetourRatio()));
        }

        // ③ 每条边：端点、曲率
        double totalBefore = 0.0;
        double totalAfter = 0.0;
        int worstEdge = -1;
        double worstReduction = Double.POSITIVE_INFINITY;

        for (int i = 0; i < plan.edges().size(); i++) {
            RoadNetworkPlan.RoadEdge edge = plan.edges().get(i);

            if (edge.curve().size() < 2) {
                failures.add("边 " + edge.from() + "->" + edge.to() + " 的曲线少于 2 点");
                continue;
            }

            // 端点必须等于节点坐标
            var startNode = plan.nodes().get(edge.from());
            var endNode = plan.nodes().get(edge.to());
            var startPoint = edge.curve().get(0);
            var endPoint = edge.curve().get(edge.curve().size() - 1);
            if (startPoint.x() != startNode.x() || startPoint.z() != startNode.z()) {
                failures.add("边 " + edge.from() + "->" + edge.to()
                        + " 的起点 (" + startPoint.x() + "," + startPoint.z()
                        + ") 与节点 (" + startNode.x() + "," + startNode.z() + ") 不一致");
            }
            if (endPoint.x() != endNode.x() || endPoint.z() != endNode.z()) {
                failures.add("边 " + edge.from() + "->" + edge.to()
                        + " 的终点 (" + endPoint.x() + "," + endPoint.z()
                        + ") 与节点 (" + endNode.x() + "," + endNode.z() + ") 不一致");
            }

            totalBefore += edge.band().curvatureBefore();
            totalAfter += edge.band().curvatureAfter();

            double reduction = edge.band().curvatureReduction();
            if (reduction < worstReduction) {
                worstReduction = reduction;
                worstEdge = i;
            }

            if (limits.requireCurvatureNonIncreasing()
                    && edge.band().curvatureAfter() > edge.band().curvatureBefore() + 1e-6) {
                failures.add("边 " + edge.from() + "->" + edge.to()
                        + " 平滑后曲率反而上升（" + edge.band().curvatureBefore()
                        + " -> " + edge.band().curvatureAfter() + "）");
            }
        }

        if (plan.edgeCount() > 0) {
            metrics.add(String.format(java.util.Locale.ROOT,
                    "curvature=%.1f->%.1f", totalBefore, totalAfter));
            if (worstEdge >= 0) {
                metrics.add(String.format(java.util.Locale.ROOT,
                        "worstReduction=%.1f%%(edge%d)", worstReduction * 100.0, worstEdge));
            }
        }

        return new Report(failures.isEmpty(), failures, metrics);
    }
}
