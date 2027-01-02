/* 文件职责：验证施工修复保留已通过的旧式高程，以及DP重算失败后的可施工候选。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.List;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileSolverMode;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadWaterValidator.ValidationResult;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadWaterValidator.Collision;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ConstructionRepairFinalizerTest {
    @Test
    void aStreamCrossingCannotOverlapAnExistingTunnelReuseOrProtectedStation() {
        var source = road();
        var left = source.roadSegmentList().get(0).middlePos();
        var right = source.roadSegmentList().get(1).middlePos();
        for (var kind : List.of(SpanType.TUNNEL, SpanType.NETWORK_REUSE, SpanType.PROTECTED_GAP, SpanType.BRIDGE)) {
            var road = new RoadData(1, 0, List.of(), List.of(), source.roadSegmentList(),
                    List.of(new RoadSpan(left, right, kind)), source.targetY(), 1, 2);
            assertSame(road, RoadCrossingOps.forceCrossingAtWaterCollision(road, 2));
        }
    }

    @Test
    void crossingProgressRequiresALaterOrdinaryWaterHit() {
        var first = new Collision(2, BlockPos.ZERO, 64, 63, 62, null, "streams_channel");
        var later = new Collision(9, BlockPos.ZERO.east(7), 64, 63, 62, null, "streams_channel");
        assertTrue(RoadWaterFinalizer.crossingAdvanced(first,
                new ValidationResult(false, "ordinary_construction_in_water", later)));
        assertFalse(RoadWaterFinalizer.crossingAdvanced(first,
                new ValidationResult(false, "ordinary_construction_in_water", first)));
        assertFalse(RoadWaterFinalizer.crossingAdvanced(first,
                new ValidationResult(false, "sample_unavailable", later)));
    }

    @Test
    void aProtectedFixedEndpointGoesStraightToVolumeRecovery() {
        var route = List.of(new BlockPos(-1888, 79, 1160), new BlockPos(-1895, 78, 1154), new BlockPos(-1923, 74, 1124));
        int station = PathMetricsOps.nearestSegmentIndex(route, new BlockPos(-1890, 131, 1161));
        assertFalse(PathMetricsOps.canDetour(station, route.size()));
        assertFalse(PathMetricsOps.canDetour(1699, 1700));
        assertTrue(PathMetricsOps.canDetour(1698, 1700));
        assertTrue(PathMetricsOps.canDetour(1, 1526));
    }

    @Test
    void failingAtTheSecondTowerDoesNotReopenTheGapAtTheFirst() {
        var original = road();
        var detour = road();
        var first = original.roadSegmentList().get(1).middlePos();
        var second = original.roadSegmentList().get(3).middlePos();
        var firstGap = new RoadSpan(first, first, SpanType.PROTECTED_GAP);
        var secondGap = new RoadSpan(second, second, SpanType.PROTECTED_GAP);
        var both = new RoadData(1, 0, List.of(), List.of(), original.roadSegmentList(),
                List.of(firstGap, secondGap), original.targetY(), 1, 2);
        var one = new RoadData(1, 0, List.of(), List.of(), detour.roadSegmentList(),
                List.of(secondGap), detour.targetY(), 1, 2);

        assertSame(one, RoadStructureFinalizer.recoverCorridor(original, detour,
                route -> route == original ? both : one));
        assertSame(one, RoadStructureFinalizer.recoverCorridor(original, detour,
                route -> route == original ? one : both), "绕行引入更多缺口时恢复原路");
        assertSame(both, RoadStructureFinalizer.recoverCorridor(original, detour,
                route -> route == original ? both : null), "水域或施工复核失败的改线不可用");
        assertNull(RoadStructureFinalizer.recoverCorridor(original, detour, route -> null));
    }

    @Test
    void rejectedRiverDetourRestoresTheOriginalCorridorForShortCrossing() {
        var stations = java.util.stream.IntStream.range(0, 40).mapToObj(x -> {
            var pos = new BlockPos(x, 64, 0);
            return new RoadSegmentPlacement(pos, List.of(pos));
        }).toList();
        var road = new RoadData(1, 0, List.of(), List.of(), stations, List.of(),
                java.util.Collections.nCopies(stations.size(), 64), 1, 2);
        var restores = new java.util.concurrent.atomic.AtomicInteger();
        var original = RoadWaterFinalizer.tryDetour(road, () -> { throw conflict(); }, restores::incrementAndGet);
        assertSame(road, original);
        assertEquals(1, restores.get());
        var crossing = CulvertPlanner.crossObserved(original, 12, 1, 8, (x, z) ->
                x >= 18 && x <= 20 ? CulvertPlanner.Water.wet(64, 63) : CulvertPlanner.Water.dry());
        assertTrue(crossing.changed());
        assertEquals(SpanType.ROAD_CROSSING, crossing.road().spans().getFirst().type());
        assertEquals(66, crossing.road().targetY().get(19));
        assertThrows(java.util.concurrent.CancellationException.class, () ->
                RoadWaterFinalizer.tryDetour(road, () -> { throw new java.util.concurrent.CancellationException(); },
                        restores::incrementAndGet));
        assertEquals(2, restores.get());
    }

    @Test
    void onlyAnAcceptedStreamCrossingKeepsItsShortGradePermissions() {
        var original = road();
        var centers = original.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        ProfileCandidateScope.inRoadCandidate(() -> {
            ProfileCandidateScope.rememberGradePermissions(centers, new boolean[]{true, false, false});
            java.util.function.UnaryOperator<RoadData> settle = candidate -> {
                assertEquals(SpanType.ROAD_CROSSING, candidate.spans().getFirst().type());
                ProfileCandidateScope.rememberMinorGradeExceptions(1);
                ProfileCandidateScope.rememberGradePermissions(centers, new boolean[]{false, true, false});
                return candidate;
            };
            assertSame(original, RoadWaterFinalizer.tryStreamCrossing(original, 2, settle,
                    candidate -> new ValidationResult(false, "ordinary_construction_in_water", null),
                    candidate -> fail("水验拒收后不能进入施工检查")));
            assertSame(original, RoadWaterFinalizer.tryStreamCrossing(original, 2, settle,
                    candidate -> ValidationResult.success(), candidate -> false));
            assertEquals(3, ProfileCandidateScope.remainingMinorGradeExceptions());
            assertArrayEquals(new boolean[]{true, false, false}, ProfileCandidateScope.approvedGradePairs(centers));

            var accepted = RoadWaterFinalizer.tryStreamCrossing(original, 2, settle,
                    candidate -> ValidationResult.success(), candidate -> true);
            assertNotSame(original, accepted);
            assertEquals(2, ProfileCandidateScope.remainingMinorGradeExceptions());
            assertArrayEquals(new boolean[]{true, true, false}, ProfileCandidateScope.approvedGradePairs(centers));
            return null;
        });
    }

    @Test
    void rejectedDetourRestoresGradePermissionsBeforeRestoringTheCorridor() {
        var original = road();
        var centers = original.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        ProfileCandidateScope.inRoadCandidate(() -> {
            assertSame(original, RoadWaterFinalizer.tryDetour(original, () -> {
                ProfileCandidateScope.rememberMinorGradeExceptions(1);
                ProfileCandidateScope.rememberGradePermissions(centers, new boolean[]{true, false, false});
                return original;
            }, () -> {
                assertEquals(3, ProfileCandidateScope.remainingMinorGradeExceptions());
                assertNull(ProfileCandidateScope.approvedGradePairs(centers));
            }));
            return null;
        });
    }

    @Test void automaticRepairPrefersAnOrdinaryApproachOnlyIfTheEarthworkIsBuildable() {
        var stations = java.util.stream.IntStream.range(0, 43).mapToObj(x -> {
            var pos = new BlockPos(x, 64 + Math.clamp(x - 18, 0, 6) / 2, 0);
            return new RoadSegmentPlacement(pos, List.of(pos));
        }).toList();
        var repaired = new RoadData(1, 0, List.of(), List.of(), stations, List.of(),
                stations.stream().map(s -> s.middlePos().getY()).toList(), 1, 2);
        var adjusted = ConstructionRepairFinalizer.gentleApproach(repaired, 1, candidate -> true);
        assertEquals(64, adjusted.targetY().getFirst());
        assertEquals(67, adjusted.targetY().getLast());
        for (int i = 7; i < stations.size(); i++) {
            assertTrue(Math.abs(adjusted.targetY().get(i) - adjusted.targetY().get(i - 7)) <= 1);
        }
        assertSame(repaired, ConstructionRepairFinalizer.gentleApproach(repaired, 1, candidate -> false));
    }

    @Test
    void legacyRepairKeepsTheCandidateUntilTheSharedFinalConsistencyStage() {
        var previous = System.getProperty(ProfileSolverMode.PROPERTY);
        try {
            System.clearProperty(ProfileSolverMode.PROPERTY);
            var repaired = road();
            assertSame(repaired, ConstructionRepairFinalizer.resettle(null, true, repaired, null, null, null));
        } finally {
            if (previous == null) System.clearProperty(ProfileSolverMode.PROPERTY);
            else System.setProperty(ProfileSolverMode.PROPERTY, previous);
        }
    }

    @Test
    void rejectedDpResettlementKeepsTheValidBuildableRepair() {
        var repaired = road();
        var result = RoadProfileRecovery.resettleConstructionRepair(repaired,
                ignored -> { throw conflict(); }, (line, conflict, accept) -> {}, candidate -> true);
        assertSame(repaired, result);
    }

    @Test
    void unbuildableRepairStillPropagatesTheRealProfileConflict() {
        assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.resettleConstructionRepair(road(),
                ignored -> { throw conflict(); }, (line, conflict, accept) -> {}, candidate -> false));
    }

    private static ProfileConflict.Rejected conflict() {
        return new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT, 0, 0, 65, 64));
    }

    private static RoadData road() {
        var stations = java.util.stream.IntStream.range(0, 5).mapToObj(x -> {
            var pos = new BlockPos(x, 64, 0);
            return new RoadSegmentPlacement(pos, List.of(pos));
        }).toList();
        return new RoadData(1, 0, List.of(), List.of(),
                stations, List.of(), java.util.Collections.nCopies(stations.size(), 64), 1, 2);
    }
}
