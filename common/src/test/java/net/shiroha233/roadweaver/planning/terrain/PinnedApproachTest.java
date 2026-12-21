package net.shiroha233.roadweaver.planning.terrain;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.core.constants.GradeCap;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.pathfinding.impl.CorridorBan;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileFeasibility;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileGradeWindow;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileSlopeLimits;
import net.shiroha233.roadweaver.pathlogic.structures.FootprintStructureFixture;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PinnedApproachTest {
    @Test void aFailedUphillSearchAlsoExpandsFromTheHighEndpoint() {
        var low = new BlockPos(0, 64, 0);
        var high = new BlockPos(8, 68, 0);
        var checked = new java.util.ArrayList<BlockPos>();
        var terrain = new net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField() {
            public int seaLevel() { return 63; }
            public int height(int x, int z) { return x == 0 ? 64 : 68; }
            public int oceanFloor(int x, int z) { return height(x, z); }
            public boolean contains(int x, int z) { return z == 0 && (x == 0 || x == 8); }
            public boolean isColumnWater(int x, int z) { checked.add(new BlockPos(x, height(x, z), z)); return false; }
            public boolean isNearWater(int x, int z, int distance) { return false; }
            public net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> biome(int x, int z) { return null; }
            public int step() { return 1; }
        };
        assertNull(CoarseHeightAwarePlanner.findPinnedApproach(null, low, high, terrain,
                CoarseSurfacePreferenceTest.config(), 128, 28));
        assertEquals(List.of(low, high, high, low), checked);
    }

    @Test
    void aSingleRadiusGradeDeficitAlreadyComparesMountainDetours() {
        var window = new ProfileSurfaceRepair.PinnedApproach(0, 20, new BlockPos(10, 100, 0), 96);
        int deficit = 96 / GradeCap.riseStations(GradeCap.current()) + 1;
        var conflict = new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT, 20, 0, 144, 144 - deficit);
        assertTrue(PinnedMountainDetour.missingRun(conflict) > window.radius());
        assertTrue(PinnedMountainDetour.missingRun(conflict) <= 2L * window.radius());
        assertTrue(window.needsMountainDetour(conflict));
        assertFalse(window.needsMountainDetour(new ProfileConflict(
                ProfileConflict.Reason.LOCKED_HEIGHT, 20, 0, 144, 143)));
    }

    @Test
    void remoteValleyKeepsHighEndInTheRepairWindowInBothDirections() {
        var path = java.util.stream.IntStream.rangeClosed(0, 320).mapToObj(x -> new BlockPos(x, 100, 0)).toList();
        for (boolean reverse : new boolean[]{false, true}) {
            var line = reverse ? path.reversed() : path;
            int high = reverse ? 0 : 320;
            var conflict = new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT, high, reverse ? 300 : 20, 235, 186);
            var window = ProfileSurfaceRepair.pinnedApproach(line, conflict, 96);
            assertNotNull(window);
            assertTrue(window.needsMountainDetour(conflict));
            assertEquals(96, window.radius());
            assertEquals(144, window.to() - window.from());
            assertEquals(high, reverse ? window.from() : window.to());
            assertEquals(272, window.center().getX());
        }
    }

    @Test
    void eitherLockedEndpointCanTriggerTheOppositeMountainApproach() {
        var path = java.util.stream.IntStream.rangeClosed(0, 320)
                .mapToObj(x -> new BlockPos(x, Math.min(144, 64 + x / 2), 0)).toList();
        for (boolean reverse : new boolean[]{false, true}) {
            var line = reverse ? path.reversed() : path;
            int highEnd = reverse ? 0 : line.size() - 1;
            int otherEnd = reverse ? line.size() - 1 : 0;
            var conflict = new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT,
                    highEnd, otherEnd, 144, 111);
            var window = ProfileSurfaceRepair.pinnedApproach(line, conflict, 96);
            assertNotNull(window);
            assertTrue(window.needsMountainDetour(conflict));
            assertTrue(ProfileSurfaceRepair.needsMountainDetour(line, conflict));
            assertEquals(highEnd, reverse ? window.from() : window.to());
            assertFalse(ProfileSurfaceRepair.needsMountainDetour(line, new ProfileConflict(
                    ProfileConflict.Reason.LOCKED_HEIGHT, highEnd, highEnd, 144, 111)));
        }
    }

    @Test
    void wholeBlockMountainSearchStartsOnlyAfterAllOrdinaryCandidatesFail() {
        var path = List.of(new BlockPos(0, 64, 0), new BlockPos(8, 76, 0), new BlockPos(16, 88, 0));
        var mountain = new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT, 0, 2, 160, 159);
        var attempted = new java.util.ArrayList<Integer>();
        assertTrue(ProfileSurfaceRepair.tryGradeModes(path, 1, mountain, 24, 1, perTwo -> {
            attempted.add(perTwo);
            return perTwo == 2;
        }));
        assertEquals(List.of(1, 2), attempted,
                "普通地表与洞内窗口都未接受后，才能用整格高山坡再比较同一组窗口");
        attempted.clear();
        assertTrue(ProfileSurfaceRepair.tryGradeModes(path, 1, mountain, 24, 1, perTwo -> {
            attempted.add(perTwo);
            return true;
        }));
        assertEquals(List.of(1), attempted, "普通方案能建时保持普通半格坡");
    }

    @Test
    void wholeBlockMountainSearchUsesTheTwelveBlockDeficitBoundary() {
        var path = List.of(new BlockPos(0, 64, 0), new BlockPos(8, 64, 0), new BlockPos(16, 64, 0));
        for (int deficit : new int[]{11, 12}) {
            var attempted = new java.util.ArrayList<Integer>();
            var conflict = new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT, 0, 2, 160, 160 - deficit);
            assertFalse(ProfileSurfaceRepair.tryGradeModes(path, 1, conflict, 24, 1, perTwo -> {
                attempted.add(perTwo);
                return false;
            }));
            assertEquals(deficit == 12 ? List.of(1, 2) : List.of(1), attempted,
                    "平缓窗口仍需至少12格正式爬升缺口才能追加整格候选");
        }
    }

    @Test
    void aMountainWindowCanUseWholeBlocksForSmallLockedAndSlopeConflicts() {
        for (var reason : List.of(ProfileConflict.Reason.LOCKED_HEIGHT, ProfileConflict.Reason.SLOPE_WINDOW)) {
            for (int relief : new int[]{11, 12}) {
                var path = List.of(new BlockPos(0, 64, 0), new BlockPos(8, 64, 0), new BlockPos(16, 64 + relief, 0));
                var conflict = new ProfileConflict(reason, 0, 2, 160, 159);
                var attempted = new java.util.ArrayList<Integer>();
                assertFalse(ProfileSurfaceRepair.tryGradeModes(path, 1, conflict, 24, 1, perTwo -> {
                    attempted.add(perTwo);
                    return false;
                }));
                assertEquals(relief == 12 ? List.of(1, 2) : List.of(1), attempted,
                        "高山局部落差达到12格时，小缺口和隔站坡限冲突也应比较整格走法");
            }
        }
    }

    @Test
    void ordinaryGapsAndNonGradeConflictsDoNotEnableWholeBlockSearch() {
        var path = List.of(new BlockPos(0, 64, 0), new BlockPos(8, 64, 0), new BlockPos(16, 64, 0));
        for (var reason : List.of(ProfileConflict.Reason.LOCKED_HEIGHT, ProfileConflict.Reason.COVER,
                ProfileConflict.Reason.SLOPE_WINDOW)) {
            var attempted = new java.util.ArrayList<Integer>();
            var conflict = new ProfileConflict(reason, 0, 2, 160, reason == ProfileConflict.Reason.COVER ? 140 : 159);
            assertFalse(ProfileSurfaceRepair.tryGradeModes(path, 1, conflict, 24, 1, perTwo -> {
                attempted.add(perTwo);
                return false;
            }));
            assertEquals(List.of(1), attempted);
        }
        var mountain = List.of(new BlockPos(0, 64, 0), new BlockPos(8, 76, 0), new BlockPos(16, 88, 0));
        var cover = new ProfileConflict(ProfileConflict.Reason.COVER, 0, 2, 160, 140);
        var coverAttempts = new java.util.ArrayList<Integer>();
        assertFalse(ProfileSurfaceRepair.tryGradeModes(mountain, 1, cover, 24, 1, perTwo -> {
            coverAttempts.add(perTwo);
            return false;
        }));
        assertEquals(List.of(1), coverAttempts, "高山覆土冲突仍须按正式覆土约束解决");
        for (int configured : new int[]{-1, 0, 2, 3}) {
            var attempted = new java.util.ArrayList<Integer>();
            assertFalse(ProfileSurfaceRepair.tryGradeModes(path, 1, new ProfileConflict(
                    ProfileConflict.Reason.LOCKED_HEIGHT, 0, 2, 160, 140), 24, configured, perTwo -> {
                        attempted.add(perTwo);
                        return false;
                    }));
            assertEquals(List.of(configured), attempted, "非普通半格配置不能隐式替换玩家坡限");
        }
        var attempted = new java.util.ArrayList<Integer>();
        assertFalse(ProfileSurfaceRepair.tryGradeModes(path, 1, new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT,
                0, 2, Integer.MAX_VALUE, Integer.MIN_VALUE), 24, 1, perTwo -> {
                    attempted.add(perTwo);
                    return false;
                }));
        assertEquals(List.of(1, 2), attempted, "高差判断须用long，极端高度不应溢出为负缺口");
    }

    @Test
    void aDistantMountainDoesNotEnableWholeBlocksInTheFlatRepairWindow() {
        var path = List.of(new BlockPos(0, 64, 0), new BlockPos(8, 64, 0), new BlockPos(16, 64, 0),
                new BlockPos(256, 200, 0), new BlockPos(8, 200, 0));
        for (var reason : List.of(ProfileConflict.Reason.LOCKED_HEIGHT, ProfileConflict.Reason.SLOPE_WINDOW)) {
            var attempted = new java.util.ArrayList<Integer>();
            assertFalse(ProfileSurfaceRepair.tryGradeModes(path, 1,
                    new ProfileConflict(reason, 0, 2, 160, 159), 24, 1, perTwo -> {
                        attempted.add(perTwo);
                        return false;
                    }));
            assertEquals(List.of(1), attempted, "只看当前连续圆窗，远山及出圈后的其他路腿不能放宽普通坡");
        }
    }

    @Test
    void aCircleRepairKeepsTheWholeContiguousFoldInsteadOfAnArcLengthSlice() {
        var line = new java.util.ArrayList<BlockPos>();
        line.add(new BlockPos(-14, 64, 0));
        line.add(new BlockPos(-10, 64, 0));
        for (int i = 0; i < 16; i++) line.add(new BlockPos((i & 1) == 0 ? -8 : 8, 64 + i, 8));
        line.add(new BlockPos(10, 80, 0));
        line.add(new BlockPos(14, 80, 0));
        line.add(new BlockPos(0, 80, 0));
        var center = new BlockPos(0, 64, 0);
        assertEquals(1, ProfileSurfaceRepair.circleContextBoundary(line, 9, center, 12, -1),
                "盘山在圆内绕出的路程不应提前截断仍需一起重排的前段");
        assertEquals(line.size() - 3, ProfileSurfaceRepair.circleContextBoundary(line, 9, center, 12, 1),
                "遇到首个出圆点才停止，不能跳到后来再次入圆的独立路腿");
    }

    @Test
    void pinnedClimbReservesTheSustainedGradeRunEvenAtNearEndpoints() {
        double baseline = 221.08326112068522;
        double oldCap = baseline * 1.05;
        int run = GradeCap.riseStations(GradeCap.current());
        for (int perTwo : new int[]{1, 2}) {
            assertTrue(SearchBudgetPolicy.profileLengthBudget(oldCap, baseline, 62, perTwo) >= 62 * run);
            assertTrue(SearchBudgetPolicy.profileLengthBudget(240, 40, 60, perTwo) >= 60 * run);
        }
        assertEquals(oldCap, SearchBudgetPolicy.profileLengthBudget(oldCap, baseline, 0, 1));
        assertEquals(oldCap, SearchBudgetPolicy.profileLengthBudget(oldCap, baseline, 62, -1));
    }

    @Test
    void slopeWindowCanIdentifyAPinnedEndpointBeforeTheRetryCenterIsKnown() {
        var village = new BlockPos(2544, 198, -13104);
        var join = new BlockPos(2543, 186, -13076);
        var far = join.south(14);
        var line = List.of(village, join, far);
        var slope = new ProfileConflict(ProfileConflict.Reason.SLOPE_WINDOW, 0, 1, 198, 189);
        assertNotNull(ProfileSurfaceRepair.pinnedApproach(line, slope, 100));
        assertFalse(slope.allowsUnitRepair());
        assertTrue(slope.atRepairCenter(village.below()).prefersPinnedGrade(village, far));
        assertFalse(slope.atRepairCenter(join).prefersPinnedGrade(village, far));
        var shallow = new ProfileConflict(ProfileConflict.Reason.SLOPE_WINDOW, 0, 1, 198, 196, village);
        assertTrue(shallow.allowsUnitRepair());
        assertFalse(shallow.prefersPinnedGrade(village, far));
        assertNull(ProfileSurfaceRepair.pinnedApproach(line,
                new ProfileConflict(ProfileConflict.Reason.SLOPE_WINDOW, 0, 1, 198, 198), 100));
    }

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
        assertFalse(ProfileSurfaceRepair.touchesExterior(line, window,
                List.of(join, retained.above(20), village)),
                "净空足够的另一层应进入全幅复验，不能只凭同列提前淘汰");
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
        double budget = ProfileSurfaceRepair.pinnedApproachLengthBudget(4.5D, 3.0D, 0.75D, 0.5D, 4);
        var result = CoarseHeightAwarePlanner.findPinnedApproach(null, start, end, field, config, budget, 1.5D);
        assertNotNull(result, "斜边的实际长度不能挤掉满足逐站坡限的路线");
        assertEquals(shelf.stream().map(p -> p.atY(0)).toList(), result.stream().map(p -> p.atY(0)).toList());
        assertEquals(end, result.getLast());
        assertEquals(6 * Math.sqrt(2), AccurateGradeRepairPlanner.routeLength(result), 0.001);
        assertTrue(ProfileSurfaceRepair.pinnedApproachLengthBudget(40, 60, 53, 0.5D, 52) >=
                60 * GradeCap.riseStations(GradeCap.current()));
    }

    @Test
    void closeBanksCanReachTheHeadOfADryValleyInBothDirections() {
        // 两岸只隔14格，谷底比低岸低18格。三格宽路面需要绕到谷头才能平缓接上村口。
        var field = new CoarseSurfacePreferenceTest.Field((x, z) -> {
            if (x >= 25 && x <= 29 && z < 10) return 64;
            if (x >= 23 && x <= 31 && z < 13) return 81;
            if (x < 25) return 82 + Math.clamp(z / 7, 0, 2);
            if (x > 29) return 87 - Math.clamp(z / 7, 0, 2);
            return 85;
        }, false);
        var low = new BlockPos(20, 82, 0);
        var village = new BlockPos(34, 87, 0);
        var line = List.of(low.north(), low, village);
        var config = CoarseSurfacePreferenceTest.config();
        var snapshot = FootprintStructureFixture.snapshot(null);
        for (var path : List.of(line, line.reversed())) {
            var conflict = new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT, path.indexOf(village), 1, 87, 84);
            var window = ProfileSurfaceRepair.pinnedApproach(path, conflict, 96);
            assertNotNull(window);
            var start = path.get(window.from());
            var end = path.get(window.to());
            double budget = ProfileSurfaceRepair.pinnedApproachLengthBudget(14, 5, 3, 0.5D, window.radius());
            var result = FootprintStructureFixture.withSnapshot(snapshot, () ->
                    CoarseHeightAwarePlanner.findPinnedApproach(null, start, end, field, config, budget, 6,
                            route -> fitsValleyApproach(route, field)));
            assertNotNull(result, "原线两倍路程仍够不到谷头，应允许用已采样圆窗内的绕路");
            assertEquals(start, result.getFirst());
            assertEquals(end, result.getLast());
            assertTrue(AccurateGradeRepairPlanner.routeLength(result) > 28);
            assertTrue(result.stream().allMatch(p -> Bounds.horizontalDistanceSquared(p.getX(), p.getZ(),
                    window.center().getX(), window.center().getZ()) <= (long) window.radius() * window.radius()));
        }
    }

    private static boolean fitsValleyApproach(List<BlockPos> route, CoarseSurfacePreferenceTest.Field field) {
        int[] ground = route.stream().mapToInt(p -> field.height(p.getX(), p.getZ())).toArray();
        int[] floor = Arrays.stream(ground).map(y -> y - 5).toArray();
        int[] ceiling = Arrays.stream(ground).map(y -> y + 2).toArray();
        floor[0] = ceiling[0] = route.getFirst().getY();
        int last = route.size() - 1;
        floor[last] = ceiling[last] = route.getLast().getY();
        var grade = ProfileGradeWindow.from(route, null, null, GradeCap.Mode.LOOSE);
        var profile = new ProfileSlopeLimits(route.size(), 1, 1, null, grade).project(ground, floor, ceiling);
        if (profile.isEmpty()) return false;
        int[] heights = profile.get();
        var segments = PathMetricsOps.rasterizeLocalRepair(route, 3);
        for (int i = 0; i < segments.size(); i++) {
            for (var column : segments.get(i).positions()) {
                if (Math.abs(field.height(column.getX(), column.getZ()) - heights[i]) > 5) return false;
            }
        }
        var road = new RoadData(3, 0, List.of(), List.of(), segments, List.of(), Arrays.stream(heights).boxed().toList(),
                RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
        return RoadDataValidator.validateForPublication(road).valid();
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

    @Test
    void rejectedShortBranchDoesNotHideTheLongBranchWithTheSameExit() {
        var start = new BlockPos(10, 64, 0);
        var end = new BlockPos(40, 64, 0);
        var field = new CoarseSurfacePreferenceTest.Field((x, z) -> 64, (x, z) -> {
            // 南北两支在出口前共用长直段。只比较汇合后的高程和方向会丢掉远侧路线。
            boolean sharedExit = x >= 30 && x <= 40 && z == 0;
            boolean branches = x >= 10 && x <= 30 && z >= -7 && z <= 1
                    && (x == 10 || x == 30 || z == 1 || z == -7);
            return sharedExit || branches ? 0 : 12;
        });
        var config = CoarseSurfacePreferenceTest.config();
        var first = CoarseHeightAwarePlanner.findPinnedApproach(null, start, end, field, config, 48, 0);
        assertNotNull(first);
        assertTrue(first.contains(new BlockPos(25, 64, 1)));
        var tried = new java.util.ArrayList<List<BlockPos>>();
        var accepted = CoarseHeightAwarePlanner.findPinnedApproach(null, start, end, field, config, 48, 0, candidate -> {
            tried.add(candidate);
            return candidate.contains(new BlockPos(25, 64, -7));
        });
        assertEquals(2, tried.size(), "远侧路线要先于只改末端几格的候选送验");
        assertEquals(first, tried.getFirst());
        assertNotNull(accepted);
        assertEquals(first.subList(first.size() - 8, first.size()),
                accepted.subList(accepted.size() - 8, accepted.size()));
    }

    @Test
    void highApproachStaysOutsideItsVillageAndKeepsExistingBans() {
        var existingBox = new BoundingBox(30, 60, 1, 35, 90, 10);
        var village = new BoundingBox(18, 60, 1, 26, 70, 4);
        var inherited = CoarseSurfacePreferenceTest.config();
        inherited.setCorridorBan(CorridorBan.villageBoxes(existingBox, null));
        var start = new BlockPos(16, 120, 0);
        var end = new BlockPos(20, 124, 0);
        Map<Long, Integer> land = new LinkedHashMap<>();
        for (int sign : new int[]{1, -1}) {
            // 两条山脊高度均超过村盒上界。搜索仍应在水平投影中从盒外接近村口。
            for (var point : List.of(start, new BlockPos(16, 120, sign), new BlockPos(16, 121, 2 * sign),
                    new BlockPos(16, 121, 3 * sign), new BlockPos(17, 122, 3 * sign), new BlockPos(18, 122, 3 * sign),
                    new BlockPos(19, 123, 3 * sign), new BlockPos(20, 123, 3 * sign), new BlockPos(20, 124, 2 * sign),
                    new BlockPos(20, 124, sign), end)) {
                land.put(Bounds.key(point.getX(), point.getZ()), point.getY());
            }
        }
        var field = new CoarseSurfacePreferenceTest.Field(
                (x, z) -> land.getOrDefault(Bounds.key(x, z), 60),
                (x, z) -> land.containsKey(Bounds.key(x, z)) ? 0 : 12);
        var config = RawPathSearch.withVillageCorridorBan(inherited, village);
        assertTrue(config.corridorBan().blocks(32, 2));
        assertFalse(inherited.corridorBan().blocks(20, 2));
        var result = CoarseHeightAwarePlanner.findPinnedApproach(null, start, end, field, config, 14, 4);
        assertNotNull(result);
        assertEquals(end, result.getLast());
        assertTrue(result.stream().anyMatch(p -> p.getZ() < -1));
        assertTrue(result.stream().noneMatch(p -> p.getZ() > 0));
        // 只留会穿回村庄的一侧时，走廊限制必须使候选直接失败。
        var wrongSide = new CoarseSurfacePreferenceTest.Field(
                (x, z) -> field.height(x, z), (x, z) -> z < 0 || field.isColumnWater(x, z) ? 12 : 0);
        assertNotNull(CoarseHeightAwarePlanner.findPinnedApproach(null, start, end, wrongSide, inherited, 14, 4));
        assertNull(CoarseHeightAwarePlanner.findPinnedApproach(null, start, end, wrongSide, config, 14, 4));
    }
}
