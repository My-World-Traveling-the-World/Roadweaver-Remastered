package net.shiroha233.roadweaver.core.constants;

import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.sub.PlanningConfig;
import net.shiroha233.roadweaver.config.sub.RoadGenerationConfig;
import net.shiroha233.roadweaver.pathlogic.grade.RoadGradePlanner;
import net.shiroha233.roadweaver.pathlogic.grade.SlopeContinuityEnforcer;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileGradeWindow;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileSlopeLimits;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 0.9.061：最大坡度三档。
 *
 * <p>三件事必须钉死：①{@code roadweaver.gradeCap} 的解析（四个输入 + 非法回落）；
 * ②纯函数 {@link GradeCap#maxRise} 的取整方向与边界（短窗口只会更严，绝不因浮点放宽）；
 * ③窗口约束真的把一条 1 格/站的坡道压成「每 N 站抬 1 格」的台阶，
 * 而不是「配置里写着 12.5%、实际还是 50%」。</p>
 */
final class GradeCapTest {

    private static final String PROPERTY = RoadConstants.GRADE_CAP_PROPERTY;

    @AfterEach
    void clearProperty() {
        System.clearProperty(PROPERTY);
    }

    @Test
    void surfaceScreenUsesTheSameHorizontalRunAsTheFinalWindow() {
        System.setProperty(PROPERTY, "loose");
        int[] heights = {64, 64, 64, 64, 64, 65};
        for (int step : new int[]{1, 2, 8}) {
            var centers = IntStream.range(0, heights.length)
                    .mapToObj(i -> new BlockPos(i * step, heights[i], i)).toList();
            var result = RoadGradePlanner.stabilizeSurfaceProfile(heights, heights, heights,
                    new boolean[heights.length], new RoadGenerationConfig(), PlanningConfig.TerrainProfileMode.AUTO,
                    SlopeContinuityEnforcer.stationSpacing(centers));
            assertArrayEquals(heights, result, "实际里程足够时应保留末站一格升高");
        }
        int[] axial = RoadGradePlanner.stabilizeSurfaceProfile(heights, heights, heights,
                new boolean[heights.length], true, 1);
        assertEquals(64, axial[5], "轴向五格仍未达到七格起步里程");
    }

    @Test
    void threeTiersResolveAndIllegalValuesFallBackToTheDefault() {
        assertEquals(GradeCap.Mode.TIGHT, GradeCap.resolve("tight"), "tight");
        assertEquals(GradeCap.Mode.NORMAL, GradeCap.resolve("normal"), "normal");
        assertEquals(GradeCap.Mode.LOOSE, GradeCap.resolve("loose"), "loose");
        assertEquals(GradeCap.Mode.TIGHT, GradeCap.resolve("  TIGHT  "), "trim + 大小写不敏感");
        // 0.9.062（③）：默认档从 normal(12.5%) 改成 loose(14.29%)。这里钉的语义仍然是
        // 「非法输入回落 DEFAULT_MODE」，只是把期望值从写死的 normal 换成 DEFAULT_MODE ——
        // 否则每次动默认档都要改四处，而且会看不出哪一条是"回退语义"、哪一条是"默认档本身"。
        assertEquals(GradeCap.Mode.LOOSE, GradeCap.DEFAULT_MODE, "0.9.062 起默认档必须是 loose");
        assertEquals(GradeCap.DEFAULT_MODE, GradeCap.resolve("bogus"), "非法值回落 DEFAULT_MODE");
        assertEquals(GradeCap.DEFAULT_MODE, GradeCap.resolve(""), "空串回落 DEFAULT_MODE");
        assertEquals(GradeCap.DEFAULT_MODE, GradeCap.resolve("   "), "空白回落 DEFAULT_MODE");
        assertEquals(GradeCap.DEFAULT_MODE, GradeCap.resolve(null), "null 回落 DEFAULT_MODE");
        assertEquals(10, GradeCap.riseStations(GradeCap.Mode.TIGHT));
        assertEquals(8, GradeCap.riseStations(GradeCap.Mode.NORMAL));
        assertEquals(7, GradeCap.riseStations(GradeCap.Mode.LOOSE));
        assertEquals(1, GradeCap.riseBlocks(GradeCap.Mode.NORMAL), "三档都是每 N 站抬 1 格");
    }

    @Test
    void currentReadsTheRuntimePropertyAndFallsBackToTheDefault() {
        System.clearProperty(PROPERTY);
        assertEquals(GradeCap.Mode.LOOSE, GradeCap.current(), "没设属性时是 loose（0.9.062 起的默认档）");
        System.setProperty(PROPERTY, "loose");
        assertEquals(GradeCap.Mode.LOOSE, GradeCap.current(), "运行时可切到 loose");
        System.setProperty(PROPERTY, "tight");
        assertEquals(GradeCap.Mode.TIGHT, GradeCap.current(), "运行时可切到 tight");
        System.setProperty(PROPERTY, "12.5%");
        assertEquals(GradeCap.DEFAULT_MODE, GradeCap.current(), "非法值一律回落 DEFAULT_MODE");
    }

    @Test
    void maxRiseIsAFloorOfTheWindowAndNeverRoundsUp() {
        // 用户点名的三个边界
        assertEquals(1, GradeCap.maxRise(10.0D, GradeCap.Mode.TIGHT), "10 格 @tight = 1 格");
        assertEquals(1, GradeCap.maxRise(10.0D, GradeCap.Mode.NORMAL), "10 格 @normal = 1 格");
        assertEquals(2, GradeCap.maxRise(20.0D, GradeCap.Mode.NORMAL), "20 格 @normal = 2 格");
        // 窗口边界：差一点点就不许抬
        assertEquals(1, GradeCap.maxRise(8.0D, GradeCap.Mode.NORMAL), "正好 8 格 = 1 格");
        assertEquals(0, GradeCap.maxRise(7.999D, GradeCap.Mode.NORMAL), "7.999 格仍然 0 格");
        assertEquals(1, GradeCap.maxRise(7.0D, GradeCap.Mode.LOOSE), "正好 7 格 @loose = 1 格");
        assertEquals(0, GradeCap.maxRise(6.999D, GradeCap.Mode.LOOSE), "6.999 格 @loose = 0 格");
        // 更长距离线性放大
        assertEquals(8, GradeCap.maxRise(80.0D, GradeCap.Mode.TIGHT), "80 格 @tight = 8 格");
        assertEquals(10, GradeCap.maxRise(80.0D, GradeCap.Mode.NORMAL), "80 格 @normal = 10 格");
        // 退化输入
        assertEquals(0, GradeCap.maxRise(0.0D, GradeCap.Mode.NORMAL));
        assertEquals(0, GradeCap.maxRise(-5.0D, GradeCap.Mode.NORMAL), "负距离不产生爬升额度");
        assertEquals(0, GradeCap.maxRise(Double.NaN, GradeCap.Mode.NORMAL), "NaN 不产生爬升额度");
    }

    @Test
    void gradePercentMatchesTheTier() {
        assertEquals(10.0D, GradeCap.gradePercent(GradeCap.Mode.TIGHT), 1e-9);
        assertEquals(12.5D, GradeCap.gradePercent(GradeCap.Mode.NORMAL), 1e-9);
        assertEquals(100.0D / 7.0D, GradeCap.gradePercent(GradeCap.Mode.LOOSE), 1e-9);
        assertEquals(1.0D, GradeCap.stationSpacing(GradeCap.Mode.NORMAL), 1e-9,
                "实测站距是 1.0 格/站（PathPostProcessor.extractCenters）");
    }

    @Test
    void theWindowConstraintStaircasesAOneBlockPerStationRamp() {
        int stations = 40;
        int[] ramp = new int[stations];
        for (int i = 0; i < stations; i++) ramp[i] = i;   // 每站抬 1 格 = 100%
        int[] before = ramp.clone();

        int[] capped = RoadGradePlanner.enforceGradeCap(
                ramp, null, null, null, GradeCap.Mode.NORMAL);

        assertArrayEquals(before, ramp, "约束函数不许改输入数组");
        for (int i = 0; i < stations; i++) {
            assertEquals(i / 8, capped[i],
                    "每 8 站才允许抬 1 格，站 " + i + " 应在第 " + (i / 8) + " 级台阶上");
        }
        // 逐窗口直接复核：任意 8 站窗口内的抬升都不超过 1 格
        for (int start = 0; start + 8 < stations; start++) {
            assertTrue(capped[start + 8] - capped[start] <= 1,
                    "窗口 " + start + ".." + (start + 8) + " 抬了 "
                            + (capped[start + 8] - capped[start]) + " 格");
        }
    }

    @Test
    void aProfileInsideTheCapIsLeftUntouched() {
        int[] flat = new int[40];
        java.util.Arrays.fill(flat, 64);
        assertArrayEquals(flat, RoadGradePlanner.enforceGradeCap(
                flat, null, null, null, GradeCap.Mode.TIGHT), "平路一个站都不该动");

        int[] gentle = new int[40];
        for (int i = 0; i < gentle.length; i++) gentle[i] = 64 + i / 10;   // 每 10 站 1 格
        assertArrayEquals(gentle, RoadGradePlanner.enforceGradeCap(
                gentle, null, null, null, GradeCap.Mode.TIGHT), "正好在 tight 档内的坡不该被压");
    }

    @Test
    void flatMileageCannotAccumulateSeveralStepsInsideTheNextWindow() {
        int[] rising = new int[]{0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 2};
        int[] falling = IntStream.range(0, rising.length).map(i -> rising[rising.length - 1 - i]).toArray();
        for (int[] source : List.of(rising, falling)) {
            int[] original = source.clone();
            int[] capped = RoadGradePlanner.enforceGradeCap(source, null, null, null, GradeCap.Mode.LOOSE);
            assertArrayEquals(original, source, "长窗修复保留调用方输入");
            assertTrue(maximumWindowRise(capped, null, 7) <= 1.0D + 1e-9D,
                    "先前平路不能给后续七格短坡积攒多级台阶");
        }
    }

    @Test
    void theWindowUsesHorizontalMileageInsteadOfTheNumberOfSamples() {
        int[] source = new int[]{0, 0, 0, 0, 0, 0, 1, 1, 2};
        double[] spacing = new double[source.length];
        Arrays.fill(spacing, 2.0D);
        int[] capped = RoadGradePlanner.enforceGradeCap(source, null, null, spacing, GradeCap.Mode.LOOSE);
        assertTrue(maximumWindowRise(capped, spacing, 7) <= 1.0D + 1e-9D,
                "七格真实里程内只能升降一格，采样站距不能积攒额外额度");
    }

    @Test
    void sharedWindowsIncludeCrestsBeforeTheirFarBracket() {
        int[] heights = new int[]{0, 1, 1, 2, 1, 1};
        var centers = IntStream.range(0, heights.length).mapToObj(i -> new BlockPos(i * 2, 0, 0)).toList();
        var window = ProfileGradeWindow.from(centers, null, null, GradeCap.Mode.LOOSE);
        int[] projected = new ProfileSlopeLimits(heights.length, 1, 1, null, window).upperEnvelope(heights);
        double[] spacing = new double[heights.length];
        Arrays.fill(spacing, 2.0D);
        assertTrue(maximumWindowRise(projected, spacing, 7) <= 1.0D + 1e-9D,
                "七格边界落在回落边内部时，远括点低于峰顶仍须限制窗口升高");
    }

    @Test
    void sharedWindowsIncludeInterpolatedDiagonalEdgesInBothDirections() {
        int[] heights = new int[]{0, 1, 1, 1, 2, 1};
        var centers = IntStream.range(0, heights.length).mapToObj(i -> new BlockPos(i, 0, i)).toList();
        var window = ProfileGradeWindow.from(centers, null, null, GradeCap.Mode.LOOSE);
        int[] projected = new ProfileSlopeLimits(heights.length, 1, 1, null, window).upperEnvelope(heights);
        double[] spacing = new double[heights.length];
        Arrays.fill(spacing, Math.sqrt(2.0D));
        assertTrue(maximumWindowRise(projected, spacing, 7) <= 1.0D + 1e-9D,
                "单位对角站的七格窗口按边内插值核对两个方向");
    }

    @Test
    void protectedRunsAndFixedHeightsRetainTheirOriginalContract() {
        int[] source = IntStream.range(0, 45).toArray();
        boolean[] protectedStations = new boolean[source.length];
        Arrays.fill(protectedStations, 15, 18, true);
        int[] result = RoadGradePlanner.enforceGradeCap(
                source, protectedStations, null, null, GradeCap.Mode.LOOSE);
        for (int i = 15; i < 18; i++) assertEquals(source[i], result[i], "跨越本体保持原高程");
        assertTrue(maximumWindowRise(Arrays.copyOfRange(result, 0, 15), null, 7) <= 1);
        assertTrue(maximumWindowRise(Arrays.copyOfRange(result, 18, 45), null, 7) <= 1);
        boolean[] fixed = new boolean[source.length];
        fixed[7] = fixed[44] = true;
        int[] pinned = RoadGradePlanner.enforceGradeCap(source, protectedStations, fixed, null, GradeCap.Mode.LOOSE);
        assertEquals(source[7], pinned[7], "只降候选不能代替最终投影改写固定高程");
        assertEquals(source[44], pinned[44]);
        for (int i = 0; i < source.length; i++) assertTrue(pinned[i] <= source[i]);
    }

    @Test
    void invalidOrMissingSpacingKeepsUnitFallbackAndIntegerBoundsStaySafe() {
        int[] source = IntStream.range(0, 35).map(i -> i == 0 ? Integer.MIN_VALUE : Integer.MAX_VALUE).toArray();
        double[] invalidSpacing = {0, Double.NaN, Double.POSITIVE_INFINITY, -1, 0};
        int[] result = RoadGradePlanner.enforceGradeCap(source, null, null, invalidSpacing, GradeCap.Mode.LOOSE);
        assertArrayEquals(RoadGradePlanner.enforceGradeCap(source, null, null, null, GradeCap.Mode.LOOSE), result);
        for (int i = 0; i < result.length; i++) assertEquals((long) Integer.MIN_VALUE + i / 7, result[i]);
        int[] shortInput = {9, -9};
        assertArrayEquals(shortInput, RoadGradePlanner.enforceGradeCap(shortInput, null, null, null, GradeCap.Mode.LOOSE));
        assertArrayEquals(new int[0], RoadGradePlanner.enforceGradeCap(null, null, null, null, GradeCap.Mode.LOOSE));
    }

    @Test
    void randomDenseProfilesRespectInterpolatedWindowsInEveryTier() {
        var random = new java.util.Random(20261211);
        for (var mode : GradeCap.Mode.values()) {
            double window = GradeCap.riseStations(mode) * GradeCap.stationSpacing(mode);
            for (int trial = 0; trial < 100; trial++) {
                int size = 3 + random.nextInt(45);
                int[] source = random.ints(size, -15, 25).toArray();
                double[] spacing = new double[size];
                for (int i = 1; i < size; i++) spacing[i] = random.nextBoolean() ? 1 : Math.sqrt(2);
                int[] original = source.clone();
                int[] result = RoadGradePlanner.enforceGradeCap(source, null, null, spacing, mode);
                assertArrayEquals(original, source);
                assertTrue(maximumWindowRise(result, spacing, window) <= 1 + 1e-9,
                        "真实里程双向窗 mode=" + mode + " trial=" + trial);
                for (int i = 0; i < size; i++) {
                    assertTrue(result[i] <= source[i]);
                    if (i > 0) assertTrue(Math.abs((long) result[i] - result[i - 1]) <= 1);
                }
            }
        }
    }

    /** 窗口任一边界落在站上时逐边插值，双向扫描覆盖两侧括点。 */
    private static double maximumWindowRise(int[] profile, double[] spacing, double window) {
        double maximum = 0.0D;
        for (int first = 0; first < profile.length; first++) {
            for (int direction : new int[]{1, -1}) {
                double run = 0.0D;
                for (int next = first + direction; next >= 0 && next < profile.length; next += direction) {
                    int previous = next - direction;
                    double edge = spacing == null ? 1.0D : spacing[Math.max(previous, next)];
                    if (run + edge >= window) {
                        double height = profile[previous]
                                + ((double) profile[next] - profile[previous]) * (window - run) / edge;
                        maximum = Math.max(maximum, Math.abs(height - profile[first]));
                        break;
                    }
                    run += edge;
                }
            }
        }
        return maximum;
    }

    @Test
    void theSummaryLineCarriesEveryFieldInOrder() {
        assertEquals("[GRADE-CAP] mode=normal risePerStations=8 blocks=1 maxGradePct=12.50 "
                        + "cappedStations=3 totalStations=40 cappedPct=7.50",
                GradeCap.summary(GradeCap.Mode.NORMAL, 3, 40));
        assertEquals("[GRADE-CAP] mode=tight risePerStations=10 blocks=1 maxGradePct=10.00 "
                        + "cappedStations=0 totalStations=0 cappedPct=0.00",
                GradeCap.summary(GradeCap.Mode.TIGHT, 0, 0));
        assertEquals("[GRADE-CAP] mode=loose risePerStations=7 blocks=1 maxGradePct=14.29 "
                        + "cappedStations=40 totalStations=40 cappedPct=100.00",
                GradeCap.summary(GradeCap.Mode.LOOSE, 40, 40));
    }

    /**
     * 生产路径（{@code Road.Road()} 的唯一剖面入口）必须真的吃这个档位：
     * 同一个 1 格/站的地形，tight 出 10 站一级台阶、loose 出 7 站一级台阶，两者不相等。
     */
    @Test
    void theProductionProfilePathFollowsTheRuntimeSwitch() {
        int stations = 60;
        int[] terrain = new int[stations];
        for (int i = 0; i < stations; i++) terrain[i] = 64 + i;

        System.setProperty(PROPERTY, "tight");
        int[] tight = RoadGradePlanner.stabilizeSurfaceProfile(
                terrain, terrain, terrain.clone(), new boolean[stations], true, 1);
        System.setProperty(PROPERTY, "loose");
        int[] loose = RoadGradePlanner.stabilizeSurfaceProfile(
                terrain, terrain, terrain.clone(), new boolean[stations], true, 1);

        assertEquals(stations, tight.length, "剖面长度必须原样");
        for (int start = 0; start + 10 < stations; start++) {
            assertTrue(tight[start + 10] - tight[start] <= 1,
                    "tight 档：落盘剖面任意 10 站窗口最多抬 1 格，窗口 " + start);
        }
        for (int start = 0; start + 7 < stations; start++) {
            assertTrue(loose[start + 7] - loose[start] <= 1,
                    "loose 档：落盘剖面任意 7 站窗口最多抬 1 格，窗口 " + start);
        }
        assertTrue(!java.util.Arrays.equals(tight, loose),
                "运行时切档必须真的改变落盘剖面（tight 与 loose 不许完全相同）");
    }
}
