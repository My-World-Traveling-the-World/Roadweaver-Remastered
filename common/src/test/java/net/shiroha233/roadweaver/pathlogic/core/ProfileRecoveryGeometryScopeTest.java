package net.shiroha233.roadweaver.pathlogic.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileDpSource;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 新几何只继承保留路腿上的试算平台，所有候选共用当前整路额度。 */
class ProfileRecoveryGeometryScopeTest {
    @Test void overlongDeckKeepsSearchingTheOtherSideOfTheMountain() {
        var draft = straight();
        var config = new ModConfig();
        config.bridge().setUseBuoysInstead(false);
        config.bridge().setMaxLengthBlocks(16);
        try (var ignored = ConfigService.useRouteSettings(config.snapshot())) {
            var result = RoadProfileRecovery.solve(draft.segments(), 1, line -> {
                if (line == draft.segments()) {
                    throw new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.CUT_BUDGET, 15, 0, 80, 78));
                }
                int end = line.get(15).middlePos().getZ() > 0 ? 28 : 10;
                var span = new RoadSpan(line.get(2).middlePos(), line.get(end).middlePos(), SpanType.BRIDGE);
                return new RoadProfileRecovery.Profile(line, List.of(span), draft.heights());
            }, (line, station, conflict, accept) -> {
                for (int side : new int[]{1, -1}) {
                    var route = IntStream.range(0, line.size()).mapToObj(i ->
                            i >= 4 && i <= 26 ? line.get(i).offset(0, 0, side) : line.get(i)).toList();
                    if (ProfileCandidateScope.testMountainDetour(route, true, accept)) return;
                }
                fail("另一侧桥跨在限长内，应当能接回原路");
            });
            assertEquals(-1, result.segments().get(15).middlePos().getZ());
        }
    }

    @Test void firstSearchReceivesThePinnedHeightInEitherDirection() {
        var draft = IntStream.rangeClosed(0, 40).mapToObj(i -> {
            var center = new BlockPos(i, 105 - i / 8, 0);
            return new RoadSegmentPlacement(center, List.of(center));
        }).toList();
        for (var path : List.of(draft, draft.reversed())) {
            int high = path == draft ? 0 : 40;
            var conflict = new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT, high, 40 - high, 160, 107);
            var attempts = new AtomicInteger();
            assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.solve(path, 1,
                    ignored -> { throw new ProfileConflict.Rejected(conflict); },
                    (line, station, witness, accept) -> {
                        attempts.incrementAndGet();
                        assertEquals(160, line.get(high).getY());
                        assertEquals(100, line.get(40 - high).getY());
                        assertEquals(path.get(20).middlePos(), line.get(20));
                    }));
            assertEquals(1, attempts.get());
            assertEquals(105, path.get(high).middlePos().getY());
        }
    }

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

    @Test void reroutedPartOfTrialPlatformGetsANewProfileWhileBothSidesStayPinned() {
        var before = straight();
        var moved = movedStation(before.segments(), 5);
        var result = RoadProfileRecovery.solveRetainingPlatform(before, 4, 7, 81, 2, outer -> {
            var profile = profileWithRetainedHeights(outer);
            var rerouted = RoadProfileRecovery.solveRetainingExterior(outer, profile, moved, candidate -> {
                var trial = RoadProfileRecovery.retainedTrialStations(candidate);
                assertFalse(trial[5]);
                assertFalse(constraints(candidate).pinned(5));
                assertTrue(trial[4] && trial[6] && trial[7]);
                return profileWithRetainedHeights(candidate);
            });
            assertTrue(RoadProfileRecovery.retainedTrialStations(outer)[5]);
            return rerouted;
        });
        assertEquals(List.of(81, 80, 81, 81), result.heights().subList(4, 8));
    }

    @Test void replacingAnEntireTrialPlatformStillProtectsActualRoadMetadata() {
        var source = straight();
        var segments = source.segments().subList(0, 21);
        var heights = source.heights().subList(0, 21);
        var moved = new ArrayList<>(segments);
        for (int i = 6; i <= 12; i++) {
            var center = moved.get(i).middlePos().north();
            moved.set(i, new RoadSegmentPlacement(center, List.of(center.atY(0))));
        }
        var before = new RoadProfileRecovery.Profile(segments, List.of(), heights);
        var result = RoadProfileRecovery.solveRetainingPlatform(before, 7, 9, 81, 2, outer ->
                RoadProfileRecovery.solveRetainingExterior(outer, profileWithRetainedHeights(outer), moved,
                        ProfileRecoveryGeometryScopeTest::profileWithRetainedHeights));
        assertEquals(heights, result.heights());
        for (var type : List.of(SpanType.JUNCTION_ANCHOR, SpanType.NETWORK_REUSE, SpanType.PROTECTED_GAP)) {
            var span = new RoadSpan(segments.get(5).middlePos(), segments.get(13).middlePos(), type);
            var protectedRoad = new RoadProfileRecovery.Profile(segments, List.of(span), heights);
            assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.solveRetainingExterior(
                    segments, protectedRoad, moved, ignored -> fail("已有路段中间移位，不能只比较首尾")));
        }
    }

    @Test void reroutedContinuationCanRepairAnotherPlatformWithoutLosingTheFirst() {
        var before = straight();
        var continuations = new AtomicInteger();
        var result = RoadProfileRecovery.solveRetainingPlatform(before, 4, 7, 81, 2, outer -> {
            var profile = profileWithRetainedHeights(outer);
            var moved = movedStation(outer, 24);
            return RoadProfileRecovery.solveRetainingExterior(outer, profile, moved,
                    ProfileRecoveryGeometryScopeTest::profileWithRetainedHeights, rerouted -> {
                        continuations.incrementAndGet();
                        assertTrue(RoadProfileRecovery.retainedTrialStations(rerouted.segments())[5]);
                        return RoadProfileRecovery.solveRetainingPlatform(rerouted, 19, 21, 79, 17, 23,
                                ProfileRecoveryGeometryScopeTest::profileWithRetainedHeights, repaired -> {
                                    assertEquals(81, constraints(repaired.segments()).pin()[5]);
                                    assertEquals(79, constraints(repaired.segments()).pin()[20]);
                                    var nextGeometry = movedStation(repaired.segments(), 27);
                                    return RoadProfileRecovery.solveRetainingExterior(repaired.segments(), repaired,
                                            nextGeometry, ProfileRecoveryGeometryScopeTest::profileWithRetainedHeights,
                                            complete -> {
                                                assertTrue(RoadProfileRecovery.retainedTrialStations(complete.segments())[5]);
                                                assertTrue(RoadProfileRecovery.retainedTrialStations(complete.segments())[20]);
                                                return complete;
                                            });
                                });
                    });
        });
        assertEquals(1, continuations.get());
        assertEquals(81, result.heights().get(5));
        assertEquals(79, result.heights().get(20));
        assertFalse(RoadProfileRecovery.retainedTrialStations(result.segments())[5]);
    }

    @Test void reroutedContinuationFailureRestoresTheEnclosingGeometryScope() {
        var before = straight();
        var cancelled = new CancellationException("cancel-rerouted-continuation");
        RoadProfileRecovery.solveRetainingPlatform(before, 4, 7, 81, 2, outer -> {
            var profile = profileWithRetainedHeights(outer);
            var moved = movedStation(outer, 24);
            assertSame(cancelled, assertThrows(CancellationException.class,
                    () -> RoadProfileRecovery.solveRetainingExterior(outer, profile, moved,
                            ProfileRecoveryGeometryScopeTest::profileWithRetainedHeights, rerouted -> {
                                assertTrue(RoadProfileRecovery.retainedTrialStations(rerouted.segments())[5]);
                                throw cancelled;
                            })));
            assertEquals(81, constraints(outer).pin()[5]);
            assertTrue(RoadProfileRecovery.retainedTrialStations(outer)[5]);
            assertFalse(RoadProfileRecovery.retainedTrialStations(moved)[5]);
            return profile;
        });
        assertFalse(RoadProfileRecovery.retainedTrialStations(before.segments())[5]);
    }

    @Test void reroutedContinuationCanRejectWithoutLeavingItsScope() {
        var before = straight();
        var moved = movedStation(before.segments(), 24);
        assertNull(RoadProfileRecovery.solveRetainingExterior(before.segments(), before, moved,
                ProfileRecoveryGeometryScopeTest::profileWithRetainedHeights, rerouted -> null));
        assertSame(before, RoadProfileRecovery.solveRetainingExterior(before.segments(), null,
                moved, ignored -> before, complete -> complete));
        assertFalse(RoadProfileRecovery.retainedTrialStations(moved)[5]);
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

    @Test void nestedGeometryScopesReserveOnlyOneSiblingToken() {
        var budget = new ProfileFootprintHeightRepair.Budget(4);
        var first = List.of(new BlockPos(0, 80, 0), new BlockPos(1, 80, 0));
        var second = List.of(new BlockPos(0, 80, 0), new BlockPos(1, 80, 1));
        var third = List.of(new BlockPos(0, 80, 0), new BlockPos(1, 80, 2));

        budget.preservingGeometryTrials(List.of(first, second, third), () -> {
            budget.preservingGeometryTrials(List.of(first, second, third), () -> {
                assertTrue(budget.takeGeometry(first), "内层同组首试从活跃令牌中消费，不重复扣留额度");
                assertTrue(budget.take());
                assertFalse(budget.take(), "恢复外层时只保留两个尚未首试的候选");
                return null;
            });
            assertTrue(budget.takeGeometry(second), "内层已消费候选不应从全路去重表中移除");
            return null;
        });
        assertTrue(budget.takeGeometry(third));
        assertFalse(budget.take());
    }

    @Test void geometryTokenPaysForItsProfileAndStillAllowsContinuationAndNextCandidate() {
        var budget = new ProfileFootprintHeightRepair.Budget(6);
        var first = List.of(new BlockPos(0, 80, 0), new BlockPos(1, 80, 0));
        var second = List.of(new BlockPos(0, 80, 0), new BlockPos(1, 80, 1));
        var third = List.of(new BlockPos(0, 80, 0), new BlockPos(1, 80, 2));

        budget.preservingGeometryTrials(List.of(first, second), () -> {
            assertTrue(budget.takeGeometry(first), "几何候选消费自己的预留额度");
            budget.preservingGeometryTrials(List.of(second, third), () -> {
                assertTrue(budget.take(), "已定高候选仍可进行平台续修");
                assertTrue(budget.takeGeometry(second), "下一条几何候选消费它自己的首试额度");
                budget.preservingGeometryTrials(List.of(third), () -> {
                    assertTrue(budget.take(), "下一候选的预留不能阻止当前候选继续求解");
                    assertTrue(budget.takeGeometry(third), "后续几何仍保留一次首试机会");
                    return null;
                });
                return null;
            });
            return null;
        });
        assertTrue(budget.take(), "额度总数未扩大，未用额度仍可用于后续局部尝试");
        assertFalse(budget.take());
    }

    @Test void cancellingGeometryScopeReleasesItsOwnReservedCandidate() {
        var budget = new ProfileFootprintHeightRepair.Budget(1);
        var candidate = List.of(new BlockPos(0, 80, 0), new BlockPos(1, 80, 1));
        var cancelled = new CancellationException("candidate-scope-cancelled");

        assertSame(cancelled, assertThrows(CancellationException.class, () ->
                budget.preservingGeometryTrials(List.of(candidate), () -> { throw cancelled; })));
        assertTrue(budget.takeGeometry(candidate), "取消退出须释放该作用域的候选额度");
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

    private static List<RoadSegmentPlacement> movedStation(List<RoadSegmentPlacement> source, int index) {
        var moved = new ArrayList<>(source);
        var center = source.get(index).middlePos().north();
        moved.set(index, new RoadSegmentPlacement(center, List.of(center.atY(0))));
        return moved;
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
                new TargetProfileRepair.Options(null, null, false, null, null, null, ignored -> new boolean[n], null)).orElseThrow();
        return new RoadProfileRecovery.Profile(line, List.of(), Arrays.stream(heights).boxed().toList());
    }

    private static RoadProfileRecovery.Profile parallelLegs() {
        var points = new ArrayList<BlockPos>();
        for (int z = -20; z <= 20; z++) points.add(new BlockPos(0, 244, z));
        for (int x = 1; x <= 3; x++) points.add(new BlockPos(x, 244, 20));
        for (int z = 19; z >= -20; z--) points.add(new BlockPos(3, 244 + Math.min(4, Math.min(20-z, z+20)/2), z));
        var segments = net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor.rasterizeStations(points, 5);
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
