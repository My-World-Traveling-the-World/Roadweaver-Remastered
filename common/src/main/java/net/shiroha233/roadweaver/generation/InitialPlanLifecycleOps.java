/* 文件职责：初始规划的收尾与生命周期 —— 连接状态归一、收尾、日志汇总、中止。 */
package net.shiroha233.roadweaver.generation;
import net.shiroha233.roadweaver.pathlogic.structures.PreparedStartResolver;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.generation.InitialGenManager.ConnectionChange;
import net.shiroha233.roadweaver.generation.InitialGenManager.GenResult;
import net.shiroha233.roadweaver.generation.InitialGenManager.PersistedBatch;
import net.shiroha233.roadweaver.generation.progress.InitialGenerationProgressTracker;
import net.shiroha233.roadweaver.generation.progress.InitialGenerationStage;
import net.shiroha233.roadweaver.map.MapPatchService;
import net.shiroha233.roadweaver.persistence.RoadPositionQuery;
import net.shiroha233.roadweaver.persistence.WorldDataProvider;
import net.shiroha233.roadweaver.persistence.files.InitialGenerationCheckpointStore;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import net.shiroha233.roadweaver.planning.RoadPlanningReadinessIndex;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;

/** 收尾开局结果、连接状态与就绪检查点。 */
public final class InitialPlanLifecycleOps {
    public static void batchUpdateConnectionStatus(WorldDataProvider provider,
                                                    ServerLevel level,
                                                    Map<PlannedPathKey, GenResult> results,
                                                    PersistedBatch persisted,
                                                    List<StructureConnection> supplementalConnections,
                                                    Map<PlannedPathKey, InitialNetworkAttachment.Candidate> attachments) {
        if ((results == null || results.isEmpty())
                && (supplementalConnections == null || supplementalConnections.isEmpty())) return;

        List<StructureConnection> current = provider.getStructureConnections(level);
        if (current == null) return;

        List<StructureConnection> updated = new ArrayList<>(current);
        List<ConnectionChange> changedConnections = new ArrayList<>();
        boolean changed = false;
        if (supplementalConnections != null) {
            for (StructureConnection supplemental : supplementalConnections) {
                if (supplemental == null) continue;
                PlannedPathKey key = PlannedPathKey.of(supplemental);
                boolean alreadyPresent = updated.stream().anyMatch(existing ->
                        existing != null && PlannedPathKey.of(existing).equals(key));
                if (!alreadyPresent && persisted.edges().contains(key)) {
                    StructureConnection completed = new StructureConnection(
                            supplemental.from(), supplemental.to(), terminalStatus(true, key, persisted));
                    updated.add(completed);
                    changedConnections.add(new ConnectionChange(null, completed));
                    changed = true;
                    InitialGenManager.LOGGER.info("【已加入保留的候补路网边】 " + "RoadWeaver added retained candidate network edge {} -> {}",
                            completed.from(), completed.to());
                }
            }
        }
        for (int i = 0; i < updated.size(); i++) {
            StructureConnection original = updated.get(i);
            PlannedPathKey k = PlannedPathKey.of(original);
            GenResult result = results == null ? null : results.get(k);
            if (result == null) continue;
            StructureConnection effective = result.effectiveConnection() != null ? result.effectiveConnection() : original;
            PlannedPathKey effectiveKey = InitialNetworkAttachment.flatKey(effective);
            var attachment = attachments.get(k);
            if (attachment != null && persisted.edges().contains(InitialNetworkAttachment.flatKey(attachment.branch()))) {
                effective = attachment.branch();
                effectiveKey = InitialNetworkAttachment.flatKey(effective);
            }
            if (attachments.containsKey(k) && !persisted.edges().contains(effectiveKey)
                    && persisted.edges().contains(InitialNetworkAttachment.flatKey(original))) {
                // 借道终验失败时，已通过终验并落盘的直达线应继续作为实际连接。
                effective = original;
                effectiveKey = InitialNetworkAttachment.flatKey(original);
                InitialGenManager.LOGGER.info("【借道未通过终验，已交付直达路线】 [ROAD-ATTACH-DIRECT] from={} to={}",
                        original.from(), original.to());
            }
            ConnectionStatus newStatus = terminalStatus(
                    result.result() == RoadGenerationService.InitialTaskResult.COMPLETED
                            || attachment != null && persisted.edges().contains(effectiveKey), effectiveKey, persisted);
            boolean completed = newStatus != ConnectionStatus.FAILED;
            StructureConnection changedConnection = new StructureConnection(
                    completed ? effective.from() : original.from(),
                    completed ? effective.to() : original.to(),
                    newStatus);
            updated.set(i, changedConnection);
            changedConnections.add(new ConnectionChange(original, changedConnection));
            changed = true;
            // 0.8.355：每条连接的最终状态单独一行，便于玩家/我们按端点定位到具体哪条路失败。
            if (newStatus == ConnectionStatus.FAILED) {
                if (result.road() == null) {
                    InitialGenManager.LOGGER.warn("【初始连接失败，精度层级和局部修复均未得到可用路线】 " + "RoadWeaver initial connection FAILED (no usable route): {} -> {} "
                                    + "[all precision tiers, local repair and fallbacks were exhausted] profileConflict={}",
                            original.from(), original.to(),
                            result.profileConflict() == null ? "-" : result.profileConflict());
                } else {
                    InitialGenManager.LOGGER.warn("【已算出路线但未持久化，连接标记失败】 " + "RoadWeaver initial connection FAILED (route computed but not persisted, "
                                    + "likely failed a final validator): {} -> {}",
                            original.from(), original.to());
                }
            } else {
                InitialGenManager.LOGGER.info("【初始道路连接处理结果】 " + "RoadWeaver initial connection {} : {} -> {} (stations={})",
                        newStatus, changedConnection.from(), changedConnection.to(),
                        result.road() == null ? -1 : InitialGenManager.roadStationCount(result.road()));
            }
        }
        if (changed) {
            provider.setStructureConnections(level, updated);
            for (ConnectionChange change : changedConnections) {
                if (change.original() == null) {
                    MapPatchService.publishConnection(level, change.updated());
                } else if (!PlanningUtils.sameEdge(change.original(), change.updated())) {
                    MapPatchService.publishConnectionReplacement(level, change.original(), change.updated());
                } else {
                    MapPatchService.publishConnection(level, change.updated());
                }
                if (change.updated().status() == ConnectionStatus.COMPLETED
                        || change.updated().status() == ConnectionStatus.PROTECTED_GAP) {
                    MapPatchService.publishRoadForConnectionAsync(level, change.updated());
                }
            }
        }
    }

    /** 计算成功只是一票；后处理拒绝、或终态新增保护缺口，必须反映在最终路网状态。 */
    static ConnectionStatus terminalStatus(boolean calculated, PlannedPathKey key, PersistedBatch persisted) {
        if (!calculated || !persisted.edges().contains(key)) return ConnectionStatus.FAILED;
        return persisted.protectedEdges().contains(key) ? ConnectionStatus.PROTECTED_GAP : ConnectionStatus.COMPLETED;
    }

    public static void ensureInitialConnectionsTerminal(WorldDataProvider provider, ServerLevel level) {
        List<StructureConnection> current = provider.getStructureConnections(level);
        if (current == null) return;
        List<StructureConnection> pending = new ArrayList<>();
        for (StructureConnection connection : current) {
            if (connection == null) continue;
            if (connection.status() == ConnectionStatus.PLANNED
                    || connection.status() == ConnectionStatus.GENERATING) {
                pending.add(connection);
            }
        }
        if (pending.isEmpty()) return;
        // 生成波次结束后，将没有待办的中间状态结案为失败，使正常收尾和检查点仍可完成。

        String endpoints = pending.stream()
                .limit(8)
                .map(connection -> connection.from() + "->" + connection.to())
                .reduce((a, b) -> a + ", " + b)
                .orElse("unknown");
        InitialGenManager.LOGGER.error("【进世界前仍未结案的连接被明确标记失败】 " + "RoadWeaver forcing initial connections to terminal FAILED state before world entry: "
                + pending.size() + " endpoints=" + endpoints);
        List<StructureConnection> updated = new ArrayList<>(current);
        for (int i = 0; i < updated.size(); i++) {
            StructureConnection connection = updated.get(i);
            if (connection == null) continue;
            if (connection.status() == ConnectionStatus.PLANNED
                    || connection.status() == ConnectionStatus.GENERATING) {
                StructureConnection terminal = new StructureConnection(
                        connection.from(), connection.to(), ConnectionStatus.FAILED);
                updated.set(i, terminal);
                MapPatchService.publishConnection(level, terminal);
            }
        }
        provider.setStructureConnections(level, updated);
    }

    public static PlannedPathKey ownerKey(RoadData road) {
        return PlannedPathKey.of(
                net.shiroha233.roadweaver.planning.PlanningUtils.posFrom2dKey(road.ownerA2dKey()),
                net.shiroha233.roadweaver.planning.PlanningUtils.posFrom2dKey(road.ownerB2dKey()));
    }

    public static void flushAndFinish(ServerLevel level, List<StructureConnection> publishedJunctions) {
        long epoch = ThreadPoolManager.currentEpoch();
        ThreadPoolManager.requireCurrentEpoch(epoch);
        InitialGenerationProgressTracker.enterStage(InitialGenerationStage.POST_PROCESSING, "finalizing_network");
        long startedAt = System.nanoTime();
        RoadShardStorage.flushAll(level);
        long flushMs = InitialRoutePersistOps.elapsedMs(startedAt);
        RoadPositionQuery.clearCache(level);
        RoadPlanningReadinessIndex.markInitialCoverageReady(level);
        PreparedStartResolver.compactPreparedStartCacheAfterInitialGeneration();
        ThreadPoolManager.requireCurrentEpoch(epoch);
        InitialGenerationCheckpointStore.markCompleted(level);
        InitialGenManager.LOGGER.info("【初始生成收尾持久化耗时】 " + "RoadWeaver initial finalizing timing: flushAllMs={} totalMs={}",
                flushMs, InitialRoutePersistOps.elapsedMs(startedAt));
        // 0.8.355：收尾汇总 —— 明确写出「本轮一共做了什么、哪些是复用的」，
        // 这是玩家判断「这次有没有白跑」的唯一依据。
        logCompletionSummary(level, publishedJunctions);
        InitialGenManager.active = false;
        InitialGenerationProgressTracker.updateConnections(InitialGenManager.total.get(), InitialGenManager.generating.get(), InitialGenManager.done.get(), InitialGenManager.failed.get());
        InitialGenerationProgressTracker.finish();
    }

    private static void logCompletionSummary(ServerLevel level, List<StructureConnection> publishedJunctions) {
        try {
            List<StructureConnection> all = WorldDataProvider.getInstance().getStructureConnections(level);
            int completed = InitialGenManager.countByStatus(all, ConnectionStatus.COMPLETED);
            int protectedGap = InitialGenManager.countByStatus(all, ConnectionStatus.PROTECTED_GAP);
            int failed = InitialGenManager.countByStatus(all, ConnectionStatus.FAILED);
            int filtered = InitialGenManager.countByStatus(all, ConnectionStatus.FILTERED);
            int stillPending = InitialGenManager.countByStatus(all, ConnectionStatus.PLANNED)
                    + InitialGenManager.countByStatus(all, ConnectionStatus.GENERATING);
            InitialGenManager.LOGGER.info("【初始规划流程结束，连接状态已保存；不等同于全部方块竣工】 " + "RoadWeaver initial generation COMPLETED. Network status: total={} completed={} "
                            + "protectedGap={} failed={} filtered={} pending={}. "
                            + "checkpoint.txt is now state=COMPLETED, so the next world load skips initial "
                            + "generation entirely; only failed routes stay eligible for later repair waves.",
                    completed + protectedGap + failed + filtered + stillPending,
                    completed, protectedGap, failed, filtered, stillPending);
            var connectivity = InitialNetworkConnectivity.summarize(all, publishedJunctions, level.getSharedSpawnPos());
            InitialGenManager.LOGGER.info("【已发布可连接路网，含已终验的借道路口】 [INITIAL-REALIZED-TOPOLOGY] "
                            + "endpoints={} components={} largest={} spawnComponent={} junctions={}",
                    connectivity.endpoints(), connectivity.components(), connectivity.largest(),
                    connectivity.spawnComponent(), publishedJunctions.size());
        } catch (Throwable ignored) {
            // 汇总日志失败不能影响收尾。
        }
    }

    public static void abort(String phase, Throwable failure) {
        InitialGenManager.LOGGER.error("【初始道路生成阶段异常中止】 " + "Initial RoadWeaver generation aborted during {}", phase, failure);
        // 0.8.355：中止时保留 checkpoint（不 markCompleted），下一次世界加载会按
        // phase/done/total 续接，而不是从头重跑。
        InitialGenManager.LOGGER.warn("【保留最近检查点，下次加载继续未完成阶段】 " + "RoadWeaver initial generation aborted; checkpoint kept at the last recorded progress "
                + "so the next world load can resume instead of restarting. phase={} done={}/{}",
                phase, InitialGenManager.done.get(), InitialGenManager.total.get());
        InitialGenManager.roadGenerationWorkersActive = false;
        PreparedStartResolver.compactPreparedStartCacheAfterInitialGeneration();
        InitialGenManager.active = false;
        InitialGenManager.generating.set(0);
        InitialGenManager.failed.incrementAndGet();
        InitialGenerationProgressTracker.updateRetryStates(0, 0);
        InitialGenerationProgressTracker.updateConnections(InitialGenManager.total.get(), 0, InitialGenManager.done.get(), InitialGenManager.failed.get());
        InitialGenerationProgressTracker.finish();
    }

    public static void update(ServerLevel level) {
        if (InitialGenManager.active) return;

        WorldDataProvider provider = WorldDataProvider.getInstance();
        List<StructureConnection> conns = provider.getStructureConnections(level);

        if (conns == null || conns.isEmpty()) {
            InitialGenManager.total.set(0);
            InitialGenManager.generating.set(0);
            InitialGenManager.done.set(0);
            InitialGenManager.failed.set(0);
            return;
        }

        int g = 0, c = 0, f = 0;
        for (StructureConnection sc : conns) {
            ConnectionStatus s = sc.status();
            if (s == ConnectionStatus.GENERATING) g++;
            else if (s == ConnectionStatus.COMPLETED || s == ConnectionStatus.PROTECTED_GAP) c++;
            else if (s == ConnectionStatus.FAILED) f++;
        }
        InitialGenManager.total.set(conns.size());
        InitialGenManager.generating.set(g);
        InitialGenManager.done.set(c);
        InitialGenManager.failed.set(f);
    }

    public static void removeGeneratedRoad(List<RoadData> roads, RoadData target) {
        if (roads == null || target == null || !target.hasOwnerPair()) return;
        roads.removeIf(road -> road != null
                && road.hasOwnerPair()
                && road.ownerA2dKey() == target.ownerA2dKey()
                && road.ownerB2dKey() == target.ownerB2dKey());
    }

    public static void addSupplementalConnection(List<StructureConnection> supplemental,
                                                   StructureConnection candidate) {
        if (supplemental == null || candidate == null) return;
        PlannedPathKey key = PlannedPathKey.of(candidate);
        for (StructureConnection existing : supplemental) {
            if (existing != null && PlannedPathKey.of(existing).equals(key)) return;
        }
        supplemental.add(new StructureConnection(candidate.from(), candidate.to(), ConnectionStatus.COMPLETED));
    }

    public static boolean candidateConnectsToExistingNetwork(
            RoadData candidateRoad, List<RoadData> generatedRoads) {
        if (candidateRoad == null || candidateRoad.roadSegmentList().isEmpty()
                || generatedRoads == null) return false;
        for (RoadData existing : generatedRoads) {
            if (existing != null && roadsGeometricallyConnected(existing, candidateRoad)) return true;
        }
        return false;
    }

    public static boolean roadsGeometricallyConnected(RoadData first, RoadData second) {
        if (first == null || second == null) return false;
        int horizontal = Math.max(8, (first.width() + second.width()) / 2 + 4);
        long maxHorizontalSq = (long) horizontal * horizontal;
        for (var a : first.roadSegmentList()) {
            if (a == null || a.middlePos() == null) continue;
            BlockPos ap = a.middlePos();
            for (var b : second.roadSegmentList()) {
                if (b == null || b.middlePos() == null) continue;
                BlockPos bp = b.middlePos();
                long dx = (long) ap.getX() - bp.getX();
                long dz = (long) ap.getZ() - bp.getZ();
                if (dx * dx + dz * dz <= maxHorizontalSq
                        && Math.abs(ap.getY() - bp.getY()) <= 8) return true;
            }
        }
        return false;
    }

    public static void await(ServerLevel level, CompletableFuture<?> future) {
        if (future == null) return;
        MinecraftServer server = level == null ? null : level.getServer();
        if (server != null && server.isSameThread()) {
            server.managedBlock(future::isDone);
        }
        future.join();
    }
}
