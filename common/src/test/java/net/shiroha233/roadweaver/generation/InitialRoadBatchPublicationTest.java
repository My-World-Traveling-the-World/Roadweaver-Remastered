package net.shiroha233.roadweaver.generation;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.runtime.RoadLifecycle;
import net.shiroha233.roadweaver.runtime.progress.InitialGenerationStage;
import net.shiroha233.roadweaver.runtime.progress.SamplingTelemetry;
import net.shiroha233.roadweaver.util.RouteFailureScope;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

/** 覆盖批次提交中断和存储拒绝发生在最终收集之前的出口。 */
class InitialRoadBatchPublicationTest {
    @Test
    void mergedCopyOnlyClaimsAnUnambiguousOriginalRoute() {
        var lower = new StructureConnection(new BlockPos(1, 64, 0), new BlockPos(2, 64, 0));
        var upper = new StructureConnection(lower.from().above(16), lower.to().above(16));
        var first = new InitialGenManager.GenResult(PlannedPathKey.of(lower), lower,
                RoadGenerationService.InitialTaskResult.COMPLETED, road());
        var second = new InitialGenManager.GenResult(PlannedPathKey.of(upper), upper,
                RoadGenerationService.InitialTaskResult.COMPLETED, road());
        var one = new InitialRoadReceipt(List.of(lower), List.of(), Map.of(first.originalKey(), first));
        assertSame(lower, new InitialRoadReceipt.OriginalRoutes(one).find(road()));
        var both = new InitialRoadReceipt(List.of(lower, upper), List.of(),
                Map.of(first.originalKey(), first, second.originalKey(), second));
        var routes = new InitialRoadReceipt.OriginalRoutes(both);
        assertSame(lower, routes.find(first.road()));
        assertSame(upper, routes.find(second.road()));
        assertNull(routes.find(road()), "同一平面端点有两层道路，不能把合路副本强行归给其中一条");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3})
    void reportsThreeFinishedChecksEvenWhenTheFirstTaskIsSlow(int slow) {
        SamplingTelemetry.reset();
        try {
            SamplingTelemetry.enterStage(InitialGenerationStage.POST_PROCESSING, "processing_final_roads");
            SamplingTelemetry.setConstructionChunkPlan(4, "processing_final_roads");
            var roads = List.of(road(), road(), road(), road());
            var expected = roads.stream().map(road -> new InitialGenManager.FinalRoadWork(
                    InitialPlanLifecycleOps.ownerKey(road), road)).toList();
            var futures = new ArrayList<CompletableFuture<InitialGenManager.FinalRoadWork>>();
            for (var work : expected) futures.add(CompletableFuture.completedFuture(work));
            futures.set(slow, new CompletableFuture<>());
            var wait = new InitialRoadWait(ready -> {
                assertFalse(ready.getAsBoolean());
                assertEquals(3, SamplingTelemetry.snapshot(true).constructionChunksDone());
                futures.get(slow).complete(expected.get(slow));
            });
            var results = InitialRoadBatchPublisher.collectFinalRoads(roads, futures, wait);
            for (int i = 0; i < results.size(); i++) assertSame(expected.get(i), results.get(i));
            assertEquals(4, SamplingTelemetry.snapshot(true).constructionChunksDone());
        } finally {
            SamplingTelemetry.reset();
        }
    }

    @Test
    void finalCollectionPreservesMissingInputBesidePermanentAndUnknownFailureControls() {
        var roads = List.of(road(), road(), road());
        var results = InitialRoadBatchPublisher.collectFinalRoads(roads, List.of(
                CompletableFuture.failedFuture(new java.io.UncheckedIOException(new java.io.IOException("终验输入暂缺"))),
                CompletableFuture.failedFuture(new IllegalStateException("终验内部错误")),
                CompletableFuture.completedFuture(new InitialGenManager.FinalRoadWork(
                        InitialPlanLifecycleOps.ownerKey(roads.getLast()), null, RouteFailureScope.Reason.NO_FEASIBLE))),
                new InitialRoadWait(null));
        assertEquals(List.of(RouteFailureScope.Reason.MISSING_INPUT, RouteFailureScope.Reason.ERROR,
                RouteFailureScope.Reason.NO_FEASIBLE), results.stream().map(InitialGenManager.FinalRoadWork::failureReason).toList());
        assertTrue(results.stream().allMatch(result -> result.road() == null));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedSubmissionCancelsPreviouslySubmittedRoads(boolean fatal) {
        var pending = new CompletableFuture<InitialGenManager.FinalRoadWork>();
        var first = road();
        var rejected = new RejectedExecutionException("后处理池停止接收任务");
        var error = new AssertionError("提交阶段发生致命错误");
        var submissions = new ArrayList<RoadData>();
        Class<? extends Throwable> expected = fatal ? AssertionError.class : RejectedExecutionException.class;
        Throwable thrown = assertThrows(expected,
                () -> InitialRoadBatchPublisher.collectFinalRoads(List.of(first, road()), candidate -> {
                    submissions.add(candidate);
                    if (candidate == first) return pending;
                    if (fatal) throw error;
                    throw rejected;
                }, new InitialRoadWait(null)));
        assertSame(fatal ? error : rejected, thrown);
        assertEquals(2, submissions.size());
        assertTrue(pending.isCancelled(), "第二路提交失败时，第一路不能成为无人收集的在途任务");
    }

    @Test
    void stoppedStorageCancelsPublicationBeforeRemovingUnacceptedRoads() {
        boolean wasStopping = RoadLifecycle.isStopping();
        var roads = new ArrayList<>(List.of(road()));
        RoadLifecycle.beginStopping();
        try {
            assertThrows(java.util.concurrent.CancellationException.class,
                    () -> InitialRoadBatchPublisher.commit(null, roads), "存储拒绝整个批次必须取消发布");
            assertEquals(1, roads.size(), "取消出口保留提交前的待办，不能先清空后报告空成功");
        } finally {
            if (!wasStopping) RoadLifecycle.beginStarting();
        }
    }

    private static RoadData road() {
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int x = 0; x < 5; x++) {
            var center = new BlockPos(x, 64, 0);
            stations.add(new RoadSegmentPlacement(center, List.of(center)));
        }
        return new RoadData(3, 0, List.of(), List.of(), stations, List.of(),
                List.of(64, 64, 64, 64, 64), 1L, 2L);
    }
}
