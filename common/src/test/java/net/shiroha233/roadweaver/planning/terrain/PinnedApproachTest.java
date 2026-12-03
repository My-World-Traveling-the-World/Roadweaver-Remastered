package net.shiroha233.roadweaver.planning.terrain;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileFeasibility;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PinnedApproachTest {
    @Test
    void contextContainsBothEndsOfTheActualThirdMountainWitness() {
        // 旧的低点圆窗抓不到另一端；两端取中后，同一个 96 格限窗能覆盖整个见证区间。
        var join = new BlockPos(1948, 85, -1524);
        var village = new BlockPos(2088, 113, -1395);
        var line = List.of(join.offset(-1, 0, -1), join, village);
        var conflict = new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT, 2, 1, 263, 238);
        var approach = ProfileSurfaceRepair.pinnedApproach(line, conflict, 96);
        assertNotNull(approach);
        assertEquals(1, approach.from());
        assertEquals(2, approach.to());
        assertEquals(96, approach.radius());
        for (var point : List.of(join, village)) {
            assertTrue(Bounds.horizontalDistanceSquared(point.getX(), point.getZ(),
                    approach.center().getX(), approach.center().getZ()) <= 96L * 96L);
        }
        assertNull(ProfileSurfaceRepair.pinnedApproach(line, conflict, 95));
        assertNull(ProfileSurfaceRepair.pinnedApproach(line,
                new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT, 2, 2, 65, 63), 96),
                "桥面下界与村口同站时，继续用既有的换岸逻辑");
    }

    @Test
    void newMountainWitnessCanUseASmallerWindowWithoutCrossingThePreservedRoad() {
        var retained = new BlockPos(2061, 195, -1479);
        var join = new BlockPos(2062, 98, -1478);
        var village = new BlockPos(2089, 111, -1400);
        var line = List.of(retained, join, village);
        var conflict = new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT, 2, 1, 258, 249);
        var window = ProfileSurfaceRepair.pinnedApproach(line, conflict, 96);
        // 新日志里的位置更近，只需要 74 格半径，同一窗口可以复核两端。
        assertNotNull(window);
        assertEquals(74, window.radius());
        assertFalse(ProfileSurfaceRepair.touchesExterior(line, window, List.of(join, village)));
        assertTrue(ProfileSurfaceRepair.touchesExterior(line, window,
                List.of(join, retained.above(3), village)),
                "高度不同的同列也会压住保留的路幅");
    }

    @Test
    void boundedDryFoldSatisfiesThePinnedProfileInBothDirections() {
        var low = new BlockPos(0, 64, 0);
        var village = new BlockPos(4, 68, 0);
        var config = CoarseSurfacePreferenceTest.config();
        var shelf = List.of(low, new BlockPos(0, 64, 1), new BlockPos(0, 65, 2),
                new BlockPos(0, 65, 3), new BlockPos(1, 66, 3), new BlockPos(2, 66, 3),
                new BlockPos(3, 67, 3), new BlockPos(4, 67, 3), new BlockPos(4, 68, 2),
                new BlockPos(4, 68, 1), village);
        Map<Long, Integer> land = new LinkedHashMap<>();
        for (var station : shelf) land.put(Bounds.key(station.getX(), station.getZ()), station.getY());
        var field = new CoarseSurfacePreferenceTest.Field(
                (x, z) -> land.getOrDefault(Bounds.key(x, z), 60),
                (x, z) -> land.containsKey(Bounds.key(x, z)) ? 0 : 12);
        // 直线只有四个站距，最高能爬两格；唯一旱地沿折返台地绕到出口。
        assertEquals(66, ProfileFeasibility.upperEnvelope(new int[]{64, 68, 68, 68, 68}, 1, 1)[4]);
        assertNull(CoarseHeightAwarePlanner.findPinnedApproach(null, low, village, field, config, 4.0D, 4.0D));
        var uphill = CoarseHeightAwarePlanner.findPinnedApproach(null, low, village, field, config, 14.0D, 4.0D);
        assertNotNull(uphill);
        for (var ends : List.of(List.of(low, village), List.of(village, low))) {
            var result = CoarseHeightAwarePlanner.findPinnedApproach(null, ends.getFirst(), ends.getLast(),
                    field, config, 14.0D, 4.0D);
            assertNotNull(result, "有足够坡长的实际旱地可以接通高位村口");
            assertEquals(ends.getFirst(), result.getFirst());
            assertEquals(ends.getLast(), result.getLast());
            // 同一个定坡窗口反向接入时沿用同一条接坡，不能因网络边的顺序遗失候选。
            assertEquals(ends.getFirst().equals(low) ? uphill : uphill.reversed(), result);
            var rebuilt = net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps.rasterizeLocalRepair(result, 3);
            assertEquals(result.size(), rebuilt.size(), "逐格路径必须交成一份非空的实际施工站序");
            var accepted = rebuilt.stream().mapToInt(p -> p.middlePos().getY()).toArray();
            assertArrayEquals(accepted, ProfileFeasibility.upperEnvelope(accepted, 1, 1));
            assertEquals(result.size(), result.stream().map(p -> Bounds.key(p.getX(), p.getZ())).distinct().count());
            assertTrue(result.stream().allMatch(p -> land.containsKey(Bounds.key(p.getX(), p.getZ()))));
        }
    }

    @Test
    void diagonalClimbHasEnoughMeasuredLengthForEveryGradeStation() {
        // 旱地折返只有六条斜边。每条只算一站，但长度按 √2 格累计。
        var shelf = List.of(new BlockPos(8, 64, 0), new BlockPos(7, 64, 1), new BlockPos(8, 65, 2),
                new BlockPos(9, 65, 3), new BlockPos(10, 66, 2), new BlockPos(11, 66, 1), new BlockPos(10, 67, 0));
        Map<Long, Integer> land = new LinkedHashMap<>();
        for (var station : shelf) land.put(Bounds.key(station.getX(), station.getZ()), station.getY());
        var field = new CoarseSurfacePreferenceTest.Field(
                (x, z) -> land.getOrDefault(Bounds.key(x, z), 60),
                (x, z) -> land.containsKey(Bounds.key(x, z)) ? 0 : 12);
        var start = shelf.getFirst();
        var end = shelf.getLast();
        var config = CoarseSurfacePreferenceTest.config();
        double oldBudget = CoarseHeightAwarePlanner.surfaceLengthBudget(4.5D, 1.0D, 0.75D, 0.5D);
        assertNull(CoarseHeightAwarePlanner.findPinnedApproach(null, start, end, field, config, oldBudget, 1.5D));
        double budget = ProfileSurfaceRepair.pinnedApproachLengthBudget(4.5D, 3.0D, 0.75D, 0.5D);
        var result = CoarseHeightAwarePlanner.findPinnedApproach(null, start, end, field, config, budget, 1.5D);
        assertNotNull(result, "斜边的实际长度不能挤掉满足逐站坡限的路线");
        assertEquals(shelf.stream().map(p -> p.atY(0)).toList(), result.stream().map(p -> p.atY(0)).toList());
        assertEquals(end, result.getLast());
        assertEquals(6 * Math.sqrt(2), AccurateGradeRepairPlanner.routeLength(result), 0.001);
        assertEquals(9, ProfileSurfaceRepair.pinnedApproachLengthBudget(4.5D, 100, 100, 0.5D));
    }

    @Test
    void rejectedFirstApproachLeavesAnotherCandidateForTheSameWindow() {
        var start = new BlockPos(16, 64, 0);
        var end = new BlockPos(20, 68, 0);
        Map<Long, Integer> land = new LinkedHashMap<>();
        // 两条岸脊分别从不同方向接进村口。终验拒掉第一条后，剩下的队列仍有合法入口。
        for (int sign : new int[]{1, -1}) {
            for (var station : List.of(start, new BlockPos(16, 64, sign), new BlockPos(16, 65, 2 * sign),
                    new BlockPos(16, 65, 3 * sign), new BlockPos(17, 66, 3 * sign), new BlockPos(18, 66, 3 * sign),
                    new BlockPos(19, 67, 3 * sign), new BlockPos(20, 67, 3 * sign), new BlockPos(20, 68, 2 * sign),
                    new BlockPos(20, 68, sign), end)) {
                land.put(Bounds.key(station.getX(), station.getZ()), station.getY());
            }
        }
        var field = new CoarseSurfacePreferenceTest.Field(
                (x, z) -> land.getOrDefault(Bounds.key(x, z), 60),
                (x, z) -> land.containsKey(Bounds.key(x, z)) ? 0 : 12);
        var tried = new java.util.ArrayList<List<BlockPos>>();
        var result = CoarseHeightAwarePlanner.findPinnedApproach(null, start, end, field,
                CoarseSurfacePreferenceTest.config(), 14.0D, 4.0D, candidate -> {
                    tried.add(candidate);
                    return tried.size() > 1;
                });
        assertEquals(2, tried.size());
        assertNotEquals(tried.getFirst(), tried.getLast());
        assertEquals(tried.getLast(), result);
        assertEquals(start, result.getFirst());
        assertEquals(end, result.getLast());
        assertTrue(result.stream().allMatch(p -> land.containsKey(Bounds.key(p.getX(), p.getZ()))));
        tried.clear();
        assertNull(CoarseHeightAwarePlanner.findPinnedApproach(null, start, end, field,
                CoarseSurfacePreferenceTest.config(), 14.0D, 4.0D, candidate -> {
                    tried.add(candidate);
                    return false;
                }));
        assertEquals(3, tried.stream().distinct().count());
    }
}
