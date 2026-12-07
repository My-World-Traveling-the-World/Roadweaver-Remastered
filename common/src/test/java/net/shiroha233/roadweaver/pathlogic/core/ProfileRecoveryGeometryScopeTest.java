package net.shiroha233.roadweaver.pathlogic.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileDpSource;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 新几何仍继承已验平台，且所有候选共用当前整路额度。 */
class ProfileRecoveryGeometryScopeTest {
    @Test void reroutedExteriorKeepsTheEnclosingVerifiedPlatform() {
        var before = straight();
        var moved = new ArrayList<>(before.segments());
        var original = moved.get(24);
        moved.set(24, new RoadSegmentPlacement(original.middlePos().north(), original.positions()));
        var visited = new AtomicInteger();
        RoadProfileRecovery.solveRetainingPlatform(before, 4, 7, 81, 2, outer -> {
            var profile = profileWithRetainedHeights(outer);
            return RoadProfileRecovery.solveRetainingExterior(outer, profile, moved, candidate -> {
                visited.incrementAndGet();
                var constraints = constraints(candidate);
                for (int i = 4; i <= 7; i++) {
                    assertTrue(constraints.pinnedStations()[i]);
                    assertEquals(81, constraints.pin()[i]);
                    assertTrue(RoadProfileRecovery.retainedTrialStations(candidate)[i]);
                }
                return profileWithRetainedHeights(candidate);
            });
        });
        assertEquals(1, visited.get());
        assertFalse(RoadProfileRecovery.retainedTrialStations(before.segments())[4]);
    }

    @Test void changingVerifiedPlatformGeometryIsRejectedBeforeTheInnerSolver() {
        var before = straight();
        var moved = new ArrayList<>(before.segments());
        var original = moved.get(5);
        moved.set(5, new RoadSegmentPlacement(original.middlePos().north(), original.positions()));
        RoadProfileRecovery.solveRetainingPlatform(before, 4, 7, 81, 2, outer -> {
            var profile = profileWithRetainedHeights(outer);
            assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.solveRetainingExterior(
                    outer, profile, moved, candidate -> fail("已验平台移位应在进入求解前拒绝")));
            return profile;
        });
    }

    @Test void geometryDeduplicationConsumesOnlyTheSharedRemainingBudget() {
        var budget = new ProfileFootprintHeightRepair.Budget(2);
        var first = List.of(new BlockPos(0, 80, 0), new BlockPos(1, 80, 0));
        var second = List.of(new BlockPos(0, 80, 0), new BlockPos(1, 80, 1));
        assertTrue(budget.takeGeometry(first));
        assertFalse(budget.takeGeometry(new ArrayList<>(first)));
        assertTrue(budget.take());
        assertFalse(budget.takeGeometry(second));
        assertFalse(budget.take());
    }

    @Test void geometryReservationsReleaseTheirUnusedQuotaAfterFailure() {
        var budget = new ProfileFootprintHeightRepair.Budget(4);
        var candidate = List.of(new BlockPos(0, 80, 0), new BlockPos(1, 80, 1));
        var failure = new IllegalStateException("reserved-candidate-failed");
        assertSame(failure, assertThrows(IllegalStateException.class, () ->
                budget.preservingGeometryTrials(List.of(candidate), () -> {
                    assertTrue(budget.take());
                    assertTrue(budget.take());
                    assertTrue(budget.take());
                    assertFalse(budget.take(), "必须为尚未试过的真实几何保留一个名额");
                    throw failure;
                })));
        assertTrue(budget.takeGeometry(candidate), "异常退出须释放剩余预留，候选仍使用同一总额");
        assertFalse(budget.take());
    }

    @Test void earlyProfileRecoverySharesTheRoadBudgetAndRestoresItsScope() {
        var before = straight();
        var spent = new AtomicInteger();
        var result = RoadProfileRecovery.solve(before.segments(), 1, line -> {
            while (ProfileCandidateScope.takeRecoveryTrial()) spent.incrementAndGet();
            return before;
        }, (line, station, conflict, accept) -> fail("直线无需改线"));
        assertSame(before, result);
        assertEquals(48, spent.get());
        assertFalse(ProfileCandidateScope.takeRecoveryTrial());
    }

    @Test void fullWidthFailureSendsLateralCandidateThroughTheExistingProfileSolver() {
        var source = parallelLegs();
        var geometryCalls = new AtomicInteger();
        var result = RoadProfileRecovery.solve(source.segments(), 5, ProfileCandidateScope.recoverable(line -> {
            if (sameColumns(source.segments(), line)) {
                if (line == source.segments()) return source;
                throw new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.COVER, 10, 73, 244, 240));
            }
            geometryCalls.incrementAndGet();
            assertTrue(line.stream().allMatch(station -> !station.positions().isEmpty()),
                    "侧移重建后每站须带实际路幅");
            return solved(source, line);
        }), (line, station, conflict, accept) -> fail("可验收的横向分离先交正式求解，不应空耗状态搜索"));
        assertTrue(geometryCalls.get() > 0);
        assertFalse(sameColumns(source.segments(), result.segments()));
        assertNull(RoadProfileRecovery.clashAtNewFootprint(List.of(), result, 5));
    }

    @Test void anExpensiveFirstLateralCandidateLeavesLaterGeometryAnAttempt() {
        var source = parallelLegs();
        var geometryCalls = new AtomicInteger();
        var spent = new AtomicInteger();
        var searches = new AtomicInteger();
        var failure = assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.solve(source.segments(), 5, line -> {
            if (sameColumns(source.segments(), line)) {
                if (line == source.segments()) return source;
                throw new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.COVER, 10, 73, 244, 240));
            }
            if (geometryCalls.incrementAndGet() == 1) {
                while (ProfileCandidateScope.takeRecoveryTrial()) spent.incrementAndGet();
                throw new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.COVER, 10, 73, 244, 240));
            }
            throw new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.COVER, 10, 73, 244, 240));
        }, (line, station, conflict, accept) -> searches.incrementAndGet()),
                () -> "geometryCalls=" + geometryCalls.get() + " consumedInsideFirst=" + spent.get());
        assertEquals(4, geometryCalls.get(), "首个候选用尽可用断面预算后，其余三个真实走法仍须各有一次正式求解机会");
        assertEquals(41, spent.get(), "三次原线平台和四次几何首次求解也计入48总额");
        assertEquals(1, searches.get());
        assertEquals(ProfileConflict.Reason.SLOPE_WINDOW, failure.conflict().reason());
        assertFalse(ProfileCandidateScope.takeRecoveryTrial());
    }

    @Test void aSuccessfulSameCorridorPlatformDoesNotEvaluateLateralCandidates() {
        var source = parallelLegs();
        var platformCalls = new AtomicInteger();
        var result = RoadProfileRecovery.solve(source.segments(), 5, line -> {
            if (line == source.segments()) return source;
            assertTrue(sameColumns(source.segments(), line), "同走廊平台成功后应直接交付，保留侧移预算随作用域释放");
            platformCalls.incrementAndGet();
            return new RoadProfileRecovery.Profile(line, List.of(), java.util.Collections.nCopies(line.size(), 244));
        }, (line, station, conflict, accept) -> fail("平台已经消除完整路幅冲突"));
        assertEquals(1, platformCalls.get());
        assertTrue(sameColumns(source.segments(), result.segments()));
        assertNull(RoadProfileRecovery.clashAtNewFootprint(List.of(), result, 5));
    }

    @Test void rejectedLateralCandidatesKeepTheOriginalFailureAndReachStateSearch() {
        var source = parallelLegs();
        var geometryCalls = new AtomicInteger();
        var searches = new AtomicInteger();
        var failure = assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.solve(source.segments(), 5,
                line -> {
                    if (line == source.segments()) return source;
                    if (!sameColumns(source.segments(), line)) geometryCalls.incrementAndGet();
                    throw new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.COVER, 10, 73, 244, 240));
                }, (line, station, conflict, accept) -> searches.incrementAndGet()));
        assertEquals(4, geometryCalls.get());
        assertEquals(1, searches.get());
        assertEquals(ProfileConflict.Reason.SLOPE_WINDOW, failure.conflict().reason());
    }

    private static RoadProfileRecovery.Profile straight() {
        var stations = IntStream.range(0, 31).mapToObj(x -> {
            var center = new BlockPos(x, 80, 0);
            return new RoadSegmentPlacement(center, List.of(center.atY(0)));
        }).toList();
        return new RoadProfileRecovery.Profile(stations, List.of(), java.util.Collections.nCopies(31, 80));
    }

    private static RoadProfileRecovery.Profile solved(RoadProfileRecovery.Profile source,
            List<RoadSegmentPlacement> line) {
        int n = line.size();
        int[] terrain = new int[n], pin = new int[n];
        Arrays.fill(terrain, 244);
        boolean[] fixed = new boolean[n];
        fixed[0] = fixed[n - 1] = true;
        pin[0] = source.heights().getFirst();
        pin[n - 1] = source.heights().getLast();
        var centers = line.stream().map(RoadSegmentPlacement::middlePos).toList();
        var constraints = RoadProfileRecovery.retainHeightConstraints(centers,
                new ProfileDpSource.Constraints(pin, null, 0, null, fixed), 1, 1);
        int[] heights = TargetProfileRepair.solveForRoad(terrain, null, 5, 4, 1, 1, constraints,
                ignored -> new boolean[n]).orElseThrow();
        return new RoadProfileRecovery.Profile(line, List.of(), Arrays.stream(heights).boxed().toList());
    }

    private static RoadProfileRecovery.Profile parallelLegs() {
        var points = new ArrayList<BlockPos>();
        for (int z = -20; z <= 20; z++) points.add(new BlockPos(0, 244, z));
        for (int x = 1; x <= 3; x++) points.add(new BlockPos(x, 244, 20));
        for (int z = 19; z >= -20; z--) points.add(new BlockPos(3, 244 + Math.min(4, Math.min(20-z, z+20)/2), z));
        var segments = net.shiroha233.roadweaver.postprocess.PathPostProcessor.rasterizeStations(points, 5);
        return new RoadProfileRecovery.Profile(segments, List.of(), points.stream().map(BlockPos::getY).toList());
    }

    private static boolean sameColumns(List<RoadSegmentPlacement> first, List<RoadSegmentPlacement> second) {
        return ProfileCandidateScope.sameColumns(first.stream().map(RoadSegmentPlacement::middlePos).toList(),
                second.stream().map(RoadSegmentPlacement::middlePos).toList());
    }

    private static ProfileDpSource.Constraints constraints(List<RoadSegmentPlacement> stations) {
        int n = stations.size();
        return RoadProfileRecovery.retainHeightConstraints(stations.stream().map(RoadSegmentPlacement::middlePos).toList(),
                new ProfileDpSource.Constraints(new int[n], null, 0, null, new boolean[n]));
    }

    private static RoadProfileRecovery.Profile profileWithRetainedHeights(List<RoadSegmentPlacement> stations) {
        var constraints = constraints(stations);
        var heights = new Integer[stations.size()];
        Arrays.fill(heights, 80);
        for (int i = 0; i < heights.length; i++) if (constraints.pinnedStations()[i]) heights[i] = constraints.pin()[i];
        return new RoadProfileRecovery.Profile(stations, List.of(), List.of(heights));
    }
}
