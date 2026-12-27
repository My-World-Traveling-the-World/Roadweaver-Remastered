/* 文件职责：只在短水段的两岸之间寻找可用少量挖填接通的陆带，沿入选粗线逐列复核路幅。 */
package net.shiroha233.roadweaver.planning.terrain;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import net.shiroha233.roadweaver.planning.terrain.CoarseVillageLanding.Column;
import net.shiroha233.roadweaver.util.TaskFailures;

/** 两岸高程相近才试水平路基。急坡、深水和缺列仍由原有桥隧及纵坡求解器处理。 */
record ShorelineSearch(ShorelineRoute route, Function<List<BlockPos>, Map<BlockPos, Column>> sample) {
    private static final int GRID = 4;
    private static final int MAX_PROBES = 4096;

    List<BlockPos> find(BlockPos from, BlockPos to, double cap) {
        var start = from.atY(0);
        var goal = to.atY(0);
        // 先在直连两侧各取八个粗格。对角线按里程裁剪，避免把整个包围盒交给精采。
        var probes = new LinkedHashSet<BlockPos>();
        for (var p : PathPostProcessor.densifyStationGaps(List.of(start, goal), GRID)) {
            int x = GRID * Math.round((p.getX() - start.getX()) / (float) GRID);
            int z = GRID * Math.round((p.getZ() - start.getZ()) / (float) GRID);
            for (int dx = -32; dx <= 32; dx += GRID) {
                for (int dz = -32; dz <= 32; dz += GRID) {
                    var q = start.offset(x + dx, 0, z + dz);
                    if (distance(start, q) + distance(q, goal) <= cap && available(q)) probes.add(q);
                }
            }
        }
        probes.add(goal);
        if (!probes.contains(start) || !available(goal) || probes.size() > MAX_PROBES / 2) return List.of();
        var sparse = sample.apply(List.copyOf(probes));
        if (sparse.size() != probes.size()) return List.of();
        var a = sparse.get(start);
        var b = sparse.get(goal);
        if (!a.dry() || !b.dry() || Math.abs(a.height() - b.height()) > 3) return List.of();
        int deck = Math.max(a.height(), b.height());
        var coarse = search(start, goal, sparse, GRID, deck);
        if (coarse.isEmpty() || !SearchBudgetPolicy.hasRecoveryTime()) return List.of();

        // 粗线两侧留一格网距和一个路幅，陆带的内弯和外弯都能重新找落脚点。
        var corridor = new LinkedHashSet<BlockPos>();
        int reach = GRID + route.width();
        for (var p : PathPostProcessor.densifyStationGaps(coarse, 1)) {
            for (int dx = -reach; dx <= reach; dx++) {
                for (int dz = -reach; dz <= reach; dz++) {
                    var q = p.offset(dx, 0, dz);
                    if (route.terrain().contains(q.getX(), q.getZ())) corridor.add(q);
                }
            }
            if (corridor.size() + probes.size() > MAX_PROBES) return List.of();
        }
        var dense = sample.apply(List.copyOf(corridor));
        if (dense.size() != corridor.size()) return List.of();
        return search(start, goal, dense, 1, deck);
    }

    private boolean available(BlockPos p) {
        return route.terrain().contains(p.getX(), p.getZ()) && !route.ban().blocks(p.getX(), p.getZ());
    }

    private record Node(BlockPos point, double cost, double estimate, Node previous) {}

    private List<BlockPos> search(BlockPos start, BlockPos goal, Map<BlockPos, Column> columns, int step, int deck) {
        int cut = ConfigService.routeSettings().planning().surfaceCutMaxBlocks();
        var prices = new HashMap<BlockPos, Double>();
        for (var entry : columns.entrySet()) {
            var p = entry.getKey();
            var center = entry.getValue();
            if (!center.dry() || !available(p)) continue;
            double cost = price(p, center.height(), columns, step, deck, cut);
            if (Double.isFinite(cost)) prices.put(p, cost);
        }
        if (!prices.containsKey(start) || !prices.containsKey(goal)) return List.of();
        var frontier = new PriorityQueue<>(Comparator.comparingDouble(Node::estimate));
        var best = new HashMap<BlockPos, Double>();
        best.put(start, 0.0);
        frontier.add(new Node(start, 0, distance(start, goal), null));
        while (!frontier.isEmpty()) {
            TaskFailures.throwIfInterrupted();
            var node = frontier.poll();
            var p = node.point();
            if (node.cost() > best.get(p)) continue;
            // 粗格终点可能不与起点对齐，余下一个网格以内的短边留给逐格复核。
            if (p.equals(goal) || step > 1 && CoarseRouteSketch.gradeDistance(p, goal, false) <= step) {
                var line = new ArrayList<BlockPos>();
                if (!p.equals(goal)) line.add(goal);
                for (var cursor = node; cursor != null; cursor = cursor.previous()) line.add(cursor.point());
                return line.reversed();
            }
            for (int dx = -step; dx <= step; dx += step) {
                for (int dz = -step; dz <= step; dz += step) {
                    if (dx == 0 && dz == 0) continue;
                    var q = p.offset(dx, 0, dz);
                    var price = prices.get(q);
                    if (price == null) continue;
                    if (step == 1 && dx != 0 && dz != 0
                            && (!prices.containsKey(p.east(dx)) || !prices.containsKey(p.south(dz)))) continue;
                    double cost = node.cost() + distance(p, q) * (prices.get(p) + price) / 2;
                    if (cost >= best.getOrDefault(q, Double.POSITIVE_INFINITY)) continue;
                    best.put(q, cost);
                    frontier.add(new Node(q, cost, cost + distance(q, goal), node));
                }
            }
        }
        return List.of();
    }

    private double price(BlockPos p, int center, Map<BlockPos, Column> columns, int step, int deck, int cut) {
        int wet = 0, low = center, high = center;
        int radius = step == 1 ? route.width() / 2 : GRID;
        for (int dx = -radius; dx <= radius; dx += step) {
            for (int dz = -radius; dz <= radius; dz += step) {
                var col = columns.get(p.offset(dx, 0, dz));
                if (step > 1) {
                    if (col != null && !col.dry()) wet++;
                    continue;
                }
                if (col == null || !col.dry() && col.height() >= deck) return Double.POSITIVE_INFINITY;
                if (!col.dry()) wet++;
                low = Math.min(low, col.height() - col.depth());
                high = Math.max(high, col.height());
            }
        }
        if (high - deck > cut || !RoadConstructionSafety.openRoadGradeFits(deck, center, low, high)) {
            return Double.POSITIVE_INFINITY;
        }
        return 1 + 0.4 * wet + 0.04 * Math.abs(center - deck);
    }

    private static double distance(BlockPos a, BlockPos b) {
        return CoarseRouteSketch.gradeDistance(a, b, true);
    }
}
