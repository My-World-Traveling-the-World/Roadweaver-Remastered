/* 文件职责：验证就绪路径缓存的刷新、连接隔离、路径快照和查询失败重试。 */
package net.shiroha233.roadweaver.planning;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.StructureConnection;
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
