/* 文件职责：按已验收的端点边统计连通性，保护缺口和失败只贡献端点，不连接两个分量。 */
package net.shiroha233.roadweaver.generation;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;

public final class InitialNetworkConnectivity {
    record Summary(int endpoints, int components, int largest, int spawnComponent) {}

    private final Map<Long, Node> nodes = new HashMap<>();
    private final Map<Long, List<StructureConnection>> trustedEdgesByEndpoint = new HashMap<>();
    private int components;
    private int largest;

    static Summary summarize(List<StructureConnection> connections, BlockPos spawn) {
        return summarize(connections, List.of(), spawn);
    }

    static Summary summarize(List<StructureConnection> connections, List<StructureConnection> verifiedJunctions,
                             BlockPos spawn) {
        var graph = from(connections);
        // 只有发布阶段确认过主路和支路接缝的借道才算连通。
        for (var junction : verifiedJunctions) graph.join(junction);
        var atSpawn = spawn == null ? null : graph.nodes.get(key(spawn));
        // 不把最近结构冒充出生点端点；未配置出生点接入时这里自然为零。
        return new Summary(graph.nodes.size(), graph.components, graph.largest,
                atSpawn == null ? 0 : root(atSpawn).size);
    }

    public static InitialNetworkConnectivity from(Collection<StructureConnection> connections) {
        var graph = new InitialNetworkConnectivity();
        if (connections == null) return graph;
        for (StructureConnection edge : connections) {
            if (edge == null || edge.from() == null || edge.to() == null
                    || edge.status() == ConnectionStatus.FILTERED) continue;
            if (edge.status() == ConnectionStatus.COMPLETED) {
                graph.join(edge);
            } else {
                graph.node(edge.from());
                graph.node(edge.to());
            }
        }
        return graph;
    }

    /** X/Z 是结构端点身份，不能因几何端点重绑时的 Y 不同而分成两个点。 */
    public boolean connected(BlockPos from, BlockPos to) {
        if (key(from) == key(to)) return true;
        var first = nodes.get(key(from));
        var second = nodes.get(key(to));
        return first != null && second != null && root(first) == root(second);
    }

    /** 已完成道路替代补边时，要求每个投影接点的铺面高程可以实际相接。 */
    public boolean connectedAtLayer(BlockPos from, BlockPos to) {
        if (sameLayer(from, to)) return true;
        if (!connected(from, to)) return false;
        return componentAtLayer(from).stream().anyMatch(endpoint -> sameLayer(endpoint, to));
    }

    /** 一轮候补共用实际可达端点，保留同列的不同铺面高度。 */
    public Set<BlockPos> componentAtLayer(BlockPos from) {
        var pending = new ArrayDeque<BlockPos>();
        var visited = new HashSet<BlockPos>();
        pending.add(from);
        visited.add(from);
        while (!pending.isEmpty()) {
            var current = pending.removeFirst();
            for (var edge : trustedEdgesByEndpoint.getOrDefault(key(current), List.of())) {
                var first = edge.from();
                var next = sameLayer(current, first) ? edge.to()
                        : sameLayer(current, edge.to()) ? first : null;
                if (next != null && visited.add(next)) pending.addLast(next);
            }
        }
        return Set.copyOf(visited);
    }

    /** 按大小合并并做路径压缩，几十万条边也不依赖递归栈。 */
    public void join(StructureConnection edge) {
        trustedEdgesByEndpoint.computeIfAbsent(key(edge.from()), ignored -> new java.util.ArrayList<>()).add(edge);
        trustedEdgesByEndpoint.computeIfAbsent(key(edge.to()), ignored -> new java.util.ArrayList<>()).add(edge);
        Node a = root(node(edge.from()));
        Node b = root(node(edge.to()));
        if (a == b) return;
        if (a.size < b.size) {
            Node swap = a;
            a = b;
            b = swap;
        }
        b.parent = a;
        a.size += b.size;
        largest = Math.max(largest, a.size);
        components--;
    }

    private Node node(BlockPos position) {
        return nodes.computeIfAbsent(key(position), ignored -> {
            components++;
            largest = Math.max(1, largest);
            return new Node();
        });
    }

    private static long key(BlockPos position) {
        return (long) position.getX() << 32 | position.getZ() & 0xffffffffL;
    }

    /** 未记录高度的旧拓扑端点以零表示，已知高度按实际接坡容差比较。 */
    public static boolean sameLayer(BlockPos first, BlockPos second) {
        return key(first) == key(second) && (first.getY() == 0 || second.getY() == 0
                || Math.abs((long) first.getY() - second.getY()) <= RoadConstants.MAX_HEIGHT_STEP);
    }

    private static Node root(Node node) {
        while (node != node.parent) {
            node.parent = node.parent.parent;
            node = node.parent;
        }
        return node;
    }

    private static final class Node {
        private Node parent = this;
        private int size = 1;
    }
}
