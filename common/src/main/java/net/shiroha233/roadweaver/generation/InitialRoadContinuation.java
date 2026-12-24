/* 文件职责：出生点放行后按运行期负载继续开局路网，只在服务端线程结算已提交批次。 */
package net.shiroha233.roadweaver.generation;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.generation.InitialRoadGenerationCoordinator.PublishedBatch;
import net.shiroha233.roadweaver.persistence.WorldDataProvider;
import net.shiroha233.roadweaver.persistence.files.InitialGenerationCheckpointStore;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.route.RouteBuildRegistry;
import net.shiroha233.roadweaver.planning.RoadPlanningReadinessIndex;
import net.shiroha233.roadweaver.planning.terrain.TerrainSamplingSessions;
import net.shiroha233.roadweaver.runtime.RuntimeLoadPolicy;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.runtime.progress.InitialGenerationStage;
import net.shiroha233.roadweaver.util.TaskFailures;

/** 每个主世界至多一批在途。连接表是断点的事实来源，检查点中的计数仅用于展示。 */
final class InitialRoadContinuation {
    private static volatile InitialRoadContinuation current;
    private final ServerLevel level;
    private final InitialRoadGenerationCoordinator coordinator;
    private final Set<PlannedPathKey> owned;
    private final List<StructureConnection> junctions;
    private final int total;
    private final BatchRetries retries = new BatchRetries();
    private final SpawnFirstRoutes.SharedDrafts sharedDrafts = new SpawnFirstRoutes.SharedDrafts();
    private volatile List<StructureConnection> pending;
    private List<StructureConnection> selected = List.of();
    private FutureTask<PublishedBatch> work;
    private long epoch;
    private int retryTicks;
    private volatile boolean recoverReceipt;

    private InitialRoadContinuation(ServerLevel level, List<StructureConnection> pending,
                                    List<StructureConnection> junctions, int total) {
        this.level = level;
        this.coordinator = new InitialRoadGenerationCoordinator(level);
        this.pending = pending.stream().filter(InitialNetworkAttachment.automaticEdges(level)).toList();
        this.owned = this.pending.stream().map(PlannedPathKey::of).collect(Collectors.toUnmodifiableSet());
        this.junctions = new ArrayList<>(junctions);
        this.total = total;
    }

    static void start(ServerLevel level, List<StructureConnection> pending, List<StructureConnection> junctions, int total) {
        current = new InitialRoadContinuation(level, pending, junctions, total);
    }

    static boolean running(ServerLevel level) {
        var session = current;
        return session != null && session.level == level;
    }

    static boolean reserved(ServerLevel level, StructureConnection edge) {
        var session = current;
        return session != null && session.level == level && session.owned.contains(PlannedPathKey.of(edge))
                && !RouteBuildRegistry.isPlayerRoute(level, edge);
    }

    /** 区域规划会向四周各扩一圈。只让与待建走廊重叠的区域等续建，其他区域照常排队。 */
    static boolean blocksPlanning(ServerLevel level, RadialRegionOrder.Region region) {
        var session = current;
        return session != null && session.level == level && (session.recoverReceipt || touches(session.pending, region));
    }

    static boolean touches(List<StructureConnection> pending, RadialRegionOrder.Region region) {
        int size = RoadPlanningReadinessIndex.REGION_CHUNKS * 16;
        int minX = (region.x() - 1) * size, minZ = (region.z() - 1) * size;
        int endX = minX + 3 * size, endZ = minZ + 3 * size;
        for (var edge : pending) {
            var a = edge.from();
            var b = edge.to();
            if (Math.max(a.getX(), b.getX()) >= minX && Math.min(a.getX(), b.getX()) < endX
                    && Math.max(a.getZ(), b.getZ()) >= minZ && Math.min(a.getZ(), b.getZ()) < endZ) return true;
        }
        return false;
    }

    static void stop() {
        var session = current;
        current = null;
        if (session != null && session.work != null) session.work.cancel(true);
    }

    static void tick(ServerLevel level) {
        var session = current;
        if (session == null || session.level != level) return;
        try {
            session.advance();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            stop();
        } catch (ExecutionException | RuntimeException failure) {
            if (TaskFailures.unwrap(failure) instanceof Error fatal) throw fatal;
            if (TaskFailures.unwrap(failure) instanceof CancellationException) { stop(); return; }
            session.recoverReceipt = true;
            // 只有已选中批次的计算失败可局部让位。读表、恢复回执、发布和线程池故障仍整体退避。
            if (!(failure instanceof ExecutionException) || !session.retries.defer(session.selected, failure)) {
                session.retryTicks = BatchRetries.INTERVAL;
            }
            InitialGenManager.LOGGER.warn("【开局余路暂缓，保留待建边稍后续算】 [INITIAL-CONTINUE-RETRY]", failure);
        }
    }

    private void advance() throws ExecutionException, InterruptedException {
        retries.advanceTick();
        if (retryTicks > 0) {
            retryTicks--;
            return;
        }
        if (work != null && !work.isDone()) return;
        if (recoverReceipt) {
            InitialRoadReceipt.recover(level);
            recoverReceipt = false;
        }
        boolean completed = work != null;
        if (completed) {
            var finished = work;
            work = null;
            ThreadPoolManager.requireCurrentEpoch(epoch);
            StructureFileStorage.requireReadableConnections(level);
            junctions.addAll(coordinator.publish(finished.get()));
            RuntimeLoadPolicy.noteRoadCompletion();
            InitialPlanLifecycleOps.update(level);
        }
        boolean paused = RuntimeLoadPolicy.pauseScheduling() || !ConfigService.get().roadAppearance().roadsEnabled();
        if (paused && !completed) return;
        StructureFileStorage.requireReadableConnections(level);
        RuntimeConnectionUpdates.reactivateMissingInput(level);
        var snapshot = WorldDataProvider.getInstance().connectionSnapshot(level);
        pending = snapshot.active().isEmpty() ? List.of()
                : remaining(owned, snapshot.active(), InitialNetworkAttachment.automaticEdges(level));
        if (pending.isEmpty()) {
            if (StructureFileStorage.hasPendingInputFailures(level, owned)) {
                retryTicks = 10;
                return;
            }
            InitialPlanLifecycleOps.flushAndFinish(level, junctions);
            current = null;
            return;
        }
        var exhausted = retries.exhausted(pending);
        if (!exhausted.isEmpty()) {
            for (var edge : exhausted) {
                if (RuntimeConnectionUpdates.status(level, edge, ConnectionStatus.FAILED, ConnectionStatus.PLANNED))
                    InitialGenManager.LOGGER.warn("【余路批次连续计算异常已达上限，停止重复枚举】 [INITIAL-CONTINUE-STOP] connection={}->{} attempts={}",
                            edge.from(), edge.to(), BatchRetries.MAX_ATTEMPTS);
            }
            return;
        }
        if (completed) InitialGenerationCheckpointStore.recordProgress(level, InitialGenerationStage.ROAD_GENERATION.name(),
                total - pending.size(), total);
        if (paused) return;
        var ready = retries.ready(pending);
        if (ready.isEmpty()) {
            retryTicks = retries.waitTicks();
            return;
        }
        int limit = Math.min(RoadGenerationService.runtimeGenerationLimit(), RuntimeLoadPolicy.recommendedRoadWorkerThreads());
        var permit = RoadGenerationService.tryAcquireRuntimeSlot(limit);
        if (permit == null) {
            retryTicks = 10;
            return;
        }
        // 开服时线程池会换代，因此从第一个服务端刻才取代次。协调线程不能占用它正在等待的工作池。
        epoch = ThreadPoolManager.currentEpoch();
        long batchEpoch = epoch;
        var settings = ConfigService.captureRouteSettings();
        selected = List.of();
        work = new FutureTask<>(() -> {
            try (permit; var scope = ConfigService.useRouteSettings(settings)) {
                ThreadPoolManager.requireCurrentEpoch(batchEpoch);
                RuntimeLoadPolicy.beforeBackgroundUnit(false);
                selected = SpawnFirstRoutes.nextBatch(level, ready, sharedDrafts);
                // 借道和补边仍需看到同一版连接表中的既有道路。
                return coordinator.generate(selected, snapshot.all(), batchEpoch);
            } finally {
                TerrainSamplingSessions.forLevel(level).clearInitialBand();
            }
        });
        try {
            Thread.ofVirtual().name("RW-InitialContinuation").start(work);
        } catch (RuntimeException | Error failure) {
            work = null;
            permit.close();
            throw failure;
        }
    }

    /** 同批共桥、借道边共享到期刻。重选依旧使用当前连接表与粗稿，手绘接管和删除即时生效。 */
    static final class BatchRetries {
        private static final int INTERVAL = 100;
        private static final int MAX_ATTEMPTS = 3;
        private final HashMap<PlannedPathKey, Long> deadlines = new HashMap<>();
        private final HashMap<PlannedPathKey, Integer> attempts = new HashMap<>();
        private long tick;

        void advanceTick() {
            tick++;
        }

        boolean defer(List<StructureConnection> batch, Throwable failure) {
            if (batch.isEmpty()) return false;
            for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                if (cause instanceof IOException || cause instanceof InterruptedException
                        || cause instanceof CancellationException || cause instanceof RejectedExecutionException) return false;
            }
            for (var edge : batch) {
                var key = PlannedPathKey.of(edge);
                deadlines.put(key, tick + INTERVAL);
                attempts.merge(key, 1, Integer::sum);
            }
            return true;
        }

        List<StructureConnection> exhausted(List<StructureConnection> pending) {
            return pending.stream().filter(edge -> attempts.getOrDefault(PlannedPathKey.of(edge), 0) >= MAX_ATTEMPTS).toList();
        }

        List<StructureConnection> ready(List<StructureConnection> pending) {
            if (deadlines.isEmpty() && attempts.isEmpty()) return pending;
            deadlines.values().removeIf(deadline -> deadline <= tick);
            return pending.stream().filter(edge -> !deadlines.containsKey(PlannedPathKey.of(edge))
                    && attempts.getOrDefault(PlannedPathKey.of(edge), 0) < MAX_ATTEMPTS).toList();
        }

        int waitTicks() {
            return (int) (java.util.Collections.min(deadlines.values()) - tick - 1);
        }
    }

    /** 重读连接表，排除已结案、已删除、玩家接管和本轮开局之后新加的边。 */
    static List<StructureConnection> remaining(Set<PlannedPathKey> owned, List<StructureConnection> current,
                                                Predicate<StructureConnection> automatic) {
        return current.stream().filter(edge -> edge.status() == ConnectionStatus.PLANNED)
                .filter(edge -> owned.contains(PlannedPathKey.of(edge))).filter(automatic).toList();
    }
}
