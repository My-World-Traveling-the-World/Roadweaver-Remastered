/* 文件职责：在开局精采前选取出生点到首村的路线和共用路段，发布后复核连通。 */
package net.shiroha233.roadweaver.generation;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.CoordKeys;
import net.shiroha233.roadweaver.core.model.PlannedRoute;
import net.shiroha233.roadweaver.core.model.StructureConnection;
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
import java.util.EnumMap;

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

    /**
     * 开局只为粗采样保留出生点周围的四个主方向候选。
     * 这里不判断最终路线优劣，真正的质量排序必须等粗稿带回高程和桥隧信息后进行。
     */
    public static SpawnFirstRoutes preselectDirections(ServerLevel level, List<StructureConnection> tasks,
                                                       List<StructureConnection> connections) {
        var existing = new PublishedPavement(level, connections);
        if (existing.villages().isEmpty()) return all(tasks);
        if (existing.reachesVillage()) return new SpawnFirstRoutes(List.of(), List.copyOf(tasks), true);
        var settings = ConfigService.routeSettings();
        return chooseDirections(level.getSharedSpawnPos(), existing.villages(), tasks, connections,
                automatic(level, tasks), settings.roadAppearance().roadWidth(), shareRadius(settings));
    }

    /** 每个现有出生点出口保留一条完整首村链，不能只采第一段而漏掉通向村庄的后半段。 */
    static SpawnFirstRoutes chooseDirections(BlockPos spawn, Set<Long> villages,
            List<StructureConnection> tasks, List<StructureConnection> existing,
            Set<StructureConnection> eligible, int width, int shareRadius) {
        var paths = new HashMap<StructureConnection, List<BlockPos>>();
        for (var edge : tasks) {
            if (eligible.contains(edge)) paths.put(edge, List.of());
        }
        var base = choose(spawn, villages, tasks, existing, paths, width, 0);
        if (base.first().isEmpty() || tasks.size() <= base.first().size()) return base;
        var graph = new HashMap<Long, List<StructureConnection>>();
        for (var edge : existing) {
            if (edge.status() == ConnectionStatus.COMPLETED) link(graph, edge);
        }
        for (var edge : tasks) {
            if (edge.status() == ConnectionStatus.PLANNED && paths.containsKey(edge)) link(graph, edge);
        }
        long root = pos2dKey(spawn);
        Set<StructureConnection> selected = new HashSet<>(base.first());
        for (Direction direction : Direction.values()) {
            if (direction == Direction.UNKNOWN) continue;
            var exits = graph.getOrDefault(root, List.of()).stream()
                    .filter(edge -> directionFrom(spawn, edge) == direction).toList();
            if (exits.isEmpty()) continue;
            var directional = new HashMap<>(graph);
            directional.put(root, exits);
            var target = nearestVillage(root, villages, directional, paths, false);
            for (var step = target; step != null && step.edge != null; step = step.previous) {
                if (step.edge.status() == ConnectionStatus.PLANNED) selected.add(step.edge);
            }
        }
        if (shareRadius > 0) includeBridgeCandidates(paths.keySet(), selected, shareRadius);
        if (selected.size() <= base.first().size()) return base;

        List<StructureConnection> first = tasks.stream().filter(selected::contains).toList();
        List<StructureConnection> remaining = tasks.stream().filter(edge -> !selected.contains(edge)).toList();
        return new SpawnFirstRoutes(first, remaining, false);
    }

    public static SpawnFirstRoutes select(ServerLevel level, List<StructureConnection> tasks,
                                         List<StructureConnection> connections) {
        return select(level, tasks, connections, true);
    }

    /** 粗采样已经交付路径草稿后，按四方向质量选择首批路线。 */
    public static SpawnFirstRoutes selectAfterCoarse(ServerLevel level, List<StructureConnection> tasks,
                                                     List<StructureConnection> connections) {
        return select(level, tasks, connections, true, true);
    }

    /** 只认可当前采样模式和配置下的有效粗稿，缺稿的批次要先准备结构与地形。 */
    static boolean hasDrafts(ServerLevel level, List<StructureConnection> tasks) {
        var mode = TerrainSamplingSessions.forLevel(level).effectiveMode();
        var readDraft = PlannedPathCache.batchReader(level, mode, ConfigService.routeSettings().pathfindingCost());
        for (var edge : tasks) {
            TaskFailures.throwIfInterrupted();
            if (readDraft.apply(edge).size() < 2) return false;
        }
        return true;
    }

    /** 续建以距出生点最近的待建端点为起点。同批必须协商的共桥与借道可超过批量上限。 */
    static List<StructureConnection> nextBatch(ServerLevel level, List<StructureConnection> pending, SharedDrafts drafts) {
        if (pending.size() <= 1) return List.copyOf(pending);
        var settings = ConfigService.routeSettings();
        var mode = TerrainSamplingSessions.forLevel(level).effectiveMode();
        var reader = PlannedPathCache.reader(level, mode, settings.pathfindingCost());
        drafts.prepare(reader);
        return nextBatch(level.getSharedSpawnPos(), pending, 1, automatic(level, pending),
                settings.roadAppearance().roadWidth(), shareRadius(settings),
                reader, drafts);
    }

    static List<StructureConnection> nextBatch(BlockPos spawn, List<StructureConnection> pending, int limit,
                                               Set<StructureConnection> eligible, int width, int shareRadius,
                                               Function<StructureConnection, List<BlockPos>> readDraft) {
        return nextBatch(spawn, pending, limit, eligible, width, shareRadius, readDraft, new SharedDrafts());
    }

    static List<StructureConnection> nextBatch(BlockPos spawn, List<StructureConnection> pending, int limit,
                                               Set<StructureConnection> eligible, int width, int shareRadius,
                                               Function<StructureConnection, List<BlockPos>> readDraft, SharedDrafts drafts) {
        if (limit <= 0) return List.of();
        var order = Comparator.comparingDouble((StructureConnection edge) ->
                Math.min(horizontal(spawn, edge.from()), horizontal(spawn, edge.to())));
        var nearest = limit == 1 ? pending.stream().min(order).stream().toList()
                : pending.stream().sorted(order).limit(limit).toList();
        var selected = new HashSet<>(nearest);
        selected.retainAll(eligible);
        if (selected.isEmpty()) return nearest;
        if (shareRadius > 0) includeBridgeCandidates(eligible, selected, shareRadius);
        // 自动路线全在本批时，共桥和借道都无法再引入新边。
        if (selected.size() < eligible.size()) drafts.include(eligible, selected, Math.max(1, width), readDraft);
        // 依赖判断只采用自动路线，批次中原有的手绘任务仍交给各自的生成入口。
        selected.addAll(nearest);
        return pending.stream().filter(selected::contains).toList();
    }

    private static SpawnFirstRoutes select(ServerLevel level, List<StructureConnection> tasks,
                                          List<StructureConnection> connections, boolean readCache) {
        return select(level, tasks, connections, readCache, false);
    }

    private static SpawnFirstRoutes select(ServerLevel level, List<StructureConnection> tasks,
                                           List<StructureConnection> connections, boolean readCache,
                                           boolean preferQuality) {
        BlockPos spawn = level.getSharedSpawnPos();
        var existing = new PublishedPavement(level, connections);
        var villages = existing.villages();
        if (villages.isEmpty()) return all(tasks);
        if (existing.reachesVillage()) return new SpawnFirstRoutes(List.of(), List.copyOf(tasks), true);
        var settings = ConfigService.routeSettings();
        Function<StructureConnection, List<BlockPos>> readDraft = readCache
                ? PlannedPathCache.batchReader(level, TerrainSamplingSessions.forLevel(level).effectiveMode(), settings.pathfindingCost())
                : edge -> List.of();
        var paths = new HashMap<StructureConnection, List<BlockPos>>();
        for (var edge : automatic(level, tasks)) {
            TaskFailures.throwIfInterrupted();
            paths.put(edge, readDraft.apply(edge));
        }
        int shareRadius = readCache ? 0 : shareRadius(settings);
        if (preferQuality && readCache) {
            return chooseAfterCoarse(spawn, villages, tasks, existing.confirmed(), paths,
                    settings.roadAppearance().roadWidth(), shareRadius);
        }
        return choose(spawn, villages, tasks, existing.confirmed(), paths, settings.roadAppearance().roadWidth(),
                shareRadius);
    }

    private static int shareRadius(ModConfig settings) {
        var cost = settings.pathfindingCost();
        return cost.corridorAttractRadius() > 0 && cost.corridorAttractFactor() < 1 ? settings.bridgeShareRadius() : 0;
    }

    private static Set<StructureConnection> automatic(ServerLevel level, List<StructureConnection> tasks) {
        var eligible = new HashSet<StructureConnection>();
        var automatic = InitialNetworkAttachment.automaticEdges(level);
        for (var edge : tasks) {
            TaskFailures.throwIfInterrupted();
            if (automatic.test(edge)) eligible.add(edge);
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
        // 已完成的二维边只用于估算里程，旧路的实际连通性已在选路前核对。
        // 旧路单独到村却缺少可通铺面时，再选一遍独立待建线，避免把远端也拉入首批。
        if (selected.isEmpty()) return choose(spawn, villages, tasks, List.of(), paths, width, preselectShareRadius);
        if (selected.size() < paths.size()) {
            if (hasDrafts) includeRelated(sharedSections(paths, Math.max(1, width)), selected);
            else if (preselectShareRadius > 0) includeBridgeCandidates(paths.keySet(), selected, preselectShareRadius);
        }
        var first = new ArrayList<StructureConnection>();
        var remaining = new ArrayList<StructureConnection>();
        for (var edge : tasks) {
            if (selected.contains(edge)) first.add(edge);
            else remaining.add(edge);
        }
        return new SpawnFirstRoutes(List.copyOf(first), List.copyOf(remaining), false);
    }

    /** 粗稿齐备后再比较路线质量，长度只作为最后的稳定性排序项。 */
    static SpawnFirstRoutes chooseAfterCoarse(BlockPos spawn, Set<Long> villages,
                                              List<StructureConnection> tasks,
                                              List<StructureConnection> existing,
                                              Map<StructureConnection, List<BlockPos>> paths,
                                              int width, int preselectShareRadius) {
        if (paths.values().stream().noneMatch(path -> path != null && path.size() >= 2)) {
            return choose(spawn, villages, tasks, existing, paths, width, preselectShareRadius);
        }
        var graph = new HashMap<Long, List<StructureConnection>>();
        for (var edge : existing) {
            if (edge.status() == ConnectionStatus.COMPLETED) link(graph, edge);
        }
        for (var edge : tasks) {
            if (edge.status() == ConnectionStatus.PLANNED && paths.containsKey(edge)) link(graph, edge);
        }
        QualityCandidate best = bestQualityCandidate(spawn, villages, graph, paths);
        if (best == null || best.score.missing() > 0) {
            return choose(spawn, villages, tasks, existing, paths, width, preselectShareRadius);
        }

        var selected = new HashSet<StructureConnection>();
        for (var step = best.state; step.edge != null; step = step.previous) {
            if (step.edge.status() == ConnectionStatus.PLANNED) selected.add(step.edge);
        }
        if (selected.isEmpty()) return choose(spawn, villages, tasks, existing, paths, width, preselectShareRadius);
        if (selected.size() < paths.size()) includeRelated(sharedSections(paths, Math.max(1, width)), selected);
        var first = new ArrayList<StructureConnection>();
        var remaining = new ArrayList<StructureConnection>();
        for (var edge : tasks) {
            if (selected.contains(edge)) first.add(edge);
            else remaining.add(edge);
        }
        return new SpawnFirstRoutes(List.copyOf(first), List.copyOf(remaining), false);
    }

    private static QualityCandidate bestQualityCandidate(BlockPos spawn, Set<Long> villages,
                                                         Map<Long, List<StructureConnection>> graph,
                                                         Map<StructureConnection, List<BlockPos>> paths) {
        long spawnKey = pos2dKey(spawn);
        ArrayDeque<QualityState> queue = new ArrayDeque<>();
        queue.add(new QualityState(spawnKey, 0, 0, 0, 0, 0, 0, 0, Direction.UNKNOWN,
                null, null, Set.of(spawnKey), Set.of()));
        EnumMap<Direction, QualityCandidate> byDirection = new EnumMap<>(Direction.class);
        var metricsByEdge = new HashMap<StructureConnection, RouteMetrics>();
        QualityCandidate unknown = null;
        int explored = 0;
        while (!queue.isEmpty() && explored++ < 4096) {
            TaskFailures.throwIfInterrupted();
            QualityState current = queue.removeFirst();
            if (current.node != spawnKey && villages.contains(current.node)) {
                var candidate = new QualityCandidate(current, current.score(spawn, current.node));
                if (current.direction == Direction.UNKNOWN) unknown = better(unknown, candidate);
                else byDirection.merge(current.direction, candidate, SpawnFirstRoutes::better);
                continue;
            }
            if (current.used.size() >= 24) continue;
            List<StructureConnection> edges = new ArrayList<>(graph.getOrDefault(current.node, List.of()));
            edges.sort(SpawnFirstRoutes::compareStableEdge);
            for (var edge : edges) {
                if (current.used.contains(edge)) continue;
                long other = current.node == pos2dKey(edge.from()) ? pos2dKey(edge.to()) : pos2dKey(edge.from());
                if (current.nodes.contains(other)) continue;
                RouteMetrics metrics = metricsByEdge.computeIfAbsent(edge,
                        next -> RouteMetrics.of(next, paths.getOrDefault(next, List.of())));
                boolean build = edge.status() == ConnectionStatus.PLANNED;
                Direction direction = current.direction == Direction.UNKNOWN
                        ? directionFrom(spawn, edge) : current.direction;
                Set<Long> nodes = new HashSet<>(current.nodes);
                nodes.add(other);
                Set<StructureConnection> used = new HashSet<>(current.used);
                used.add(edge);
                queue.addLast(current.extend(other, edge, metrics, build, direction, nodes, used));
            }
        }
        QualityCandidate best = unknown;
        for (QualityCandidate candidate : byDirection.values()) best = better(best, candidate);
        return best;
    }

    private static QualityCandidate better(QualityCandidate left, QualityCandidate right) {
        if (left == null) return right;
        if (right == null) return left;
        return QUALITY_ORDER.compare(left.score, right.score) <= 0 ? left : right;
    }

    private static final Comparator<QualityScore> QUALITY_ORDER = Comparator
            .comparingInt(QualityScore::missing)
            .thenComparingInt(QualityScore::hardFailures)
            .thenComparingDouble(QualityScore::maxGrade)
            .thenComparingDouble(QualityScore::gradeEnergy)
            .thenComparingDouble(QualityScore::detour)
            .thenComparingInt(QualityScore::complexity)
            .thenComparingInt(QualityScore::turns)
            .thenComparingDouble(QualityScore::length)
            .thenComparingInt(score -> score.direction.ordinal())
            .thenComparingLong(QualityScore::node);

    private record QualityCandidate(QualityState state, QualityScore score) {}

    private record QualityState(long node, int missing, int hardFailures, double maxGrade,
                                double gradeEnergy, double length, int turns, int complexity,
                                Direction direction, QualityState previous, StructureConnection edge,
                                Set<Long> nodes, Set<StructureConnection> used) {
        QualityState extend(long next, StructureConnection edge, RouteMetrics metrics, boolean build,
                            Direction firstDirection, Set<Long> nextNodes, Set<StructureConnection> nextUsed) {
            int nextMissing = missing + (build && !metrics.valid ? 1 : 0);
            return new QualityState(next,
                    nextMissing,
                    hardFailures + (build ? metrics.hardFailures : 0),
                    build ? Math.max(maxGrade, metrics.maxGrade) : maxGrade,
                    gradeEnergy + (build ? metrics.gradeEnergy : 0),
                    length + metrics.length,
                    turns + (build ? metrics.turns : 0),
                    complexity + (build ? metrics.complexity : 0),
                    firstDirection, this, edge, nextNodes, nextUsed);
        }

        QualityScore score(BlockPos spawn, long destination) {
            double direct = Math.max(1.0, horizontal(spawn, posFrom2dKey(destination)));
            return new QualityScore(missing, hardFailures, maxGrade, gradeEnergy,
                    length / direct, complexity, turns, length, direction, destination);
        }
    }

    private record QualityScore(int missing, int hardFailures, double maxGrade, double gradeEnergy,
                                double detour, int complexity, int turns, double length,
                                Direction direction, long node) {}

    private record RouteMetrics(boolean valid, int hardFailures, double maxGrade,
                                double gradeEnergy, double length, int turns, int complexity) {
        static RouteMetrics of(StructureConnection edge, List<BlockPos> path) {
            if (path == null || path.size() < 2) {
                return new RouteMetrics(false, 1, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY,
                        horizontal(edge.from(), edge.to()), 0, 0);
            }
            double length = 0;
            double gradeEnergy = 0;
            double maxGrade = 0;
            int hardFailures = 0;
            int turns = 0;
            int previousDx = 0;
            int previousDz = 0;
            for (int i = 1; i < path.size(); i++) {
                BlockPos a = path.get(i - 1);
                BlockPos b = path.get(i);
                double horizontal = horizontal(a, b);
                double dy = Math.abs((double) b.getY() - a.getY());
                if (horizontal == 0 && dy > 0) hardFailures++;
                double grade = horizontal == 0 ? (dy > 0 ? Double.POSITIVE_INFINITY : 0) : dy / horizontal;
                maxGrade = Math.max(maxGrade, grade);
                gradeEnergy += grade * grade * Math.max(1.0, horizontal);
                length += horizontal;
                int dx = Integer.compare(b.getX(), a.getX());
                int dz = Integer.compare(b.getZ(), a.getZ());
                if ((previousDx != 0 || previousDz != 0) && (dx != previousDx || dz != previousDz)) turns++;
                previousDx = dx;
                previousDz = dz;
            }
            int complexity = 0;
            if (path instanceof PlannedRoute route) {
                for (int i = 0; i < route.size(); i++) {
                    complexity += switch (route.modeAt(i)) {
                        case ROAD -> 0;
                        case CULVERT, SHORT_CROSSING -> 1;
                        case BRIDGE -> 2;
                        case TUNNEL -> 3;
                    };
                }
            }
            return new RouteMetrics(true, hardFailures, maxGrade, gradeEnergy, length, turns, complexity);
        }
    }

    private enum Direction { NORTH, EAST, SOUTH, WEST, UNKNOWN }

    private static Direction directionFrom(BlockPos spawn, StructureConnection edge) {
        long spawnKey = pos2dKey(spawn);
        BlockPos target;
        if (pos2dKey(edge.from()) == spawnKey) target = edge.to();
        else if (pos2dKey(edge.to()) == spawnKey) target = edge.from();
        else target = horizontal(spawn, edge.from()) <= horizontal(spawn, edge.to()) ? edge.from() : edge.to();
        return directionFrom(spawn, target);
    }

    private static Direction directionFrom(BlockPos spawn, BlockPos target) {
        int dx = target.getX() - spawn.getX();
        int dz = target.getZ() - spawn.getZ();
        if (dx == 0 && dz == 0) return Direction.UNKNOWN;
        if (Math.abs(dx) >= Math.abs(dz)) return dx >= 0 ? Direction.EAST : Direction.WEST;
        return dz >= 0 ? Direction.SOUTH : Direction.NORTH;
    }

    private static int compareStableEdge(StructureConnection left, StructureConnection right) {
        long leftA = Math.min(pos2dKey(left.from()), pos2dKey(left.to()));
        long rightA = Math.min(pos2dKey(right.from()), pos2dKey(right.to()));
        int result = Long.compare(leftA, rightA);
        if (result != 0) return result;
        return Long.compare(Math.max(pos2dKey(left.from()), pos2dKey(left.to())),
                Math.max(pos2dKey(right.from()), pos2dKey(right.to())));
    }

    private static BlockPos posFrom2dKey(long key) {
        return new BlockPos((int) (key >> 32), 0, (int) key);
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
                // 新增缺稿数和里程均非负。反向走回已更近的节点时，无须重算整条粗稿的长度。
                var previous = best.get(other);
                if (previous != null && previous.missing <= current.missing && previous.length <= current.length) continue;
                var path = paths.getOrDefault(edge, List.of());
                boolean build = edge.status() == ConnectionStatus.PLANNED;
                int missing = current.missing + (build && hasDrafts && path.size() < 2 ? 1 : 0);
                double length = current.length + (build ? distance(edge, path) : 0);
                var next = new Step(other, missing, length, current, edge);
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
        var previous = path.getFirst();
        for (int i = 1; i < path.size(); i++) {
            var point = path.get(i);
            sum += horizontal(previous, point);
            previous = point;
        }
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
    private static Map<StructureConnection, Set<StructureConnection>> sharedSections(
            Map<StructureConnection, List<BlockPos>> paths, int width) {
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
        return related;
    }

    private static void includeRelated(Map<StructureConnection, Set<StructureConnection>> related,
                                       Set<StructureConnection> selected) {
        var pending = new ArrayDeque<>(selected);
        while (!pending.isEmpty()) {
            for (var edge : related.getOrDefault(pending.removeFirst(), Set.of())) {
                if (selected.add(edge)) pending.addLast(edge);
            }
        }
    }

    /** 一次远端续建只保存稿件版本和邻接关系。整组退出后可直接复用剩下的组。 */
    static final class SharedDrafts {
        private Map<StructureConnection, PlannedPathCache.DraftReader.Stamp> stamps = Map.of();
        private Map<StructureConnection, Set<StructureConnection>> related = Map.of();
        private int roadWidth;
        private PlannedPathCache.DraftReader reader;

        void prepare(PlannedPathCache.DraftReader current) {
            if (!current.equals(reader)) {
                stamps = Map.of();
                related = Map.of();
                reader = current;
            }
        }

        private boolean reusable(Set<StructureConnection> eligible, int width) {
            if (reader == null || width != roadWidth || eligible.size() > stamps.size()) return false;
            for (var edge : eligible) {
                TaskFailures.throwIfInterrupted();
                var stamp = stamps.get(edge);
                if (stamp == null || !stamp.current(reader.level())) return false;
                // 删除或暂缓组内部分道路后，原有中继边不能继续证明另外两条路共用。
                var neighbors = related.get(edge);
                if (neighbors != null && !eligible.containsAll(neighbors)) return false;
            }
            return true;
        }

        void include(Set<StructureConnection> eligible, Set<StructureConnection> selected, int width,
                     Function<StructureConnection, List<BlockPos>> readDraft) {
            if (!reusable(eligible, width)) {
                // 新档远端通常还没有草稿，先读本批，避免为缺稿路线遍历整张路网。
                var paths = new HashMap<StructureConnection, List<BlockPos>>();
                for (var edge : selected) paths.put(edge, readDraft.apply(edge));
                if (paths.values().stream().noneMatch(path -> path.size() >= 2)) return;
                var versions = new HashMap<StructureConnection, PlannedPathCache.DraftReader.Stamp>();
                for (var edge : eligible) {
                    TaskFailures.throwIfInterrupted();
                    var path = paths.computeIfAbsent(edge, readDraft);
                    if (reader != null && !path.isEmpty()) {
                        var stamp = reader.stamp(edge, path);
                        if (stamp != null) versions.put(edge, stamp);
                    }
                }
                related = sharedSections(paths, width);
                stamps = versions;
                roadWidth = width;
            }
            includeRelated(related, selected);
        }
    }

    private static void connect(Map<StructureConnection, Set<StructureConnection>> related,
                                StructureConnection edge, StructureConnection other) {
        if (other == null || edge.equals(other)) return;
        related.computeIfAbsent(edge, ignored -> new HashSet<>()).add(other);
        related.computeIfAbsent(other, ignored -> new HashSet<>()).add(edge);
    }

    /** 本批和重进都用已落库的主路、支路核对，统计用的虚拟接点不能替代实际铺面。 */
    public static boolean connected(ServerLevel level, List<StructureConnection> connections, List<StructureConnection> junctions) {
        return new PublishedPavement(level, connections).reachesVillage();
    }

    private static SpawnFirstRoutes all(List<StructureConnection> tasks) {
        return new SpawnFirstRoutes(List.copyOf(tasks), List.of(), false);
    }
}
