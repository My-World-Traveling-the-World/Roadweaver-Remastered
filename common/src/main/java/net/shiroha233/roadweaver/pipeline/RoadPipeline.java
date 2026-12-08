/* 文件职责：编排地形度量上的拓扑选择与可建性影子诊断。 */
package net.shiroha233.roadweaver.pipeline;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.PriorityQueue;
import java.util.TreeMap;
import java.util.function.BiConsumer;
import java.util.function.IntBinaryOperator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.shiroha233.roadweaver.metric.FastMarchingSolver;
import net.shiroha233.roadweaver.metric.FinslerMetric;
import net.shiroha233.roadweaver.topology.GeodesicMatrix;
import net.shiroha233.roadweaver.topology.MinimumSpanningTree;
import net.shiroha233.roadweaver.topology.RoadNode;
import net.shiroha233.roadweaver.topology.TopologyPlan;

/** 在地形度量上选择拓扑，按配置输出只读的可建性影子证据。 */
public final class RoadPipeline {

    private static final Logger LOGGER = LoggerFactory.getLogger("RoadWeaver");
    // 影子只读少量边；把格数乘最坏求解次数，避免选项在大区域额外跑满整张图。
    private static final int SHADOW_EDGES = 12;
    private static final int SHADOW_ALTERNATIVES = 4;
    private static final int SHADOW_NODES = 256;
    private static final int SHADOW_CELL_BUDGET = 600_000;

    private final FinslerMetric metric;

    public RoadPipeline(FinslerMetric metric) {
        if (metric == null) throw new IllegalArgumentException("metric 不能为 null");
        this.metric = metric;
    }

    /** 求测地距离矩阵并选择最小生成森林，几何由单路阶段求解。 */
    public TopologyPlan planTopology(List<RoadNode> nodes) {
        return planTopology(nodes, null);
    }

    // 上层知道端点的限制（含 Y）；内核仍只关心测地距离与候选下标。
    public TopologyPlan planTopology(List<RoadNode> nodes, MinimumSpanningTree.EdgeFilter allowed) {
        return planTopologyWithin(nodes, 0, allowed);
    }

    public TopologyPlan planTopologyWithin(List<RoadNode> nodes, int radius, MinimumSpanningTree.EdgeFilter allowed) {
        return planTopology(nodes, radius, allowed, null, null);
    }

    public record ConnectionEvidence(int fromX, int fromZ, int toX, int toZ,
                                     boolean selected, double geodesic, String detail) {}

    public TopologyPlan planTopologyWithShadow(List<RoadNode> nodes, int radius, MinimumSpanningTree.EdgeFilter allowed,
                                               IntBinaryOperator waterProxy) {
        return planTopologyWithShadow(nodes, radius, allowed, waterProxy, evidence -> {});
    }

    /** 回调只读有限候选证据；世界标识由上层补充，内核不引入世界依赖。 */
    public TopologyPlan planTopologyWithShadow(List<RoadNode> nodes, int radius, MinimumSpanningTree.EdgeFilter allowed,
                                               IntBinaryOperator waterProxy,
                                               java.util.function.Consumer<ConnectionEvidence> evidenceSink) {
        return planTopology(nodes, radius, allowed,
                (x, z) -> new BuildabilityShadow.Column(metric.terrain().height(x, z),
                        waterProxy.applyAsInt(x, z), BuildabilityShadow.Protection.UNKNOWN),
                (report, nanos) -> {
                    for (var edge : report.edges()) {
                        var a = nodes.get(edge.choice().from()); var b = nodes.get(edge.choice().to());
                        evidenceSink.accept(new ConnectionEvidence(a.x(), a.z(), b.x(), b.z(),
                                edge.choice().selected(), edge.choice().geodesic(), edge.toString()));
                    }
                    LOGGER.info("【可建性影子评分采用高度图水域代理，保护快照尚未准备】 " + "RoadWeaver buildability shadow nodes={} origin={}:{} step={} "
                                + "water=heightmap-gap protection=unprepared shadowMs={} {} coordinates={}",
                        nodes.size(), nodes.getFirst().x(), nodes.getFirst().z(), metric.terrain().step(),
                        nanos / 1_000_000, report, report.edges().stream().map(e -> {
                            var a = nodes.get(e.choice().from());
                            var b = nodes.get(e.choice().to());
                            return a.x() + ":" + a.z() + "->" + b.x() + ":" + b.z();
                        }).toList());
                });
    }

    TopologyPlan planTopology(List<RoadNode> nodes, MinimumSpanningTree.EdgeFilter allowed,
                              BuildabilityShadow.Probe probe,
                              BiConsumer<BuildabilityShadow.Report, Long> observer) {
        return planTopology(nodes, 0, allowed, probe, observer);
    }

    private TopologyPlan planTopology(List<RoadNode> nodes, int radius, MinimumSpanningTree.EdgeFilter allowed,
                                      BuildabilityShadow.Probe probe,
                                      BiConsumer<BuildabilityShadow.Report, Long> observer) {
        if (nodes == null || nodes.isEmpty()) {
            throw new IllegalArgumentException("节点列表不能为空");
        }
        // 让被长度上限淘汰的终点也退出传播早停条件；选树仍读相同的有效边权。
        GeodesicMatrix matrix = GeodesicMatrix.buildWithin(metric, nodes, radius, allowed);
        TopologyPlan selected = MinimumSpanningTree.solve(matrix);
        if (observer != null) {
            try {
                long started = System.nanoTime();
                var report = shadow(matrix, selected, probe);
                observer.accept(report, System.nanoTime() - started);
            } catch (RuntimeException failure) {
                // 实验失败不能触发生产规划器回退到直线 MST。
                LOGGER.warn("【可建性影子评分失败，原拓扑选择保持】 " + "RoadWeaver buildability shadow failed (nodes={})", nodes.size(), failure);
            }
        }
        return selected;
    }

    private BuildabilityShadow.Report shadow(GeodesicMatrix matrix, TopologyPlan topology,
                                             BuildabilityShadow.Probe probe) {
        long cells = (long) metric.terrain().columns() * metric.terrain().rows();
        int budget = (int) Math.min(SHADOW_EDGES, SHADOW_CELL_BUDGET / cells);
        var selected = topology.edges();
        if (selected.isEmpty()) return BuildabilityShadow.Report.skipped("no-selected-edges", 0);
        if (budget < 2 || matrix.size() > SHADOW_NODES) {
            return BuildabilityShadow.Report.skipped("budget", selected.size());
        }

        int alternateLimit = Math.min(SHADOW_ALTERNATIVES, budget / 2);
        Comparator<BuildabilityShadow.Choice> nearest = Comparator
                .comparingDouble(BuildabilityShadow.Choice::geodesic)
                .thenComparingInt(BuildabilityShadow.Choice::from)
                .thenComparingInt(BuildabilityShadow.Choice::to);
        var candidates = new PriorityQueue<>(alternateLimit, nearest.reversed());
        var selectedKeys = new HashSet<Long>();
        for (var edge : selected) selectedKeys.add(shadowKey(edge.from(), edge.to()));
        matrix.forEachFiniteEdge((a, b, distance) -> {
            if (selectedKeys.contains(shadowKey(a, b))) return;
            // 复用同一有序边表，让候补并列时继续保留较小下标。
            if (candidates.size() == alternateLimit && distance >= candidates.peek().geodesic()) return;
            candidates.add(new BuildabilityShadow.Choice(a, b, distance, false));
            if (candidates.size() > alternateLimit) candidates.remove();
        });
        var choices = new ArrayList<BuildabilityShadow.Choice>(budget);
        int selectedCount = Math.min(selected.size(), budget - candidates.size());
        for (int i = 0; i < selectedCount; i++) {
            // 抽样覆盖已选边的距离分布，别只看最容易建的近邻。
            var edge = selected.get(selectedCount == 1 ? 0 : i * (selected.size() - 1) / (selectedCount - 1));
            choices.add(new BuildabilityShadow.Choice(edge.from(), edge.to(), edge.distance(), true));
        }
        candidates.stream().sorted(nearest).forEach(choices::add);

        var bySource = new TreeMap<Integer, List<BuildabilityShadow.Choice>>();
        for (var choice : choices) bySource.computeIfAbsent(choice.from(), ignored -> new ArrayList<>()).add(choice);
        var evidence = new ArrayList<BuildabilityShadow.Evidence>(choices.size());
        var solver = new FastMarchingSolver(metric);
        var nodes = topology.nodes();
        for (var entry : bySource.entrySet()) {
            var source = nodes.get(entry.getKey());
            var targets = entry.getValue();
            int[] xs = new int[targets.size()], zs = new int[targets.size()];
            for (int i = 0; i < targets.size(); i++) {
                var target = nodes.get(targets.get(i).to());
                xs[i] = target.x();
                zs[i] = target.z();
            }
            // 仅回溯粗格，不重复跑后段弹性带、结构探测或实际施工。
            var field = solver.solveReachingAll(source.x(), source.z(), xs, zs);
            for (int i = 0; i < targets.size(); i++) {
                evidence.add(BuildabilityShadow.measure(targets.get(i), field.pathTo(xs[i], zs[i]), probe));
            }
        }
        return BuildabilityShadow.Report.summarize(selected.size(), bySource.size(), evidence);
    }

    private static long shadowKey(int a, int b) {
        return ((long) Math.min(a, b) << 32) | Math.max(a, b);
    }

    /** 度量（供上层查配置）。 */
    public FinslerMetric metric() { return metric; }

}
