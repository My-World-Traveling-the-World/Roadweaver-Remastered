/* 文件职责：用含失败、保护缺口和成功补边的同一端点图验证终态口径。 */
package net.shiroha233.roadweaver.generation;

import net.shiroha233.roadweaver.util.RouteFailureScope;

import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class InitialNetworkConnectivityTest {
    @Test
    void completedTopologyDoesNotCrossGapOrFailedEdges() {
        BlockPos spawn = new BlockPos(-32, 80, -208);
        BlockPos a = spawn.east(16), b = a.east(16), c = b.east(16), d = c.east(16);
        var initial = List.of(new StructureConnection(spawn.atY(0), a, ConnectionStatus.COMPLETED),
                new StructureConnection(a, b, ConnectionStatus.PROTECTED_GAP),
                new StructureConnection(b, c, ConnectionStatus.COMPLETED),
                new StructureConnection(c, d, ConnectionStatus.FAILED),
                new StructureConnection(d, d.east(16), ConnectionStatus.FILTERED));
        // 同一出生点 Y=0 或实际 Y 都要算同一端点；只允许无缺口的边连接分量。
        assertEquals(new InitialNetworkConnectivity.Summary(5, 3, 2, 2),
                InitialNetworkConnectivity.summarize(initial, spawn));
        var topology = InitialNetworkConnectivity.from(initial);
        assertFalse(topology.connected(spawn, c));
        topology.join(new StructureConnection(a, c, ConnectionStatus.COMPLETED));
        assertTrue(topology.connected(spawn, b));
        assertFalse(topology.connected(spawn, d));
        assertEquals(0, InitialNetworkConnectivity.summarize(initial, d.east(16)).spawnComponent());
    }

    @Test
    void finalPublishedFootprintDecidesStatusAfterMergeAndValidation() {
        var full = PlannedPathKey.of(BlockPos.ZERO, new BlockPos(10, 0, 0));
        var clipped = PlannedPathKey.of(BlockPos.ZERO, new BlockPos(20, 0, 0));
        var rejected = PlannedPathKey.of(BlockPos.ZERO, new BlockPos(30, 0, 0));
        var persisted = new InitialGenManager.PersistedBatch(Set.of(full, clipped), Set.of(clipped), Set.of());
        // 同样从生成回报成功，最终被剪和被拒绝应分别显示缺口和失败。
        assertEquals(ConnectionStatus.PROTECTED_GAP, InitialPlanLifecycleOps.terminalStatus(true, clipped, persisted));
        assertEquals(ConnectionStatus.FAILED, InitialPlanLifecycleOps.terminalStatus(true, rejected, persisted));
        assertEquals(ConnectionStatus.COMPLETED, InitialPlanLifecycleOps.terminalStatus(true, full, persisted));
        assertEquals(ConnectionStatus.FAILED, InitialPlanLifecycleOps.terminalStatus(false, full, persisted));
    }

    @Test void interruptedOrUnknownFailureCannotBlacklistACandidate() {
        var edge = new StructureConnection(BlockPos.ZERO, BlockPos.ZERO.east());
        var key = PlannedPathKey.of(edge);
        var failed = RoadGenerationService.InitialTaskResult.FAILED;
        // 取消和工作线程异常都没有拒绝见证；不能因此封禁该端点。
        assertFalse(InitialConnectivityRepair.provenRejection(edge, new InitialGenManager.GenResult(key, edge, failed, null)));
        var witness = new net.shiroha233.roadweaver.core.model.ProfileConflict(
                net.shiroha233.roadweaver.core.model.ProfileConflict.Reason.COVER, 4, 3, 70, 62);
        assertTrue(InitialConnectivityRepair.provenRejection(edge, new InitialGenManager.GenResult(key, edge, failed, null, witness)));
        for (var reason : RouteFailureScope.Reason.values()) {
            if (reason == RouteFailureScope.Reason.NO_FEASIBLE) continue;
            assertFalse(InitialConnectivityRepair.provenRejection(edge,
                    new InitialGenManager.GenResult(key, edge, failed, null, witness, reason)),
                    "旧剖面见证不能把 " + reason + " 变成永久拒绝候补的证据");
        }
    }

    @Test void finalSettlementKeepsTheLatestStopReasonBesideTheOriginalProfileWitness() {
        var edge = new StructureConnection(BlockPos.ZERO, BlockPos.ZERO.east(32));
        var key = PlannedPathKey.of(edge);
        var routes = new InitialRouteBatch(null, List.of(edge));
        var conflict = new net.shiroha233.roadweaver.core.model.ProfileConflict(
                net.shiroha233.roadweaver.core.model.ProfileConflict.Reason.SLOPE_WINDOW, 2, 8, 70, 65);
        routes.rememberProfileConflict(new InitialGenManager.GenResult(key, edge,
                RoadGenerationService.InitialTaskResult.FAILED, null, conflict));
        routes.rememberProfileConflict(new InitialGenManager.GenResult(key, edge,
                RoadGenerationService.InitialTaskResult.FAILED, null, null,
                RouteFailureScope.Reason.MISSING_INPUT));
        var finalResult = routes.finish().results().get(key);
        assertEquals(conflict, finalResult.profileConflict());
        assertEquals(RouteFailureScope.Reason.MISSING_INPUT, finalResult.failureReason());
        assertFalse(InitialConnectivityRepair.provenRejection(edge, finalResult));
    }

    @Test
    void replacementConnectivityUsesTheGeneratedDeckHeightInEitherStationOrder() {
        var edge = new StructureConnection(new BlockPos(0, 68, 0), new BlockPos(30, 68, 0));
        var centers = IntStream.rangeClosed(2, 28).mapToObj(edge.from()::east).toList();
        for (var order : List.of(centers, centers.reversed())) {
            var segments = order.stream().map(pos -> new RoadSegmentPlacement(pos, List.of(pos))).toList();
            var road = new RoadData(1, 0, List.of(), List.of(), segments, List.of(),
                    Collections.nCopies(segments.size(), 90), 0, 30);
            var completed = PublishedPavement.atRoadHeight(edge, road);
            assertEquals(edge.from().atY(90), completed.from());
            assertEquals(edge.to().atY(90), completed.to());
            var topology = InitialNetworkConnectivity.from(List.of());
            topology.join(completed);
            assertFalse(topology.connectedAtLayer(edge.from(), edge.to()),
                    "规划端点的旧高度不能代替刚生成的高层路面，提前停止地面候补");
            assertTrue(topology.connectedAtLayer(completed.from(), completed.to()));
        }
    }

    @Test
    void successfulReplacementStopsOtherCandidatesButAnUpperRoadDoesNot() {
        var anchor = new BlockPos(0, 68, 0);
        var loose = new BlockPos(100, 68, 0);
        var firstTarget = new BlockPos(20, 68, -30);
        var secondTarget = new BlockPos(20, 68, 30);
        var failed = new StructureConnection(anchor, loose, ConnectionStatus.FAILED);
        var first = new StructureConnection(loose, firstTarget);
        var second = new StructureConnection(loose, secondTarget);
        var topology = InitialNetworkConnectivity.from(List.of(failed,
                new StructureConnection(anchor, firstTarget, ConnectionStatus.COMPLETED),
                new StructureConnection(anchor, secondTarget, ConnectionStatus.COMPLETED)));
        assertTrue(InitialConnectivityRepair.needsCandidate(failed, second, topology));
        topology.join(new StructureConnection(first.from().atY(90), first.to().atY(90)));
        assertTrue(InitialConnectivityRepair.needsCandidate(failed, second, topology), "高架不能取消地面候补");
        topology.join(first);
        assertFalse(InitialConnectivityRepair.needsCandidate(failed, second, topology), "原连接已接通后停止额外预热和施工");
    }

    @Test
    void exhaustedDisconnectedEdgeNeedsSupplementWithoutProfileConflict() {
        var connected = new StructureConnection(BlockPos.ZERO, BlockPos.ZERO.east(16), ConnectionStatus.COMPLETED);
        var failed = new StructureConnection(BlockPos.ZERO.east(32), BlockPos.ZERO.east(48), ConnectionStatus.FAILED);
        var topology = InitialNetworkConnectivity.from(List.of(connected, failed));

        assertTrue(InitialConnectivityRepair.needsSupplement(failed, topology));
        topology.join(new StructureConnection(failed.from(), failed.to()));
        assertFalse(InitialConnectivityRepair.needsSupplement(failed, topology));
    }

    @Test
    void 已保留的内部缺口在局修队列清空后仍需查补边() {
        var edge = new StructureConnection(BlockPos.ZERO, BlockPos.ZERO.east(200));
        var routes = new InitialRouteBatch(null, List.of(edge));
        var original = gapResult(edge, 5, 110);
        routes.resolved.put(original.originalKey(), original);
        routes.generatedRoads.add(original.road());
        routes.remaining = List.of();

        assertEquals(List.of(edge), InitialConnectivityRepair.supplementTargets(null, routes));
        var detour = edge.from().north(40);
        var topology = InitialNetworkConnectivity.from(List.of(
                new StructureConnection(edge.from(), edge.to(), ConnectionStatus.PROTECTED_GAP),
                new StructureConnection(edge.from(), detour, ConnectionStatus.COMPLETED)));
        assertTrue(InitialConnectivityRepair.needsSupplement(edge, topology));
        topology.join(new StructureConnection(detour, edge.to()));
        assertFalse(InitialConnectivityRepair.needsSupplement(edge, topology));
        assertSame(original, routes.resolved.get(original.originalKey()));
        assertEquals(List.of(original.road()), routes.generatedRoads);
        assertTrue(routes.remaining.isEmpty());
    }

    @Test
    void 先补失败原边再查缺口并跳过端点接入和成功借道() {
        var gap = new StructureConnection(BlockPos.ZERO, BlockPos.ZERO.east(200));
        var endpoint = new StructureConnection(gap.to(), gap.to().east(200));
        var attached = new StructureConnection(endpoint.to(), endpoint.to().east(200));
        var failed = new StructureConnection(attached.to(), attached.to().east(200));
        var routes = new InitialRouteBatch(null, List.of(gap, endpoint, attached, failed));
        routes.remaining = List.of(failed);
        routes.resolved.put(PlannedPathKey.of(gap), gapResult(gap, 65, 75));
        routes.resolved.put(PlannedPathKey.of(endpoint), gapResult(endpoint, 0, 10));
        var branch = new StructureConnection(attached.from(), attached.to().west(20));
        var key = PlannedPathKey.of(attached);
        routes.protectedGapFallbacks.put(key, gapResult(attached, 65, 75));
        routes.resolved.put(key, new InitialGenManager.GenResult(key, branch,
                RoadGenerationService.InitialTaskResult.COMPLETED, road(branch, List.of())));

        assertEquals(List.of(failed, gap), InitialConnectivityRepair.supplementTargets(null, routes));
    }

    private static InitialGenManager.GenResult gapResult(StructureConnection edge, int from, int to) {
        var gap = new RoadSpan(edge.from().east(from), edge.from().east(to), SpanType.PROTECTED_GAP);
        return new InitialGenManager.GenResult(PlannedPathKey.of(edge), edge,
                RoadGenerationService.InitialTaskResult.COMPLETED, road(edge, List.of(gap)));
    }

    private static RoadData road(StructureConnection edge, List<RoadSpan> spans) {
        var stations = IntStream.rangeClosed(edge.from().getX(), edge.to().getX()).mapToObj(x -> {
            var center = new BlockPos(x, 0, 0);
            return new RoadSegmentPlacement(center, List.of(center));
        }).toList();
        return new RoadData(1, 0, List.of(), List.of(), stations, spans, Collections.nCopies(stations.size(), 0),
                PlanningUtils.pos2dKey(edge.from()), PlanningUtils.pos2dKey(edge.to()));
    }

    @Test
    void repairWillOnlySubmitTheCandidateItActuallyGeneratedWithoutAGap() {
        var edge = new StructureConnection(new BlockPos(-4, 0, 0), new BlockPos(5, 0, 0));
        var key = PlannedPathKey.of(edge);
        var result = RoadGenerationService.InitialTaskResult.COMPLETED;
        long from = PlanningUtils.pos2dKey(edge.from()), to = PlanningUtils.pos2dKey(edge.to());
        var stations = IntStream.rangeClosed(-4, 5).mapToObj(x -> {
            var p = new BlockPos(x, 64, 0);
            return new RoadSegmentPlacement(p, List.of(p.north(2), p.north(), p, p.south(), p.south(2)));
        }).toList();
        var target = Collections.nCopies(stations.size(), 64);
        var full = new RoadData(5, 1, List.of(), List.of(), stations, List.of(), target, from, to);
        var gap = new RoadData(5, 1, List.of(), List.of(), stations,
                List.of(new RoadSpan(stations.get(4).middlePos(), stations.get(5).middlePos(), SpanType.PROTECTED_GAP)),
                target, from, to);
        // 两份几何都合法，区别只在于保护缺口是否切断了这条候补。
        assertTrue(RoadDataValidator.validateFinalRoad(full).valid());
        assertTrue(RoadDataValidator.validateFinalRoad(gap).valid());
        assertTrue(InitialConnectivityRepair.usable(edge, new InitialGenManager.GenResult(key, edge, result, full)));
        assertFalse(InitialConnectivityRepair.usable(edge, new InitialGenManager.GenResult(key, edge, result, gap)));
        assertFalse(InitialConnectivityRepair.usable(new StructureConnection(edge.from(), edge.to().east()),
                new InitialGenManager.GenResult(key, edge, result, full)));

        var raised = new StructureConnection(edge.to().atY(64), edge.from().atY(64));
        var upper = new StructureConnection(raised.from().above(16), raised.to().above(16));
        var raisedKey = PlannedPathKey.of(raised);
        var built = new InitialGenManager.GenResult(raisedKey, raised, result, full);
        var blocked = new InitialGenManager.GenResult(raisedKey, raised, result, gap);
        assertTrue(InitialConnectivityRepair.usable(raised, built));
        assertTrue(InitialConnectivityRepair.provenRejection(raised, blocked));
        assertFalse(InitialConnectivityRepair.usable(upper, built));
        assertFalse(InitialConnectivityRepair.provenRejection(upper, blocked));
    }
}
