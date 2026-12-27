/* 文件职责：核对长刻采样边界，防止同一刻及相邻超时刻反复抓栈。 */
package net.shiroha233.roadweaver.runtime;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ServerTickStallProbeTest {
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
