/* 文件职责：出生点放行后按运行期负载继续开局路网，只在服务端线程结算已提交批次。 */
package net.shiroha233.roadweaver.generation;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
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
    private FutureTask<PublishedBatch> work;
    private long epoch;
    private int retryTicks;
    private boolean recoverReceipt;

    private InitialRoadContinuation(ServerLevel level, List<StructureConnection> pending,
                                    List<StructureConnection> junctions, int total) {
        this.level = level;
        this.coordinator = new InitialRoadGenerationCoordinator(level);
        this.owned = pending.stream().filter(edge -> InitialNetworkAttachment.allowsAutomaticReplacement(level, edge))
                .map(PlannedPathKey::of).collect(Collectors.toUnmodifiableSet());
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
            session.recoverReceipt = true;
            session.retryTicks = 100;
            InitialGenManager.LOGGER.warn("【开局余路暂缓，保留待建边稍后续算】 [INITIAL-CONTINUE-RETRY]", failure);
        }
    }

    private void advance() throws ExecutionException, InterruptedException {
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
        var connections = WorldDataProvider.getInstance().getStructureConnections(level);
        var pending = remaining(owned, connections, edge -> InitialNetworkAttachment.allowsAutomaticReplacement(level, edge));
        if (pending.isEmpty()) {
            InitialPlanLifecycleOps.flushAndFinish(level, junctions);
            current = null;
            return;
        }
        if (completed) InitialGenerationCheckpointStore.recordProgress(level, InitialGenerationStage.ROAD_GENERATION.name(),
                total - pending.size(), total);
        if (paused) return;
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
        work = new FutureTask<>(() -> {
            try (permit; var scope = ConfigService.useRouteSettings(settings)) {
                ThreadPoolManager.requireCurrentEpoch(batchEpoch);
                RuntimeLoadPolicy.beforeBackgroundUnit(false);
                var batch = SpawnFirstRoutes.nextBatch(level, pending, 1);
                return coordinator.generate(batch, connections, batchEpoch);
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

    /** 重读连接表，排除已结案、已删除、玩家接管和本轮开局之后新加的边。 */
    static List<StructureConnection> remaining(Set<PlannedPathKey> owned, List<StructureConnection> current,
                                                Predicate<StructureConnection> automatic) {
        return current.stream().filter(edge -> edge.status() == ConnectionStatus.PLANNED)
                .filter(edge -> owned.contains(PlannedPathKey.of(edge))).filter(automatic).toList();
    }
}
