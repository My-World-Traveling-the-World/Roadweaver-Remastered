package net.shiroha233.roadweaver.client.loading;

import java.nio.file.Files;
import java.nio.file.Path;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.runtime.progress.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 直接驱动正式进度发布器；另验真实入口接线，不把纯布局测试当客户端启动证明。 */
class StartupProgressUiTest {
    @AfterEach void clear() { SamplingTelemetry.reset(); }

    @Test void delayedTaskUsesOriginalOrdinalAfterDeduplicationAndDisappearsOnFinish() {
        SamplingTelemetry.reset();
        var first = new StructureConnection(BlockPos.ZERO, new BlockPos(64, 0, 0), ConnectionStatus.PLANNED);
        var second = new StructureConnection(BlockPos.ZERO, new BlockPos(96, 0, 0), ConnectionStatus.PLANNED);
        SamplingTelemetry.beginNetworkPlan(java.util.List.of(first, first, second));
        SamplingTelemetry.beginRoadTask("road_grade_repair", second, 2);
        try {
            assertNull(SamplingTelemetry.longestRunningRoute(Long.MAX_VALUE));
            var active = SamplingTelemetry.longestRunningRoute(0);
            assertEquals(2, active.ordinal());
            assertEquals("road_grade_repair", active.state());
        } finally {
            SamplingTelemetry.finishRoadTask();
        }
        assertNull(SamplingTelemetry.longestRunningRoute(0));
    }

    @Test void corridorCheckKeepsPathStageAndPublishesItsOwnLabel() {
        SamplingTelemetry.reset();
        SamplingTelemetry.enterStage(InitialGenerationStage.COARSE_PATHING, "pathing");
        SamplingTelemetry.enterCorridorCheck();
        var s = SamplingTelemetry.snapshot(true);
        assertEquals(InitialGenerationStage.COARSE_PATHING, s.stage());
        assertEquals("gui.roadweaver.initgen.stage.corridor_check", s.stageLabel());
        assertEquals("predicting_road_corridor_structures", s.currentOperation());
        SamplingTelemetry.enterStage(InitialGenerationStage.ROAD_GENERATION, "roads");
        SamplingTelemetry.enterCorridorCheck();
        assertEquals("roads", SamplingTelemetry.snapshot(true).currentOperation());
    }

    @Test void expansionStartsAnExplicitNewRoundAndDoesNotKeepOldChecks() {
        SamplingTelemetry.reset();
        SamplingTelemetry.beginPlanningRound(1);
        SamplingTelemetry.enterStage(InitialGenerationStage.EXACT_SAMPLING, "sampling");
        SamplingTelemetry.enterStage(InitialGenerationStage.EXACT_PATHING, "pathing");
        assertEquals(3, SamplingTelemetry.snapshot(true).visitedStages().size());
        SamplingTelemetry.beginPlanningRound(2);
        var s = SamplingTelemetry.snapshot(true);
        assertEquals(2, s.planningRound());
        assertEquals(java.util.List.of(InitialGenerationStage.PLANNING), s.visitedStages());
        SamplingTelemetry.reset();
        assertEquals(0, SamplingTelemetry.snapshot(true).planningRound());
    }

    @Test void coarseTopologyShowsDiscoveredEndpointsWithoutPretendingToKnowItsProgress() {
        SamplingTelemetry.reset();
        SamplingTelemetry.beginPlanningRound(1);
        SamplingTelemetry.setPlanningTilePlan(1, "discovering_structures");
        SamplingTelemetry.beginCoarseTopology(35);
        var topology = SamplingTelemetry.snapshot(true);
        assertEquals(InitialGenerationStage.PLANNING, topology.stage());
        assertEquals("gui.roadweaver.initgen.stage.coarse_topology", topology.stageLabel());
        assertEquals("已收集端点 35", topology.subProgressLabel());
        assertEquals(1, topology.planningTilesDone());
        assertEquals(25, topology.stagePercent(), "已完成的是端点扫描，粗拓扑尚未结束");
        SamplingTelemetry.completePlanningSnapshots("structure_topology_ready");
        assertEquals(100, SamplingTelemetry.snapshot(true).stagePercent());
        // 扩域和新世界都不应把上一轮端点或里程碑带进新一轮。
        SamplingTelemetry.beginPlanningRound(2);
        assertEquals(0, SamplingTelemetry.snapshot(true).planningStartsTotal());
        assertEquals(0, SamplingTelemetry.snapshot(true).stagePercent());
    }

    private static java.util.List<StructureConnection> planned(int size) {
        return java.util.stream.IntStream.rangeClosed(1, size).mapToObj(i ->
                new StructureConnection(BlockPos.ZERO, new BlockPos(i * 32, 0, 0), ConnectionStatus.PLANNED)).toList();
    }

    private static RoadLoadingPanel panel() {
        return RoadLoadingPanel.from(SamplingTelemetry.snapshot(true));
    }

    private static void checkCount(net.minecraft.network.chat.Component count, String key, String expected) {
        var message = (TranslatableContents) count.getContents();
        assertEquals("gui.roadweaver.initgen.panel." + key, message.getKey());
        var fraction = (net.minecraft.network.chat.Component) message.getArgs()[0];
        assertEquals(expected, fraction.getString());
    }

    @Test void firstPassAndSavedOutcomesHaveSeparateCounts() {
        SamplingTelemetry.reset();
        var roads = planned(4);
        SamplingTelemetry.beginNetworkPlan(roads);
        SamplingTelemetry.enterStage(InitialGenerationStage.ROAD_GENERATION, "roads");
        SamplingTelemetry.recordNetworkResult(roads.get(0), ConnectionStatus.COMPLETED);
        SamplingTelemetry.recordNetworkResult(roads.get(1), ConnectionStatus.PROTECTED_GAP);
        SamplingTelemetry.recordNetworkResult(roads.get(2), ConnectionStatus.FAILED);
        SamplingTelemetry.recordNetworkResult(roads.get(0), ConnectionStatus.COMPLETED);
        SamplingTelemetry.beginRouteBatch();
        SamplingTelemetry.updateConnections(1, 0, 1, 0);
        checkCount(panel().primary(), "first", "3 / 4");
        assertEquals(RoadLoadingPanel.text("remaining", "1"), panel().secondary());

        SamplingTelemetry.recordNetworkResult(roads.get(1), ConnectionStatus.COMPLETED);
        SamplingTelemetry.recordNetworkResult(roads.get(3), ConnectionStatus.FILTERED);
        SamplingTelemetry.enterStage(InitialGenerationStage.POST_PROCESSING, "finalizing_network");
        checkCount(panel().primary(), "processed", "4 / 4");
        assertEquals(RoadLoadingPanel.text("results", "2", "0", "1", "1"), panel().first().value());
        assertEquals(0, SamplingTelemetry.snapshot(true).networkRoutes().pending());
    }

    @Test void parallelFirstPassMovesTheBarBeforePersistenceWithoutClaimingRoadsAreSaved() {
        SamplingTelemetry.reset();
        var roads = planned(4);
        SamplingTelemetry.beginNetworkPlan(roads);
        SamplingTelemetry.enterStage(InitialGenerationStage.ROAD_GENERATION, "generating_roads");
        SamplingTelemetry.beginRouteBatch();
        SamplingTelemetry.beginRoutePhase(SamplingTelemetry.RoutePhase.ORIGINAL, 4, "generating");
        for (int i : java.util.List.of(3, 2, 1, 2)) SamplingTelemetry.recordRouteProcessed(roads.get(i));
        var beforeSave = SamplingTelemetry.snapshot(true);
        assertEquals(75, beforeSave.stagePercent());
        assertEquals(83, beforeSave.overallPercent());
        assertEquals(0, beforeSave.networkRoutes().processed());
        SamplingTelemetry.recordRouteProcessed(roads.getFirst());
        SamplingTelemetry.enterStage(InitialGenerationStage.POST_PROCESSING, "processing_final_roads");
        SamplingTelemetry.setConstructionChunkPlan(4, "processing_final_roads");
        SamplingTelemetry.recordConstructionChunksDone(2);
        assertEquals(95, SamplingTelemetry.snapshot(true).overallPercent());
        SamplingTelemetry.recordConstructionChunksDone(4);
        assertEquals(99, SamplingTelemetry.snapshot(true).overallPercent());
        assertEquals(RoadLoadingPanel.text("validate"), panel().heading());
    }

    @Test void protectedRoutesAreSavedAndTheQueueHasItsOwnUnit() {
        SamplingTelemetry.reset();
        SamplingTelemetry.enterStage(InitialGenerationStage.COARSE_PATHING, "computing_coarse_paths");
        assertEquals(RoadLoadingPanel.text("counting"), panel().first().value());
        var roads = planned(5);
        SamplingTelemetry.beginNetworkPlan(roads);
        for (var road : roads) SamplingTelemetry.recordNetworkResult(road, ConnectionStatus.PROTECTED_GAP);
        SamplingTelemetry.enterStage(InitialGenerationStage.POST_PROCESSING, "finalizing_network");
        assertEquals(RoadLoadingPanel.text("saving"), panel().heading());
        SamplingTelemetry.recordQueuedChunks(593);
        checkCount(panel().primary(), "saved", "5 / 5");
        assertEquals(RoadLoadingPanel.text("finished"), panel().heading());
        assertEquals(RoadLoadingPanel.text("results", "0", "5", "0", "0"), panel().first().value());
        assertEquals(RoadLoadingPanel.text("queued", "593"), panel().second().value());
    }

    @Test void spawnPriorityRunsOneFullNetworkPassBeforeLocalRepair() {
        SamplingTelemetry.reset();
        var roads = planned(5);
        SamplingTelemetry.enterStage(InitialGenerationStage.COARSE_PATHING, "computing_coarse_paths");
        SamplingTelemetry.previewNetworkSize(5);
        SamplingTelemetry.setSpawnPriority(true);
        SamplingTelemetry.setCoarsePathPlan(2, "computing_coarse_paths");
        assertEquals(RoadLoadingPanel.text("compare_first", "5", "2"), panel().first().value());
        SamplingTelemetry.beginNetworkPlan(roads);
        SamplingTelemetry.setSpawnPriority(true);
        SamplingTelemetry.enterStage(InitialGenerationStage.ROAD_GENERATION, "generating_roads");
        SamplingTelemetry.beginRouteBatch();
        SamplingTelemetry.beginRoutePhase(SamplingTelemetry.RoutePhase.ORIGINAL, 5, "generating");
        checkCount(panel().primary(), "first", "0 / 5");
        assertEquals(RoadLoadingPanel.text("priority_batch", 0, "5"), panel().first().value());
        SamplingTelemetry.recordRouteProcessed(roads.get(2));
        SamplingTelemetry.recordRouteProcessed(roads.get(2));
        checkCount(panel().primary(), "first", "1 / 5");
        assertEquals(RoadLoadingPanel.text("remaining", "4"), panel().secondary());
        assertEquals(RoadLoadingPanel.text("priority_batch", 0, "4"), panel().first().value());
        for (var road : roads) if (road != roads.get(2)) SamplingTelemetry.recordRouteProcessed(road);
        checkCount(panel().primary(), "first", "5 / 5");
        SamplingTelemetry.beginRoutePhase(SamplingTelemetry.RoutePhase.LOCAL_REPAIR, 2, "local_repair_step_2");
        SamplingTelemetry.recordRouteProcessed(roads.getFirst());
        SamplingTelemetry.beginRoutePhase(SamplingTelemetry.RoutePhase.LOCAL_REPAIR, 1, "local_repair_step_1");
        SamplingTelemetry.beginRoadTask("road_grade_repair", roads.getLast(), 1);
        try {
            checkCount(panel().primary(), "batch_done", "1 / 2");
            assertEquals(RoadLoadingPanel.text("transferred", "5", "5", "2"), panel().first().value());
            assertEquals("5", ((TranslatableContents) panel().second().value().getContents()).getArgs()[0]);
            assertEquals(RoadLoadingPanel.text("op.road_grade_repair"), panel().operation());
        } finally {
            SamplingTelemetry.finishRoadTask();
        }
    }

    @Test void finalCheckIsIndependentOfWorkerHeartbeatsAndLateCompletions() {
        SamplingTelemetry.reset();
        SamplingTelemetry.enterStage(InitialGenerationStage.POST_PROCESSING, "merging_final_network");
        SamplingTelemetry.setConstructionChunkPlan(4, "merging_final_network");
        SamplingTelemetry.recordMergeCandidates(2);
        assertEquals(RoadLoadingPanel.text("need_merge", "2"), panel().secondary());
        Runnable late = SamplingTelemetry.finalRoadCounter();
        SamplingTelemetry.setConstructionChunkPlan(4, "processing_final_roads");
        late.run();
        SamplingTelemetry.finalRoadCounter().run();
        SamplingTelemetry.beginRoadTask("road_water_scan");
        try {
            assertEquals(RoadLoadingPanel.text("validate"), panel().heading());
            checkCount(panel().primary(), "checked", "1 / 4");
        } finally {
            SamplingTelemetry.finishRoadTask();
        }
    }

    @Test void scanningSitesKeepsTilesAndStartsIndependent() {
        SamplingTelemetry.reset();
        SamplingTelemetry.setPlanningTilePlan(1, "discovering_structures");
        SamplingTelemetry.recordPlanningTileDone();
        SamplingTelemetry.setPlanningStartPlan(6331, "loading_exact_structure_starts");
        for (int i = 0; i < 32; i++) SamplingTelemetry.recordPlanningStartDone(i < 30);
        SamplingTelemetry.setPlanningActiveWorkers(8);
        checkCount(panel().primary(), "tiles", "1 / 1");
        checkCount(panel().secondary(), "starts", "32 / 6,331");
        assertEquals(RoadLoadingPanel.text("starts_found", "2", "30"), panel().first().value());
        assertEquals(RoadLoadingPanel.text("starts_left", "6,299", 8), panel().second().value());
    }

    @Test void unexecutedExactBranchIsNeverCheckedByCoarsePathing() {
        SamplingTelemetry.reset();
        SamplingTelemetry.enterStage(InitialGenerationStage.COARSE_SAMPLING, "sampling");
        SamplingTelemetry.enterStage(InitialGenerationStage.COARSE_PATHING, "pathing");
        var display = LoadingOverlayText.displayStages(SamplingTelemetry.snapshot(true).visitedStages());
        assertEquals(java.util.List.of(InitialGenerationStage.PLANNING, InitialGenerationStage.COARSE_SAMPLING,
                InitialGenerationStage.COARSE_PATHING, InitialGenerationStage.ROAD_GENERATION,
                InitialGenerationStage.POST_PROCESSING, InitialGenerationStage.FINISHED), display);
    }

    @Test void cardFitsEveryLogicalScreenWithoutDroppingRows() {
        // 从小窗口到4K逻辑尺寸遍历；先断言实际有内容，再核对四条屏幕边界。
        for (int width : new int[] {160, 240, 320, 426, 854, 1920}) {
            for (int height : new int[] {90, 180, 240, 360, 480, 1080}) {
                for (int rows : new int[] {1, 7, 8, 10, 11}) {
                    var layout = LoadingCardLayout.fit(width, height, 360, rows);
                    assertTrue(layout.width() > 0 && layout.height() > 0);
                    assertTrue(layout.scale() > 0 && layout.scale() <= 1);
                    assertTrue(layout.x() >= 0 && layout.y() >= 0);
                    assertTrue(layout.x() + layout.width() * layout.scale() <= width + 0.001);
                    assertTrue(layout.y() + layout.height() * layout.scale() <= height + 0.001);
                    assertEquals(82 + rows * 12 + layout.bandHeight(), layout.height());
                }
            }
        }
        assertEquals(1F, LoadingCardLayout.fit(854, 480, 360, 8).scale());
        assertEquals(120, LoadingCardLayout.fit(854, 480, 360, 8).bandHeight());
    }

    @Test void productionUsesCorridorRoundAndResponsivePresentation() throws Exception {
        var root = Path.of("src/main/java/net/shiroha233/roadweaver");
        var corridor = Files.readString(root.resolve("pathlogic/structures/SnapshotOrchestrator.java"));
        assertTrue(corridor.contains("SamplingTelemetry.enterCorridorCheck();"));
        assertFalse(corridor.contains("InitialGenerationStage.PLANNING, \"predicting_road_corridor_structures\""));
        var planning = Files.readString(root.resolve("planning/AdaptivePlanningSession.java"));
        assertTrue(planning.contains("SamplingTelemetry.beginPlanningRound(state.rounds());"));
        assertTrue(planning.contains("SamplingTelemetry.beginCoarseTopology(points.size());"));
        var renderer = Files.readString(root.resolve("client/loading/LoadingGenerationOverlayRenderer.java"));
        assertTrue(renderer.contains("LoadingCardLayout.fit(sw, sh, 360, detailLines)"));
        assertTrue(renderer.contains("LoadingOverlayText.displayStages(snapshot.visitedStages())"));
        assertTrue(renderer.contains("graphics.pose().scale(layout.scale(), layout.scale(), 1F)"));
    }
}
