package net.shiroha233.roadweaver.planning.path;

import net.shiroha233.roadweaver.core.model.PlannedPathKey;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.sub.TerrainSamplingMode;
import net.shiroha233.roadweaver.core.model.PlannedRoute;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.planning.terrain.RoadTerrainPlanningPort;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** 通过可控写盘顺序验证规划缓存批写、更新与删除竞态。 */
final class PlannedPathCacheBatchWriteTest {
    @Test
    void rejectedWriterSubmissionDoesNotLeakThePendingCount() throws Exception {
        PlannedPathCache.clearAll();
        var writerField = PlannedPathCache.class.getDeclaredField("WRITE_EXECUTOR");
        var pendingField = PlannedPathCache.class.getDeclaredField("PENDING_WRITES");
        writerField.setAccessible(true);
        pendingField.setAccessible(true);
        Object previous = writerField.get(null);
        var pending = (AtomicInteger) pendingField.get(null);
        int before = pending.get();
        var rejected = java.util.concurrent.Executors.newSingleThreadExecutor();
        rejected.shutdown();
        try {
            writerField.set(null, rejected);
            var memory = new ConcurrentHashMap<PlannedPathKey, PlannedPathCache.Entry>();
            var store = new RecordingStore(0, false, null);
            assertThrows(java.util.concurrent.RejectedExecutionException.class, () ->
                    PlannedPathCache.registerInternal(memory, store, "fp", Map.of(connection(9000), path(9000)), null));
            assertEquals(before, pending.get());
            assertEquals(path(9000), memory.get(PlannedPathKey.of(connection(9000))).path());
        } finally {
            writerField.set(null, previous);
        }
    }

    @Test
    void stoppingDoesNotRecreateAReleasedWriter() throws Exception {
        boolean wasStopping = net.shiroha233.roadweaver.runtime.RoadLifecycle.isStopping();
        PlannedPathCache.clearAll();
        var writerField = PlannedPathCache.class.getDeclaredField("WRITE_EXECUTOR");
        writerField.setAccessible(true);
        assertEquals(null, writerField.get(null));
        try {
            net.shiroha233.roadweaver.runtime.RoadLifecycle.beginStopping();
            var memory = new ConcurrentHashMap<PlannedPathKey, PlannedPathCache.Entry>();
            assertThrows(java.util.concurrent.RejectedExecutionException.class, () ->
                    PlannedPathCache.registerInternal(memory, new RecordingStore(0, false, null), "fp",
                            Map.of(connection(9100), path(9100)), null));
            assertEquals(null, writerField.get(null));
            var pending = PlannedPathCache.class.getDeclaredField("PENDING_WRITES");
            pending.setAccessible(true);
            assertEquals(0, ((AtomicInteger) pending.get(null)).get());
        } finally {
            if (!wasStopping) net.shiroha233.roadweaver.runtime.RoadLifecycle.beginStarting();
        }
    }

    @Test
    void publishingANewVersionDoesNotWaitForTheOldFileWrite() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var disk = new ConcurrentHashMap<PlannedPathKey, List<BlockPos>>();
        var memory = new ConcurrentHashMap<PlannedPathKey, PlannedPathCache.Entry>();
        var connection = connection(5000);
        var before = path(5000);
        var after = path(5001);
        PlannedPathStore store = new PlannedPathStore() {
            public Optional<List<BlockPos>> load(PlannedPathKey key, String fingerprint) { return Optional.ofNullable(disk.get(key)); }
            public void delete(PlannedPathKey key) { disk.remove(key); }
            public void save(PlannedPathKey key, String fingerprint, List<BlockPos> path) throws IOException {
                if (path.equals(before)) {
                    entered.countDown();
                    try {
                        if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("写盘夹具未释放");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IOException(interrupted);
                    }
                }
                disk.put(key, path);
            }
        };
        try {
            PlannedPathCache.registerInternal(memory, store, "fp", Map.of(connection, before), null);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var publication = java.util.concurrent.CompletableFuture.runAsync(() ->
                    PlannedPathCache.registerInternal(memory, store, "fp", Map.of(connection, after), null));
            publication.get(1, TimeUnit.SECONDS);
            assertEquals(after, memory.get(PlannedPathKey.of(connection)).path());
            release.countDown();
            PlannedPathCache.clearAll();
            assertEquals(after, disk.get(PlannedPathKey.of(connection)));
        } finally {
            release.countDown();
        }
    }

    @Test
    void queuedOldWritesCannotRestoreDiscardedPathsOrOverwriteNewerPaths() throws Exception {
        int workers = PlannedPathCache.writeExecutorCapacity();
        var entered = new CountDownLatch(workers);
        var release = new CountDownLatch(1);
        var disk = new ConcurrentHashMap<PlannedPathKey, List<BlockPos>>();
        var memory = new ConcurrentHashMap<PlannedPathKey, PlannedPathCache.Entry>();
        PlannedPathStore store = new PlannedPathStore() {
            public Optional<List<BlockPos>> load(PlannedPathKey key, String fingerprint) {
                return Optional.ofNullable(disk.get(key));
            }
            public void save(PlannedPathKey key, String fingerprint, List<BlockPos> path) throws IOException {
                if (path.getFirst().getX() < 0) {
                    entered.countDown();
                    try {
                        if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("测试未释放写线程");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IOException(interrupted);
                    }
                }
                disk.put(key, path);
            }
            public void delete(PlannedPathKey key) { disk.remove(key); }
        };
        try {
            for (int i = 1; i <= workers; i++) {
                PlannedPathCache.registerInternal(memory, store, "fp", Map.of(connection(-100 * i), path(-100 * i)), null);
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var updated = connection(100);
            var discarded = connection(200);
            PlannedPathCache.registerInternal(memory, store, "fp",
                    Map.of(updated, path(100), discarded, path(200)), null);
            var newer = path(101);
            PlannedPathCache.registerInternal(memory, store, "fp", Map.of(updated, newer), null);
            PlannedPathCache.discardInternal(memory, store, PlannedPathKey.of(discarded));
            release.countDown();
            PlannedPathCache.clearAll();
            assertEquals(newer, disk.get(PlannedPathKey.of(updated)));
            assertEquals(null, disk.get(PlannedPathKey.of(discarded)));
        } finally {
            release.countDown();
        }
    }

    @Test
    void batchPublicationKeepsChosenModesWithTheirStations() {
        var key = connection(100);
        var path = new PlannedRoute(path(100), List.of(PlannedRoute.Mode.ROAD,
                PlannedRoute.Mode.TUNNEL, PlannedRoute.Mode.ROAD));
        var result = new RoadTerrainPlanningPort.Result(TerrainSamplingMode.COARSE_CORRIDOR, Map.of(key, path));
        var memory = new ConcurrentHashMap<PlannedPathKey, PlannedPathCache.Entry>();
        // 从规划批次复制到生成缓存，两次复制都必须保留模式，坐标相等还不够。
        PlannedPathCache.registerInternal(memory, null, null, result.paths(), null);
        var retained = assertInstanceOf(PlannedRoute.class, memory.get(PlannedPathKey.of(key)).path());
        assertEquals(path, retained);
        assertEquals(PlannedRoute.Mode.TUNNEL, retained.modeAt(1));
    }

    private static StructureConnection connection(int x) {
        return new StructureConnection(new BlockPos(x, 64, 0), new BlockPos(x + 100, 64, 400));
    }

    private static List<BlockPos> path(int x) {
        return List.of(new BlockPos(x, 64, 0), new BlockPos(x + 50, 64, 200),
                new BlockPos(x + 100, 64, 400));
    }

    /** 测试存储记录写线程和写入次数，并可使指定键写入失败。 */
    private static final class RecordingStore implements PlannedPathStore {
        private final CountDownLatch latch;
        private final boolean failKey;
        private final PlannedPathKey failingKey;
        private final Set<String> writerThreads = ConcurrentHashMap.newKeySet();
        private final AtomicInteger saves = new AtomicInteger();

        private RecordingStore(int expectedSaves, boolean failKey, PlannedPathKey failingKey) {
            this.latch = new CountDownLatch(expectedSaves);
            this.failKey = failKey;
            this.failingKey = failingKey;
        }

        @Override
        public Optional<List<BlockPos>> load(PlannedPathKey key, String fingerprint) {
            return Optional.empty();
        }

        @Override
        public void save(PlannedPathKey key, String fingerprint, List<BlockPos> path) throws IOException {
            writerThreads.add(Thread.currentThread().getName());
            try {
                saves.incrementAndGet();
                if (failKey && key.equals(failingKey)) {
                    throw new IOException("regression: deliberate persistence failure");
                }
            } finally {
                latch.countDown();
            }
        }

        @Override
        public void delete(PlannedPathKey key) {
        }
    }

    @Test
    void batchRegisterWritesOffThePlanningThreadWithinCapacity() throws Exception {
        int routes = 8;
        Map<StructureConnection, List<BlockPos>> paths = new HashMap<>();
        for (int i = 0; i < routes; i++) {
            paths.put(connection(i * 10), path(i * 10));
        }
        RecordingStore store = new RecordingStore(routes, false, null);
        ConcurrentHashMap<PlannedPathKey, PlannedPathCache.Entry> memory = new ConcurrentHashMap<>();

        PlannedPathCache.registerInternal(memory, store, "fingerprint", paths, null);

        // 登记返回时所有路径已在内存可读，写盘可以仍在进行。

        assertEquals(routes, memory.size());
        for (StructureConnection connection : paths.keySet()) {
            PlannedPathCache.Entry entry = memory.get(PlannedPathKey.of(connection));
            assertNotNull(entry);
            assertEquals(paths.get(connection), entry.path());
        }

        assertTrue(store.latch.await(10, TimeUnit.SECONDS), "all persistence writes must finish");
        assertEquals(routes, store.saves.get());
        int capacity = PlannedPathCache.writeExecutorCapacity();
        assertTrue(capacity >= 1 && capacity <= 4, "writer pool must be bounded: " + capacity);
        assertTrue(store.writerThreads.size() <= capacity,
                "distinct writer threads " + store.writerThreads.size()
                        + " must not exceed pool capacity " + capacity);
    }

    @Test
    void failedPersistenceKeepsTheMemoryPath() throws Exception {
        Map<StructureConnection, List<BlockPos>> paths = new HashMap<>();
        StructureConnection ok = connection(1000);
        StructureConnection failing = connection(2000);
        paths.put(ok, path(1000));
        paths.put(failing, path(2000));

        RecordingStore store = new RecordingStore(2, true, PlannedPathKey.of(failing));
        ConcurrentHashMap<PlannedPathKey, PlannedPathCache.Entry> memory = new ConcurrentHashMap<>();

        PlannedPathCache.registerInternal(memory, store, "fingerprint", paths, null);

        // 写盘失败前后的内存路径都应保留。

        assertEquals(path(2000), memory.get(PlannedPathKey.of(failing)).path());
        assertTrue(store.latch.await(10, TimeUnit.SECONDS));
        assertEquals(path(2000), memory.get(PlannedPathKey.of(failing)).path());
        assertEquals(2, store.saves.get());
    }
}
