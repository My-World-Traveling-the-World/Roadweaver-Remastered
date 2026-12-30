/* 文件职责：验证就绪路径缓存的刷新、连接隔离、路径快照和查询失败重试。 */
package net.shiroha233.roadweaver.planning;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.PlannedRoute;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.planning.RoadPlanningReadinessIndex.RegionKey;
import net.shiroha233.roadweaver.planning.RoadPlanningReadinessIndex.WorldKey;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class ReadinessPathCacheTest {
    private static final BlockPos START = new BlockPos(0, 64, 0);
    private static final BlockPos END = new BlockPos(32, 64, 0);
    private static final StructureConnection CONNECTION = new StructureConnection(START, END);
    private static final WorldKey WORLD = new WorldKey("minecraft:overworld", 5L);

    @Test
    void regionsSubmitOnlyTheirOwnColumnsIncludingReturnsAndTerminalRoutes() {
        var positions = List.of(new BlockPos(-513, 9, 511), new BlockPos(-512, 7, 0),
                new BlockPos(0, 1, -1), new BlockPos(-1, 8, 511), new BlockPos(-1, 10, 511));
        var route = new ReadinessPathCache.IndexedPath(positions);
        var terminal = new StructureConnection(START, END, ConnectionStatus.FAILED);
        var second = new ReadinessPathCache.IndexedPath(List.of(new BlockPos(-1, 0, 511),
                new BlockPos(-2, 24, 5), new BlockPos(-1, 23, 512)));
        var missing = new StructureConnection(START.above(), END);
        var columns = RoadPlanningReadinessIndex.streamPositions(new RegionKey(WORLD, -1, 0),
                List.of(CONNECTION, missing, terminal),
                edge -> edge == CONNECTION ? route : edge == terminal ? second : null);
        assertEquals(List.of(new BlockPos(-512, 0, 0), new BlockPos(-1, 0, 511), new BlockPos(-2, 0, 5)), columns);
        assertEquals(List.of(positions.get(0)), route.inRegion(-2, 0));
        assertEquals(List.of(positions.get(2)), route.inRegion(0, -1));
        assertTrue(route.inRegion(0, 0).isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> route.inRegion(-1, 0).clear());
    }

    @Test
    void longRouteUsesOneIndexAcrossRegionQueriesAndRefreshes() {
        var clock = new AtomicLong();
        var cache = new ReadinessPathCache(clock::get);
        var points = java.util.stream.IntStream.range(-2048, 2048).mapToObj(x -> new BlockPos(x, 64, 0)).toList();
        var path = new PlannedRoute(points, java.util.Collections.nCopies(points.size(), PlannedRoute.Mode.ROAD));
        var version = new Object();
        var first = cache.indexed(CONNECTION, key -> version, () -> path);
        var collected = new ArrayList<BlockPos>();
        for (int x = -4; x < 4; x++) {
            clock.addAndGet(2_000L);
            var next = cache.indexed(CONNECTION, key -> version, () -> path);
            assertSame(first, next);
            var columns = RoadPlanningReadinessIndex.streamPositions(new RegionKey(WORLD, x, 0),
                    List.of(CONNECTION), edge -> next);
            assertEquals(512, columns.size());
            collected.addAll(columns);
        }
        assertEquals(points.stream().map(p -> p.atY(0)).toList(), collected);
        var updated = new Object();
        var detour = cache.indexed(CONNECTION, key -> updated, () -> List.of(START.north(600), END));
        assertNotSame(first, detour);
        assertTrue(detour.inRegion(-1, 0).isEmpty());
        assertEquals(List.of(START.north(600)), detour.inRegion(0, -2));
        assertNull(cache.indexed(CONNECTION, key -> null, () -> null));
    }

    @Test
    void replacementAndDiscardInvalidateBothHitsAndMissesInsideTheRefreshWindow() {
        var published = new HashMap<PlannedPathKey, Object>();
        var route = PlannedPathKey.of(CONNECTION);
        var cache = new ReadinessPathCache(() -> 0L);
        assertNull(cache.get(CONNECTION, published::get, () -> null));
        var other = new StructureConnection(START, END.above());
        assertNull(cache.get(other, published::get, () -> null));
        published.put(route, new Object());
        var first = List.of(START, END);
        assertEquals(first, cache.get(CONNECTION, published::get, () -> first));
        assertNull(cache.get(other, published::get, () -> fail("相同起点的另一条路仍复用缺失记录")));
        var detour = List.of(START, START.north(600), END);
        published.put(PlannedPathKey.of(END, START), new Object());
        assertEquals(detour, cache.get(CONNECTION, published::get, () -> detour));
        published.put(PlannedPathKey.of(other), new Object());
        assertEquals(detour, cache.get(CONNECTION, published::get, () -> fail("更新其他道路不应影响相邻区域")));
        published.remove(route);
        assertNull(cache.get(CONNECTION, published::get, () -> null));
    }

    @Test
    void readingAcrossPublicationOrWithdrawalUsesTheLatestPathImmediately() {
        var cache = new ReadinessPathCache(() -> 0L);
        var published = new HashMap<PlannedPathKey, Object>();
        var route = PlannedPathKey.of(CONNECTION);
        var latest = List.of(START, START.north(16), END);
        var queries = new AtomicInteger();
        assertEquals(latest, cache.get(CONNECTION, published::get, () -> {
            if (queries.incrementAndGet() == 1) {
                published.put(route, new Object());
                return null;
            }
            return latest;
        }));
        assertEquals(2, queries.get());
        published.put(route, new Object());
        assertNull(cache.get(CONNECTION, published::get, () -> {
            if (published.remove(route) != null) return latest;
            return null;
        }));
        assertNull(cache.get(CONNECTION, published::get, () -> fail("当次撤回结果应复用")));
    }

    @Test
    void sustainedUpdatesReturnTheLatestReadWithoutCachingAnUnstablePath() {
        var cache = new ReadinessPathCache(() -> 0L);
        var loads = new AtomicInteger();
        var result = cache.get(CONNECTION, ignored -> new Object(), () -> {
            int count = loads.incrementAndGet();
            assertTrue(count <= 3, "同一路持续改写时应结束重读");
            return List.of(START, START.north(count), END);
        });
        assertEquals(List.of(START, START.north(3), END), result);
        assertEquals(3, loads.get());
    }

    @Test
    void transientPublicationDuringADiskReadDoesNotLeaveAPositiveHit() {
        var cache = new ReadinessPathCache(() -> 0L);
        var loads = new AtomicInteger();
        assertNull(cache.get(CONNECTION, ignored -> null,
                () -> loads.incrementAndGet() == 1 ? List.of(START, END) : null));
        assertEquals(2, loads.get());
    }

    @Test
    void positiveAndMissingPathsRefreshAtTwoSeconds() {
        var clock = new AtomicLong();
        var cache = new ReadinessPathCache(clock::get);
        var loads = new AtomicInteger();
        List<BlockPos> path = cache.get(CONNECTION, () -> {
            loads.incrementAndGet();
            return List.of(START, END);
        });
        clock.set(1_999);
        assertSame(path, cache.get(CONNECTION, () -> fail("两秒内应复用已有路径")));
        clock.set(2_000);
        assertNull(cache.get(CONNECTION, () -> {
            loads.incrementAndGet();
            return null;
        }));
        clock.set(3_999);
        assertNull(cache.get(CONNECTION, () -> fail("缺路径也应等待刷新窗口")));
        clock.set(4_000);
        assertNull(cache.get(CONNECTION, () -> {
            loads.incrementAndGet();
            return List.of();
        }));
        clock.set(5_999);
        assertNull(cache.get(CONNECTION, () -> fail("空路径与缺路径使用同一刷新规则")));
        clock.set(6_000);
        assertEquals(path, cache.get(CONNECTION, () -> {
            loads.incrementAndGet();
            return List.of(START, END);
        }));
        assertEquals(4, loads.get());
    }

    @Test
    void keysKeepDirectionHeightStatusAndImmutableEndpointCoordinates() {
        var cache = new ReadinessPathCache(() -> 0L);
        var mutableStart = new BlockPos.MutableBlockPos(START.getX(), START.getY(), START.getZ());
        var mutableEnd = new BlockPos.MutableBlockPos(END.getX(), END.getY(), END.getZ());
        List<BlockPos> original = cache.get(new StructureConnection(mutableStart, mutableEnd),
                () -> List.of(START, END));
        mutableStart.move(0, 1, 0);
        mutableEnd.move(0, 1, 0);
        assertSame(original, cache.get(CONNECTION, () -> fail("端点移动不能改写已保存的键")));

        var alternatives = List.of(
                new StructureConnection(END, START),
                new StructureConnection(START.above(), END),
                new StructureConnection(START, END.above()),
                new StructureConnection(START, END, ConnectionStatus.GENERATING));
        var loads = new AtomicInteger();
        for (StructureConnection connection : alternatives) {
            List<BlockPos> expected = List.of(connection.from(), connection.to());
            assertEquals(expected, cache.get(connection, () -> {
                loads.incrementAndGet();
                return expected;
            }));
        }
        assertEquals(alternatives.size(), loads.get());
        assertSame(original, cache.get(CONNECTION, () -> fail("其它连接不能覆盖原路径")));
    }

    @Test
    void loadedListBecomesAnImmutableSnapshot() {
        var cache = new ReadinessPathCache(() -> 0L);
        var source = new ArrayList<>(List.of(START, END));
        List<BlockPos> path = cache.get(CONNECTION, () -> source);
        source.clear();
        assertEquals(List.of(START, END), path);
        assertThrows(UnsupportedOperationException.class, () -> path.add(START));
        assertSame(path, cache.get(CONNECTION, () -> fail("快照仍在刷新窗口内")));
    }

    @Test
    void expiredQueryFailurePropagatesAndTheNextQueryRetries() {
        var clock = new AtomicLong();
        var cache = new ReadinessPathCache(clock::get);
        cache.get(CONNECTION, () -> List.of(START, END));
        clock.set(2_000);
        var failure = new IllegalStateException("路径存储暂不可读");
        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> cache.get(CONNECTION, () -> { throw failure; })));
        List<BlockPos> updated = List.of(START, START.east(), END);
        assertEquals(updated, cache.get(CONNECTION, () -> updated));
        assertEquals(updated, cache.get(CONNECTION, () -> fail("成功重读后应复用新快照")));
    }
}
