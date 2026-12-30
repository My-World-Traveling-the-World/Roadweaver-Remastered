package net.shiroha233.roadweaver.pathlogic.pathcalc;

import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class GeometryProtectionProductTest {
    private String previousProfileMode;

    @org.junit.jupiter.api.BeforeEach
    void selectDpForDpRegression() {
        previousProfileMode = System.getProperty("roadweaver.profileSolver");
        System.setProperty("roadweaver.profileSolver", "dp");
    }

    @org.junit.jupiter.api.AfterEach
    void restoreProfileMode() {
        if (previousProfileMode == null) System.clearProperty("roadweaver.profileSolver");
        else System.setProperty("roadweaver.profileSolver", previousProfileMode);
    }

    @Test
    void footprintRepairAlsoRunsAfterTheLastFluidStructureAndTunnelRoleChanges() throws java.io.IOException {
        String road = java.nio.file.Files.readString(java.nio.file.Path.of(
                "src/main/java/net/shiroha233/roadweaver/pathlogic/core/Road.java"));
        int roles = road.indexOf("rd = RoadPlanConsistencyService.finalizeTunnelRoles");
        int repair = road.indexOf("rd = repairPostprocessedFootprint(rd, cache, terrain, streams);");
        int publication = road.indexOf("junction.publish(level, rd", roles);
        assertTrue(repair >= 0 && roles > repair && publication > roles,
                "流体与结构收尾后先修完整占地，再定稿洞口角色，角色候选也须通过完整占地检查");
        String finalGates = road.substring(repair, publication);
        assertTrue(finalGates.contains("RoadDataValidator.findFootprintClash(candidate, List.of(), i -> false) == null"));
        int rerun = finalGates.indexOf("rd = RoadWaterFinalizer.finish(");
        assertTrue(rerun > finalGates.indexOf("if (rd != beforeFinalFootprint)") && rerun > 0
                && finalGates.indexOf("finish.reject(\"postprocessed_footprint_rejected\")", rerun) > rerun
                && finalGates.indexOf("RoadDataValidator.validateForPublication(rd)") > rerun,
                "末次旁路改线后须重做水域修复，失败停止发布，成功再验新候选");
        assertTrue(finalGates.contains("FinalRoadStructureValidator.validate(level, connection, rd, cache, streams).safe()"));
        assertTrue(finalGates.contains("RoadDataValidator.validateForPublication(rd).valid()"));
        assertTrue(finalGates.contains("RoadProfileRecovery.requireFinalFootprint(rd, ProfileFailureFiles.footprintSink(this, rd))"));
    }

    @Test
    void directCoarsePlanningKeepsTheExactOwnerKeyForVillageAndJunctionSnapshots() {
        for (var points : List.of(List.of(new BlockPos(1280, 0, 1808), new BlockPos(1840, 0, 464)),
                List.of(new BlockPos(1056, 68, -1200), new BlockPos(2016, 235, -816)))) {
            var result = PathMetricsOps.directRouteConnections(points.getFirst(), points.getLast());
            assertEquals(points.getFirst(), result.planningConnection().from());
            assertEquals(points.getLast(), result.planningConnection().to());
            assertEquals(result.ownerConnection(), result.planningConnection(),
                    "粗搜索读取的村界和路口必须属于真实连接");
        }
    }

    @Test
    void oldShardWithoutStoredHeightsStillRebuildsItsProfile() {
        var centers = List.of(new BlockPos(0, 64, 0), new BlockPos(1, 64, 0));
        var road = new RoadData(1, 0, List.of(), List.of(),
                centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList(),
                List.of(), List.of(), 1, 2);
        var rebuilt = RoadPathCalculator.rebuildRoadDataFromProfileInternal(road, centers, -1);
        assertNotNull(rebuilt);
        assertEquals(List.of(64, 64), rebuilt.targetY());
    }

    @Test
    void rebuildingKeepsWholeBlockGradeAndOpenSideOnDensifiedOriginalLeg() {
        var centers = List.of(new BlockPos(0, 64, 0), new BlockPos(4, 66, 0), new BlockPos(8, 68, 0));
        var segments = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p), true, -1)).toList();
        var road = new RoadData(3, 0, List.of(), List.of(), segments,
                List.of(new RoadSpan(centers.getFirst(), centers.getLast(), SpanType.TUNNEL)),
                List.of(64, 66, 68), 1, 2);
        var rebuilt = RoadPathCalculator.rebuildRoadDataFromProfileInternal(road, centers, -1);
        assertNotNull(rebuilt);
        assertEquals(5, rebuilt.roadSegmentList().size());
        assertTrue(rebuilt.roadSegmentList().stream().allMatch(RoadSegmentPlacement::steepGrade));
        assertTrue(rebuilt.roadSegmentList().stream().allMatch(s -> s.openTunnelSide() == -1));
        assertEquals(road.spans(), rebuilt.spans());
    }

    @Test
    void insertedDetourBreaksOldSpanEvenWhenAllOriginalStationsRemain() {
        var centers = java.util.stream.IntStream.rangeClosed(0, 20).mapToObj(START::east).toList();
        var original = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p), true, -1)).toList();
        var detour = new java.util.ArrayList<>(centers);
        detour.addAll(11, List.of(START.offset(10, 0, 1), START.offset(10, 0, 2), START.offset(11, 0, 3),
                START.offset(12, 0, 2), START.offset(11, 0, 1)));
        for (var type : List.of(SpanType.PROTECTED_GAP, SpanType.NETWORK_REUSE)) {
            var span = new RoadSpan(centers.get(12), centers.get(8), type);
            var road = new RoadData(3, 0, List.of(), List.of(), original, List.of(span),
                    java.util.Collections.nCopies(centers.size(), 64), 1, 2);
            var rebuilt = RoadPathCalculator.rebuildRoadDataFromProfileInternal(road, detour, -1);
            assertEquals(List.of(new RoadSpan(centers.get(12), centers.get(11), type),
                    new RoadSpan(centers.get(10), centers.get(8), type)), rebuilt.spans());
            var masks = ConstructionSpanMasks.of(rebuilt, 0);
            for (int i = 11; i <= 15; i++) {
                assertFalse(masks.protectedGapAt(i) || masks.networkReuseAt(i));
                assertFalse(rebuilt.roadSegmentList().get(i).steepGrade());
                assertEquals(0, rebuilt.roadSegmentList().get(i).openTunnelSide());
            }
            assertTrue(RoadDataValidator.validateForPublication(rebuilt).valid());
        }
    }

    @Test
    void rebuildingPreservesSurvivingRolesWithoutExtendingThemAcrossTheDetour() {
        var segments = footprint(false);
        var detour = footprint(true).stream().map(RoadSegmentPlacement::middlePos).toList();
        for (var type : List.of(SpanType.PROTECTED_GAP, SpanType.JUNCTION_ANCHOR, SpanType.NETWORK_REUSE,
                SpanType.TUNNEL_JUNCTION, SpanType.TUNNEL, SpanType.BRIDGE, SpanType.CULVERT)) {
            var span = new RoadSpan(segments.get(7).middlePos(), segments.get(1).middlePos(), type);
            var road = new RoadData(1, 0, List.of(), List.of(), segments, List.of(span),
                    java.util.Collections.nCopies(segments.size(), 64), 1, 2);
            var rebuilt = RoadPathCalculator.rebuildRoadDataFromProfileInternal(road, detour, -1);
            assertNotNull(rebuilt);
            assertEquals(List.of(new RoadSpan(detour.get(7), detour.get(6), type),
                    new RoadSpan(detour.get(2), detour.get(1), type)), rebuilt.spans());
        }
        var gap = new RoadSpan(segments.get(2).middlePos(), segments.get(5).middlePos(), SpanType.PROTECTED_GAP);
        var source = new RoadData(1, 0, List.of(), List.of(), segments, List.of(gap), List.of(), 1, 2);
        var rebuilt = RoadPathCalculator.rebuildRoadDataFromProfileInternal(source, detour, -1);
        assertNotNull(rebuilt);
        assertEquals(List.of(new RoadSpan(detour.get(2), detour.get(2), SpanType.PROTECTED_GAP)), rebuilt.spans());
    }

    @Test
    void rebuildingKeepsUpperLayerSpanAndDoesNotGiveItsFlagsToLowerLayer() {
        var centers = List.of(new BlockPos(0, 64, 0), new BlockPos(1, 64, 0), new BlockPos(2, 64, 0),
                new BlockPos(2, 80, 2), new BlockPos(2, 80, 0), new BlockPos(1, 80, 0), new BlockPos(0, 80, 0));
        var segments = new java.util.ArrayList<RoadSegmentPlacement>();
        for (int i = 0; i < centers.size(); i++) {
            var p = centers.get(i);
            segments.add(new RoadSegmentPlacement(p, List.of(p), i >= 3, i >= 3 ? 1 : 0));
        }
        var road = new RoadData(3, 0, List.of(), List.of(), segments,
                List.of(new RoadSpan(centers.get(4), centers.getLast(), SpanType.TUNNEL)),
                centers.stream().map(BlockPos::getY).toList(), 1, 2);
        var rebuilt = RoadPathCalculator.rebuildRoadDataFromProfileInternal(road,
                centers.stream().map(p -> p.above()).toList(), -1);
        assertNotNull(rebuilt);
        assertFalse(rebuilt.roadSegmentList().getFirst().steepGrade());
        assertEquals(0, rebuilt.roadSegmentList().getFirst().openTunnelSide());
        assertTrue(rebuilt.roadSegmentList().getLast().steepGrade());
        assertEquals(81, rebuilt.spans().getFirst().start().getY());
        assertEquals(81, rebuilt.spans().getFirst().end().getY());
    }

    @org.junit.jupiter.api.Test
    void verticalRepairKeepsEveryExistingFootprintColumn() {
        // 保留不对称横截面，重新栅格化会把它铺回原本已经裁掉的一侧。
        var first = new BlockPos(0, 64, 0);
        var second = new BlockPos(1, 64, 0);
        var road = java.util.List.of(new RoadSegmentPlacement(first, java.util.List.of(first, first.north())),
                new RoadSegmentPlacement(second, java.util.List.of(second)));
        var adjusted = PathFinalizeOps.applyVerticalRepair(road, java.util.List.of(first.above(2), second));
        org.junit.jupiter.api.Assertions.assertEquals(
                java.util.List.of(first.above(2), first.north().above(2)), adjusted.getFirst().positions());
        org.junit.jupiter.api.Assertions.assertSame(road.getLast(), adjusted.getLast());
        org.junit.jupiter.api.Assertions.assertNull(
                PathFinalizeOps.applyVerticalRepair(road, java.util.List.of(first.west(), second)));
    }

    @Test
    void cancelledStructureRepairPropagatesTheOriginalCancellation() {
        var original = List.of(START, END);
        var stopped = new CancellationException("退出世界");
        var replay = new StructureDetourReplay(List.of(original), candidate -> {
            throw new CompletionException(stopped);
        });
        assertSame(stopped, assertThrows(CancellationException.class,
                () -> PathFinalizeOps.repairStructureIntersections(original, CONNECTION, replay)));
        assertEquals(1, replay.attempts);
    }

    @Test
    void exactStructureRepairAcceptsALongerClearDetour() {
        var original = List.of(START, END);
        var safe = List.of(START, START.north(6), END.north(6), END);
        var replay = new StructureDetourReplay(List.of(safe), candidate -> candidate.equals(original));

        assertSame(safe, PathFinalizeOps.repairStructureIntersections(original, CONNECTION, replay));
        assertEquals(1, replay.attempts);
        assertSame(safe, replay.refreshed);
    }

    @Test
    void exactStructureRepairAcceptsDensificationOfTheSameClearGeometry() {
        var original = List.of(START, END);
        var dense = java.util.stream.IntStream.rangeClosed(0, 8).mapToObj(START::east).toList();
        var replay = new StructureDetourReplay(List.of(dense), candidate -> candidate.size() == 2);

        assertSame(dense, PathFinalizeOps.repairStructureIntersections(original, CONNECTION, replay));
        assertEquals(1, replay.attempts);
    }

    @Test
    void aLongerButStillBlockedCandidateContinuesToTheNextRadius() {
        var original = List.of(START, END);
        var partial = List.of(START, START.north(2), END.north(2), END);
        var safe = List.of(START, START.north(6), END.north(6), END);
        var replay = new StructureDetourReplay(List.of(partial, safe), candidate -> !candidate.equals(safe));

        assertSame(safe, PathFinalizeOps.repairStructureIntersections(original, CONNECTION, replay));
        assertEquals(2, replay.attempts);
        assertEquals(partial, replay.inputs.get(1), "升级半径时须保留上一轮已接受的局部修复");
    }

    @Test
    void exhaustedStructureSearchKeepsAcceptedSlicesAndStopsIncreasingTheRadius() {
        var partial = List.of(START, START.north(2), END.north(2), END);
        var replay = new StructureDetourReplay(List.of(partial), candidate -> true);
        replay.reason = "budget_exhausted";
        assertEquals(partial, PathFinalizeOps.repairStructureIntersections(List.of(START, END), CONNECTION, replay));
        assertEquals(1, replay.attempts);
        assertSame(partial, replay.refreshed);
    }

    /** 回放生产半径升级流程，碰撞判据始终读取刚刷新的同一候选。 */
    private static final class StructureDetourReplay implements PathFinalizeOps.StructureDetourAccess {
        private final List<List<BlockPos>> candidates;
        private final java.util.function.Predicate<List<BlockPos>> blocked;
        private final List<List<BlockPos>> inputs = new java.util.ArrayList<>();
        private List<BlockPos> refreshed;
        private int attempts;
        private String reason;

        StructureDetourReplay(List<List<BlockPos>> candidates,
                java.util.function.Predicate<List<BlockPos>> blocked) {
            this.candidates = candidates;
            this.blocked = blocked;
        }

        @Override
        public void refresh(List<BlockPos> candidate) { refreshed = candidate; }

        @Override
        public net.shiroha233.roadweaver.planning.terrain.StructureRepair.ExactStructureRepairOutcome repair(
                List<BlockPos> candidate, int radius) {
            assertSame(refreshed, candidate);
            inputs.add(candidate);
            return new net.shiroha233.roadweaver.planning.terrain.StructureRepair.ExactStructureRepairOutcome(
                    candidates.get(attempts++), null, -1, reason);
        }

        @Override
        public boolean intersects(List<BlockPos> candidate) {
            assertSame(refreshed, candidate);
            return blocked.test(candidate);
        }

        @Override
        public boolean shouldDefer() { return false; }
    }

    private static final BlockPos START = new BlockPos(0, 64, 0);
    private static final BlockPos END = new BlockPos(8, 64, 0);
    private static final BlockPos PROTECTED = new BlockPos(4, 64, 1);
    private static final StructureConnection CONNECTION = new StructureConnection(START, END);

    @Test
    void 曲线侵入保护列时选择不侵入的可铺几何() {
        // 两个产物都有实际铺装列；曲线的中段跨进保护列，而未松弛版本绕过它。
        var curve = footprint(true);
        var safe = footprint(false);
        assertTrue(touches(curve));
        assertFalse(touches(safe));
        assertEquals(9, safe.size());
        var attempts = new AtomicInteger();
        var gapScans = new AtomicInteger();
        var protection = new PathMetricsOps.GeometryProtection(GeometryProtectionProductTest::touches,
                segments -> {
                    gapScans.incrementAndGet();
                    return touches(segments) ? 1 : 0;
                }, () -> true);
        var chosen = PathMetricsOps.chooseGeometry(curve, () -> {
            attempts.incrementAndGet();
            return safe;
        }, CONNECTION, protection);

        assertSame(safe, chosen);
        assertEquals(1, attempts.get(), "旁路保护检查会直接返回侵入版");
        assertEquals(2, gapScans.get(), "曲线与未平滑候选各扫描一次");
        assertFalse(touches(chosen));
    }

    @Test
    void densifyingTheSafeRouteDoesNotKeepTheProtectedGap() {
        var sparse = PathPostProcessor.rasterizeStations(java.util.stream.IntStream.rangeClosed(0, 4)
                .mapToObj(i -> new BlockPos(i * 2, 64, i == 2 ? 1 : 0)).toList(), 1);
        var safe = footprint(false);
        assertTrue(touches(sparse));
        assertFalse(touches(safe));
        assertTrue(safe.size() > sparse.size() * 1.15D);
        var sparseSafe = PathPostProcessor.rasterizeStations(java.util.stream.IntStream.rangeClosed(0, 4)
                .mapToObj(i -> START.east(i * 2)).toList(), 1);
        assertEquals(GeometryDriftObserver.measure(GeometryDriftObserver.centersOf(sparseSafe)).length(),
                GeometryDriftObserver.measure(GeometryDriftObserver.centersOf(safe)).length(),
                "同一条安全路线密化前后里程相同");
        var protection = new PathMetricsOps.GeometryProtection(GeometryProtectionProductTest::touches,
                segments -> touches(segments) ? 1 : 0, () -> true);

        for (var candidate : List.of(sparseSafe, safe)) {
            assertSame(candidate, PathMetricsOps.chooseGeometry(sparse, () -> candidate, CONNECTION, protection),
                    "同长路线密化前后都须消除实际保护缺口");
        }
    }

    @Test
    void aLongerClearDetourCanReplaceTheProtectedGap() {
        var centers = new java.util.ArrayList<BlockPos>();
        for (int z = 0; z >= -6; z--) centers.add(START.offset(0, 0, z));
        for (int x = 1; x <= 8; x++) centers.add(START.offset(x, 0, -6));
        for (int z = -5; z <= 0; z++) centers.add(END.offset(0, 0, z));
        var safe = PathPostProcessor.rasterizeStations(centers, 1);
        var curve = footprint(true);
        var protection = new PathMetricsOps.GeometryProtection(GeometryProtectionProductTest::touches,
                segments -> touches(segments) ? 1 : 0, () -> true);

        var chosen = PathMetricsOps.chooseGeometry(curve, () -> safe, CONNECTION, protection);
        assertSame(safe, chosen, "可行绕行即使更长，也应交给后续正式纵坡和施工验收");
        assertEquals(START, chosen.getFirst().middlePos());
        assertEquals(END, chosen.getLast().middlePos());
        assertFalse(touches(chosen));
        var road = new RoadData(1, 0, List.of(), List.of(), chosen, List.of(),
                chosen.stream().map(segment -> segment.middlePos().getY()).toList(), 1, 2);
        assertTrue(RoadDataValidator.validateForPublication(road).valid());
    }

    @Test
    void disablingUnsmoothedPreferenceKeepsTheConfiguredChoice() {
        var curve = footprint(true);
        var protection = new PathMetricsOps.GeometryProtection(GeometryProtectionProductTest::touches,
                segments -> touches(segments) ? 1 : 0, () -> false);
        assertSame(curve, PathMetricsOps.chooseGeometry(curve, () -> {
            throw new AssertionError("关闭未平滑优选时不应请求候选");
        }, CONNECTION, protection));
    }

    @Test
    void 两种几何都侵入且无法声明施工缺口时拒绝() {
        var occupied = footprint(true);
        assertTrue(touches(occupied));
        var protection = new PathMetricsOps.GeometryProtection(GeometryProtectionProductTest::touches,
                segments -> 0, () -> true);
        // 空缺口指此碰撞不能表达为可施工缺口，两个版本都不能下发。
        assertNull(PathMetricsOps.chooseGeometry(occupied, () -> occupied, CONNECTION, protection));
    }

    private static List<RoadSegmentPlacement> footprint(boolean detour) {
        return PathPostProcessor.rasterizeStations(java.util.stream.IntStream.rangeClosed(0, 8)
                .mapToObj(x -> new BlockPos(x, 64, detour && x >= 3 && x <= 5 ? 1 : 0)).toList(), 1);
    }

    private static boolean touches(List<RoadSegmentPlacement> segments) {
        return segments.stream().flatMap(s -> s.positions().stream())
                .anyMatch(p -> p.getX() == PROTECTED.getX() && p.getZ() == PROTECTED.getZ());
    }
}
