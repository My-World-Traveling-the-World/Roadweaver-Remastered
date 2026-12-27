package net.shiroha233.roadweaver.worldgen.road;

import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Function;
import java.util.function.Supplier;
import net.minecraft.world.level.ChunkPos;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.construction.BuildFrame;
import net.shiroha233.roadweaver.pathlogic.construction.BridgeApproachVolumes;
import net.shiroha233.roadweaver.persistence.chunk.RoadFingerprint;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 控制后台执行次序，核验前台不编译、版本不串用、队列满或取消后仍保留施工资格。 */
class RoadConstructionPrewarmTest {
    @Test
    void firstPlansCoverSpawnEvenWhenDistantKeysArriveFirst() {
        var spawn = new ChunkPos(-12, 42);
        var keys = new java.util.ArrayList<Long>();
        for (int i = 100; i >= 0; i--) keys.add(ChunkPos.asLong(spawn.x + i, spawn.z));
        keys.add(spawn.toLong());
        keys.add(ChunkPos.asLong(spawn.x - 1, spawn.z));
        var nearby = RoadConstructionPrewarm.nearest(keys, spawn);
        assertEquals(8, nearby.size());
        assertEquals(spawn.toLong(), nearby.getFirst());
        assertEquals(ChunkPos.asLong(spawn.x + 6, spawn.z), nearby.getLast());
        assertEquals(nearby, RoadConstructionPrewarm.nearest(keys.reversed(), spawn));
        assertEquals(103, keys.size());
    }

    private static final ChunkPos CHUNK = new ChunkPos(0, 0);
    private static final RoadWorldgenPlanCache.PlanConfig CONFIG = new RoadWorldgenPlanCache.PlanConfig(4, true);
    private static final RoadWorldgenPlanCache.Compiler EMPTY =
            (chunk, config, revision) -> RoadChunkPlan.empty(chunk, config.clearHeight(), revision);
    private static final java.util.Map<String, Thread> INITIALIZED_ON = new java.util.concurrent.ConcurrentHashMap<>();

    @Test void preparedBridgeKeepsPerChunkHeightsAndRebuildsAfterConfigOrProfileChanges() {
        var base = CompilePreparationTest.rangeRoad(512, false);
        var stations = base.roadSegmentList();
        var span = new RoadSpan(stations.get(3).middlePos(), stations.get(99).middlePos(), SpanType.BRIDGE);
        var road = new RoadData(5, 0, List.of(), List.of(), stations, List.of(span), base.targetY(), 1, 2);
        var config = new ModConfig();
        config.bridge().setMaxLengthBlocks(0);
        config.roadAppearance().setRoadClearHeight(3);
        var plan = RoadChunkPlanCompiler.compile(new ChunkPos(-8, -2), List.of(road), false, 3, 1);
        RoadWorldgenPlanCache.prepareInputs(plan, config);
        var slice = plan.slices().getFirst();
        assertSame(road, slice.road());
        var frame = BuildFrame.of(slice.fingerprint(), stations, road.spans(), config);
        var geometry = RoadSliceConstruction.PreparedGeometry.of(road, frame, config);
        var line = geometry.bridge().getLine(25);
        assertNotNull(line);
        var copy = geometry.copyProfile();
        copy[25] = 900;
        var next = RoadSliceConstruction.PreparedGeometry.of(road, frame, config.snapshot());
        assertSame(line, next.bridge().getLine(25));
        assertSame(geometry.profile(), next.profile(), "相同定稿在各区块共享只读高程");
        assertSame(frame.isBridge(), BuildFrame.of(slice.fingerprint(), stations, road.spans(), config).isBridge());
        assertEquals(64, next.copyProfile()[25], "一个区块的高度修正不得污染邻块");
        var shoulder = stations.getFirst().middlePos().above(5);
        assertFalse(line.isApproachVolume(shoulder));
        config.roadAppearance().setRoadClearHeight(6);
        var changed = RoadSliceConstruction.PreparedGeometry.of(road, frame, config);
        assertTrue(changed.bridge().getLine(25).isApproachVolume(shoulder));
        assertFalse(line.isApproachVolume(shoulder));
        var raised = new RoadData(5, 0, List.of(), List.of(), stations, List.of(span),
                java.util.Collections.nCopies(stations.size(), 82), 1, 2);
        var higher = RoadSliceConstruction.PreparedGeometry.of(raised, frame, config);
        assertEquals(82, higher.copyProfile()[25]);
        assertFalse(higher.bridge().getLine(25).isApproachVolume(shoulder));
        config.bridge().setMaxLengthBlocks(10);
        var shorter = BuildFrame.of(slice.fingerprint(), stations, road.spans(), config);
        assertNull(RoadSliceConstruction.PreparedGeometry.of(road, shorter, config).bridge().getLine(25));
    }

    @Test void concurrentChunksShareOneGeometryWhileAnotherRoadKeepsPreparing() throws Exception {
        var road = bridgeRoad();
        var config = new ModConfig();
        config.bridge().setMaxLengthBlocks(0);
        var frame = BuildFrame.of(RoadFingerprint.compute(road), road.roadSegmentList(), road.spans(), config);
        int callers = 8;
        var threads = new AtomicReferenceArray<Thread>(callers);
        var start = new CountDownLatch(1);
        var results = new java.util.ArrayList<java.util.concurrent.Future<RoadSliceConstruction.PreparedGeometry>>();
        int constructors;
        try (var workers = Executors.newFixedThreadPool(callers);
             var independent = Executors.newSingleThreadExecutor()) {
            synchronized (approachCacheLock()) {
                for (int i = 0; i < callers; i++) {
                    int index = i;
                    results.add(workers.submit(() -> {
                        threads.set(index, Thread.currentThread());
                        await(start);
                        return RoadSliceConstruction.PreparedGeometry.of(road, frame, config);
                    }));
                }
                start.countDown();
                awaitGeometryBlocked(threads);
                constructors = activeGeometryConstructors(threads);

                var other = CompilePreparationTest.rangeRoad(128, false);
                var otherFrame = BuildFrame.of(RoadFingerprint.compute(other),
                        other.roadSegmentList(), other.spans(), config);
                var ready = independent.submit(() ->
                        RoadSliceConstruction.PreparedGeometry.of(other, otherFrame, config)).get(5, TimeUnit.SECONDS);
                assertArrayEquals(other.targetY().stream().mapToInt(Integer::intValue).toArray(), ready.copyProfile(),
                        "同路冷准备暂停期间，无桥的其他道路仍应独立完成");
            }
            var geometries = new java.util.ArrayList<RoadSliceConstruction.PreparedGeometry>();
            for (var result : results) {
                geometries.add(result.get(10, TimeUnit.SECONDS));
            }
            var profiles = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<int[], Boolean>());
            for (var geometry : geometries) {
                profiles.add(geometry.profile());
            }
            System.out.printf("GEOMETRY_CONCURRENCY callers=%d activeConstructors=%d uniqueProfiles=%d%n",
                    callers, constructors, profiles.size());
            assertEquals(1, constructors, "同一道路的整路高程和桥线只允许一个线程构造");
            assertEquals(1, profiles.size());
            var first = geometries.getFirst();
            for (var geometry : geometries) {
                assertSame(first, geometry);
                assertSame(first.bridge().getLine(25), geometry.bridge().getLine(25));
                assertArrayEquals(road.targetY().stream().mapToInt(Integer::intValue).toArray(), geometry.copyProfile());
            }
        }
    }

    @Test void overlappingGeometrySettingsKeepTheirOwnBridgeApproachVolumes() throws Exception {
        var road = bridgeRoad();
        var lower = new ModConfig();
        lower.bridge().setMaxLengthBlocks(0);
        lower.roadAppearance().setRoadClearHeight(3);
        var higher = lower.snapshot();
        higher.roadAppearance().setRoadClearHeight(6);
        var frame = BuildFrame.of(RoadFingerprint.compute(road), road.roadSegmentList(), road.spans(), lower);
        var threads = new AtomicReferenceArray<Thread>(2);
        java.util.concurrent.Future<RoadSliceConstruction.PreparedGeometry> low;
        java.util.concurrent.Future<RoadSliceConstruction.PreparedGeometry> high;
        try (var workers = Executors.newFixedThreadPool(2)) {
            synchronized (approachCacheLock()) {
                low = workers.submit(() -> {
                    threads.set(0, Thread.currentThread());
                    return RoadSliceConstruction.PreparedGeometry.of(road, frame, lower);
                });
                high = workers.submit(() -> {
                    threads.set(1, Thread.currentThread());
                    return RoadSliceConstruction.PreparedGeometry.of(road, frame, higher);
                });
                awaitGeometryBlocked(threads);
            }
            var lowGeometry = low.get(10, TimeUnit.SECONDS);
            var highGeometry = high.get(10, TimeUnit.SECONDS);
            var shoulder = road.roadSegmentList().getFirst().middlePos().above(5);
            assertFalse(lowGeometry.bridge().getLine(25).isApproachVolume(shoulder));
            assertTrue(highGeometry.bridge().getLine(25).isApproachVolume(shoulder));
            assertNotSame(lowGeometry, highGeometry);
            assertArrayEquals(lowGeometry.copyProfile(), highGeometry.copyProfile());
            var restored = RoadSliceConstruction.PreparedGeometry.of(road, frame, lower);
            assertFalse(restored.bridge().getLine(25).isApproachVolume(shoulder));
            assertSame(restored, RoadSliceConstruction.PreparedGeometry.of(road, frame, lower.snapshot()));
        }
    }

    @Test void failedGeometryConstructionPreservesThePreviousEntryAndRemainsRetryable() {
        var road = bridgeRoad();
        var config = new ModConfig();
        config.bridge().setMaxLengthBlocks(0);
        var frame = BuildFrame.of(RoadFingerprint.compute(road), road.roadSegmentList(), road.spans(), config);
        var geometry = RoadSliceConstruction.PreparedGeometry.of(road, frame, config);
        var incomplete = new BuildFrame.Frames(frame.middlePositions(), new boolean[0], frame.mergedRanges(),
                frame.skipSegments(), frame.stationSpacing());

        assertThrows(ArrayIndexOutOfBoundsException.class,
                () -> RoadSliceConstruction.PreparedGeometry.of(road, incomplete, config));
        assertSame(geometry, RoadSliceConstruction.PreparedGeometry.of(road, frame, config));

        var cold = bridgeRoad();
        assertThrows(ArrayIndexOutOfBoundsException.class,
                () -> RoadSliceConstruction.PreparedGeometry.of(cold, incomplete, config));
        var recovered = RoadSliceConstruction.PreparedGeometry.of(cold, frame, config);
        assertArrayEquals(geometry.copyProfile(), recovered.copyProfile());
        assertSame(recovered, RoadSliceConstruction.PreparedGeometry.of(cold, frame, config));
    }

    private static RoadData bridgeRoad() {
        var base = CompilePreparationTest.rangeRoad(512, false);
        var stations = base.roadSegmentList();
        var span = new RoadSpan(stations.get(3).middlePos(), stations.get(99).middlePos(), SpanType.BRIDGE);
        return new RoadData(5, 0, List.of(), List.of(), stations, List.of(span), base.targetY(), 1, 2);
    }

    private static Object approachCacheLock() throws ReflectiveOperationException {
        var field = BridgeApproachVolumes.class.getDeclaredField("CACHE");
        field.setAccessible(true);
        return field.get(null);
    }

    /** 暂停真实桥头缓存读取，让所有冷调用都停在构造或同路认领处，无须用耗时猜交错。 */
    private static void awaitGeometryBlocked(AtomicReferenceArray<Thread> threads) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            boolean blocked = true;
            for (int i = 0; i < threads.length(); i++) {
                var thread = threads.get(i);
                blocked &= thread != null && thread.getState() == Thread.State.BLOCKED
                        && java.util.Arrays.stream(thread.getStackTrace()).anyMatch(element ->
                                element.getClassName().equals(RoadSliceConstruction.PreparedGeometry.class.getName())
                                        && element.getMethodName().equals("of"));
            }
            if (blocked) {
                return;
            }
            java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        fail("等待真实道路几何构造进入受控暂停点超时");
    }

    private static int activeGeometryConstructors(AtomicReferenceArray<Thread> threads) {
        int constructors = 0;
        for (int i = 0; i < threads.length(); i++) {
            if (java.util.Arrays.stream(threads.get(i).getStackTrace()).anyMatch(element ->
                    element.getClassName().equals(RoadSliceConstruction.PreparedGeometry.class.getName())
                            && element.getMethodName().equals("<init>"))) {
                constructors++;
            }
        }
        return constructors;
    }

    @Test void preparationRunsRootAndNestedStaticInitializersOnTheWorkerExactlyOnce() throws Exception {
        assertTrue(INITIALIZED_ON.isEmpty());
        try (var worker = Executors.newSingleThreadExecutor()) {
            Thread expected = worker.submit(Thread::currentThread).get(5, TimeUnit.SECONDS);
            worker.submit(() -> {
                var visited = new java.util.HashSet<Class<?>>();
                RoadConstructionPrewarm.resolve(ColdConstructionType.class, visited);
                RoadConstructionPrewarm.resolve(ColdConstructionType.class, visited);
            }).get(5, TimeUnit.SECONDS);
            assertEquals(java.util.Map.of("root", expected, "nested", expected), INITIALIZED_ON,
                    "只解析签名会把静态初始化留给首站，嵌套类型也必须由预备线程完成");
        }
    }

    @Test void coldReadReturnsWithoutCompilingAndRepeatedReadsSharePreparation() {
        var queued = new QueuedWork();
        var session = new RoadWorldgenPlanCache.Session(new RoadConstructionPrewarm(queued));
        var calls = new AtomicInteger();
        var prepared = new AtomicInteger();
        RoadWorldgenPlanCache.Compiler compiler = (chunk, config, revision) -> {
            calls.incrementAndGet();
            return EMPTY.compile(chunk, config, revision);
        };
        for (int i = 0; i < 5; i++) {
            assertNull(session.prepared(CHUNK, CONFIG, compiler, () -> 0, () -> true,
                    plan -> prepared.incrementAndGet()));
        }
        assertEquals(0, calls.get(), "前台冷读不能执行编译正文");
        assertEquals(1, queued.jobs.size(), "同区块只准备一次");
        queued.runNext();
        var result = session.prepared(CHUNK, CONFIG, compiler, () -> 0, () -> true,
                plan -> fail("热计划不应重复准备"));
        assertNotNull(result);
        assertTrue(result.isAvailable());
        assertEquals(1, calls.get());
        assertEquals(1, prepared.get());
        assertTrue(queued.jobs.isEmpty());
    }

    @Test void foregroundDoesNotWaitForSlowPreparationOrConsumeItsPartialResult() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var worker = Executors.newSingleThreadExecutor()) {
            var prewarm = new RoadConstructionPrewarm(action -> CompletableFuture.supplyAsync(action, worker));
            var session = new RoadWorldgenPlanCache.Session(prewarm);
            try {
                assertNull(session.prepared(CHUNK, CONFIG, EMPTY, () -> 0, () -> true, plan -> {
                    entered.countDown();
                    await(release);
                }));
                await(entered);
                assertNotNull(session.peek(CHUNK, CONFIG), "后台编译已完成，纯输入准备仍被闩锁暂停");
                // 独立前台线程必须在释放后台闩锁前拿到延后结果。
                try (var foreground = Executors.newSingleThreadExecutor()) {
                    assertNull(foreground.submit(() -> session.prepared(CHUNK, CONFIG, EMPTY, () -> 0,
                            () -> true, plan -> fail("不应重复准备"))).get(5, TimeUnit.SECONDS));
                    var other = new ChunkPos(8, 0);
                    assertNull(foreground.submit(() -> session.prepared(other, CONFIG, EMPTY, () -> 0,
                            () -> true, plan -> {})).get(5, TimeUnit.SECONDS));
                    assertTrue(prewarm.pending(other), "其他区块可继续提交预备");
                }
            } finally {
                release.countDown();
                prewarm.close();
            }
        }
    }

    @Test void invalidationDuringPreparationCannotPublishOldRevision() {
        var queued = new QueuedWork();
        var session = new RoadWorldgenPlanCache.Session(new RoadConstructionPrewarm(queued));
        var calls = new AtomicInteger();
        var preparedRevision = new java.util.concurrent.atomic.AtomicLong(-1);
        RoadWorldgenPlanCache.Compiler compiler = (chunk, config, revision) -> {
            if (calls.incrementAndGet() == 1) session.invalidate(List.of(CHUNK.toLong()));
            return EMPTY.compile(chunk, config, revision);
        };
        assertNull(session.prepared(CHUNK, CONFIG, compiler, () -> 0, () -> true,
                plan -> preparedRevision.set(plan.revision())));
        queued.runNext();
        var result = session.prepared(CHUNK, CONFIG, compiler, () -> 0, () -> true, plan -> {});
        assertNotNull(result);
        assertEquals(2, calls.get());
        assertTrue(result.revision() > 0);
        assertEquals(result.revision(), preparedRevision.get());
    }

    @Test void configurationChangeWaitsForItsOwnPreparedPlan() {
        var queued = new QueuedWork();
        var session = new RoadWorldgenPlanCache.Session(new RoadConstructionPrewarm(queued));
        var changed = new RoadWorldgenPlanCache.PlanConfig(8, false);
        var compiledConfigs = new java.util.ArrayList<RoadWorldgenPlanCache.PlanConfig>();
        RoadWorldgenPlanCache.Compiler compiler = (chunk, config, revision) -> {
            compiledConfigs.add(config);
            return EMPTY.compile(chunk, config, revision);
        };
        assertNull(session.prepared(CHUNK, CONFIG, EMPTY, () -> 0, () -> true, plan -> {}));
        assertNull(session.prepared(CHUNK, changed, EMPTY, () -> 0, () -> true, plan -> {}));
        queued.runNext();
        assertNull(session.prepared(CHUNK, changed, compiler, () -> 0, () -> true, plan -> {}));
        queued.runNext();
        var result = session.prepared(CHUNK, changed, EMPTY, () -> 0, () -> true, plan -> {});
        assertNotNull(result);
        assertEquals(List.of(changed), compiledConfigs);
        assertSame(result, session.peek(CHUNK, changed));
        assertNull(session.peek(CHUNK, CONFIG));
    }

    @Test void boundedQueueReleasesCapacityAndRetainsOverflowForRetry() {
        var queued = new QueuedWork();
        var prewarm = new RoadConstructionPrewarm(queued);
        var calls = new AtomicInteger();
        for (int x = 0; x < RoadConstructionPrewarm.MAX_PENDING + 1; x++)
            prewarm.request(new ChunkPos(x, 0), () -> true, calls::incrementAndGet);
        assertEquals(RoadConstructionPrewarm.MAX_PENDING, queued.jobs.size());
        var overflow = new ChunkPos(RoadConstructionPrewarm.MAX_PENDING, 0);
        assertFalse(prewarm.pending(overflow));
        queued.runNext();
        prewarm.request(overflow, () -> true, calls::incrementAndGet);
        assertTrue(prewarm.pending(overflow));
        while (!queued.jobs.isEmpty()) queued.runNext();
        assertEquals(RoadConstructionPrewarm.MAX_PENDING + 1, calls.get());
        prewarm.close();
    }

    @Test void closingSessionCancelsQueuedJobAndPreventsLateCompilation() {
        var queued = new QueuedWork();
        var prewarm = new RoadConstructionPrewarm(queued);
        var session = new RoadWorldgenPlanCache.Session(prewarm);
        assertNull(session.prepared(CHUNK, CONFIG, (a, b, c) -> fail("关闭后不能编译"),
                () -> 0, () -> true, plan -> fail("关闭后不能准备")));
        var stopped = queued.jobs.getFirst().result();
        prewarm.close();
        assertTrue(stopped.isCancelled());
        queued.runNext();
        assertNull(session.peek(CHUNK, CONFIG));
        assertNull(session.prepared(CHUNK, CONFIG, EMPTY, () -> 0, () -> true, plan -> {}));
        assertTrue(queued.jobs.isEmpty());
    }

    @Test void replacedSessionDoesNotStartQueuedCompilation() {
        var queued = new QueuedWork();
        var session = new RoadWorldgenPlanCache.Session(new RoadConstructionPrewarm(queued));
        var current = new AtomicBoolean(true);
        assertNull(session.prepared(CHUNK, CONFIG, (a, b, c) -> fail("旧世界会话不能编译"),
                () -> 0, current::get, plan -> fail("旧世界会话不能准备")));
        current.set(false);
        queued.runNext();
        assertNull(session.peek(CHUNK, CONFIG));
    }

    @Test void failureReleasesJobAndAllowsSubsequentPreparation() {
        var queued = new QueuedWork();
        var session = new RoadWorldgenPlanCache.Session(new RoadConstructionPrewarm(queued));
        assertNull(session.prepared(CHUNK, CONFIG, (a, b, c) -> {
            throw new IllegalStateException("受控编译失败");
        }, () -> 0, () -> true, plan -> fail("失败不能作为可施工计划")));
        queued.runNext();
        assertNull(session.prepared(CHUNK, CONFIG, EMPTY, () -> 0, () -> true, plan -> {}));
        queued.runNext();
        assertNotNull(session.prepared(CHUNK, CONFIG, EMPTY, () -> 0, () -> true, plan -> {}));
    }

    @Test void optionalInputPreparationFailureDoesNotDiscardCompiledPlan() {
        var queued = new QueuedWork();
        var session = new RoadWorldgenPlanCache.Session(new RoadConstructionPrewarm(queued));
        assertNull(session.prepared(CHUNK, CONFIG, EMPTY, () -> 0, () -> true, plan -> {
            throw new IllegalStateException("受控纯输入缓存预备失败");
        }));
        queued.runNext();
        var result = session.prepared(CHUNK, CONFIG, (a, b, c) -> fail("原计划已编译成功"),
                () -> 0, () -> true, plan -> fail("可由实际施工按原逻辑重新准备"));
        assertNotNull(result);
        assertTrue(result.isAvailable());
    }

    @Test void rejectedSubmissionKeepsPlanPendingForRetry() {
        var queued = new QueuedWork();
        var submissions = new AtomicInteger();
        var prewarm = new RoadConstructionPrewarm(action -> {
            if (submissions.getAndIncrement() == 0) throw new RejectedExecutionException("受控队列拒绝");
            return queued.apply(action);
        });
        var session = new RoadWorldgenPlanCache.Session(prewarm);
        assertNull(session.prepared(CHUNK, CONFIG, EMPTY, () -> 0, () -> true, plan -> {}));
        assertFalse(prewarm.pending(CHUNK));
        assertNull(session.prepared(CHUNK, CONFIG, EMPTY, () -> 0, () -> true, plan -> {}));
        queued.runNext();
        assertNotNull(session.prepared(CHUNK, CONFIG, EMPTY, () -> 0, () -> true, plan -> {}));
    }

    private static void await(CountDownLatch latch) {
        try { assertTrue(latch.await(10, TimeUnit.SECONDS), "等待受控后台步骤超时"); }
        catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError(error);
        }
    }

    private static final class QueuedWork implements Function<Supplier<Void>, CompletableFuture<Void>> {
        private record Job(Supplier<Void> action, CompletableFuture<Void> result) {}
        final ArrayDeque<Job> jobs = new ArrayDeque<>();

        @Override public CompletableFuture<Void> apply(Supplier<Void> action) {
            var result = new CompletableFuture<Void>();
            jobs.addLast(new Job(action, result));
            return result;
        }

        void runNext() {
            var job = jobs.removeFirst();
            if (job.result().isCancelled()) return;
            try { job.result().complete(job.action().get()); }
            catch (Throwable failure) { job.result().completeExceptionally(failure); }
        }
    }

    private static final class ColdConstructionType {
        static { INITIALIZED_ON.put("root", Thread.currentThread()); }
        private static final class Nested {
            static { INITIALIZED_ON.put("nested", Thread.currentThread()); }
        }
    }
}
