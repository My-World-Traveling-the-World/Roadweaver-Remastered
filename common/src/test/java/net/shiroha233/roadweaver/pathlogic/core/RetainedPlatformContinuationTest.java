package net.shiroha233.roadweaver.pathlogic.core;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileDpSource;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 后续全幅修复必须继承已验平台，退出作用域后又不能污染下一条道路。 */
final class RetainedPlatformContinuationTest {
    @Test
    void compatibleNestedPlatformsKeepBothCoresThroughTheFormalSolver() {
        int[] terrain = descendingTerrain();
        var before = profile(terrain);
        var calls = new AtomicInteger();
        var solved = RoadProfileRecovery.solveRetainingPlatform(before, 10, 14, 83, 8, 16,
                line -> solve(line, terrain, calls), outer -> {
                    assertPinned(outer, terrain, 10, 14, 83);
                    return RoadProfileRecovery.solveRetainingPlatform(outer, 25, 29, 77, 23, 31,
                            line -> solve(line, terrain, calls), inner -> {
                                assertPinned(inner, terrain, 10, 14, 83);
                                assertPinned(inner, terrain, 25, 29, 77);
                                return inner;
                            });
                });
        assertEquals(2, calls.get());
        for (int i = 10; i <= 14; i++) assertEquals(83, solved.heights().get(i));
        for (int i = 25; i <= 29; i++) assertEquals(77, solved.heights().get(i));
        assertScopeCleared(before, terrain);
    }

    @Test
    void aSecondPlatformCannotReleaseTheFirstCoreToMakeAnImpossibleSlopePass() {
        int[] terrain = descendingTerrain();
        var before = profile(terrain);
        var calls = new AtomicInteger();
        RoadProfileRecovery.solveRetainingPlatform(before, 10, 14, 83, 8, 16,
                line -> solve(line, terrain, calls), outer -> {
                    assertThrows(ProfileConflict.Rejected.class,
                            () -> RoadProfileRecovery.solveRetainingPlatform(outer, 25, 29, 76, 23, 31,
                                    line -> solve(line, terrain, calls)));
                    assertPinned(outer, terrain, 10, 14, 83);
                    return outer;
                });
        assertEquals(2, calls.get(), "硬平台互斥时直接拒绝，不释放前一个核心反复重试");
        assertScopeCleared(before, terrain);
    }

    @Test
    void downstreamRejectionDoesNotRetryTheFormalSolverOrReleaseDrafts() {
        int[] terrain = flatTerrain();
        var before = profile(terrain);
        var calls = new AtomicInteger();
        var downstreamCalls = new AtomicInteger();
        var rejection = new ProfileConflict.Rejected(
                new ProfileConflict(ProfileConflict.Reason.SLOPE_WINDOW, 20, 21, 83, 80));
        var failure = assertThrows(ProfileConflict.Rejected.class,
                () -> RoadProfileRecovery.solveRetainingPlatform(before, 5, 7, 80, 3, 9,
                        line -> solve(line, terrain, calls), result -> {
                            downstreamCalls.incrementAndGet();
                            assertPinned(result, terrain, 5, 7, 80);
                            throw rejection;
                        }));
        assertSame(rejection, failure);
        assertEquals(1, calls.get());
        assertEquals(1, downstreamCalls.get());
        assertScopeCleared(before, terrain);
    }

    @Test
    void cancellationFromContinuationClearsTheThreadScope() {
        int[] terrain = flatTerrain();
        var before = profile(terrain);
        var cancelled = new CancellationException("cancel-platform-continuation");
        var failure = assertThrows(CancellationException.class,
                () -> RoadProfileRecovery.solveRetainingPlatform(before, 5, 7, 80, 3, 9,
                        line -> solve(line, terrain, new AtomicInteger()), result -> {
                            assertPinned(result, terrain, 5, 7, 80);
                            throw cancelled;
                        }));
        assertSame(cancelled, failure);
        assertScopeCleared(before, terrain);
    }

    @Test
    void unexpectedContinuationFailureClearsTheThreadScope() {
        int[] terrain = flatTerrain();
        var before = profile(terrain);
        var unexpected = new IllegalStateException("platform-continuation");
        assertSame(unexpected, assertThrows(IllegalStateException.class,
                () -> RoadProfileRecovery.solveRetainingPlatform(before, 5, 7, 80, 3, 9,
                        line -> solve(line, terrain, new AtomicInteger()), result -> {
                            throw unexpected;
                        })));
        assertScopeCleared(before, terrain);
    }

    @Test
    void formalSolverFailureClearsTheThreadScopeWithoutCallingContinuation() {
        int[] terrain = flatTerrain();
        var before = profile(terrain);
        var cancelled = new CancellationException("cancel-platform-solver");
        var downstreamCalls = new AtomicInteger();
        assertSame(cancelled, assertThrows(CancellationException.class,
                () -> RoadProfileRecovery.solveRetainingPlatform(before, 5, 7, 80, 3, 9,
                        line -> { throw cancelled; }, result -> {
                            downstreamCalls.incrementAndGet();
                            return result;
                        })));
        assertEquals(0, downstreamCalls.get());
        assertScopeCleared(before, terrain);
    }

    @Test
    void aNestedContinuationFailureRestoresTheEnclosingPlatform() {
        int[] terrain = descendingTerrain();
        var before = profile(terrain);
        var unexpected = new IllegalStateException("nested-platform-continuation");
        RoadProfileRecovery.solveRetainingPlatform(before, 10, 14, 83, 8, 16,
                line -> solve(line, terrain, new AtomicInteger()), outer -> {
                    assertSame(unexpected, assertThrows(IllegalStateException.class,
                            () -> RoadProfileRecovery.solveRetainingPlatform(outer, 25, 29, 77, 23, 31,
                                    line -> solve(line, terrain, new AtomicInteger()), inner -> {
                                        assertPinned(inner, terrain, 10, 14, 83);
                                        assertPinned(inner, terrain, 25, 29, 77);
                                        throw unexpected;
                                    })));
                    assertPinned(outer, terrain, 10, 14, 83);
                    return outer;
                });
        assertScopeCleared(before, terrain);
    }

    @Test
    void aNullContinuationResultStillClearsTheThreadScope() {
        int[] terrain = flatTerrain();
        var before = profile(terrain);
        assertNull(RoadProfileRecovery.solveRetainingPlatform(before, 5, 7, 80, 3, 9,
                line -> solve(line, terrain, new AtomicInteger()), result -> null));
        assertScopeCleared(before, terrain);
    }

    @Test
    void theExistingOverloadReturnsItsSolvedProfileAndLeavesNoScope() {
        int[] terrain = descendingTerrain();
        var before = profile(terrain);
        var calls = new AtomicInteger();
        var solved = RoadProfileRecovery.solveRetainingPlatform(before, 10, 14, 83, 8, 16,
                line -> solve(line, terrain, calls));
        assertEquals(1, calls.get());
        assertEquals(Arrays.stream(terrain).boxed().toList(), solved.heights());
        assertScopeCleared(before, terrain);
    }

    private static RoadProfileRecovery.Profile solve(List<RoadSegmentPlacement> line, int[] terrain,
            AtomicInteger calls) {
        calls.incrementAndGet();
        var centers = line.stream().map(RoadSegmentPlacement::middlePos).toList();
        var merged = RoadProfileRecovery.retainHeightConstraints(centers, endpoints(terrain), 1, 1);
        int[] heights = TargetProfileRepair.solveForRoad(terrain, null, 5, 4, 1, 1, merged,
                new TargetProfileRepair.Options(null, null, false, null, null, null, ignored -> new boolean[terrain.length], centers)).orElseThrow();
        return new RoadProfileRecovery.Profile(line, List.of(), Arrays.stream(heights).boxed().toList());
    }

    private static void assertPinned(RoadProfileRecovery.Profile profile, int[] terrain,
            int first, int last, int height) {
        var centers = profile.segments().stream().map(RoadSegmentPlacement::middlePos).toList();
        var merged = RoadProfileRecovery.retainHeightConstraints(centers, endpoints(terrain), 1, 1);
        for (int i = first; i <= last; i++) {
            assertTrue(merged.pinned(i), "平台站 " + i + " 必须继续参与正式约束");
            assertEquals(height, merged.pin()[i]);
        }
    }

    private static void assertScopeCleared(RoadProfileRecovery.Profile profile, int[] terrain) {
        var nativeConstraints = endpoints(terrain);
        var centers = profile.segments().stream().map(RoadSegmentPlacement::middlePos).toList();
        assertSame(nativeConstraints, RoadProfileRecovery.retainHeightConstraints(centers, nativeConstraints, 1, 1));
    }

    private static int[] descendingTerrain() {
        return IntStream.range(0, 45).map(i -> 83 - Math.min(6, Math.max(0, (i - 13) / 2))).toArray();
    }

    private static int[] flatTerrain() {
        int[] terrain = new int[35];
        Arrays.fill(terrain, 80);
        return terrain;
    }

    private static RoadProfileRecovery.Profile profile(int[] heights) {
        var stations = IntStream.range(0, heights.length).mapToObj(i -> {
            var point = new BlockPos(i, heights[i], 0);
            return new RoadSegmentPlacement(point, List.of(point));
        }).toList();
        return new RoadProfileRecovery.Profile(stations, List.of(), Arrays.stream(heights).boxed().toList());
    }

    private static ProfileDpSource.Constraints endpoints(int[] heights) {
        int[] pin = new int[heights.length];
        boolean[] fixed = new boolean[heights.length];
        pin[0] = heights[0];
        pin[pin.length - 1] = heights[heights.length - 1];
        fixed[0] = fixed[fixed.length - 1] = true;
        return new ProfileDpSource.Constraints(pin, null, 0, null, fixed);
    }
}
