/* 文件职责：用已发布的铺面核对首村和补边所依赖的旧路，允许经过多条主路的内部站。 */
package net.shiroha233.roadweaver.generation;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.pathlogic.junction.RoadPavementConnectivity;
import net.shiroha233.roadweaver.persistence.chunk.RoadChunkKey;
import net.shiroha233.roadweaver.persistence.chunk.RoadSnapshot;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import net.shiroha233.roadweaver.util.TaskFailures;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static net.shiroha233.roadweaver.planning.PlanningUtils.pos2dKey;

/** 一轮选路内复用分片快照。只在起点可达的候选区块里展开实际铺面。 */
public final class PublishedPavement {
    private final BlockPos spawn;
    private final Set<Long> villages = new HashSet<>();
    private final Map<PlannedPathKey, StructureConnection> confirmed = new LinkedHashMap<>();
    private final Map<PlannedPathKey, List<StructureConnection>> confirmedVariants = new LinkedHashMap<>();
    private final Map<Long, List<RoadSnapshot.Entry>> byOwner = new HashMap<>();
    private final RoadSnapshot snapshot;
    private final Map<RoadData, RoadSnapshot.Entry> eligible = new IdentityHashMap<>();
    private final Map<RoadSnapshot.Entry, List<RoadSnapshot.Entry>> neighbors = new HashMap<>();
    private final RoadPavementConnectivity pavement = new RoadPavementConnectivity();
    private final Set<RoadSnapshot.Entry> indexed = new HashSet<>();

    public PublishedPavement(ServerLevel level, List<StructureConnection> connections) {
        spawn = level.getSharedSpawnPos();
        for (var info : StructureFileStorage.getStructureSnapshot(level).locations().structureInfos()) {
            if (info != null && info.pos() != null && StructureInfo.isVillageId(info.structureId())) {
                villages.add(pos2dKey(info.pos()));
            }
        }
        villages.remove(pos2dKey(spawn));
        var owners = new HashMap<PlannedPathKey, List<StructureConnection>>();
        for (var edge : connections) {
            if (edge != null && edge.status() == ConnectionStatus.COMPLETED && edge.from() != null && edge.to() != null) {
                owners.computeIfAbsent(PlanningUtils.topologyKey(edge), ignored -> new ArrayList<>()).add(edge);
            }
        }
        owners.values().forEach(edges -> edges.sort(PublishedPavement::compareConnections));
        snapshot = owners.isEmpty() ? null : RoadShardStorage.constructionSnapshot(level);
        if (snapshot == null) return;
        for (var entry : snapshot.entries().values()) {
            var road = entry.road();
            if (!road.hasOwnerPair()) continue;
            var key = InitialPlanLifecycleOps.ownerKey(road);
            var edges = owners.get(key);
            if (edges == null || InitialNetworkAttachment.suppressed(level, road)) continue;
            confirmed.putIfAbsent(key, edges.getFirst());
            confirmedVariants.putIfAbsent(key, List.copyOf(edges));
            eligible.put(road, entry);
            byOwner.computeIfAbsent(road.ownerA2dKey(), ignored -> new ArrayList<>()).add(entry);
            byOwner.computeIfAbsent(road.ownerB2dKey(), ignored -> new ArrayList<>()).add(entry);
        }
    }

    Set<Long> villages() { return villages; }

    /** 完成边可参与候选排序，最终替代待建边前仍须核对缺口外的实际通路。 */
    List<StructureConnection> confirmed() { return List.copyOf(confirmed.values()); }

    /** 按正式铺面还原结构端高，兼容反向保存和村界收口，保留原连接的平面归属。 */
    public static StructureConnection atRoadHeight(StructureConnection edge, RoadData road) {
        var from = RoadTaskExecutor.nearestEnd(edge.from(), road);
        var to = RoadTaskExecutor.nearestEnd(edge.to(), road);
        return new StructureConnection(from == null ? edge.from() : edge.from().atY(from.getY()),
                to == null ? edge.to() : edge.to().atY(to.getY()), edge.status());
    }

    /** 仅修正本次规划所见的连通依据。施工可能晚于连接表发布，同一归属也可能另有完整道路。 */
    public static List<StructureConnection> planningView(ServerLevel level, List<StructureConnection> connections) {
        if (connections == null || connections.stream().noneMatch(edge -> edge.status() == ConnectionStatus.COMPLETED)) {
            return connections;
        }
        return new PublishedPavement(level, connections).planningView(connections);
    }

    public List<StructureConnection> planningView(List<StructureConnection> connections) {
        var intact = new HashSet<PlannedPathKey>();
        // 结构点可能只保存 X/Z。先确认道路实际接到出生点所在路层，再登记同列高度。
        var heights = new HashMap<Long, Integer>();
        heights.put(pos2dKey(spawn), spawn.getY());
        var pending = new ArrayList<>(confirmed.entrySet());
        pending.sort((left, right) -> compareTopologyKeys(left.getKey(), right.getKey()));
        propagateKnownLayers(heights, pending, intact);

        // 出生点之外的路网也按真实铺面起层，再只接受同层相接的后续边。
        while (true) {
            Map.Entry<PlannedPathKey, StructureConnection> seed = null;
            ConnectedRoad seedRoad = null;
            for (var candidate : pending) {
                if (hasKnownLayer(heights, candidate.getKey())) continue;
                var road = connectedRoad(heights, candidate.getKey());
                if (road != null) {
                    seed = candidate;
                    seedRoad = road;
                    break;
                }
            }
            if (seed == null) break;
            recordLayer(heights, seedRoad);
            intact.add(PlannedPathKey.of(seedRoad.edge()));
            pending.remove(seed);
            propagateKnownLayers(heights, pending, intact);
        }

        var result = new ArrayList<StructureConnection>(connections.size());
        for (var edge : connections) {
            if (edge.status() == ConnectionStatus.COMPLETED && !intact.contains(PlannedPathKey.of(edge))) {
                edge = new StructureConnection(edge.from(), edge.to(), ConnectionStatus.PROTECTED_GAP);
            }
            result.add(edge);
        }
        return result;
    }

    private void propagateKnownLayers(Map<Long, Integer> heights,
                                      List<Map.Entry<PlannedPathKey, StructureConnection>> pending,
                                      Set<PlannedPathKey> intact) {
        boolean changed;
        do {
            changed = false;
            var iterator = pending.iterator();
            while (iterator.hasNext()) {
                var candidate = iterator.next();
                if (!hasKnownLayer(heights, candidate.getKey())) continue;
                var road = connectedRoad(heights, candidate.getKey());
                if (road == null) continue;
                recordLayer(heights, road);
                intact.add(PlannedPathKey.of(road.edge()));
                iterator.remove();
                changed = true;
            }
        } while (changed);
    }

    private static int compareTopologyKeys(PlannedPathKey left, PlannedPathKey right) {
        int first = left.first().compareTo(right.first());
        return first != 0 ? first : left.second().compareTo(right.second());
    }

    private static int compareConnections(StructureConnection left, StructureConnection right) {
        return compareTopologyKeys(PlannedPathKey.of(left), PlannedPathKey.of(right));
    }

    private boolean hasKnownLayer(Map<Long, Integer> heights, PlannedPathKey key) {
        return heights.containsKey(pos2dKey(new BlockPos(key.first().x(), 0, key.first().z())))
                || heights.containsKey(pos2dKey(new BlockPos(key.second().x(), 0, key.second().z())));
    }

    private ConnectedRoad connectedRoad(Map<Long, Integer> heights, PlannedPathKey key) {
        var variants = confirmedVariants.get(key);
        if (variants == null) return null;
        ConnectedRoad connected = null;
        for (var edge : variants) {
            var entries = byOwner.get(pos2dKey(edge.from()));
            if (entries == null) continue;
            for (var entry : entries) {
                var road = entry.road();
                if (!road.containsOwner(pos2dKey(edge.to()))) continue;
                var first = RoadTaskExecutor.nearestEnd(edge.from(), road);
                var last = RoadTaskExecutor.nearestEnd(edge.to(), road);
                if (first == null || last == null
                        || !matchesLayer(heights, edge.from(), first) || !matchesLayer(heights, edge.to(), last)) continue;
                var layeredFrom = edge.from().atY(first.getY());
                var layeredTo = edge.to().atY(last.getY());
                if (!connectsAtHeight(layeredFrom, layeredTo)) continue;
                if (connected == null || compareRoads(entry, edge, connected) < 0) {
                    connected = new ConnectedRoad(edge, road, entry.fingerprint());
                }
            }
        }
        return connected;
    }

    private static int compareRoads(RoadSnapshot.Entry entry, StructureConnection edge, ConnectedRoad current) {
        int fingerprint = Long.compareUnsigned(entry.fingerprint(), current.fingerprint());
        if (fingerprint != 0) return fingerprint;
        return compareConnections(edge, current.edge());
    }

    private boolean connectsAtHeight(BlockPos from, BlockPos to) {
        return reaches(from, Set.of(pos2dKey(to)), to, true);
    }

    private void recordLayer(Map<Long, Integer> heights, ConnectedRoad connected) {
        var edge = connected.edge();
        var road = connected.road();
        heights.putIfAbsent(pos2dKey(edge.from()), RoadTaskExecutor.nearestEnd(edge.from(), road).getY());
        heights.putIfAbsent(pos2dKey(edge.to()), RoadTaskExecutor.nearestEnd(edge.to(), road).getY());
    }

    private record ConnectedRoad(StructureConnection edge, RoadData road, long fingerprint) {}

    private static boolean atEndpoint(BlockPos endpoint, BlockPos station) {
        return station != null && pos2dKey(endpoint) == pos2dKey(station);
    }

    private boolean matchesLayer(Map<Long, Integer> heights, BlockPos endpoint, BlockPos station) {
        if (!atEndpoint(endpoint, station)) return true;
        var known = heights.get(pos2dKey(endpoint));
        if (known != null && Math.abs((long) known - station.getY()) > RoadConstants.MAX_HEIGHT_STEP) return false;
        return acceptsHeight(endpoint, station);
    }

    private static boolean acceptsHeight(BlockPos endpoint, BlockPos station) {
        return endpoint.getY() == 0 || Math.abs((long) station.getY() - endpoint.getY()) <= RoadConstants.MAX_HEIGHT_STEP;
    }

    boolean reachesVillage() {
        return reaches(spawn, villages, null);
    }

    /** 出生点还原实际标高，其他端点保留请求层。村庄可在本侧路段的村界入口收口。 */
    public boolean connects(BlockPos from, BlockPos to) {
        return reaches(from, Set.of(pos2dKey(to)), to);
    }

    private boolean reaches(BlockPos from, Set<Long> targets, BlockPos requested) {
        return reaches(from, targets, requested, false);
    }

    private boolean reaches(BlockPos from, Set<Long> targets, BlockPos requested, boolean exactHeight) {
        var start = byOwner.get(pos2dKey(from));
        if (start == null || targets.stream().noneMatch(byOwner::containsKey)) return false;
        var pending = new ArrayDeque<>(start);
        var seen = new HashSet<>(start);
        var origins = new HashSet<BlockPos>();
        var ends = new HashSet<BlockPos>();
        while (!pending.isEmpty()) {
            TaskFailures.throwIfInterrupted();
            var entry = pending.removeFirst();
            var road = entry.road();
            if (indexed.add(entry)) pavement.add(road);
            if (road.containsOwner(pos2dKey(from))) addEntrances(origins, from, road);
            if (targets.contains(road.ownerA2dKey())) addEntrances(ends,
                    requested != null ? requested : PlanningUtils.posFrom2dKey(road.ownerA2dKey()), road);
            if (targets.contains(road.ownerB2dKey())) addEntrances(ends,
                    requested != null ? requested : PlanningUtils.posFrom2dKey(road.ownerB2dKey()), road);
            for (var origin : origins) {
                for (var end : ends) {
                    if (exactHeight ? pavement.connectsAtHeight(origin, end) : pavement.connects(origin, end)) return true;
                }
            }
            if (seen.size() < eligible.size()) {
                for (var next : neighbors.computeIfAbsent(entry, this::findNeighbors)) {
                    if (seen.add(next)) pending.addLast(next);
                }
            }
        }
        return false;
    }

    /** 同批补边按需复用候选邻路。实际入口和层高仍随每次请求核对。 */
    private List<RoadSnapshot.Entry> findNeighbors(RoadSnapshot.Entry entry) {
        var checkedChunks = new LongOpenHashSet();
        var adjacentRoads = new LinkedHashSet<RoadSnapshot.Entry>();
        for (long key : entry.footprint().chunkKeys()) {
            var chunk = RoadChunkKey.fromPacked(key);
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    long neighbor = RoadChunkKey.pack(chunk.x() + dx, chunk.z() + dz);
                    if (!checkedChunks.add(neighbor)) continue;
                    for (var adjacent : snapshot.queryChunk(neighbor)) {
                        var next = eligible.get(adjacent);
                        if (next != null && next != entry) adjacentRoads.add(next);
                    }
                }
            }
        }
        return List.copyOf(adjacentRoads);
    }

    private void addEntrances(Set<BlockPos> entries, BlockPos endpoint, RoadData road) {
        long key = pos2dKey(endpoint);
        // 铺面连通检查已经允许一级台阶，出生点只传真实脚下坐标。
        entries.add(key == pos2dKey(spawn) ? spawn : endpoint);
        if (villages.contains(key)) addVillageEntrance(entries, endpoint, road);
    }

    /** 村界可以水平裁切，指定了标高的请求仍须接到可迈步的楼层。 */
    static void addVillageEntrance(java.util.Collection<BlockPos> entries, BlockPos endpoint, RoadData road) {
        var entrance = RoadTaskExecutor.nearestEnd(endpoint, road);
        if (entrance != null && acceptsHeight(endpoint, entrance)) entries.add(entrance);
    }
}
