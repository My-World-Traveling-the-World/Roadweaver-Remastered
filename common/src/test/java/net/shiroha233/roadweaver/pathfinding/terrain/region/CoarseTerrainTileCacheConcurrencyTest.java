package net.shiroha233.roadweaver.pathfinding.terrain.region;

import static net.shiroha233.roadweaver.pathlogic.structures.WorldgenAvoidance.*;
import net.minecraft.resources.ResourceLocation;
import net.shiroha233.roadweaver.config.ConfigService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 验证慢瓦片共享结果、等待取消和世界换代，正常工作的加载者不会被轮询超时抢占。 */
final class CoarseTerrainTileCacheConcurrencyTest {
    @Test
    void chunkyOwnershipLeavesTheInFlightTileInTheSameWorld() throws Exception {
        var key = key(12);
        var tile = tile(key, (short) 73);
        var entered = new CountDownLatch(1);
        var release = new java.util.concurrent.CompletableFuture<Void>();
        try (var pool = Executors.newSingleThreadExecutor()) {
            var loading = pool.submit(() -> CoarseTerrainTileCache.coordinateInFlight(key, () -> {
                entered.countDown();
                release.join();
                return tile;
            }));
            try {
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                CoarseTerrainTileCache.evictCachedTiles();
            } finally {
                release.complete(null);
            }
            assertSame(tile, loading.get(3, TimeUnit.SECONDS));
        }
    }

    @Test
    void splitReplayCanRestoreOnlyTheUnchangedCompleteParentWindow() throws Exception {
        var first = new CoarseTerrainRegionSampler.Corridor(0, 0, -1376, 96);
        var second = new CoarseTerrainRegionSampler.Corridor(-1600, 256, -1888, 1184);
        var window = CoarseRegionBounds.aligned(key(1).dimensionId(), -2048, -2048, 2048, 2048, 4);
        var joint = List.of(first, second);
        var solo = List.of(first);
        var bounds = CoarseTerrainRegionSampler.roadDiskBounds(window, joint, 256);
        int size = CoarseTerrainRegionSampler.resolveTileSizeChunks(window.step(), true);
        var all = CoarseTerrainRegionSampler.roadDiskTileKeys(bounds, size, joint, 256);
        var required = CoarseTerrainRegionSampler.roadDiskTileKeys(window, size, solo, 256);
        var outer = all.stream().filter(key -> !required.contains(key)).findFirst().orElseThrow();
        var tiles = new HashMap<CoarseTerrainTileKey, CoarseTerrainTile>();
        var state = CoarseTerrainTileCache.class.getDeclaredField("state");
        state.setAccessible(true);
        var put = CoarseTerrainTileCache.class.getDeclaredMethod("putMemory", state.getType(),
                CoarseTerrainTileKey.class, CoarseTerrainTile.class);
        put.setAccessible(true);
        for (var key : all) {
            var tile = tile(key, (short) 65);
            tiles.put(key, tile);
            put.invoke(null, state.get(null), key, tile);
        }
        var captured = new CoarseTerrainRegion(bounds, 63, tiles).solveTerrain();
        tiles.keySet().retainAll(required);
        var current = new CoarseTerrainRegion(window, 63, tiles, 4);
        var restored = CoarseTerrainTileCache.restoreCoveringView(current, captured, solo, 256);
        assertEquals(captured, restored.solveTerrain());
        assertEquals(4, restored.verticalSampleStep());
        assertSame(current, CoarseTerrainTileCache.restoreCoveringView(current, captured, joint, 256),
                "当前应采的走廊有缺片时必须正常重试");
        var seaChanged = new CoarseTerrainRegion(window, 62, tiles);
        assertSame(seaChanged, CoarseTerrainTileCache.restoreCoveringView(seaChanged, captured, solo, 256));
        put.invoke(null, state.get(null), outer, tile(outer, (short) 65));
        assertSame(current, CoarseTerrainTileCache.restoreCoveringView(current, captured, solo, 256),
                "首轮外围片换代后，即使本轮全部瓦片未变也要重搜");
        CoarseTerrainTileCache.clearAll();
        assertSame(current, CoarseTerrainTileCache.restoreCoveringView(current, captured, solo, 256));
    }

    @Test
    void replayRequiresEveryTileFromTheCurrentGeneration() throws Exception {
        var roads = List.of(new CoarseTerrainRegionSampler.Corridor(0, 0, 480, 0));
        var bounds = CoarseRegionBounds.aligned(key(1).dimensionId(), -1024, -1024, 1024, 1024, 8);
        int size = CoarseTerrainRegionSampler.resolveTileSizeChunks(bounds.step(), true);
        var keys = CoarseTerrainRegionSampler.roadDiskTileKeys(bounds, size, roads, 256);
        var tiles = new HashMap<CoarseTerrainTileKey, CoarseTerrainTile>();
        var state = CoarseTerrainTileCache.class.getDeclaredField("state");
        state.setAccessible(true);
        var put = CoarseTerrainTileCache.class.getDeclaredMethod("putMemory", state.getType(),
                CoarseTerrainTileKey.class, CoarseTerrainTile.class);
        put.setAccessible(true);
        for (var key : keys) {
            var tile = tile(key, (short) 65);
            tiles.put(key, tile);
            put.invoke(null, state.get(null), key, tile);
        }
        var terrain = new CoarseTerrainRegion(bounds, 63, tiles).solveTerrain();
        assertTrue(CoarseTerrainTileCache.matchesRoadDisks(terrain, bounds, roads, 256));
        tiles.remove(keys.getFirst());
        var partial = new CoarseTerrainRegion(bounds, 63, tiles).solveTerrain();
        assertFalse(CoarseTerrainTileCache.matchesRoadDisks(partial, bounds, roads, 256));
        put.invoke(null, state.get(null), keys.getFirst(), tile(keys.getFirst(), (short) 65));
        assertFalse(CoarseTerrainTileCache.matchesRoadDisks(terrain, bounds, roads, 256));
        CoarseTerrainTileCache.clearAll();
        assertFalse(CoarseTerrainTileCache.matchesRoadDisks(terrain, bounds, roads, 256));
    }

    @Test
    void shutdownCompletesQueuedTileLoadsAndAllowsTheNextWorldToRestart() throws Exception {
        var executorMethod = CoarseTerrainRegionSampler.class.getDeclaredMethod("tileExecutor", int.class);
        executorMethod.setAccessible(true);
        var submit = CoarseTerrainRegionSampler.class.getDeclaredMethod("submitLoad",
                java.util.concurrent.BlockingQueue.class, java.util.concurrent.ThreadPoolExecutor.class,
                CoarseTerrainRegionSampler.TileRequest.class, CoarseTerrainTileKey.class);
        submit.setAccessible(true);
        var completion = new java.util.concurrent.LinkedBlockingQueue<Future<?>>();
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        net.shiroha233.roadweaver.runtime.RoadLifecycle.beginStarting();
        var executor = (java.util.concurrent.ThreadPoolExecutor) executorMethod.invoke(null, 1);
        try {
            executor.execute(() -> {
                started.countDown();
                try { release.await(); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            });
            assertTrue(started.await(5, TimeUnit.SECONDS));
            var pending = (Future<?>) submit.invoke(null, completion, executor,
                    new CoarseTerrainRegionSampler.TileRequest(null, false, new TileLoadTiming()), key(50));
            net.shiroha233.roadweaver.runtime.RoadLifecycle.beginStopping();
            CoarseTerrainRegionSampler.shutdown();
            assertSame(pending, completion.poll(5, TimeUnit.SECONDS), "取消也必须唤醒等待完成队列的父任务");
            assertTrue(pending.isCancelled());
            net.shiroha233.roadweaver.runtime.RoadLifecycle.beginStarting();
            var restarted = (java.util.concurrent.ThreadPoolExecutor) executorMethod.invoke(null, 1);
            assertNotSame(executor, restarted);
            assertEquals(7, restarted.submit(() -> 7).get(5, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            CoarseTerrainRegionSampler.shutdown();
            net.shiroha233.roadweaver.runtime.RoadLifecycle.beginStarting();
        }
    }

    private static final int TEST_TIMEOUT_MS = 200;

    @AfterEach
    void restoreDefaults() {
        ConfigService.get().planning().setSamplingInFlightTimeoutMs(3_000);
        CoarseTerrainTileCache.clearAll();
    }

    private static CoarseTerrainTileKey key(int salt) {
        return new CoarseTerrainTileKey(
                ResourceLocation.fromNamespaceAndPath("roadweaver", "cache_regression"),
                900 + salt, 900, 8, 4, 1);
    }

    private static CoarseTerrainTile tile(CoarseTerrainTileKey key, short surface) {
        return new CoarseTerrainTile(key, 63, 1, 1,
                new short[]{surface}, new short[]{(short) (surface - 4)},
                new byte[]{0});
    }

    @Test
    void overlappingRegionsChargeOnlyTheOwnerForSamplingAndOnlyTheFollowerForWaiting() throws Exception {
        var state = CoarseTerrainTileCache.class.getDeclaredField("state");
        state.setAccessible(true);
        var coordinate = CoarseTerrainTileCache.class.getDeclaredMethod("coordinateInFlight", state.getType(),
                CoarseTerrainTileKey.class, TileLoadTiming.class, java.util.function.Supplier.class);
        coordinate.setAccessible(true);
        var shared = key(412);
        var owner = new TileLoadTiming();
        var follower = new TileLoadTiming();
        var first = new CountDownLatch(1);
        var before = CoarseTerrainTileCache.timingSnapshot();
        java.util.function.Supplier<CoarseTerrainTile> loader = () -> {
            first.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (follower.cacheSnapshot().inFlightWaits() == 0 && System.nanoTime() < deadline) {
                java.util.concurrent.locks.LockSupport.parkNanos(100_000L);
            }
            owner.increment(TileLoadTiming.Metric.SAMPLED);
            owner.add(TileLoadTiming.Metric.BIOME_NANOS, 51);
            return tile(shared, (short) 70);
        };
        try (var executor = Executors.newSingleThreadExecutor()) {
            var result = executor.submit(() -> coordinate.invoke(null, state.get(null), shared, owner, loader));
            assertTrue(first.await(5, TimeUnit.SECONDS));
            var other = coordinate.invoke(null, state.get(null), shared, follower, loader);
            assertSame(result.get(5, TimeUnit.SECONDS), other);
        }
        assertEquals(1, owner.cacheSnapshot().sampled());
        assertEquals(0, owner.cacheSnapshot().inFlightWaits());
        assertEquals(1, follower.cacheSnapshot().inFlightWaits());
        assertEquals(0, follower.cacheSnapshot().sampled());
        assertEquals(51, owner.samplerSnapshot().biomeNanos());
        assertEquals(0, follower.samplerSnapshot().biomeNanos());
        assertEquals(1, CoarseTerrainTileCache.timingSnapshot().minus(before).sampled());
    }

    @Test
    void contendedKeyIsLoadedByExactlyOneThread() throws Exception {
        CoarseTerrainTileKey shared = key(1);
        var timingBefore = CoarseTerrainTileCache.timingSnapshot();
        AtomicInteger loads = new AtomicInteger();
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CyclicBarrier barrier = new CyclicBarrier(threads);
            List<Future<CoarseTerrainTile>> results = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                results.add(pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    return CoarseTerrainTileCache.coordinateInFlight(shared, () -> {
                        loads.incrementAndGet();
                        try {
                            Thread.sleep(50);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                        return tile(shared, (short) 70);
                    });
                }));
            }
            CoarseTerrainTile first = results.get(0).get(5, TimeUnit.SECONDS);
            assertNotNull(first);
            for (Future<CoarseTerrainTile> result : results) {
                assertSame(first, result.get(5, TimeUnit.SECONDS));
            }
            assertEquals(1, loads.get(), "exactly one thread must run the loader");
            var timing = CoarseTerrainTileCache.timingSnapshot().minus(timingBefore);
            assertEquals(7, timing.inFlightWaits());
            assertEquals(0, timing.inFlightTimeouts());
            assertEquals(0, timing.inFlightTakeovers());
            assertEquals(0, timing.duplicateLoads());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void timeoutKeepsWaitingForTheLiveOwner() throws Exception {
        ConfigService.get().planning().setSamplingInFlightTimeoutMs(TEST_TIMEOUT_MS);
        CoarseTerrainTileKey shared = key(2);
        var timingBefore = CoarseTerrainTileCache.timingSnapshot();
        CountDownLatch ownerStarted = new CountDownLatch(1);
        CountDownLatch releaseOwner = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<CoarseTerrainTile> owner = pool.submit(() ->
                    CoarseTerrainTileCache.coordinateInFlight(shared, () -> {
                        ownerStarted.countDown();
                        try {
                            releaseOwner.await(10, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return tile(shared, (short) 64);
                    }));
            assertTrue(ownerStarted.await(5, TimeUnit.SECONDS),
                    "owner must be inside its loader before the waiter starts");

            var duplicateLoads = new AtomicInteger();
            Future<CoarseTerrainTile> waiter = pool.submit(() ->
                    CoarseTerrainTileCache.coordinateInFlight(shared, () -> {
                        duplicateLoads.incrementAndGet();
                        return tile(shared, (short) 80);
                    }));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (CoarseTerrainTileCache.timingSnapshot().inFlightTimeouts()
                    == timingBefore.inFlightTimeouts() && System.nanoTime() < deadline) {
                Thread.sleep(1);
            }
            assertTrue(CoarseTerrainTileCache.timingSnapshot().inFlightTimeouts()
                    > timingBefore.inFlightTimeouts(), "等待者必须实际经历一次轮询超时");
            releaseOwner.countDown();
            var original = owner.get(5, TimeUnit.SECONDS);
            assertSame(original, waiter.get(5, TimeUnit.SECONDS));
            assertEquals(0, duplicateLoads.get(), "仍在运行的原加载者是唯一结果来源");
            var timing = CoarseTerrainTileCache.timingSnapshot().minus(timingBefore);
            assertEquals(1, timing.inFlightWaits());
            assertEquals(0, timing.inFlightTakeovers());
            assertEquals(0, timing.duplicateLoads());
            assertEquals((short) 64, original.heights()[0]);
        } finally {
            releaseOwner.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void clearAllGenerationBumpCancelsInFlightOwner() throws Exception {
        CoarseTerrainTileKey shared = key(3);
        CountDownLatch ownerStarted = new CountDownLatch(1);
        CountDownLatch releaseOwner = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<CoarseTerrainTile> owner = pool.submit(() ->
                    CoarseTerrainTileCache.coordinateInFlight(shared, () -> {
                        ownerStarted.countDown();
                        try {
                            releaseOwner.await(10, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return tile(shared, (short) 64);
                    }));
            assertTrue(ownerStarted.await(5, TimeUnit.SECONDS));
            var before = CoarseTerrainTileCache.timingSnapshot();
            var waiter = pool.submit(() -> CoarseTerrainTileCache.coordinateInFlight(shared, () -> {
                throw new AssertionError("旧世界的等待者不能接管新世界的采样");
            }));
            awaitWaiter(before);
            // 加载途中切换代次，旧结果应取消，不再发布或等待。

            CoarseTerrainTileCache.clearAll();
            releaseOwner.countDown();
            var failure = org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> owner.get(5, TimeUnit.SECONDS));
            org.junit.jupiter.api.Assertions.assertInstanceOf(java.util.concurrent.CancellationException.class, failure.getCause());
            var cancelled = org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> waiter.get(5, TimeUnit.SECONDS));
            org.junit.jupiter.api.Assertions.assertInstanceOf(java.util.concurrent.CancellationException.class, cancelled.getCause());
        } finally {
            releaseOwner.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void cancelledRouteLeavesTheSharedTileToItsWaitingNeighbour() throws Exception {
        var shared = key(7);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var before = CoarseTerrainTileCache.timingSnapshot();
        var expected = tile(shared, (short) 81);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var owner = workers.submit(() -> CoarseTerrainTileCache.coordinateInFlight(shared, () -> {
                entered.countDown();
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return tile(shared, (short) 62);
            }));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                var waiter = workers.submit(() -> CoarseTerrainTileCache.coordinateInFlight(shared, () -> expected));
                awaitWaiter(before);
                assertTrue(owner.cancel(true));
                assertSame(expected, waiter.get(5, TimeUnit.SECONDS));
                var timing = CoarseTerrainTileCache.timingSnapshot().minus(before);
                assertEquals(1, timing.inFlightTakeovers());
                assertEquals(0, timing.duplicateLoads());
            } finally {
                release.countDown();
            }
        }
    }

    private static void awaitWaiter(CoarseTerrainTileCache.TimingSnapshot before) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (CoarseTerrainTileCache.timingSnapshot().inFlightWaits() == before.inFlightWaits()
                && System.nanoTime() < deadline) Thread.sleep(1);
        assertTrue(CoarseTerrainTileCache.timingSnapshot().inFlightWaits() > before.inFlightWaits());
    }

    @Test
    void recursiveSameThreadRequestFailsFast() {
        CoarseTerrainTileKey shared = key(4);
        AtomicReference<Throwable> observed = new AtomicReference<>();
        CoarseTerrainTile result = CoarseTerrainTileCache.coordinateInFlight(shared, () -> {
            try {
                CoarseTerrainTileCache.coordinateInFlight(shared, () -> tile(shared, (short) 64));
            } catch (Throwable failure) {
                observed.set(failure);
            }
            return tile(shared, (short) 64);
        });
        assertNotNull(result);
        assertTrue(observed.get() instanceof IllegalStateException,
                "recursive same-thread request must fail fast, got " + observed.get());
    }

    @Test
    void cancellingOneWaiterKeepsTheSharedOwnerAvailable() throws Exception {
        ConfigService.get().planning().setSamplingInFlightTimeoutMs(TEST_TIMEOUT_MS);
        var shared = key(5);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var loads = new AtomicInteger();
        var before = CoarseTerrainTileCache.timingSnapshot();
        try (var workers = Executors.newFixedThreadPool(3)) {
            try {
                var owner = workers.submit(() -> CoarseTerrainTileCache.coordinateInFlight(shared, () -> {
                    loads.incrementAndGet();
                    started.countDown();
                    try {
                        assertTrue(release.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException failure) {
                        Thread.currentThread().interrupt();
                        throw new java.util.concurrent.CancellationException();
                    }
                    return tile(shared, (short) 74);
                }));
                assertTrue(started.await(5, TimeUnit.SECONDS));
                var cancelled = workers.submit(() -> CoarseTerrainTileCache.coordinateInFlight(shared, () -> {
                    loads.incrementAndGet();
                    return tile(shared, (short) 80);
                }));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (CoarseTerrainTileCache.timingSnapshot().inFlightWaits() == before.inFlightWaits()
                        && System.nanoTime() < deadline) Thread.sleep(1);
                assertTrue(cancelled.cancel(true));
                var remaining = workers.submit(() -> CoarseTerrainTileCache.coordinateInFlight(shared, () -> {
                    loads.incrementAndGet();
                    return tile(shared, (short) 90);
                }));
                deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (CoarseTerrainTileCache.timingSnapshot().inFlightWaits() < before.inFlightWaits() + 2
                        && System.nanoTime() < deadline) Thread.sleep(1);
                assertEquals(before.inFlightWaits() + 2, CoarseTerrainTileCache.timingSnapshot().inFlightWaits());
                release.countDown();
                assertSame(owner.get(5, TimeUnit.SECONDS), remaining.get(5, TimeUnit.SECONDS));
                assertEquals(1, loads.get());
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void failedLoaderReleasesItsClaimForTheNextRequest() {
        var shared = key(6);
        assertEquals(null, CoarseTerrainTileCache.coordinateInFlight(shared, () -> {
            throw new IllegalStateException("模拟采样后端异常");
        }));
        var expected = tile(shared, (short) 88);
        assertSame(expected, CoarseTerrainTileCache.coordinateInFlight(shared, () -> expected));
    }
}
