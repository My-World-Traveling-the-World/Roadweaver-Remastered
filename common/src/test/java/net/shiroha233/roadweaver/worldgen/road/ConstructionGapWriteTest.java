/* 文件职责：用真实缺口存储与可控闩锁验证后台提交、非阻塞领取、取消和关服排空。 */
package net.shiroha233.roadweaver.worldgen.road;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ConstructionGapReport;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.persistence.RoadReplacement;
import net.shiroha233.roadweaver.persistence.chunk.RoadChunkStore;
import net.shiroha233.roadweaver.persistence.chunk.RoadFingerprint;
import net.shiroha233.roadweaver.persistence.chunk.RoadSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class ConstructionGapWriteTest {
    @TempDir Path directory;

    @Test void blockedDurabilityKeepsForegroundFreeAndPublishesTheDependencyGroupBeforeRefresh() throws Exception {
        var entered = new CountDownLatch(1);
        var allowCommit = new CountDownLatch(1);
        var pending = new AtomicInteger(1);
        var refreshed = new AtomicInteger();
        var donor = road(1, SpanType.BRIDGE);
        var branch = road(3, SpanType.NETWORK_REUSE);
        long id = RoadFingerprint.compute(donor), branchId = RoadFingerprint.compute(branch);
        try (var worker = Executors.newSingleThreadExecutor();
             var foreground = Executors.newSingleThreadExecutor();
             var store = new RoadChunkStore(directory)) {
            store.addRoads(List.of(donor, branch));
            RoadSnapshot before = store.peekSnapshot();
            Object version = before.entries().get(id).constructionVersion();
            try (var write = new ConstructionGapWrite<>(
                    action -> CompletableFuture.supplyAsync(action, worker), () -> true, active -> {
                        var report = new ConstructionGapReport(donor, List.of(4, 5));
                        assertEquals(RoadChunkStore.GapOutcome.APPLIED,
                                store.mergeConstructionGaps(Map.of(id, latest -> {
                                    entered.countDown();
                                    await(allowCommit);
                                    return report.mergeInto(latest);
                                })).outcome());
                        active.run();
                        refreshed.incrementAndGet();
                        return store.peekSnapshot();
                    }, pending::decrementAndGet, "真实落盘")) {
                try {
                    assertTrue(entered.await(5, TimeUnit.SECONDS), "后台必须确实持有缺口合并写锁");
                    assertNull(foreground.submit(write::poll).get(5, TimeUnit.SECONDS),
                            "持久化被阻塞时前台领取必须立即让出");
                    var marked = new AtomicBoolean();
                    assertFalse(foreground.submit(() -> store.tryCommitConstruction(
                            id, version, () -> marked.set(true))).get(5, TimeUnit.SECONDS),
                            "另一块结案也不能等待持有中的写锁");
                    assertFalse(marked.get());
                    assertSame(before, store.peekSnapshot());
                    assertFalse(before.byFingerprint(id).hasProtectedGap());
                    assertFalse(before.byFingerprint(branchId).hasProtectedGap());
                    assertEquals(0, refreshed.get());
                    assertEquals(1, pending.get());
                    allowCommit.countDown();
                    worker.submit(() -> {}).get(5, TimeUnit.SECONDS);
                    RoadSnapshot after = write.poll();
                    assertNotNull(after);
                    assertNotSame(before, after);
                    assertTrue(hasGap(after.byFingerprint(id), 4));
                    assertTrue(hasGap(after.byFingerprint(branchId), 4),
                            "供体及借道支路须由同一笔提交同时发布");
                    assertEquals(1, refreshed.get());
                    assertEquals(0, pending.get());
                    var currentMark = new AtomicBoolean();
                    assertSame(version, after.entries().get(id).constructionVersion(),
                            "增加拒建缺口保留原施工版本，不能连带撤销同路已完成区块");
                    assertTrue(store.tryCommitConstruction(id, after.entries().get(id).constructionVersion(),
                            () -> currentMark.set(true)));
                    assertTrue(currentMark.get());
                } finally {
                    allowCommit.countDown();
                }
            }
        }
        try (var reopened = new RoadChunkStore(directory)) {
            assertTrue(hasGap(reopened.loadByFingerprint(id), 4));
            assertTrue(hasGap(reopened.loadByFingerprint(branchId), 4),
                    "领取新计划之前两条路的缺口已经真实落盘");
        }
    }

    @Test void competingDurableReplacementCannotBlockAConstructionMarkOrAcceptItsOldVersion() throws Exception {
        var entered = new CountDownLatch(1);
        var allowCommit = new CountDownLatch(1);
        var original = road(1, null);
        var changed = new RoadData(original.width(), original.roadType(), original.materials(),
                original.slabMaterials(), original.roadSegmentList(), original.spans(),
                Collections.nCopies(original.roadSegmentList().size(), 65),
                original.ownerA2dKey(), original.ownerB2dKey());
        long id = RoadFingerprint.compute(original);
        try (var worker = Executors.newSingleThreadExecutor();
             var foreground = Executors.newSingleThreadExecutor();
             var store = new RoadChunkStore(directory, (roads, reopened) -> {
                 entered.countDown();
                 await(allowCommit);
                 return true;
             })) {
            store.addRoad(original);
            var before = store.peekSnapshot();
            Object oldVersion = before.entries().get(id).constructionVersion();
            var replacement = worker.submit(() -> store.replaceRoads(List.of(new RoadReplacement(id, changed))));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS), "普通改线须确实进入同步撤账的持久化段");
                var marked = new AtomicBoolean();
                assertFalse(foreground.submit(() -> store.tryCommitConstruction(id, oldVersion,
                        () -> marked.set(true))).get(5, TimeUnit.SECONDS));
                assertFalse(marked.get());
                assertSame(before, store.peekSnapshot(), "台账撤销落盘前不能提前发布新路");
                allowCommit.countDown();
                assertFalse(replacement.get(5, TimeUnit.SECONDS).changed().isEmpty());
                assertFalse(store.tryCommitConstruction(id, oldVersion, () -> marked.set(true)));
                assertFalse(marked.get(), "真实施工版本改变后旧任务不得抢回完成记录");
                assertTrue(store.tryCommitConstruction(id,
                        store.peekSnapshot().entries().get(id).constructionVersion(), () -> marked.set(true)));
                assertTrue(marked.get());
            } finally {
                allowCommit.countDown();
            }
        }
    }

    @Test void queuedReportsFromTheSameOldRoadMergeAgainstTheLatestCommittedSnapshot() {
        var queued = new ArrayDeque<Runnable>();
        var pending = new AtomicInteger(2);
        var original = road(1, null);
        long id = RoadFingerprint.compute(original);
        try (var store = new RoadChunkStore(directory)) {
            store.addRoad(original);
            java.util.function.Function<Supplier<RoadChunkStore.GapOutcome>,
                    CompletableFuture<RoadChunkStore.GapOutcome>> submit = action -> {
                var result = new CompletableFuture<RoadChunkStore.GapOutcome>();
                queued.add(() -> result.complete(action.get()));
                return result;
            };
            try (var first = new ConstructionGapWrite<>(submit, () -> true,
                         active -> store.mergeConstructionGaps(Map.of(id,
                                 new ConstructionGapReport(original, List.of(4))::mergeInto)).outcome(),
                         pending::decrementAndGet, "第一份旧稿");
                 var second = new ConstructionGapWrite<>(submit, () -> true,
                         active -> store.mergeConstructionGaps(Map.of(id,
                                 new ConstructionGapReport(original, List.of(8))::mergeInto)).outcome(),
                         pending::decrementAndGet, "第二份旧稿")) {
                for (int attempt = 0; attempt < 20; attempt++) {
                    assertNull(first.poll());
                    assertNull(second.poll());
                }
                assertEquals(2, queued.size(), "等待领取不能重复提交");
                queued.remove().run();
                assertEquals(RoadChunkStore.GapOutcome.APPLIED, first.poll());
                assertNull(second.poll());
                queued.remove().run();
                assertEquals(RoadChunkStore.GapOutcome.APPLIED, second.poll());
                assertEquals(0, pending.get());
            }
        }
        try (var reopened = new RoadChunkStore(directory)) {
            var saved = reopened.loadByFingerprint(id);
            assertTrue(hasGap(saved, 4));
            assertTrue(hasGap(saved, 8), "第二份旧稿只能合并，不能覆盖先提交的缺口");
        }
    }

    @Test void cancellingAQueuedTaskReleasesItsLeaseAndNeverRunsTheWrite() {
        var queued = new AtomicReference<Supplier<Integer>>();
        var result = new CompletableFuture<Integer>();
        var pending = new AtomicInteger(1);
        var calls = new AtomicInteger();
        var write = new ConstructionGapWrite<>(action -> {
            queued.set(action);
            return result;
        }, () -> true, active -> calls.incrementAndGet(), pending::decrementAndGet, "排队取消");
        assertNull(write.poll());
        write.close();
        write.close();
        assertTrue(result.isCancelled());
        assertEquals(0, pending.get());
        assertThrows(CancellationException.class, queued.get()::get);
        assertEquals(0, calls.get());
        assertThrows(CancellationException.class, write::poll);
    }

    @Test void earlyFutureCancellationKeepsTheLeaseUntilTheRunningSupplierActuallyExits() throws Exception {
        var entered = new CountDownLatch(1);
        var allowExit = new CountDownLatch(1);
        var pending = new AtomicInteger(1);
        var returned = new AtomicReference<CompletableFuture<Integer>>();
        try (var worker = Executors.newSingleThreadExecutor()) {
            var write = new ConstructionGapWrite<>(action -> {
                var result = CompletableFuture.supplyAsync(action, worker);
                returned.set(result);
                return result;
            }, () -> true, active -> {
                entered.countDown();
                await(allowExit);
                return 1;
            }, pending::decrementAndGet, "执行中取消");
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertTrue(returned.get().cancel(false));
                assertTrue(returned.get().isDone());
                write.close();
                assertEquals(1, pending.get(), "Future 取消不能冒充后台写盘已退出");
                allowExit.countDown();
                worker.submit(() -> {}).get(5, TimeUnit.SECONDS);
                assertEquals(0, pending.get());
                assertThrows(CancellationException.class, write::poll);
            } finally {
                allowExit.countDown();
                write.close();
            }
        }
    }

    @Test void storeCloseWaitsForTheActualWriteAfterTheWaiterHasBeenCancelled() throws Exception {
        var entered = new CountDownLatch(1);
        var allowCommit = new CountDownLatch(1);
        var closeEntered = new CountDownLatch(1);
        var pending = new AtomicInteger(1);
        var original = road(1, null);
        long id = RoadFingerprint.compute(original);
        try (var worker = Executors.newSingleThreadExecutor();
             var closing = Executors.newSingleThreadExecutor();
             var store = new RoadChunkStore(directory)) {
            store.addRoad(original);
            var write = new ConstructionGapWrite<>(action -> CompletableFuture.supplyAsync(action, worker),
                    () -> true, active -> store.mergeConstructionGaps(Map.of(id, latest -> {
                        entered.countDown();
                        await(allowCommit);
                        return new ConstructionGapReport(original, List.of(4)).mergeInto(latest);
                    })).outcome(),
                    pending::decrementAndGet, "真实退出排空");
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                write.close();
                var closed = closing.submit(() -> {
                    closeEntered.countDown();
                    store.close();
                });
                assertTrue(closeEntered.await(5, TimeUnit.SECONDS));
                assertFalse(closed.isDone(), "关闭必须等待持锁事务真正退出");
                assertEquals(1, pending.get());
                allowCommit.countDown();
                closed.get(5, TimeUnit.SECONDS);
                worker.submit(() -> {}).get(5, TimeUnit.SECONDS);
                assertEquals(0, pending.get());
                assertNull(store.peekSnapshot());
            } finally {
                allowCommit.countDown();
                write.close();
            }
        }
        try (var reopened = new RoadChunkStore(directory)) {
            assertTrue(hasGap(reopened.loadByFingerprint(id), 4));
        }
    }

    @Test void rejectedSubmissionReleasesTheLeaseAndAllowsAFreshAttempt() {
        var pending = new AtomicInteger(1);
        assertThrows(RejectedExecutionException.class, () -> new ConstructionGapWrite<Integer>(
                action -> { throw new RejectedExecutionException("工作池暂时拒收"); },
                () -> true, active -> 1, pending::decrementAndGet, "拒收"));
        assertEquals(0, pending.get());
        pending.incrementAndGet();
        try (var retry = new ConstructionGapWrite<Integer>(
                action -> CompletableFuture.completedFuture(action.get()), () -> true,
                active -> 2, pending::decrementAndGet, "重新排队")) {
            assertEquals(2, retry.poll());
            assertEquals(0, pending.get());
        }
    }

    @Test void failedWriteNeverProducesARefreshResultAndCanBeRetried() {
        var pending = new AtomicInteger(1);
        var result = new CompletableFuture<Integer>();
        try (var write = new ConstructionGapWrite<Integer>(action -> {
            try { result.complete(action.get()); }
            catch (RuntimeException failure) { result.completeExceptionally(failure); }
            return result;
        }, () -> true, active -> {
            throw new IllegalStateException("模拟磁盘失败");
        }, pending::decrementAndGet, "失败重试")) {
            var failed = assertThrows(CompletionException.class, write::poll);
            assertEquals("模拟磁盘失败", failed.getCause().getMessage());
            assertEquals(0, pending.get());
        }
    }

    @Test void aLostOwnerAfterDurableCommitCannotRefreshOrClaimTheOldWorldResult() {
        var pending = new AtomicInteger(1);
        var alive = new AtomicBoolean(true);
        var refreshed = new AtomicInteger();
        var original = road(1, null);
        long id = RoadFingerprint.compute(original);
        try (var store = new RoadChunkStore(directory)) {
            store.addRoad(original);
            try (var write = new ConstructionGapWrite<Integer>(action -> {
                var result = new CompletableFuture<Integer>();
                try { result.complete(action.get()); }
                catch (RuntimeException failure) { result.completeExceptionally(failure); }
                return result;
            }, alive::get, active -> {
                assertEquals(RoadChunkStore.GapOutcome.APPLIED, store.mergeConstructionGaps(Map.of(id,
                        new ConstructionGapReport(original, List.of(4))::mergeInto)).outcome());
                alive.set(false);
                active.run();
                return refreshed.incrementAndGet();
            }, pending::decrementAndGet, "世界换代")) {
                assertThrows(CancellationException.class, write::poll);
                assertTrue(hasGap(store.loadByFingerprint(id), 4), "已落盘事务仍保留真实缺口");
                assertEquals(0, refreshed.get(), "迟到回调不得安装旧世界计划");
                assertEquals(0, pending.get());
            }
        }
    }

    private static boolean hasGap(RoadData road, int station) {
        return ConstructionSpanMasks.of(road, 0).protectedGapAt(station);
    }

    private static RoadData road(long owner, SpanType type) {
        var stations = IntStream.range(0, 12).mapToObj(index -> {
            var pos = new BlockPos(index, 64, 0);
            return new RoadSegmentPlacement(pos, List.of(pos));
        }).toList();
        var spans = type == null ? List.<RoadSpan>of()
                : List.of(new RoadSpan(stations.get(2).middlePos(), stations.get(9).middlePos(), type));
        return new RoadData(1, 0, List.of(), List.of(), stations, spans,
                Collections.nCopies(stations.size(), 64), owner, owner + 1);
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(30, TimeUnit.SECONDS)) throw new IllegalStateException("测试未释放施工写盘闩锁");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException("测试写盘任务被中断");
        }
    }
}
