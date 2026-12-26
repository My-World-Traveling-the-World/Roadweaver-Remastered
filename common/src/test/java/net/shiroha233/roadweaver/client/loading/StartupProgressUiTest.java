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

    @Test void mainCounterUsesPublishedRoutesAcrossBatchesAndFinalization() {
        SamplingTelemetry.reset();
        var roads = java.util.stream.IntStream.rangeClosed(1, 4).mapToObj(i ->
                new StructureConnection(BlockPos.ZERO, new BlockPos(i * 32, 0, 0), ConnectionStatus.PLANNED)).toList();
        SamplingTelemetry.beginNetworkPlan(roads);
        SamplingTelemetry.enterStage(InitialGenerationStage.ROAD_GENERATION, "roads");
        SamplingTelemetry.recordNetworkResult(roads.get(0), ConnectionStatus.COMPLETED);
        SamplingTelemetry.recordNetworkResult(roads.get(1), ConnectionStatus.PROTECTED_GAP);
        SamplingTelemetry.recordNetworkResult(roads.get(2), ConnectionStatus.FAILED);
        SamplingTelemetry.recordNetworkResult(roads.get(0), ConnectionStatus.COMPLETED);
        SamplingTelemetry.beginRouteBatch();
        SamplingTelemetry.updateConnections(1, 0, 1, 0);
        var line = (TranslatableContents) LoadingGenerationOverlayRenderer.progressLine(SamplingTelemetry.snapshot(true)).getContents();
        assertEquals("gui.roadweaver.initgen.network_progress", line.getKey());
        assertArrayEquals(new Object[]{4, 3, 1}, line.getArgs());

        SamplingTelemetry.recordNetworkResult(roads.get(1), ConnectionStatus.COMPLETED);
        SamplingTelemetry.recordNetworkResult(roads.get(3), ConnectionStatus.FILTERED);
        SamplingTelemetry.enterStage(InitialGenerationStage.POST_PROCESSING, "finalizing_network");
        var snapshot = SamplingTelemetry.snapshot(true);
        line = (TranslatableContents) LoadingGenerationOverlayRenderer.progressLine(snapshot).getContents();
        assertArrayEquals(new Object[]{4, 4, 0}, line.getArgs());
        assertEquals(0, snapshot.networkRoutes().protectedGaps());
        assertEquals(1, snapshot.networkRoutes().failed());
        assertEquals(1, snapshot.networkRoutes().filtered());
    }

    @Test void protectedRoutesCountAsProcessedWithoutClaimingTheyAreComplete() {
        SamplingTelemetry.reset();
        SamplingTelemetry.enterStage(InitialGenerationStage.COARSE_PATHING, "computing_coarse_paths");
        var counting = (TranslatableContents) LoadingGenerationOverlayRenderer.progressLine(
                SamplingTelemetry.snapshot(true)).getContents();
        assertEquals("gui.roadweaver.initgen.network_counting", counting.getKey());
        var roads = java.util.stream.IntStream.rangeClosed(1, 5).mapToObj(i ->
                new StructureConnection(BlockPos.ZERO, new BlockPos(i * 32, 0, 0), ConnectionStatus.PLANNED)).toList();
        SamplingTelemetry.beginNetworkPlan(roads);
        for (var road : roads) SamplingTelemetry.recordNetworkResult(road, ConnectionStatus.PROTECTED_GAP);

        var snapshot = SamplingTelemetry.snapshot(true);
        var count = (TranslatableContents) LoadingGenerationOverlayRenderer.progressLine(snapshot).getContents();
        var outcome = (TranslatableContents) LoadingGenerationOverlayRenderer.outcomeLine(snapshot.networkRoutes()).getContents();
        assertArrayEquals(new Object[]{5, 5, 0}, count.getArgs());
        assertEquals("gui.roadweaver.initgen.network_outcomes", outcome.getKey());
        assertArrayEquals(new Object[]{0, 5, 0, 0}, outcome.getArgs());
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
