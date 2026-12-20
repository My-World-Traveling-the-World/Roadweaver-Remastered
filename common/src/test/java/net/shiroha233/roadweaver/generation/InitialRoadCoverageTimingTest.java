/* 文件职责：验证整网施工计时兼容分批快照与跨刻续建。 */
package net.shiroha233.roadweaver.generation;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InitialRoadCoverageTimingTest {
    @Test
    void laterSnapshotsRefreshCoverageWithoutRestartingTheTimer() {
        var timing = new InitialRoadCoverageTiming();
        timing.includeSnapshot(4, 18, 1_000_000L);
        timing.includeSnapshot(7, 31, 9_000_000L);

        assertEquals(7, timing.roads());
        assertEquals(31, timing.chunks());
        assertEquals(8, timing.drainMillis(9_000_000L));
    }

    @Test
    void firstPlacementIsRecordedOnceIncludingAResumedChunk() {
        var timing = new InitialRoadCoverageTiming();
        timing.includeSnapshot(1, 2, 1_000_000L);

        assertFalse(timing.recordFirstPlacement(0, 2_000_000L));
        assertTrue(timing.recordFirstPlacement(1, 5_000_000L));
        assertFalse(timing.recordFirstPlacement(1, 8_000_000L));
        assertEquals(4, timing.firstChunkMillis());
    }

    @Test
    void drainedCoverageCanStartANewIndependentMeasurement() {
        var timing = new InitialRoadCoverageTiming();
        timing.includeSnapshot(1, 2, 1_000_000L);
        timing.recordFirstPlacement(1, 3_000_000L);
        timing.reset();
        timing.includeSnapshot(3, 9, 10_000_000L);

        assertTrue(timing.active());
        assertEquals(3, timing.roads());
        assertEquals(9, timing.chunks());
        assertEquals(-1, timing.firstChunkMillis());
    }
}
