/* 文件职责：持久化结构位置、来源和道路连接状态。 */
package net.shiroha233.roadweaver.persistence.files;

import static net.shiroha233.roadweaver.persistence.files.StoredStructureConnections.mergeConnections;
import static net.shiroha233.roadweaver.persistence.files.StoredStructureConnections.normalizeConnections;
import static net.shiroha233.roadweaver.persistence.files.StoredStructureConnections.validConnection;

import net.minecraft.core.BlockPos;

import net.minecraft.server.level.ServerLevel;

import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.StructureLocationData;
import net.shiroha233.roadweaver.persistence.WorldDataProvider.ConnectionSnapshot;
import net.shiroha233.roadweaver.runtime.RoadLifecycle;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * 结构文件存储：世界级 JSON 状态文件。
 */
public final class StructureFileStorage {
    private StructureFileStorage() {}

    public static final int SOURCE_PREDICTED = 0;
    public static final int SOURCE_MANUAL = 1;
    public static final int SCAN_TILE_SIZE_CHUNKS = 128;

    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final String CATEGORY = "structures";
    private static final String STATE_FILE = "state.json";

    /** 连接发布推进版本。只有结构位置或来源变化时才需重建建筑快照。 */
    private static final VersionedSnapshotCache<ServerLevel, StructureSnapshot> SNAPSHOT_CACHE =
            new VersionedSnapshotCache<>();

    /** 连接、手绘归属和扫描进度共同提交，大型存档在同一份主文件中指定生效的结构表。 */
    static class StateHeader {
        String structureTable;
        String structureSha256;
        List<ConnectionPage> connectionPages;
        List<StructureConnection> connections = new ArrayList<>();
        Set<Long> plannedTileKeys = new HashSet<>();
        Map<Long, Long> plannedTileCenters = new HashMap<>();
        Map<String, String> meta = new HashMap<>();
        Map<Long, Long> scanTiles = new HashMap<>();
        Set<String> suppressedConnections = new HashSet<>();
        Set<String> failedFallbackAttempts = new HashSet<>();
        Map<String, StoredInputRetries.InputRetry> inputRetries = new HashMap<>();
    }

    static final class StateData extends StateHeader {
        transient boolean readFailed; // 本次读取的标志不得写入存档。
        transient boolean structuresChanged;
        transient boolean pagesNeedRefresh;
        private transient ConnectionSnapshot connectionSnapshot;
        private transient StoredStructureConnections.Index connectionIndex;
        // 读档核对旧归属，之后仅增删或换端点时重查。
        private transient boolean ownersChecked;
        StructureLocationData structureLocations = new StructureLocationData(new ArrayList<>(), new ArrayList<>());
        Map<Long, Integer> structureSources = new HashMap<>();
        /** 256格空间桶只驻留内存，结构变更后清空，下次查询按当前数据重建。 */
        private transient Map<Long, List<StructureInfo>> structureBuckets;
    }

    public record StructureSnapshot(StructureLocationData locations, Map<Long, Integer> sources) {
        public StructureSnapshot {
            locations = locations == null
                    ? StructureLocationData.frozen(List.of(), List.of())
                    : StructureLocationData.frozen(locations.structureLocations(), locations.structureInfos());
            sources = sources == null ? Map.of() : Map.copyOf(sources);
        }

        public int sourceAt(BlockPos pos) {
            return pos == null ? -1 : sources.getOrDefault(posKey(pos), SOURCE_PREDICTED);
        }
    }

    public static synchronized StructureLocationData getStructureLocations(ServerLevel level) {
        StructureLocationData data = state(level).structureLocations;
        return new StructureLocationData(data.structureLocations(), data.structureInfos());
    }

    public static synchronized void setStructureLocations(ServerLevel level, StructureLocationData data) {
        if (!RoadLifecycle.allowsWrites()) return;
        StateData state = state(level);
        Map<Long, Integer> previousSources = new HashMap<>(state.structureSources);
        state.structureLocations = data != null ? normalizeStructureLocations(data) : new StructureLocationData(new ArrayList<>(), new ArrayList<>());
        state.structureSources = rebuildSources(state.structureLocations, previousSources, SOURCE_MANUAL);
        markStructuresChanged(state);
        save(level, state);
    }

    public static synchronized List<StructureConnection> getStructureConnections(ServerLevel level) {
        return new ArrayList<>(state(level).connections);
    }

    /** 同一版连接表只筛一次活动项，旧版视图可以安全地交给尚在计算的任务。 */
    public static synchronized ConnectionSnapshot connectionSnapshot(ServerLevel level) {
        var state = state(level);
        if (state.connectionSnapshot == null) {
            state.connectionSnapshot = state.connectionIndex == null ? ConnectionSnapshot.of(state.connections)
                    : state.connectionIndex.snapshot(state.connections);
        }
        return state.connectionSnapshot;
    }

    /** 只有读取成功的连接表才能作为开局任务清空或整网就绪的证据。 */
    public static synchronized void requireReadableConnections(ServerLevel level) {
        if (state(level).readFailed) throw new IllegalStateException("暂时无法读取道路连接表");
    }

    /** 所有权、删除标记或连接状态变动时让主线程丢弃上一轮去重结果。 */
    public static long snapshotVersion(ServerLevel level) {
        return SNAPSHOT_CACHE.version(level);
    }

    public static synchronized void setStructureConnections(ServerLevel level, List<StructureConnection> connections) {
        setStructureConnectionResults(level, connections, Set.of());
    }

    /** 暂缺输入的恢复凭据与最终连接状态共同提交，避免中途退出丢失失败原因。 */
    public static synchronized void setStructureConnectionResults(ServerLevel level,
            List<StructureConnection> connections, Set<PlannedPathKey> missingInput) {
        if (!RoadLifecycle.allowsWrites()) return;
        StateData state = state(level);
        var previous = state.connections;
        var change = StoredStructureConnections.compare(previous, connections);
        if (change.index() >= 0) {
            var next = connections.get(change.index());
            replaceAt(level, state, change.index(), next, missingInput.contains(PlannedPathKey.of(next)));
            return;
        }
        if (!change.sameEndpoints()) {
            state.connections = normalizeConnections(connections);
            state.connections.removeIf(connection -> isSuppressed(state, connection.from(), connection.to()));
            state.ownersChecked = false;
        } else if (change.index() != ConnectionPage.UNCHANGED) {
            state.connections = new ArrayList<>(connections);
        }
        StoredInputRetries.update(state, previous, missingInput);
        if (change.index() == ConnectionPage.COMPARE_ALL) state.connectionIndex = null;
        publishConnections(level, state, change.index(), previous.equals(state.connections));
    }

    /** 同端点的状态切换只改一个槽位。三维端点索引在首次查找时建立，增删改线后失效。 */
    public static synchronized StructureConnection updateStructureConnection(ServerLevel level, StructureConnection original,
            StructureConnection updated, ConnectionStatus... allowedFrom) {
        return updateStructureConnectionResult(level, original, updated, false, allowedFrom);
    }

    /** 普通终验拒绝不建立恢复凭据，只有生成入口确认的缺输入才允许有限次自动恢复。 */
    public static synchronized StructureConnection updateStructureConnectionResult(ServerLevel level,
            StructureConnection original, StructureConnection updated, boolean missingInput, ConnectionStatus... allowedFrom) {
        if (!RoadLifecycle.allowsWrites() || !validConnection(original) || !validConnection(updated)) return null;
        var state = state(level);
        if (state.readFailed || isSuppressed(state, updated.from(), updated.to())) return null;
        if (state.connectionIndex == null) state.connectionIndex = new StoredStructureConnections.Index(state.connections);
        var key = PlannedPathKey.of(original);
        var index = state.connectionIndex.positions.get(key);
        if (index == null) return null;
        if (allowedFrom.length > 0 && !List.of(allowedFrom).contains(state.connections.get(index).status())) return null;
        var target = PlannedPathKey.of(updated);
        if (key.equals(target)) {
            replaceAt(level, state, index, StoredStructureConnections.stable(updated), missingInput);
            return RoadLifecycle.allowsWrites() ? state.connections.get(index) : null;
        }
        // 归并保留同键首次出现的位置，状态和方向取优先级胜出的记录。
        int retained = Math.min(index, state.connectionIndex.positions.getOrDefault(target, index));
        var next = new ArrayList<>(state.connections);
        next.set(index, updated);
        setStructureConnectionResults(level, next, missingInput ? Set.of(target) : Set.of());
        return RoadLifecycle.allowsWrites() ? state.connections.get(retained) : null;
    }

    private static void replaceAt(ServerLevel level, StateData state, int index, StructureConnection next,
            boolean missingInput) {
        var previous = state.connections.set(index, next);
        StoredInputRetries.update(state, previous, next, missingInput);
        if (state.connectionIndex != null) state.connectionIndex.setStatus(index, next.status());
        publishConnections(level, state, index, previous.equals(next));
    }

    private static void publishConnections(ServerLevel level, StateData state, int change, boolean sameContent) {
        // 内容相同时仍替换内存中的请求实例，待生成任务按对象身份识别取消后的重提。
        if (change != ConnectionPage.UNCHANGED) state.connectionSnapshot = null;
        var migrated = state.meta.put("legacy_connections_migrated", "1");
        boolean ownersChanged = !state.ownersChecked && PlayerRouteSubmissions.retainCurrentEdges(state.meta, state.connections);
        state.ownersChecked = true;
        if ("1".equals(migrated) && !ownersChanged && sameContent) return;
        save(level, state, sameContent ? ConnectionPage.UNCHANGED : change, ownersChanged);
    }

    /** 仅恢复仍存在且未被新请求替代的三维原边。小恢复表为空时不扫描连接。 */
    public static synchronized List<StructureConnection> reactivateMissingInputFailures(ServerLevel level, long nowMillis) {
        if (!RoadLifecycle.allowsWrites()) return List.of();
        var state = state(level);
        if (state.readFailed || state.inputRetries.isEmpty()) return List.of();
        if (state.connectionIndex == null) state.connectionIndex = new StoredStructureConnections.Index(state.connections);
        var reactivated = StoredInputRetries.reactivate(state, state.connectionIndex, nowMillis);
        if (!reactivated.isEmpty()) {
            state.connectionSnapshot = null;
            save(level, state, ConnectionPage.COMPARE_ALL, false);
        }
        return List.copyOf(reactivated);
    }

    /** 续建在退避期间保留拥有权，耗尽额度的失败不会阻止本轮结束。 */
    public static synchronized boolean hasPendingInputFailures(ServerLevel level, Set<PlannedPathKey> owned) {
        var state = state(level);
        if (state.readFailed || state.inputRetries.isEmpty()) return false;
        if (state.connectionIndex == null) state.connectionIndex = new StoredStructureConnections.Index(state.connections);
        return StoredInputRetries.hasPending(state, state.connectionIndex, owned);
    }

    /** 空表可能来自主动取消；只有首次成功读到旧源时才迁移，并与连接同次落盘。 */
    public static synchronized void migrateLegacyConnections(ServerLevel level,
            java.util.function.Supplier<List<StructureConnection>> legacySource) {
        if (!RoadLifecycle.allowsWrites()) return;
        var state = state(level);
        if (state.readFailed || state.meta.containsKey("legacy_connections_migrated")) return;
        boolean importing = state.connections.isEmpty() && PlayerRouteSubmissions.ids(state.meta).isEmpty();
        if (importing) {
            var legacy = legacySource.get();
            if (legacy != null) {
                state.connections = normalizeConnections(legacy);
                state.connections.removeIf(connection -> isSuppressed(state, connection.from(), connection.to()));
            }
        }
        state.meta.put("legacy_connections_migrated", "1");
        if (importing && !state.connections.isEmpty()) saveConnections(level, state);
        else save(level, state);
        LOGGER.info("旧版连接附件已迁移或由当前存档接管，后续空表保留取消语义 connections={}", state.connections.size());
    }

    /** 与连接一起原子写入接纳清单，避免重开后按草稿推断所有权，抢走已有连线。 */
    public static synchronized List<StructureConnection> addPlayerConnections(ServerLevel level, java.util.UUID route,
            List<StructureConnection> proposed, String submittedRoute) {
        if (!RoadLifecycle.allowsWrites() || proposed.isEmpty()) return List.of();
        var state = state(level);
        var accepted = claimPlayerEdges(state, route, proposed, submittedRoute);
        if (!accepted.isEmpty()) saveConnections(level, state);
        return accepted;
    }

    /** 一批共享原始控制点，因为平滑曲线会用到未被本次接纳的相邻控制点。 */
    public record PlayerRouteSubmission(String snapshot, Set<String> edges) {}

    public static synchronized List<PlayerRouteSubmission> playerRouteSubmissions(ServerLevel level, java.util.UUID route) {
        var state = state(level);
        return state.readFailed ? List.of() : PlayerRouteSubmissions.read(state.meta, route);
    }

    /** 接纳记录与编辑文件分开落盘，重进不能依赖编辑文件仍含有每个已提交 UUID。 */
    public static synchronized Set<java.util.UUID> playerRouteSubmissionIds(ServerLevel level) {
        var state = state(level);
        return state.readFailed ? Set.of() : PlayerRouteSubmissions.ids(state.meta);
    }

    /** 从已接纳批次读取完整三维边身份，供自动拓扑整理保留手绘施工意图。 */
    public static synchronized Set<String> submittedPlayerEdges(ServerLevel level) {
        var state = state(level);
        var edges = new HashSet<String>();
        for (var route : PlayerRouteSubmissions.ids(state.meta)) {
            var submissions = PlayerRouteSubmissions.read(state.meta, route);
            if (submissions != null) for (var submission : submissions) edges.addAll(submission.edges());
        }
        return Set.copyOf(edges);
    }

    /** 一轮顺序筛选共享同一份接纳记录，空批次跳过解析。异步求解后再发布时重新创建。 */
    public static Predicate<StructureConnection> submittedPlayerEdgeFilter(ServerLevel level) {
        return new Predicate<>() {
            private Set<String> submitted;

            @Override public boolean test(StructureConnection edge) {
                if (submitted == null) submitted = submittedPlayerEdges(level);
                return !submitted.isEmpty() && submitted.contains(playerEdge(edge));
            }
        };
    }

    static List<StructureConnection> claimPlayerEdges(StateData state, java.util.UUID route,
            List<StructureConnection> proposed, String submittedRoute) {
        var occupied = new HashSet<PlannedPathKey>();
        for (var c : state.connections) occupied.add(PlannedPathKey.of(c));
        var accepted = new ArrayList<StructureConnection>();
        for (var c : proposed) {
            if (!isSuppressed(state, c.from(), c.to()) && occupied.add(PlannedPathKey.of(c))) {
                accepted.add(StoredStructureConnections.stable(c));
            }
        }
        if (accepted.isEmpty()) return List.of();
        // 老版本取消可能只删连接；新边接纳前先裁旧所有权，再与本次接纳结果一起落盘。
        if (!state.readFailed) {
            if (!state.ownersChecked) PlayerRouteSubmissions.retainCurrentEdges(state.meta, state.connections);
            state.meta.put("legacy_connections_migrated", "1");
        }
        var acceptedEdges = new java.util.LinkedHashSet<String>();
        for (var connection : accepted) acceptedEdges.add(playerEdge(connection));
        for (var connection : accepted) StoredInputRetries.clear(state, connection);
        // 同一 UUID 可多次提交，每一批只拥有本次实际接纳的边。
        PlayerRouteSubmissions.append(state.meta, route, acceptedEdges, submittedRoute);
        state.connections.addAll(accepted);
        state.ownersChecked = true;
        // 接纳连接与武装施工一起落盘，退出时只撤票，重进才能续建。
        updatePlayerPreload(state, route, true);
        return accepted;
    }

    public static synchronized boolean hasPlayerPreload(ServerLevel level, java.util.UUID route) {
        return hasPlayerPreload(state(level), route);
    }

    static boolean hasPlayerPreload(StateData state, java.util.UUID route) {
        return !state.readFailed && state.meta.containsKey("player_route_preload:" + route);
    }

    public static synchronized void setPlayerPreload(ServerLevel level, java.util.UUID route, boolean pending) {
        if (!RoadLifecycle.allowsWrites()) return;
        var state = state(level);
        if (!state.readFailed && updatePlayerPreload(state, route, pending)) save(level, state);
    }

    static boolean updatePlayerPreload(StateData state, java.util.UUID route, boolean pending) {
        String key = "player_route_preload:" + route;
        return pending ? state.meta.putIfAbsent(key, "1") == null : state.meta.remove(key) != null;
    }

    public static String playerEdge(StructureConnection c) {
        // Minecraft 合法方块坐标可无损打包；端点包含 Y，同一层反向连线共用键。
        long a = c.from().asLong(), b = c.to().asLong();
        return Math.min(a,b) + ":" + Math.max(a,b);
    }

    public static synchronized void mergeStructureConnections(ServerLevel level, List<StructureConnection> connections) {
        if (!RoadLifecycle.allowsWrites() || level == null || connections == null || connections.isEmpty()) return;
        StateData state = state(level);
        ArrayList<StructureConnection> allowed = new ArrayList<>(connections);
        allowed.removeIf(connection -> connection != null
                && isSuppressed(state, connection.from(), connection.to()));
        mergeConnections(state.connections, allowed);
        saveConnections(level, state);
    }

    public static synchronized boolean isConnectionSuppressed(ServerLevel level, BlockPos from, BlockPos to) {
        if (level == null || from == null || to == null) return false;
        return isSuppressed(state(level), from, to);
    }

    /** 清理未能解析且不属于出生点的旧端点记录。 */
    public static synchronized int pruneUnknownNonSpawnEndpoints(ServerLevel level) {
        if (!RoadLifecycle.allowsWrites() || level == null) return 0;
        StateData state = state(level);
        BlockPos spawn = level.getSharedSpawnPos();
        var removed = StoredStructureLocations.pruneUnknown(state.structureLocations, spawn);
        if (removed.isEmpty()) return 0;

        markStructuresChanged(state);
        state.structureSources.keySet().removeIf(key -> removed.contains(key.longValue()));
        removeEdges(state, connection -> removed.contains(posKey(connection.from())) || removed.contains(posKey(connection.to())));
        saveConnections(level, state);
        LOGGER.info("【已清理不属于出生点的未知端点】 " + "RoadWeaver pruned unknown non-spawn endpoints removed={} spawn={}",
                removed.size(), spawn);
        return removed.size();
    }

    /** 已耗尽完整管线的拓扑候选按世界记忆，避免重启后在A与B间无限替换。 */
    public static synchronized void recordFailedFallbackAttempt(ServerLevel level,
                                                                 StructureConnection original,
                                                                 StructureConnection candidate) {
        if (!RoadLifecycle.allowsWrites() || level == null || !validConnection(original)
                || !validConnection(candidate)) return;
        StateData state = state(level);
        if (state.failedFallbackAttempts.add(fallbackAttemptKey(original, candidate))) save(level, state);
    }

    public static synchronized boolean hasFailedFallbackAttempt(ServerLevel level,
                                                                 StructureConnection original,
                                                                 StructureConnection candidate) {
        if (level == null || !validConnection(original) || !validConnection(candidate)) return false;
        StateData state = state(level);
        return state.failedFallbackAttempts.contains(fallbackAttemptKey(original, candidate));
    }

    public static synchronized void suppressConnection(ServerLevel level, BlockPos from, BlockPos to) {
        if (!RoadLifecycle.allowsWrites() || level == null || from == null || to == null) return;
        StateData state = state(level);
        state.suppressedConnections.add(connectionKey(from, to));
        removeEdges(state, connection -> sameEdge2d(connection, from, to));
        saveConnections(level, state);
    }

    /** 删边和撤销手绘归属必须同次发布，否则重开后同端点的自动补路会继承旧控制点。 */
    private static void removeEdges(StateData state, Predicate<StructureConnection> removed) {
        if (state.connections.removeIf(removed)) {
            PlayerRouteSubmissions.retainCurrentEdges(state.meta, state.connections);
            state.ownersChecked = true;
        }
    }

    public static synchronized void allowConnection(ServerLevel level, BlockPos from, BlockPos to) {
        if (!RoadLifecycle.allowsWrites() || level == null || from == null || to == null) return;
        StateData state = state(level);
        if (state.suppressedConnections.remove(connectionKey(from, to))) {
            save(level, state, ConnectionPage.UNCHANGED, true);
        }
    }

    public static synchronized List<StructureConnection> filterSuppressedConnections(
            ServerLevel level, List<StructureConnection> connections) {
        if (level == null || connections == null || connections.isEmpty()) return List.of();
        StateData state = state(level);
        ArrayList<StructureConnection> allowed = new ArrayList<>(connections.size());
        for (StructureConnection connection : connections) {
            if (connection != null && !isSuppressed(state, connection.from(), connection.to())) {
                allowed.add(connection);
            }
        }
        return allowed;
    }

    public static synchronized Set<Long> getPlannedTileKeys(ServerLevel level) {
        return new HashSet<>(state(level).plannedTileKeys);
    }

    public static synchronized void setPlannedTileKeys(ServerLevel level, Set<Long> keys) {
        if (!RoadLifecycle.allowsWrites()) return;
        StateData state = state(level);
        state.plannedTileKeys = keys != null ? new HashSet<>(keys) : new HashSet<>();
        save(level, state);
    }

    public static synchronized Map<Long, Long> getPlannedTileCenters(ServerLevel level) {
        return new HashMap<>(state(level).plannedTileCenters);
    }

    public static synchronized void setPlannedTileCenters(ServerLevel level, Map<Long, Long> centers) {
        if (!RoadLifecycle.allowsWrites()) return;
        StateData state = state(level);
        state.plannedTileCenters = centers != null ? new HashMap<>(centers) : new HashMap<>();
        save(level, state);
    }

    public static synchronized void addStructures(ServerLevel level, List<StructureInfo> infos, int source) {
        if (!RoadLifecycle.allowsWrites() || level == null || infos == null || infos.isEmpty()) return;
        StateData state = state(level);
        if (StoredStructureLocations.merge(state, infos, source)) markStructuresChanged(state);
        save(level, state);
    }

    /** 在同一同步操作中保存结构结果与扫描窗口完成状态。 */
    public static synchronized void addStructuresAndMarkScanWindowDone(ServerLevel level, List<StructureInfo> infos,
                                                                        int source,
                                                                        int minChunkX, int minChunkZ,
                                                                        int maxChunkX, int maxChunkZ) {
        if (!RoadLifecycle.allowsWrites() || level == null) return;
        StateData state = state(level);
        if (StoredStructureLocations.merge(state, infos, source)) markStructuresChanged(state);
        state.scanTiles.put(StructureScanWindowTracker.windowKey(minChunkX, minChunkZ, maxChunkX, maxChunkZ),
                System.currentTimeMillis() / 1000L);
        save(level, state);
    }

    public static synchronized List<StructureInfo> queryRect(ServerLevel level, int minBlockX, int minBlockZ, int maxBlockX, int maxBlockZ, int... sources) {
        if (level == null) return List.of();
        StateData state = state(level);
        List<StructureInfo> flat = state.structureLocations.structureInfos();
        return queryRectFromIndex(buckets(state), flat, state.structureSources, normalizeSources(sources),
                minBlockX, minBlockZ, maxBlockX, maxBlockZ);
    }

    /** 结构位置按256格分桶，小范围查询只访问覆盖的桶。 */
    static final int QUERY_BUCKET_SHIFT = 8;
    static final int QUERY_BUCKET_SIZE = 1 << QUERY_BUCKET_SHIFT;

    static long bucketKey(int blockX, int blockZ) {
        long bx = Math.floorDiv(blockX, QUERY_BUCKET_SIZE);
        long bz = Math.floorDiv(blockZ, QUERY_BUCKET_SIZE);
        return (bx << 32) ^ (bz & 0xffffffffL);
    }

    /** 位置或来源变更后，下次保存切换结构表，并在下一次矩形查询时重建分桶。 */
    private static void markStructuresChanged(StateData state) {
        state.structuresChanged = true;
        state.structureBuckets = null;
    }

    private static Map<Long, List<StructureInfo>> buckets(StateData state) {
        Map<Long, List<StructureInfo>> cached = state.structureBuckets;
        if (cached != null) return cached;
        Map<Long, List<StructureInfo>> built = buildBucketIndex(state.structureLocations.structureInfos());
        state.structureBuckets = built;
        return built;
    }

    /** 建立桶索引（包可见：回归测试直接驱动）。 */
    static Map<Long, List<StructureInfo>> buildBucketIndex(List<StructureInfo> infos) {
        Map<Long, List<StructureInfo>> built = new HashMap<>();
        if (infos == null) return built;
        for (StructureInfo info : infos) {
            if (info == null || info.pos() == null) continue;
            built.computeIfAbsent(bucketKey(info.pos().getX(), info.pos().getZ()), key -> new ArrayList<>())
                    .add(info);
        }
        return built;
    }

    /**
     * 查询矩形内符合来源筛选的结构，覆盖桶数达到结构数时改为扫描平表。
     * 结果按桶内原序收集，不保证不同查询范围之间的全局顺序。
     */
    static List<StructureInfo> queryRectFromIndex(Map<Long, List<StructureInfo>> index,
                                                 List<StructureInfo> flat,
                                                 Map<Long, Integer> sources,
                                                 Set<Integer> filter,
                                                 int minBlockX, int minBlockZ,
                                                 int maxBlockX, int maxBlockZ) {
        int minX = Math.min(minBlockX, maxBlockX);
        int maxX = Math.max(minBlockX, maxBlockX);
        int minZ = Math.min(minBlockZ, maxBlockZ);
        int maxZ = Math.max(minBlockZ, maxBlockZ);
        Map<Long, Integer> sourceMap = sources == null ? Map.of() : sources;
        List<StructureInfo> out = new ArrayList<>();
        if (flat == null) flat = List.of();
        if (index == null || index.isEmpty()) {
            collect(flat, sourceMap, filter, minX, maxX, minZ, maxZ, out);
            return out;
        }

        int bx0 = Math.floorDiv(minX, QUERY_BUCKET_SIZE);
        int bx1 = Math.floorDiv(maxX, QUERY_BUCKET_SIZE);
        int bz0 = Math.floorDiv(minZ, QUERY_BUCKET_SIZE);
        int bz1 = Math.floorDiv(maxZ, QUERY_BUCKET_SIZE);
        long span = (long) (bx1 - bx0 + 1) * (long) (bz1 - bz0 + 1);

        if (span >= flat.size()) {
            collect(flat, sourceMap, filter, minX, maxX, minZ, maxZ, out);
            return out;
        }
        for (int bx = bx0; bx <= bx1; bx++) {
            for (int bz = bz0; bz <= bz1; bz++) {
                collect(index.get(((long) bx << 32) ^ (bz & 0xffffffffL)),
                        sourceMap, filter, minX, maxX, minZ, maxZ, out);
            }
        }
        return out;
    }

    private static void collect(List<StructureInfo> bucket, Map<Long, Integer> sources, Set<Integer> filter,
                                int minX, int maxX, int minZ, int maxZ, List<StructureInfo> out) {
        if (bucket == null) return;
        for (StructureInfo info : bucket) {
            if (info == null || info.pos() == null) continue;
            int x = info.pos().getX();
            int z = info.pos().getZ();
            if (x < minX || x > maxX || z < minZ || z > maxZ) continue;
            int source = sources.getOrDefault(posKey(info.pos()), SOURCE_PREDICTED);
            if (filter.contains(source)) out.add(info);
        }
    }

    public static synchronized StructureSnapshot getStructureSnapshot(ServerLevel level) {
        if (level == null) return new StructureSnapshot(null, Map.of());
        var state = state(level);
        if (state.readFailed) return new StructureSnapshot(null, Map.of());
        return SNAPSHOT_CACHE.getOrLoad(level, () -> new StructureSnapshot(state.structureLocations, state.structureSources));
    }

    public static synchronized int sourceAt(ServerLevel level, BlockPos pos) {
        if (level == null || pos == null) return -1;
        return getStructureSnapshot(level).sourceAt(pos);
    }

    public static synchronized void ensurePolicy(ServerLevel level, String policyHash) {
        if (!RoadLifecycle.allowsWrites()) return;
        StateData state = state(level);
        String hash = policyHash == null ? "" : policyHash;
        String current = state.meta.getOrDefault("policy_hash", "");
        if (!current.equals(hash)) {
            keepOnlyManualStructures(state);
            state.scanTiles.clear();
            state.meta.put("policy_hash", hash);
            save(level, state);
        }
    }

    public static synchronized boolean claimScanTile(ServerLevel level, int tileX, int tileZ) {
        if (!RoadLifecycle.allowsWrites()) return false;
        return claimScanKey(level, chunkKey(tileX, tileZ));
    }

    public static synchronized void markScanTileDone(ServerLevel level, int tileX, int tileZ) {
        if (!RoadLifecycle.allowsWrites()) return;
        markScanKeyDone(level, chunkKey(tileX, tileZ));
    }

    public static synchronized void releaseScanTile(ServerLevel level, int tileX, int tileZ) {
        if (!RoadLifecycle.allowsWrites()) return;
        releaseScanKey(level, chunkKey(tileX, tileZ));
    }

    public static synchronized boolean claimScanWindow(ServerLevel level, int minChunkX, int minChunkZ, int maxChunkX, int maxChunkZ) {
        if (!RoadLifecycle.allowsWrites()) return false;
        return claimScanKey(level, StructureScanWindowTracker.windowKey(minChunkX, minChunkZ, maxChunkX, maxChunkZ));
    }

    public static synchronized void markScanWindowDone(ServerLevel level, int minChunkX, int minChunkZ, int maxChunkX, int maxChunkZ) {
        if (!RoadLifecycle.allowsWrites()) return;
        markScanKeyDone(level, StructureScanWindowTracker.windowKey(minChunkX, minChunkZ, maxChunkX, maxChunkZ));
    }

    public static synchronized void releaseScanWindow(ServerLevel level, int minChunkX, int minChunkZ, int maxChunkX, int maxChunkZ) {
        if (!RoadLifecycle.allowsWrites()) return;
        releaseScanKey(level, StructureScanWindowTracker.windowKey(minChunkX, minChunkZ, maxChunkX, maxChunkZ));
    }

    public static synchronized boolean hasAnyStructure(ServerLevel level) {
        return !state(level).structureLocations.structureInfos().isEmpty();
    }

    public static synchronized boolean hasAnyManualStructure(ServerLevel level) {
        StateData state = state(level);
        for (StructureInfo info : state.structureLocations.structureInfos()) {
            if (info != null && info.pos() != null && state.structureSources.getOrDefault(posKey(info.pos()), SOURCE_PREDICTED) == SOURCE_MANUAL) {
                return true;
            }
        }
        for (BlockPos pos : state.structureLocations.structureLocations()) {
            if (pos != null && state.structureSources.getOrDefault(posKey(pos), SOURCE_PREDICTED) == SOURCE_MANUAL) {
                return true;
            }
        }
        return false;
    }

    public static synchronized Set<Long> manualStructureKeys(ServerLevel level) {
        StateData state = state(level);
        HashSet<Long> out = new HashSet<>();
        for (StructureInfo info : state.structureLocations.structureInfos()) {
            if (info != null && info.pos() != null && state.structureSources.getOrDefault(posKey(info.pos()), SOURCE_PREDICTED) == SOURCE_MANUAL) {
                out.add(posKey(info.pos()));
            }
        }
        for (BlockPos pos : state.structureLocations.structureLocations()) {
            if (pos != null && state.structureSources.getOrDefault(posKey(pos), SOURCE_PREDICTED) == SOURCE_MANUAL) {
                out.add(posKey(pos));
            }
        }
        return out;
    }

    private static boolean samePos(BlockPos pos, int x, int z) {
        return pos != null && pos.getX() == x && pos.getZ() == z;
    }

    private static long posKey(BlockPos pos) {
        return (((long) pos.getX()) << 32) ^ (pos.getZ() & 0xffffffffL);
    }

    private static int normalizeSource(int source) {
        return source == SOURCE_MANUAL ? SOURCE_MANUAL : SOURCE_PREDICTED;
    }

    private static boolean claimScanKey(ServerLevel level, long key) {
        StateData state = state(level);
        if (!StructureScanWindowTracker.claim(state.scanTiles, key, System.currentTimeMillis() / 1000L)) return false;
        save(level, state);
        return true;
    }

    private static void markScanKeyDone(ServerLevel level, long key) {
        StateData state = state(level);
        state.scanTiles.put(key, System.currentTimeMillis() / 1000L);
        save(level, state);
    }

    private static void releaseScanKey(ServerLevel level, long key) {
        StateData state = state(level);
        state.scanTiles.remove(key);
        save(level, state);
    }

    private static Set<Integer> normalizeSources(int[] sources) {
        if (sources == null || sources.length == 0) {
            return Set.of(SOURCE_PREDICTED, SOURCE_MANUAL);
        }
        Set<Integer> out = new HashSet<>();
        for (int source : sources) out.add(normalizeSource(source));
        return out;
    }

    private static long chunkKey(int x, int z) {
        return (((long) x) << 32) ^ (z & 0xffffffffL);
    }

    // 存档之间隔离，短暂读失败的空表不能成为可写缓存。
    private static final Map<ServerLevel, StateData> STATE_CACHE = new HashMap<>();
    private static final Map<ServerLevel, Long> RETRY_AT = new HashMap<>();

    private static StateData state(ServerLevel level) {
        var cached = STATE_CACHE.get(level);
        if (cached != null) return cached;
        long now = System.nanoTime();
        Long retry = RETRY_AT.get(level);
        if (retry != null && now - retry < 0) return StructureFileCodec.failedRead();
        var loaded = readFileState(statePath(level), retry != null);
        if (loaded.readFailed) {
            RETRY_AT.put(level, now + java.util.concurrent.TimeUnit.SECONDS.toNanos(5));
        } else {
            if (RETRY_AT.remove(level) != null) LOGGER.info("已重读结构状态，恢复此存档写入: {}", statePath(level));
            STATE_CACHE.put(level, loaded);
        }
        return loaded;
    }

    static StateData readFileState(Path path, boolean retrying) {
        return StructureFileCodec.read(path, retrying, StructureFileStorage::normalize);
    }

    private static StateData normalize(StateData state) {
        if (state.structureLocations == null) {
            state.structureLocations = new StructureLocationData(new ArrayList<>(), new ArrayList<>());
        } else {
            state.structureLocations = normalizeStructureLocations(state.structureLocations);
        }
        var loaded = state.connections;
        state.connections = normalizeConnections(loaded);
        if (state.plannedTileKeys == null) state.plannedTileKeys = new HashSet<>();
        if (state.plannedTileCenters == null) state.plannedTileCenters = new HashMap<>();
        if (state.structureSources == null) state.structureSources = new HashMap<>();
        if (state.meta == null) state.meta = new HashMap<>();
        if (state.scanTiles == null) state.scanTiles = new HashMap<>();
        if (state.suppressedConnections == null) state.suppressedConnections = new HashSet<>();
        if (state.failedFallbackAttempts == null) state.failedFallbackAttempts = new HashSet<>();
        state.connections.removeIf(connection -> isSuppressed(state, connection.from(), connection.to()));
        StoredInputRetries.normalize(state);
        // 旧档取消可能只删连接。先按已提交的边裁剪内存归属，避免新自动线接回旧控制点。
        PlayerRouteSubmissions.retainCurrentEdges(state.meta, state.connections);
        state.ownersChecked = true;
        // 旧页可能含重复、禁用或缺状态的边，修正后首次提交必须重对页边界。
        state.pagesNeedRefresh = state.connectionPages != null && !state.connections.equals(loaded);
        if (state.structureSources.isEmpty()) {
            state.structureSources = rebuildSources(state.structureLocations, Map.of(), SOURCE_PREDICTED);
        }
        return state;
    }

    private static StructureLocationData normalizeStructureLocations(StructureLocationData data) {
        StructureLocationData normalized = new StructureLocationData(data.structureLocations(), data.structureInfos());
        // 以位置键集合一次去重，避免逐项嵌套扫描已存结构。

        Set<Long> infoKeys = new HashSet<>();
        for (StructureInfo info : normalized.structureInfos()) {
            if (info != null && info.pos() != null) infoKeys.add(posKey(info.pos()));
        }
        for (BlockPos pos : normalized.structureLocations()) {
            if (pos == null) continue;
            long key = posKey(pos);
            if (infoKeys.add(key)) {
                normalized.structureInfos().add(new StructureInfo(pos, "unknown"));
            }
        }
        return normalized;
    }

    private static Map<Long, Integer> rebuildSources(StructureLocationData data, Map<Long, Integer> previous, int defaultSource) {
        HashMap<Long, Integer> out = new HashMap<>();
        if (data != null) {
            for (StructureInfo info : data.structureInfos()) {
                if (info == null || info.pos() == null) continue;
                long key = posKey(info.pos());
                out.put(key, previous.getOrDefault(key, normalizeSource(defaultSource)));
            }
            for (BlockPos pos : data.structureLocations()) {
                if (pos == null) continue;
                long key = posKey(pos);
                out.putIfAbsent(key, previous.getOrDefault(key, normalizeSource(defaultSource)));
            }
        }
        return out;
    }

    private static void keepOnlyManualStructures(StateData state) {
        StoredStructureLocations.retainManual(state);
        markStructuresChanged(state);
    }

    private static boolean isSuppressed(StateData state, BlockPos from, BlockPos to) {
        return !state.suppressedConnections.isEmpty() && state.suppressedConnections.contains(connectionKey(from, to));
    }

    private static boolean sameEdge2d(StructureConnection connection, BlockPos from, BlockPos to) {
        if (!validConnection(connection) || from == null || to == null) return false;
        return (samePos(connection.from(), from.getX(), from.getZ())
                && samePos(connection.to(), to.getX(), to.getZ()))
                || (samePos(connection.from(), to.getX(), to.getZ())
                && samePos(connection.to(), from.getX(), from.getZ()));
    }

    private static String connectionKey(BlockPos from, BlockPos to) {
        String first = from.getX() + "," + from.getZ();
        String second = to.getX() + "," + to.getZ();
        return first.compareTo(second) <= 0 ? first + "|" + second : second + "|" + first;
    }

    private static String fallbackAttemptKey(StructureConnection original, StructureConnection candidate) {
        return connectionKey(original.from(), original.to()) + "=>"
                + connectionKey(candidate.from(), candidate.to());
    }

    private static void save(ServerLevel level, StateData state) {
        save(level, state, ConnectionPage.UNCHANGED, false);
    }

    private static void saveConnections(ServerLevel level, StateData state) {
        StoredInputRetries.retainCurrentEdges(state);
        state.connectionIndex = null;
        state.connectionSnapshot = null;
        save(level, state, ConnectionPage.COMPARE_ALL, true);
    }

    private static void save(ServerLevel level, StateData state, int change, boolean topologyChanged) {
        if (!RoadLifecycle.allowsWrites()) {
            // 停写可能发生在修改内存表之后。撤销未落盘的缓存，后续读取仍以主文件为准。
            STATE_CACHE.remove(level);
            SNAPSHOT_CACHE.bump(level);
            return;
        }
        boolean structuresChanged = state.structuresChanged;
        try {
            StructureFileCodec.write(statePath(level), state, change);
            if (structuresChanged || topologyChanged || change != ConnectionPage.UNCHANGED) {
                SNAPSHOT_CACHE.bump(level, structuresChanged);
            }
        } catch (IOException | RuntimeException e) {
            // 修改的是缓存中的可变对象，落盘失败后必须丢弃它，下次以磁盘为准。
            STATE_CACHE.remove(level);
            SNAPSHOT_CACHE.bump(level);
            throw new IllegalStateException("failed to save structure state", e);
        }
    }

    static void writeFileState(Path path, StateData state) throws IOException {
        StructureFileCodec.write(path, state, ConnectionPage.COMPARE_ALL);
    }

    /**
     * 生命周期切换时清除世界状态、读取重试期限及只读快照版本。
     */
    public static synchronized void resetSnapshotCache() {
        SNAPSHOT_CACHE.reset();
        STATE_CACHE.clear();
        RETRY_AT.clear();
    }

    /** 维度卸载后丢弃对应世界的状态和读取退避，不影响其他世界。 */
    public static synchronized void clearForLevel(ServerLevel level) {
        STATE_CACHE.remove(level);
        RETRY_AT.remove(level);
        // 只有主世界卸载/停服才失效快照；下界末地卸载不能连带清空主世界缓存。
        if (level != null && net.minecraft.world.level.Level.OVERWORLD.equals(level.dimension())) {
            SNAPSHOT_CACHE.reset();
        }
    }

    private static Path statePath(ServerLevel level) {
        return FileStoragePathResolver.categoryRoot(level, CATEGORY).resolve(STATE_FILE);
    }
}
