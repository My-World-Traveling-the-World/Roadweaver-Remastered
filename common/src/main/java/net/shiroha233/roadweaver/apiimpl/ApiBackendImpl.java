/* 文件职责：将外部道路接口接入结构预留、生成调度和地图发布。 */
package net.shiroha233.roadweaver.apiimpl;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.shiroha233.roadweaver.api.RoadWeaverApi;
import net.shiroha233.roadweaver.api.RoadWeaverBackend;
import net.shiroha233.roadweaver.api.incoming.CorridorPlanning;
import net.shiroha233.roadweaver.api.incoming.PlanningLifecycleListener;
import net.shiroha233.roadweaver.api.incoming.ReadinessState;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.core.model.StructureLocationData;
import net.shiroha233.roadweaver.generation.ConnectionDeletionService;
import net.shiroha233.roadweaver.generation.InitialGenerationEvents;
import net.shiroha233.roadweaver.generation.LoadedChunkRoadBackfill;
import net.shiroha233.roadweaver.generation.RoadGenerationService;
import net.shiroha233.roadweaver.map.MapPatchService;
import net.shiroha233.roadweaver.pathlogic.construction.HugeTreeReservation;
import net.shiroha233.roadweaver.pathlogic.postprocess.RoadSnapService;
import net.shiroha233.roadweaver.persistence.WorldDataProvider;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.planning.AsyncPlanningOps;
import net.shiroha233.roadweaver.planning.CorridorPlanner;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import net.shiroha233.roadweaver.planning.RoadPlanningReadinessIndex;

/** 平台初始化时安装的道路后端。端点登记与连接状态发布统一在服务端线程执行。 */
public final class ApiBackendImpl implements RoadWeaverBackend, CorridorPlanning {

    /** 单例。由 mod 初始化注入到 {@link RoadWeaverApi#installBackend}。 */
    public static final ApiBackendImpl INSTANCE = new ApiBackendImpl();

    @Override
    public CompletableFuture<Void> prewarmCorridor(ServerLevel level, long[] chunks, BooleanSupplier current) {
        return CorridorPlanner.prewarm(level, chunks, current);
    }

    @Override
    public CompletableFuture<Void> connectCorridorVillages(ServerLevel level, long[] chunks, boolean wall,
                                                           BooleanSupplier current) {
        return CorridorPlanner.connect(level, chunks, wall, current);
    }

    private static final Set<String> CAPABILITIES = Set.of(
            RoadWeaverApi.CAP_STRUCTURE_RESERVATION,
            RoadWeaverApi.CAP_PLANNING_LIFECYCLE,
            RoadWeaverApi.CAP_PLANNING_READINESS,
            RoadWeaverApi.CAP_LOAD_SIGNALS);

    private ApiBackendImpl() {
    }

    @Override
    public boolean isAvailable() {
        return true;
    }

    @Override
    public Set<String> capabilities() {
        return CAPABILITIES;
    }

    // ── 结构预留 ─────────────────────────────────────────────────────────

    @Override
    public boolean reserveStructure(ServerLevel level, String structureId, BlockPos center,
                                    int[] rotationMirrored, int fallenDirection) {
        if (level == null || center == null) {
            return false;
        }
        // 只有实际发布非空占地才算登记成功。
        return HugeTreeReservation.reserveResult(level, structureId, center, rotationMirrored, fallenDirection).reserved();
    }

    @Override
    public boolean isReserved(ServerLevel level, BlockPos pos) {
        return level != null && pos != null && HugeTreeReservation.isReserved(level, pos);
    }

    @Override
    public void releaseChunk(ServerLevel level, ChunkPos chunk) {
        if (level != null && chunk != null) {
            HugeTreeReservation.releaseChunk(level, chunk);
        }
    }

    @Override
    public void clearReservationsForLevel(ServerLevel level) {
        if (level != null) {
            HugeTreeReservation.clearForLevel(level);
        }
    }

    @Override
    public void clearAllReservations() {
        HugeTreeReservation.clearAll();
    }

    // ── 规划生命周期 ─────────────────────────────────────────────────────

    @Override
    public void addLifecycleListener(PlanningLifecycleListener listener) {
        InitialGenerationEvents.addListener(listener);
    }

    @Override
    public void removeLifecycleListener(PlanningLifecycleListener listener) {
        InitialGenerationEvents.removeListener(listener);
    }

    /** 保留原有三个通知入口，与开局生成共用同一组监听器。 */
    public static void fireRiversPrewarmed() {
        InitialGenerationEvents.fireRiversPrewarmed();
    }

    /** 触发「初始生成开始」。 */
    public static void fireInitialGenerationStart() {
        InitialGenerationEvents.fireInitialGenerationStart();
    }

    /** 触发「初始生成结束」。 */
    public static void fireInitialGenerationEnd(int requested, int built, int failed, long elapsedMillis) {
        InitialGenerationEvents.fireInitialGenerationEnd(requested, built, failed, elapsedMillis);
    }

    // ── 规划就绪 ─────────────────────────────────────────────────────────

    @Override
    public ReadinessState requestRegion(ServerLevel level, int regionX, int regionZ) {
        return mapState(RoadPlanningReadinessIndex.requestRegion(level, regionX, regionZ));
    }

    @Override
    public ReadinessState regionState(ServerLevel level, int regionX, int regionZ) {
        return mapState(RoadPlanningReadinessIndex.regionState(level, regionX, regionZ));
    }

    @Override
    public String progressSummary(ServerLevel level) {
        return RoadPlanningReadinessIndex.progressSummary(level);
    }

    @Override
    public void setChunkyPreflightActive(boolean active) {
        RoadPlanningReadinessIndex.setChunkyPreflightActive(active);
    }

    @Override
    public void setChunkyExclusiveActive(boolean active) {
        RoadPlanningReadinessIndex.setChunkyExclusiveActive(active);
    }

    @Override
    public void markRegionDispatched(ServerLevel level, int regionX, int regionZ) {
        RoadPlanningReadinessIndex.markRegionDispatched(level, regionX, regionZ);
    }

    /**
     * 内部 {@code State} 字符串 → {@link ReadinessState}。
     *
     * <p><b>FAILED 映射成 UNKNOWN 而不是 BLOCKED</b>：BLOCKED 会让协调器无限等待，
     * 而 UNKNOWN 的语义是「按不阻塞处理」。一条路规划失败不应该把整个区域的
     * 区块预生成永久卡住。</p>
     */
    private static ReadinessState mapState(String state) {
        if (state == null || state.isEmpty()) {
            return ReadinessState.UNKNOWN;
        }
        return switch (state) {
            case "READY" -> ReadinessState.READY;
            case "QUEUED", "UNPLANNED" -> ReadinessState.NOT_STARTED;
            case "PLANNING" -> ReadinessState.IN_PROGRESS;
            default -> ReadinessState.UNKNOWN;
        };
    }

    // ── 路网操作 ───────────────────────────────────────────────────────

    @Override
    public void registerStructureEndpoint(ServerLevel level, BlockPos pos, String structureId,
                                          boolean autoConnect) {
        if (level == null || pos == null || !Level.OVERWORLD.equals(level.dimension())) {
            return;
        }
        var server = level.getServer();
        if (server != null && !server.isSameThread()) {
            server.executeBlocking(() -> registerStructureEndpoint(level, pos, structureId, autoConnect));
            return;
        }
        WorldDataProvider provider = WorldDataProvider.getInstance();
        StructureLocationData existing = provider.getStructureLocations(level);
        List<BlockPos> locations = existing != null ? new ArrayList<>(existing.structureLocations())
                : new ArrayList<>();
        List<StructureInfo> infos = existing != null ? new ArrayList<>(existing.structureInfos())
                : new ArrayList<>();

        if (structureId != null && !structureId.isEmpty()) {
            StructureInfo info = new StructureInfo(pos, structureId);
            if (!infos.contains(info)) infos.add(info);
        }
        if (!locations.contains(pos)) locations.add(pos);

        StructureLocationData updated = new StructureLocationData(locations, infos);
        provider.setStructureLocations(level, updated);

        String id = (structureId != null && !structureId.isEmpty()) ? structureId : "unknown";
        StructureFileStorage.addStructures(
                level,
                List.of(new StructureInfo(pos.atY(0), id)),
                StructureFileStorage.SOURCE_MANUAL
        );
        if (autoConnect) {
            locations.stream()
                    .filter(other -> other.getX() != pos.getX() || other.getZ() != pos.getZ())
                    .filter(other -> other.distSqr(pos.atY(other.getY())) <=
                            Math.pow(ConfigService.get().planning().planMaxEdgeLenBlocks(), 2))
                    .filter(other -> !StructureFileStorage.isConnectionSuppressed(level, pos, other))
                    .min(java.util.Comparator.comparingDouble(other -> {
                        double dx = (double) other.getX() - pos.getX();
                        double dz = (double) other.getZ() - pos.getZ();
                        return dx * dx + dz * dz;
                    }))
                    .ifPresent(nearest -> ensureConnection(level, pos, nearest, false));
        }
    }

    @Override
    public void ensureConnection(ServerLevel level, BlockPos from, BlockPos to, boolean generateImmediately) {
        if (level == null || from == null || to == null || !Level.OVERWORLD.equals(level.dimension())) {
            return;
        }
        if (from.equals(to)) {
            return;
        }

        var server = level.getServer();
        if (server != null && !server.isSameThread()) {
            server.executeBlocking(() -> ensureConnection(level, from, to, generateImmediately));
            return;
        }
        var planned = new StructureConnection(from.immutable(), to.immutable());
        ConnectionDeletionService.allow(level, planned.from(), planned.to());
        var provider = WorldDataProvider.getInstance();
        registerConnectionEndpoints(level, provider, planned);
        if (!ensurePlanned(level, provider, planned)) return;
        if (generateImmediately && RoadGenerationService.runtimeGenerationEnabled(level)) {
            generateConnection(level, provider, planned);
        }
    }

    /** 位置表保留调用者的高度，结构索引按水平坐标登记手动来源。 */
    private static void registerConnectionEndpoints(ServerLevel level, WorldDataProvider provider,
                                                    StructureConnection planned) {
        var from = planned.from();
        var to = planned.to();
        StructureLocationData existing = provider.getStructureLocations(level);
        List<BlockPos> locations = existing != null ? new ArrayList<>(existing.structureLocations())
                : new ArrayList<>();
        int originalSize = locations.size();
        if (!locations.contains(from)) locations.add(from);
        if (!locations.contains(to)) locations.add(to);
        if (locations.size() != originalSize) {
            provider.setStructureLocations(level, new StructureLocationData(locations,
                    existing == null ? List.of() : existing.structureInfos()));
        }
        StructureFileStorage.addStructures(level, List.of(
                new StructureInfo(from.atY(0), "unknown"), new StructureInfo(to.atY(0), "unknown")),
                StructureFileStorage.SOURCE_MANUAL);
    }

    private static List<StructureConnection> copyConnections(ServerLevel level, WorldDataProvider provider) {
        var current = provider.getStructureConnections(level);
        return current == null ? new ArrayList<>() : new ArrayList<>(current);
    }

    /** 既有成功结果和正在生成的任务都能满足请求，其他状态允许显式重试。 */
    private static boolean ensurePlanned(ServerLevel level, WorldDataProvider provider, StructureConnection planned) {
        var connections = copyConnections(level, provider);
        for (var current : connections) {
            if (PlanningUtils.sameEdge(current, planned)) {
                if (accepted(current) || current.status() == ConnectionStatus.GENERATING) return false;
                // 失败或过滤后的旧边显式重试时必须恢复为待建，不能留在 FAILED/FILTERED。
                if (current.status() != ConnectionStatus.PLANNED) {
                    var retried = new StructureConnection(current.from(), current.to(), ConnectionStatus.PLANNED);
                    connections.set(connections.indexOf(current), retried);
                    provider.setStructureConnections(level, connections);
                    MapPatchService.publishConnection(level, retried);
                }
                return true;
            }
        }
        connections.add(planned);
        provider.setStructureConnections(level, connections);
        MapPatchService.publishConnection(level, planned);
        return true;
    }

    private static void generateConnection(ServerLevel level, WorldDataProvider provider, StructureConnection planned) {
        var active = new StructureConnection(planned.from(), planned.to(), ConnectionStatus.GENERATING);
        var connections = copyConnections(level, provider);
        int index = 0;
        while (index < connections.size() && !PlanningUtils.sameEdge(connections.get(index), planned)) index++;
        if (index == connections.size()) connections.add(active);
        else connections.set(index, active);
        provider.setStructureConnections(level, connections);
        try {
            var result = RoadGenerationService.generateTaskBlocking(level, active);
            publishResult(level, provider, active, result);
        } finally {
            var latest = copyConnections(level, provider);
            var failed = new StructureConnection(active.from(), active.to(), ConnectionStatus.FAILED);
            if (replaceRequest(latest, active, failed, false)) {
                provider.setStructureConnections(level, latest);
                MapPatchService.publishConnection(level, failed);
            }
        }
    }

    private static void publishResult(ServerLevel level, WorldDataProvider provider, StructureConnection active,
                                      RoadGenerationService.GenerationResult result) {
        var effective = result.effectiveConnection() == null ? active : result.effectiveConnection();
        var finished = new StructureConnection(effective.from(), effective.to(), result.finalStatus());
        var latest = copyConnections(level, provider);
        if (!replaceRequest(latest, active, finished, ConnectionDeletionService.shouldAbort(level, active))) {
            if (result.road() != null && !acceptedElsewhere(latest, finished)) {
                RoadShardStorage.deleteRoad(level, result.road());
            } else {
                RoadShardStorage.acceptJunction(level, result.road());
            }
            return;
        }
        if (result.missingInput() && !result.success()) {
            if (StructureFileStorage.updateStructureConnectionResult(
                    level, active, finished, true, ConnectionStatus.GENERATING) == null) return;
        } else {
            provider.setStructureConnections(level, latest);
        }
        RoadShardStorage.acceptJunction(level, result.road());
        if (PlanningUtils.sameEdge(active, finished)) MapPatchService.publishConnection(level, finished);
        else MapPatchService.publishConnectionReplacement(level, active, finished);
        if (!accepted(finished)) return;
        if (result.road() != null) net.shiroha233.roadweaver.generation.PublishedRoadsideContent.prepare(level, result.road());
        RoadSnapService.snapAroundConnection(level, finished.from(), finished.to());
        MapPatchService.publishRoadForConnectionAsync(level, finished);
        if (result.road() != null) LoadedChunkRoadBackfill.placeLoadedRoad(level, result.road());
    }

    /** 同一条边可以取消后重试，发布和异常回滚都只能替换本次登记的实例。 */
    static boolean replaceRequest(List<StructureConnection> latest, StructureConnection active,
                                  StructureConnection replacement, boolean cancelled) {
        if (cancelled) return false;
        for (int i = 0; i < latest.size(); i++) {
            if (latest.get(i) == active) {
                latest.set(i, replacement);
                return true;
            }
        }
        return false;
    }

    static boolean acceptedElsewhere(List<StructureConnection> latest, StructureConnection effective) {
        return latest.stream().anyMatch(current -> PlanningUtils.sameEdge(current, effective) && accepted(current));
    }

    private static boolean accepted(StructureConnection connection) {
        return connection.status() == ConnectionStatus.COMPLETED || connection.status() == ConnectionStatus.PROTECTED_GAP;
    }

    @Override
    public void planRegion(ServerLevel level, int minBlockX, int minBlockZ, int maxBlockX, int maxBlockZ) {
        if (level == null || !Level.OVERWORLD.equals(level.dimension())) {
            return;
        }
        AsyncPlanningOps.planRectAsync(level, minBlockX, minBlockZ, maxBlockX, maxBlockZ);
    }

    /** 供诊断：外部注册了几个生命周期监听器。 */
    public static int listenerCount() {
        return InitialGenerationEvents.listenerCount();
    }

    /** 已注册监听器快照，供测试断言。 */
    public static List<PlanningLifecycleListener> listenersSnapshot() {
        return InitialGenerationEvents.listenersSnapshot();
    }

    /** 供测试重置。 */
    public static void clearListenersForTest() {
        InitialGenerationEvents.clearListenersForTest();
    }
}
