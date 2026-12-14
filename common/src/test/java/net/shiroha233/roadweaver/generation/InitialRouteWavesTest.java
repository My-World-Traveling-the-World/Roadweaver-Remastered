/* 文件职责：从实际波次收集入口核对原稿、修复稿、失败原因和阶段交接。 */
package net.shiroha233.roadweaver.generation;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.CoordKeys;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.generation.InitialGenManager.BatchGenerationResult;
import net.shiroha233.roadweaver.generation.InitialGenManager.GenResult;
import net.shiroha233.roadweaver.runtime.progress.SamplingTelemetry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.*;

class InitialRouteWavesTest {
    private static final StructureConnection CONNECTION = new StructureConnection(BlockPos.ZERO, BlockPos.ZERO.east(100));
    private static final PlannedPathKey KEY = PlannedPathKey.of(CONNECTION);

    @BeforeEach
    void resetProgress() {
        InitialGenManager.resetForServerStop();
        SamplingTelemetry.beginRoutePhase(SamplingTelemetry.RoutePhase.LOCAL_REPAIR, 1, "generating");
    }

    @AfterEach
    void clearProgress() {
        InitialGenManager.resetForServerStop();
    }

    @Test
    void onlyLocatedSlopeAndCrossStationLockFailuresGetOneFinerGrid() {
        var slope = new ProfileConflict(ProfileConflict.Reason.SLOPE_WINDOW, 0, 15, 364, 362);
        var failed = RoadGenerationService.InitialTaskResult.FAILED;
        var located = new GenResult(KEY, CONNECTION, failed, null, slope.atRepairCenter(CONNECTION.from()));
        assertTrue(InitialRouteWaves.needsUnitGrid(located, 2));
        var locked = new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT, 0, 16, 347, 339, CONNECTION.from());
        assertTrue(InitialRouteWaves.needsUnitGrid(new GenResult(KEY, CONNECTION, failed, null, locked), 2));
        assertFalse(InitialRouteWaves.needsUnitGrid(new GenResult(KEY, CONNECTION, failed, null, locked), 1));
        assertFalse(InitialRouteWaves.needsUnitGrid(new GenResult(KEY, CONNECTION, failed, null,
                new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT, 0, 0, 347, 339, CONNECTION.from())), 2));
        assertFalse(InitialRouteWaves.needsUnitGrid(located, 1));
        assertFalse(InitialRouteWaves.needsUnitGrid(new GenResult(KEY, CONNECTION, failed, null, slope), 2));
        assertFalse(InitialRouteWaves.needsUnitGrid(new GenResult(KEY, CONNECTION, failed, null,
                new ProfileConflict(ProfileConflict.Reason.COVER, 0, 15, 364, 362, CONNECTION.from())), 2));
    }

    @Test
    void missingGenerationResultRequiresAConfirmedSpliceMissForRetry() {
        var routes = routes();
        var first = conflict(70).atRepairCenter(CONNECTION.from().east(10));
        routes.profileFailures.put(KEY, first);
        var waves = new InitialRouteWaves(null, routes);
        assertNull(waves.unitRetryConflict(KEY, null, false), "普通缺失结果不能触发补搜");
        assertSame(first, waves.unitRetryConflict(KEY, null, true));
        var latest = conflict(80).atRepairCenter(CONNECTION.from().east(60));
        var failed = new GenResult(KEY, CONNECTION, RoadGenerationService.InitialTaskResult.FAILED, null, latest);
        assertSame(latest, waves.unitRetryConflict(KEY, failed, false));
        assertNull(waves.unitRetryConflict(KEY, completed(road(0)), false));
        routes.protectedGapFallbacks.put(KEY, completed(road(2)));
        assertSame(first, waves.unitRetryConflict(KEY, null, true));
        assertSame(latest, waves.unitRetryConflict(KEY, failed, false));
    }

    @Test
    void terminalLocalFailureKeepsTheFirstMeasuredProfileConflict() {
        var routes = routes();
        var first = conflict(70);
        routes.profileFailures.put(KEY, first);
        var failed = new GenResult(KEY, CONNECTION, RoadGenerationService.InitialTaskResult.FAILED, null, conflict(80));
        new InitialRouteWaves(null, routes).collectLocalResults(new BatchGenerationResult(Map.of(KEY, failed), List.of()), Set.of(KEY));
        assertSame(first, routes.resolved.get(KEY).profileConflict(), "局修结案不能丢掉首轮已测得的纵断面拒绝");
    }

    @Test
    void buildingFailureClosesTheLocalPhaseButAllowsNetworkRepair() {
        var routes = routes();
        new InitialRouteWaves(null, routes).collectLocalResults(new BatchGenerationResult(Map.of(), List.of()), Set.of(KEY));
        assertEquals(List.of(CONNECTION), routes.remaining);
        assertEquals(RoadGenerationService.InitialTaskResult.FAILED, routes.resolved.get(KEY).result());
        assertEquals(0, InitialGenManager.done.get(), "已结案失败不能计入成路数量");
        assertEquals(1, InitialGenManager.failed.get());
        var phase = SamplingTelemetry.snapshot(true).localRepairRoutes();
        assertEquals(1, phase.failed());
        assertEquals(0, phase.pending(), "已明确失败的连接不能在已结束阶段里继续显示待处理");
    }

    @ParameterizedTest
    @CsvSource({"2,3,true", "2,1,false", "2,0,false"})
    void repairRetainsTheChosenRoadAndRemovesTheWorseDraft(int originalGaps, int repairedGaps, boolean keepOriginal) {
        var routes = routes();
        var original = completed(road(originalGaps));
        var repaired = completed(road(repairedGaps));
        routes.protectedGapFallbacks.put(KEY, original);
        new InitialRouteWaves(null, routes).collectLocalResults(
                new BatchGenerationResult(Map.of(KEY, repaired), List.of(repaired.road())), Set.of(KEY));
        var chosen = keepOriginal ? original : repaired;
        assertSame(chosen, routes.resolved.get(KEY));
        assertEquals(List.of(chosen.road()), routes.generatedRoads);
        assertTrue(routes.remaining.isEmpty());
    }

    @Test
    void failedLocalRepairRestoresTheUsableProtectedDraft() {
        var routes = routes();
        var original = completed(road(2));
        routes.protectedGapFallbacks.put(KEY, original);
        new InitialRouteWaves(null, routes).collectLocalResults(new BatchGenerationResult(Map.of(), List.of()), Set.of(KEY));
        assertSame(original, routes.resolved.get(KEY));
        assertEquals(List.of(original.road()), routes.generatedRoads);
        assertTrue(routes.remaining.isEmpty());
        assertEquals(1, SamplingTelemetry.snapshot(true).localRepairRoutes().retained());
    }

    @Test
    void nonBuildingFailureRemainsEligibleForConnectivityRepair() {
        var routes = routes();
        new InitialRouteWaves(null, routes).collectLocalResults(new BatchGenerationResult(Map.of(), List.of()), Set.of());
        assertEquals(List.of(CONNECTION), routes.remaining);
        assertTrue(routes.resolved.isEmpty());
    }

    @ParameterizedTest
    @CsvSource({"false,40,41,true", "true,40,41,false", "true,40,43,true", "false,5,65,true",
            "true,5,65,true", "false,0,32,false", "false,40,40,true", "true,40,40,false", "true,0,100,true"})
    void originalGapPolicyUsesInternalLengthAndRouteSettings(boolean limited, int from, int to,
                                                              boolean handoff) throws Exception {
        var settings = ConfigService.get().snapshot();
        settings.planning().setLocalRepairOnlyOnUnavoidable(limited);
        var stations = road(0).roadSegmentList();
        var gap = new RoadSpan(stations.get(from).middlePos(), stations.get(to).middlePos(), SpanType.PROTECTED_GAP);
        var original = completed(new RoadData(3, 0, List.of(), List.of(), stations, List.of(gap),
                java.util.Collections.nCopies(stations.size(), 64),
                CoordKeys.blockXz(CONNECTION.from()), CoordKeys.blockXz(CONNECTION.to())));
        try (var scope = ConfigService.useRouteSettings(settings)) {
            var routes = routes();
            new InitialRouteWaves(null, routes).collectOriginalResults(
                    new BatchGenerationResult(Map.of(KEY, original), List.of(original.road())));
            assertEquals(handoff ? List.of(CONNECTION) : List.of(), routes.remaining);
            assertEquals(handoff ? Map.of(KEY, original) : Map.of(), routes.protectedGapFallbacks);
            assertEquals(handoff ? List.of() : List.of(original.road()), routes.generatedRoads);
            assertEquals(handoff ? Map.of() : Map.of(KEY, original), routes.resolved);
        } finally {
            // 离线夹具共用空世界键，回收本用例写入的实际缺口提示。
            var consume = net.shiroha233.roadweaver.planning.RoadPlanningService.class.getDeclaredMethod(
                    "consumeProtectedGapHints", net.minecraft.server.level.ServerLevel.class, StructureConnection.class);
            consume.setAccessible(true);
            consume.invoke(null, null, CONNECTION);
        }
    }

    @Test
    void limitedRepairHandsOffMultipleShortInternalGapsOnTheActualBend() throws Exception {
        var settings = ConfigService.get().snapshot();
        settings.planning().setLocalRepairOnlyOnUnavoidable(true);
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int i = 0; i <= 100; i++) {
            var center = new BlockPos(i, 64, Math.min(i, 100 - i));
            stations.add(new RoadSegmentPlacement(center, List.of(center)));
        }
        var gaps = List.of(new RoadSpan(stations.get(0).middlePos(), stations.get(2).middlePos(), SpanType.PROTECTED_GAP),
                new RoadSpan(stations.get(49).middlePos(), stations.get(51).middlePos(), SpanType.PROTECTED_GAP),
                new RoadSpan(stations.get(64).middlePos(), stations.get(65).middlePos(), SpanType.PROTECTED_GAP));
        var original = completed(new RoadData(3, 0, List.of(), List.of(), stations, gaps,
                java.util.Collections.nCopies(stations.size(), 64),
                CoordKeys.blockXz(CONNECTION.from()), CoordKeys.blockXz(CONNECTION.to())));
        try (var scope = ConfigService.useRouteSettings(settings)) {
            var routes = routes();
            new InitialRouteWaves(null, routes).collectOriginalResults(
                    new BatchGenerationResult(Map.of(KEY, original), List.of(original.road())));
            var consume = net.shiroha233.roadweaver.planning.RoadPlanningService.class.getDeclaredMethod(
                    "consumeProtectedGapHints", net.minecraft.server.level.ServerLevel.class, StructureConnection.class);
            consume.setAccessible(true);
            assertEquals(List.of(stations.get(50).middlePos(), stations.get(64).middlePos()),
                    consume.invoke(null, null, CONNECTION));
            assertEquals(List.of(CONNECTION), routes.remaining);
        }
    }

    @Test
    void finalBatchKeepsAChosenAttachmentAndFreezesTheCollectedRoads() {
        var routes = routes();
        var branch = new StructureConnection(CONNECTION.from(), CONNECTION.to().south(20));
        var attached = new GenResult(KEY, branch, RoadGenerationService.InitialTaskResult.COMPLETED, road(0));
        routes.resolved.put(KEY, attached);
        routes.generatedRoads.add(attached.road());
        routes.profileFailures.put(KEY, conflict(70));
        var published = routes.finish();
        assertSame(attached, published.results().get(KEY), "未解决原边的结案不能覆盖已选择的借道结果");
        routes.resolved.clear();
        routes.generatedRoads.clear();
        assertEquals(Map.of(KEY, attached), published.results());
        assertEquals(List.of(attached.road()), published.roads());
    }

    @Test
    void exhaustedOriginalCarriesItsMeasuredReasonIntoTheFinalBatch() {
        var routes = routes();
        var reason = conflict(70);
        routes.profileFailures.put(KEY, reason);
        var published = routes.finish();
        assertSame(reason, published.results().get(KEY).profileConflict());
        assertEquals(RoadGenerationService.InitialTaskResult.FAILED, published.results().get(KEY).result());
        assertEquals(0, InitialGenManager.done.get());
        assertEquals(1, InitialGenManager.failed.get());
    }

    @Test
    void originalSuccessAndMissingResultHaveDifferentHandoffs() {
        var other = new StructureConnection(BlockPos.ZERO.north(200), BlockPos.ZERO.north(300));
        var routes = new InitialRouteBatch(null, List.of(CONNECTION, other), List.of());
        var success = completed(road(0));
        new InitialRouteWaves(null, routes).collectOriginalResults(
                new BatchGenerationResult(Map.of(KEY, success), List.of(success.road())));
        assertEquals(Map.of(KEY, success), routes.resolved);
        assertEquals(List.of(other), routes.remaining);
        assertEquals(List.of(success.road()), routes.generatedRoads);
    }

    private static InitialRouteBatch routes() {
        return new InitialRouteBatch(null, List.of(CONNECTION), List.of());
    }

    @ParameterizedTest
    @CsvSource({"-1,2", "0,0", "3,2", "1,1"})
    void attachmentKeepsBestDirectDraftUntilDonorIsVerified(int repairedGaps, int expectedGaps) {
        var routes = routes();
        var branch = new StructureConnection(CONNECTION.from(), CONNECTION.to().west(20));
        var accepted = new GenResult(KEY, branch, RoadGenerationService.InitialTaskResult.COMPLETED, road(0, branch));
        routes.resolved.put(KEY, accepted);
        routes.generatedRoads.add(accepted.road());
        routes.protectedGapFallbacks.put(KEY, completed(road(2)));
        var batch = new BatchGenerationResult(Map.of(), List.of());
        if (repairedGaps >= 0) {
            var repaired = completed(road(repairedGaps));
            batch = new BatchGenerationResult(Map.of(KEY, repaired), List.of(repaired.road()));
        }
        new InitialRouteWaves(null, routes).collectLocalResults(batch, Set.of(KEY));
        assertSame(accepted, routes.resolved.get(KEY));
        assertTrue(routes.remaining.isEmpty());
        var roads = routes.finish().roads();
        assertEquals(2, roads.size());
        assertSame(accepted.road(), roads.getFirst());
        assertEquals(expectedGaps, InitialRoutePersistOps.protectedGapRuns(roads.getLast()));
        var candidate = new InitialNetworkAttachment.Candidate(CONNECTION, branch,
                PlannedPathKey.of(branch.to(), CONNECTION.to()), 0L, branch.to().atY(64), 0, 0, null);
        assertEquals(Set.of(InitialNetworkAttachment.flatKey(branch)),
                InitialNetworkAttachment.discardAlternatives(roads, List.of(candidate), ignored -> null));
    }

    private static GenResult completed(RoadData road) {
        return new GenResult(KEY, CONNECTION, RoadGenerationService.InitialTaskResult.COMPLETED, road);
    }

    private static ProfileConflict conflict(int requiredY) {
        return new ProfileConflict(ProfileConflict.Reason.SLOPE_WINDOW, 10, 12, requiredY, 64);
    }

    private static RoadData road(int gaps) {
        return road(gaps, CONNECTION);
    }

    private static RoadData road(int gaps, StructureConnection edge) {
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int x = 0; x <= edge.to().getX(); x++) {
            var center = new BlockPos(x, 64, 0);
            stations.add(new RoadSegmentPlacement(center, List.of(center)));
        }
        var spans = new ArrayList<RoadSpan>();
        for (int index = 0; index < gaps; index++) {
            int x = 30 + index * 10;
            spans.add(new RoadSpan(new BlockPos(x, 64, 0), new BlockPos(x + 2, 64, 0), SpanType.PROTECTED_GAP));
        }
        return new RoadData(3, 0, List.of(), List.of(), stations, spans,
                java.util.Collections.nCopies(stations.size(), 64),
                CoordKeys.blockXz(edge.from()), CoordKeys.blockXz(edge.to()));
    }
}
