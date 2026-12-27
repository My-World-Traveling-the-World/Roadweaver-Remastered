/* 文件职责：用独立最短路和精确 DP 对拍包络，防止修复器把无解窗口称为成功。 */
package net.shiroha233.roadweaver.pathlogic.profile;

import java.util.Random;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ProfileFeasibilityTest {
    @Test void mountainApproachReducesReversalsWithinItsOwnDryLeg() {
        int[] profile = {72, 71, 70, 71, 70, 69, 68, 68, 68, 69, 69, 70};
        int[] lower = profile.clone(), upper = profile.clone();
        for (int i = 1; i < profile.length - 1; i++) {
            lower[i]--;
            upper[i]++;
        }
        lower[4] = upper[4] = 70;
        boolean[] allowed = new boolean[profile.length - 2];
        java.util.Arrays.fill(allowed, 0, 6, true);
        var slopes = new ProfileSlopeLimits(profile.length, 1, 1, allowed, null);
        int[] smooth = slopes.smoothApproach(profile, lower, upper, allowed, 7);
        assertTrue(ProfileFeasibility.variation(smooth) < ProfileFeasibility.variation(profile));
        assertEquals(70, smooth[4]);
        assertEquals(72, smooth[0]);
        for (int i = 7; i < profile.length; i++) assertEquals(profile[i], smooth[i]);
        for (int i = 0; i < profile.length; i++) {
            assertTrue(smooth[i] >= lower[i] && smooth[i] <= upper[i]);
            if (i > 0) assertTrue(Math.abs(smooth[i] - smooth[i - 1]) <= 1);
        }
    }

    @Test void envelopeMatchesAllPairsShortestPathsIncludingTighterSkipEdges() {
        var random = new Random(20261121);
        for (int trial = 0; trial < 500; trial++) {
            int n = 1 + random.nextInt(14), step = random.nextInt(5), two = random.nextInt(7) - 1;
            var upper = random.ints(n, -20, 40).toArray();
            var distance = new int[n][n];
            for (int i = 0; i < n; i++) for (int j = 0; j < n; j++) {
                int d = Math.abs(i - j);
                int one = two >= 0 ? Math.min(step, two) : step;
                distance[i][j] = d == 0 ? 0 : d == 1 ? one : d == 2 && two >= 0 ? two : 10000;
            }
            for (int k = 0; k < n; k++) for (int i = 0; i < n; i++) for (int j = 0; j < n; j++)
                distance[i][j] = Math.min(distance[i][j], distance[i][k] + distance[k][j]);
            var expected = upper.clone();
            for (int i = 0; i < n; i++) for (int j = 0; j < n; j++)
                expected[i] = Math.min(expected[i], upper[j] + distance[i][j]);
            assertArrayEquals(expected, ProfileFeasibility.upperEnvelope(upper, step, two),
                    "独立最短路对拍 trial=" + trial);
            assertArrayEquals(expected, new ProfileSlopeLimits(n, step, two, null, null).upperEnvelope(upper),
                    "坡限图只将能压低邻站的起点入队 trial=" + trial);
        }
    }

    @Test void projectedWindowsAgreeWithExactDpAboutFeasibility() {
        var random = new Random(8831);
        int feasible = 0, infeasible = 0;
        for (int trial = 0; trial < 500; trial++) {
            int n = 2 + random.nextInt(8), step = random.nextInt(4), two = random.nextInt(6) - 1;
            var lower = random.ints(n, 0, 8).toArray();
            var upper = lower.clone();
            for (int i = 0; i < n; i++) upper[i] += random.nextInt(6);
            var terrain = random.ints(n, 0, 14).toArray();
            var expected = ProfileDpSolver.solve(new ProfileDpSolver.Problem(lower, upper, null, step, null, two));
            var actual = ProfileFeasibility.project(terrain, lower, upper, step, two);
            assertEquals(expected.isPresent(), actual.isPresent(), "窗口可行性对拍 trial=" + trial);
            if (actual.isEmpty()) { infeasible++; continue; }
            feasible++;
            var h = actual.orElseThrow();
            for (int i = 0; i < n; i++) {
                assertTrue(h[i] >= lower[i] && h[i] <= upper[i]);
                if (i > 0) assertTrue(Math.abs(h[i] - h[i - 1]) <= step);
                if (i > 1 && two >= 0) assertTrue(Math.abs(h[i] - h[i - 2]) <= two);
            }
        }
        assertTrue(feasible > 20 && infeasible > 20, "两侧分支都必须真实覆盖");
    }

    @Test void fallbackRejectsImpossibleTerrainInsteadOfReturningHeightJumps() {
        assertThrows(IllegalArgumentException.class, () -> ProfileFallback.terrainFollowing(
                new int[]{64, 140}, 5, 4, 1, 1, null, null, 8, null));
    }

    @Test void coverAndPinConflictCannotBeHiddenByReopeningTheWindow() {
        assertThrows(IllegalArgumentException.class, () -> ProfileFallback.terrainFollowing(
                new int[]{80, 80, 80}, 5, 4, 1, 1, new int[]{-1, 80, -1},
                new boolean[]{false, true, false}, 8, null));
    }

    @Test void gradeWindowsMeasureHorizontalDistanceAcrossAllThreeModes() {
        var modes = net.shiroha233.roadweaver.core.constants.GradeCap.Mode.values();
        int[] runs = {10, 8, 7};
        for (int m = 0; m < modes.length; m++) {
            for (int[] delta : new int[][]{{1, 0}, {1, 1}, {2, 0}, {8, 0}}) {
                var centers = java.util.stream.IntStream.range(0, 25)
                        .mapToObj(i -> new net.minecraft.core.BlockPos(i * delta[0], i % 2 == 0 ? -100 : 200,
                                i * delta[1])).toList();
                var window = ProfileGradeWindow.from(centers, null, null, modes[m]);
                int stations = (int) Math.ceil(runs[m] / Math.hypot(delta[0], delta[1]));
                for (int i = 0; i < centers.size(); i++) {
                    int expected = i + stations < centers.size() ? i + stations : -1;
                    assertEquals(expected, window.endStations()[i]);
                    if (expected >= 0) assertEquals((int) Math.floor(stations * Math.hypot(delta[0], delta[1]) / runs[m]),
                            window.maxRises()[i]);
                }
                window.endStations()[0] = -1;
                assertEquals(stations, window.endStations()[0], "冻结的长坡窗口不暴露可写数组");
            }
        }
    }

    @Test void bridgeAndShortCrossingStationsSplitSurfaceGradeWindows() {
        var centers = java.util.stream.IntStream.range(0, 41)
                .mapToObj(i -> new net.minecraft.core.BlockPos(i, 64, 0)).toList();
        var crossing = new boolean[centers.size()];
        java.util.Arrays.fill(crossing, 10, 13, true);
        crossing[35] = true;
        int[] decks = new int[centers.size()];
        java.util.Arrays.fill(decks, Integer.MIN_VALUE);
        decks[25] = 65;
        var window = ProfileGradeWindow.from(centers, crossing, decks,
                net.shiroha233.roadweaver.core.constants.GradeCap.Mode.LOOSE);
        int[] ends = window.endStations();
        assertEquals(7, ends[0]);
        assertEquals(-1, ends[3]);
        assertEquals(-1, ends[12]);
        assertEquals(20, ends[13]);
        assertEquals(-1, ends[18]);
        assertEquals(33, ends[26]);
        assertEquals(-1, ends[28]);
    }

    @Test void bridgeExitSpreadsTwoNearbyStepsWhenTheBankHasRoom() {
        int[] heights = {67, 67, 67, 67, 67, 67, 67, 67, 68, 68, 68, 69, 69, 69, 69, 69, 69};
        var limits = bridgeExitLimits(heights.length);
        int[] lower = heights.clone();
        java.util.Arrays.fill(lower, 8, heights.length - 1, 67);
        int[] result = limits.project(heights, lower, heights).orElseThrow();
        assertEquals(67, result[7], "桥面不能降低");
        assertEquals(69, result[16], "远岸锁高不能移动");
        for (int i = 7; i < result.length; i++) {
            assertTrue(Math.abs(result[i] - result[i - 7]) <= 1, "桥头七格内出现连续抬升，站号 " + i);
        }
    }

    @Test void tightBridgeExitKeepsAReachableDeckWhenTheGentleRampDoesNotFit() {
        int[] fixed = {67, 67, 67, 67, 67, 67, 67, 67, 68, 68, 68, 69, 69, 69, 69, 69, 69};
        var limits = bridgeExitLimits(fixed.length);
        assertArrayEquals(fixed, limits.project(fixed, fixed, fixed).orElseThrow());
        assertArrayEquals(fixed, limits.upperEnvelope(fixed), "桥头偏好不能制造锁高冲突");
    }

    private static ProfileSlopeLimits bridgeExitLimits(int size) {
        var centers = java.util.stream.IntStream.range(0, size)
                .mapToObj(i -> new net.minecraft.core.BlockPos(i, 67, 0)).toList();
        boolean[] bridge = new boolean[size];
        java.util.Arrays.fill(bridge, 1, 8, true);
        var window = ProfileGradeWindow.from(centers, bridge, null,
                net.shiroha233.roadweaver.core.constants.GradeCap.Mode.LOOSE);
        return new ProfileSlopeLimits(size, 1, 1, null, window);
    }

    @Test void longGradeEnvelopeMatchesIndependentAllPairsShortestPaths() {
        var random = new Random(20261210);
        for (int trial = 0; trial < 400; trial++) {
            int n = 2 + random.nextInt(18), step = random.nextInt(4), two = random.nextInt(6) - 1;
            var upper = random.ints(n, -20, 40).toArray();
            var ends = new int[n];
            var rises = new int[n];
            java.util.Arrays.fill(ends, -1);
            var whole = new boolean[n - 2];
            for (int i = 0; i < whole.length; i++) whole[i] = random.nextInt(5) == 0;
            var distance = new int[n][n];
            for (int i = 0; i < n; i++) {
                java.util.Arrays.fill(distance[i], 10000);
                distance[i][i] = 0;
                if (i > 0) distance[i][i - 1] = distance[i - 1][i] = two < 0 ? step : Math.min(step, two);
                if (i > 1 && two >= 0) distance[i][i - 2] = distance[i - 2][i] = whole[i - 2] ? 2 : two;
            }
            for (int i = 0; i + 1 < n; i++) {
                ends[i] = i + 1 + random.nextInt(n - i - 1);
                rises[i] = random.nextInt(3);
                boolean permitted = false;
                for (int p = 0; p < whole.length; p++) {
                    if (whole[p] && p + 2 > i && p < ends[i]) permitted = true;
                }
                if (!permitted) distance[i][ends[i]] = distance[ends[i]][i] = Math.min(distance[i][ends[i]], rises[i]);
            }
            for (int k = 0; k < n; k++) for (int i = 0; i < n; i++) for (int j = 0; j < n; j++)
                distance[i][j] = Math.min(distance[i][j], distance[i][k] + distance[k][j]);
            var expected = upper.clone();
            for (int i = 0; i < n; i++) for (int j = 0; j < n; j++)
                expected[i] = Math.min(expected[i], upper[j] + distance[i][j]);
            var limits = new ProfileSlopeLimits(n, step, two, whole, new ProfileGradeWindow(ends, rises));
            var actual = limits.upperEnvelope(upper);
            assertArrayEquals(expected, actual, "长坡最短路对拍 trial=" + trial);
            for (int i = 0; i < n; i++) {
                int limiter = limits.limitingStation(i, upper, actual[i]);
                assertEquals(actual[i], upper[limiter] + distance[i][limiter], "失败定位必须来自同一约束图");
            }
        }
    }

    @Test void longGradeProjectionAgreesWithExhaustiveHeightEnumeration() {
        var random = new Random(13579);
        var centers = java.util.stream.IntStream.range(0, 6)
                .mapToObj(i -> new net.minecraft.core.BlockPos(i * 2, 64, 0)).toList();
        var window = ProfileGradeWindow.from(centers, null, null,
                net.shiroha233.roadweaver.core.constants.GradeCap.Mode.LOOSE);
        int feasible = 0, infeasible = 0;
        for (int trial = 0; trial < 300; trial++) {
            var lower = random.ints(6, -1, 3).toArray();
            var upper = lower.clone();
            for (int i = 0; i < upper.length; i++) upper[i] += random.nextInt(3);
            var preferred = random.ints(6, -3, 6).toArray();
            boolean expected = enumerate(lower, upper, new int[6], 0, window);
            var limits = new ProfileSlopeLimits(6, 1, 1, null, window);
            var actual = limits.project(preferred, lower, upper);
            assertEquals(expected, actual.isPresent(), "穷举可行性对拍 trial=" + trial);
            if (actual.isEmpty()) { infeasible++; continue; }
            feasible++;
            var profile = actual.orElseThrow();
            assertArrayEquals(profile, limits.upperEnvelope(profile));
            for (int i = 0; i < profile.length; i++) assertTrue(profile[i] >= lower[i] && profile[i] <= upper[i]);
        }
        assertTrue(feasible > 20 && infeasible > 20);
    }

    private static boolean enumerate(int[] lower, int[] upper, int[] profile, int station, ProfileGradeWindow window) {
        if (station == profile.length) return true;
        int[] ends = window.endStations(), rises = window.maxRises();
        for (int height = lower[station]; height <= upper[station]; height++) {
            if (station > 0 && Math.abs(height - profile[station - 1]) > 1
                    || station > 1 && Math.abs(height - profile[station - 2]) > 1) continue;
            boolean valid = true;
            for (int i = 0; i < station; i++) {
                if (ends[i] == station && Math.abs(height - profile[i]) > rises[i]) valid = false;
            }
            for (var edge : window.extraEdges()) {
                if (edge.end() == station && Math.abs(height - profile[edge.start()]) > edge.rise()) valid = false;
            }
            if (!valid) continue;
            profile[station] = height;
            if (enumerate(lower, upper, profile, station + 1, window)) return true;
        }
        return false;
    }

    @Test void longGradeCanFillTowardLockedEndpointsWithoutMovingThem() {
        int[] lower = new int[15], upper = new int[15], preferred = new int[15];
        java.util.Arrays.fill(lower, 64);
        java.util.Arrays.fill(upper, 66);
        java.util.Arrays.fill(preferred, 64);
        upper[0] = 64;
        lower[14] = 66;
        var centers = java.util.stream.IntStream.range(0, 15)
                .mapToObj(i -> new net.minecraft.core.BlockPos(i, 64, 0)).toList();
        var window = ProfileGradeWindow.from(centers, null, null,
                net.shiroha233.roadweaver.core.constants.GradeCap.Mode.LOOSE);
        var limits = new ProfileSlopeLimits(15, 1, 1, null, window);
        var result = limits.project(preferred, lower, upper).orElseThrow();
        assertEquals(64, result[0]);
        assertEquals(65, result[7]);
        assertEquals(66, result[14]);
        for (int i = 0; i < result.length; i++) assertTrue(result[i] >= 64 && result[i] <= 66);
        lower[14] = upper[14] = 67;
        assertTrue(limits.project(preferred, lower, upper).isEmpty(), "固定端点跨度不足应给出真实无解");
    }

    @Test void wholeStepPermissionOnlyExemptsIntersectingLongWindows() {
        int[] ground = new int[31];
        for (int i = 0; i < ground.length; i++) ground[i] = Math.min(3, Math.max(0, i - 3));
        var centers = java.util.stream.IntStream.range(0, ground.length)
                .mapToObj(i -> new net.minecraft.core.BlockPos(i, ground[i], 0)).toList();
        var window = ProfileGradeWindow.from(centers, null, null,
                net.shiroha233.roadweaver.core.constants.GradeCap.Mode.LOOSE);
        var whole = new boolean[ground.length - 2];
        whole[3] = whole[4] = true;
        var limits = new ProfileSlopeLimits(ground.length, 1, 1, whole, window);
        assertArrayEquals(ground, limits.project(ground, ground, ground).orElseThrow());
        for (int i = 21; i < ground.length; i++) ground[i] += Math.min(3, i - 20);
        assertTrue(limits.project(ground, ground, ground).isEmpty(), "前段许可不能放开后段普通长坡");
    }

    @Test void variableAdjacentLimitsAndExtraWindowsMatchIndependentShortestPaths() {
        var random = new Random(75221);
        for (int trial = 0; trial < 200; trial++) {
            int n = 2 + random.nextInt(14);
            int[] adjacent = random.ints(n, 0, 15).toArray();
            int[] upper = random.ints(n, -30, 50).toArray();
            int[] ends = new int[n], rises = new int[n];
            java.util.Arrays.fill(ends, -1);
            var extra = new java.util.ArrayList<ProfileGradeWindow.Edge>();
            int[][] distance = new int[n][n];
            for (int i = 0; i < n; i++) {
                java.util.Arrays.fill(distance[i], 10000);
                distance[i][i] = 0;
                if (i > 0) distance[i][i - 1] = distance[i - 1][i] = adjacent[i];
            }
            for (int start = 0; start + 1 < n; start++) {
                int end = start + 1 + random.nextInt(n - start - 1), rise = random.nextInt(6);
                extra.add(new ProfileGradeWindow.Edge(start, end, rise));
                distance[start][end] = distance[end][start] = Math.min(distance[start][end], rise);
            }
            for (int k = 0; k < n; k++) for (int i = 0; i < n; i++) for (int j = 0; j < n; j++)
                distance[i][j] = Math.min(distance[i][j], distance[i][k] + distance[k][j]);
            int[] expected = upper.clone();
            for (int i = 0; i < n; i++) for (int j = 0; j < n; j++)
                expected[i] = Math.min(expected[i], upper[j] + distance[i][j]);
            var limits = new ProfileSlopeLimits(adjacent, new ProfileGradeWindow(ends, rises, extra));
            assertArrayEquals(expected, limits.upperEnvelope(upper), "可变边长对拍 trial=" + trial);
        }
    }

    @Test void extraWindowsHonorWaterFloorsWholeStepPermissionsAndImmutableInputs() {
        var centers = java.util.stream.IntStream.range(0, 22)
                .mapToObj(i -> new net.minecraft.core.BlockPos(i * 2, 64, 0)).toList();
        var crossing = new boolean[centers.size()];
        crossing[5] = crossing[6] = true;
        int[] floor = new int[centers.size()];
        java.util.Arrays.fill(floor, Integer.MIN_VALUE);
        floor[14] = -30;
        var waterWindow = ProfileGradeWindow.from(centers, crossing, floor,
                net.shiroha233.roadweaver.core.constants.GradeCap.Mode.LOOSE);
        assertFalse(waterWindow.extraEdges().isEmpty());
        for (var edge : waterWindow.extraEdges()) for (int i = edge.start(); i <= edge.end(); i++) {
            assertFalse(crossing[i]);
            assertEquals(Integer.MIN_VALUE, floor[i], "海底地板与跨越一样截断附加窗口");
        }
        int[] ends = {-1, -1, -1, -1, -1, -1, -1};
        int[] rises = new int[ends.length];
        var extra = new java.util.ArrayList<ProfileGradeWindow.Edge>();
        extra.add(new ProfileGradeWindow.Edge(0, 4, 1));
        var window = new ProfileGradeWindow(ends, rises, extra);
        extra.clear();
        assertEquals(1, window.extraEdges().size());
        assertThrows(UnsupportedOperationException.class, () -> window.extraEdges().clear());
        int[] source = {0, 0, 1, 1, 2, 2, 2};
        assertEquals(1, new ProfileSlopeLimits(source.length, 1, 1, null, window).upperEnvelope(source)[4]);
        boolean[] whole = {false, true, false, false, false};
        assertArrayEquals(source, new ProfileSlopeLimits(source.length, 1, 1, whole, window).upperEnvelope(source),
                "明确整格许可同样豁免相交的附加长坡边");
        assertTrue(new ProfileGradeWindow(ends, rises).extraEdges().isEmpty());
        assertTrue(new ProfileGradeWindow(ends, rises, null).extraEdges().isEmpty());
    }

    @Test void plateauChecksLongEdgesAtBothEndsWithoutBlockingDistantRepairs() {
        int[] ends = {4, -1, -1, -1, -1, -1, -1, -1};
        var window = new ProfileGradeWindow(ends, new int[]{1, 0, 0, 0, 0, 0, 0, 0});
        var slopes = new ProfileSlopeLimits(8, 1, 1, null, window);
        int[] profile = {70, 71, 71, 72, 71, 72, 71, 72};
        assertFalse(slopes.allowsPlateau(profile, 4, 5, 72));
        assertFalse(slopes.allowsPlateau(profile, 0, 2, 69));
        assertTrue(slopes.allowsPlateau(profile, 6, 7, 72));
    }

    @Test void sparseLongEdgesKeepTheirActualDistanceAllowance() {
        var mode = net.shiroha233.roadweaver.core.constants.GradeCap.Mode.LOOSE;
        var window = ProfileGradeWindow.fromDistances(new double[]{0, 100, 200}, null, null, mode);
        assertArrayEquals(new int[]{1, 2, -1}, window.endStations());
        assertArrayEquals(new int[]{14, 14, 0}, window.maxRises());
        assertTrue(window.extraEdges().isEmpty(), "百格稀疏边不能被施工单位站的括点约束压成一格");
        int[] source = {0, 10, 20};
        assertArrayEquals(source, new ProfileSlopeLimits(new int[]{0, 14, 14}, window).upperEnvelope(source));
    }

    @Test void projectionDoesNotRepeatTheRiseRequiredByOneLockedPeak() {
        for (int base : new int[]{-20, 0, 64}) {
            int[] preferred = new int[29], lower = new int[29], upper = new int[29];
            java.util.Arrays.fill(preferred, base);
            java.util.Arrays.fill(lower, base);
            java.util.Arrays.fill(upper, base + 2);
            upper[0] = upper[28] = base;
            lower[14] = base + 2;
            var limits = unitLimits(preferred.length, null, null);
            var result = limits.project(preferred, lower, upper).orElseThrow();
            assertEquals(4, variation(result), "一个两格高点只需一次上坡和一次下坡");
            assertEquals(base, result[0]);
            assertEquals(base + 2, result[14]);
            assertEquals(base, result[28]);
            assertHardLimits(result, lower, upper, limits);
        }
    }

    @Test void projectionDoesNotRepeatTheDescentRequiredByOneLockedValley() {
        int[] preferred = new int[29], lower = new int[29], upper = new int[29];
        java.util.Arrays.fill(lower, -2);
        lower[0] = lower[28] = 0;
        upper[14] = -2;
        var limits = unitLimits(preferred.length, null, null);
        var result = limits.project(preferred, lower, upper).orElseThrow();
        assertEquals(4, variation(result), "一个两格低点只需一次下坡和一次上坡");
        assertEquals(0, result[0]);
        assertEquals(-2, result[14]);
        assertEquals(0, result[28]);
        assertHardLimits(result, lower, upper, limits);
    }

    @Test void flatteningDistantPeaksDoesNotHideRipplesAroundALockedValley() {
        int[] preferred = new int[85], lower = new int[85], upper = new int[85];
        java.util.Arrays.fill(lower, -4);
        lower[0] = lower[84] = 0;
        upper[42] = -4;
        // 起点附近的高地被上界压平，全路累计起伏下降仍可能掩盖远处的周期反坡。
        for (int i = 1; i < 10; i += 2) preferred[i] = 4;
        var limits = unitLimits(preferred.length, null, null);
        var result = limits.project(preferred, lower, upper).orElseThrow();
        assertEquals(8, variation(result), "四格深的低点只需一次下坡和一次上坡");
        assertHardLimits(result, lower, upper, limits);
    }

    @Test void reliefKeepsAnAlreadyFeasiblePreferredProfileExactly() {
        int[] preferred = new int[81], lower = new int[81], upper = new int[81];
        for (int i = 0; i < preferred.length; i++) {
            preferred[i] = 64 + Math.min(i, 80 - i) / 8;
            lower[i] = 60;
            upper[i] = 74;
        }
        lower[0] = upper[0] = preferred[0];
        lower[80] = upper[80] = preferred[80];
        var result = unitLimits(preferred.length, null, null).project(preferred, lower, upper).orElseThrow();
        assertArrayEquals(preferred, result, "原偏好合规时保留坡道与峰谷的位置");
    }

    @Test void reliefRetainsEndpointsBridgeFloorTunnelCoverAndSeabedCeiling() {
        int[] preferred = new int[85], lower = new int[85], upper = new int[85], floor = new int[85];
        java.util.Arrays.fill(preferred, 64);
        java.util.Arrays.fill(lower, 64);
        java.util.Arrays.fill(upper, 70);
        java.util.Arrays.fill(floor, Integer.MIN_VALUE);
        lower[0] = upper[0] = lower[84] = upper[84] = 64;
        var crossing = new boolean[85];
        java.util.Arrays.fill(crossing, 40, 45, true);
        lower[42] = 69;
        upper[14] = 65;
        floor[64] = lower[64] = 65;
        upper[64] = 65;
        var limits = unitLimits(preferred.length, crossing, floor);
        var result = limits.project(preferred, lower, upper).orElseThrow();
        assertEquals(10, variation(result), "桥面所需五格爬升只往返一次");
        assertEquals(64, result[0]);
        assertEquals(64, result[84]);
        assertEquals(69, result[42]);
        assertEquals(65, result[64]);
        assertHardLimits(result, lower, upper, limits);
    }

    @Test void interruptedReliefStopsWithoutClearingTheCancellationFlag() {
        int[] preferred = new int[29], lower = new int[29], upper = new int[29];
        java.util.Arrays.fill(upper, 2);
        upper[0] = upper[28] = 0;
        lower[14] = 2;
        var limits = unitLimits(preferred.length, null, null);
        int[] calls = {0};
        try {
            assertThrows(java.util.concurrent.CancellationException.class, () -> ProfileFeasibility.project(
                    preferred, lower, upper, values -> {
                        int[] result = limits.upperEnvelope(values);
                        if (++calls[0] == 3) Thread.currentThread().interrupt();
                        return result;
                    }));
            assertTrue(Thread.currentThread().isInterrupted(), "取消标记应交回外层任务处理");
        } finally {
            Thread.interrupted();
        }
    }

    @Test void reliefKeepsRandomHardWindowsFeasibleDeterministicAndUnmodified() {
        var random = new Random(20261211);
        for (int trial = 0; trial < 120; trial++) {
            int n = 29 + random.nextInt(120);
            int[] preferred = new int[n], lower = new int[n], upper = new int[n];
            for (int i = 0; i < n; i++) {
                int feasible = 64 + Math.min(i, n - i - 1) / 10;
                preferred[i] = 64;
                lower[i] = feasible - random.nextInt(4);
                upper[i] = feasible + random.nextInt(4);
            }
            lower[0] = upper[0] = lower[n - 1] = upper[n - 1] = 64;
            var limits = unitLimits(n, null, null);
            int[] originalPreferred = preferred.clone(), originalLower = lower.clone(), originalUpper = upper.clone();
            var result = limits.project(preferred, lower, upper).orElseThrow();
            assertHardLimits(result, lower, upper, limits);
            assertArrayEquals(result, limits.project(preferred, lower, upper).orElseThrow());
            assertArrayEquals(originalPreferred, preferred);
            assertArrayEquals(originalLower, lower);
            assertArrayEquals(originalUpper, upper);
        }
    }

    private static ProfileSlopeLimits unitLimits(int size, boolean[] crossing, int[] floor) {
        var centers = java.util.stream.IntStream.range(0, size)
                .mapToObj(i -> new net.minecraft.core.BlockPos(i, 64, 0)).toList();
        var window = ProfileGradeWindow.from(centers, crossing, floor,
                net.shiroha233.roadweaver.core.constants.GradeCap.Mode.LOOSE);
        return new ProfileSlopeLimits(size, 1, 1, null, window);
    }

    private static void assertHardLimits(int[] profile, int[] lower, int[] upper, ProfileSlopeLimits limits) {
        assertArrayEquals(profile, limits.upperEnvelope(profile), "全部原坡限边仍需成立");
        for (int i = 0; i < profile.length; i++) {
            assertTrue(lower[i] <= profile[i] && profile[i] <= upper[i], "硬高程窗口 station=" + i);
        }
    }

    private static long variation(int[] profile) {
        long result = 0;
        for (int i = 1; i < profile.length; i++) result += Math.abs((long) profile[i] - profile[i - 1]);
        return result;
    }
}
