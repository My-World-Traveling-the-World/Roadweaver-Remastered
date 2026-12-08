/* 文件职责：生成拓扑连通性及绕行比报告，由调用方决定如何处理。 */
package net.shiroha233.roadweaver.pipeline;

import java.util.ArrayList;
import java.util.List;

import net.shiroha233.roadweaver.topology.RoadNode;
import net.shiroha233.roadweaver.topology.TopologyPlan;

/**
 * 比较拓扑的连通性和加权绕行比，返回通过状态、指标与未通过原因。
 */
public final class QualityGate {

    /** 阈值。每一项都能单独放宽，但默认值来自真机基线。 */
    public record Thresholds(
            double maxDetourRatio,
            boolean allowIsolatedNodes,
            boolean requireCurvatureNonIncreasing) {

        /** 真机基线：旧实现加权绕行比 2.93，目标 ≤1.5。 */
        public static Thresholds defaults() {
            return new Thresholds(1.5, false, true);
        }

        public static Thresholds lenient() {
            return new Thresholds(3.0, true, false);
        }
    }

    /**
     * 检查结果。
     *
     * @param passed   是否全部通过
     * @param failures 未通过项的人类可读原因
     * @param metrics  实测指标（即使通过也返回，供台账记录）
     */
    public record Report(boolean passed,
                         List<String> failures,
                         List<String> metrics) {

        public Report {
            failures = List.copyOf(failures);
            metrics = List.copyOf(metrics);
        }

        /** 便于日志的一行摘要。 */
        public String describe() {
            return (passed ? "PASS" : "FAIL")
                    + " | " + String.join(" ", metrics)
                    + (failures.isEmpty() ? "" : " | 拒绝原因: " + String.join("; ", failures));
        }
    }

    /**
     * 只评估拓扑层 —— 给「不需要曲线」的调用方（2026-11-14，审计 NEW-3）。
     *
     * <p>离线几何检查 的四项判据里有两项依赖几何轮的产物：端点必须等于节点坐标、
     * 平滑后曲率不得上升。只跑拓扑轮的调用方拿不到曲线，硬套 离线几何检查 会得到
     * 一堆「曲线少于 2 点」的<b>假失败</b>（日志满屏 FAIL 却与质量无关）。</p>
     *
     * <p>这里保留<b>能判</b>的两项：连通性（孤立节点）与加权绕行比
     * （Σ测地 / Σ直线，用 {@link TopologyPlan.Edge#distance()} 与实际节点坐标算）。
     * 曲线相关的两项在 metrics 里显式标「几何轮未执行」，而不是假装通过。</p>
     */
    public static Report evaluateTopology(TopologyPlan topology,
                                          List<RoadNode> nodes,
                                          Thresholds thresholds) {
        if (topology == null) throw new IllegalArgumentException("topology 不能为 null");
        if (nodes == null) throw new IllegalArgumentException("nodes 不能为 null");
        Thresholds limits = thresholds == null ? Thresholds.defaults() : thresholds;

        List<String> failures = new ArrayList<>();
        List<String> metrics = new ArrayList<>();

        metrics.add("nodes=" + nodes.size());
        metrics.add("edges=" + topology.edgeCount());
        metrics.add("components=" + topology.componentCount());
        metrics.add("isolated=" + topology.isolatedNodes().size());

        double sumGeodesic = 0.0;
        double sumStraight = 0.0;
        for (TopologyPlan.Edge edge : topology.edges()) {
            RoadNode from = nodes.get(edge.from());
            RoadNode to = nodes.get(edge.to());
            sumGeodesic += edge.distance();
            sumStraight += Math.hypot((double) to.x() - from.x(), (double) to.z() - from.z());
        }
        double detour = sumStraight <= 1e-9 ? 1.0 : sumGeodesic / sumStraight;
        metrics.add(String.format(java.util.Locale.ROOT, "weightedDetour=%.3f", detour));

        // ① 连通性
        if (!limits.allowIsolatedNodes() && !topology.isolatedNodes().isEmpty()) {
            failures.add("有 " + topology.isolatedNodes().size()
                    + " 个孤立节点（下标 " + topology.isolatedNodes() + "）—— 这些端点连不上");
        }
        // 孤点数为零仍可能是两个各自连通的分量。严格模式必须能识别这种断网。
        if (!limits.allowIsolatedNodes() && topology.componentCount() > 1) {
            failures.add("路网分成 " + topology.componentCount() + " 个连通分量");
        }

        // ② 绕行比
        if (detour > limits.maxDetourRatio()) {
            failures.add(String.format(java.util.Locale.ROOT,
                    "加权绕行比 %.3f 超过阈值 %.3f（旧实现真机基线 2.93，目标 ≤1.5）",
                    detour, limits.maxDetourRatio()));
        }

        // ③ 曲线相关的两项在拓扑轮无从判断 —— 显式声明，不静默当作通过
        metrics.add("curveChecks=skipped(topology-only)");

        return new Report(failures.isEmpty(), failures, metrics);
    }

    private QualityGate() {}

}
