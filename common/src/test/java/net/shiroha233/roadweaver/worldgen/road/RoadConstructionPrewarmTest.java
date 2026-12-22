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
import java.util.function.Function;
import java.util.function.Supplier;
import net.minecraft.world.level.ChunkPos;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.construction.BuildFrame;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 控制后台执行次序，核验前台不编译、版本不串用、队列满或取消后仍保留施工资格。 */
class RoadConstructionPrewarmTest {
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
