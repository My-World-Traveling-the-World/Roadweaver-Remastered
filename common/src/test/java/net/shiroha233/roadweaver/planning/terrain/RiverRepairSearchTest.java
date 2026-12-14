/* 文件职责：验证河流修复使用实际可行路径，边缘湿段不能提前否决中央旁路。 */
package net.shiroha233.roadweaver.planning.terrain;

import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RiverRepairSearchTest {
    @Test
    void lakeAndRiverStopAtTheFirstContinuousShoulderConflict() {
        var path = path();
        AccurateGradeRepairPlanner.RiverLookup water = (x, z) -> {
            assertTrue(x <= 8, "首段结束后应停止扫描远处水域");
            return z == -2 && x >= 3 && x <= 5;
        };
        var expected = new AccurateGradeRepairPlanner.Violation(1, 3, 0, 4.0D);
        assertEquals(expected, ConflictDetector.findFirstRiverConflict(path, 5, water));
        assertEquals(expected, ConflictDetector.findFirstLakeConflict(path, 5, water::isChannel));
        assertEquals(new AccurateGradeRepairPlanner.Violation(0, 0, 0, 0.0D),
                ConflictDetector.findFirstLakeConflict(path, 5, (x, z) -> x == -2 && z == -2));
    }

    @Test
    void disconnectedBoundaryChannelsDoNotRejectABuildableLocalBypass() {
        var path = path();
        var calls = new AtomicInteger();
        AccurateGradeRepairPlanner.RiverLookup channels = (x, z) ->
                Math.abs(z) == 4 || x == 10 && Math.abs(z) <= 1;
        var repaired = LakeRiverRepair.repairRiverIntersections(path, 1, 4, channels, original -> {
            calls.incrementAndGet();
            return List.of(original.getFirst(), original.getFirst().south(2),
                    original.getLast().south(2), original.getLast());
        });
        assertEquals(1, calls.get(), "两条边缘河道之间仍有旱岸，不得按边缘湿段数量跳过搜索");
        assertNotEquals(path, repaired);
        assertEquals(path.getFirst(), repaired.getFirst());
        assertEquals(path.getLast(), repaired.getLast());
        assertNull(ConflictDetector.findFirstRiverConflict(repaired, 1, channels));
    }

    @Test
    void failedSearchKeepsTheOriginalAndCancellationPropagates() {
        var path = path();
        AccurateGradeRepairPlanner.RiverLookup channels = (x, z) -> x == 10 && Math.abs(z) <= 1;
        assertEquals(path, LakeRiverRepair.repairRiverIntersections(path, 1, 4, channels, original -> null));
        var failure = new CancellationException("取消局部绕河");
        assertSame(failure, assertThrows(CancellationException.class, () ->
                LakeRiverRepair.repairRiverIntersections(path, 1, 4, channels, original -> { throw failure; })));
    }

    private static List<BlockPos> path() {
        return IntStream.rangeClosed(0, 10).mapToObj(index -> new BlockPos(index * 2, 64, 0)).toList();
    }
}
