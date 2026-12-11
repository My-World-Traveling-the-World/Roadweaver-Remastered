/* 文件职责：独立统计新旧主拓扑的连通分量、输入点覆盖及无向边长度。 */
package net.shiroha233.roadweaver.tuning;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.StructureConnection;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/** 统计包含旧规划器插入节点的完整端点图，输入点覆盖与整图连通分别计算。 */
record TopologyReplayMetrics(int inputPoints, int vertices, int edges, int components, int isolatedInput,
                             int maxDegree, int cycles, int duplicateEdges, int overlongEdges,
                             double totalLength, String edgeHash) {
    static TopologyReplayMetrics measure(List<BlockPos> input, List<StructureConnection> connections, int maxEdge) {
        Set<BlockPos> points = new HashSet<>();
        var graph = new HashMap<BlockPos, Set<BlockPos>>();
        for (BlockPos point : input) points.add(point.atY(0));
        for (BlockPos point : points) graph.put(point, new HashSet<>());
        Set<Edge> edges = new HashSet<>();
        for (StructureConnection connection : connections) {
            BlockPos a = connection.from().atY(0), b = connection.to().atY(0);
            edges.add(a.compareTo(b) <= 0 ? new Edge(a, b) : new Edge(b, a));
            graph.computeIfAbsent(a, unused -> new HashSet<>()).add(b);
            graph.computeIfAbsent(b, unused -> new HashSet<>()).add(a);
        }
        int components = 0;
        Set<BlockPos> visited = new HashSet<>();
        var pending = new ArrayDeque<BlockPos>();
        for (BlockPos start : graph.keySet()) {
            if (!visited.add(start)) continue;
            components++;
            pending.add(start);
            while (!pending.isEmpty()) {
                for (BlockPos next : graph.get(pending.removeFirst())) {
                    if (visited.add(next)) pending.addLast(next);
                }
            }
        }
        double length = 0;
        int overlong = 0;
        for (Edge edge : edges) {
            double distance = Math.hypot((double) edge.from().getX() - edge.to().getX(),
                    (double) edge.from().getZ() - edge.to().getZ());
            length += distance;
            if (maxEdge > 0 && distance > maxEdge) overlong++;
        }
        int isolated = (int) points.stream().filter(point -> graph.get(point).isEmpty()).count();
        int degree = graph.values().stream().mapToInt(Set::size).max().orElse(0);
        String canonical = String.join("\n", edges.stream().map(Edge::text).sorted().toList());
        return new TopologyReplayMetrics(points.size(), graph.size(), edges.size(), components, isolated, degree,
                edges.size() - graph.size() + components, connections.size() - edges.size(), overlong, length,
                hash(canonical.getBytes(StandardCharsets.UTF_8)));
    }

    static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("JDK缺少SHA-256", unavailable);
        }
    }

    private record Edge(BlockPos from, BlockPos to) {
        String text() {
            return from.getX() + "," + from.getZ() + ">" + to.getX() + "," + to.getZ();
        }
    }
}
