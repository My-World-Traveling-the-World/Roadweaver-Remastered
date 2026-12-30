/* 文件职责：对照冻结同步事务检查任意暂停的副作用、随机消费、取消与释放次序。 */
package net.shiroha233.roadweaver.pathlogic.construction;

import java.util.*;
import java.util.concurrent.CancellationException;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.shiroha233.roadweaver.decoration.base.Decoration;
import net.shiroha233.roadweaver.decoration.system.DecorationExecutor;
import net.shiroha233.roadweaver.worldgen.road.RoadChunkPlan;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ConstructionTransactionCursorTest {
    @Test void pendingGapCommitYieldsOncePerAdvanceAndClaimsTheDurableRevisionBeforeRepainting() {
        var actual = new AsyncRepair();
        var cursor = new ConstructionTransactionCursor<>(actual);
        assertFalse(cursor.advanceUntil(() -> false));
        assertEquals(ConstructionTransactionCursor.Stage.REPAIR, cursor.stage());
        assertEquals(1, actual.polls);
        actual.revision = "new"; // 后台已发布，但刷新计划尚未领取。
        for (int attempt = 0; attempt < 20; attempt++) {
            assertFalse(cursor.advanceUntil(() -> false));
            assertEquals(attempt + 2, actual.polls);
            assertEquals(ConstructionTransactionCursor.Stage.REPAIR, cursor.stage());
            assertFalse(actual.events.contains("refresh"));
            assertFalse(actual.events.contains("ledger"));
            assertFalse(actual.events.contains("release"));
        }
        actual.ready = true;
        assertTrue(cursor.advanceUntil(() -> false));
        assertEquals(ConstructionTransactionCursor.Stage.CLOSED, cursor.stage());
        assertEquals(1, Collections.frequency(actual.events, "refresh"));
        assertEquals(1, Collections.frequency(actual.events, "process:new"));
        assertEquals(1, Collections.frequency(actual.events, "ledger"));
        assertEquals(1, Collections.frequency(actual.events, "release"));
        assertTrue(actual.events.indexOf("refresh") < actual.events.indexOf("process:new"));
        assertTrue(actual.events.indexOf("process:new") < actual.events.indexOf("ledger"));
    }

    @Test void pendingGapCommitCancellationAndAnUnrelatedNewRevisionNeverSettleTheChunk() {
        for (boolean unloaded : List.of(false, true)) {
            var actual = new AsyncRepair();
            var cursor = new ConstructionTransactionCursor<>(actual);
            assertFalse(cursor.advanceUntil(() -> false));
            if (unloaded) actual.alive = false;
            else {
                actual.ready = true;
                actual.revision = "foreign";
            }
            assertTrue(cursor.advanceUntil(() -> false));
            assertEquals(ConstructionTransactionCursor.Stage.CANCELLED, cursor.stage());
            assertFalse(actual.events.contains("reset"));
            assertFalse(actual.events.contains("process:new"));
            assertFalse(actual.events.contains("ledger"));
            assertEquals(1, Collections.frequency(actual.events, "release"));
            cursor.cancel();
            assertEquals(1, Collections.frequency(actual.events, "release"));
        }
    }

    @Test void asyncRepairTimingCountsPollingWorkAndExcludesTheInterTickWriteWait() {
        var clock = new java.util.concurrent.atomic.AtomicLong();
        var actual = new AsyncRepair() {
            @Override public ConstructionChunkTransaction.RepairStep repairRefusalsSlice() {
                clock.addAndGet(100);
                return super.repairRefusalsSlice();
            }
        };
        var samples = new ArrayList<ConstructionPhaseTiming.Measurement>();
        var measured = ConstructionPhaseTiming.wrap(actual, "异步缺口等待", true, clock::get, samples::add);
        var cursor = new ConstructionTransactionCursor<>(measured);
        assertFalse(cursor.advanceUntil(() -> false));
        clock.addAndGet(50_000_000L);
        assertFalse(cursor.advanceUntil(() -> false));
        clock.addAndGet(50_000_000L);
        actual.ready = true;
        actual.revision = "new";
        assertTrue(cursor.advanceUntil(() -> false));
        assertEquals(1, samples.size());
        assertEquals(100_000_000L, samples.getFirst().waitNanos());
        assertEquals(300L, samples.getFirst().totalNanos());
        assertEquals(300L, samples.getFirst().nanos().get(ConstructionPhaseTiming.Phase.REPAIR));
    }

    @Test void neighborPreparationYieldsBetweenChunksAndFinishesBeforeFirstPaint() {
        var prepared = new ArrayList<Integer>();
        var actual = new Fake(0, 1) {
            @Override public void prepare(String plan) { fail("分片端口不得退回整圈同步准备"); }
            @Override public boolean prepareSlice(String plan) {
                prepared.add(prepared.size());
                return prepared.size() == 9;
            }
        };
        var samples = new ArrayList<ConstructionPhaseTiming.Measurement>();
        var measured = ConstructionPhaseTiming.wrap(actual, "邻块分片准备", true, System::nanoTime, samples::add);
        var cursor = new ConstructionTransactionCursor<>(measured);
        cursor.advance(1);
        for (int index = 0; index < 9; index++) {
            assertFalse(cursor.advanceUntil(() -> true));
            assertEquals(index + 1, prepared.size());
            assertFalse(actual.events.contains("process:old"), "九块保护准备齐全后才能铺路");
        }
        assertEquals(ConstructionTransactionCursor.Stage.PAINT, cursor.stage());
        assertTrue(cursor.runAll());
        assertEquals(java.util.stream.IntStream.range(0, 9).boxed().toList(), prepared,
                "跨刻续跑保持邻块次序且不能重做");
        assertEquals(9, samples.getFirst().calls().get(ConstructionPhaseTiming.Phase.PREPARE));
        assertEquals(1, Collections.frequency(actual.events, "ledger"));
    }

    @Test void revisionChangeAndUnloadDuringPreparationCancelBeforeAnyPaint() {
        for (boolean unload : List.of(false, true)) {
            var prepared = new java.util.concurrent.atomic.AtomicInteger();
            var actual = new Fake(0, 1) {
                @Override public boolean prepareSlice(String plan) { return prepared.incrementAndGet() == 9; }
            };
            var cursor = new ConstructionTransactionCursor<>(actual);
            assertFalse(cursor.advanceUntil(() -> prepared.get() == 2));
            assertEquals(ConstructionTransactionCursor.Stage.PREPARE, cursor.stage());
            if (unload) actual.alive = false;
            else actual.revision = "foreign";
            assertTrue(cursor.advanceUntil(() -> false));
            assertEquals(2, prepared.get());
            assertEquals(ConstructionTransactionCursor.Stage.CANCELLED, cursor.stage());
            assertFalse(actual.events.contains("process:old"));
            assertFalse(actual.events.contains("ledger"));
            assertEquals(1, Collections.frequency(actual.events, "release"));
        }
    }

    @Test void tickBudgetPaintsFourFourTwoAndExcludesWaitFromConstructionTime() {
        var baseline = new Fake(2, 9);
        boolean expected = new FrozenConstructionTransaction<>(baseline).run();
        var actual = new Sliced(2, 9);
        var samples = new ArrayList<ConstructionPhaseTiming.Measurement>();
        var clock = new java.util.concurrent.atomic.AtomicLong();
        var measured = ConstructionPhaseTiming.wrap(actual, "跨刻施工", true, clock::get, samples::add);
        var cursor = new ConstructionTransactionCursor<>(measured);
        for (int limit : List.of(4, 8)) {
            assertFalse(cursor.advanceUntil(() -> actual.oldNext + actual.newNext >= limit));
            assertEquals(limit, actual.oldNext + actual.newNext);
            assertTrue(samples.isEmpty());
            assertFalse(actual.events.contains("ledger"));
            assertFalse(actual.events.contains("release"));
            clock.addAndGet(50_000_000L);
        }
        assertTrue(cursor.advanceUntil(() -> {
            clock.addAndGet(100);
            return false;
        }));
        assertEquals(10, actual.oldNext + actual.newNext);
        assertEquals(expected, cursor.runAll());
        assertEquals(baseline.events, actual.events);
        assertEquals(baseline.random.nextLong(), actual.random.nextLong());
        assertEquals(1, samples.size());
        assertEquals(100_000_000L, samples.getFirst().waitNanos());
        assertEquals(500L, samples.getFirst().totalNanos(), "最后两站和三次装饰才占用末刻施工时间");
    }

    @Test void pausedRepairClaimsItsOwnRevisionBeforeYieldAndCancellationReleasesOnce() {
        var actual = new Sliced(2, 9);
        var cursor = new ConstructionTransactionCursor<>(actual);
        assertFalse(cursor.advanceUntil(() -> actual.events.contains("repair")));
        assertEquals(ConstructionTransactionCursor.Stage.RESET, cursor.stage());
        assertEquals("empty:new", actual.events.getLast());
        actual.revision = "foreign";
        assertTrue(cursor.advanceUntil(() -> false));
        assertEquals(ConstructionTransactionCursor.Stage.CANCELLED, cursor.stage());
        cursor.cancel();
        assertEquals(1, Collections.frequency(actual.events, "release"));
        assertFalse(actual.events.contains("ledger"));
        assertEquals(0, actual.newNext);
    }

    @Test void pausedOwnerCanUnloadOrFailWithoutReplayingPartialPaint() {
        for (boolean unload : List.of(true, false)) {
            var actual = new Sliced(2, 9);
            var cursor = new ConstructionTransactionCursor<>(actual);
            assertFalse(cursor.advanceUntil(() -> actual.oldNext >= 4));
            if (unload) {
                cursor.cancel();
                assertEquals(ConstructionTransactionCursor.Stage.CANCELLED, cursor.stage());
            } else {
                actual.failure = "paint:old:4";
                assertThrows(IllegalStateException.class, () -> cursor.advanceUntil(() -> false));
                assertEquals(ConstructionTransactionCursor.Stage.FAILED, cursor.stage());
            }
            cursor.cancel();
            assertEquals(4, actual.oldNext);
            assertFalse(actual.events.contains("ledger"));
            assertEquals(1, Collections.frequency(actual.events, "release"));
        }
    }

    @Test void everyPauseAndSliceMatchesIndependentFrozenTransaction() {
        int cases = 0;
        for (int flags = 0; flags < 16; flags++) for (int seed = 0; seed < 4; seed++) {
            var baseline = new Fake(flags, seed);
            boolean expected = new FrozenConstructionTransaction<>(baseline).run();
            long randomTail = baseline.random.nextLong();
            for (int cut = 0; cut < 15; cut++) {
                var actual = new Sliced(flags, seed);
                var cursor = new ConstructionTransactionCursor<>(actual);
                if (cut > 0) cursor.advance(cut);
                if (!cursor.terminal()) assertFalse(actual.events.contains("ledger"), "暂停不能记完成");
                assertEquals(expected, cursor.runAll());
                assertEquals(baseline.events, actual.events, "flags=" + flags + " cut=" + cut);
                assertEquals(randomTail, actual.random.nextLong(), "随机消费必须完全相同");
                assertEquals(ConstructionTransactionCursor.Stage.CLOSED, cursor.stage());
                assertEquals(1, Collections.frequency(actual.events, "release"));
                assertEquals(expected, cursor.runAll()); // 查询终态不能重放世界副作用。
                assertEquals(baseline.events, actual.events);
                cases++;
            }
        }
        assertEquals(960, cases);
    }

    @Test void unitBudgetNeverSettlesBeforeAllPaintAndDecoration() {
        var actual = new Sliced(2, 23);
        var cursor = new ConstructionTransactionCursor<>(actual);
        int attempts = 0;
        while (!cursor.terminal()) {
            assertFalse(actual.events.contains("ledger"));
            cursor.advance(1); attempts++;
            assertTrue(attempts < 40, "有限输入必须结案");
        }
        assertTrue(attempts > 10);
        assertEquals(5, actual.oldNext); assertEquals(5, actual.newNext); assertEquals(3, actual.decorNext);
        assertTrue(actual.events.indexOf("decorate:2") < actual.events.indexOf("ledger"));
        assertEquals(1, Collections.frequency(actual.events, "ledger"));
    }

    @Test void optionalDecorationDeferralDoesNotReplayPavingAndCancellationCannotCommit() {
        for (RuntimeException failure : List.of(new RoadChunkPlan.Deferred(), new CancellationException())) {
            var pending = new LinkedHashSet<Decoration>();
            var chunk = new ChunkPos(0, 0);
            var access = new Fake(0, 1) {
                @Override public boolean decorateSlice() {
                    DecorationExecutor.tryPlaceNext(pending.iterator(), chunk, pos -> false);
                    return pending.isEmpty();
                }
            };
            pending.add(new Decoration(new BlockPos(4, 64, 8), null) {
                @Override public void place() { access.event("first"); throw failure; }
            });
            pending.add(new Decoration(new BlockPos(8, 64, 8), null) {
                @Override public void place() { access.event("second"); }
            });
            var cursor = new ConstructionTransactionCursor<>(access);
            if (failure instanceof CancellationException) {
                assertSame(failure, assertThrows(CancellationException.class, () -> cursor.advance(8)));
                assertFalse(access.events.contains("second"));
                assertFalse(access.events.contains("ledger"));
                assertFalse(access.events.contains("finish:old:false"));
            } else {
                assertFalse(cursor.advance(5), "首件装饰缺输入后仍有下一件待处理");
                assertFalse(access.events.contains("ledger"));
                assertTrue(cursor.advance(2), "第二件完成后应能立即提交");
                assertEquals(1, Collections.frequency(access.events, "second"));
                assertEquals(1, Collections.frequency(access.events, "ledger"));
                assertEquals(1, Collections.frequency(access.events, "finish:old:false"));
            }
            assertEquals(1, Collections.frequency(access.events, "process:old"));
            assertEquals(1, Collections.frequency(access.events, "first"));
            assertEquals(1, Collections.frequency(access.events, "release"));
        }
    }

    @Test void overBudgetDecorationYieldsBeforeTheNextItemOrCommitAndRechecksThePlan() {
        for (int limit : List.of(1, 3)) {
            var actual = new Sliced(2, 23);
            var cursor = new ConstructionTransactionCursor<>(actual);
            assertFalse(cursor.advanceUntil(() -> actual.decorNext == limit));
            assertEquals("decorate:" + (limit - 1), actual.events.getLast());
            actual.revision = "foreign";
            assertTrue(cursor.advanceUntil(() -> false));
            assertEquals(ConstructionTransactionCursor.Stage.CANCELLED, cursor.stage());
            assertEquals(limit, actual.decorNext);
            assertFalse(actual.events.contains("ledger"));
            assertEquals(1, Collections.frequency(actual.events, "release"));
        }
    }

    @Test void ownerLossAtEveryPhaseCancelsAndReleasesWithoutFinishing() {
        int reached = 0;
        for (var target : List.of(ConstructionTransactionCursor.Stage.LOAD, ConstructionTransactionCursor.Stage.PREPARE,
                ConstructionTransactionCursor.Stage.PAINT, ConstructionTransactionCursor.Stage.REPAIR,
                ConstructionTransactionCursor.Stage.REFRESH, ConstructionTransactionCursor.Stage.RESET,
                ConstructionTransactionCursor.Stage.REPAINT, ConstructionTransactionCursor.Stage.DECORATE,
                ConstructionTransactionCursor.Stage.COMMIT)) {
            var actual = new Sliced(2, 1);
            var cursor = new ConstructionTransactionCursor<>(actual);
            for (int limit = 0; cursor.stage() != target && limit < 40; limit++) cursor.advance(1);
            assertEquals(target, cursor.stage());
            var before = new ArrayList<>(actual.events); actual.alive = false;
            cursor.advance(1); before.add("release");
            assertEquals(before, actual.events);
            assertEquals(ConstructionTransactionCursor.Stage.CANCELLED, cursor.stage());
            cursor.cancel(); assertFalse(cursor.runAll()); assertEquals(before, actual.events);
            reached++;
        }
        assertEquals(9, reached);
    }

    @Test void externalRevisionCancelsButOwnRepairAcceptsFreshEmptyAndNonemptyPlan() {
        var actual = new Sliced(0, 1);
        var cursor = new ConstructionTransactionCursor<>(actual);
        cursor.advance(3); // 已写一站，不能再用另一个版本把余下部分拼完。
        assertEquals(1, actual.oldNext);
        actual.revision = "foreign";
        assertFalse(cursor.runAll());
        assertEquals(ConstructionTransactionCursor.Stage.CANCELLED, cursor.stage());
        assertEquals(1, actual.oldNext); assertFalse(actual.events.contains("ledger"));
        for (int flags : List.of(2, 6)) {
            var repaired = new Sliced(flags, 1);
            assertTrue(new ConstructionTransactionCursor<>(repaired).runAll());
            assertTrue(repaired.events.contains(flags == 2 ? "finish:new:true" : "finish:old:true"));
        }
    }

    @Test void everyPortFaultMatchesFrozenFailureAndCannotReplay() {
        for (String failure : List.of("load", "empty:old", "prepare", "process:old", "paint:old:2", "repair",
                "refresh", "empty:new", "reset", "process:new", "paint:new:3", "decorate", "decorate:1",
                "ledger", "finish:new:true", "release")) {
            var baseline = new Fake(2, 9); baseline.failure = failure;
            var expected = assertThrows(IllegalStateException.class, () -> new FrozenConstructionTransaction<>(baseline).run());
            var actual = new Sliced(2, 9); actual.failure = failure;
            var cursor = new ConstructionTransactionCursor<>(actual);
            var observed = assertThrows(IllegalStateException.class, cursor::runAll);
            assertEquals(expected.getMessage(), observed.getMessage());
            assertEquals(baseline.events, actual.events);
            assertEquals(ConstructionTransactionCursor.Stage.FAILED, cursor.stage());
            var before = List.copyOf(actual.events);
            assertThrows(IllegalStateException.class, cursor::runAll);
            assertEquals(before, actual.events);
        }
    }

    @Test void timingWrapperPreservesSliceAndValidityPorts() {
        var actual = new Sliced(2, 9);
        var measured = ConstructionPhaseTiming.wrap(actual, "offline", true, System::nanoTime, ignored -> {});
        var cursor = new ConstructionTransactionCursor<>(measured);
        cursor.advance(3);
        assertEquals(1, actual.oldNext);
        actual.alive = false; cursor.advance(1);
        assertEquals(ConstructionTransactionCursor.Stage.CANCELLED, cursor.stage());
        assertFalse(actual.events.contains("ledger"));
    }

    @Test void wrongThreadAndInvalidBudgetCannotStealOrReplayOwnerResources() throws Exception {
        var actual = new Sliced(0, 1);
        var cursor = new ConstructionTransactionCursor<>(actual);
        assertThrows(IllegalArgumentException.class, () -> cursor.advance(0));
        var observed = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        Thread thread = new Thread(() -> {
            try { cursor.advance(1); } catch (Throwable failure) { observed.set(failure); }
        });
        thread.start(); thread.join(3000);
        assertFalse(thread.isAlive());
        assertInstanceOf(IllegalStateException.class, observed.get());
        assertTrue(actual.events.isEmpty());
        assertEquals(ConstructionTransactionCursor.Stage.LOAD, cursor.stage());
        cursor.cancel();
        assertEquals(List.of("release"), actual.events);
    }

    static class AsyncRepair extends Fake {
        int polls;
        boolean ready, queued;
        AsyncRepair() { super(2, 1); }
        @Override public boolean repairRefusals() {
            fail("增量提交不得回到同步写盘端口");
            return false;
        }
        @Override public ConstructionChunkTransaction.RepairStep repairRefusalsSlice() {
            polls++;
            queued = true;
            return ready ? ConstructionChunkTransaction.RepairStep.APPLIED
                    : ConstructionChunkTransaction.RepairStep.PENDING;
        }
        @Override public boolean awaitingRefusalRepair() { return queued; }
    }

    static class Fake implements ConstructionChunkTransaction.Access<String> {
        final List<String> events = new ArrayList<>();
        final Random random;
        final int flags;
        int oldNext, newNext, decorNext;
        String revision = "old", failure;
        boolean alive = true;
        Fake(int flags, int seed) { this.flags = flags; random = new Random(seed); }
        void event(String text) { events.add(text); if (text.equals(failure)) throw new IllegalStateException(text); }
        void station(String plan, int index) { event("paint:" + plan + ":" + index); event("random:" + random.nextLong()); }
        public String loadInitial() { event("load"); return "old"; }
        public boolean isEmpty(String plan) { event("empty:" + plan); return (flags & (plan.equals("old") ? 1 : 4)) != 0; }
        public void emptyPlan() { event("empty-detail"); }
        public void prepare(String plan) { event("prepare"); }
        public void process(String plan) { event("process:" + plan); for (int i = 0; i < 5; i++) station(plan, i); }
        public boolean repairRefusals() { event("repair"); if ((flags & 2) != 0) revision = "new"; return (flags & 2) != 0; }
        public String loadRefreshed() { event("refresh"); return "new"; }
        public void resetRefusals() { event("reset"); }
        public void decorate() { event("decorate"); for (int i = 0; i < 3; i++) event("decorate:" + i); }
        public void commitCompleted() { event("ledger"); }
        public boolean finish(String evidence, boolean repaired) { event("finish:" + evidence + ":" + repaired); return (flags & 8) == 0; }
        public void release() { event("release"); }
        public boolean ownerAlive() { return alive; }
        public boolean isCurrent(String plan) { return plan.equals(revision); }
    }
    static final class Sliced extends Fake {
        Sliced(int flags, int seed) { super(flags, seed); }
        public boolean processSlice(String plan) {
            int index = plan.equals("old") ? oldNext : newNext;
            if (index == 0) event("process:" + plan);
            station(plan, index);
            if (plan.equals("old")) oldNext++; else newNext++;
            return index == 4;
        }
        public boolean decorateSlice() {
            if (decorNext == 0) event("decorate");
            event("decorate:" + decorNext++);
            return decorNext == 3;
        }
    }
}
