/* 文件职责：验证整网施工计时兼容分批快照与跨刻续建。 */
package net.shiroha233.roadweaver.generation;

import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InitialRoadCoverageTimingTest {
    @Test
    void laterSnapshotsRefreshCoverageWithoutRestartingTheTimer() {
        var timing = new InitialRoadCoverageTiming();
        timing.includeSnapshot(4, Set.of(1L, 2L), 1_000_000L);
        timing.includeSnapshot(7, Set.of(2L, 3L, 4L), 9_000_000L);

        assertEquals(7, timing.roads());
        assertEquals(3, timing.chunks());
        assertEquals(-1, timing.recordFirstPlacement(1L, 9_000_000L));
        assertEquals(8, timing.drainMillis(9_000_000L));
    }

    @Test
    void firstPlacementIsRecordedOnceIncludingAResumedChunk() {
        var timing = new InitialRoadCoverageTiming();
        timing.includeSnapshot(1, Set.of(1L, 2L), 1_000_000L);

        assertEquals(-1, timing.recordFirstPlacement(0, 2_000_000L));
        assertTrue(timing.waitingForPavement());
        assertFalse(timing.awaiting(0));
        assertTrue(timing.awaiting(2));
        assertEquals(4, timing.recordFirstPlacement(1, 5_000_000L));
        assertFalse(timing.waitingForPavement());
        assertFalse(timing.awaiting(2));
        assertEquals(-1, timing.recordFirstPlacement(2, 8_000_000L));
        assertEquals(4, timing.firstChunkMillis());
    }

    @Test
    void worldgenAndBackfillCanOnlyClaimOneFirstChunk() {
        var timing = new InitialRoadCoverageTiming();
        timing.includeSnapshot(1, Set.of(0L, -1L), 1_000_000L);
        long winners = LongStream.range(0, 32).parallel()
                .map(i -> timing.recordFirstPlacement(-(i % 2), 2_000_000L))
                .filter(millis -> millis == 1L).count();
        assertEquals(1, winners);
    }

    @Test
    void drainedCoverageCanStartANewIndependentMeasurement() {
        var timing = new InitialRoadCoverageTiming();
        timing.includeSnapshot(1, Set.of(1L, 2L), 1_000_000L);
        timing.recordFirstPlacement(1, 3_000_000L);
        timing.reset();
        timing.includeSnapshot(3, Set.of(1L, 2L, 3L), 10_000_000L);

        assertTrue(timing.active());
        assertEquals(3, timing.roads());
        assertEquals(3, timing.chunks());
        assertEquals(-1, timing.firstChunkMillis());
    }
}
