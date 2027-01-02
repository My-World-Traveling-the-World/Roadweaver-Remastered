/* 文件职责：直接验两轮搜索共用的生产提交器，避免 INITIAL 物理池被当成预热预算豁免。 */
package net.shiroha233.roadweaver.planning.terrain;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.api.outgoing.RoadLoadSignals;
import net.shiroha233.roadweaver.api.outgoing.RoadLoadSignalsRegistry;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.PlannedRoute;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathfinding.PathResult;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps;
import net.shiroha233.roadweaver.planning.RouteProfileTendency;
import net.shiroha233.roadweaver.runtime.BackgroundCpuWork;
import net.shiroha233.roadweaver.runtime.ConnectionRecoveryBudget;
import net.shiroha233.roadweaver.runtime.RuntimeLoadPolicy;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.util.RouteFailureScope;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class CoarsePathTasksTest {
    private String previousProfileMode;

    @org.junit.jupiter.api.BeforeEach
    void selectDpForDpRegression() {
        previousProfileMode = System.getProperty("roadweaver.profileSolver");
        System.setProperty("roadweaver.profileSolver", "dp");
    }

    @org.junit.jupiter.api.AfterEach
    void restoreProfileMode() {
        if (previousProfileMode == null) System.clearProperty("roadweaver.profileSolver");
        else System.setProperty("roadweaver.profileSolver", previousProfileMode);
    }

    private static final List<BlockPos> PATH = List.of(new BlockPos(-16, 63, -8), new BlockPos(-8, 64, 0), new BlockPos(0, 65, 8));
    private final List<Thread> threads = new CopyOnWriteArrayList<>();
    private ExecutorService workers;
    private int savedCap, savedDuty;
    private boolean savedGui, savedMap, savedPreflight, savedExclusive;
    private List<RoadLoadSignals> sources;

    @BeforeEach void isolate() throws Exception {
        assertEquals(0, active().get());
        sources = RoadLoadSignalsRegistry.sources(); sources.forEach(s -> RoadLoadSignalsRegistry.unregister(s.ownerId()));
        var config = ConfigService.get().performance();
        savedCap = config.gameplayThreadCap(); savedDuty = config.threadDutyCycle();
        config.setGameplayThreadCap(1); config.setThreadDutyCycle(100);
        savedMap = RuntimeLoadPolicy.isMapScreenOpen(); RuntimeLoadPolicy.setMapScreenOpen(false);
        savedGui = RuntimeLoadPolicy.isGuiScreenOpen(); savedPreflight = RuntimeLoadPolicy.isChunkyPreflightActive();
        savedExclusive = RuntimeLoadPolicy.isChunkyExclusiveActive();
        RuntimeLoadPolicy.setGuiScreenOpen(false); RuntimeLoadPolicy.setChunkyPreflightActive(false);
        RuntimeLoadPolicy.setChunkyExclusiveActive(false); expirePause();
        workers = Executors.newFixedThreadPool(2, job -> {
            Thread thread = new Thread(job, "coarse-budget-test-" + threads.size()); threads.add(thread); return thread;
        });
    }

    @AfterEach void restore() throws Exception {
        Thread.interrupted();
        workers.shutdownNow(); assertTrue(workers.awaitTermination(3, TimeUnit.SECONDS));
        ConfigService.get().performance().setGameplayThreadCap(savedCap);
        ConfigService.get().performance().setThreadDutyCycle(savedDuty);
        RuntimeLoadPolicy.setMapScreenOpen(savedMap);
        RuntimeLoadPolicy.setGuiScreenOpen(savedGui); RuntimeLoadPolicy.setChunkyPreflightActive(savedPreflight);
        RuntimeLoadPolicy.setChunkyExclusiveActive(savedExclusive); expirePause();
        RoadLoadSignalsRegistry.sources().forEach(s -> RoadLoadSignalsRegistry.unregister(s.ownerId()));
        sources.forEach(RoadLoadSignalsRegistry::register);
        int leaked = active().getAndSet(0);
        assertEquals(0, leaked, "失败或取消不能泄漏实际工作许可");
    }

    @Test void coarseWorkerUsesSubmittingBatchAndRestoresItsPreviousSettings() throws Exception {
        try (var executor = Executors.newSingleThreadExecutor()) {
            var tasks = new CoarsePathTasks(executor);
            var captured = ConfigService.get().snapshot();
            captured.roadAppearance().setRoadWidth(7);
            try (var scope = ConfigService.useRouteSettings(captured)) {
                assertSame(captured, tasks.submit(ConfigService::routeSettings).get(3, TimeUnit.SECONDS));
                var failed = tasks.submit(() -> {
                    assertSame(captured, ConfigService.captureRouteSettings());
                    throw new IllegalStateException("模拟共桥重搜失败");
                });
                var failure = assertThrows(ExecutionException.class, () -> failed.get(3, TimeUnit.SECONDS));
                assertInstanceOf(IllegalStateException.class, failure.getCause());
            }
            assertSame(ConfigService.get(), executor.submit(ConfigService::routeSettings).get(3, TimeUnit.SECONDS));
        }
    }

    @Test void actualCoarseSubmissionSharesTheConnectionLedgerAndDoesNotLeakItToTheWorker() throws Exception {
        var constructor = ConnectionRecoveryBudget.Ledger.class
                .getDeclaredConstructor(long.class, java.util.function.LongSupplier.class);
        constructor.setAccessible(true);
        var now = new AtomicLong(1_000L);
        var ledger = constructor.newInstance(100L, (java.util.function.LongSupplier) now::get);
        var edge = new StructureConnection(BlockPos.ZERO, new BlockPos(80, 10, 0));
        var tasks = new CoarsePathTasks(workers);
        try (var parent = ledger.open(edge)) {
            long deadline = ConnectionRecoveryBudget.deadlineNanos();
            assertEquals(deadline, tasks.submit(() ->
                    ConnectionRecoveryBudget.deadlineNanos()).get(3, TimeUnit.SECONDS));
            tasks.submit(() -> { now.addAndGet(40); return null; }).get(3, TimeUnit.SECONDS);
        }
        try (var nextPass = ledger.open(edge)) {
            assertEquals(60L, ConnectionRecoveryBudget.remainingNanos(),
                    "粗稿退出后的精修与下一批仅继承余额");
        }
        assertEquals(Long.MAX_VALUE, tasks.submit(() ->
                ConnectionRecoveryBudget.remainingNanos()).get(3, TimeUnit.SECONDS));
        var checked = new java.io.IOException("保留粗搜的受检失败");
        var failure = assertThrows(ExecutionException.class, () ->
                tasks.submit(() -> { throw checked; }).get(3, TimeUnit.SECONDS));
        assertSame(checked, failure.getCause());
    }

    @Test void pathAndCheckedFailureAreDeliveredWithoutChangingResults() throws Exception {
        var tasks = new CoarsePathTasks(workers);
        assertSame(PATH, tasks.submit(() -> { assertEquals(1, active().get()); return PATH; }).get(3, TimeUnit.SECONDS));
        var fault = new java.io.IOException("search failed");
        var failure = tasks.submit(() -> { throw fault; });
        assertSame(fault, assertThrows(ExecutionException.class, () -> failure.get(3, TimeUnit.SECONDS)).getCause());
        assertEquals(0, active().get());
    }

    @Test void queuedPathsRespectOneSharedWorkerAndAllResultsSurvive() throws Exception {
        var tasks = new CoarsePathTasks(workers);
        CountDownLatch occupied = new CountDownLatch(1), letWaiterRun = new CountDownLatch(1);
        AtomicReference<Thread> waiter = new AtomicReference<>();
        // 创建顺序不决定谁先拿许可：先占住一个线程，让另一个确定成为实际执行方，
        // 再释放被占线程去等预算；避免把执行方的夹具等待误当成预算等待。
        var occupant = workers.submit(() -> {
            waiter.set(Thread.currentThread()); occupied.countDown(); await(letWaiterRun);
        });
        assertTrue(occupied.await(3, TimeUnit.SECONDS));
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicInteger running = new AtomicInteger(), peak = new AtomicInteger(), calls = new AtomicInteger();
        List<Future<List<BlockPos>>> results = new ArrayList<>();
        for (int i = 0; i < 8; i++) results.add(tasks.submit(() -> {
            peak.accumulateAndGet(running.incrementAndGet(), Math::max); calls.incrementAndGet(); entered.countDown();
            try { await(release); return PATH; } finally { running.decrementAndGet(); }
        }));
        assertTrue(entered.await(3, TimeUnit.SECONDS));
        letWaiterRun.countDown(); occupant.get(3, TimeUnit.SECONDS);
        awaitPark(waiter.get());
        assertEquals(1, calls.get()); assertEquals(1, peak.get());
        release.countDown();
        for (var result : results) assertSame(PATH, result.get(3, TimeUnit.SECONDS));
        assertEquals(8, calls.get()); assertEquals(1, peak.get());
    }

    @Test void foregroundCancellationActuallyFreesTheWorker() throws Exception {
        RuntimeLoadPolicy.setGuiScreenOpen(true); expirePause();
        AtomicInteger calls = new AtomicInteger();
        var result = new CoarsePathTasks(workers).submit(() -> { calls.incrementAndGet(); return PATH; });
        awaitPark(threads.getFirst());
        assertTrue(result.cancel(true));
        // Future 被标取消还不够；线程池必须真正终止，证明没有遗留暂停循环。
        workers.shutdown();
        assertTrue(workers.awaitTermination(3, TimeUnit.SECONDS));
        assertEquals(0, calls.get()); assertTrue(result.isCancelled());
    }

    @Test void epochIsCapturedBeforeQueueingAndFreshSubmissionCanStillRun() throws Exception {
        CountDownLatch entered = new CountDownLatch(2), release = new CountDownLatch(1);
        for (int i = 0; i < 2; i++) workers.submit(() -> { entered.countDown(); await(release); });
        assertTrue(entered.await(3, TimeUnit.SECONDS));
        AtomicInteger calls = new AtomicInteger();
        var tasks = new CoarsePathTasks(workers);
        var old = tasks.submit(() -> { calls.incrementAndGet(); return PATH; });
        ThreadPoolManager.invalidateRuntimeEpoch(); release.countDown();
        assertInstanceOf(CancellationException.class, assertThrows(ExecutionException.class,
                () -> old.get(3, TimeUnit.SECONDS)).getCause());
        assertEquals(0, calls.get());
        assertSame(PATH, tasks.submit(() -> { calls.incrementAndGet(); return PATH; }).get(3, TimeUnit.SECONDS));
        assertEquals(1, calls.get());
    }

    @Test void startupExemptionIsCapturedAtSubmissionRatherThanOnWorker() throws Exception {
        CountDownLatch entered = new CountDownLatch(2), release = new CountDownLatch(1);
        for (int i = 0; i < 2; i++) workers.submit(() -> { entered.countDown(); await(release); });
        assertTrue(entered.await(3, TimeUnit.SECONDS));
        RuntimeLoadPolicy.setChunkyPreflightActive(true);
        var result = new CoarsePathTasks(workers).submit(() -> { assertEquals(1, active().get()); return PATH; });
        RuntimeLoadPolicy.setChunkyPreflightActive(false); RuntimeLoadPolicy.setGuiScreenOpen(true); expirePause();
        active().set(1);
        try {
            release.countDown();
            assertSame(PATH, result.get(3, TimeUnit.SECONDS));
            assertEquals(1, active().get());
        } finally { active().set(0); }
    }

    @Test void singleWorkerParentDoesNotHoldPermitWhileWaitingForIndependentChild() throws Exception {
        ExecutorService parent = Executors.newSingleThreadExecutor();
        try {
            var result = parent.submit(() -> {
                assertEquals(0, active().get());
                return new CoarsePathTasks(workers).submit(() -> PATH).get(3, TimeUnit.SECONDS);
            });
            assertSame(PATH, result.get(3, TimeUnit.SECONDS));
        } finally { parent.shutdownNow(); assertTrue(parent.awaitTermination(3, TimeUnit.SECONDS)); }
    }

    @Test void productionDefaultUsesInitialPhysicalPoolButStillTakesGameplayPermit() throws Exception {
        assertSame(PATH, CoarsePathTasks.DEFAULT.submit(() -> {
            assertEquals(ThreadPoolManager.TaskRole.INITIAL, ThreadPoolManager.currentTaskRole());
            assertEquals(1, active().get(), "物理 INITIAL 角色不能被误当成开局任务");
            return PATH;
        }).get(3, TimeUnit.SECONDS));
        assertEquals(0, active().get());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void initialParentWithOnePhysicalWorkerCanWaitForItsChildren(boolean startup) throws Exception {
        var method = ThreadPoolManager.class.getDeclaredMethod("initialExecutor"); method.setAccessible(true);
        var pool = (ThreadPoolExecutor) method.invoke(null);
        int cores = pool.getCorePoolSize(), maximum = pool.getMaximumPoolSize();
        var activeField = net.shiroha233.roadweaver.generation.InitialGenManager.class.getDeclaredField("active");
        activeField.setAccessible(true); boolean previous = activeField.getBoolean(null);
        AtomicReference<Future<List<BlockPos>>> child = new AtomicReference<>();
        Future<List<BlockPos>> parent = null;
        try {
            pool.setCorePoolSize(1); pool.setMaximumPoolSize(1); activeField.setBoolean(null, startup);
            parent = ThreadPoolManager.submit(ThreadPoolManager.TaskRole.INITIAL, () -> {
                assertEquals(ThreadPoolManager.TaskRole.INITIAL, ThreadPoolManager.currentTaskRole());
                child.set(CoarsePathTasks.DEFAULT.submit(() -> {
                    assertEquals(ThreadPoolManager.TaskRole.COARSE, ThreadPoolManager.currentTaskRole(),
                            "INITIAL 父任务可等待独立的粗搜池");
                    assertEquals(startup ? 0 : 1, active().get()); return PATH;
                }));
                return child.get().get(3, TimeUnit.SECONDS);
            });
            assertSame(PATH, parent.get(4, TimeUnit.SECONDS));
        } finally {
            if (child.get() != null) child.get().cancel(true);
            if (parent != null) parent.cancel(true);
            activeField.setBoolean(null, previous);
            pool.setMaximumPoolSize(maximum); pool.setCorePoolSize(cores);
        }
    }

    @Test void replayTimeoutInterruptsItsSearchAndLeavesPrecisionSamplingAvailable() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), interrupted = new CountDownLatch(1);
        CountDownLatch exited = new CountDownLatch(1);
        AtomicReference<Future<List<BlockPos>>> child = new AtomicReference<>();
        AtomicReference<Thread> searchThread = new AtomicReference<>();
        AtomicInteger sampled = new AtomicInteger();
        RuntimeLoadPolicy.setChunkyPreflightActive(true);
        var parent = ThreadPoolManager.submit(ThreadPoolManager.TaskRole.INITIAL, () -> {
            child.set(CoarsePathTasks.DEFAULT.submit(() -> {
                searchThread.set(Thread.currentThread()); entered.countDown();
                try { new CountDownLatch(1).await(); return PATH; }
                catch (InterruptedException stop) {
                    // 模拟下游查询恢复中断再返回，粗搜留下的线程状态不得传给精采。
                    Thread.currentThread().interrupt();
                    interrupted.countDown();
                    throw stop;
                } finally { exited.countDown(); }
            }));
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            var results = CoarsePathTasks.collect(twoPaths(child.get(), CompletableFuture.completedFuture(PATH)),
                    1, true, true, ignored -> {});
            assertEquals(Set.of("first"), results.timedOut());
            assertTrue(interrupted.await(2, TimeUnit.SECONDS), "超时必须打断实际搜索");
            assertTrue(exited.await(2, TimeUnit.SECONDS));
            BackgroundCpuWork.parallel(64, index -> sampled.incrementAndGet());
            return results.finished().get("sibling");
        });
        try {
            assertSame(PATH, parent.get(7, TimeUnit.SECONDS));
            assertEquals(64, sampled.get());
            assertFalse(searchThread.get() instanceof ForkJoinWorkerThread, "可中断任务不能占用精采使用的公共线程");
        } finally {
            if (child.get() != null) child.get().cancel(true);
            parent.cancel(true);
        }
    }

    @Test void submittingMapReadRoleSurvivesDifferentWorkerRole() throws Exception {
        RuntimeLoadPolicy.setGuiScreenOpen(true); expirePause();
        var result = withRole(ThreadPoolManager.TaskRole.MAP_READ, () -> new CoarsePathTasks(workers).submit(() -> {
            assertNull(ThreadPoolManager.currentTaskRole(), "替身工作池没有道路角色，仍须按提交方让路");
            assertEquals(1, active().get()); return PATH;
        }));
        assertSame(PATH, result.get(3, TimeUnit.SECONDS));
    }

    @Test void nestedSynchronousCpuUnitsUseTheSamePermit() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        assertSame(PATH, new CoarsePathTasks(workers).submit(() -> {
            BackgroundCpuWork.sequential(3, index -> {
                try { assertEquals(1, active().get()); } catch (Exception e) { throw new AssertionError(e); }
                calls.incrementAndGet();
            });
            return PATH;
        }).get(3, TimeUnit.SECONDS));
        assertEquals(3, calls.get()); assertEquals(0, active().get());
    }

    @Test void bothProductionPassesUseTheSharedSubmissionBoundary() throws Exception {
        // 只解析语法树，不以注释或一个没被调用的辅助方法冒充生产接线。
        var compiler = javax.tools.ToolProvider.getSystemJavaCompiler(); assertNotNull(compiler);
        try (var files = compiler.getStandardFileManager(null, null, java.nio.charset.StandardCharsets.UTF_8)) {
            var inputs = files.getJavaFileObjects(java.nio.file.Path.of(
                    "src/main/java/net/shiroha233/roadweaver/planning/terrain/CoarseCorridorPlanningAdapter.java"));
            var task = (com.sun.source.util.JavacTask) compiler.getTask(null, files, null, List.of("-proc:none"), null, inputs);
            var unit = task.parse().iterator().next();
            Map<String, Integer> calls = new HashMap<>();
            new com.sun.source.util.TreeScanner<Void, String>() {
                @Override public Void visitMethod(com.sun.source.tree.MethodTree method, String ignored) {
                    return super.visitMethod(method, method.getName().toString());
                }
                @Override public Void visitMethodInvocation(com.sun.source.tree.MethodInvocationTree call, String method) {
                    if (call.getMethodSelect().toString().equals("CoarsePathTasks.DEFAULT.submit")) calls.merge(method, 1, Integer::sum);
                    return super.visitMethodInvocation(call, method);
                }
            }.scan(unit, "");
            assertEquals(Map.of("plan", 1, "rerouteAttracted", 1), calls);
        }
    }

    @Test void waitingForPermitDoesNotSpendSearchTimeout() throws Exception {
        RuntimeLoadPolicy.setGuiScreenOpen(true); expirePause();
        var result = new CoarsePathTasks(workers).submit(() -> PATH);
        awaitPark(threads.getFirst());
        ExecutorService waiter = Executors.newSingleThreadExecutor();
        try {
            CountDownLatch awaiting = new CountDownLatch(1);
            var wait = waiter.submit(() -> { awaiting.countDown(); CoarsePathTasks.await(result, 10); return true; });
            assertTrue(awaiting.await(3, TimeUnit.SECONDS));
            // 故意跨过十毫秒期限；这是等待语义反例，不是性能基准。
            assertThrows(TimeoutException.class, () -> wait.get(100, TimeUnit.MILLISECONDS));
            RuntimeLoadPolicy.setGuiScreenOpen(false); expirePause();
            assertTrue(wait.get(3, TimeUnit.SECONDS)); assertSame(PATH, result.get());
        } finally { waiter.shutdownNow(); assertTrue(waiter.awaitTermination(3, TimeUnit.SECONDS)); }
    }

    @Test void anAlreadyStartedSearchKeepsItsRemainingTimeAcrossChunkyHandoff() throws Exception {
        var paused = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var result = new CoarsePathTasks(workers).submit(() -> {
            RuntimeLoadPolicy.setChunkyExclusiveActive(true);
            paused.countDown();
            await(resume);
            return PATH;
        });
        try (var waiter = Executors.newSingleThreadExecutor()) {
            try {
                assertTrue(paused.await(3, TimeUnit.SECONDS));
                var pending = waiter.submit(() -> CoarsePathTasks.await(result, 100));
                RuntimeLoadPolicy.setChunkyExclusiveActive(true);
                assertThrows(TimeoutException.class, () -> pending.get(200, TimeUnit.MILLISECONDS));
                RuntimeLoadPolicy.setChunkyExclusiveActive(false);
                resume.countDown();
                assertSame(PATH, pending.get(3, TimeUnit.SECONDS));
            } finally {
                RuntimeLoadPolicy.setChunkyExclusiveActive(false);
                resume.countDown();
            }
        }
    }

    @Test void actualSearchStillHasATimeout() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        var result = new CoarsePathTasks(workers).submit(() -> { entered.countDown(); await(release); return PATH; });
        assertTrue(entered.await(3, TimeUnit.SECONDS));
        try { assertThrows(TimeoutException.class, () -> CoarsePathTasks.await(result, 1)); }
        finally { result.cancel(true); release.countDown(); }
    }

    @Test void physicalQueueStillHasATimeout() throws Exception {
        CountDownLatch entered = new CountDownLatch(2), release = new CountDownLatch(1);
        for (int i = 0; i < 2; i++) workers.submit(() -> { entered.countDown(); await(release); });
        assertTrue(entered.await(3, TimeUnit.SECONDS));
        var result = new CoarsePathTasks(workers).submit(() -> PATH);
        try { assertThrows(TimeoutException.class, () -> CoarsePathTasks.await(result, 1)); }
        finally { result.cancel(true); release.countDown(); }
    }

    @Test void stoppedTaskThatNeverRanDoesNotLeaveAnUnlimitedWaitPending() throws Exception {
        CountDownLatch entered = new CountDownLatch(2), release = new CountDownLatch(1);
        for (int i = 0; i < 2; i++) workers.submit(() -> { entered.countDown(); await(release); });
        assertTrue(entered.await(3, TimeUnit.SECONDS));
        var result = new CoarsePathTasks(workers).submit(() -> PATH);
        net.shiroha233.roadweaver.runtime.RoadLifecycle.beginStopping();
        try {
            assertThrows(CancellationException.class, () -> CoarsePathTasks.await(result, 0));
            assertTrue(result.isCancelled());
        } finally { net.shiroha233.roadweaver.runtime.RoadLifecycle.beginStarting(); release.countDown(); }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void wrappedCancellationDoesNotBecomeOrdinaryFailureAndCancelsSiblings(boolean parallel) throws Exception {
        var reason = new CancellationException("world changed");
        var broken = new CompletableFuture<List<BlockPos>>(); broken.completeExceptionally(reason);
        var sibling = new CompletableFuture<List<BlockPos>>();
        // CompletableFuture 会直接抛取消；普通 FutureTask 才有 ExecutionException 包装，两个路径都验。
        FutureTask<List<BlockPos>> wrapped = new FutureTask<>(() -> { throw reason; }); wrapped.run();
        var failure = assertThrows(CancellationException.class, () -> collect(parallel, wrapped, sibling));
        assertSame(reason, failure); assertTrue(sibling.isCancelled());
        var nextSibling = new CompletableFuture<List<BlockPos>>();
        assertThrows(CancellationException.class, () -> collect(parallel, broken, nextSibling));
        assertTrue(nextSibling.isCancelled());
        assertEquals(parallel, Thread.currentThread().isInterrupted());
        Thread.interrupted();
    }

    @Test
    void exclusiveChunkyTimeDoesNotConsumeSnapshotBudget() throws Exception {
        var slices = new ArrayList<Long>();
        var snapshot = new CompletableFuture<String>() {
            @Override public String get(long timeout, TimeUnit unit) throws TimeoutException {
                slices.add(unit.toNanos(timeout));
                if (slices.size() == 1) throw new TimeoutException("模拟独占期间的一次轮询");
                return "ready";
            }
        };
        RuntimeLoadPolicy.setChunkyExclusiveActive(true);
        try {
            assertEquals("ready", RuntimeLoadPolicy.awaitBackground(snapshot, 20));
            assertEquals(List.of(20_000_000L, 20_000_000L), slices);
        } finally {
            RuntimeLoadPolicy.setChunkyExclusiveActive(false);
        }
        assertThrows(TimeoutException.class, () -> RuntimeLoadPolicy.awaitBackground(new CompletableFuture<>(), 0));
    }

    @Test
    void localCircleWaitAndReopenedConnectionKeepTheirBalanceDuringExclusiveChunky() {
        var edge = new StructureConnection(PATH.getFirst(), PATH.getLast());
        var ledger = new ConnectionRecoveryBudget.Ledger();
        RuntimeLoadPolicy.setChunkyExclusiveActive(true);
        long balance;
        try (var window = ledger.open(edge)) {
            balance = ConnectionRecoveryBudget.remainingNanos();
            var polls = new AtomicInteger();
            var snapshot = new CompletableFuture<Void>() {
                @Override public Void get(long timeout, TimeUnit unit) throws TimeoutException {
                    assertTrue(unit.toMillis(timeout) <= 250);
                    if (polls.getAndIncrement() == 0) throw new TimeoutException("独占期间的短轮询");
                    return null;
                }
            };
            assertTrue(AccurateGradeRepairPlanner.awaitLocalSnapshot(snapshot, null));
            assertEquals(2, polls.get());
            assertEquals(balance, ConnectionRecoveryBudget.remainingNanos());
            assertEquals(balance, ConnectionRecoveryBudget.tileWaitNanos());
        }
        try (var retry = ledger.open(edge)) {
            assertEquals(balance, ConnectionRecoveryBudget.remainingNanos());
            RuntimeLoadPolicy.setChunkyExclusiveActive(false);
            RuntimeLoadPolicy.setChunkyPreflightActive(true);
            assertTrue(ConnectionRecoveryBudget.remainingNanos() < balance);
            assertTrue(ConnectionRecoveryBudget.deadlineNanos() > System.nanoTime());
        }
    }

    @Test
    void localCircleStopsOnWorldShutdownAndPropagatesSnapshotFailures() {
        var pending = new CompletableFuture<Void>();
        RuntimeLoadPolicy.setChunkyExclusiveActive(true);
        net.shiroha233.roadweaver.runtime.RoadLifecycle.beginStopping();
        try {
            assertThrows(CancellationException.class, () -> AccurateGradeRepairPlanner.awaitLocalSnapshot(pending, null));
            assertTrue(pending.isCancelled());
        } finally {
            net.shiroha233.roadweaver.runtime.RoadLifecycle.beginStarting();
        }
        var failure = new IllegalStateException("快照失败");
        assertSame(failure, assertThrows(IllegalStateException.class, () -> AccurateGradeRepairPlanner
                .awaitLocalSnapshot(CompletableFuture.failedFuture(failure), null)));
        var interrupted = new CompletableFuture<Void>();
        Thread.currentThread().interrupt();
        assertThrows(CancellationException.class, () -> AccurateGradeRepairPlanner.awaitLocalSnapshot(
                interrupted, null));
        assertTrue(Thread.interrupted());
        assertTrue(interrupted.isCancelled());
    }

    @Test void localCircleReleasesAnAlreadySubmittedSnapshotWhenItsBudgetRunsOut() {
        var expired = new CompletableFuture<Void>();
        assertFalse(AccurateGradeRepairPlanner.awaitLocalSnapshot(expired, null, 0L));
        assertTrue(expired.isCancelled());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void localCircleWaitTimeoutOnlyCancelsItsOwnSnapshot(boolean parallel) {
        var pending = new CompletableFuture<Void>();
        var failure = assertThrows(net.shiroha233.roadweaver.util.RoadPlanningTimeoutException.class, () ->
                AccurateGradeRepairPlanner.awaitLocalSnapshot(pending, null, TimeUnit.MILLISECONDS.toNanos(1)));
        assertEquals(net.shiroha233.roadweaver.util.RouteFailureScope.Reason.MISSING_INPUT,
                net.shiroha233.roadweaver.util.RouteFailureScope.classify(failure));
        var sibling = CompletableFuture.completedFuture(PATH);
        var batch = CoarsePathTasks.collect(twoPaths(CompletableFuture.failedFuture(failure), sibling),
                180_000L, true, parallel, ignored -> fail());
        assertEquals(Map.of("sibling", PATH), batch.finished());
        assertEquals(Set.of("first"), batch.failed());
        assertFalse(Thread.currentThread().isInterrupted());
        assertTrue(pending.isCancelled());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aRealSnapshotWaitTimeoutOnlyFailsItsOwnRoute(boolean parallel) {
        var snapshot = new CompletableFuture<Void>() {
            @Override public Void get(long timeout, TimeUnit unit) throws TimeoutException {
                throw new TimeoutException("模拟专用快照线程停滞");
            }
        };
        var failure = assertThrows(net.shiroha233.roadweaver.util.RoadPlanningTimeoutException.class,
                () -> net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps.awaitPlanningSnapshot(snapshot));
        assertTrue(snapshot.isCancelled());
        assertEquals(net.shiroha233.roadweaver.util.RouteFailureScope.Reason.MISSING_INPUT,
                net.shiroha233.roadweaver.util.RouteFailureScope.classify(failure));
        var sibling = CompletableFuture.completedFuture(PATH);
        var batch = CoarsePathTasks.collect(twoPaths(CompletableFuture.failedFuture(failure), sibling),
                180_000L, true, parallel, ignored -> fail());
        assertEquals(Map.of("sibling", PATH), batch.finished());
        assertEquals(Set.of("first"), batch.failed());
        assertFalse(Thread.currentThread().isInterrupted());
        assertFalse(sibling.isCancelled());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void ordinaryFailureKeepsCompletedSiblingTasks(boolean parallel) {
        var reason = new java.io.IOException("搜索失败");
        var broken = CompletableFuture.<List<BlockPos>>failedFuture(reason);
        var sibling = CompletableFuture.completedFuture(PATH);
        var batch = CoarsePathTasks.collect(twoPaths(broken, sibling), 180_000L, true, parallel,
                ignored -> fail("本例没有超时"));
        assertEquals(Map.of("sibling", PATH), batch.finished());
        assertTrue(batch.timedOut().isEmpty());
        assertEquals(Set.of("first"), batch.failed());
        assertFalse(sibling.isCancelled());
    }

    @Test void ordinarySearchFailureRestoresItsAcceptedCheckpoint() {
        var edge = new StructureConnection(PATH.getFirst(), PATH.getLast());
        var failure = CompletableFuture.<RouteProfileTendency.Draft<RawPathSearch.Draft>>failedFuture(
                new IllegalStateException("optional coarse retry failed"));
        var batch = CoarsePathTasks.collect(Map.of(edge, failure), 180_000L, true, false, ignored -> {});
        var checkpoint = new CoarseCorridorPlanningAdapter.DraftCheckpoint();
        var draft = new RawPathSearch.Draft(PATH, 6.0D);
        checkpoint.offer(draft, RouteProfileTendency.Tendency.TUNNEL_FIRST);
        var paths = new LinkedHashMap<StructureConnection, List<BlockPos>>();
        var drafts = new LinkedHashMap<StructureConnection, RawPathSearch.Draft>();
        var tendencies = new LinkedHashMap<StructureConnection, RouteProfileTendency.Tendency>();

        CoarseCorridorPlanningAdapter.restoreFailedDrafts(paths, drafts, tendencies, batch.failed(),
                Map.of(edge, checkpoint));

        assertEquals(Set.of(edge), batch.failed());
        assertEquals(Map.of(edge, PATH), paths);
        assertSame(draft, drafts.get(edge));
        assertEquals(Map.of(edge, RouteProfileTendency.Tendency.TUNNEL_FIRST), tendencies);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void interruptedParentCancelsAllSiblingTasks(boolean parallel) throws Exception {
        var pending = new CompletableFuture<List<BlockPos>>(); var sibling = new CompletableFuture<List<BlockPos>>();
        Thread.currentThread().interrupt();
        try {
            assertThrows(CancellationException.class, () -> collect(parallel, pending, sibling));
            assertTrue(Thread.currentThread().isInterrupted());
            assertTrue(pending.isCancelled()); assertTrue(sibling.isCancelled());
        } finally { Thread.interrupted(); }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void startupReplayTimeoutCancelsOneConnectionAndKeepsCompletedPaths(boolean parallel) {
        var first = CompletableFuture.completedFuture(PATH);
        var lastPath = PATH.reversed();
        var last = CompletableFuture.completedFuture(lastPath);
        var slow = immediateTimeout();
        var tasks = new LinkedHashMap<String, Future<List<BlockPos>>>();
        tasks.put("first", first);
        tasks.put("slow", slow);
        tasks.put("last", last);
        var reported = new ArrayList<String>();
        var result = CoarsePathTasks.collectInitialPass(tasks, 180_000L,
                RoadTerrainPlanningPort.InitialSolvePass.REPLAY, parallel, reported::add);
        // 中间的超时取消本路，前后两份可用结果仍进入精采，并保持提交顺序。
        assertEquals(List.of("first", "last"), List.copyOf(result.finished().keySet()));
        assertEquals(Map.of("first", PATH, "last", lastPath), result.finished());
        assertEquals(Set.of("slow"), result.timedOut());
        assertEquals(List.of("slow"), reported);
        assertTrue(slow.isCancelled());
        assertFalse(first.isCancelled());
        assertFalse(last.isCancelled());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void startupCaptureSurvivesFirstConnectionTimeoutBeforeDraftsExist(boolean parallel) {
        var slow = immediateTimeout();
        var sibling = CompletableFuture.completedFuture(PATH);
        var reported = new ArrayList<String>();
        var batch = CoarsePathTasks.collectInitialPass(twoPaths(slow, sibling), 180_000L,
                RoadTerrainPlanningPort.InitialSolvePass.CAPTURE, parallel, reported::add);
        // 第一条连接超时时旧实现提前中止，后面的完整草稿也无法进入正式走廊补扫。
        assertTrue(slow.isCancelled());
        assertFalse(sibling.isCancelled());
        assertEquals(Map.of("sibling", PATH), batch.finished());
        assertEquals(Set.of("first"), batch.timedOut());
        assertEquals(List.of("first"), reported);
        assertFalse(Thread.currentThread().isInterrupted());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void directSearchTimeoutOnlyEndsTheCurrentRoute(boolean wrapped) {
        var edge = new StructureConnection(PATH.getFirst(), PATH.getLast());
        var slow = immediateTimeout();
        try (var scope = RouteFailureScope.open()) {
            var timeout = assertThrows(RoadTerrainPlanningPort.CoarsePathTimeout.class, () ->
                    CoarsePathTasks.collectInitialPass(Map.of(edge, slow), 180_000L,
                            RoadTerrainPlanningPort.InitialSolvePass.NONE, false, ignored -> fail()));
            assertTrue(slow.isCancelled());
            PathMetricsOps.recordDirectPlanningFailure(edge, 4,
                    wrapped ? new CompletionException(timeout) : timeout);
            assertEquals(RouteFailureScope.Reason.DEADLINE, RouteFailureScope.reason(null));
            assertFalse(Thread.currentThread().isInterrupted());
        }
    }

    @Test void directSearchKeepsExternalCancellationAndWorldChanges() {
        var edge = new StructureConnection(PATH.getFirst(), PATH.getLast());
        long epoch = ThreadPoolManager.currentEpoch();
        var timeout = new RoadTerrainPlanningPort.CoarsePathTimeout(180_000L,
                () -> ThreadPoolManager.requireCurrentEpoch(epoch));
        var cancelled = new CancellationException(timeout.getMessage());
        assertSame(cancelled, assertThrows(CancellationException.class, () ->
                PathMetricsOps.recordDirectPlanningFailure(edge, 4, new CompletionException(cancelled))));
        var stale = new RoadTerrainPlanningPort.CoarsePathTimeout(180_000L,
                () -> ThreadPoolManager.requireCurrentEpoch(epoch - 1));
        assertThrows(CancellationException.class, () ->
                PathMetricsOps.recordDirectPlanningFailure(edge, 4, stale));
        Thread.currentThread().interrupt();
        try {
            assertThrows(CancellationException.class, () ->
                    PathMetricsOps.recordDirectPlanningFailure(edge, 4, timeout));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test void nonStartupTimeoutStillReturnsControlToTheRegionRetry() {
        var slow = immediateTimeout();
        var sibling = new CompletableFuture<List<BlockPos>>();
        assertThrows(CancellationException.class, () -> CoarsePathTasks.collectInitialPass(
                twoPaths(slow, sibling), 180_000L, RoadTerrainPlanningPort.InitialSolvePass.NONE,
                false, ignored -> fail("非开局仍由上层处理整轮超时")));
        assertTrue(slow.isCancelled());
        assertTrue(sibling.isCancelled());
    }

    @Test void timedOutReplayKeepsTheMatchingInitialDraftAlongsideRecheckedRoads() {
        var ready = new StructureConnection(PATH.getFirst(), PATH.getLast());
        var cached = new StructureConnection(new BlockPos(64, 62, 64), new BlockPos(80, 63, 64));
        var missing = new StructureConnection(new BlockPos(144, 70, 48), new BlockPos(160, 73, 48));
        var oldDraft = List.of(cached.from(), new BlockPos(72, 63, 64), cached.to());
        var futures = new LinkedHashMap<StructureConnection, Future<List<BlockPos>>>();
        futures.put(cached, immediateTimeout());
        futures.put(ready, CompletableFuture.completedFuture(PATH));
        futures.put(missing, immediateTimeout());
        var batch = CoarsePathTasks.collect(futures, 180_000L, true, false, ignored -> {});
        var handoff = new LinkedHashMap<>(batch.finished());
        var consulted = new ArrayList<StructureConnection>();

        CoarseCorridorPlanningAdapter.restoreTimedOutDrafts(handoff, new LinkedHashMap<>(), batch.timedOut(), Map.of(),
                RoadTerrainPlanningPort.InitialSolvePass.REPLAY, connection -> {
            consulted.add(connection);
            return connection.equals(cached) ? Optional.of(oldDraft) : Optional.empty();
        });

        // 仅超时的边可查回首轮。已复核路线不能被旧稿覆盖，缺稿也不能凭空变成成路。
        assertEquals(List.of(cached, missing), consulted);
        assertEquals(Map.of(ready, PATH, cached, oldDraft), handoff);
    }

    @Test void timeoutKeepsReviewedDryBankAndTheOriginalBridgeAtEqualDeficit() {
        var checkpoint = new CoarseCorridorPlanningAdapter.DraftCheckpoint();
        var bridge = new PlannedRoute(PATH, Collections.nCopies(PATH.size(), PlannedRoute.Mode.BRIDGE));
        var bank = new PlannedRoute(List.of(PATH.getFirst(), PATH.get(1).north(8), PATH.getLast()),
                Collections.nCopies(PATH.size(), PlannedRoute.Mode.ROAD)).withAlternatives(List.of(bridge));
        var tendency = RouteProfileTendency.Tendency.BRIDGE_FIRST;
        checkpoint.offer(new RawPathSearch.Draft(bridge, 0), tendency);
        checkpoint.offer(new RawPathSearch.Draft(bank, 0), tendency, true);
        checkpoint.offer(new RawPathSearch.Draft(bridge, 0), tendency, true);
        var selected = checkpoint.seal().result().path();
        assertSame(bank, selected);
        assertEquals(List.of(bridge), PlannedRoute.alternativesOf(selected));
    }

    @Test void expansionTimeoutHandsOffRecheckedStationsAndTheirTendency() {
        var edge = new StructureConnection(PATH.getFirst(), PATH.getLast());
        var secondPass = List.of(edge.from(), edge.from().offset(2, 0, 1), edge.to());
        var narrow = new LinkedHashMap<StructureConnection, RouteProfileTendency.Draft<RawPathSearch.Draft>>();
        var checkpoint = new CoarseCorridorPlanningAdapter.DraftCheckpoint();
        var expanded = immediateTimeout();
        RouteProfileTendency.evaluate(edge, RouteProfileTendency.Tendency.TUNNEL_FIRST, () -> {
            // 原宽度草稿先完成，再让扩廊的 Future 超时。扩廊倾向不能覆盖上一份草稿。
            checkpoint.offer(new RawPathSearch.Draft(secondPass, 6), RouteProfileTendency.get(edge));
            RouteProfileTendency.set(edge, RouteProfileTendency.Tendency.BRIDGE_FIRST);
            return null;
        });
        var batch = CoarsePathTasks.collectInitialPass(Map.of(edge, expanded), 180_000L,
                RoadTerrainPlanningPort.InitialSolvePass.REPLAY, false, timedOut -> narrow.put(timedOut, checkpoint.seal()));
        var paths = new LinkedHashMap<>(batch.finished());
        var tendencies = new LinkedHashMap<StructureConnection, RouteProfileTendency.Tendency>();
        CoarseCorridorPlanningAdapter.restoreTimedOutDrafts(paths, tendencies, batch.timedOut(), narrow,
                RoadTerrainPlanningPort.InitialSolvePass.REPLAY,
                ignored -> fail("本轮已经有粗稿，不应丢掉它再读首轮存档"));
        assertTrue(expanded.isCancelled());
        assertEquals(Map.of(edge, secondPass), paths);
        assertEquals(Map.of(edge, RouteProfileTendency.Tendency.TUNNEL_FIRST), tendencies);
    }

    @Test void startupTimeoutKeepsACompletedVillageCandidateBeforeAlternativesFinish() throws Exception {
        var config = CoarseSurfacePreferenceTest.config();
        var first = new BoundingBox(8, 64, -16, 31, 96, 16);
        var last = new BoundingBox(64, 64, 8, 96, 140, 40);
        var from = new BlockPos(16, 72, 0);
        var to = new BlockPos(80, 115, 24);
        var fromBoundary = new BlockPos(32, 72, 6);
        var toBoundary = new BlockPos(63, 115, 18);
        var edge = new StructureConnection(from, to);
        var terrain = new CoarseSurfacePreferenceTest.Field((x, z) -> x < 44 ? 72 : 115, false);
        var checkpoint = new CoarseCorridorPlanningAdapter.DraftCheckpoint();
        var startedAlternative = new CountDownLatch(1);
        var finishAlternative = new CountDownLatch(1);
        var planning = ConfigService.get().planning();
        boolean before = planning.coarseHeightAwareEnabled();
        try {
            planning.setCoarseHeightAwareEnabled(false);
            Future<RawPathSearch.Draft> search = workers.submit(() -> RawPathSearch.measure(() ->
                    new VillageLandingSearch(null, edge, config, null, terrain, 8,
                    (a, b, width, level, cache, field, cfg) -> {
                                if (!a.equals(fromBoundary) || !b.equals(toBoundary)) {
                                    startedAlternative.countDown();
                                    await(finishAlternative);
                                    return PathResult.failure();
                                }
                                // 两个村界之间有实测式的突升，首个粗稿有坡度缺口，真实流程必继续比较换口。
                                return PathResult.raw(List.of(a, new BlockPos(40, 72, 9), new BlockPos(48, 115, 12),
                                        new BlockPos(56, 115, 15), b));
                            }, StreamsReflowingCompat.openSession(null))
                    .find(from, to, first, last, p -> CoarseSurfacePreferenceTest.dry(terrain.height(p.getX(), p.getZ())), checkpoint, false)));
            await(startedAlternative);
            for (var pass : List.of(RoadTerrainPlanningPort.InitialSolvePass.CAPTURE,
                    RoadTerrainPlanningPort.InitialSolvePass.REPLAY,
                    RoadTerrainPlanningPort.InitialSolvePass.SUPPLEMENT)) {
                var pending = immediateTimeout();
                var handoff = new LinkedHashMap<StructureConnection, List<BlockPos>>();
                var tendencies = new LinkedHashMap<StructureConnection, RouteProfileTendency.Tendency>();
                var snapshot = new LinkedHashMap<StructureConnection, RouteProfileTendency.Draft<RawPathSearch.Draft>>();
                var batch = CoarsePathTasks.collectInitialPass(Map.of(edge, pending), 180_000L, pass, false,
                        timedOut -> snapshot.put(timedOut, checkpoint.seal()));
                CoarseCorridorPlanningAdapter.restoreTimedOutDrafts(handoff, tendencies, batch.timedOut(), snapshot,
                        pass, pass == RoadTerrainPlanningPort.InitialSolvePass.REPLAY
                                ? ignored -> fail("复核当前轮选中的草稿应优先交接") : null);
                assertTrue(pending.isCancelled());
                var route = assertInstanceOf(PlannedRoute.class, handoff.get(edge));
                assertEquals(fromBoundary, route.getFirst());
                assertEquals(toBoundary, route.getLast());
                assertTrue(route.size() >= 5);
                assertTrue(snapshot.get(edge).result().deficit() > 0);
                assertTrue(java.util.stream.IntStream.range(0, route.size())
                        .anyMatch(i -> route.modeAt(i) == PlannedRoute.Mode.TUNNEL));
                assertEquals(snapshot.get(edge).tendency(), tendencies.get(edge));
                // 模拟超时后仍提交的更优候选，协调线程此前封存的草稿与倾向必须成对保持。
                checkpoint.offer(new RawPathSearch.Draft(PATH, 0.0D), RouteProfileTendency.Tendency.BRIDGE_FIRST);
                assertSame(route, checkpoint.seal().result().path());
                assertEquals(tendencies.get(edge), checkpoint.seal().tendency());
            }
            finishAlternative.countDown();
            assertNotNull(search.get(5, TimeUnit.SECONDS).path());
        } finally {
            finishAlternative.countDown();
            planning.setCoarseHeightAwareEnabled(before);
            RouteProfileTendency.clear(edge);
        }
    }

    @Test void startupAttachmentTimeoutDoesNotAbortOtherBranchesOrConsumeReplay() {
        var session = new TerrainSamplingSession(net.shiroha233.roadweaver.config.sub.TerrainSamplingMode.COARSE_CORRIDOR);
        var captured = session.initialBand(RoadTerrainPlanningPort.InitialSolvePass.CAPTURE);
        var slow = immediateTimeout();
        var ready = CompletableFuture.completedFuture(PATH);
        var reported = new ArrayList<String>();
        var pass = RoadTerrainPlanningPort.InitialSolvePass.SUPPLEMENT;
        var batch = CoarsePathTasks.collectInitialPass(twoPaths(slow, ready), 180_000L, pass, true, reported::add);
        // 实机借道时一个接点未完成，其它接点仍须交给规划终验。
        assertEquals(Map.of("sibling", PATH), batch.finished());
        assertEquals(Set.of("first"), batch.timedOut());
        assertEquals(List.of("first"), reported);
        assertTrue(slow.isCancelled());
        assertFalse(ready.isCancelled());
        assertFalse(Thread.currentThread().isInterrupted());
        assertNull(session.initialBand(pass));
        assertSame(captured, session.initialBand(RoadTerrainPlanningPort.InitialSolvePass.REPLAY));
    }

    @Test void unselectedSearchCannotOverwritePublishedTendency() throws Exception {
        var connection = new StructureConnection(PATH.getFirst(), PATH.getLast());
        RouteProfileTendency.set(connection, RouteProfileTendency.Tendency.BRIDGE_FIRST);
        try {
            var draft = workers.submit(() -> RouteProfileTendency.evaluate(connection, () -> {
                RouteProfileTendency.set(connection, RouteProfileTendency.Tendency.TUNNEL_FIRST);
                return RouteProfileTendency.get(connection);
            })).get(3, TimeUnit.SECONDS);
            assertEquals(RouteProfileTendency.Tendency.TUNNEL_FIRST, draft.result());
            assertEquals(RouteProfileTendency.Tendency.TUNNEL_FIRST, draft.tendency());
            // 即使迟到的搜索已经完成，只有协调器采纳它才会改变精采倾向。
            assertEquals(RouteProfileTendency.Tendency.BRIDGE_FIRST, RouteProfileTendency.get(connection));
        } finally {
            RouteProfileTendency.clear(connection);
        }
    }

    private static CompletableFuture<List<BlockPos>> immediateTimeout() {
        return new CompletableFuture<>() {
            @Override public List<BlockPos> get(long timeout, TimeUnit unit) throws TimeoutException {
                // 模拟真实的 Future 搜索超时，无需为守卫实际等待 180 秒。
                throw new TimeoutException("deliberately unfinished search");
            }
        };
    }

    private static void collect(boolean parallel, Future<List<BlockPos>> first, Future<List<BlockPos>> sibling) {
        // 开局允许单路超时，但线程取消和异常仍必须结束全批。
        CoarsePathTasks.collect(twoPaths(first, sibling), 180_000L, true, parallel, ignored -> fail("假超时"));
    }

    private static Map<String, Future<List<BlockPos>>> twoPaths(Future<List<BlockPos>> first, Future<List<BlockPos>> sibling) {
        var paths = new LinkedHashMap<String, Future<List<BlockPos>>>();
        paths.put("first", first);
        paths.put("sibling", sibling);
        return paths;
    }

    private static void awaitPark(Thread thread) {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < until) {
            if (thread.getState() == Thread.State.TIMED_WAITING && Arrays.stream(thread.getStackTrace())
                    .anyMatch(frame -> frame.getClassName().equals(RuntimeLoadPolicy.class.getName()))) return;
            Thread.yield();
        }
        fail("子任务未进入实际预算等待: " + thread.getState());
    }
    private static void await(CountDownLatch latch) {
        try { assertTrue(latch.await(5, TimeUnit.SECONDS)); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new CancellationException("fixture interrupted"); }
    }
    private static AtomicInteger active() throws Exception {
        Field field = RuntimeLoadPolicy.class.getDeclaredField("ACTIVE_COARSE_UNITS");
        field.setAccessible(true); return (AtomicInteger) field.get(null);
    }
    private static void expirePause() throws Exception {
        for (String name : List.of("NEXT_REFRESH", "NEXT_COORDINATOR_REFRESH", "RECOVERY_UNTIL")) {
            Field field = RuntimeLoadPolicy.class.getDeclaredField(name); field.setAccessible(true); ((AtomicLong) field.get(null)).set(0);
        }
    }
    private static <T> T withRole(ThreadPoolManager.TaskRole role, Callable<T> action) throws Exception {
        Field field = ThreadPoolManager.class.getDeclaredField("CURRENT_ROLE"); field.setAccessible(true);
        @SuppressWarnings("unchecked") var local = (ThreadLocal<ThreadPoolManager.TaskRole>) field.get(null);
        var saved = local.get(); local.set(role);
        try { return action.call(); } finally { local.set(saved); }
    }
}
