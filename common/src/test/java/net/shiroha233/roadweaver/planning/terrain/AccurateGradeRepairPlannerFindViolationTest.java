package net.shiroha233.roadweaver.planning.terrain;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ConfigService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 用逐起点扫描对照首处纵坡冲突，并验证多窗口修复的拼接、限额和取消行为。
 */
final class AccurateGradeRepairPlannerFindViolationTest {
    @Test
    void siblingFoldCandidatesReuseTheParentPathBufferAndReplaceItsEndpoint() {
        var root = new AccurateGradeRepairPlanner.Node(0, 64, 0, -1, 0.0D, 0.0D, 0, 0.0D, null);
        var parent = new AccurateGradeRepairPlanner.Node(1, 64, 0, 0, 1.0D, 1.0D, 0, 1.0D, root);
        var buffer = new LocalRouteSearch.FoldCandidatePathBuffer(true);
        var first = buffer.update(parent, 2, 65, 0);
        var modes = buffer.tunnelModes();
        assertEquals(List.of(new BlockPos(0, 64, 0), new BlockPos(1, 64, 0), new BlockPos(2, 65, 0)), first);
        assertArrayEquals(new boolean[]{true, true, true}, modes);

        var sibling = buffer.update(parent, 2, 63, 1);
        assertTrue(first == sibling);
        assertTrue(modes == buffer.tunnelModes());
        assertEquals(new BlockPos(2, 63, 1), sibling.getLast());
        assertEquals(3, sibling.size());

        var child = new AccurateGradeRepairPlanner.Node(2, 64, 0, 0, 2.0D, 2.0D, 0, 2.0D, parent);
        var nextParent = buffer.update(child, 3, 64, 1);
        assertFalse(sibling == nextParent);
        assertEquals(List.of(new BlockPos(0, 64, 0), new BlockPos(1, 64, 0),
                new BlockPos(2, 64, 0), new BlockPos(3, 64, 1)), nextParent);
        assertArrayEquals(new boolean[]{true, true, true, true}, buffer.tunnelModes());
    }

    @Test void localSearchDistributesBothElevatedAndBuriedApproaches() {
        var measured = java.util.stream.IntStream.rangeClosed(0, 56).mapToObj(i -> new BlockPos(i, 64, 0)).toList();
        for (int start : List.of(60, 68)) {
            var anchors = List.of(measured.getFirst().atY(start), measured.getLast());
            var joined = AccurateGradeRepairPlanner.joinWindow(anchors, measured);
            assertNotNull(joined);
            assertEquals(anchors.getFirst(), joined.getFirst());
            assertEquals(anchors.getLast(), joined.getLast());
            for (int i = 7; i < joined.size(); i++) {
                assertTrue(Math.abs(joined.get(i).getY() - joined.get(i - 7).getY()) <= 1);
            }
        }
    }

    @Test
    void parallelRepairUsesSubmittedLimitsAndReleasesTheWorkerAfterCancellation() throws Exception {
        var planning = ConfigService.get().planning();
        double grade = planning.maxGradeFraction();
        int depth = planning.tunnelDepthBlocks();
        var settings = ConfigService.captureRouteSettings();
        try (var pool = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            planning.setMaxGradeFraction(grade == 0.3 ? 0.5 : 0.3);
            planning.setTunnelDepthBlocks(depth + 1);
            pool.submit(() -> {
                assertThrows(CancellationException.class, () -> {
                    try (var scope = ConfigService.useRouteSettings(settings)) {
                        assertEquals(grade, CoarseHeightAwarePlanner.maxGradeFraction());
                        assertEquals(depth, AccurateGradeRepairPlanner.tunnelDepthBlocks());
                        throw new CancellationException();
                    }
                });
            }).get();
            assertEquals(depth + 1, pool.submit(AccurateGradeRepairPlanner::tunnelDepthBlocks).get());
        } finally {
            planning.setMaxGradeFraction(grade);
            planning.setTunnelDepthBlocks(depth);
        }
    }

    @Test
    void overlappingDetourIsReplannedAgainstTheUpdatedPath() {
        // 第一个窗口覆盖 3～36，第二个覆盖 25～58。后窗若在重叠处多绕两站，
        // 先改后窗再按原索引替换前窗，就会把第 36 站接回第 35 站。
        var input = roadWithCliffs(20, 42, 90, 140);
        var repaired = AccurateGradeRepairPlanner.repairWindows(input, null, 16, window -> {
            List<BlockPos> candidate = new ArrayList<>();
            for (BlockPos pos : window.original()) {
                if (pos.getX() == 30 && pos.getZ() == 0 && window.violation().end() == 42) {
                    candidate.add(new BlockPos(29, 64, 1));
                    candidate.add(new BlockPos(30, 64, 1));
                }
                candidate.add(new BlockPos(pos.getX(), 64, pos.getZ()));
            }
            return CompletableFuture.completedFuture(candidate);
        });
        var expected = roadWithCliffs();
        expected.addAll(30, List.of(new BlockPos(29, 64, 1), new BlockPos(30, 64, 1)));
        assertEquals(expected.size(), repaired.size());
        for (int i = 0; i < expected.size(); i++) assertEquals(expected.get(i), repaired.get(i), "站 " + i);
    }

    @Test
    void failedFirstWindowDoesNotBlockItsNeighbour() {
        var repaired = AccurateGradeRepairPlanner.repairWindows(roadWithCliffs(20, 42), null, 16,
                window -> CompletableFuture.completedFuture(window.violation().end() == 20
                        ? null : window.original().stream().map(pos -> pos.atY(64)).toList()));
        assertEquals(roadWithCliffs(20), repaired);
    }

    @Test
    void failedWindowStillAllowsRepairOfAStepOrRampAcrossItsLastStation() {
        // 前窗到第 36 站截止。后坡可能是 36→37 的陡阶，也可能仅在跨界的十二格内超限。
        for (boolean ramp : new boolean[]{false, true}) {
            var input = roadWithCliffs(20);
            for (int i = 37; i < input.size(); i++) {
                input.set(i, input.get(i).atY(ramp && i == 37 ? 70 : 76));
            }
            var repaired = AccurateGradeRepairPlanner.repairWindows(input, null, 16, window -> {
                if (window.violation().end() == 20) return CompletableFuture.completedFuture(null);
                assertEquals(ramp ? 26 : 36, window.violation().start());
                assertEquals(ramp ? 38 : 37, window.violation().end());
                return CompletableFuture.completedFuture(StructureRepair.forceSmoothHeightWindow(window.original()));
            });
            // 长坡窗口从第 10 站开始，能顺带修好首个尖峰。单阶的窗口从第 20 站开始。
            if (ramp) assertNull(AccurateGradeRepairPlanner.findFirstViolation(repaired));
            else assertEquals(input.get(20), repaired.get(20));
            assertNull(AccurateGradeRepairPlanner.findFirstViolation(repaired.subList(21, repaired.size())));
        }
    }

    @Test
    void resampledHeightsKeepTheOriginalJoinsAfterADetourChangesStationCount() {
        var input = roadWithCliffs(12, 60, 100, 150);
        var repaired = AccurateGradeRepairPlanner.repairWindows(input, null, 16, window -> {
            var route = new ArrayList<>(window.original().stream().map(pos -> pos.atY(80)).toList());
            if (window.startIndex() == 0) {
                route.addAll(10, List.of(new BlockPos(9, 80, 1), new BlockPos(10, 80, 1)));
            }
            return CompletableFuture.completedFuture(route);
        });
        assertEquals(input.size() + 2, repaired.size());
        for (int x : new int[]{0, 28, 43, 76, 83, 116, 133, 160}) {
            assertEquals(input.get(x), repaired.get(x == 0 ? 0 : x + 2), "接点 " + x);
        }
        for (int i = 1; i < repaired.size(); i++) {
            assertTrue(Math.abs(repaired.get(i).getY() - repaired.get(i - 1).getY()) <= 1, "接坡 " + i);
        }
        assertNull(AccurateGradeRepairPlanner.findFirstViolation(repaired));
    }

    @Test
    void shorteningTheFirstDetourDoesNotMoveTheNextWindowOntoItsNeighbour() {
        var input = roadWithCliffs(20, 64, 105);
        input.addAll(12, List.of(new BlockPos(11, 64, 1), new BlockPos(12, 64, 1)));
        var repaired = AccurateGradeRepairPlanner.repairWindows(input, null, 16, window -> {
            var candidate = window.original().stream().filter(p -> p.getZ() == 0)
                    .map(p -> p.atY(64)).toList();
            return CompletableFuture.completedFuture(candidate);
        });
        assertEquals(roadWithCliffs(), repaired);
    }

    @Test
    void longerFirstWindowShiftsLaterWindowsAndLeavesFifthCliffForNextPass() {
        var input = roadWithCliffs(12, 47, 82, 117, 152);
        var repaired = AccurateGradeRepairPlanner.repairWindows(input, null, 16, window -> {
            var candidate = new ArrayList<>(window.original().stream().map(pos -> pos.atY(64)).toList());
            if (window.startIndex() == 0) {
                candidate.addAll(10, List.of(new BlockPos(9, 64, 1), new BlockPos(10, 64, 1)));
            }
            return CompletableFuture.completedFuture(candidate);
        });
        var expected = roadWithCliffs(152);
        expected.addAll(10, List.of(new BlockPos(9, 64, 1), new BlockPos(10, 64, 1)));
        assertEquals(expected, repaired);
    }

    @Test
    void independentWindowsAreSubmittedTogetherAndCancelledTogether() {
        var pending = new CompletableFuture<List<BlockPos>>();
        var cancelled = new CompletableFuture<List<BlockPos>>();
        cancelled.cancel(true);
        assertThrows(CancellationException.class, () -> AccurateGradeRepairPlanner.repairWindows(
                roadWithCliffs(20, 90), null, 16, window -> window.violation().end() == 20 ? cancelled : pending));
        assertTrue(pending.isCancelled());
    }

    private static List<BlockPos> roadWithCliffs(int... cliffs) {
        List<BlockPos> path = new ArrayList<>();
        for (int x = 0; x <= 160; x++) path.add(new BlockPos(x, 64, 0));
        for (int cliff : cliffs) path.set(cliff, new BlockPos(cliff, 80, 0));
        return path;
    }

    @Test void snapshotBudgetCoversMeasuredBackgroundWorkAndKeepsTheExistingCeiling() {
        var planning = ConfigService.get().planning();
        int previous = planning.samplingInFlightTimeoutMs();
        try {
            planning.setSamplingInFlightTimeoutMs(3000);
            assertEquals(90_000, planning.structureSnapshotWaitTimeoutMs(), "正常后台快照实测约 63 秒，默认须留出余量");
            for (int sampling : new int[]{12000, 30000}) {
                planning.setSamplingInFlightTimeoutMs(sampling);
                assertEquals(120_000, planning.structureSnapshotWaitTimeoutMs(), "不能凭错误的服务端同步等待继续放大上限");
                assertEquals(planning.structureSnapshotWaitTimeoutMs(), AccurateGradeRepairPlanner.snapshotWaitTimeoutMs());
            }
        } finally {
            planning.setSamplingInFlightTimeoutMs(previous);
        }
    }

    private static final int LOCAL_WINDOW_BLOCKS = 12;
    private static final int LOCAL_WINDOW_RISE = 10;

    /**
     * 参考实现与生产实现共用同一个阈值来源（{@code localWindowRise()} 读配置），
     * 这里显式钉住配置值，避免配置默认值变化让两边悄悄分叉。
     */
    @BeforeEach
    void pinWindowRise() {
        ConfigService.get().planning().setHeightTunnelThresholdBlocks(LOCAL_WINDOW_RISE);
    }

    /** 旧实现的等价参考版（直接按 start 逐段累加）。 */
    private static AccurateGradeRepairPlanner.Violation reference(List<BlockPos> path) {
        if (path == null || path.size() < 2) return null;
        for (int i = 1; i < path.size(); i++) {
            BlockPos previous = path.get(i - 1);
            BlockPos current = path.get(i);
            double length = Math.hypot(current.getX() - previous.getX(), current.getZ() - previous.getZ());
            int rise = Math.abs(current.getY() - previous.getY());
            if (length > 0.001D && rise > LOCAL_WINDOW_RISE) {
                return new AccurateGradeRepairPlanner.Violation(i - 1, i, rise, length);
            }
        }
        for (int start = 0; start < path.size() - 2; start++) {
            double length = 0.0D;
            for (int end = start + 1; end < path.size(); end++) {
                length += Math.hypot(path.get(end).getX() - path.get(end - 1).getX(),
                        path.get(end).getZ() - path.get(end - 1).getZ());
                if (length + 0.001D < LOCAL_WINDOW_BLOCKS) continue;
                int rise = Math.abs(path.get(end).getY() - path.get(start).getY());
                if (rise > LOCAL_WINDOW_RISE) {
                    return new AccurateGradeRepairPlanner.Violation(start, end, rise, length);
                }
                break;
            }
        }
        return null;
    }

    private static void assertSame(String label, List<BlockPos> path) {
        AccurateGradeRepairPlanner.Violation expected = reference(path);
        AccurateGradeRepairPlanner.Violation actual = AccurateGradeRepairPlanner.findFirstViolation(path);
        if (expected == null) {
            assertNull(actual, label + ": expected no violation");
            return;
        }
        assertNotNull(actual, label + ": expected a violation");
        assertEquals(expected.start(), actual.start(), label + ": start");
        assertEquals(expected.end(), actual.end(), label + ": end");
        assertEquals(expected.rise(), actual.rise(), label + ": rise");
        assertEquals(expected.length(), actual.length(), 1.0E-9D, label + ": length");
    }

    @Test
    void adjacentStepViolationIsDetectedFirst() {
        List<BlockPos> path = List.of(
                new BlockPos(0, 64, 0),
                new BlockPos(1, 64, 0),
                new BlockPos(2, 80, 0),
                new BlockPos(3, 80, 0));
        assertSame("adjacent-step", path);
    }

    @Test
    void longWindowViolationMatchesReference() {
        List<BlockPos> path = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            path.add(new BlockPos(i, 64 + (i >= 20 ? 14 : 0), 0));
        }
        assertSame("long-window", path);
    }

    @Test
    void gentleSlopeHasNoViolation() {
        List<BlockPos> path = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            path.add(new BlockPos(i, 64 + i / 8, 0));
        }
        assertSame("gentle-slope", path);
    }

    @Test
    void shortPathAndEmptyPathAreSafe() {
        assertNull(AccurateGradeRepairPlanner.findFirstViolation(null));
        assertNull(AccurateGradeRepairPlanner.findFirstViolation(List.of()));
        assertNull(AccurateGradeRepairPlanner.findFirstViolation(List.of(new BlockPos(0, 64, 0))));
        assertNull(AccurateGradeRepairPlanner.findFirstViolation(
                List.of(new BlockPos(0, 64, 0), new BlockPos(1, 64, 0))));
    }

    @Test
    void randomPathsMatchReferenceExactly() {
        Random random = new Random(20260909L);
        for (int round = 0; round < 400; round++) {
            int size = 3 + random.nextInt(80);
            List<BlockPos> path = new ArrayList<>(size);
            int x = 0;
            int z = 0;
            int y = 64 + random.nextInt(30);
            for (int i = 0; i < size; i++) {
                x += random.nextInt(3);
                z += random.nextInt(3);
                y += random.nextInt(21) - 10;
                path.add(new BlockPos(x, y, z));
            }
            assertSame("random-round-" + round, path);
        }
    }

    @Test
    void manySmallStepsMatchReference() {
        // 大量 1 格步长：窗口内元素多，专测滑窗边界与队列淘汰。
        Random random = new Random(424242L);
        for (int round = 0; round < 200; round++) {
            int size = 20 + random.nextInt(60);
            List<BlockPos> path = new ArrayList<>(size);
            int y = 70 + random.nextInt(10);
            for (int i = 0; i < size; i++) {
                y += random.nextInt(5) - 2;
                path.add(new BlockPos(i, y, 0));
            }
            assertSame("small-steps-" + round, path);
        }
    }
}
