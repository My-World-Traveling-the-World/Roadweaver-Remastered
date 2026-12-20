package net.shiroha233.roadweaver.worldgen.road;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.construction.HugeTreeReservation;
import org.junit.jupiter.api.Test;
import tannyjung.tanshugetrees_handcode.systems.Caches.TreeShape;

import static net.shiroha233.roadweaver.worldgen.road.PathFeature.LoadedPlacement.*;
import static org.junit.jupiter.api.Assertions.*;

final class LoadedChunkReplayTest {
    private static final ChunkPos CHUNK = new ChunkPos(0, 0);

    @Test
    void slicePreparationDistinguishesDisabledFromMalformedInput() {
        var disabled = RoadSliceConstruction.SliceWork.disabled();
        var malformed = RoadSliceConstruction.SliceWork.malformed();
        var ready = new RoadSliceConstruction.SliceWork(
                new net.shiroha233.roadweaver.pathlogic.construction.ConstructionSliceState(0, 0, i -> i),
                ignored -> {}, () -> true);

        assertEquals(RoadSliceConstruction.SliceWork.Status.DISABLED, disabled.status());
        assertEquals(RoadSliceConstruction.SliceWork.Status.MALFORMED, malformed.status());
        assertEquals(RoadSliceConstruction.SliceWork.Status.READY, ready.status());
        assertNull(disabled.state());
        assertNull(malformed.state());
        assertNotNull(ready.state());
    }

    @Test
    @SuppressWarnings("unchecked")
    void unfinishedRefusedAndSupersededSlicesKeepTheTreeUntilSettlement() throws Exception {
        var unsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        unsafe.setAccessible(true);
        var level = (ServerLevel) ((sun.misc.Unsafe) unsafe.get(null)).allocateInstance(ServerLevel.class);
        var previous = TreeShape.data;
        TreeShape.data = new short[]{1143, 0, 0, 0};
        var tree = new BlockPos(1, 64, 1);
        var plan = RoadChunkPlan.empty(CHUNK, 4, 1);
        try {
            assertTrue(HugeTreeReservation.reserveResult(level, "trees/oak", tree, null, -1).reserved());
            for (String state : List.of("待补建", "写回失败", "换代", "已结案")) {
                var access = new RoadChunkConstruction(level, level, CHUNK, RandomSource.create(1), new ModConfig(), plan);
                if (state.equals("待补建") || state.equals("换代")) {
                    var pending = RoadChunkConstruction.class.getDeclaredField("incompleteRoads");
                    pending.setAccessible(true);
                    ((Set<Long>) pending.get(access)).add(1L);
                }
                if (state.equals("写回失败")) {
                    var failed = RoadChunkConstruction.class.getDeclaredField("refusalWriteFailed");
                    failed.setAccessible(true);
                    failed.setBoolean(access, true);
                }
                if (state.equals("换代")) {
                    var refusals = RoadChunkConstruction.class.getDeclaredField("refusals");
                    refusals.setAccessible(true);
                    var refusal = new RoadSliceConstruction.RefusalAccumulator(null, 1L);
                    refusal.stations().put(5, "lava");
                    ((Map<Long, RoadSliceConstruction.RefusalAccumulator>) refusals.get(access)).put(1L, refusal);
                    // 当前世界没有发布本次片段，写拒建台账必须延后。
                    assertThrows(RoadChunkPlan.Deferred.class, () -> access.finish(plan, false));
                } else {
                    assertFalse(access.finish(plan, false));
                }
                access.release();
                assertEquals(!state.equals("已结案"), HugeTreeReservation.isReserved(level, tree), state);
            }
        } finally {
            TreeShape.data = previous;
            HugeTreeReservation.clearForLevel(level);
        }
    }

    @Test
    void unavailableInitialPlanRetainsDeferredFailureDuringRelease() {
        var plan = RoadChunkPlan.unavailable(CHUNK, 4, 3, RoadChunkPlan.Outcome.RETRYABLE_FAILURE);
        var access = new RoadChunkConstruction(null, null, CHUNK, net.minecraft.util.RandomSource.create(1),
                new net.shiroha233.roadweaver.config.ModConfig(), plan);
        var transaction = new net.shiroha233.roadweaver.pathlogic.construction.ConstructionChunkTransaction<>(access);
        assertThrows(RoadChunkPlan.Deferred.class, transaction::run,
                "准备前释放不能用空指针覆盖原来的计划延后结果");
        assertEquals(net.shiroha233.roadweaver.pathlogic.construction.ConstructionChunkTransaction.State.FAILED,
                transaction.state());
    }

    @Test
    void cancellationBeforePreparationReleasesWithoutWorldWrites() {
        var access = new RoadChunkConstruction(null, null, CHUNK, net.minecraft.util.RandomSource.create(1),
                new net.shiroha233.roadweaver.config.ModConfig(), RoadChunkPlan.empty(CHUNK, 4, 3));
        var cursor = new net.shiroha233.roadweaver.pathlogic.construction.ConstructionTransactionCursor<>(access);
        assertDoesNotThrow(cursor::cancel, "尚未加载计划也必须允许释放事务预留");
        assertEquals(net.shiroha233.roadweaver.pathlogic.construction.ConstructionTransactionCursor.Stage.CANCELLED,
                cursor.stage());
        assertFalse(cursor.runAll());
    }

    @Test
    void precheckAndPlacementConsumeOneCompiledPlan() {
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int x = 2; x < 9; x++) {
            var pos = new BlockPos(x, 64, 4);
            stations.add(new RoadSegmentPlacement(pos, List.of(pos)));
        }
        var road = new RoadData(1, 0, List.of(), List.of(), stations, List.of(),
                java.util.Collections.nCopies(stations.size(), 64), 11L, 13L);
        var first = RoadChunkPlanCompiler.compile(CHUNK, List.of(road), false, 4, 7L);
        assertFalse(first.slices().isEmpty(), "有效道路必须真的编译出切片");

        var reads = new AtomicInteger();
        var usedRevisions = new ArrayList<Long>();
        assertEquals(PLACED, PathFeature.replayPlan(
                () -> reads.getAndIncrement() == 0 ? first : RoadChunkPlan.empty(CHUNK, 4, 8L),
                compiled -> {
                    usedRevisions.add(compiled.revision());
                    assertSame(first, compiled);
                    return true;
                }));
        assertEquals(1, reads.get());
        assertEquals(List.of(7L), usedRevisions);
        assertEquals(NO_PLACEMENT, PathFeature.replayPlan(() -> first, ignored -> false));
    }

    @Test
    void emptyPlanNeverInvokesPlacement() {
        var reads = new AtomicInteger();
        assertEquals(EMPTY_PLAN, PathFeature.replayPlan(() -> {
            reads.incrementAndGet();
            return RoadChunkPlan.empty(CHUNK, 4, 9L);
        }, ignored -> fail("擦边空计划不应该落块或释放预留")));
        assertEquals(1, reads.get());
    }

    @Test
    void disabledAndFailedPlansNeverBecomeTerminalEmpty() {
        for (var status : List.of(RoadChunkPlan.Outcome.DISABLED, RoadChunkPlan.Outcome.RETRYABLE_FAILURE)) {
            var unavailable = RoadChunkPlan.unavailable(CHUNK, 4, 10, status);
            assertEquals(DEFERRED, PathFeature.replayPlan(() -> unavailable,
                    ignored -> fail("暂时不可用不能落块或永久结案")));
            assertThrows(RoadChunkPlan.Deferred.class, unavailable::requireAvailable);
        }
    }

    @Test
    void failureDuringRefreshedPlanIsDeferredRatherThanConstructionAttempt() {
        var pos = new BlockPos(4, 64, 4);
        var road = new RoadData(1, 0, List.of(), List.of(),
                List.of(new RoadSegmentPlacement(pos, List.of(pos)),
                        new RoadSegmentPlacement(pos.east(), List.of(pos.east())),
                        new RoadSegmentPlacement(pos.east(2), List.of(pos.east(2)))),
                List.of(), List.of(64, 64, 64), 11, 13);
        var plan = RoadChunkPlanCompiler.compile(CHUNK, List.of(road), false, 4, 2);
        assertFalse(plan.slices().isEmpty());
        assertEquals(DEFERRED, PathFeature.replayPlan(() -> plan, ignored -> {
            RoadChunkPlan.unavailable(CHUNK, 4, 3, RoadChunkPlan.Outcome.RETRYABLE_FAILURE).requireAvailable();
            return true;
        }));
    }
}
