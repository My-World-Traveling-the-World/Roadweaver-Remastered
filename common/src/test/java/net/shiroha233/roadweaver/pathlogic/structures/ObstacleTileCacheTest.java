/* 文件职责：复现弦线和绕行走廊同时预测同一结构瓦片时的竞争与清理。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.search.StructurePredictor.AvoidanceStructureCandidate;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ObstacleTileCacheTest {
    private final ObstacleTileCache cache = new ObstacleTileCache(1);
    private final ObstacleTileKey tile = new ObstacleTileKey("minecraft:overworld", 11, -2, 3);
    private final long epoch = ThreadPoolManager.currentEpoch();
    private final ObstacleTileCache.Batch chord = new ObstacleTileCache.Batch(epoch);
    private final ObstacleTileCache.Batch corridor = new ObstacleTileCache.Batch(epoch);
    private final CompletableFuture<Void> started = new CompletableFuture<>();
    private final CompletableFuture<Void> release = new CompletableFuture<>();
    private final AtomicInteger calls = new AtomicInteger();
    private final List<AvoidanceStructureCandidate> source = new ArrayList<>(List.of(
            new AvoidanceStructureCandidate(new ChunkPos(-25, 51), new BlockPos(-400, 78, 816), null)));

    private List<AvoidanceStructureCandidate> predict() {
        calls.incrementAndGet();
        started.complete(null);
        release.orTimeout(10, TimeUnit.SECONDS).join();
        return source;
    }

    /** 与占位使用同一把锁，确认第二批已接入，再控制首次计算的结果。 */
    private void awaitShared() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            synchronized (cache) {
                if (corridor.shared == 1) return;
            }
            Thread.sleep(1);
        }
        fail("走廊没有复用正在预测的弦线瓦片");
    }

    @Test void duplicateRequestsShareOnePredictionAndEvictionKeepsTheBatchResult() throws Exception {
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> cache.load(tile, chord, this::predict));
            started.get(5, TimeUnit.SECONDS);
            var second = pool.submit(() -> cache.load(tile, corridor, this::predict));
            awaitShared();
            var another = new ObstacleTileKey(tile.dimension(), tile.seed() + 1, tile.tileX(), tile.tileZ());
            var otherBatch = new ObstacleTileCache.Batch(epoch);
            assertTrue(cache.load(another, otherBatch, List::of).isEmpty());
            assertTrue(cache.load(another, otherBatch, () -> fail("空瓦片也应命中")).isEmpty());
            release.complete(null);
            var retained = first.get(5, TimeUnit.SECONDS);
            assertSame(retained, second.get(5, TimeUnit.SECONDS));
            assertSame(retained, cache.load(tile, corridor, this::predict));
            assertEquals(1, calls.get());
            assertEquals(1, chord.predictions);
            assertEquals(1, chord.candidates);
            assertEquals(0, corridor.predictions);
            assertEquals(1, corridor.shared);
            assertEquals(1, corridor.hits);
            cache.load(another, otherBatch, List::of);
            source.clear();
            assertEquals(1, retained.size());
            assertThrows(UnsupportedOperationException.class, retained::clear);
            assertTrue(cache.load(tile, chord, this::predict).isEmpty());
            assertEquals(2, calls.get());
        }
    }

    @Test void predictionFailureReachesBothCallersAndNextAttemptRetries() throws Exception {
        var failure = new IllegalStateException("首次预测失败");
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> cache.load(tile, chord, () -> {
                predict();
                throw failure;
            }));
            started.get(5, TimeUnit.SECONDS);
            var second = pool.submit(() -> cache.load(tile, corridor, this::predict));
            awaitShared();
            release.complete(null);
            for (var result : List.of(first, second)) {
                var error = assertThrows(ExecutionException.class, () -> result.get(5, TimeUnit.SECONDS));
                assertSame(failure, error.getCause());
            }
            assertEquals(source, cache.load(tile, corridor, this::predict));
            assertEquals(2, calls.get());
        }
    }

    @Test void interruptedWaiterDoesNotCancelTheOwner() throws Exception {
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> cache.load(tile, chord, this::predict));
            started.get(5, TimeUnit.SECONDS);
            var waiter = new CompletableFuture<Thread>();
            var second = pool.submit(() -> {
                waiter.complete(Thread.currentThread());
                assertThrows(CancellationException.class, () -> cache.load(tile, corridor, this::predict));
                return Thread.currentThread().isInterrupted();
            });
            awaitShared();
            waiter.join().interrupt();
            assertTrue(second.get(5, TimeUnit.SECONDS));
            release.complete(null);
            assertSame(first.get(5, TimeUnit.SECONDS), cache.load(tile, chord, this::predict));
            assertEquals(1, calls.get());
        }
    }

    @Test void resumedOverworldNeverWaitsForTheCancelledPrediction() throws Exception {
        try (var pool = Executors.newFixedThreadPool(3)) {
            var first = pool.submit(() -> cache.load(tile, chord, this::predict));
            started.get(5, TimeUnit.SECONDS);
            var second = pool.submit(() -> cache.load(tile, corridor, this::predict));
            awaitShared();
            // 离开主世界只使规划任务换代，直到退出存档才会清空已完成瓦片。
            var resumed = new ObstacleTileCache.Batch(ThreadPoolManager.invalidateRuntimeEpoch());
            try {
                var fresh = pool.submit(() -> cache.load(tile, resumed, List::of));
                assertTrue(fresh.get(3, TimeUnit.SECONDS).isEmpty());
                assertEquals(1, resumed.predictions);
                assertInstanceOf(CancellationException.class,
                        assertThrows(ExecutionException.class, () -> second.get(3, TimeUnit.SECONDS)).getCause());
            } finally {
                release.complete(null);
            }
            assertInstanceOf(CancellationException.class,
                    assertThrows(ExecutionException.class, () -> first.get(3, TimeUnit.SECONDS)).getCause());
            assertTrue(cache.load(tile, resumed, () -> fail("旧预测不能覆盖恢复后的新结果")).isEmpty());
        }
    }

    @Test void clearingCancelsWaitersAndLateResultCannotReplaceNewWorldTile() throws Exception {
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> cache.load(tile, chord, this::predict));
            started.get(5, TimeUnit.SECONDS);
            var second = pool.submit(() -> cache.load(tile, corridor, this::predict));
            awaitShared();
            cache.clear();
            assertInstanceOf(CancellationException.class,
                    assertThrows(ExecutionException.class, () -> second.get(5, TimeUnit.SECONDS)).getCause());
            cache.load(tile, corridor, List::of);
            release.complete(null);
            assertInstanceOf(CancellationException.class,
                    assertThrows(ExecutionException.class, () -> first.get(5, TimeUnit.SECONDS)).getCause());
            assertTrue(cache.load(tile, corridor, this::predict).isEmpty());
            assertThrows(CancellationException.class,
                    () -> cache.load(tile, new ObstacleTileCache.Batch(epoch - 1), this::predict));
            assertEquals(1, calls.get());
        }
    }
}
