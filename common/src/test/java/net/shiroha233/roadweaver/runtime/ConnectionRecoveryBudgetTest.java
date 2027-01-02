/* 文件职责：核对连接恢复余额跨粗稿、精度、异常和工作线程的交接。 */
package net.shiroha233.roadweaver.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainTile;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainTileCache;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainTileKey;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.planning.terrain.AccurateGradeRepairPlanner;
import net.shiroha233.roadweaver.util.RouteFailureScope;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ConnectionRecoveryBudgetTest {
    private static final StructureConnection EDGE = new StructureConnection(BlockPos.ZERO, new BlockPos(80, 10, 0));

    @Test @org.junit.jupiter.api.Timeout(5)
    void sixHoursOfExclusiveGenerationKeepTheSamePendingSnapshot() throws Exception {
        boolean previous = RuntimeLoadPolicy.isChunkyExclusiveActive();
        RuntimeLoadPolicy.setChunkyExclusiveActive(true);
        try {
            long frozen = RuntimeLoadPolicy.backgroundTimeNanos();
            var paused = new AtomicLong();
            var pending = new TimeoutException();
            var snapshot = new CompletableFuture<String>() {
                @Override public String get(long timeout, TimeUnit unit) throws TimeoutException {
                    assertEquals(frozen, RuntimeLoadPolicy.backgroundTimeNanos());
                    if (paused.addAndGet(unit.toNanos(timeout)) < TimeUnit.HOURS.toNanos(6)) throw pending;
                    RuntimeLoadPolicy.setChunkyExclusiveActive(false);
                    complete("ready");
                    return "ready";
                }
            };
            assertEquals("ready", RuntimeLoadPolicy.awaitBackground(snapshot, 90_000));
            assertFalse(snapshot.isCancelled());
            assertThrows(TimeoutException.class, () -> RuntimeLoadPolicy.awaitBackground(
                    new CompletableFuture<>(), 1));
        } finally {
            RuntimeLoadPolicy.setChunkyExclusiveActive(previous);
        }
    }

    @Test
    void changedWorldRejectsEvenASnapshotThatCompletesDuringTheWait() {
        var snapshot = new CompletableFuture<String>() {
            @Override public String get(long timeout, TimeUnit unit) {
                ThreadPoolManager.invalidateRuntimeEpoch();
                complete("old-world");
                return "old-world";
            }
        };
        assertThrows(CancellationException.class, () -> RuntimeLoadPolicy.awaitBackground(snapshot, 90_000));
    }

    @Test void endpointDetoursLeaveTimeForTheFirstProfileAndTheLocalWave() {
        var now = new AtomicLong(1_000);
        var ledger = new ConnectionRecoveryBudget.Ledger(20_000, now::get);
        var reverse = new StructureConnection(EDGE.to(), EDGE.from());
        Supplier<Long> lateWorker;
        try (var original = ledger.openOriginal(EDGE)) {
            try (var geometry = ConnectionRecoveryBudget.geometry()) {
                assertEquals(7_500, ConnectionRecoveryBudget.remainingNanos());
                assertNull(ConnectionRecoveryBudget.geometry());
                lateWorker = ConnectionRecoveryBudget.propagate(ConnectionRecoveryBudget::remainingNanos);
                now.addAndGet(2_406);
                assertEquals(5_094, lateWorker.get());
                now.addAndGet(12_221);
                assertFalse(ConnectionRecoveryBudget.hasTime(), "同处建筑的下一条切片已无搜索时间");
            }
            assertThrows(CancellationException.class, lateWorker::get);
            try (var alternative = ConnectionRecoveryBudget.geometry()) {
                assertFalse(ConnectionRecoveryBudget.hasTime(), "换稿不能动用第一次正式纵坡的预留");
            }
            now.addAndGet(3_000);
            assertEquals(7_500, ConnectionRecoveryBudget.remainingNanos());
            assertNull(ConnectionRecoveryBudget.geometry(), "正式恢复开始后备选沿用同一截止时间");
            now.addAndGet(25_000);
            assertFalse(ConnectionRecoveryBudget.hasTime());
        }
        try (var retry = ledger.openOriginal(reverse)) {
            assertFalse(ConnectionRecoveryBudget.hasTime());
        }
        assertTrue(ledger.hasLocalWindowTime(reverse));
        try (var splice = ledger.openLocalWindow(reverse)) {
            assertEquals(2_500, ConnectionRecoveryBudget.remainingNanos());
            now.addAndGet(4_000);
        }
        assertFalse(ledger.hasLocalWindowTime(EDGE));
        try (var unit = ledger.openLocalWindow(EDGE)) {
            assertFalse(ConnectionRecoveryBudget.hasTime(), "逐格拼接不能重复预支定稿时间");
        }
        try (var regenerate = ledger.open(EDGE)) {
            assertEquals(2_500, ConnectionRecoveryBudget.remainingNanos());
            now.addAndGet(2_500);
        }
        assertTrue(ledger.exhausted(reverse));
    }

    @Test void shortDetoursOnlySpendTheirActualTimeAcrossConnectionPhases() {
        var now = new AtomicLong(1_000);
        var ledger = new ConnectionRecoveryBudget.Ledger(800, now::get);
        try (var first = ledger.openOriginal(EDGE)) {
            try (var geometry = ConnectionRecoveryBudget.geometry()) {
                assertEquals(300, ConnectionRecoveryBudget.remainingNanos());
                now.addAndGet(40);
            }
            try (var next = ConnectionRecoveryBudget.geometry()) {
                assertEquals(260, ConnectionRecoveryBudget.remainingNanos());
                now.addAndGet(10);
            }
            assertEquals(550, ConnectionRecoveryBudget.remainingNanos());
            now.addAndGet(20);
        }
        try (var window = ledger.openLocalWindow(EDGE)) {
            assertEquals(630, ConnectionRecoveryBudget.remainingNanos());
            now.addAndGet(80);
        }
        try (var retry = ledger.open(EDGE)) {
            assertEquals(650, ConnectionRecoveryBudget.remainingNanos());
        }
    }

    @Test void expiredStructureSearchReturnsControlToTheProfileWithoutCancellingTheRoad() throws Exception {
        var await = AccurateGradeRepairPlanner.class.getDeclaredMethod("awaitLocalStructureCircle",
                net.minecraft.server.level.ServerLevel.class, StructureConnection.class, BlockPos.class, int.class);
        await.setAccessible(true);
        var now = new AtomicLong(1_000);
        var ledger = new ConnectionRecoveryBudget.Ledger(800, now::get);
        try (var original = ledger.openOriginal(EDGE)) {
            try (var geometry = ConnectionRecoveryBudget.geometry()) {
                assertEquals(300, ConnectionRecoveryBudget.remainingNanos());
                now.addAndGet(300);
                assertEquals(false, await.invoke(null, null, EDGE, EDGE.to(), 50));
            }
            assertEquals(300, ConnectionRecoveryBudget.remainingNanos());
        }
    }

    @Test void exhaustedGradeRepairDoesNotSubmitMoreWindows() throws Exception {
        var repair = AccurateGradeRepairPlanner.class.getDeclaredMethod("repairWindows",
                List.class, AccurateHeightSampler.class, int.class, Function.class);
        repair.setAccessible(true);
        var path = new ArrayList<BlockPos>();
        for (int x = 0; x <= 120; x++) path.add(new BlockPos(x, x == 20 || x == 90 ? 80 : 64, 0));
        var now = new AtomicLong(1_000);
        var ledger = new ConnectionRecoveryBudget.Ledger(100, now::get);
        var submitted = new AtomicInteger();
        Function<Object, Future<List<BlockPos>>> submit = window -> {
            submitted.incrementAndGet();
            now.addAndGet(100);
            return CompletableFuture.completedFuture(null);
        };
        try (var scope = ledger.open(EDGE)) {
            assertEquals(path, repair.invoke(null, path, null, 16, submit));
            assertEquals(1, submitted.get(), "首窗耗尽余额后，其余窗口保留原路且不再提交");
        }
        try (var exhausted = ledger.open(EDGE)) {
            assertEquals(path, repair.invoke(null, path, null, 16, submit));
            assertEquals(1, submitted.get(), "下轮没有余额时不重新启动修坡");
        }
    }

    @Test void coarseTimeoutDoesNotSpendTheFirstFineRepairOrGiveRetriesNewTime() {
        var now = new AtomicLong(1_000);
        var ledger = new ConnectionRecoveryBudget.Ledger(100, now::get);
        var reverse = new StructureConnection(EDGE.to(), EDGE.from());
        try (var first = ledger.openCoarse(EDGE)) {
            assertEquals(Long.MAX_VALUE, ConnectionRecoveryBudget.tileWaitNanos());
            now.addAndGet(500);
            assertEquals(100, ConnectionRecoveryBudget.remainingNanos());
            now.addAndGet(130);
            assertEquals(0, ConnectionRecoveryBudget.tileWaitNanos());
        }
        assertFalse(ledger.exhausted(EDGE));
        try (var coarseRetry = ledger.openCoarse(reverse)) {
            assertEquals(0, ConnectionRecoveryBudget.tileWaitNanos());
            assertFalse(ConnectionRecoveryBudget.hasTime());
        }
        try (var firstFine = ledger.open(reverse)) {
            assertEquals(100, ConnectionRecoveryBudget.remainingNanos());
            assertNull(ledger.openCoarse(EDGE));
            now.addAndGet(70);
        }
        try (var fineRetry = ledger.open(EDGE)) {
            assertEquals(30, ConnectionRecoveryBudget.remainingNanos());
            now.addAndGet(30);
        }
        assertTrue(ledger.exhausted(reverse));
    }

    @Test void retryUsesTheBalanceAndQueueWaitDoesNotConsumeIt() {
        var now = new AtomicLong(1_000);
        var ledger = new ConnectionRecoveryBudget.Ledger(100, now::get);
        try (var first = ledger.open(EDGE)) {
            now.addAndGet(5_000);
            assertEquals(6_100, ConnectionRecoveryBudget.deadlineNanos());
            now.addAndGet(30);
            assertNull(ConnectionRecoveryBudget.begin(), "嵌套生成不能新领预算");
            assertEquals(6_100, ConnectionRecoveryBudget.deadlineNanos());
        }
        now.addAndGet(10_000);
        var reversed = new StructureConnection(EDGE.to(), EDGE.from());
        try (var second = ledger.open(reversed)) {
            assertEquals(now.get() + 70, ConnectionRecoveryBudget.deadlineNanos());
            now.addAndGet(70);
            assertFalse(ConnectionRecoveryBudget.hasTime());
        }
        assertTrue(ledger.exhausted(EDGE));
        assertEquals(Long.MAX_VALUE, ConnectionRecoveryBudget.deadlineNanos());
    }

    @Test void cancellationSettlesTimeAndAnotherConnectionKeepsItsOwnBudget() {
        var now = new AtomicLong(1_000);
        var ledger = new ConnectionRecoveryBudget.Ledger(100, now::get);
        assertThrows(CancellationException.class, () -> {
            try (var first = ledger.open(EDGE)) {
                ConnectionRecoveryBudget.deadlineNanos();
                now.addAndGet(40);
                throw new CancellationException();
            }
        });
        assertEquals(Long.MAX_VALUE, ConnectionRecoveryBudget.deadlineNanos());
        var other = new StructureConnection(BlockPos.ZERO, new BlockPos(0, 10, 80));
        try (var second = ledger.open(other)) {
            assertEquals(now.get() + 100, ConnectionRecoveryBudget.deadlineNanos());
        }
        try (var original = ledger.open(EDGE)) {
            assertEquals(now.get() + 60, ConnectionRecoveryBudget.deadlineNanos());
        }
        try (var newSession = new ConnectionRecoveryBudget.Ledger(100, now::get).open(EDGE)) {
            assertEquals(now.get() + 100, ConnectionRecoveryBudget.deadlineNanos());
        }
    }

    @Test void remainingTimeIsSharedByLongSearchAndSnapshotWaits() {
        var now = new AtomicLong(1_000);
        var ledger = new ConnectionRecoveryBudget.Ledger(100, now::get);
        assertEquals(Long.MAX_VALUE, ConnectionRecoveryBudget.remainingNanos());
        try (var recovery = ledger.open(EDGE)) {
            assertEquals(100, ConnectionRecoveryBudget.remainingNanos());
            now.addAndGet(37);
            assertEquals(63, ConnectionRecoveryBudget.remainingNanos());
            now.addAndGet(63);
            assertEquals(0, ConnectionRecoveryBudget.remainingNanos());
        }
    }

    @Test void anEmptyAccountCannotPassItsFirstTimeCheckWithAnAdvancingClock() {
        var now = new AtomicLong(1_000);
        var ledger = new ConnectionRecoveryBudget.Ledger(0, now::getAndIncrement);
        try (var recovery = ledger.open(EDGE)) {
            assertFalse(ConnectionRecoveryBudget.hasTime(), "先固定截止时间，再读取当前时刻，空余额不能多启动一个候选");
            assertEquals(0, ConnectionRecoveryBudget.remainingNanos());
        }
    }

    @Test void expiredTileWaiterLeavesTheSharedLoaderForOtherConnections() throws Exception {
        var now = new AtomicLong(1_000);
        long allowance = TimeUnit.MILLISECONDS.toNanos(500);
        var ledger = new ConnectionRecoveryBudget.Ledger(allowance, now::get);
        var shared = new CoarseTerrainTileKey(
                ResourceLocation.fromNamespaceAndPath("roadweaver", "budget_wait"), 950, 900, 8, 4, 1);
        var expected = new CoarseTerrainTile(shared, 63, 1, 1,
                new short[]{74}, new short[]{70}, new byte[]{0});
        var coordinate = CoarseTerrainTileCache.class.getDeclaredMethod(
                "coordinateInFlight", CoarseTerrainTileKey.class, Supplier.class);
        coordinate.setAccessible(true);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var loads = new AtomicInteger();
        var planning = ConfigService.get().planning();
        int previousTimeout = planning.samplingInFlightTimeoutMs();
        planning.setSamplingInFlightTimeoutMs(100);
        CoarseTerrainTileCache.clearAll();
        try (var workers = Executors.newFixedThreadPool(3)) {
            try {
                Supplier<CoarseTerrainTile> load = () -> {
                    loads.incrementAndGet();
                    started.countDown();
                    try {
                        assertTrue(release.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException failure) {
                        Thread.currentThread().interrupt();
                        throw new CancellationException();
                    }
                    return expected;
                };
                var owner = workers.submit(() -> (CoarseTerrainTile) coordinate.invoke(null, shared, load));
                assertTrue(started.await(5, TimeUnit.SECONDS));
                long waitsBefore = CoarseTerrainTileCache.timingSnapshot().inFlightWaits();
                var limited = workers.submit(() -> {
                    try (var reason = RouteFailureScope.open(); var budget = ledger.open(EDGE)) {
                        assertEquals(allowance, ConnectionRecoveryBudget.remainingNanos());
                        var result = (CoarseTerrainTile) coordinate.invoke(null, shared, load);
                        assertEquals(RouteFailureScope.Reason.DEADLINE, RouteFailureScope.reason(null));
                        return result;
                    }
                });
                long awaitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (CoarseTerrainTileCache.timingSnapshot().inFlightWaits() == waitsBefore
                        && System.nanoTime() < awaitDeadline) Thread.sleep(1);
                assertTrue(CoarseTerrainTileCache.timingSnapshot().inFlightWaits() > waitsBefore);
                now.addAndGet(allowance);
                assertNull(limited.get(2, TimeUnit.SECONDS), "只让余额耗尽的等待者退出，不能升级成整路取消");
                assertFalse(owner.isDone(), "退出等待不能结束其他连接正在使用的加载者");

                waitsBefore = CoarseTerrainTileCache.timingSnapshot().inFlightWaits();
                var peer = workers.submit(() -> (CoarseTerrainTile) coordinate.invoke(null, shared, load));
                awaitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (CoarseTerrainTileCache.timingSnapshot().inFlightWaits() == waitsBefore
                        && System.nanoTime() < awaitDeadline) Thread.sleep(1);
                assertTrue(CoarseTerrainTileCache.timingSnapshot().inFlightWaits() > waitsBefore);
                release.countDown();
                assertSame(expected, owner.get(5, TimeUnit.SECONDS));
                assertSame(expected, peer.get(5, TimeUnit.SECONDS));
                assertEquals(1, loads.get(), "预算退出不能移除共享认领或引发重复采样");
            } finally {
                release.countDown();
            }
        } finally {
            planning.setSamplingInFlightTimeoutMs(previousTimeout);
            CoarseTerrainTileCache.clearAll();
        }
    }

    @Test void aLaterWorkerReceivesTheSameRemainingBalance() throws Exception {
        var now = new AtomicLong(1_000);
        var ledger = new ConnectionRecoveryBudget.Ledger(100, now::get);
        try (var original = ledger.open(EDGE)) {
            ConnectionRecoveryBudget.deadlineNanos();
            now.addAndGet(25);
        }
        var deadline = new AtomicLong();
        var worker = Thread.ofVirtual().start(() -> {
            try (var retry = ledger.open(EDGE)) { deadline.set(ConnectionRecoveryBudget.deadlineNanos()); }
        });
        worker.join();
        assertEquals(now.get() + 75, deadline.get());
        assertEquals(Long.MAX_VALUE, ConnectionRecoveryBudget.deadlineNanos());
    }

    @Test void parallelWindowsShareOneDeadlineAndSettleWallTimeOnlyOnce() throws Exception {
        var now = new AtomicLong(1_000);
        var ledger = new ConnectionRecoveryBudget.Ledger(100, now::get);
        var ready = new CountDownLatch(4);
        var release = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(4)) {
            try (var parent = ledger.open(EDGE)) {
                var results = new java.util.ArrayList<java.util.concurrent.Future<Long>>();
                for (int i = 0; i < 4; i++) {
                    results.add(workers.submit(ConnectionRecoveryBudget.propagate(() -> {
                        assertEquals(1_100, ConnectionRecoveryBudget.deadlineNanos());
                        assertNull(ConnectionRecoveryBudget.begin(), "子窗口沿用当前连接账户");
                        ready.countDown();
                        try {
                            assertTrue(release.await(5, TimeUnit.SECONDS));
                        } catch (InterruptedException failure) {
                            Thread.currentThread().interrupt();
                            throw new CancellationException();
                        }
                        return ConnectionRecoveryBudget.remainingNanos();
                    })::get));
                }
                try {
                    assertTrue(ready.await(5, TimeUnit.SECONDS));
                    now.addAndGet(37);
                } finally {
                    release.countDown();
                }
                for (var result : results) assertEquals(63, result.get(5, TimeUnit.SECONDS));
                assertEquals(63, ConnectionRecoveryBudget.remainingNanos());
            }
            try (var retry = ledger.open(EDGE)) {
                assertEquals(63, ConnectionRecoveryBudget.remainingNanos(), "四个子窗口的重叠耗时只结算一次");
            }
            assertEquals(Long.MAX_VALUE, workers.submit(ConnectionRecoveryBudget::remainingNanos).get());
        }
    }

    @Test void propagatedFailureRestoresTheWorkersExistingAccount() throws Exception {
        var now = new AtomicLong(1_000);
        var ledger = new ConnectionRecoveryBudget.Ledger(100, now::get);
        try (var workers = Executors.newSingleThreadExecutor(); var parent = ledger.open(EDGE)) {
            ConnectionRecoveryBudget.deadlineNanos();
            var task = ConnectionRecoveryBudget.<Long>propagate(() -> {
                assertEquals(100, ConnectionRecoveryBudget.remainingNanos());
                now.addAndGet(20);
                throw new IllegalStateException("模拟窗口异常");
            });
            workers.submit(() -> {
                var ownLedger = new ConnectionRecoveryBudget.Ledger(500, now::get);
                try (var own = ownLedger.open(EDGE)) {
                    assertEquals(500, ConnectionRecoveryBudget.remainingNanos());
                    assertThrows(IllegalStateException.class, task::get);
                    assertEquals(480, ConnectionRecoveryBudget.remainingNanos(), "异常退出还原工作线程原账户");
                }
            }).get(5, TimeUnit.SECONDS);
            assertEquals(80, ConnectionRecoveryBudget.remainingNanos());
        }
    }

    @Test void queuedWindowCannotResumeAnAlreadyClosedConnection() {
        var now = new AtomicLong(1_000);
        var ledger = new ConnectionRecoveryBudget.Ledger(100, now::get);
        Supplier<Long> queued;
        try (var parent = ledger.open(EDGE)) {
            queued = ConnectionRecoveryBudget.propagate(ConnectionRecoveryBudget::remainingNanos);
        }
        assertThrows(CancellationException.class, queued::get);
        assertEquals(Long.MAX_VALUE, ConnectionRecoveryBudget.remainingNanos());
    }

    @Test void queueDelayBeforeTheFirstWindowDoesNotSpendRecoveryTime() throws Exception {
        var now = new AtomicLong(1_000);
        var ledger = new ConnectionRecoveryBudget.Ledger(100, now::get);
        try (var parent = ledger.open(EDGE); var workers = Executors.newSingleThreadExecutor()) {
            var task = ConnectionRecoveryBudget.propagate(ConnectionRecoveryBudget::remainingNanos);
            now.addAndGet(5_000);
            assertEquals(100, workers.submit(task::get).get(5, TimeUnit.SECONDS));
            assertEquals(6_100, ConnectionRecoveryBudget.deadlineNanos());
        }
    }

    @Test void incompleteSearchKeepsItsReasonAndCannotLeakIntoTheNextAttempt() {
        var conflict = new net.shiroha233.roadweaver.core.model.ProfileConflict(
                net.shiroha233.roadweaver.core.model.ProfileConflict.Reason.COVER, 4, 3, 70, 62);
        try (var scope = RouteFailureScope.open()) {
            RouteFailureScope.note(RouteFailureScope.Reason.TRIAL_LIMIT);
            assertEquals(RouteFailureScope.Reason.TRIAL_LIMIT, RouteFailureScope.reason(conflict));
            RouteFailureScope.note(RouteFailureScope.Reason.MISSING_INPUT);
            RouteFailureScope.note(RouteFailureScope.Reason.NO_FEASIBLE);
            assertEquals(RouteFailureScope.Reason.MISSING_INPUT, RouteFailureScope.reason(conflict));
            try (var nested = RouteFailureScope.open()) {
                assertEquals(RouteFailureScope.Reason.NO_FEASIBLE, RouteFailureScope.reason(conflict));
                RouteFailureScope.note(RouteFailureScope.Reason.DEADLINE);
                assertEquals(RouteFailureScope.Reason.DEADLINE, RouteFailureScope.reason(conflict));
            }
            assertEquals(RouteFailureScope.Reason.MISSING_INPUT, RouteFailureScope.reason(conflict));
        }
        assertEquals(RouteFailureScope.Reason.NO_FEASIBLE, RouteFailureScope.reason(conflict));
        assertEquals(RouteFailureScope.Reason.MISSING_INPUT, RouteFailureScope.classify(
                new java.util.concurrent.CompletionException(new java.io.IOException("模拟缺输入"))));
        assertEquals(RouteFailureScope.Reason.MISSING_INPUT, RouteFailureScope.classify(
                new net.shiroha233.roadweaver.pathlogic.structures.PlanningSnapshotUnavailableException("快照待补齐")));
        assertEquals(RouteFailureScope.Reason.MISSING_INPUT, RouteFailureScope.classify(
                new net.shiroha233.roadweaver.worldgen.road.RoadChunkPlan.Deferred()));
        assertEquals(RouteFailureScope.Reason.DEADLINE, RouteFailureScope.classify(new java.util.concurrent.TimeoutException()));
        assertEquals(RouteFailureScope.Reason.ERROR, RouteFailureScope.classify(new IllegalStateException()));
        assertThrows(CancellationException.class, () -> RouteFailureScope.classify(new CancellationException()));
    }
}
