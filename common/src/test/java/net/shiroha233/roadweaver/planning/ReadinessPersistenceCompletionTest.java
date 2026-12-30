/* 文件职责：真实文件故障直接驱动生产完成/覆盖复用边界，验证限次重试与清理接线。 */
package net.shiroha233.roadweaver.planning;

import com.sun.nio.file.ExtendedOpenOption;
import net.shiroha233.roadweaver.util.FileStorageIO;
import net.shiroha233.roadweaver.planning.ReadinessRegionTable.Entry;
import net.shiroha233.roadweaver.planning.ReadinessRegionTable.State;
import net.shiroha233.roadweaver.planning.RoadPlanningReadinessIndex.RegionKey;
import net.shiroha233.roadweaver.planning.RoadPlanningReadinessIndex.WorldKey;
import net.shiroha233.roadweaver.runtime.RoadLifecycle;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ReadinessPersistenceCompletionTest {
    private static final String FINGERPRINT = "a".repeat(64);
    private static final long OLD = pack(-4, 7), NEW = pack(5, -8);
    private record Fixture(WorldKey world, RegionKey key, Entry entry, ReadinessCoverageStore store, Path file) { }

    @BeforeEach
    @AfterEach
    void clear() {
        RoadLifecycle.beginStarting();
        RoadPlanningReadinessIndex.clearRuntime();
    }

    @Test
    void oneRegionsRiverFailureRetriesAloneAfterSharedPlanning(@TempDir Path root) throws Exception {
        var store = ReadinessCoverageStore.open(root.resolve("regions.txt"), FINGERPRINT);
        var world = new WorldKey("minecraft:overworld", 12L);
        var first = new RegionKey(world, -1, 0);
        var second = new RegionKey(world, 0, 0);
        for (var key : List.of(first, second)) {
            table().putIfAbsent(key, new Entry(State.QUEUED));
            collection("QUEUE").add(key);
        }
        var batch = RoadPlanningReadinessIndex.claimBatch(store, world, 4);
        assertEquals(List.of(first, second), batch);
        var plan = new CompletableFuture<Void>();
        var slow = new CompletableFuture<Void>();
        for (var key : batch) {
            var entry = table().get(key);
            entry.planningEpoch = ThreadPoolManager.currentEpoch();
            entry.attempts = 1;
            entry.planningFuture = plan.thenCompose(ignored -> RoadPlanningReadinessIndex.prepareStreams(
                    () -> true, () -> key.equals(first) ? CompletableFuture.completedFuture(null) : slow, Runnable::run));
        }
        plan.complete(null);
        RoadPlanningReadinessIndex.drainCompleted(store, world, ignored -> true);
        assertTrue(store.contains(pack(-1, 0)));
        assertFalse(store.contains(pack(0, 0)));
        assertEquals(State.PLANNING, table().get(second).state());
        slow.completeExceptionally(new IOException("缺少邻区河流数据"));
        RoadPlanningReadinessIndex.drainCompleted(store, world, ignored -> true);
        var third = new RegionKey(world, 1, 0);
        table().putIfAbsent(third, new Entry(State.QUEUED));
        collection("QUEUE").add(third);
        assertEquals(List.of(second), RoadPlanningReadinessIndex.claimBatch(store, world, 4));
        assertEquals(List.of(third), RoadPlanningReadinessIndex.claimBatch(store, world, 4));
        assertTrue(RoadPlanningReadinessIndex.claimBatch(store, world, 4).isEmpty());
        assertEquals(1, store.size());
    }

    @Test
    void neighborCompletingMissingPathStillWaitsForStreamsBeforePublishing(@TempDir Path root) throws Exception {
        Fixture f = fixture(root, FileStorageIO::writeStringAtomic);
        var server = new ArrayDeque<Runnable>();
        var streams = new CompletableFuture<Void>();
        var calls = new AtomicInteger();
        var paths = new AtomicInteger();
        f.entry.planningFuture = RoadPlanningReadinessIndex.prepareStreams(
                () -> paths.incrementAndGet() == 2, () -> {
                    calls.incrementAndGet();
                    return streams;
                }, server::add);
        assertEquals(0, calls.get());
        server.remove().run();
        assertEquals(1, calls.get());
        RoadPlanningReadinessIndex.drainCompleted(f.store, f.world, ignored -> true);
        assertEquals(State.PLANNING, f.entry.state());
        assertFalse(f.store.contains(NEW));
        streams.complete(null);
        RoadPlanningReadinessIndex.drainCompleted(f.store, f.world, ignored -> true);
        assertEquals(State.READY, f.entry.state());
        assertDurable(f.file);
    }

    @Test
    void missingPathAndFailedStreamsEachUseOneAttempt(@TempDir Path root) throws Exception {
        Fixture f = fixture(root, FileStorageIO::writeStringAtomic);
        f.entry.planningFuture = RoadPlanningReadinessIndex.prepareStreams(
                () -> false, () -> fail("缺稿时不预热空路径"), Runnable::run);
        RoadPlanningReadinessIndex.drainCompleted(f.store, f.world, ignored -> true);
        assertEquals(State.QUEUED, f.entry.state());
        assertFalse(f.store.contains(NEW));
        resume(f);
        IOException problem = new IOException("streams unavailable");
        f.entry.planningFuture = RoadPlanningReadinessIndex.prepareStreams(
                () -> true, () -> CompletableFuture.failedFuture(problem), command -> fail("已有路径无需排队复检"));
        RoadPlanningReadinessIndex.drainCompleted(f.store, f.world, ignored -> true);
        assertSame(problem, f.entry.lastFailure);
        assertEquals(2, f.entry.attempts);
        assertEquals(State.QUEUED, f.entry.state());
        assertFalse(f.store.contains(NEW));
    }

    @Test
    void sameTickBatchesSixtyCompletedRegionsWithoutWaitingForSlowSibling(@TempDir Path root) throws Exception {
        AtomicInteger writes = new AtomicInteger();
        Fixture f = fixture(root, (path, contents) -> {
            writes.incrementAndGet();
            FileStorageIO.writeStringAtomic(path, contents);
        });
        for (int batch = 0; batch < 15; batch++) {
            for (int slot = 0; slot < 4; slot++) {
                var entry = planningEntry(new RegionKey(f.world, batch, slot));
                entry.planningFuture.complete(null);
            }
            RoadPlanningReadinessIndex.drainCompleted(f.store, f.world, ignored -> true);
            assertEquals(batch + 1, writes.get());
            assertEquals(State.PLANNING, f.entry.state());
            assertEquals(1, collection("ACTIVE").size());
        }
        var reopened = ReadinessCoverageStore.open(f.file, FINGERPRINT);
        assertEquals(61, reopened.size());
        for (int x = 0; x < 15; x++) for (int z = 0; z < 4; z++) assertTrue(reopened.contains(pack(x,z)));
        assertFalse(reopened.contains(NEW));
    }

    @Test
    void mixedBatchSeparatesMissingPathFromWriteFaultAndRetriesTogether(@TempDir Path root) throws Exception {
        var calls = new AtomicInteger();
        var problem = new IOException("batch-write-failed");
        Fixture f = fixture(root, (path, contents) -> {
            if (calls.getAndIncrement() == 0) throw problem;
            FileStorageIO.writeStringAtomic(path, contents);
        });
        var other = new RegionKey(f.world, -9, 8);
        var sibling = planningEntry(other);
        var absent = new RegionKey(f.world, 1, 1);
        var missing = planningEntry(absent);
        for (Entry entry : java.util.List.of(f.entry, sibling, missing)) entry.planningFuture.complete(null);
        RoadPlanningReadinessIndex.drainCompleted(f.store, f.world, key -> !key.equals(absent));
        assertEquals(1, calls.get());
        assertSame(problem, f.entry.lastFailure);
        assertSame(problem, sibling.lastFailure);
        assertInstanceOf(IllegalStateException.class, missing.lastFailure);
        assertEquals(1, f.store.size());
        assertEquals(3, collection("QUEUE").size());
        resume(f);
        resume(new Fixture(f.world, other, sibling, f.store, f.file));
        sibling.planningFuture.complete(null);
        assertTrue(finish(f, ThreadPoolManager.currentEpoch(), null, true));
        assertEquals(State.READY, sibling.state());
        assertEquals(State.QUEUED, missing.state());
        assertEquals(2, calls.get());
        assertEquals(3, ReadinessCoverageStore.open(f.file, FINGERPRINT).size());
    }

    @Test
    void queuedDuringBatchWriteAndLateRequestsBothObserveReady(@TempDir Path root) throws Exception {
        var pending = new AtomicReference<Entry>();
        var fixture = new AtomicReference<Fixture>();
        Fixture f = fixture(root, (path, contents) -> {
            var queued = new Entry(State.QUEUED);
            pending.set(queued);
            try {
                assertNull(table().putIfAbsent(fixture.get().key, queued));
            } catch (Exception error) {
                throw new IOException(error);
            }
            FileStorageIO.writeStringAtomic(path, contents);
        });
        fixture.set(f);
        table().clear();
        collection("ACTIVE").clear();
        var commit = RoadPlanningReadinessIndex.class.getDeclaredMethod("commitCoverage",
                ReadinessCoverageStore.class, f.world.getClass(), java.util.List.class);
        commit.setAccessible(true);
        assertEquals(1, commit.invoke(null, f.store, f.world, java.util.List.of(NEW)));
        assertEquals(State.READY, pending.get().state());
        assertFalse(table().transitionFrom(f.key, pending.get(), State.QUEUED, State.PLANNING));
        assertEquals(0, table().snapshot(f.world).pending());

        table().clear();
        var late = new Entry(State.QUEUED);
        table().putIfAbsent(f.key, late);
        var request = RoadPlanningReadinessIndex.class.getDeclaredMethod("queueRequest",
                ReadinessCoverageStore.class, f.key.getClass(), Entry.class, boolean.class);
        request.setAccessible(true);
        assertEquals("READY", request.invoke(null, f.store, f.key, late, true));
        assertTrue(collection("QUEUE").isEmpty());
        assertEquals(State.READY, late.state());
    }

    @Test
    void latePlanningFailureCannotRequeueAnAlreadyCommittedRegion(@TempDir Path root) throws Exception {
        Fixture f = fixture(root, FileStorageIO::writeStringAtomic);
        assertTrue(adopt(f));
        assertTrue(finish(f, ThreadPoolManager.currentEpoch(), new IOException("晚到的区域任务"), false));
        assertEquals(State.READY, f.entry.state());
        assertNull(f.entry.lastFailure);
        assertNull(f.entry.planningFuture);
        assertTrue(collection("QUEUE").isEmpty());
        assertTrue(collection("ACTIVE").isEmpty());
        assertDurable(f.file);
    }

    @Test
    @org.junit.jupiter.api.Tag("windows-file-lock")
    void realReplacementFailureRequeuesAndUnlockAllowsDurableReady(@TempDir Path root) throws Exception {
        Fixture f = fixture(root, FileStorageIO::writeStringAtomic);
        byte[] before = Files.readAllBytes(f.file);
        try (var held = FileChannel.open(f.file, StandardOpenOption.READ, ExtendedOpenOption.NOSHARE_DELETE)) {
            assertFalse(finish(f, ThreadPoolManager.currentEpoch(), null, true));
            assertEquals(State.QUEUED, f.entry.state());
            assertInstanceOf(IOException.class, f.entry.lastFailure);
            assertEquals(1, f.entry.attempts);
            assertNull(f.entry.planningFuture);
            assertEquals(java.util.List.of(f.key), java.util.List.copyOf(collection("QUEUE")));
            assertTrue(collection("ACTIVE").isEmpty());
            assertFalse(f.store.contains(NEW));
            assertArrayEquals(before, Files.readAllBytes(f.file));
        }
        resume(f);
        assertTrue(finish(f, ThreadPoolManager.currentEpoch(), null, true));
        assertEquals(State.READY, f.entry.state());
        assertNull(f.entry.lastFailure);
        assertNull(f.entry.planningFuture);
        assertTrue(collection("QUEUE").isEmpty());
        assertTrue(collection("ACTIVE").isEmpty());
        assertDurable(f.file);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3})
    void writeFailureUsesOriginalThreeAttemptLimitAndRetainsExactCause(int attempts, @TempDir Path root) throws Exception {
        IOException failure = new IOException("persist-attempt-" + attempts);
        Fixture f = fixture(root, (p, s) -> { throw failure; });
        f.entry.attempts = attempts;
        assertFalse(finish(f, ThreadPoolManager.currentEpoch(), null, true));
        assertSame(failure, f.entry.lastFailure);
        assertEquals(attempts, f.entry.attempts);
        assertEquals(attempts < 3 ? State.QUEUED : State.FAILED, f.entry.state());
        assertEquals(attempts < 3 ? java.util.List.of(f.key) : java.util.List.of(), java.util.List.copyOf(collection("QUEUE")));
        assertTrue(collection("ACTIVE").isEmpty());
        assertFalse(f.store.contains(NEW));
        assertEquals(1, ReadinessCoverageStore.open(f.file, FINGERPRINT).size());
    }

    @Test
    void unexpectedWriterFailureAlsoBecomesAnIdentifiableRetry(@TempDir Path root) throws Exception {
        RuntimeException failure = new IllegalStateException("writer-runtime-fault");
        Fixture f = fixture(root, (p, s) -> { throw failure; });
        assertFalse(finish(f, ThreadPoolManager.currentEpoch(), null, true));
        assertEquals(State.QUEUED, f.entry.state());
        assertSame(failure, f.entry.lastFailure);
        assertFalse(f.store.contains(NEW));
    }

    @Test
    @org.junit.jupiter.api.Tag("windows-file-lock")
    void adoptionReturnsFalseOnRealWriteFailureAndDoesNotPublishEntry(@TempDir Path root) throws Exception {
        Fixture f = fixture(root, FileStorageIO::writeStringAtomic);
        try (var held = FileChannel.open(f.file, StandardOpenOption.READ, ExtendedOpenOption.NOSHARE_DELETE)) {
            assertFalse(adopt(f));
            assertFalse(f.store.contains(NEW));
            assertEquals(State.PLANNING, f.entry.state());
            assertEquals(1, ReadinessCoverageStore.open(f.file, FINGERPRINT).size());
        }
        assertTrue(adopt(f));
        assertEquals(State.READY, f.entry.state());
        assertDurable(f.file);
        assertTrue(adopt(f), "已提交覆盖的复用仍成功，不把重复提交返回 false 当成失败");
        f.store.close();
        assertFalse(adopt(f));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void planningOrFinalPathFailureNeverAttemptsToWriteCoverage(int kind, @TempDir Path root) throws Exception {
        AtomicInteger writes = new AtomicInteger();
        Fixture f = fixture(root, (p, s) -> { writes.incrementAndGet(); throw new IOException("must-not-write"); });
        Throwable failure = kind == 0 ? new IllegalArgumentException("planning-failed") : null;
        assertFalse(finish(f, ThreadPoolManager.currentEpoch(), failure, false));
        assertEquals(State.QUEUED, f.entry.state());
        if (kind == 0) assertSame(failure, f.entry.lastFailure);
        else {
            assertInstanceOf(IllegalStateException.class, f.entry.lastFailure);
            assertEquals("final persisted path verification failed", f.entry.lastFailure.getMessage());
        }
        assertEquals(0, writes.get());
        assertFalse(f.store.contains(NEW));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    void stoppingStaleEpochAndReplacedEntryAreIgnoredBeforeWrite(int kind, @TempDir Path root) throws Exception {
        AtomicInteger writes = new AtomicInteger();
        Fixture f = fixture(root, (p, s) -> writes.incrementAndGet());
        long epoch = ThreadPoolManager.currentEpoch();
        Entry current = f.entry;
        if (kind == 0) RoadLifecycle.beginStopping();
        if (kind == 1) epoch--;
        if (kind == 2) {
            table().clear();
            current = new Entry(State.QUEUED);
            table().putIfAbsent(f.key, current);
        }
        assertFalse(finish(f, epoch, null, true));
        assertEquals(0, writes.get());
        assertNotNull(f.entry.planningFuture);
        assertNull(f.entry.lastFailure);
        assertSame(current, table().get(f.key));
        assertEquals(kind == 2 ? State.QUEUED : State.PLANNING, current.state());
        assertFalse(f.store.contains(NEW));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void replacementDuringWriteCannotPublishOrRequeueIntoTheNewEntry(int failWrite, @TempDir Path root) throws Exception {
        AtomicReference<Fixture> ref = new AtomicReference<>();
        AtomicReference<Entry> replacement = new AtomicReference<>();
        Fixture f = fixture(root, (p, s) -> {
            try {
                table().clear();
                Entry fresh = new Entry(State.QUEUED);
                replacement.set(fresh);
                table().putIfAbsent(ref.get().key, fresh);
            } catch (Exception e) { throw new IOException(e); }
            if (failWrite == 1) throw new IOException("failed-after-replacement");
            FileStorageIO.writeStringAtomic(p, s);
        });
        ref.set(f);
        assertFalse(finish(f, ThreadPoolManager.currentEpoch(), null, true));
        assertSame(replacement.get(), table().get(f.key));
        assertEquals(State.QUEUED, replacement.get().state());
        assertEquals(State.PLANNING, f.entry.state());
        assertNull(f.entry.lastFailure);
        assertTrue(collection("QUEUE").isEmpty());
    }

    @Test
    void actualClearDrainsWorldStoreAndLateFailureCannotRequeueOldKey(@TempDir Path root) throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1), clearing = new CountDownLatch(1);
        AtomicReference<Thread> clearer = new AtomicReference<>();
        Fixture f = fixture(root, (p, s) -> {
            entered.countDown(); await(release); FileStorageIO.writeStringAtomic(p, s);
        });
        try (var executor = Executors.newFixedThreadPool(2)) {
            var write = executor.submit(() -> finish(f, ThreadPoolManager.currentEpoch(), null, true));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                var clear = executor.submit(() -> {
                    clearer.set(Thread.currentThread()); clearing.countDown(); RoadPlanningReadinessIndex.clearRuntime();
                });
                assertTrue(clearing.await(5, TimeUnit.SECONDS));
                awaitBlocked(clearer.get());
                assertFalse(clear.isDone());
                assertFalse(f.store.contains(OLD));
                release.countDown();
                assertFalse(write.get(5, TimeUnit.SECONDS));
                clear.get(5, TimeUnit.SECONDS);
                assertEquals(0, table().size());
                assertTrue(collection("QUEUE").isEmpty());
                assertTrue(collection("ACTIVE").isEmpty());
                assertTrue(worlds().isEmpty());
                assertFalse(f.store.contains(NEW));
                assertThrows(IOException.class, () -> f.store.markReady(pack(9, 1)));
                assertDurable(f.file);
            } finally { release.countDown(); }
        }
    }

    private static Fixture fixture(Path root, ReadinessCoverageStore.Writer writer) throws Exception {
        Path file = root.resolve("chunky-ready-regions-v2.txt");
        Files.writeString(file, "# RoadWeaver Chunky planning coverage\nschema=2\nfingerprint=" + FINGERPRINT + "\nregion=-4,7\n");
        var world = new WorldKey("minecraft:overworld", 41L);
        var key = new RegionKey(world, 5, -8);
        Entry entry = planningEntry(key);
        var store = ReadinessCoverageStore.open(file, FINGERPRINT, writer);
        assertNull(worlds().put(world, store));
        return new Fixture(world, key, entry, store, file);
    }

    private static Entry planningEntry(RegionKey key) throws Exception {
        Entry entry = new Entry(State.PLANNING);
        entry.attempts = 1;
        entry.planningEpoch = ThreadPoolManager.currentEpoch();
        entry.planningFuture = new CompletableFuture<>();
        assertNull(table().putIfAbsent(key, entry));
        assertTrue(collection("ACTIVE").add(key));
        return entry;
    }

    private static boolean finish(Fixture f, long epoch, Throwable failure, boolean pathsReady) throws Exception {
        f.entry.planningEpoch = epoch;
        if (failure == null) f.entry.planningFuture.complete(null);
        else f.entry.planningFuture.completeExceptionally(failure);
        RoadPlanningReadinessIndex.drainCompleted(f.store, f.world, ignored -> pathsReady);
        return f.entry.state() == State.READY;
    }
    private static boolean adopt(Fixture f) throws Exception {
        var method = RoadPlanningReadinessIndex.class.getDeclaredMethod("adoptCoverageReady", ReadinessCoverageStore.class, f.key.getClass());
        method.setAccessible(true);
        return (boolean) method.invoke(null, f.store, f.key);
    }
    private static void resume(Fixture f) throws Exception {
        assertTrue(collection("QUEUE").remove(f.key));
        assertTrue(table().transition(f.key, f.entry, State.PLANNING));
        f.entry.attempts++;
        f.entry.planningFuture = new CompletableFuture<>();
        collection("ACTIVE").add(f.key);
    }
    @SuppressWarnings("unchecked")
    private static ReadinessRegionTable<Object, Object> table() throws Exception { return (ReadinessRegionTable<Object, Object>) field("ENTRIES"); }
    @SuppressWarnings("unchecked")
    private static Collection<Object> collection(String name) throws Exception { return (Collection<Object>) field(name); }
    @SuppressWarnings("unchecked")
    private static Map<Object, ReadinessCoverageStore> worlds() throws Exception { return (Map<Object, ReadinessCoverageStore>) field("WORLDS"); }
    private static Object field(String name) throws Exception {
        var field = RoadPlanningReadinessIndex.class.getDeclaredField(name); field.setAccessible(true); return field.get(null);
    }
    private static long pack(int x, int z) { return ((long) x << 32) ^ (z & 0xffffffffL); }
    private static void assertDurable(Path file) {
        var reopened = ReadinessCoverageStore.open(file, FINGERPRINT);
        assertEquals(2, reopened.size());
        assertTrue(reopened.contains(OLD));
        assertTrue(reopened.contains(NEW));
    }
    private static void await(CountDownLatch latch) throws IOException {
        try { if (!latch.await(5, TimeUnit.SECONDS)) throw new IOException("test release timeout"); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException(e); }
    }
    private static void awaitBlocked(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.sleep(1);
        assertEquals(Thread.State.BLOCKED, thread.getState());
        assertTrue(java.util.Arrays.stream(thread.getStackTrace()).anyMatch(frame ->
                frame.getClassName().equals(ReadinessCoverageStore.class.getName()) && frame.getMethodName().equals("close")));
    }
}
