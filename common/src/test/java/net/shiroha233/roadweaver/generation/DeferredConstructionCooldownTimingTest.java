/* 文件职责：验证延迟施工冷却只累计真实经过的刻数，并区分续跑与空等。 */
package net.shiroha233.roadweaver.generation;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DeferredConstructionCooldownTimingTest {
    @Test
    void repeatedUnloadedWindowsAreCombinedWithoutPerTickLogs() {
        var events = new ArrayList<DeferredConstructionCooldownTiming.Event>();
        var timing = new DeferredConstructionCooldownTiming("world-a", events::add);
        for (int window = 0; window < 3; window++) {
            timing.begin("waiting-loaded-chunks", 9, 20, 12);
            for (int tick = 0; tick < 9; tick++) timing.tick(true, false, 20);
        }
        assertTrue(events.isEmpty());
        timing.flush("world-cleared", 20);

        assertEquals(1, events.size());
        assertEquals(new DeferredConstructionCooldownTiming.Ticks(3, 27, 27, 27, 0, 27), events.getFirst().ticks());
        assertEquals(36, events.getFirst().waitingProbes());
        assertEquals(20, events.getFirst().pending());
    }

    @Test
    void resumedSlicesAreWorkAndTheDrainedFinalTickIsNotACooldownSkip() {
        var events = new ArrayList<DeferredConstructionCooldownTiming.Event>();
        var timing = new DeferredConstructionCooldownTiming("world-a", events::add);
        timing.begin("slice-pending", 9, 3, 0);
        timing.tick(true, true, 3);
        timing.tick(true, false, 2);
        timing.tick(false, true, 0);
        timing.flush("queue-drained", 0);

        assertEquals(new DeferredConstructionCooldownTiming.Ticks(1, 9, 3, 2, 2, 1), events.getFirst().ticks());
        assertEquals(3, events.getFirst().pendingAtStart());
        assertEquals(0, events.getFirst().pending());
    }

    @Test
    void reasonChangesFlushThePreviousWindowAndImmediateDrainWaitsZeroTicks() {
        var events = new ArrayList<DeferredConstructionCooldownTiming.Event>();
        var timing = new DeferredConstructionCooldownTiming("world-a", events::add);
        timing.begin("waiting-loaded-chunks", 9, 5, 5);
        timing.tick(true, false, 5);
        timing.begin("slice-pending", 9, 4, 0);
        timing.flush("queue-drained", 0);

        assertEquals(1, events.size());
        assertEquals("waiting-loaded-chunks", events.getFirst().reason());
        assertEquals("reason-changed", events.getFirst().end());
        assertEquals(1, events.getFirst().ticks().skipped());
    }

    @Test
    void intervalReportPreservesTheRemainderOfTheCurrentCooldown() {
        var events = new ArrayList<DeferredConstructionCooldownTiming.Event>();
        var timing = new DeferredConstructionCooldownTiming("world-a", events::add);
        for (int window = 0; window < 12; window++) {
            timing.begin("waiting-loaded-chunks", 9, 1, 1);
            for (int tick = 0; tick < 9; tick++) timing.tick(true, false, 1);
        }
        assertEquals(1, events.size());
        assertEquals("interval", events.getFirst().end());
        timing.flush("world-cleared", 1);

        assertEquals(2, events.size());
        assertEquals(108, events.stream().mapToInt(event -> event.ticks().observed()).sum());
        assertEquals(108, events.stream().mapToInt(event -> event.ticks().skipped()).sum());
        assertEquals(108, events.stream().mapToInt(event -> event.ticks().scheduled()).sum());
    }

    @Test
    void clearingAWorldAndStartingAnotherDoesNotMergeTheirCounters() {
        var oldEvents = new ArrayList<DeferredConstructionCooldownTiming.Event>();
        var newEvents = new ArrayList<DeferredConstructionCooldownTiming.Event>();
        var old = new DeferredConstructionCooldownTiming("world-a", oldEvents::add);
        old.begin("slice-pending", 9, 8, 0);
        old.tick(true, true, 7);
        old.flush("world-cleared", 7);
        var fresh = new DeferredConstructionCooldownTiming("world-b", newEvents::add);
        fresh.begin("waiting-loaded-chunks", 9, 2, 2);
        fresh.tick(true, false, 2);
        fresh.begin("batch-interval", 0, 1, 0);

        assertEquals(new DeferredConstructionCooldownTiming.Ticks(1, 9, 1, 1, 1, 0), oldEvents.getFirst().ticks());
        assertEquals(new DeferredConstructionCooldownTiming.Ticks(1, 9, 1, 1, 0, 1), newEvents.getFirst().ticks());
        assertEquals("drain-resumed", newEvents.getFirst().end());
    }
}
