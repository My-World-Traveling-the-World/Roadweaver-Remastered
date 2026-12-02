package net.shiroha233.roadweaver.generation;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadStructureValidator;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadWaterValidator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.planning.path.PlannedPathKey;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

class InitialMergedRoadValidationTest {
    @Test
    void failedHeightPrefetchLeavesOtherBatchesAndRoadPlanningAvailable() {
        var failed = CompletableFuture.failedFuture(new IllegalStateException("sample batch failed"));
        var ready = CompletableFuture.completedFuture(7);
        var waited = new ArrayList<Future<?>>();
        // 保留故障批次之外的预取结果，逐路精采入口才有机会继续执行。
        int missed = InitialRouteSubmitOps.awaitHeightPrefetch(List.of(failed, ready), future -> {
            waited.add(future);
            future.get();
        }, () -> false, "4");
        assertEquals(1, missed);
        assertEquals(List.of(failed, ready), waited);
        assertEquals(7, ready.join());
    }

    @Test
    void stoppingDuringHeightPrefetchCancelsTheRemainingBatch() {
        var current = new CompletableFuture<>();
        var pending = new CompletableFuture<>();
        var stopped = new java.util.concurrent.atomic.AtomicBoolean();
        assertThrows(CancellationException.class, () -> InitialRouteSubmitOps.awaitHeightPrefetch(
                List.of(current, pending), future -> {
                    assertSame(current, future);
                    stopped.set(true);
                    throw new CancellationException("world stopped while sampling");
                }, stopped::get, "4"));
        assertTrue(current.isCancelled());
        assertTrue(pending.isCancelled());
    }

    @Test
    void batchCollectorPumpsQueuedServerWorkBeforeReadingResult() {
        var key = PlannedPathKey.of(BlockPos.ZERO, new BlockPos(20, 64, 0));
        var result = new InitialGenManager.GenResult(key, null, RoadGenerationService.InitialTaskResult.COMPLETED, road(0));
        var future = new CompletableFuture<InitialGenManager.GenResult>() {
            private int checks;
            @Override public boolean isDone() {
                if (++checks > 4 && !super.isDone()) fail("路批未泵送排队任务");
                return super.isDone();
            }
        };
        // 只有服务端执行了回投任务，工作线程才能交付该路。
        var wait = new InitialRoadWait(ready -> future.complete(result));
        var batch = InitialRouteSubmitOps.collectInitialRouteBatch(null, List.of(), -1, List.of(future), wait);
        assertSame(result, batch.results().get(key));
        assertEquals(List.of(result.road()), batch.roads());
    }

    @Test
    void finalRoadWaitPumpsQueuedServerWorkBeforeJoining() {
        var future = new CompletableFuture<String>() {
            @Override public String join() {
                assertTrue(isDone(), "最终验证要等回投任务完成才能取值");
                return super.join();
            }
        };
        var wait = new InitialRoadWait(ready -> {
            assertFalse(ready.getAsBoolean());
            future.complete("verified");
            assertTrue(ready.getAsBoolean());
        });
        assertEquals("verified", wait.join(future));
    }

    @Test
    void mergedRoadWithoutDuplicateJunctionsStillRunsTheWorldChecks() {
        RoadData original = road(0);
        RoadData merged = road(1);
        // 夹具通过基本校验，且没有重复路口能触发旧版引用比较。
        assertTrue(RoadDataValidator.validateFinalRoad(merged).valid());
        assertSame(merged, RoadDataValidator.normalizeDuplicateJunctions(merged));
        var visited = new ArrayList<String>();
        var result = InitialRoutePersistOps.processFinalRoad(null, merged,
                Map.of(InitialPlanLifecycleOps.ownerKey(original), original), null, Set.of(),
                new TerrainSamplingCache(), new InitialRoutePersistOps.FinalChecks(
                        road -> { assertSame(merged, road); visited.add("repair"); return road; },
                        road -> { assertSame(merged, road); visited.add("spans"); return road; },
                        road -> {
                            visited.add(road == merged ? "merged-water" : "original-water");
                            return new FinalRoadWaterValidator.ValidationResult(false, "fixture-underwater", null);
                        },
                        road -> fail("入水路线不应到达结构验收或写盘")), true);
        assertNull(result.road());
        assertEquals(List.of("repair", "spans", "merged-water", "original-water"), visited);
    }

    @Test
    void refinedMergedRoadSkipsOnlyTheRepeatedContinuityRepair() {
        RoadData original = road(0);
        RoadData merged = road(1);
        var visited = new ArrayList<String>();
        var result = InitialRoutePersistOps.processFinalRoad(null, merged,
                Map.of(InitialPlanLifecycleOps.ownerKey(original), original), null,
                Set.of(net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage.computeFingerprint(merged)),
                new TerrainSamplingCache(), new InitialRoutePersistOps.FinalChecks(
                        road -> fail("已经精修的同一结果不需要再跑连续性修复"),
                        road -> { visited.add("spans"); return road; },
                        road -> { visited.add("water"); return new FinalRoadWaterValidator.ValidationResult(true, "", null); },
                        road -> { visited.add("structure"); return new FinalRoadStructureValidator.ValidationResult(false, "fixture-building", null); }), true);
        assertNull(result.road());
        assertEquals(List.of("spans", "water", "structure", "structure"), visited);
    }

    private static RoadData road(int z) {
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int x = 0; x < 5; x++) {
            var center = new BlockPos(x, 64, z);
            stations.add(new RoadSegmentPlacement(center, List.of(center)));
        }
        return new RoadData(3, 0, List.of(), List.of(),
                stations, List.of(), List.of(64, 64, 64, 64, 64), 1L, 2L);
    }
}
