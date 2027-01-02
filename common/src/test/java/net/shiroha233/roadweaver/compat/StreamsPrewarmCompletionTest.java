/* 文件职责：复现真实预热协调器的即时失败、入表后失败、拒绝和代次取消。 */
package net.shiroha233.roadweaver.compat;

import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 注入执行器控制完成相对入表的先后，不靠多跑几次碰竞争窗口。 */
class StreamsPrewarmCompletionTest {
    @Test @org.junit.jupiter.api.Timeout(5)
    void chunkyWaitsForTheActualPlateWithoutBlockingSubmission() throws Exception {
        var release = new CompletableFuture<Void>();
        var access = new StreamsPlanAccess() {
            public Object open(net.minecraft.server.level.ServerLevel level) { throw new AssertionError(); }
            public StreamsReflowingCompat.RiverColumn column(Object session, int x, int z) { throw new AssertionError(); }
            public StreamsReflowingCompat.LakeColumn lake(Object session, int x, int z) { throw new AssertionError(); }
            public List<?> platesNear(Object session, double x, double z, double radius) { return List.of("慢板块"); }
            public void prewarm(Object session, Object plate) { release.join(); }
        };
        var constructor = StreamsReflowingCompat.SamplingSession.class
                .getDeclaredConstructor(StreamsPlanAccess.class, Object.class, boolean.class);
        constructor.setAccessible(true);
        var session = constructor.newInstance(access, new Object(), false);
        try {
            var points = List.of(net.minecraft.core.BlockPos.ZERO);
            var progress = new AtomicInteger();
            var pending = session.scheduleRequired(points, "chunky-corridor", progress::set);
            assertFalse(pending.isDone());
            assertEquals(0, progress.get());
            var shared = session.scheduleRequired(points, "chunky-village", null);
            assertFalse(shared.isDone());
            release.complete(null);
            CompletableFuture.allOf(pending, shared).get();
            assertEquals(100, progress.get());
            assertThrows(CompletionException.class, () ->
                    StreamsSamplingFixture.failedSession().scheduleRequired(points, "chunky-corridor", null));
        } finally {
            release.complete(null);
            StreamsReflowingCompat.clearPrewarmState();
        }
    }

    @Test void onlyFailedRequiredSessionsPreventReadiness() {
        var positions = List.of(net.minecraft.core.BlockPos.ZERO);
        var disabled = StreamsReflowingCompat.openSession(null);
        var failed = StreamsSamplingFixture.failedSession();
        assertDoesNotThrow(() -> disabled.prewarmStrict(positions, "无河流"));
        assertDoesNotThrow(() -> failed.prewarmStrict(List.of(), "空区域"));
        assertDoesNotThrow(() -> failed.prewarm(positions));
        for (String scope : List.of("initial-global", "chunky-region-2,3")) {
            var failure = assertThrows(CompletionException.class, () -> failed.prewarmStrict(positions, scope));
            assertInstanceOf(IllegalStateException.class, failure.getCause());
            assertTrue(failure.getCause().getMessage().contains(scope));
        }
    }

    @Test void sessionQueriesEachColumnOnceBeforeSchedulingAndRetriesOnTheNextCall() throws Exception {
        var queries = new ArrayList<String>();
        var builds = new AtomicInteger();
        var failNext = new java.util.concurrent.atomic.AtomicBoolean();
        var access = new StreamsPlanAccess() {
            public Object open(net.minecraft.server.level.ServerLevel level) { return null; }
            public StreamsReflowingCompat.RiverColumn column(Object session, int x, int z) { throw new AssertionError(); }
            public StreamsReflowingCompat.LakeColumn lake(Object session, int x, int z) { throw new AssertionError(); }
            public List<?> platesNear(Object session, double x, double z, double radius) {
                assertEquals(64.0D, radius, "去重不改变预热邻域");
                queries.add((int) x + "," + (int) z);
                if (failNext.compareAndSet(true, false)) throw new IllegalStateException("邻板查询暂时失败");
                return List.of("共享板块");
            }
            public void prewarm(Object session, Object plate) { builds.incrementAndGet(); }
        };
        var constructor = StreamsReflowingCompat.SamplingSession.class
                .getDeclaredConstructor(StreamsPlanAccess.class, Object.class, boolean.class);
        constructor.setAccessible(true);
        var session = constructor.newInstance(access, new Object(), false);
        var logField = StreamsReflowingCompat.class.getDeclaredField("FAILURE_LOGGED");
        logField.setAccessible(true);
        var logged = (java.util.concurrent.atomic.AtomicBoolean) logField.get(null);
        boolean previousLogged = logged.get();
        var positions = java.util.Arrays.asList(new net.minecraft.core.BlockPos(1, 64, -2), null,
                new net.minecraft.core.BlockPos(1, 100, -2), new net.minecraft.core.BlockPos(-2, 64, 1),
                new net.minecraft.core.BlockPos(1, 64, -2));
        try {
            session.prewarm(positions);
            assertEquals(List.of("1,-2", "-2,1"), queries);
            assertEquals(1, builds.get(), "全部邻板查询结束后仍等待共享板块构建完成");
            session.prewarm(positions);
            assertEquals(List.of("1,-2", "-2,1", "1,-2", "-2,1"), queries,
                    "仅对单次输入去重，后续调用仍可复查与重试");
            assertEquals(1, builds.get(), "成功的板块构建继续按原代次共享");
            failNext.set(true);
            var failed = assertThrows(CompletionException.class, () -> session.prewarmStrict(positions, "去重回归"));
            assertInstanceOf(IllegalStateException.class, failed.getCause());
            assertDoesNotThrow(() -> session.prewarmStrict(positions, "去重回归重试"));
            assertEquals(7, queries.size(), "失败只查询首列，重试仍完整查询两个不同的列");
            assertEquals(1, builds.get());
        } finally {
            StreamsReflowingCompat.clearPrewarmState();
            logged.set(previousLogged);
        }
    }

    @Test void immediateFailureIsEvictedAfterInsertionAndCanRetry() {
        var builds = new AtomicInteger();
        var coordinator = create(Runnable::run, builds, true, generation());
        var first = schedule(coordinator).getFirst();
        assertTrue(first.isCompletedExceptionally());
        var retry = schedule(coordinator).getFirst();
        assertNotSame(first, retry);
        assertDoesNotThrow(retry::join);
        assertSame(retry, schedule(coordinator).getFirst(), "成功仍共享，不重做构建");
        assertEquals(2, builds.get());
    }

    @Test void queuedFailureIsSharedWhilePendingThenEvicted() {
        var tasks = new ArrayList<Runnable>();
        var builds = new AtomicInteger();
        var coordinator = create(tasks::add, builds, true, generation());
        var first = schedule(coordinator).getFirst();
        assertSame(first, schedule(coordinator).getFirst());
        assertEquals(1, tasks.size());
        tasks.removeFirst().run();
        assertTrue(first.isCompletedExceptionally());
        var retry = schedule(coordinator).getFirst();
        assertNotSame(first, retry);
        assertFalse(retry.isDone());
        tasks.removeFirst().run();
        assertDoesNotThrow(retry::join);
        assertEquals(2, builds.get());
    }

    @Test void rejectedSubmissionDoesNotPoisonNextAttempt() {
        var attempts = new AtomicInteger();
        var builds = new AtomicInteger();
        var coordinator = create(task -> {
            if (attempts.incrementAndGet() == 1) throw new RejectedExecutionException("队列拒绝");
            task.run();
        }, builds, false, generation());
        assertThrows(RejectedExecutionException.class, () -> schedule(coordinator));
        assertDoesNotThrow(schedule(coordinator).getFirst()::join);
        assertEquals(2, attempts.get());
        assertEquals(1, builds.get());
    }

    private static CompletableFuture<Void> scheduleAhead(Object coordinator, List<?> plates, int lanes) throws Exception {
        var ahead = coordinator.getClass().getDeclaredMethod("scheduleAhead", Iterable.class, int.class);
        ahead.setAccessible(true);
        var submitted = (List<?>) ahead.invoke(coordinator, plates, lanes);
        return CompletableFuture.allOf(submitted.toArray(CompletableFuture[]::new));
    }

    @Test void speculativePlatesLeaveQueryCapacityAndStrictRequestsCanOvertakeThem() throws Exception {
        var tasks = new ArrayList<Runnable>();
        var built = new ArrayList<Object>();
        var coordinator = create(tasks::add, built::add, generation());
        var workers = StreamsReflowingCompat.class.getDeclaredField("PREWARM_WORKERS");
        workers.setAccessible(true);
        int lanes = workers.getInt(null) / 2;
        var candidates = java.util.stream.IntStream.range(0, 12).boxed().toList();
        var barrier = scheduleAhead(coordinator, candidates, lanes);
        var waitingForExisting = scheduleAhead(coordinator, List.of(0), lanes);
        assertFalse(barrier.isDone());
        assertFalse(waitingForExisting.isDone());
        int initial = tasks.size();
        assertTrue(initial >= 1 && initial <= 4);
        var now = schedule(coordinator, List.of(0, 11));
        assertEquals(initial + 1, tasks.size(), "第一个板块已提交，最后一个可以提前认领");
        tasks.removeLast().run();
        assertTrue(now.getLast().isDone());
        assertFalse(barrier.isDone(), "末板被提前领走，也要等其余沿线河网完成");
        assertFalse(now.getFirst().isDone());
        while (!tasks.isEmpty()) {
            tasks.removeFirst().run();
            assertTrue(tasks.size() <= initial);
        }
        assertTrue(now.getFirst().isDone());
        assertDoesNotThrow(barrier::join);
        assertDoesNotThrow(waitingForExisting::join);
        assertEquals(candidates.size(), built.size());
        assertTrue(built.containsAll(candidates), "已抢先完成的真实请求必须复用");
        var stale = create(tasks::add, built::add, generation() - 1);
        scheduleAhead(stale, candidates, lanes);
        assertTrue(tasks.isEmpty(), "暂停前的提示任务不能跨代提交");
    }

    @Test void gameplayPrewarmSharesOneLaneAcrossBatchesAndReportsQueuedFailures() throws Exception {
        var tasks = new ArrayList<Runnable>();
        var built = new ArrayList<Object>();
        var coordinator = create(tasks::add, plate -> {
            built.add(plate);
            if (plate.equals(4)) throw new IllegalStateException("模拟建板失败");
        }, generation());
        var first = scheduleAhead(coordinator, List.of(1, 2, 3), 1);
        var second = scheduleAhead(coordinator, List.of(2, 4, 5), 1);
        while (!tasks.isEmpty()) {
            assertEquals(1, tasks.size());
            tasks.removeFirst().run();
        }
        assertEquals(List.of(1, 2, 3, 4, 5), built);
        assertTrue(first.isDone());
        assertTrue(second.isCompletedExceptionally());
        assertThrows(CompletionException.class, () -> StreamsReflowingCompat.awaitPrewarm(second, true, 100));
    }

    @Test void cancellationAndObsoleteGenerationDoNotBuildOrRemoveFreshEntry() throws Exception {
        var tasks = new ArrayList<Runnable>();
        var builds = new AtomicInteger();
        var coordinator = create(tasks::add, builds, false, generation());
        var old = schedule(coordinator).getFirst();
        var clear = coordinator.getClass().getDeclaredMethod("clear");
        clear.setAccessible(true);
        clear.invoke(coordinator);
        assertTrue(old.isCancelled());
        var fresh = schedule(coordinator).getFirst();
        tasks.removeFirst().run();
        tasks.removeFirst().run();
        assertDoesNotThrow(fresh::join);
        assertSame(fresh, schedule(coordinator).getFirst());
        assertEquals(1, builds.get());
        var obsolete = create(Runnable::run, builds, false, generation() - 1);
        assertDoesNotThrow(schedule(obsolete).getFirst()::join);
        assertEquals(1, builds.get(), "旧代次不得进入提供方");
    }

    private static long generation() {
        try {
            var field = StreamsReflowingCompat.class.getDeclaredField("PREWARM_GENERATION");
            field.setAccessible(true);
            return ((AtomicLong) field.get(null)).get();
        } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
    }

    private static Object create(Executor executor, AtomicInteger builds, boolean failFirst, long generation) {
        return create(executor, plate -> {
            assertEquals("板块", plate);
            if (builds.incrementAndGet() == 1 && failFirst) throw new IllegalStateException("首次构建失败");
        }, generation);
    }

    private static Object create(Executor executor, java.util.function.Consumer<Object> build, long generation) {
        var access = new StreamsPlanAccess() {
            public Object open(net.minecraft.server.level.ServerLevel level) { return null; }
            public StreamsReflowingCompat.RiverColumn column(Object session, int x, int z) { throw new AssertionError(); }
            public StreamsReflowingCompat.LakeColumn lake(Object session, int x, int z) { throw new AssertionError(); }
            public List<?> platesNear(Object session, double x, double z, double radius) { throw new AssertionError(); }
            public void prewarm(Object session, Object plate) {
                build.accept(plate);
            }
        };
        try {
            var type = Class.forName(StreamsReflowingCompat.class.getName() + "$PrewarmCoordinator");
            var constructor = type.getDeclaredConstructor(StreamsPlanAccess.class, Object.class, long.class, Executor.class);
            constructor.setAccessible(true);
            return constructor.newInstance(access, new Object(), generation, executor);
        } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
    }

    private static List<CompletableFuture<Void>> schedule(Object coordinator) {
        return schedule(coordinator, List.of("板块"));
    }

    @SuppressWarnings("unchecked")
    private static List<CompletableFuture<Void>> schedule(Object coordinator, List<?> plates) {
        try {
            var method = coordinator.getClass().getDeclaredMethod("schedule", Iterable.class);
            method.setAccessible(true);
            return (List<CompletableFuture<Void>>) method.invoke(coordinator, plates);
        } catch (InvocationTargetException failure) {
            if (failure.getCause() instanceof RuntimeException runtime) throw runtime;
            throw new AssertionError(failure.getCause());
        } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
    }
}
