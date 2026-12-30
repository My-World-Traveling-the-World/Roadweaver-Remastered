/* 文件职责：直接驱动实际 READY 门面的运行态，守住同 tick 准入、暂停和清理接线。 */
package net.shiroha233.roadweaver.planning;

import net.shiroha233.roadweaver.persistence.files.InitialGenerationCheckpointStore.InitialArea;
import net.shiroha233.roadweaver.planning.ReadinessRegionTable.Entry;
import net.shiroha233.roadweaver.planning.ReadinessRegionTable.Snapshot;
import net.shiroha233.roadweaver.planning.ReadinessRegionTable.State;
import net.shiroha233.roadweaver.planning.RoadPlanningReadinessIndex.RegionKey;
import net.shiroha233.roadweaver.planning.RoadPlanningReadinessIndex.WorldKey;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class ReadinessIndexStateTest {
    @Test
    void initialCoverageIncludesOnlyWholeRegionsInsideTheSavedArea() {
        // 原范围 x=[-64,0]、z=[0,64]。只与外侧区块相交的区域仍须独立规划。
        var saved = new InitialArea(-32, 32, 32);
        assertTrue(RoadPlanningReadinessIndex.coverageContainsRegion(saved, -2, 0));
        assertTrue(RoadPlanningReadinessIndex.coverageContainsRegion(saved, -1, 1));
        assertFalse(RoadPlanningReadinessIndex.coverageContainsRegion(saved, 0, 1));
        assertFalse(RoadPlanningReadinessIndex.coverageContainsRegion(saved, -1, 2));
        assertFalse(RoadPlanningReadinessIndex.coverageContainsRegion(saved, 8, 8));
        assertFalse(RoadPlanningReadinessIndex.coverageContainsRegion(saved, Integer.MAX_VALUE, 0));
        assertFalse(RoadPlanningReadinessIndex.coverageContainsRegion(null, -1, 1));
    }

    @Test
    void filteredAndTerminalConnectionsNeedNoPathButPlannedConnectionsDo() {
        var a = net.minecraft.core.BlockPos.ZERO;
        var b = a.east(32);
        for (var status : net.shiroha233.roadweaver.core.model.ConnectionStatus.values()) {
            var edge = new net.shiroha233.roadweaver.core.model.StructureConnection(a, b, status);
            boolean pending = status == net.shiroha233.roadweaver.core.model.ConnectionStatus.PLANNED
                    || status == net.shiroha233.roadweaver.core.model.ConnectionStatus.GENERATING;
            assertEquals(!pending, RoadPlanningReadinessIndex.regionPlanningDataReady(java.util.List.of(edge),
                    connection -> true, connection -> false), status.toString());
            assertTrue(RoadPlanningReadinessIndex.regionPlanningDataReady(java.util.List.of(edge),
                    connection -> true, connection -> true));
        }
    }

    @BeforeEach
    @AfterEach
    void clear() { RoadPlanningReadinessIndex.clearRuntime(); }

    @Test
    void fourAdjacentRequestsUseOneExactRectangleAndEachKeepsItsOwnCompletion(@TempDir Path dir) throws Exception {
        var store = ReadinessCoverageStore.open(dir.resolve("ready.txt"), "test");
        var world = new WorldKey("minecraft:overworld", 17L);
        var keys = List.of(new RegionKey(world, 0, 0), new RegionKey(world, -1, 0),
                new RegionKey(world, 0, -1), new RegionKey(world, -1, -1));
        for (var key : keys) enqueue(key);
        var batch = RoadPlanningReadinessIndex.claimBatch(store, world, 8);
        assertEquals(keys, batch);
        var bounds = ReadinessPlanningBatch.bounds(batch);
        assertArrayEquals(new int[]{-1024, -1024, 1023, 1023}, bounds.toArray());
        assertEquals(128L * 128, bounds.widthBlocks() * bounds.depthBlocks() / 256);
        assertEquals(new Snapshot(0, 4, 0, 0), supply(world));
        assertTrue(RoadPlanningReadinessIndex.claimBatch(store, world, 8).isEmpty());
        assertEquals(0, store.size());
        assertEquals(4, collection("ACTIVE").size());
        RoadPlanningReadinessIndex.setRuntimePausedForDimension(true);
        assertEquals(new Snapshot(4, 0, 0, 0), supply(world));
        assertEquals(new HashSet<>(keys), new HashSet<>(collection("QUEUE")));
    }

    @Test
    void sixAdjacentRegionsShareAnExactWindowOnlyWhenSixLanesAreFree(@TempDir Path dir) throws Exception {
        var world = new WorldKey("minecraft:overworld", 21L);
        for (int width : List.of(2, 3)) {
            var keys = new java.util.ArrayList<RegionKey>();
            for (int x = 0; x < width; x++) {
                for (int z = 0; z < 6 / width; z++) keys.add(new RegionKey(world, x + 2, z - 7));
            }
            for (var first : keys) {
                var six = ReadinessPlanningBatch.select(first, 8, keys::contains);
                assertEquals(first, six.getFirst());
                assertEquals(6, six.size());
                assertEquals(Set.copyOf(keys), Set.copyOf(six));
                assertEquals(6, ReadinessPlanningBatch.topologyCores(six).size());
                // 旧的四区加两区会扫描 16 + 12 个区域，合批后只需 4×5。
                assertEquals(20L * 512 * 512, ReadinessPlanningBatch.bounds(six).area());
                for (int lanes : List.of(1, 2, 4, 5)) {
                    var partial = ReadinessPlanningBatch.select(first, lanes, keys::contains);
                    assertEquals(Math.min(lanes, 4), partial.size());
                }
            }
        }

        var store = ReadinessCoverageStore.open(dir.resolve("ready.txt"), "test");
        for (int x = 2; x <= 5; x++) {
            enqueue(new RegionKey(world, x, -6));
            enqueue(new RegionKey(world, x, -7));
        }
        assertEquals(6, RoadPlanningReadinessIndex.claimBatch(store, world, 8).size());
        assertEquals(2, RoadPlanningReadinessIndex.claimBatch(store, world, 2).size());
        assertEquals(new Snapshot(0, 8, 0, 0), supply(world));
        assertEquals(0, store.size());
        RoadPlanningReadinessIndex.setRuntimePausedForDimension(true);
        assertEquals(new Snapshot(8, 0, 0, 0), supply(world));
    }

    @Test
    void retriesOtherWorldsCoveredRegionsAndHolesDoNotJoinTheBatch(@TempDir Path dir) throws Exception {
        var store = ReadinessCoverageStore.open(dir.resolve("ready.txt"), "test");
        var world = new WorldKey("minecraft:overworld", 1L);
        var other = new WorldKey("minecraft:overworld", 2L);
        var first = new RegionKey(world, -1, 0);
        var east = new RegionKey(world, 0, 0);
        var west = new RegionKey(world, -2, 0);
        var next = new RegionKey(world, -3, 0);
        var south = new RegionKey(world, -1, 1);
        var foreign = new RegionKey(other, -1, -1);
        var beyond = new RegionKey(world, 1, 0);
        for (var key : List.of(first, foreign, east, west, next, south, beyond)) enqueue(key);
        store.markReady(0L);
        table().get(south).attempts = 1;
        assertTrue(RoadPlanningReadinessIndex.claimBatch(store, world, 0).isEmpty());
        assertEquals(List.of(first, west), RoadPlanningReadinessIndex.claimBatch(store, world, 2));
        assertEquals(List.of(next), RoadPlanningReadinessIndex.claimBatch(store, world, 4));
        assertEquals(State.READY, table().get(east).state());
        assertEquals(List.of(south), RoadPlanningReadinessIndex.claimBatch(store, world, 4));
        assertEquals(List.of(beyond), RoadPlanningReadinessIndex.claimBatch(store, world, 4));
        assertEquals(List.of(foreign), RoadPlanningReadinessIndex.claimBatch(store, other, 4));
        assertEquals(1, store.size());
    }

    private static void enqueue(RegionKey key) throws Exception {
        assertNull(table().putIfAbsent(key, new Entry(State.QUEUED)));
        collection("QUEUE").add(key);
    }

    @Test
    void everyLocalRequestPatternPreservesTheExactPaddedUnion() {
        var world = new WorldKey("minecraft:overworld", 3L);
        var center = new RegionKey(world, -1, -1);
        var neighbors = new java.util.ArrayList<RegionKey>();
        for (int x = -2; x <= 0; x++) for (int z = -2; z <= 0; z++) {
            var key = new RegionKey(world, x, z);
            if (!key.equals(center)) neighbors.add(key);
        }
        for (int mask = 0; mask < 256; mask++) {
            var requested = new HashSet<RegionKey>();
            requested.add(center);
            for (int i = 0; i < neighbors.size(); i++) if ((mask & (1 << i)) != 0) requested.add(neighbors.get(i));
            for (int lanes = 1; lanes <= 8; lanes++) {
                var batch = ReadinessPlanningBatch.select(center, lanes, requested::contains);
                assertEquals(center, batch.getFirst());
                assertTrue(requested.containsAll(batch));
                assertTrue(batch.size() <= lanes);
                assertEquals(batch.size(), new HashSet<>(batch).size());
                var padded = new HashSet<RegionKey>();
                for (var key : batch) for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++) {
                    padded.add(new RegionKey(world, key.regionX() + x, key.regionZ() + z));
                }
                var bounds = ReadinessPlanningBatch.bounds(batch);
                assertEquals(padded.size() * 512L * 512L, bounds.widthBlocks() * bounds.depthBlocks());
                for (var key : padded) {
                    int x = key.regionX() * 512, z = key.regionZ() * 512;
                    assertTrue(bounds.contains(x, z) && bounds.contains(x + 511, z + 511));
                }
            }
        }
    }

    @Test
    void sameTickAdmissionSeesGrowthAndCompletionWithoutWaitingForAnotherTick() throws Exception {
        Object world = world(1);
        long tick = RoadPlanningReadinessIndex.currentTickForTest();
        assertFalse(saturated(world));
        Object lastKey = null;
        Entry lastEntry = null;
        for (int i = 0; i < 512; i++) {
            lastKey = key(world, i);
            lastEntry = new Entry(State.QUEUED);
            assertNull(table().putIfAbsent(lastKey, lastEntry));
            collection("QUEUE").add(lastKey);
        }
        assertEquals(tick, RoadPlanningReadinessIndex.currentTickForTest());
        assertTrue(saturated(world), "同一 tick 中新增的 512 个区域必须立即计入，不能复用空队列缓存");
        assertTrue(table().transition(lastKey, lastEntry, State.READY));
        collection("QUEUE").remove(lastKey);
        assertFalse(saturated(world));
        assertTrue(table().transition(lastKey, lastEntry, State.QUEUED));
        collection("QUEUE").add(lastKey);
        assertTrue(saturated(world));
    }

    @Test
    void actualSupplySeparatesWorldsDispatchAndUniqueBacklog() throws Exception {
        Object world = world(1), other = world(2);
        for (int i = 0; i < 512; i++) {
            Object otherKey = key(other, i);
            assertNull(table().putIfAbsent(otherKey, new Entry(State.QUEUED)));
            collection("QUEUE").add(otherKey);
        }
        Object queued = key(world, 0), planning = key(world, 1), ready = key(world, 2), failed = key(world, 3);
        assertNull(table().putIfAbsent(queued, new Entry(State.QUEUED)));
        assertNull(table().putIfAbsent(planning, new Entry(State.PLANNING)));
        assertNull(table().putIfAbsent(ready, new Entry(State.READY)));
        assertNull(table().putIfAbsent(failed, new Entry(State.FAILED)));
        collection("QUEUE").add(queued);
        collection("ACTIVE").add(planning);
        assertEquals(new Snapshot(1, 1, 1, 1), supply(world));
        assertEquals(new Snapshot(512, 0, 0, 0), supply(other));
        assertFalse(saturated(world));
        assertTrue(saturated(other));
        table().markDispatched(ready);
        assertEquals(new Snapshot(1, 1, 0, 1), supply(world));
    }

    @Test
    void queueDuplicatesAndActiveOverlapCannotConsumeExtraAdmissionSlots() throws Exception {
        Object world = world(1);
        for (int i = 0; i < 511; i++) {
            Object key = key(world, i);
            table().putIfAbsent(key, new Entry(State.QUEUED));
            collection("QUEUE").add(key);
            collection("QUEUE").add(key);
            collection("ACTIVE").add(key);
        }
        assertEquals(1_022, collection("QUEUE").size());
        assertEquals(new Snapshot(511, 0, 0, 0), supply(world));
        assertFalse(saturated(world));
        Object last = key(world, 511);
        table().putIfAbsent(last, new Entry(State.PLANNING));
        collection("ACTIVE").add(last);
        assertEquals(new Snapshot(511, 1, 0, 0), supply(world));
        assertTrue(saturated(world));
    }

    @Test
    void actualPauseRequeuesPlanningAndKeepsOtherStatesAndDispatch() throws Exception {
        Object world = world(1), other = world(2);
        Object a = key(world, 0), b = key(world, 1), c = key(world, 2), d = key(world, 3), e = key(other, 0);
        Entry running = new Entry(State.PLANNING), second = new Entry(State.PLANNING);
        CompletableFuture<Void> future = new CompletableFuture<>();
        running.planningFuture = future;
        running.attempts = 2;
        table().putIfAbsent(a, running);
        table().putIfAbsent(b, new Entry(State.QUEUED));
        table().putIfAbsent(c, new Entry(State.READY));
        table().putIfAbsent(d, new Entry(State.FAILED));
        table().putIfAbsent(e, second);
        table().markDispatched(c);
        collection("ACTIVE").add(a);
        collection("ACTIVE").add(e);
        collection("QUEUE").add(b);
        RoadPlanningReadinessIndex.setRuntimePausedForDimension(true);
        assertTrue(future.isCancelled());
        assertNull(running.planningFuture);
        assertEquals(2, running.attempts);
        assertEquals(new Snapshot(2, 0, 0, 1), supply(world));
        assertEquals(new Snapshot(1, 0, 0, 0), supply(other));
        assertEquals(java.util.Set.of(a, b, e), new HashSet<>(collection("QUEUE")));
        assertTrue(collection("ACTIVE").isEmpty());
        assertEquals(3, collection("QUEUE").size());
        RoadPlanningReadinessIndex.setRuntimePausedForDimension(true);
        RoadPlanningReadinessIndex.setRuntimePausedForDimension(false);
        assertEquals(3, collection("QUEUE").size());
        assertEquals(State.READY, table().get(c).state());
        assertTrue(table().get(c).dispatched());
    }

    @Test
    void actualClearCancelsWorkAndLateCompletionCannotChangeNewSession() throws Exception {
        Object world = world(1), key = key(world, 2);
        Entry old = new Entry(State.PLANNING);
        old.planningFuture = new CompletableFuture<>();
        table().putIfAbsent(key, old);
        collection("ACTIVE").add(key);
        CountDownLatch callbackEntered = new CountDownLatch(1), release = new CountDownLatch(1);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var late = old.planningFuture.handleAsync((value, failure) -> {
                callbackEntered.countDown();
                try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { throw new AssertionError(e); }
                try { return table().transition(key, old, State.READY); }
                catch (Exception e) { throw new AssertionError(e); }
            }, executor);
            try {
                RoadPlanningReadinessIndex.clearRuntime();
                assertTrue(old.planningFuture.isCancelled());
                assertTrue(callbackEntered.await(5, TimeUnit.SECONDS));
                assertEquals(0, table().size());
                assertTrue(collection("ACTIVE").isEmpty());
                assertTrue(collection("QUEUE").isEmpty());
                Entry fresh = new Entry(State.QUEUED);
                assertNull(table().putIfAbsent(key, fresh));
                release.countDown();
                assertFalse(late.get(5, TimeUnit.SECONDS));
                assertSame(fresh, table().get(key));
                assertEquals(new Snapshot(1, 0, 0, 0), supply(world));
            } finally { release.countDown(); }
        }
    }

    @Test
    void clearingWorldCachesDetachesLateQueriesFromTheNewSession() throws Exception {
        Object world = world(1), other = world(2);
        var connection = new net.shiroha233.roadweaver.core.model.StructureConnection(
                net.minecraft.core.BlockPos.ZERO, net.minecraft.core.BlockPos.ZERO.east(32));
        var old = new ReadinessPathCache(() -> 0L);
        pathCaches().put(world, old);
        var otherCache = new ReadinessPathCache(() -> 0L);
        pathCaches().put(other, otherCache);
        assertNull(otherCache.get(connection, () -> null));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var late = executor.submit(() -> old.get(connection, () -> {
                entered.countDown();
                try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { throw new AssertionError(e); }
                return List.of(connection.from(), connection.to());
            }));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                RoadPlanningReadinessIndex.clearRuntime();
                assertTrue(pathCaches().isEmpty());
                var fresh = new ReadinessPathCache(() -> 0L);
                pathCaches().put(world, fresh);
                assertNull(fresh.get(connection, () -> null));
                release.countDown();
                assertEquals(List.of(connection.from(), connection.to()), late.get(5, TimeUnit.SECONDS));
                assertSame(fresh, pathCaches().get(world));
                assertNull(fresh.get(connection, () -> fail("旧会话结果不能覆盖新会话缺路径状态")));
                assertFalse(pathCaches().containsKey(other));
            } finally { release.countDown(); }
        }
    }

    // 只反射运行态边界，实际的饱和、供给、暂停和清理方法照常执行。
    @SuppressWarnings("unchecked")
    private static ReadinessRegionTable<Object, Object> table() throws Exception {
        var field = RoadPlanningReadinessIndex.class.getDeclaredField("ENTRIES");
        field.setAccessible(true);
        return (ReadinessRegionTable<Object, Object>) field.get(null);
    }

    @SuppressWarnings("unchecked")
    private static Collection<Object> collection(String name) throws Exception {
        var field = RoadPlanningReadinessIndex.class.getDeclaredField(name);
        field.setAccessible(true);
        return (Collection<Object>) field.get(null);
    }

    @SuppressWarnings("unchecked")
    private static Map<Object, ReadinessPathCache> pathCaches() throws Exception {
        var field = RoadPlanningReadinessIndex.class.getDeclaredField("PLANNED_PATHS");
        field.setAccessible(true);
        return (Map<Object, ReadinessPathCache>) field.get(null);
    }

    private static Object world(long seed) throws Exception {
        var constructor = Class.forName(RoadPlanningReadinessIndex.class.getName() + "$WorldKey")
                .getDeclaredConstructor(String.class, long.class);
        constructor.setAccessible(true);
        return constructor.newInstance("minecraft:overworld", seed);
    }

    private static Object key(Object world, int x) throws Exception {
        var constructor = Class.forName(RoadPlanningReadinessIndex.class.getName() + "$RegionKey")
                .getDeclaredConstructor(world.getClass(), int.class, int.class);
        constructor.setAccessible(true);
        return constructor.newInstance(world, x, -1);
    }

    private static Object invoke(String name, Object world) throws Exception {
        var method = RoadPlanningReadinessIndex.class.getDeclaredMethod(name, world.getClass());
        method.setAccessible(true);
        return method.invoke(null, world);
    }
    private static boolean saturated(Object world) throws Exception { return (boolean) invoke("backlogSaturated", world); }
    private static Snapshot supply(Object world) throws Exception { return (Snapshot) invoke("supplySnapshot", world); }
}
