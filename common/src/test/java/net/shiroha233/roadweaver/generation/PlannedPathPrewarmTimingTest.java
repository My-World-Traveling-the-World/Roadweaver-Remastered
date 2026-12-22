/* 文件职责：验证预热任务的排队、取消、异常及跨世界统计边界。 */
package net.shiroha233.roadweaver.generation;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlannedPathPrewarmTimingTest {
    @Test
    void normalRunSeparatesQueueTimeExecutionAndActualLoadedDrafts() {
        long[] clock = {0};
        var events = new ArrayList<PlannedPathPrewarmTiming.Event>();
        var timing = new PlannedPathPrewarmTiming(1, "world-a", () -> clock[0], events::add);
        clock[0] = 4_000;
        timing.start();
        timing.connections(3);
        timing.reading();
        timing.read(List.of("draft"));
        timing.reading();
        // 正式读取器缺稿返回空列表，不能把非 null 当成预热命中。
        timing.read(List.of());
        timing.reserved();
        clock[0] = 11_000;
        timing.finish(null, true);

        assertEquals(List.of("submitted", "start", "complete"), events.stream().map(PlannedPathPrewarmTiming.Event::stage).toList());
        var complete = events.getLast();
        assertEquals(4_000, complete.queueNanos());
        assertEquals(7_000, complete.executionNanos());
        assertEquals(new PlannedPathPrewarmTiming.Counts(3, 2, 1, 1, 1), complete.counts());
    }

    @Test
    void queuedCancellationHasNoInventedStartOrExecutionTime() {
        long[] clock = {100};
        var events = new ArrayList<PlannedPathPrewarmTiming.Event>();
        var timing = new PlannedPathPrewarmTiming(1, "world-a", () -> clock[0], events::add);
        var completion = new CompletableFuture<Void>();
        completion.whenComplete((ignored, failure) -> timing.finish(failure, true));
        clock[0] = 900;
        completion.cancel(false);
        timing.start();
        timing.finish(null, true);

        assertEquals(List.of("submitted", "cancel"), events.stream().map(PlannedPathPrewarmTiming.Event::stage).toList());
        assertEquals(800, events.getLast().queueNanos());
        assertEquals(-1, events.getLast().executionNanos());
        assertEquals(-1, events.getLast().counts().connections());
    }

    @Test
    void cancellationDuringReadFreezesTheCountsAndCannotBecomeSuccessLater() {
        long[] clock = {0};
        var events = new ArrayList<PlannedPathPrewarmTiming.Event>();
        var timing = new PlannedPathPrewarmTiming(1, "world-a", () -> clock[0], events::add);
        timing.start();
        timing.connections(2);
        timing.reading();
        clock[0] = 200;
        timing.finish(new CompletionException(new CancellationException()), false);
        timing.read(List.of("late-draft"));
        timing.reading();
        timing.finish(null, false);

        assertEquals(3, events.size());
        assertEquals("cancel", events.getLast().stage());
        assertEquals(200, events.getLast().executionNanos());
        assertEquals(new PlannedPathPrewarmTiming.Counts(2, 1, 0, 0, 0), events.getLast().counts());
    }

    @Test
    void staleEpochCompletionIsCancelledAndNewWorldKeepsItsOwnStatistics() {
        var oldEvents = new ArrayList<PlannedPathPrewarmTiming.Event>();
        var newEvents = new ArrayList<PlannedPathPrewarmTiming.Event>();
        var current = new AtomicBoolean(true);
        var old = new PlannedPathPrewarmTiming(1, "world-a", () -> 0L, oldEvents::add);
        var completion = new CompletableFuture<Void>();
        completion.whenComplete((ignored, failure) -> old.finish(failure, current.get()));
        old.start();
        old.connections(8);
        current.set(false);
        var fresh = new PlannedPathPrewarmTiming(2, "world-b", () -> 10L, newEvents::add);
        fresh.start();
        fresh.connections(0);
        fresh.finish(null, true);
        completion.complete(null);

        assertEquals("cancel", oldEvents.getLast().stage());
        assertTrue(oldEvents.getLast().scope().startsWith("world-a/epoch-1/"));
        assertEquals(8, oldEvents.getLast().counts().connections());
        assertEquals("complete", newEvents.getLast().stage());
        assertTrue(newEvents.getLast().scope().startsWith("world-b/epoch-2/"));
        assertEquals(0, newEvents.getLast().counts().connections());
    }

    @Test
    void wrappedFailureRemainsAnErrorEvenWhenEpochAlsoExpires() {
        var events = new ArrayList<PlannedPathPrewarmTiming.Event>();
        var timing = new PlannedPathPrewarmTiming(1, "world-a", () -> 0L, events::add);
        timing.finish(new CompletionException(new IllegalStateException("read-failed")), false);

        assertEquals("error", events.getLast().stage());
        assertEquals("IllegalStateException", events.getLast().failure());
        assertEquals(-1, events.getLast().executionNanos());
    }

    @Test
    void runningWorkerCannotPublishSuccessAfterItsCompletionWasCancelled() throws Exception {
        var events = new CopyOnWriteArrayList<PlannedPathPrewarmTiming.Event>();
        var timing = new PlannedPathPrewarmTiming(1, "world-a", () -> 0L, events::add);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var completion = new CompletableFuture<Void>();
        completion.whenComplete((ignored, failure) -> timing.finish(failure, true));
        try (var worker = Executors.newSingleThreadExecutor()) {
            var actual = worker.submit(() -> {
                timing.start();
                timing.connections(1);
                timing.reading();
                entered.countDown();
                try {
                    release.await();
                    timing.read(List.of("late-draft"));
                    completion.complete(null);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            });
            try {
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                completion.cancel(false);
            } finally {
                release.countDown();
            }
            actual.get(3, TimeUnit.SECONDS);
        }

        assertEquals(List.of("submitted", "start", "cancel"), events.stream().map(PlannedPathPrewarmTiming.Event::stage).toList());
        assertEquals(new PlannedPathPrewarmTiming.Counts(1, 1, 0, 0, 0), events.getLast().counts());
    }
}
