package net.shiroha233.roadweaver.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ServerTickTimingStatsTest {
    @Test
    void diagnosticsAreDisabledUntilTheExplicitOnPropertyIsSet() {
        String previous = System.getProperty("roadweaver.serverTickTimings");
        try {
            System.clearProperty("roadweaver.serverTickTimings");
            assertNull(ServerTickTimingStats.createIfEnabled());
            System.setProperty("roadweaver.serverTickTimings", "off");
            assertNull(ServerTickTimingStats.createIfEnabled());
            System.setProperty("roadweaver.serverTickTimings", "on");
            assertNotNull(ServerTickTimingStats.createIfEnabled());
        } finally {
            if (previous == null) System.clearProperty("roadweaver.serverTickTimings");
            else System.setProperty("roadweaver.serverTickTimings", previous);
        }
    }

    @Test
    void completeCallIncludesWorkAfterTheRoadConstructionCallback() {
        var clock = new AtomicLong();
        var summaries = new ArrayList<ServerTickTimingStats.Summary>();
        var stats = new ServerTickTimingStats(clock::get, summaries::add);
        var order = new ArrayList<String>();
        stats.measureTick(() -> {
            order.add("vanilla");
            clock.addAndGet(3);
            order.add("fabric-start");
            clock.addAndGet(5);
            order.add("road-construction");
            clock.addAndGet(7);
            order.add("later-fabric-end");
            clock.addAndGet(11);
        });
        stats.flush();
        assertEquals(List.of("vanilla", "fabric-start", "road-construction", "later-fabric-end"), order);
        var summary = summaries.getFirst();
        assertEquals(1, summary.windowTicks());
        assertEquals(26, summary.windowTotalNanos());
        assertEquals(26, summary.maximumNanos());
        assertEquals(0, summary.totalFailedTicks());
    }

    @Test
    void fullWindowsAndTheStopTailPreserveTotalsAndAllTimeMaximum() {
        var clock = new AtomicLong();
        var summaries = new ArrayList<ServerTickTimingStats.Summary>();
        var stats = new ServerTickTimingStats(clock::get, summaries::add);
        for (int i = 1; i <= 200; i++) {
            int elapsed = i;
            stats.measureTick(() -> clock.addAndGet(elapsed));
        }
        assertEquals(1, summaries.size());
        var first = summaries.getFirst();
        assertEquals(200, first.windowTicks());
        assertEquals(20_100, first.windowTotalNanos());
        assertEquals(200, first.windowMaxNanos());
        assertEquals(200, first.totalTicks());
        stats.measureTick(() -> clock.addAndGet(9));
        stats.measureTick(() -> clock.addAndGet(3));
        assertEquals(1, summaries.size(), "不足一个窗口时等待停服补发");
        stats.flush();
        stats.flush();
        assertEquals(2, summaries.size(), "重复停服不重报空窗口");
        var tail = summaries.getLast();
        assertEquals(2, tail.windowTicks());
        assertEquals(12, tail.windowTotalNanos());
        assertEquals(9, tail.windowMaxNanos());
        assertEquals(202, tail.totalTicks());
        assertEquals(20_112, tail.totalNanos());
        assertEquals(200, tail.maximumNanos());
    }

    @Test
    void percentilesUseOnlyThisWindowAndCountStrictlyOverFiftyMilliseconds() {
        var clock = new AtomicLong();
        var reports = new ArrayList<ServerTickTimingStats.Summary>();
        var stats = new ServerTickTimingStats(clock::get, reports::add);
        for (int i = 200; i > 0; i--) {
            long duration = i * 1_000_000L;
            stats.measureTick(() -> clock.addAndGet(duration));
        }
        assertEquals(new ServerTickTimingStats.Distribution(100_000_000, 190_000_000, 198_000_000, 200_000_000, 150),
                reports.getFirst().distribution());
        for (long duration : List.of(50_000_001L, 50_000_000L, 1L)) {
            stats.measureTick(() -> clock.addAndGet(duration));
        }
        stats.flush();
        assertEquals(new ServerTickTimingStats.Distribution(50_000_000, 50_000_001, 50_000_001, 50_000_001, 1),
                reports.getLast().distribution());
    }

    @Test
    void aTickExceptionIsCountedInFinallyAndPropagatesUnchanged() {
        var clock = new AtomicLong();
        var summaries = new ArrayList<ServerTickTimingStats.Summary>();
        var stats = new ServerTickTimingStats(clock::get, summaries::add);
        var failure = new IllegalStateException("original-tick-failure");
        assertSame(failure, assertThrows(IllegalStateException.class, () -> stats.measureTick(() -> {
            clock.addAndGet(31);
            throw failure;
        })));
        stats.flush();
        var summary = summaries.getFirst();
        assertEquals(1, summary.windowTicks());
        assertEquals(31, summary.totalNanos());
        assertEquals(1, summary.windowFailedTicks());
        assertEquals(1, summary.totalFailedTicks());
    }

    @Test
    void aSinkErrorCannotReplaceTheOriginalTickErrorAtTheWindowBoundary() {
        var clock = new AtomicLong();
        var summaries = new ArrayList<ServerTickTimingStats.Summary>();
        var stats = new ServerTickTimingStats(clock::get, summary -> {
            summaries.add(summary);
            throw new AssertionError("broken-diagnostic-sink");
        });
        for (int i = 0; i < 199; i++) stats.measureTick(() -> clock.addAndGet(1));
        var original = new AssertionError("original-tick-error");
        assertSame(original, assertThrows(AssertionError.class, () -> stats.measureTick(() -> {
            clock.addAndGet(17);
            throw original;
        })));
        assertEquals(1, summaries.size());
        assertEquals(200, summaries.getFirst().totalTicks());
        assertEquals(216, summaries.getFirst().totalNanos());
        assertEquals(1, summaries.getFirst().totalFailedTicks());
        stats.flush();
        assertEquals(1, summaries.size(), "失败的诊断窗口也清空，不能反复冲击停服");
    }

    @Test
    void aBrokenDiagnosticSinkDoesNotPreventNormalTicksOrLaterWindows() {
        var clock = new AtomicLong();
        var calls = new AtomicInteger();
        var summaries = new ArrayList<ServerTickTimingStats.Summary>();
        var stats = new ServerTickTimingStats(clock::get, summary -> {
            summaries.add(summary);
            throw new IllegalStateException("broken-window-sink");
        });
        for (int i = 0; i < 400; i++) {
            assertDoesNotThrow(() -> stats.measureTick(() -> {
                calls.incrementAndGet();
                clock.addAndGet(2);
            }));
        }
        assertEquals(400, calls.get());
        assertEquals(2, summaries.size());
        assertEquals(400, summaries.getLast().totalTicks());
        assertEquals(800, summaries.getLast().totalNanos());
        assertEquals(0, summaries.getLast().totalFailedTicks());
        assertEquals(200, summaries.getLast().windowTicks());
    }

    @Test
    void aPartialWindowSinkFailureDoesNotInterruptStopping() {
        var clock = new AtomicLong();
        var reports = new AtomicInteger();
        var stats = new ServerTickTimingStats(clock::get, summary -> {
            reports.incrementAndGet();
            throw new AssertionError("broken-stop-sink");
        });
        stats.measureTick(() -> clock.addAndGet(5));
        assertDoesNotThrow(stats::flush);
        assertDoesNotThrow(stats::flush);
        assertEquals(1, reports.get());
    }

    @Test
    void separateServersHaveIndependentCountersAndMaxima() {
        var clock = new AtomicLong();
        var firstReports = new ArrayList<ServerTickTimingStats.Summary>();
        var secondReports = new ArrayList<ServerTickTimingStats.Summary>();
        var first = new ServerTickTimingStats(clock::get, firstReports::add);
        var second = new ServerTickTimingStats(clock::get, secondReports::add);
        first.measureTick(() -> clock.addAndGet(400));
        first.flush();
        second.measureTick(() -> clock.addAndGet(7));
        second.flush();
        assertEquals(1, firstReports.getFirst().totalTicks());
        assertEquals(400, firstReports.getFirst().maximumNanos());
        assertEquals(1, secondReports.getFirst().totalTicks());
        assertEquals(7, secondReports.getFirst().maximumNanos());
    }
}
