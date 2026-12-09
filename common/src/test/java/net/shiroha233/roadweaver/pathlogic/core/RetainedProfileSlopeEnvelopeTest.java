package net.shiroha233.roadweaver.pathlogic.core;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileDpSource;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 依赖释放只消除已证矛盾的草稿，正式求解继续负责真实施工约束。 */
final class RetainedProfileSlopeEnvelopeTest {
    @Test
    void aLongDescendingDraftDoesNotSpendEightRetriesMovingItsBoundaryTwoStations() {
        int[] terrain = IntStream.range(0, 65).map(i -> 100 - Math.min(i, 40) / 2).toArray();
        var before = profile(terrain);
        var calls = new AtomicInteger();
        var solved = RoadProfileRecovery.solveRetainingPlatform(before, 20, 24, 90, 18, 26,
                line -> solve(line, terrain, endpoints(terrain), calls));
        assertEquals(1, calls.get(), "先闭包释放必然矛盾的草稿，不逐两站消耗正式求解轮数");
        assertEquals(100, solved.heights().getFirst());
        assertEquals(80, solved.heights().getLast());
        for (int i = 20; i <= 24; i++) assertEquals(90, solved.heights().get(i));
        assertEquals(80, solved.heights().get(60), "无关远处的平缓草稿继续保高");
    }

    @Test
    void compatibleDraftsKeepTheirHeightsWithoutAnotherSolve() {
        int[] terrain = IntStream.range(0, 65).map(i -> 100 - Math.min(i, 40) / 2).toArray();
        var calls = new AtomicInteger();
        var solved = RoadProfileRecovery.solveRetainingPlatform(profile(terrain), 60, 60, 80,
                line -> solve(line, terrain, endpoints(terrain), calls));
        assertEquals(1, calls.get());
        assertEquals(Arrays.stream(terrain).boxed().toList(), solved.heights());
    }

    @Test
    void onlySoftHeightsOutsideTheHardSlopeEnvelopeAreReleased() {
        int[] heights = {50, 49, 48, 53, 46, 47, 48, 49, 50};
        int[] original = heights.clone();
        boolean[] fixed = all(heights.length), soft = all(heights.length);
        soft[0] = soft[soft.length - 1] = false;
        var nativeConstraints = endpoints(heights);
        int[] nativePins = nativeConstraints.pin().clone();
        boolean[] nativeFixed = nativeConstraints.pinnedStations().clone();
        assertEquals(5, RetainedProfileConstraints.releaseIncompatibleDraftHeights(
                heights, fixed, soft, nativeConstraints, 1, 1, null));
        assertArrayEquals(new boolean[]{true, true, false, false, false, false, false, true, true}, fixed);
        assertArrayEquals(original, heights);
        assertArrayEquals(nativePins, nativeConstraints.pin());
        assertArrayEquals(nativeFixed, nativeConstraints.pinnedStations());
        assertEquals(0, RetainedProfileConstraints.releaseIncompatibleDraftHeights(
                heights, fixed, soft, nativeConstraints, 1, 1, null), "重复进入保持幂等");
    }

    @Test
    void aNativePinWinsOverTheOldSoftHeightAtTheSameStation() {
        int[] terrain = new int[11];
        Arrays.fill(terrain, 70);
        var nativeConstraints = endpoints(terrain);
        nativeConstraints.pin()[3] = 71;
        nativeConstraints.pinnedStations()[3] = true;
        var calls = new AtomicInteger();
        var solved = RoadProfileRecovery.solveRetainingPlatform(profile(terrain), 9, 9, 70, line -> {
            var centers = line.stream().map(RoadSegmentPlacement::middlePos).toList();
            var merged = RoadProfileRecovery.retainHeightConstraints(centers, nativeConstraints, 1, 1);
            assertTrue(merged.pinned(3));
            assertEquals(71, merged.pin()[3], "旧草稿不能覆盖本轮真实接点高程");
            return solveWithConstraints(line, terrain, merged, calls);
        });
        assertEquals(1, calls.get());
        assertEquals(71, solved.heights().get(3));
        assertEquals(71, nativeConstraints.pin()[3]);
        assertTrue(nativeConstraints.pinned(3));
    }

    @Test
    void wholeStepPermissionOnlyChangesItsOwnPairs() {
        int[] heights = {64, 65, 66, 66, 67};
        boolean[] soft = {false, true, true, true, false};
        boolean[] marked = all(heights.length);
        assertEquals(0, RetainedProfileConstraints.releaseIncompatibleDraftHeights(heights, marked, soft,
                endpoints(heights), 1, 1, new boolean[]{true, false, false}));
        assertArrayEquals(all(heights.length), marked);
        boolean[] ordinary = all(heights.length);
        assertEquals(1, RetainedProfileConstraints.releaseIncompatibleDraftHeights(heights, ordinary, soft,
                endpoints(heights), 1, 1, null));
        assertFalse(ordinary[2]);
        assertTrue(ordinary[1]);
        assertTrue(ordinary[3]);
    }

    @Test
    void nonDefaultSlopeSettingsAreNotReplacedWithHalfBlockDefaults() {
        int[] heights = {64, 66, 67, 69, 70};
        boolean[] fixed = all(heights.length), soft = {false, true, true, true, false};
        assertEquals(0, RetainedProfileConstraints.releaseIncompatibleDraftHeights(
                heights, fixed, soft, endpoints(heights), 2, 3, null));
        assertArrayEquals(all(heights.length), fixed);
    }

    @Test
    void wholeStepMetadataDoesNotTightenANonDefaultFourArgumentEntry() {
        int[] terrain = {0, 1, 3, 4, 6};
        var stations = IntStream.range(0, terrain.length).mapToObj(i -> {
            var point = new BlockPos(i, terrain[i], 0);
            return new RoadSegmentPlacement(point, List.of(point), true);
        }).toList();
        var before = new RoadProfileRecovery.Profile(stations, List.of(), Arrays.stream(terrain).boxed().toList());
        var solved = RoadProfileRecovery.solveRetainingPlatform(before, 1, 1, 1, line -> {
            var centers = line.stream().map(RoadSegmentPlacement::middlePos).toList();
            assertTrue(RoadProfileRecovery.retainedWholeStepPairs(centers)[0]);
            var merged = RoadProfileRecovery.retainHeightConstraints(centers, endpoints(terrain), 2, 3);
            assertTrue(merged.pinned(2), "每两站升三格的配置不会被旧整格标记收紧为两格");
            assertEquals(3, merged.pin()[2]);
            int[] heights = ProfileDpSource.solve(terrain, null, 5, 4, 2, 3, merged).orElseThrow();
            return new RoadProfileRecovery.Profile(line, List.of(), Arrays.stream(heights).boxed().toList());
        });
        assertEquals(Arrays.stream(terrain).boxed().toList(), solved.heights());
    }

    @Test
    void incompatibleTrueAnchorsRemainPinnedAndTheFormalProblemStillFails() {
        int[] heights = {0, 1, 2, 3, 8};
        boolean[] fixed = all(heights.length), soft = {false, true, true, true, false};
        var nativeConstraints = endpoints(heights);
        RetainedProfileConstraints.releaseIncompatibleDraftHeights(
                heights, fixed, soft, nativeConstraints, 1, 1, null);
        assertTrue(fixed[0], "真实锚点不能为了消除冲突被释放");
        assertTrue(fixed[4]);
        assertTrue(ProfileDpSource.solve(heights, null, 5, 4, 1, 1, nativeConstraints).isEmpty());
        assertArrayEquals(new boolean[]{true, false, false, false, true}, nativeConstraints.pinnedStations());
    }

    @Test
    void minimumAndMaximumIntegerHeightsDoNotOverflowTheLowerEnvelope() {
        for (int height : new int[]{Integer.MIN_VALUE, -1, 0, Integer.MAX_VALUE}) {
            int[] heights = {height, height, height};
            boolean[] fixed = all(heights.length), soft = {false, true, false};
            assertEquals(0, RetainedProfileConstraints.releaseIncompatibleDraftHeights(
                    heights, fixed, soft, endpoints(heights), 0, 0, null), "高程=" + height);
            assertArrayEquals(all(heights.length), fixed);
        }
    }

    @Test
    void softDraftsWithoutAnyHardAnchorRemainUntouched() {
        int[] heights = {10, 90, -10};
        boolean[] fixed = all(heights.length);
        assertEquals(0, RetainedProfileConstraints.releaseIncompatibleDraftHeights(
                heights, fixed, all(heights.length), ProfileDpSource.Constraints.none(), 1, 1, null));
        assertArrayEquals(all(heights.length), fixed);
    }

    private static RoadProfileRecovery.Profile solve(List<RoadSegmentPlacement> line, int[] terrain,
            ProfileDpSource.Constraints nativeConstraints, AtomicInteger calls) {
        var centers = line.stream().map(RoadSegmentPlacement::middlePos).toList();
        return solveWithConstraints(line, terrain,
                RoadProfileRecovery.retainHeightConstraints(centers, nativeConstraints, 1, 1), calls);
    }

    private static RoadProfileRecovery.Profile solveWithConstraints(List<RoadSegmentPlacement> line, int[] terrain,
            ProfileDpSource.Constraints constraints, AtomicInteger calls) {
        calls.incrementAndGet();
        int[] solved = TargetProfileRepair.solveForRoad(terrain, null, 5, 4, 1, 1, constraints,
                new TargetProfileRepair.Options(null, null, false, null, null, null, ignored -> new boolean[terrain.length], null)).orElseThrow();
        return new RoadProfileRecovery.Profile(line, List.of(), Arrays.stream(solved).boxed().toList());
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

    private static boolean[] all(int length) {
        boolean[] values = new boolean[length];
        Arrays.fill(values, true);
        return values;
    }
}
