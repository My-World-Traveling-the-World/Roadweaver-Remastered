/* 文件职责：在开局精采前选取出生点到首村的路线和共用路段，发布后复核连通。 */
package net.shiroha233.roadweaver.generation;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.CoordKeys;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.PlannedRoute;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.persistence.chunk.RoadSnapshot;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import net.shiroha233.roadweaver.planning.path.PlannedPathCache;
import net.shiroha233.roadweaver.planning.terrain.TerrainSamplingSessions;
import net.shiroha233.roadweaver.util.TaskFailures;

import java.awt.geom.Line2D;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.function.Function;

import static net.shiroha233.roadweaver.planning.PlanningUtils.pos2dKey;

/** 已接通时首批为空。缺少出生点到村庄的完整候选时，全部任务仍走开局原流程。 */
public record SpawnFirstRoutes(List<StructureConnection> first, List<StructureConnection> remaining, boolean connected) {
    // 与粗搜第一轮的走廊半径一致。重试才会扩大的区域留给后台续建。
    private static final int FIRST_RADIUS = 256;

    /** 拓扑阶段尚未求解草稿，按待建里程选择首村。后续仍由同批粗搜协商共桥与接点。 */
    public static SpawnFirstRoutes preselect(ServerLevel level, List<StructureConnection> tasks,
                                            List<StructureConnection> connections) {
        return select(level, tasks, connections, false);
    }

    public static SpawnFirstRoutes select(ServerLevel level, List<StructureConnection> tasks,
                                         List<StructureConnection> connections) {
        return select(level, tasks, connections, true);
    }

    /** 只认可当前采样模式和配置下的有效粗稿，缺稿的批次要先准备结构与地形。 */
    static boolean hasDrafts(ServerLevel level, List<StructureConnection> tasks) {
        var mode = TerrainSamplingSessions.forLevel(level).effectiveMode();
        var cost = ConfigService.routeSettings().pathfindingCost();
        for (var edge : tasks) {
            TaskFailures.throwIfInterrupted();
            if (PlannedPathCache.find(level, edge, mode, cost).orElse(List.of()).size() < 2) return false;
        }
        return true;
    }

    /** 续建以距出生点最近的待建端点为起点。同批必须协商的共桥与借道可超过批量上限。 */
    static List<StructureConnection> nextBatch(ServerLevel level, List<StructureConnection> pending, int limit) {
        if (pending.size() <= limit) return List.copyOf(pending);
        var settings = ConfigService.routeSettings();
        var mode = TerrainSamplingSessions.forLevel(level).effectiveMode();
        return nextBatch(level.getSharedSpawnPos(), pending, limit, automatic(level, pending),
                settings.roadAppearance().roadWidth(), shareRadius(settings),
                edge -> PlannedPathCache.find(level, edge, mode, settings.pathfindingCost()).orElse(List.of()));
    }

    static List<StructureConnection> nextBatch(BlockPos spawn, List<StructureConnection> pending, int limit,
                                               Set<StructureConnection> eligible, int width, int shareRadius,
                                               Function<StructureConnection, List<BlockPos>> readDraft) {
        if (limit <= 0) return List.of();
        var nearest = pending.stream().sorted(Comparator.comparingDouble(edge ->
                Math.min(horizontal(spawn, edge.from()), horizontal(spawn, edge.to())))).limit(limit).toList();
        var selected = new HashSet<>(nearest);
        selected.retainAll(eligible);
        if (selected.isEmpty()) return nearest;
        if (shareRadius > 0) includeBridgeCandidates(eligible, selected, shareRadius);
        // 新档中远端普遍没有粗稿，只有本批持有可复用站段时才读其他待建边。
        var paths = new HashMap<StructureConnection, List<BlockPos>>();
        for (var edge : selected) paths.put(edge, readDraft.apply(edge));
        if (paths.values().stream().anyMatch(path -> path.size() >= 2)) {
            for (var edge : eligible) {
                TaskFailures.throwIfInterrupted();
                paths.computeIfAbsent(edge, readDraft);
            }
            includeSharedSections(paths, selected, Math.max(1, width));
        }
        // 依赖判断只采用自动路线，批次中原有的手绘任务仍交给各自的生成入口。
        selected.addAll(nearest);
        return pending.stream().filter(selected::contains).toList();
    }

    private static SpawnFirstRoutes select(ServerLevel level, List<StructureConnection> tasks,
                                          List<StructureConnection> connections, boolean readCache) {
        BlockPos spawn = level.getSharedSpawnPos();
        var villages = villages(level, spawn);
        if (villages.isEmpty()) return all(tasks);
        var existing = completed(level, spawn, villages, connections, List.of());
        if (existing.connected()) return new SpawnFirstRoutes(List.of(), List.copyOf(tasks), true);
        var settings = ConfigService.routeSettings();
        var mode = readCache ? TerrainSamplingSessions.forLevel(level).effectiveMode() : null;
        var paths = new HashMap<StructureConnection, List<BlockPos>>();
        for (var edge : automatic(level, tasks)) {
            TaskFailures.throwIfInterrupted();
            var path = readCache ? PlannedPathCache.find(level, edge, mode, settings.pathfindingCost()).orElse(List.of())
                    : List.<BlockPos>of();
            paths.put(edge, path);
        }
        return choose(spawn, villages, tasks, existing.edges(), paths, settings.roadAppearance().roadWidth(),
                readCache ? 0 : shareRadius(settings));
    }

    private static int shareRadius(ModConfig settings) {
        var cost = settings.pathfindingCost();
        return cost.corridorAttractRadius() > 0 && cost.corridorAttractFactor() < 1 ? settings.bridgeShareRadius() : 0;
    }

    private static Set<StructureConnection> automatic(ServerLevel level, List<StructureConnection> tasks) {
        var eligible = new HashSet<StructureConnection>();
        for (var edge : tasks) {
            TaskFailures.throwIfInterrupted();
            if (InitialNetworkAttachment.allowsAutomaticReplacement(level, edge)) eligible.add(edge);
        }
        return eligible;
    }

    /** 路网节点只看 X/Z。粗稿的完整坐标保留给借道匹配，返回两个列表都沿用原任务顺序。 */
    static SpawnFirstRoutes choose(BlockPos spawn, Set<Long> villages, List<StructureConnection> tasks,
                                   List<StructureConnection> existing, Map<StructureConnection, List<BlockPos>> paths,
                                   int width, int preselectShareRadius) {
        var graph = new HashMap<Long, List<StructureConnection>>();
        for (var edge : existing) {
            if (edge.status() == ConnectionStatus.COMPLETED) link(graph, edge);
        }
        boolean hasDrafts = false;
        for (var edge : tasks) {
            if (edge.status() != ConnectionStatus.PLANNED || !paths.containsKey(edge)) continue;
            link(graph, edge);
            hasDrafts |= paths.get(edge).size() >= 2;
        }
        var selected = new HashSet<StructureConnection>();
        var target = nearestVillage(pos2dKey(spawn), villages, graph, paths, hasDrafts);
        if (target == null) return all(tasks);
        for (var step = target; step.edge != null; step = step.previous) {
            if (step.edge.status() == ConnectionStatus.PLANNED) selected.add(step.edge);
        }
        if (selected.isEmpty()) return new SpawnFirstRoutes(List.of(), List.copyOf(tasks), true);
        if (hasDrafts) includeSharedSections(paths, selected, Math.max(1, width));
        else if (preselectShareRadius > 0) includeBridgeCandidates(paths.keySet(), selected, preselectShareRadius);
        var first = new ArrayList<StructureConnection>();
        var remaining = new ArrayList<StructureConnection>();
        for (var edge : tasks) {
            if (selected.contains(edge)) first.add(edge);
            else remaining.add(edge);
        }
        return new SpawnFirstRoutes(List.copyOf(first), List.copyOf(remaining), false);
    }

    private static void link(Map<Long, List<StructureConnection>> graph, StructureConnection edge) {
        graph.computeIfAbsent(pos2dKey(edge.from()), ignored -> new ArrayList<>()).add(edge);
        graph.computeIfAbsent(pos2dKey(edge.to()), ignored -> new ArrayList<>()).add(edge);
    }

    private record Step(long node, int missing, double length, Step previous, StructureConnection edge) {}

    /** 先挑有完整草稿的路线，再比较新建里程。旧路允许双向通行，缺稿仍有机会交给精修。 */
    private static Step nearestVillage(long spawn, Set<Long> villages, Map<Long, List<StructureConnection>> graph,
                                       Map<StructureConnection, List<BlockPos>> paths, boolean hasDrafts) {
        var order = Comparator.comparingInt(Step::missing).thenComparingDouble(Step::length).thenComparingLong(Step::node);
        var queue = new PriorityQueue<>(order);
        var best = new HashMap<Long, Step>();
        var start = new Step(spawn, 0, 0, null, null);
        queue.add(start);
        best.put(spawn, start);
        while (!queue.isEmpty()) {
            TaskFailures.throwIfInterrupted();
            var current = queue.remove();
            if (best.get(current.node) != current) continue;
            if (current.node != spawn && villages.contains(current.node)) return current;
            for (var edge : graph.getOrDefault(current.node, List.of())) {
                long other = current.node == pos2dKey(edge.from()) ? pos2dKey(edge.to()) : pos2dKey(edge.from());
                var path = paths.getOrDefault(edge, List.of());
                boolean build = edge.status() == ConnectionStatus.PLANNED;
                int missing = current.missing + (build && hasDrafts && path.size() < 2 ? 1 : 0);
                double length = current.length + (build ? distance(edge, path) : 0);
                var next = new Step(other, missing, length, current, edge);
                var previous = best.get(other);
                if (previous != null && order.compare(next, previous) >= 0) continue;
                best.put(other, next);
                queue.add(next);
            }
        }
        return null;
    }

    private static double distance(StructureConnection edge, List<BlockPos> path) {
        if (path.size() < 2) return horizontal(edge.from(), edge.to());
        double sum = 0;
        for (int i = 1; i < path.size(); i++) sum += horizontal(path.get(i - 1), path.get(i));
        return sum;
    }

    private static double horizontal(BlockPos a, BlockPos b) {
        return Math.hypot(a.getX() - b.getX(), a.getZ() - b.getZ());
    }

    /** 仅向首村链外找一圈邻路。待粗搜返回后，再按实际共桥与借道关系递归补齐依赖。 */
    private static void includeBridgeCandidates(Set<StructureConnection> eligible, Set<StructureConnection> selected,
                                                int shareRadius) {
        var primary = List.copyOf(selected);
        for (var edge : eligible) {
            if (edge.status() != ConnectionStatus.PLANNED || selected.contains(edge)) continue;
            for (var leg : primary) {
                if (overlap(leg, edge, shareRadius)) {
                    selected.add(edge);
                    break;
                }
            }
        }
    }

    private static boolean overlap(StructureConnection first, StructureConnection second, int shareRadius) {
        var a = first.from();
        var b = first.to();
        var c = second.from();
        var d = second.to();
        // 同一村口的走廊必然相交，只有离开村口后仍并行一段的邻路才有共桥价值。
        if (pos2dKey(a) == pos2dKey(c)) return sameExit(a, b, d, shareRadius);
        if (pos2dKey(a) == pos2dKey(d)) return sameExit(a, b, c, shareRadius);
        if (pos2dKey(b) == pos2dKey(c)) return sameExit(b, a, d, shareRadius);
        if (pos2dKey(b) == pos2dKey(d)) return sameExit(b, a, c, shareRadius);
        var left = new Line2D.Double(a.getX(), a.getZ(), b.getX(), b.getZ());
        var right = new Line2D.Double(c.getX(), c.getZ(), d.getX(), d.getZ());
        double reach = 2 * FIRST_RADIUS + shareRadius;
        return left.intersectsLine(right) || left.ptSegDistSq(c.getX(), c.getZ()) <= reach * reach
                || left.ptSegDistSq(d.getX(), d.getZ()) <= reach * reach
                || right.ptSegDistSq(a.getX(), a.getZ()) <= reach * reach
                || right.ptSegDistSq(b.getX(), b.getZ()) <= reach * reach;
    }

    private static boolean sameExit(BlockPos start, BlockPos a, BlockPos b, int shareRadius) {
        double dot = (double) (a.getX() - start.getX()) * (b.getX() - start.getX())
                + (double) (a.getZ() - start.getZ()) * (b.getZ() - start.getZ());
        if (dot <= 0) return false;
        double first = horizontal(start, a);
        double second = horizontal(start, b);
        double distance = Math.min(FIRST_RADIUS, Math.min(first, second));
        double reach = distance + shareRadius;
        // 从同一端点沿两路走等长距离，用余弦定理比较两站间距。
        return 2 * distance * distance * (1 - dot / (first * second)) <= reach * reach;
    }

    /** 复用会把主路的连续站原样复制到次路，旧档仍有站序。四站同层重合才按普通共用段处理。 */
    private record Section(BlockPos a, BlockPos b, BlockPos c, BlockPos d) {
        static Section endingAt(List<BlockPos> path, int i) {
            var first = path.get(i - 3);
            var last = path.get(i);
            return first.compareTo(last) <= 0
                    ? new Section(first, path.get(i - 2), path.get(i - 1), last)
                    : new Section(last, path.get(i - 1), path.get(i - 2), first);
        }
    }

    private record Deck(StructureConnection edge, BlockPos station) {}

    /** 共享甲板可能只有一两站，按同高且路幅相交归组。单个村口或上下层交点不会扩成整张路网。 */
    private static void includeSharedSections(Map<StructureConnection, List<BlockPos>> paths,
                                              Set<StructureConnection> selected, int width) {
        var related = new HashMap<StructureConnection, Set<StructureConnection>>();
        var sections = new HashMap<Section, StructureConnection>();
        var decks = new HashMap<Long, List<Deck>>();
        for (var item : paths.entrySet()) {
            TaskFailures.throwIfInterrupted();
            var edge = item.getKey();
            if (edge.status() != ConnectionStatus.PLANNED) continue;
            var path = item.getValue();
            for (int i = 0; i < path.size(); i++) {
                if (i >= 3) connect(related, edge, sections.putIfAbsent(Section.endingAt(path, i), edge));
                if (!(path instanceof PlannedRoute route) || route.modeAt(i) != PlannedRoute.Mode.BRIDGE) continue;
                var station = path.get(i);
                int x = Math.floorDiv(station.getX(), width);
                int z = Math.floorDiv(station.getZ(), width);
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        long key = CoordKeys.blockXz(x + dx, z + dz);
                        for (var deck : decks.getOrDefault(key, List.of())) {
                            if (station.getY() == deck.station.getY() && horizontal(station, deck.station) <= width - 1) {
                                connect(related, edge, deck.edge);
                            }
                        }
                    }
                }
                long key = CoordKeys.blockXz(x, z);
                decks.computeIfAbsent(key, ignored -> new ArrayList<>()).add(new Deck(edge, station));
            }
        }
        var pending = new ArrayDeque<>(selected);
        while (!pending.isEmpty()) {
            for (var edge : related.getOrDefault(pending.removeFirst(), Set.of())) {
                if (selected.add(edge)) pending.addLast(edge);
            }
        }
    }

    private static void connect(Map<StructureConnection, Set<StructureConnection>> related,
                                StructureConnection edge, StructureConnection other) {
        if (other == null || edge.equals(other)) return;
        related.computeIfAbsent(edge, ignored -> new HashSet<>()).add(other);
        related.computeIfAbsent(other, ignored -> new HashSet<>()).add(edge);
    }

    /** 只有已验收且实际提交的支路才允许通过其共用段接入原目标。 */
    public static boolean connected(ServerLevel level, List<StructureConnection> connections, List<StructureConnection> junctions) {
        BlockPos spawn = level.getSharedSpawnPos();
        return completed(level, spawn, villages(level, spawn), connections, junctions).connected();
    }

    private static SpawnFirstRoutes all(List<StructureConnection> tasks) {
        return new SpawnFirstRoutes(List.copyOf(tasks), List.of(), false);
    }

    private static Set<Long> villages(ServerLevel level, BlockPos spawn) {
        var result = new HashSet<Long>();
        for (var info : StructureFileStorage.getStructureSnapshot(level).locations().structureInfos()) {
            if (info != null && info.pos() != null && StructureInfo.isVillageId(info.structureId())) {
                result.add(pos2dKey(info.pos()));
            }
        }
        result.remove(pos2dKey(spawn));
        return result;
    }

    private record Completed(List<StructureConnection> edges, boolean connected) {}

    private static Completed completed(ServerLevel level, BlockPos spawn, Set<Long> villages,
                                       List<StructureConnection> connections, List<StructureConnection> junctions) {
        var owners = new HashMap<PlannedPathKey, StructureConnection>();
        for (var edge : connections) {
            if (edge.status() == ConnectionStatus.COMPLETED) owners.put(PlanningUtils.topologyKey(edge), edge);
        }
        if (owners.isEmpty() || villages.isEmpty()) return new Completed(List.of(), false);
        var confirmed = new ArrayList<StructureConnection>();
        var spawnRoads = new ArrayList<RoadSnapshot.Entry>();
        var villageRoads = new ArrayList<RoadSnapshot.Entry>();
        for (var entry : RoadShardStorage.storedEntries(level)) {
            var road = entry.road();
            if (!road.hasOwnerPair() || road.hasProtectedGap()) continue;
            var edge = owners.get(InitialPlanLifecycleOps.ownerKey(road));
            if (edge == null || InitialNetworkAttachment.suppressed(level, road)) continue;
            confirmed.add(edge);
            if (road.containsOwner(pos2dKey(spawn))) spawnRoads.add(entry);
            else if (villages.contains(road.ownerA2dKey()) || villages.contains(road.ownerB2dKey())) {
                villageRoads.add(entry);
            }
        }
        confirmed.addAll(junctions);
        return new Completed(confirmed, reachesVillage(spawn, villages, confirmed)
                || restoredJunction(level, spawn, villages, spawnRoads, villageRoads));
    }

    /** 存档只保留支路和完整主路。先用分片位图筛出接点，再按两条路的定稿铺面验证到村界的通路。 */
    private static boolean restoredJunction(ServerLevel level, BlockPos spawn, Set<Long> villages,
                                            List<RoadSnapshot.Entry> spawnRoads, List<RoadSnapshot.Entry> villageRoads) {
        for (var origin : spawnRoads) {
            var road = origin.road();
            long anchor = road.ownerA2dKey() == pos2dKey(spawn) ? road.ownerB2dKey() : road.ownerA2dKey();
            for (var destination : villageRoads) {
                TaskFailures.throwIfInterrupted();
                var approach = destination.road();
                // 出生点既可能在支路，也可能在主路。两个方向都只认落在另一条道路上的端点。
                if (!covers(destination, anchor) && !covers(origin, approach.ownerA2dKey())
                        && !covers(origin, approach.ownerB2dKey())) continue;
                for (long village : new long[]{approach.ownerA2dKey(), approach.ownerB2dKey()}) {
                    if (!villages.contains(village)) continue;
                    var original = new StructureConnection(spawn, PlanningUtils.posFrom2dKey(village));
                    if (RoadTaskExecutor.reachesOriginalEndpoints(level, original, road, List.of(approach))) return true;
                }
            }
        }
        return false;
    }

    private static boolean covers(RoadSnapshot.Entry entry, long owner) {
        var point = PlanningUtils.posFrom2dKey(owner);
        return entry.footprint().intersectsRect(point.getX(), point.getZ(), point.getX(), point.getZ());
    }

    static boolean reachesVillage(BlockPos spawn, Set<Long> villages, List<StructureConnection> existing) {
        var graph = InitialNetworkConnectivity.from(existing);
        for (long village : villages) {
            if (village != pos2dKey(spawn) && graph.connected(spawn, PlanningUtils.posFrom2dKey(village))) return true;
        }
        return false;
    }
}
