package net.shiroha233.roadweaver.runtime.progress;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class SamplingTelemetryTest {
    @AfterEach void clearProgress() { SamplingTelemetry.reset(); }

    @Test void intermediateWavePostProcessingCannotClaimTheWholeNetworkIsAlmostDone() {
        SamplingTelemetry.reset();
        var first = new StructureConnection(BlockPos.ZERO, new BlockPos(32, 0, 0), ConnectionStatus.PLANNED);
        var second = new StructureConnection(BlockPos.ZERO, new BlockPos(64, 0, 0), ConnectionStatus.PLANNED);
        SamplingTelemetry.beginNetworkPlan(java.util.List.of(first, second));
        SamplingTelemetry.recordNetworkResult(first, ConnectionStatus.COMPLETED);
        SamplingTelemetry.enterStage(InitialGenerationStage.POST_PROCESSING, "processing_final_roads");
        SamplingTelemetry.setConstructionChunkPlan(1, "processing_final_roads");
        SamplingTelemetry.recordConstructionChunksDone(1);
        assertEquals(75, SamplingTelemetry.snapshot(true).overallPercent());
        SamplingTelemetry.enterStage(InitialGenerationStage.COARSE_SAMPLING, "sampling_coarse_tiles");
        assertEquals(75, SamplingTelemetry.snapshot(true).overallPercent());
        SamplingTelemetry.recordNetworkResult(second, ConnectionStatus.COMPLETED);
        SamplingTelemetry.enterStage(InitialGenerationStage.POST_PROCESSING, "processing_final_roads");
        assertEquals(99, SamplingTelemetry.snapshot(true).overallPercent());
    }

    @Test void coarsePathDisplayUsesItsOwnPlanInsteadOfTheExactPathCounter() {
        SamplingTelemetry.reset();
        SamplingTelemetry.setExactPathPlan(99, "exact");
        SamplingTelemetry.recordExactPathDone();
        SamplingTelemetry.enterStage(InitialGenerationStage.COARSE_PATHING, "computing_coarse_paths");
        SamplingTelemetry.setCoarsePathPlan(2, "computing_coarse_paths");
        SamplingTelemetry.recordCoarsePathDone();
        var snapshot = SamplingTelemetry.snapshot(true);
        assertEquals(99, snapshot.exactPathsTotal());
        assertEquals(2, snapshot.coarsePathsTotal());
        assertEquals(1, snapshot.coarsePathsDone());
        assertEquals("粗路径 1/2", snapshot.subProgressLabel());
    }

    @Test void validationOperationsUpdateHeartbeatWithoutInventingProgress() {
        SamplingTelemetry.reset();
        var route = new StructureConnection(BlockPos.ZERO, new BlockPos(32, 0, 0), ConnectionStatus.PLANNED);
        SamplingTelemetry.beginRoadTask("road", route, 4);
        try {
            SamplingTelemetry.advanceCurrentRoadTask(400, "road");
            SamplingTelemetry.reportRoadTaskWaiting("final_water_terrain_columns");
            SamplingTelemetry.reportRoadTaskOperation("road_water_scan");
            var task = InitialRouteTaskDiagnostics.findFor(route, 4);
            assertEquals(400, task.progressPermille());
            assertEquals("none", task.waitingOn());
            assertEquals("road_water_scan", task.state());
            assertEquals("road_water_scan", SamplingTelemetry.snapshot(true).currentOperation());
        } finally {
            SamplingTelemetry.finishRoadTask();
        }
    }

    @Test void settlingTheCurrentPhaseAlsoUpdatesItsVisibleOperation() {
        SamplingTelemetry.reset();
        SamplingTelemetry.beginRoutePhase(SamplingTelemetry.RoutePhase.CANDIDATE, 8, "planning");
        SamplingTelemetry.settleRoutePhase(SamplingTelemetry.RoutePhase.CANDIDATE, 1, 1, 0, 0,
                "checking_attachment_approaches");
        var snapshot = SamplingTelemetry.snapshot(true);
        assertEquals(6, snapshot.candidateRoutes().pending());
        assertEquals("checking_attachment_approaches", snapshot.currentOperation());
    }

    @Test
    void spawnFirstBatchesKeepNetworkTotalsAndClearPreviousBatchResults() {
        SamplingTelemetry.reset();
        var routes = java.util.stream.IntStream.range(1, 21).mapToObj(index ->
                new StructureConnection(BlockPos.ZERO, new BlockPos(index * 32, 0, 0), ConnectionStatus.PLANNED)).toList();
        SamplingTelemetry.beginNetworkPlan(routes);
        SamplingTelemetry.enterStage(InitialGenerationStage.ROAD_GENERATION, "roads");
        SamplingTelemetry.beginRouteBatch();
        SamplingTelemetry.updateConnections(1, 0, 0, 0);
        SamplingTelemetry.beginRoutePhase(SamplingTelemetry.RoutePhase.ORIGINAL, 1, "sampling");
        SamplingTelemetry.settleRoutePhase(SamplingTelemetry.RoutePhase.ORIGINAL, 1, 0, 0, 0, "finished");
        SamplingTelemetry.updateConnections(1, 0, 1, 0);
        assertEquals(0, SamplingTelemetry.snapshot(true).networkRoutes().processed(), "未发布的计算结果不能算整网完成");
        SamplingTelemetry.recordNetworkResult(routes.getFirst(), ConnectionStatus.COMPLETED);
        SamplingTelemetry.recordNetworkResult(routes.getFirst(), ConnectionStatus.COMPLETED);

        SamplingTelemetry.beginRouteBatch();
        SamplingTelemetry.updateConnections(1, 0, 0, 0);
        SamplingTelemetry.beginRoutePhase(SamplingTelemetry.RoutePhase.ORIGINAL, 1, "sampling");
        var next = SamplingTelemetry.snapshot(true);
        assertEquals(20, next.networkRoutes().total());
        assertEquals(1, next.networkRoutes().processed(), "重复发布不能累计为两条路");
        assertEquals(19, next.networkRoutes().pending());
        assertEquals("路网已处理 1/20  本批 0/1", next.subProgressLabel());
        assertEquals(0, next.originalRoutes().done(), "新批次不能继承上一批的已完成一条");
        assertEquals(1, next.originalRoutes().pending());
        assertEquals(0, next.localRepairRoutes().total());
        assertEquals(5, next.stagePercent(), "整网分母为二十，不能因一条小批次结束而报满");
        assertTrue(next.overallPercent() >= 60 && next.overallPercent() < 90);
        SamplingTelemetry.reset();
        assertEquals(0, SamplingTelemetry.snapshot(true).networkRoutes().total());
    }

    @Test
    void coarseWorkersAndKnownPrecisionRemainVisibleDuringRouteRefinement() {
        SamplingTelemetry.reset();
        SamplingTelemetry.enterStage(InitialGenerationStage.ROAD_GENERATION, "roads");
        SamplingTelemetry.beginRouteBatch();
        SamplingTelemetry.updateConnections(1, 0, 0, 0);
        SamplingTelemetry.beginRoutePhase(SamplingTelemetry.RoutePhase.ORIGINAL, 1, "sampling");
        long first = SamplingTelemetry.setCoarsePathPlan(1, "computing_coarse_paths");
        SamplingTelemetry.setCurrentSamplingStep(4);
        SamplingTelemetry.coarsePathWorkerStarted(first);
        var active = SamplingTelemetry.snapshot(true);
        assertEquals(1, active.activeWorkers());
        assertEquals(1, active.originalRoutes().generating(), "粗寻路属于当前路线的实际工作");
        assertEquals("本批路线 0/1  粗路径 0/1", active.subProgressLabel());
        assertEquals("computing_coarse_paths", active.originalRoutes().status());
        assertEquals(4, active.originalRoutes().samplingStep());

        long next = SamplingTelemetry.setCoarsePathPlan(1, "computing_coarse_paths");
        SamplingTelemetry.coarsePathWorkerStarted(next);
        SamplingTelemetry.coarsePathWorkerFinished(first);
        SamplingTelemetry.coarsePathWorkerStarted(first);
        assertEquals(1, SamplingTelemetry.snapshot(true).activeWorkers(), "迟到旧任务不能污染新批次线程数");
        SamplingTelemetry.coarsePathWorkerFinished(next);
        SamplingTelemetry.beginRoadTask("road", null, 4);
        SamplingTelemetry.setCurrentSamplingStep(4);
        SamplingTelemetry.finishRoadTask();
        assertEquals(4, SamplingTelemetry.snapshot(true).currentSamplingStep(), "收集和发布阶段仍保留本批已知精度");
    }

    @Test
    void overlappingTilesKeepStructureProgressVisibleAndHandOffAlreadyFinishedTiles() {
        SamplingTelemetry.reset();
        SamplingTelemetry.setPlanningStartPlan(30, "loading_exact_structure_starts");
        SamplingTelemetry.recordPlanningStartDone(false);
        var ready = new java.util.concurrent.atomic.AtomicBoolean();
        var tiles = InitialGenerationCoarseSamplingProgress.alongsideStructures(ready::get);
        tiles.onPlan(3, 300);
        tiles.onTileCompleted(1, 3);
        var during = SamplingTelemetry.snapshot(true);
        assertEquals(InitialGenerationStage.PLANNING, during.stage());
        assertEquals("loading_exact_structure_starts", during.currentOperation());
        assertEquals(1, during.planningStartsDone());
        assertEquals(1, during.tilesLoaded());

        SamplingTelemetry.completePlanningSnapshots("structure_snapshots_ready");
        ready.set(true);
        tiles.onTileCompleted(2, 3);
        var after = SamplingTelemetry.snapshot(true);
        assertEquals(InitialGenerationStage.COARSE_SAMPLING, after.stage());
        assertEquals(2, after.tilesLoaded());
        assertEquals(3, after.tilesTotal());
        assertEquals(300, after.samplesTotal());
    }

    @Test
    void cacheOnlySamplingDoesNotDisplayThePreviousBatchSampleCount() {
        SamplingTelemetry.reset();
        SamplingTelemetry.recordSampleBatch("CPU", 18769, 500, "CPU", "");
        SamplingTelemetry.setTilePlan(2, 100, "sampling_coarse_tiles");
        SamplingTelemetry.recordTileMemoryHit();
        SamplingTelemetry.recordTileLoaded();
        SamplingTelemetry.recordTileMemoryHit();
        SamplingTelemetry.recordTileLoaded();
        var cached = SamplingTelemetry.snapshot(true);
        assertEquals(2, cached.tilesLoaded());
        assertEquals(2, cached.tilesFromMemory());
        assertEquals(0, cached.lastBatchSamples());
        assertEquals(0, cached.lastBatchMillis());
        assertEquals(0, cached.samplesPerSecond());
    }

    /**
     * 0.8.355：此用例原先叫 {@code overallProgressDoesNotKeepAStalePreviousStageMaximum}，
     * 断言「从 POST_PROCESSING 切到 COARSE_SAMPLING 后总进度从 99 掉回 17」——
     * 即**把进度条回退固化成了预期行为**。真机反馈（玩家：「大阶段进度统计好像有问题，
     * 有时候进度条会回退」）证明这是缺陷而非特性：{@link InitialGenerationStage} 的
     * {@code basePercent} 本身非单调（EXACT_PATHING=45 → COARSE_SAMPLING=15，
     * 而 COARSE_SAMPLING 在真机上要跑 40 分钟），阶段切换必然导致暴跌。
     * 现改为断言**单调不回退**：切换后保持已达成的 99，直到真实进度追上。
     */
    @Test
    void overallProgressNeverGoesBackwardsWhenStagesSwitch() {
        SamplingTelemetry.reset();
        SamplingTelemetry.enterStage(InitialGenerationStage.POST_PROCESSING, "post");
        SamplingTelemetry.setConstructionChunkPlan(1, "post");
        SamplingTelemetry.recordConstructionChunksDone(1);
        assertEquals(99, SamplingTelemetry.snapshot(true).overallPercent());

        // 切到一个 basePercent 更低的阶段：阶段百分比确实回到 7，但总进度不得回退。
        SamplingTelemetry.enterStage(InitialGenerationStage.COARSE_SAMPLING, "coarse");
        SamplingTelemetry.setTilePlan(100, 0L, "coarse");
        for (int i = 0; i < 7; i++) {
            SamplingTelemetry.recordTileLoaded();
        }

        assertEquals(7, SamplingTelemetry.snapshot(true).stagePercent());
        assertEquals(99, SamplingTelemetry.snapshot(true).overallPercent());
    }

    /**
     * 0.8.355：修复前，阶段刚进入时 {@code percent()} 因 {@code total<=0} 返回 100，
     * 总进度先冲到该阶段满值，等真实总数统计出来再掉回 —— 这是「回退」的第二个来源。
     */
    @Test
    void overallProgressDoesNotDropAfterStageTotalBecomesKnown() {
        SamplingTelemetry.reset();
        SamplingTelemetry.enterStage(InitialGenerationStage.EXACT_SAMPLING, "exact");
        // 总数未知时的瞬时读数。
        int beforeTotalKnown = SamplingTelemetry.snapshot(true).overallPercent();
        // 真实总数到位、尚未完成任何一条。
        SamplingTelemetry.setExactSamplingPlan(1000L, "exact");
        int afterTotalKnown = SamplingTelemetry.snapshot(true).overallPercent();

        assertTrue(afterTotalKnown >= beforeTotalKnown,
                "overall progress must not drop when the stage total becomes known: "
                        + beforeTotalKnown + " -> " + afterTotalKnown);
    }

    /**
     * 0.8.422：阶段刚进入、总数尚未公布时不得报满值。
     *
     * <p>修复前 {@code percent(total<=0)} 返回 100，配合峰值锁存会让进度条在进入
     * COARSE_SAMPLING 的瞬间跳到该阶段终点并长时间不动 —— 这正是真机里
     * 「加载好长时间然后一下蹦满」的机制。</p>
     */
    @Test
    void aStageWithNoPublishedTotalDoesNotClaimToBeFinished() {
        SamplingTelemetry.reset();
        SamplingTelemetry.enterStage(InitialGenerationStage.COARSE_SAMPLING, "coarse");

        var unknown = SamplingTelemetry.snapshot(true);
        assertEquals(0, unknown.stagePercent(), "总数未知时阶段内进度必须是 0，而不是 100");
        assertEquals(InitialGenerationStage.COARSE_SAMPLING.basePercent(), unknown.overallPercent(),
                "总数未知时总进度只能停在该阶段起点，不得跳到终点");

        // 总数公布后，真的没活干才报 100（旧行为保留）。
        SamplingTelemetry.setTilePlan(0, 0L, "coarse");
        assertEquals(100, SamplingTelemetry.snapshot(true).stagePercent(),
                "总数已公布且为 0 = 无活可干 = 已完成");
    }

    /** 跨任务重置时峰值必须清零，否则上一局的高进度会污染下一局。 */
    @Test
    void peakIsClearedByReset() {
        SamplingTelemetry.reset();
        SamplingTelemetry.enterStage(InitialGenerationStage.POST_PROCESSING, "post");
        SamplingTelemetry.setConstructionChunkPlan(1, "post");
        SamplingTelemetry.recordConstructionChunksDone(1);
        assertEquals(99, SamplingTelemetry.snapshot(true).overallPercent());

        SamplingTelemetry.reset();
        SamplingTelemetry.enterStage(InitialGenerationStage.PLANNING, "planning");
        assertEquals(0, SamplingTelemetry.snapshot(true).overallPercent());
    }

    @Test
    void routeStageIncludesActiveRouteWorkAndRetryStates() {
        SamplingTelemetry.reset();
        SamplingTelemetry.enterStage(InitialGenerationStage.ROAD_GENERATION, "roads");
        SamplingTelemetry.updateConnections(5, 1, 0, 0);
        SamplingTelemetry.updateRetryStates(2, 0);
        SamplingTelemetry.beginRoadTask("road");
        SamplingTelemetry.advanceCurrentRoadTask(500, "detour");

        var snapshot = SamplingTelemetry.snapshot(true);
        assertEquals(2, snapshot.connectionsLocalSampling());
        assertEquals(0, snapshot.connectionsFallbackCandidates());
        assertEquals(10, snapshot.stagePercent());

        SamplingTelemetry.finishRoadTask();
        SamplingTelemetry.updateRetryStates(0, 2);
        snapshot = SamplingTelemetry.snapshot(true);
        assertEquals(2, snapshot.connectionsFallbackCandidates());
    }

    @Test
    void routePhaseCountersArePublishedIndependently() {
        SamplingTelemetry.reset();
        SamplingTelemetry.beginRoutePhase(
                SamplingTelemetry.RoutePhase.ORIGINAL, 3);
        SamplingTelemetry.routePhaseWorkerStarted();
        SamplingTelemetry.routePhaseAttemptCompleted(true);
        SamplingTelemetry.routePhaseWorkerFinished();

        SamplingTelemetry.beginRoutePhase(
                SamplingTelemetry.RoutePhase.LOCAL_REPAIR, 2);
        SamplingTelemetry.routePhaseWorkerStarted();
        SamplingTelemetry.routePhaseAttemptCompleted(false);
        SamplingTelemetry.routePhaseWorkerFinished();

        var snapshot = SamplingTelemetry.snapshot(true);
        assertEquals(3, snapshot.originalRoutes().total());
        assertEquals(1, snapshot.originalRoutes().done());
        assertEquals(2, snapshot.localRepairRoutes().total());
        assertEquals(1, snapshot.localRepairRoutes().failed());
        assertEquals(0, snapshot.candidateRoutes().total());
    }

    @Test void runtimeSamplingCannotReopenTheFinishedStartupStage() {
        SamplingTelemetry.reset();
        SamplingTelemetry.finish();
        var before = SamplingTelemetry.snapshot(false);
        SamplingTelemetry.enterStage(InitialGenerationStage.COARSE_PATHING, "runtime");
        SamplingTelemetry.setCoarsePathPlan(20, "runtime");
        SamplingTelemetry.recordSampleBatch("CPU", 100, 1, "CPU", "");
        var after = SamplingTelemetry.snapshot(false);
        assertEquals(before.stage(), after.stage());
        assertEquals(before.currentOperation(), after.currentOperation());
        assertEquals(before.samplesDone(), after.samplesDone());
    }

}
