/* 文件职责：核对长刻的三个采样时点、跨刻冷却和取消边界。 */
package net.shiroha233.roadweaver.runtime;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ServerTickStallProbeTest {
    @Test void sameTickHasBoundedFollowUpsAndNeverCatchesUpAfterSleep() {
        long start = 100L;
        assertEquals(1, ServerTickStallProbe.sampleNumber(start, start + 500_000_000L, 0, 0));
        assertEquals(0, ServerTickStallProbe.sampleNumber(start, start + 999_999_999L, start, 1));
        assertEquals(2, ServerTickStallProbe.sampleNumber(start, start + 1_000_000_000L, start, 1));
        assertEquals(3, ServerTickStallProbe.sampleNumber(start, start + 2_000_000_000L, start, 1));
        assertEquals(0, ServerTickStallProbe.sampleNumber(start, start + 8_000_000_000L, start, 3));
        assertEquals(0, ServerTickStallProbe.sampleNumber(0, 3_000_000_000L, start, 1));
        assertEquals(0, ServerTickStallProbe.sampleNumber(start + 1, start + 2_000_000_000L, start, 1));
        assertEquals(1, ServerTickStallProbe.sampleNumber(start + 30_000_000_000L, start + 30_500_000_000L, start, 3));
    }

    @Test void samplesOnlyAnActiveLongTickOncePerInterval() {
        long start = 1_000_000_000L;
        assertFalse(ServerTickStallProbe.due(0, start, 0));
        assertFalse(ServerTickStallProbe.due(start, start + 499_999_999L, 0));
        assertTrue(ServerTickStallProbe.due(start, start + 500_000_000L, 0));
        assertFalse(ServerTickStallProbe.due(start, start + 70_000_000_000L, start));
        assertFalse(ServerTickStallProbe.due(start + 1, start + 1_000_000_000L, start));
        assertTrue(ServerTickStallProbe.due(start + 30_000_000_000L, start + 31_000_000_000L, start));
    }
}
