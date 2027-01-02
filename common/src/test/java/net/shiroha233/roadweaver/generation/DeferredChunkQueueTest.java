package net.shiroha233.roadweaver.generation;


import net.shiroha233.roadweaver.generation.LoadedChunkRoadBackfill.BackfillBudget;
import net.shiroha233.roadweaver.util.ConstructionTimeBudget;
import net.shiroha233.roadweaver.worldgen.road.PathFeature.LoadedPlacement;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongFunction;

import static net.shiroha233.roadweaver.generation.DeferredChunkQueue.Probe.BUILDABLE;
import static net.shiroha233.roadweaver.generation.DeferredChunkQueue.Probe.SETTLED;
import static net.shiroha233.roadweaver.generation.DeferredChunkQueue.Probe.WAITING;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DeferredChunkQueueTest {
    @Test
    void idleSweepSleepsOnlyAfterTheWholeQueueAndStillFindsAMissedLoad() {
        var queue = pending(2053);
        var probes = new ArrayList<Long>();
        var loaded = new HashSet<Long>();
        for (int pass = 0; pass < 17; pass++) queue.select(recording(probes, loaded));
        assertEquals(2053, new HashSet<>(probes).size());
        loaded.add(754L);
        probes.clear();
        for (int pass = 0; pass < 19; pass++) queue.select(recording(probes, loaded));
        assertTrue(probes.isEmpty());
        var built = new ArrayList<Long>();
        for (int pass = 0; pass < 17 && built.isEmpty(); pass++) {
            built.addAll(queue.select(recording(probes, loaded)).build());
        }
        assertEquals(List.of(754L), built);
        assertEquals(2053, queue.size());
    }

    @Test
    void sleepingQueueRechecksLoadsNearbyHintsAndNewRoadsImmediately() {
        var queue = pending(3);
        queue.select(key -> WAITING);
        assertTrue(queue.onLoaded(2));
        assertEquals(List.of(2L), queue.select(key -> key == 2L ? BUILDABLE : WAITING).build());
        queue.select(key -> WAITING);
        queue.hintNear(new net.minecraft.world.level.ChunkPos(1, 0), 0);
        assertEquals(List.of(1L), queue.select(key -> key == 1L ? BUILDABLE : WAITING).build());
        queue.select(key -> WAITING);
        queue.add(3L);
        assertEquals(List.of(3L), queue.select(key -> key == 3L ? BUILDABLE : WAITING).build());
        // 施工依赖尚在准备，不能套用空队轮询的退避。
        assertEquals(List.of(3L), queue.select(key -> key == 3L ? BUILDABLE : WAITING).build());
    }

    @Test
    void savedChunksWaitForLoadsThenRejoinTheBudgetedQueue() {
        var queue = pending(632);
        var loaded = new HashSet<Long>();
        for (int pass = 0; pass < 6; pass++) {
            assertTrue(queue.select(key -> WAITING).build().isEmpty());
        }
        assertEquals(632, queue.size());
        queue.hint(1);
        assertFalse(queue.onLoaded(999));
        assertFalse(queue.takeLoadSignal());
        for (long key = 580; key < 609; key++) {
            loaded.add(key);
            assertTrue(queue.onLoaded(key));
        }
        assertTrue(queue.takeLoadSignal());
        assertFalse(queue.takeLoadSignal());
        // 收到提示以后卸载，不能把这块当成已完成。
        loaded.remove(582L);
        for (int pass = 0; pass < 5 && !loaded.isEmpty(); pass++) {
            var selected = queue.select(key -> loaded.contains(key) ? BUILDABLE : WAITING);
            assertTrue(selected.build().size() <= DeferredChunkQueue.BUILD_LIMIT);
            assertEquals(selected.build().size(), queue.settle(selected.build(), loaded,
                    key -> true, selected.revision()));
            loaded.removeAll(selected.build());
        }
        assertTrue(loaded.isEmpty());
        assertEquals(604, queue.size());
        assertTrue(queue.onLoaded(582));
        assertEquals(List.of(582L), queue.select(key -> key == 582 ? BUILDABLE : WAITING).build());
    }

    @Test
    void replacementDuringInspectionKeepsTheNewQueueEntryAndHint() {
        var queue = pending(3);
        var selection = queue.select(key -> {
            if (key != 0) return WAITING;
            queue.add(key);
            queue.hint(key);
            return SETTLED;
        }, () -> true);
        assertEquals(0, selection.settled());
        assertEquals(3, queue.size());
        var next = queue.select(key -> BUILDABLE, () -> true);
        assertEquals(List.of(0L), next.build());
        assertEquals(1, next.hintSteps());
    }

    @Test
    void replacementBetweenSelectionAndVerificationSurvivesOldBatch() {
        var queue = pending(2);
        var selected = queue.select(key -> BUILDABLE);
        queue.add(1L);
        assertEquals(1, queue.settle(selected.build(), Set.of(0L, 1L), key -> true, selected.revision()));
        assertEquals(List.of(1L), queue.select(key -> BUILDABLE).build());
    }

    @Test
    void newStorageNotificationInvalidatesBothEmptyPlanAndPausedResult() {
        var queue = pending(1);
        long paused = queue.version(0);
        queue.add(0);
        assertFalse(queue.remove(0, paused));
        assertFalse(queue.markEmpty(0, paused));
        assertTrue(queue.markEmpty(0, queue.version(0)));
        assertTrue(queue.isMarkedEmpty(0));
        assertTrue(queue.isEmpty());
        long immediate = queue.version(0);
        queue.add(0);
        assertFalse(queue.markEmpty(0, immediate));
        assertFalse(queue.isMarkedEmpty(0));
        assertEquals(List.of(0L), queue.select(key -> BUILDABLE).build());
    }

    @Test
    void readyBacklogAdvancesEveryTickAndStalledDependenciesStillBackOff() {
        var queue = pending(80);
        int tick = 0;
        while (!queue.isEmpty()) {
            var batch = queue.select(key -> BUILDABLE).build();
            int settled = queue.settle(batch, Set.copyOf(batch), key -> true);
            tick += 1 + DeferredInitialRoadConstructionService.cooldown(batch.size(), batch.size(), settled, false);
        }
        assertEquals(10, tick);
        assertEquals(9, DeferredInitialRoadConstructionService.cooldown(8, 8, 0, false));
        assertEquals(9, DeferredInitialRoadConstructionService.cooldown(8, 1, 0, false));
        assertEquals(9, DeferredInitialRoadConstructionService.cooldown(1, 1, 1, false));
        assertEquals(0, DeferredInitialRoadConstructionService.cooldown(2, 1, 0, true),
                "首块正在跨刻续跑时，已选中的余块应在它完成后及时接上");
    }

    @Test
    void fullTickPerChunkDoesNotAddNineEmptyTicksBetweenReadyChunks() {
        var queue = pending(8);
        var budget = new BackfillBudget(8, null);
        var complete = new HashSet<Long>();
        long[] now = {0};
        int tick = 0;
        while (!queue.isEmpty()) {
            var selected = queue.select(key -> BUILDABLE);
            var attempted = new HashSet<Long>();
            var loaded = new java.util.LinkedHashMap<Long, Long>();
            selected.build().forEach(key -> loaded.put(key, key));
            var pass = LoadedChunkRoadBackfill.runBackfill(selected.build(), budget.beginTick(tick, () -> now[0]),
                    loaded, key -> null, complete::contains, (key, chunk) -> {
                        assertTrue(complete.add(key), "每块只施工一次");
                        now[0] += ConstructionTimeBudget.DEFAULT_NANOS;
                        return LoadedPlacement.PLACED;
                    }, null, attempted);
            assertEquals(1, pass.processed(), "单块用尽时间时同一刻不得开始下一块");
            int settled = queue.settle(selected.build(), attempted, complete::contains, selected.revision());
            assertEquals(1, settled);
            tick++;
            if (!queue.isEmpty()) tick += DeferredInitialRoadConstructionService.cooldown(
                    selected.build().size(), attempted.size(), settled, budget.pendingBackfill());
        }
        assertEquals(8, tick);
        assertEquals(8, complete.size());
    }

    @Test
    void tickBudgetCombinesSourcesDeduplicatesAndFlushesOnlyOnce() {
        var budget = new BackfillBudget(3, null);
        var replayed = new ArrayList<Long>();
        var attempts = new HashSet<Long>();
        var writes = new ArrayList<Integer>();
        for (var batch : List.of(List.of(1L, 2L), List.of(1L, 3L, 4L), List.of(5L))) {
            LoadedChunkRoadBackfill.runBackfill(batch, budget.beginTick(42, () -> 0), null, key -> key,
                    key -> false, (key, chunk) -> {
                        replayed.add(key);
                        return key == 1 ? LoadedPlacement.DEFERRED : LoadedPlacement.NO_PLACEMENT;
                    }, new HashSet<>(), attempts);
        }
        assertEquals(List.of(1L, 2L, 3L), replayed);
        assertEquals(Set.of(2L, 3L), attempts);
        budget.finishTick(42, () -> writes.add(42));
        budget.finishTick(42, () -> writes.add(42));
        assertEquals(List.of(42), writes);
        assertFalse(budget.beginTick(43, () -> 0).exhausted());
        var retried = LoadedChunkRoadBackfill.runBackfill(List.of(1L), budget, null, key -> key,
                key -> false, (key, chunk) -> LoadedPlacement.PLACED, null, attempts);
        assertEquals(1, retried.placed());
    }

    @Test
    void slowOrThrowingChunkCannotRenewBudgetAndFailedFlushRetriesWhileIdle() {
        var budget = new BackfillBudget(8, null);
        long[] now = {0};
        budget.beginTick(5, () -> now[0]);
        assertThrows(IllegalStateException.class, () -> LoadedChunkRoadBackfill.runBackfill(List.of(1L),
                budget, null, key -> key, key -> false, (key, chunk) -> {
                    now[0] += ConstructionTimeBudget.DEFAULT_NANOS;
                    throw new IllegalStateException("单块中断");
                }, null, null));
        assertTrue(budget.beginTick(5, () -> now[0]).exhausted());
        var denied = LoadedChunkRoadBackfill.runBackfill(List.of(2L), budget, null, key -> key,
                key -> false, (key, chunk) -> LoadedPlacement.PLACED, null, null);
        assertEquals(0, denied.fullLookups());
        var writes = new ArrayList<Integer>();
        budget.finishTick(5, () -> {
            writes.add(5);
            return false;
        });
        budget.beginTick(6, () -> now[0]);
        budget.finishTick(24, () -> writes.add(24));
        budget.finishTick(25, () -> writes.add(25));
        budget.finishTick(26, () -> writes.add(26));
        assertEquals(List.of(5, 25), writes);
    }

    @Test
    void lateQueuedWorkGetsTheNextTickAheadOfAutomaticArrivals() {
        var budget = new BackfillBudget(1, null).beginTick(10, () -> 0);
        assertTrue(budget.allowImmediate());
        LoadedChunkRoadBackfill.runBackfill(List.of(1L), budget, null, key -> key, key -> false,
                (key, chunk) -> LoadedPlacement.PLACED, null, null);
        assertFalse(budget.allowQueued());
        budget.beginTick(11, () -> 0);
        assertFalse(budget.allowImmediate());
        assertTrue(budget.allowQueued());
        var queued = LoadedChunkRoadBackfill.runBackfill(List.of(2L), budget, Map.of(2L, "已加载"),
                key -> null, key -> false, (key, chunk) -> LoadedPlacement.PLACED, null, null);
        assertEquals(1, queued.placed());
        assertTrue(budget.beginTick(12, () -> 0).allowImmediate());
    }

    @Test
    void oneSlowProbeAlternatesNearbyHintsAndDistantPendingWithoutAddingNewWork() {
        var queue = pending(50);
        var first = new ArrayList<Long>();
        for (int i = 0; i < 4; i++) {
            queue.hintNear(new net.minecraft.world.level.ChunkPos(40, 0), 2);
            var sample = queue.select(key -> BUILDABLE, () -> true);
            assertEquals(1, sample.hintSteps() + sample.sweepSteps());
            first.add(sample.build().getFirst());
        }
        assertEquals(List.of(40L, 0L, 40L, 1L), first);
        assertEquals(50, queue.size());
    }

    @Test
    void deferredDependenciesRotateAndReadyChunksContinueWithinTheBudget() {
        var queue = pending(48);
        var completed = new HashSet<Long>();
        for (int round = 0; round < 6; round++) {
            var selection = queue.select(key -> BUILDABLE);
            var attempted = new HashSet<Long>();
            var chunks = new java.util.HashMap<Long, String>();
            selection.build().forEach(key -> chunks.put(key, "已加载"));
            var pass = LoadedChunkRoadBackfill.runBackfill(selection.build(), new BackfillBudget(8, null), chunks, key -> null,
                    completed::contains, (key, chunk) -> {
                        if (key < 8) return LoadedPlacement.DEFERRED;
                        completed.add(key);
                        return LoadedPlacement.PLACED;
                    }, null, attempted);
            attempted.addAll(pass.deferred());
            queue.settle(selection.build(), attempted, completed::contains);
        }
        assertEquals(40, completed.size());
        assertEquals(8, queue.size(), "等待依赖的区块继续保留补建资格");
    }
    @Test
    void unfinishedConstructionSurvivesRepeatedAttemptsAndSettlesOnlyWhenCompleted() {
        var queue = pending(1);
        var complete = new HashSet<Long>();
        for (int retry = 0; retry < 5; retry++) {
            var selected = queue.select(key -> BUILDABLE).build();
            var attempted = new HashSet<Long>();
            LoadedChunkRoadBackfill.runBackfill(selected, new BackfillBudget(8, null), Map.of(0L, "loaded"),
                    key -> null, complete::contains, (key, chunk) -> LoadedPlacement.NO_PLACEMENT,
                    null, attempted);
            assertEquals(0, queue.settle(selected, attempted, complete::contains));
            assertEquals(1, queue.size(), "未结案区块不能在第三次尝试后消失");
        }
        var selected = queue.select(key -> BUILDABLE).build();
        var attempted = new HashSet<Long>();
        LoadedChunkRoadBackfill.runBackfill(selected, new BackfillBudget(8, null), Map.of(0L, "loaded"),
                key -> null, complete::contains, (key, chunk) -> {
                    complete.add(key);
                    return LoadedPlacement.PLACED;
                }, null, attempted);
        assertEquals(1, queue.settle(selected, attempted, complete::contains));
        assertTrue(queue.isEmpty());
    }

    @Test
    void unresolvedConstructionKeepsItsPlaceWithoutStarvingTheOtherChunks() {
        var queue = pending(25);
        var completed = new HashSet<Long>();
        for (int round = 0; round < 5; round++) {
            var selected = queue.select(key -> BUILDABLE).build();
            assertTrue(selected.size() <= DeferredChunkQueue.BUILD_LIMIT);
            var attempted = new HashSet<>(selected);
            selected.stream().filter(key -> key != 0L).forEach(completed::add);
            queue.settle(selected, attempted, completed::contains);
        }
        assertEquals(24, completed.size());
        assertEquals(1, queue.size());
        assertEquals(List.of(0L), queue.select(key -> BUILDABLE).build());
    }

    @Test
    void constructionLeftByTheTimeBudgetIsHintedWithoutPrematureSettlement() {
        var queue = pending(12);
        var selected = queue.select(key -> BUILDABLE).build();
        var settledProbes = new ArrayList<Long>();
        assertEquals(1, queue.settle(selected, Set.of(0L), key -> {
            settledProbes.add(key);
            return true;
        }));
        assertEquals(List.of(0L), settledProbes);
        assertEquals(11, queue.size());
        assertEquals(List.of(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L),
                queue.select(key -> BUILDABLE).build());
    }

    @Test
    @org.junit.jupiter.api.Tag("windows-file-lock")
    void unlockedRoadReturnsOnlyMissingChunksToTheRealQueue(@org.junit.jupiter.api.io.TempDir java.nio.file.Path root) throws Exception {
        var roads = new ArrayList<net.shiroha233.roadweaver.core.model.RoadData>();
        // 两条路均跨两个区块；每条的首块已经完工，解锁后只应补两个尾块。
        for (int z : List.of(8, 40)) {
            var segments = new ArrayList<net.shiroha233.roadweaver.core.model.RoadSegmentPlacement>();
            for (int x = 8; x <= 24; x++) {
                var p = new net.minecraft.core.BlockPos(x, 64, z);
                segments.add(new net.shiroha233.roadweaver.core.model.RoadSegmentPlacement(p, List.of(p)));
            }
            roads.add(new net.shiroha233.roadweaver.core.model.RoadData(3, 1, List.of(), List.of(), segments, List.of(),
                    java.util.Collections.nCopies(segments.size(), 64), z, z+1));
        }
        try (var init = new net.shiroha233.roadweaver.persistence.chunk.RoadChunkStore(root)) { init.addRoads(roads); }
        java.nio.file.Path nbt;
        try (var files = java.nio.file.Files.list(root.resolve("roads"))) { nbt = files.findFirst().orElseThrow(); }
        var queue = new DeferredChunkQueue();
        try (var store = new net.shiroha233.roadweaver.persistence.chunk.RoadChunkStore(root)) {
            try (var lock = java.nio.channels.FileChannel.open(nbt, java.nio.file.StandardOpenOption.READ,
                    com.sun.nio.file.ExtendedOpenOption.NOSHARE_READ)) {
                assertFalse(store.readyForRecovery(System.nanoTime()));
            }
            assertTrue(store.readyForRecovery(System.nanoTime() + 6_000_000_000L));
            var complete = (DeferredInitialRoadConstructionService.CompletedChunk) (chunk, fingerprint) -> chunk.x == 0;
            assertEquals(2, store.storedEntries().stream().mapToInt(entry -> DeferredInitialRoadConstructionService.recoverUnfinished(
                    entry.footprint(), entry.fingerprint(), queue, complete)).sum());
            assertEquals(Set.of(net.minecraft.world.level.ChunkPos.asLong(1, 0), net.minecraft.world.level.ChunkPos.asLong(1, 2)),
                    Set.copyOf(queue.select(key -> BUILDABLE).build()));
            assertEquals(0, store.storedEntries().stream().mapToInt(entry -> DeferredInitialRoadConstructionService.recoverUnfinished(
                    entry.footprint(), entry.fingerprint(), queue, complete)).sum());
        }
    }

    @Test
    void loadHintFindsOneReadyChunkInTenThousandAndStillCapsProbes() {
        var queue = pending(10_000);
        List<Long> probes = new ArrayList<>();
        queue.hint(10_001L);
        queue.hint(9_999L);
        queue.hint(9_999L);

        // 未加载的多数，不能因为不占施工名额而触发全表查询。
        var selection = queue.select(recording(probes, Set.of(9_999L)));

        assertEquals(List.of(9_999L), selection.build());
        assertEquals(9_999L, probes.getFirst());
        assertEquals(129, probes.size());
        assertEquals(1, selection.hintSteps());
        assertEquals(128, selection.sweepSteps());
        assertFalse(probes.contains(10_001L));
    }

    @Test
    void alreadyLoadedChunkWithoutEventIsReachedBySuccessiveSweeps() {
        var queue = pending(10_000);
        List<Long> probes = new ArrayList<>();
        List<Long> built = new ArrayList<>();
        for (int round = 0; round < 79 && built.isEmpty(); round++) {
            int before = probes.size();
            built.addAll(queue.select(recording(probes, Set.of(9_999L))).build());
            assertTrue(probes.size() - before <= 128);
        }

        // 重开或先加载后落路时没有新事件。轮询必须跨轮往前，不能一直从队首开始。
        assertEquals(List.of(9_999L), built);
        assertTrue(probes.indexOf(9_999L) < 10_000);
        assertEquals(10_000, new HashSet<>(probes).size());
    }

    @Test
    void steadyLoadHintsCannotConsumeTheOnlySlotNeededByReadyUnhintedWork() {
        var queue = pending(30);
        for (long key = 1; key < 30; key++) queue.hint(key);

        var first = queue.select(key -> BUILDABLE);
        assertEquals(List.of(1L, 2L, 3L, 4L, 5L, 6L, 7L, 0L), first.build());
        first.build().forEach(queue::remove);
        assertEquals(22, queue.size());
        // 没有无提示区块时，仍能用完 8 个施工名额。
        var second = queue.select(key -> BUILDABLE);
        assertEquals(List.of(8L, 9L, 10L, 11L, 12L, 13L, 14L, 15L), second.build());
    }

    @Test
    void staleHintAndSettledEntryDoNotBuildOrConsumeSlots() {
        var queue = pending(3);
        queue.hint(0);
        queue.hint(1);
        var probes = new ArrayList<Long>();

        // 提示后卸载的区块仍保留；终态键及其提示一起退出，不会重复查或落块。
        var selection = queue.select(key -> {
            probes.add(key);
            if (key == 0) return WAITING;
            if (key == 1) return SETTLED;
            return BUILDABLE;
        });
        assertEquals(List.of(0L, 1L, 2L), probes);
        assertEquals(1, selection.settled());
        assertEquals(List.of(2L), selection.build());
        assertTrue(queue.remove(2));
        assertEquals(1, queue.size());
        queue.hint(0);
        assertEquals(List.of(0L), queue.select(key -> BUILDABLE).build());
    }

    @Test
    void staleHintStormKeepsBothBudgetsAndDoesNotLoseWaitingWork() {
        var queue = pending(1_000);
        for (long key = 500; key < 1_000; key++) queue.hint(key);
        var probes = new ArrayList<Long>();

        var selection = queue.select(recording(probes, Set.of()));

        assertEquals(32, selection.hintSteps());
        assertEquals(128, selection.sweepSteps());
        assertEquals(160, probes.size());
        assertEquals(160, new HashSet<>(probes).size());
        assertTrue(selection.build().isEmpty());
        assertEquals(1_000, queue.size());
        assertEquals(List.of(532L), queue.select(key -> key == 532L ? BUILDABLE : WAITING).build());
    }

    @Test
    void backfillUsesSelectedFullChunksButRetestsEligibilityBeforeEachWrite() {
        Map<Long, String> selected = Map.of(10L, "full-10", 20L, "full-20",
                30L, "full-30", 40L, "full-40");
        var writes = new ArrayList<String>();
        var eligibility = new ArrayList<Long>();
        var pass = LoadedChunkRoadBackfill.runBackfill(List.of(10L, 20L, 30L, 40L, 50L), new BackfillBudget(3, null), selected,
                key -> { throw new AssertionError("本轮已查 FULL，不应重复读世界：" + key); },
                key -> {
                    eligibility.add(key);
                    // 第一块写完后另一块已结案。仅复用区块存在性，不能跳过即时台账判据。
                    return key == 20L && writes.contains("full-10");
                },
                (key, chunk) -> {
                    if (key == 10L) {
                        writes.add(chunk);
                        return LoadedPlacement.PLACED;
                    }
                    return key == 30L ? LoadedPlacement.EMPTY_PLAN : LoadedPlacement.NO_PLACEMENT;
                }, null, null);
        assertEquals(List.of(10L, 20L, 30L, 40L), eligibility);
        assertEquals(List.of("full-10"), writes);
        assertEquals(new LoadedChunkRoadBackfill.BackfillPass(4, 3, 1, List.of(30L), 0, Set.of()), pass);
    }

    @Test
    void temporarilyUnavailableChunksNeverSettleOrConsumeAbandonAttempts() {
        var attempted = new HashSet<Long>();
        var verified = new HashSet<Long>();
        var chunks = Map.of(1L, "disabled", 2L, "failure");
        for (int retry = 0; retry < 5; retry++) {
            var pass = LoadedChunkRoadBackfill.runBackfill(List.of(1L, 2L), new BackfillBudget(8, null), chunks,
                    key -> null, key -> false, (key, chunk) -> LoadedPlacement.DEFERRED,
                    verified, attempted);
            assertEquals(2, pass.processed());
            assertTrue(pass.noConstruction().isEmpty());
            assertTrue(attempted.isEmpty(), "暂缓五轮也不能触发三次失败放弃");
            assertTrue(verified.isEmpty());
        }
        var restored = LoadedChunkRoadBackfill.runBackfill(List.of(1L, 2L), new BackfillBudget(8, null), chunks,
                key -> null, key -> false, (key, chunk) -> LoadedPlacement.PLACED,
                verified, attempted);
        assertEquals(2, restored.placed());
        assertEquals(Set.of(1L, 2L), attempted);
    }

    @Test
    void preloadedBackfillRequiresCompleteLedgerEvenForPartiallyPlacedChunk() {
        var verified = new HashSet<Long>();
        var ledger = new HashSet<>(Set.of(10L));
        var pass = LoadedChunkRoadBackfill.runBackfill(List.of(10L, 20L, 30L, 40L, 50L), new BackfillBudget(5, null),
                Map.of(10L, "ready", 20L, "ready", 30L, "ready", 40L, "ready", 50L, "ready"),
                key -> { throw new AssertionError("已确认 FULL 不应再次查世界"); }, ledger::contains,
                (key, chunk) -> {
                    assertNotEquals(10L, key, "已结案块不应施工");
                    if (key == 20L) return LoadedPlacement.EMPTY_PLAN;
                    if (key == 30L) ledger.add(key);
                    // 40 只铺成一部分路，50 没铺成；两者都仍待施工。
                    return key == 50L ? LoadedPlacement.NO_PLACEMENT : LoadedPlacement.PLACED;
                }, verified, null);
        assertEquals(Set.of(10L, 30L), verified);
        assertEquals(List.of(20L), pass.noConstruction());
        assertEquals(2, pass.placed());
        assertEquals(0, pass.fullLookups());
    }

    @Test
    void elapsedBudgetStopsBetweenChunksAndReportsOnlyAttemptedKeys() {
        long[] clock = {0};
        var time = new ConstructionTimeBudget(() -> clock[0], 4);
        var attempted = new HashSet<Long>();
        var verified = new HashSet<Long>();
        var placed = new ArrayList<Long>();
        var pass = LoadedChunkRoadBackfill.runBackfill(List.of(1L, 2L, 3L), new BackfillBudget(8, time),
                Map.of(1L,"one",2L,"two",3L,"three"), key -> { throw new AssertionError(); },
                key -> false, (key,chunk) -> {
                    placed.add(key); clock[0] += 7;
                    return LoadedPlacement.EMPTY_PLAN;
                }, verified, attempted);
        assertEquals(List.of(1L),placed);
        assertEquals(Set.of(1L),attempted);
        assertTrue(verified.isEmpty());
        assertEquals(new LoadedChunkRoadBackfill.BackfillPass(1,1,0,List.of(1L),0,Set.of()),pass);
        // 新回合重新确认句柄并继续，不因前一块超预算永久饥饿。
        var nextBudget = new BackfillBudget(8, new ConstructionTimeBudget(() -> clock[0], 4));
        var next = LoadedChunkRoadBackfill.runBackfill(List.of(2L, 3L), nextBudget,
                Map.of(2L,"new-two",3L,"new-three"), key -> null, key -> false,
                (key,chunk) -> { assertTrue(chunk.startsWith("new-")); return LoadedPlacement.PLACED; },
                verified, attempted);
        assertEquals(2,next.placed());
        assertEquals(Set.of(1L,2L,3L),attempted);
    }

    @Test
    void productionDefaultBudgetExpiresAtFourMillisecondsAndStillAllowsFirstChunk() {
        long[] clock = {10};
        var time = new ConstructionTimeBudget(() -> clock[0]);
        clock[0] += 3_999_999;
        assertFalse(time.exhausted());
        clock[0]++;
        assertTrue(time.exhausted());
        var attempted = new HashSet<Long>();
        var pass = LoadedChunkRoadBackfill.runBackfill(List.of(1L, 2L), new BackfillBudget(8, time),
                Map.of(1L, "a", 2L, "b"), key -> null, key -> false,
                (key, value) -> LoadedPlacement.NO_PLACEMENT, null, attempted);
        assertEquals(Set.of(1L),attempted);
        assertEquals(1,pass.processed());
        assertEquals(0,pass.placed());
    }

    @Test
    void completedPrefixCannotConsumeAllTimeAndStarveTheFirstUnsettledChunk() {
        long[] clock = {0};
        var attempted = new HashSet<Long>();
        var writes = new ArrayList<Long>();
        var time = new ConstructionTimeBudget(() -> clock[0], 4);
        var pass = LoadedChunkRoadBackfill.runBackfill(List.of(1L, 2L, 3L), new BackfillBudget(8, time),
                Map.of(1L,"a",2L,"b",3L,"c"), key -> null,
                key -> { clock[0]+=10; return key==1L; },
                (key,chunk) -> { writes.add(key); return LoadedPlacement.PLACED; }, null, attempted);
        assertEquals(List.of(2L),writes);
        assertEquals(Set.of(1L,2L),attempted);
        assertEquals(1,pass.processed());
    }

    private static DeferredChunkQueue pending(int count) {
        var queue = new DeferredChunkQueue();
        for (long key = 0; key < count; key++) assertTrue(queue.add(key));
        return queue;
    }

    private static LongFunction<DeferredChunkQueue.Probe> recording(List<Long> probes, Set<Long> loaded) {
        return key -> {
            probes.add(key);
            return loaded.contains(key) ? BUILDABLE : WAITING;
        };
    }
}
