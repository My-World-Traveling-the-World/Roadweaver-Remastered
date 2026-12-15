/* 文件职责：固定客户端六条失败地形，直接跑新版生产修复与原隧道分类，不依赖可选录制文件。 */
package net.shiroha233.roadweaver.pathlogic.core;

import com.google.gson.JsonParser;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.constants.GradeCap;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathfinding.PathSpanExtractor;
import net.shiroha233.roadweaver.pathfinding.TunnelFootprintSampler;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.pathlogic.grade.SurfaceGradeLimits;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileDpSource;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileGradeWindow;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileFallback;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import static org.junit.jupiter.api.Assertions.*;

class ClientProfileRepairTest {
    private String previousProfileMode;

    @Test void unpinnedDeckMinimumKeepsTheApproachOutOfAnUnreachableBore() {
        int[] terrain = new int[32];
        Arrays.fill(terrain, 64);
        int[] seed = terrain.clone();
        terrain[15] = 69;
        seed[15] = 60;
        int[] deck = new int[terrain.length];
        Arrays.fill(deck, Integer.MIN_VALUE);
        deck[0] = 66;
        var centers = IntStream.range(0, terrain.length).mapToObj(i -> new BlockPos(i, terrain[i], 0)).toList();
        var grade = ProfileGradeWindow.from(centers, null, deck, GradeCap.Mode.LOOSE);
        var constraints = new ProfileDpSource.Constraints(null, null, 8, deck, null, grade);
        var options = new TargetProfileRepair.Options(null, null, false, null, null, null, preview -> {
            assertTrue(preview.get(15) > 61, "从桥面出发时坡限应将试算洞身抬到覆土线以上");
            var selected = new boolean[terrain.length];
            selected[15] = terrain[15] - preview.get(15) >= 8;
            return selected;
        }, centers, seed);
        var heights = TargetProfileRepair.solveForRoad(terrain, null, 5, 2, 1, 1, constraints, options).orElseThrow();
        assertTrue(heights[0] >= 66);
    }

    @org.junit.jupiter.api.BeforeEach
    void selectDpForDpRegression() {
        previousProfileMode = System.getProperty("roadweaver.profileSolver");
        System.setProperty("roadweaver.profileSolver", "dp");
    }

    @org.junit.jupiter.api.AfterEach
    void restoreProfileMode() {
        if (previousProfileMode == null) System.clearProperty("roadweaver.profileSolver");
        else System.setProperty("roadweaver.profileSolver", previousProfileMode);
    }

    @Test void ordinaryShortBumpsFlattenOnlyWhenTerrainAndFixedHeightsPermit() {
        int[] ground = {78, 78, 78, 78, 78, 78, 78, 78, 78};
        int[] seed = {78, 79, 79, 78, 78, 77, 77, 78, 78};
        boolean[] crossing = new boolean[seed.length];
        var centers = java.util.stream.IntStream.range(0, seed.length)
                .mapToObj(i -> new BlockPos(i, seed[i], 0)).toList();
        var options = new TargetProfileRepair.Options(null, null, false, null, crossing, null,
                ignored -> new boolean[seed.length], centers, seed);
        assertArrayEquals(ground, TargetProfileRepair.solveForRoad(ground, crossing, 5, 2, 1, 1,
                ProfileDpSource.Constraints.none(), options).orElseThrow());
        assertArrayEquals(seed, TargetProfileRepair.solveForRoad(seed, crossing, 5, 2, 1, 1,
                ProfileDpSource.Constraints.none(), options).orElseThrow(), "贴地的短坡不增加挖填");
        crossing[1] = true;
        boolean[] pinned = new boolean[seed.length];
        pinned[5] = true;
        var fixed = new ProfileDpSource.Constraints(seed, null, 0, null, pinned);
        // 短跨参与接坡保护，桥面掩码另由桥梁锁高逻辑消费。
        assertArrayEquals(seed, TargetProfileRepair.solveForRoad(ground, new boolean[seed.length], 5, 2, 1, 1,
                fixed, options).orElseThrow(), "过水与接入固定点都保留原高");
    }

    @Test void temporaryBoreBelowReachableApproachDoesNotLockAnOpenCut() {
        int[] terrain = new int[15];
        Arrays.fill(terrain, 64);
        int[] seed = terrain.clone();
        terrain[7] = 69;
        seed[7] = 60;
        var centers = IntStream.range(0, terrain.length).mapToObj(i -> new BlockPos(i, terrain[i], 0)).toList();
        var grade = ProfileGradeWindow.from(centers, null, null, GradeCap.Mode.LOOSE);
        boolean[] fixed = new boolean[terrain.length];
        fixed[0] = fixed[terrain.length - 1] = true;
        var options = new TargetProfileRepair.Options(null, null, false, null, null, null, preview -> {
            var selected = new boolean[terrain.length];
            selected[7] = terrain[7] - preview.get(7) >= 8;
            return selected;
        }, centers, seed);
        var constraints = new ProfileDpSource.Constraints(terrain, null, 8, null, fixed, grade);
        var profile = TargetProfileRepair.solveForRoad(terrain, null, 5, 2, 1, 1, constraints, options).orElseThrow();
        assertEquals(64, profile[0]);
        assertEquals(64, profile[14]);
        assertTrue(profile[7] >= 63, "两端七格内必须接回锁高");
        assertEquals(60, seed[7], "选洞试算不能改写原始偏好");

        boolean[] required = new boolean[terrain.length];
        required[7] = true;
        var bore = new ProfileDpSource.Constraints(terrain, required, 8, null, fixed, grade);
        assertThrows(ProfileConflict.Rejected.class, () ->
                TargetProfileRepair.solveForRoad(terrain, null, 5, 2, 1, 1, bore, options), "已定洞身仍保留覆土");
        int[] ceiling = new int[terrain.length];
        Arrays.fill(ceiling, Integer.MAX_VALUE);
        ceiling[7] = 61;
        var rock = new ProfileDpSource.Constraints(terrain, null, 8, null, fixed, grade, ceiling);
        assertThrows(ProfileConflict.Rejected.class, () ->
                TargetProfileRepair.solveForRoad(terrain, null, 5, 2, 1, 1, rock, options), "物理洞顶仍限制接坡");
    }

    @Test void tunnelOnlyProtectsItsOwnStationsWhenLevelingAnApproach() {
        int[] terrain = {78, 78, 78, 78, 78, 78, 90, 90, 78, 78, 78};
        int[] seed = {78, 79, 79, 78, 78, 78, 77, 77, 78, 78, 78};
        var centers = java.util.stream.IntStream.range(0, seed.length)
                .mapToObj(i -> new BlockPos(i, seed[i], 0)).toList();
        var tunnel = new boolean[seed.length];
        tunnel[6] = tunnel[7] = true;
        var crossing = new boolean[seed.length];
        var options = new TargetProfileRepair.Options(null, null, false, null, crossing, null,
                ignored -> tunnel, centers, seed);
        var result = TargetProfileRepair.solveForRoad(terrain, crossing, 5, 2, 1, 1,
                new ProfileDpSource.Constraints(null, tunnel, 8, null, null), options).orElseThrow();
        assertArrayEquals(new int[]{78, 78, 78, 78, 78, 78, 77, 77, 78, 78, 78}, result);
    }

    @Test void climbingTunnelLevelsSuccessiveBumpsFromEitherEndWithoutRaisingTheOuterShoulder() {
        // 取种子 20261213 七格宽第 55～77 站的高程，按单位间距复核。第 61 站路肩最低 184。
        int[] terrain = {199, 202, 201, 203, 198, 194, 200, 200, 198, 201, 197, 201,
                201, 198, 200, 199, 194, 196, 194, 193, 193, 192, 196};
        int[] seed = {190, 190, 190, 190, 190, 190, 189, 189, 190, 190, 189, 190,
                190, 190, 189, 189, 189, 190, 190, 189, 189, 188, 189};
        int[] expected = new int[seed.length];
        Arrays.fill(expected, 189);
        Arrays.fill(expected, 0, 6, 190);
        assertArrayEquals(expected, levelTunnel(terrain, seed, null));
        assertArrayEquals(reversed(expected), levelTunnel(reversed(terrain), reversed(seed), null));
    }

    @Test void aTunnelValleyStillNeedsCoverAndMustRespectItsPhysicalCeiling() {
        int[] terrain = {90, 90, 85, 90, 90};
        int[] seed = {78, 78, 77, 78, 78};
        assertArrayEquals(seed, levelTunnel(terrain, seed, null), "上填会使八格覆土不足");
        terrain[2]++;
        assertArrayEquals(seed, levelTunnel(terrain, seed, new int[]{80, 80, 77, 80, 80}), "洞顶另有物理上界");
        assertArrayEquals(new int[]{78, 78, 78, 78, 78}, levelTunnel(terrain, seed, null));
    }

    @Test void aDistantSteepLandingStillAllowsTheInteriorOfTheTunnelToLevel() {
        // 首三站按整格接坡，远处的一格峰值能在普通坡限内消除。
        int[] seed = {76, 77, 78, 78, 78, 78, 78, 78, 78, 78, 78, 79, 78, 78, 78};
        int[] terrain = seed.clone();
        Arrays.fill(terrain, 5, terrain.length, 92);
        var pairs = new boolean[seed.length - 2];
        pairs[0] = true;
        int[] expected = seed.clone();
        expected[11] = 78;
        assertArrayEquals(expected, levelTunnel(terrain, seed, null, pairs, 5));
    }

    private static int[] reversed(int[] values) {
        return IntStream.range(0, values.length).map(i -> values[values.length - 1 - i]).toArray();
    }

    private static int[] levelTunnel(int[] terrain, int[] seed, int[] ceiling) {
        return levelTunnel(terrain, seed, ceiling, null, 0);
    }

    private static int[] levelTunnel(int[] terrain, int[] seed, int[] ceiling, boolean[] pairs, int first) {
        var centers = IntStream.range(0, seed.length).mapToObj(i -> new BlockPos(i, seed[i], 0)).toList();
        var tunnel = new boolean[seed.length];
        Arrays.fill(tunnel, first, tunnel.length, true);
        var grade = ProfileGradeWindow.from(centers, null, null, GradeCap.Mode.LOOSE);
        var constraints = new ProfileDpSource.Constraints(null, null, 8, null, null, grade, ceiling);
        var options = new TargetProfileRepair.Options(null, null, pairs != null, pairs, null, null,
                ignored -> tunnel, centers, seed);
        return TargetProfileRepair.solveForRoad(terrain, null, 5, 2, 1, 1, constraints, options).orElseThrow();
    }

    @Test void finalSolverKeepsTheSearchedGradeOfAnAlreadySelectedClimbingTunnel() {
        // 地面在洞身上方还有余量。只按地表土方算会提前抬高洞内台阶。
        int[] planned = {64, 64, 64, 64, 65, 65, 66, 66, 67, 67, 68, 68, 68};
        int[] terrain = {64, 64, 76, 76, 78, 78, 80, 80, 82, 82, 68, 68, 68};
        boolean[] covered = {false, false, true, true, true, true, true, true, true, true, false, false, false};
        boolean[] pinned = new boolean[planned.length];
        pinned[0] = pinned[planned.length - 1] = true;
        var centers = java.util.stream.IntStream.range(0, planned.length)
                .mapToObj(i -> new BlockPos(i, planned[i], 0)).toList();
        var config = new ModConfig();
        config.roadAppearance().setSlopeLimitEnabled(true);
        config.roadAppearance().setMaxSlopeStepPerTwoSegments(1);
        int[] result = TargetProfileSolver.applyProfileSolver(new TargetProfileSolver.Request(null, centers, terrain, terrain, null, covered, pinned, 64, 68, net.shiroha233.roadweaver.config.sub.RoadGenerationConfig.from(config), new SurfaceGradeLimits(20, 4, 3, 3, 8, 3), null),
                (t, c, cut, fill, step, two, constraints) -> {
                    throw new AssertionError("夹具须在生产主求解中通过");
                }, null, null).orElseThrow();
        assertArrayEquals(planned, result);
        assertEquals(0, ProfileFallback.violations(result, 1, 1));
    }

    static Stream<int[]> terrains() throws Exception {
        Path root = Path.of("").toAbsolutePath();
        while (root != null && !Files.isDirectory(root.resolve("common/src/test/resources/profile"))) root = root.getParent();
        assertNotNull(root, "必须找到已提交的客户端证据，不能因工作目录不同而跳过");
        var data = JsonParser.parseString(Files.readString(
                root.resolve("common/src/test/resources/profile/client-road-profile-failures-20261121.json"))).getAsJsonObject();
        var samples = data.getAsJsonArray("samples");
        assertEquals(6, samples.size());
        var arrays = new ArrayList<int[]>();
        for (var sample : samples) {
            var object = sample.getAsJsonObject();
            var terrain = object.getAsJsonArray("terrain");
            assertEquals(object.get("stations").getAsInt(), terrain.size());
            assertEquals(0, object.get("crossingCount").getAsInt());
            var array = new int[terrain.size()];
            for (int i = 0; i < array.length; i++) array[i] = terrain.get(i).getAsInt();
            arrays.add(array);
        }
        return arrays.stream();
    }

    @ParameterizedTest @MethodSource("terrains")
    void recordedFailuresProduceContinuousProfilesInsideActualTunnelAndCutBudgets(int[] terrain) {
        var centers = new ArrayList<BlockPos>();
        for (int i = 0; i < terrain.length; i++) centers.add(new BlockPos(i, terrain[i], 0));
        var segments = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
        var config = new ModConfig();
        var appearance = config.roadAppearance();
        appearance.setSlopeLimitEnabled(true);
        appearance.setMaxSlopeStepPerTwoSegments(1);
        var runtime = net.shiroha233.roadweaver.config.sub.RoadGenerationConfig.from(config);
        var output = assertDoesNotThrow(() -> TargetProfileSolver.solve(new TargetProfileSolver.Request(null, centers, terrain, terrain, null, null, null, terrain[0], terrain[terrain.length - 1], runtime, new SurfaceGradeLimits(5, 4, 3, 3, 8, 3), null),
                (i, clearance) -> { throw new AssertionError("六条录制都没有桥，不应读水位"); }, ProfileDpSource::solve, (t, c, cut, fill, step, two, constraints) -> TargetProfileRepair.solve(
                        t, c, cut, fill, step, two, constraints,
                        preview -> RoadSpanProfileOps.excavationMask(centers,
                                PathSpanExtractor.refineTunnelSpans(List.of(), segments, preview, null, null))), null, null));
        var profile = output.orElseThrow();
        assertEquals(terrain.length, profile.length);
        assertEquals(0, ProfileFallback.violations(profile, 1, 1));
        // 用最终剖面重新走原分类；不能只拿预览时自建的 mask 为自己背书。
        var finalSpans = PathSpanExtractor.refineTunnelSpans(List.of(), segments,
                java.util.Arrays.stream(profile).boxed().toList(), null, null);
        var tunnel = RoadSpanProfileOps.excavationMask(centers, finalSpans);
        assertFalse(finalSpans.isEmpty(), "六条现场地形均应实际选出山体隧道，不能空集合空转");
        int maxOpenCut = 0, maxFill = 0;
        for (int i = 0; i < terrain.length; i++) {
            assertTrue(profile[i] <= terrain[i] + 4, "填方不能借修复突破配置，站=" + i);
            if (!tunnel[i]) assertTrue(terrain[i] - profile[i] <= RoadConstructionSafety.MAX_LOCAL_CENTER_CUT_DEPTH,
                    "非隧道仍超施工挖深，站=" + i);
            if (!tunnel[i]) maxOpenCut = Math.max(maxOpenCut, terrain[i] - profile[i]);
            maxFill = Math.max(maxFill, profile[i] - terrain[i]);
        }
        System.out.printf("CLIENT-PROFILE-REPAIR stations=%d violations=0 maxOpenCut=%d maxFill=%d spans=%d%n",
                terrain.length, maxOpenCut, maxFill, finalSpans.size());
    }

    @Test void noTunnelPermissionCannotTurnAnUnbuildableMountainIntoOrdinaryRoad() {
        int[] terrain = {64, 200, 200, 200, 64};
        assertTrue(TargetProfileRepair.solve(terrain, null, 5, 4, 1, 1,
                ProfileDpSource.Constraints.none(), preview -> new boolean[terrain.length]).isEmpty());
    }

    @Test void aPinnedBridgeConflictingWithTheOtherEndMustRemainInfeasible() {
        int[] terrain = {64, 64, 64};
        var constraints = new ProfileDpSource.Constraints(new int[]{64, -1, 90}, null, 8, null);
        assertTrue(TargetProfileRepair.solve(terrain, null, 5, 4, 1, 1, constraints,
                preview -> { throw new AssertionError("锁高已互斥，不应扩大地形采样"); }).isEmpty());
    }

    @Test void negativeLockedHeightIsNotGivenAwayToAnExcavationRepair() {
        int[] terrain = {-9, -6, -6, -6, -9};
        var locks = new boolean[]{true, false, false, false, true};
        var constraints = new ProfileDpSource.Constraints(new int[]{-11, 0, 0, 0, -11}, null, 3, null, locks);
        var fixed = TargetProfileRepair.solve(terrain, null, 1, 1, 1, 2,
                constraints, preview -> new boolean[]{false, true, true, true, false}).orElseThrow();
        // 夹具要确实穿过修复分支，并能跨越原来的地表挖深下界。
        assertEquals(-11, fixed[0]);
        assertEquals(-11, fixed[4]);
        assertTrue(fixed[2] < terrain[2] - 1);
        assertEquals(0, ProfileFallback.violations(fixed, 1, 2));
    }

    @Test void productionRepairReportsTheStationThatLimitsANegativePin() {
        int[] terrain = {-9, -9, -1};
        var locks = new ProfileDpSource.Constraints(new int[]{-9, 0, -1}, null, 3,
                null, new boolean[]{true, false, true});
        var rejected = assertThrows(ProfileConflict.Rejected.class, () -> TargetProfileRepair.solveForRoad(terrain, null, 1, 1, 1, 1, locks,
                new TargetProfileRepair.Options(null, null, false, null, null, null, preview -> { throw new AssertionError("端点已不能连通，不应开始选择隧道"); }, null)));
        // 两站合计只允许升一格；确定冲突端、限制端和实际不等式。
        assertEquals(new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT, 2, 0, -1, -8),
                rejected.conflict());
    }

    @Test void productionRepairDistinguishesCoverAndCutConflicts() {
        var cover = new ProfileDpSource.Constraints(new int[]{-1, 0, 0}, new boolean[]{true, false, false},
                4, null, new boolean[]{true, false, false});
        assertEquals(new ProfileConflict(ProfileConflict.Reason.COVER, 0, 0, -1, -4),
                assertThrows(ProfileConflict.Rejected.class, () -> TargetProfileRepair.solveForRoad(new int[]{0, 0, 0}, null, 5, 4, 1, 1, cover,
                new TargetProfileRepair.Options(null, null, false, null, null, null, preview -> { throw new AssertionError("覆土冲突应先于洞身重分类"); }, null))).conflict());
        var cut = assertThrows(ProfileConflict.Rejected.class, () -> TargetProfileRepair.solveForRoad(new int[]{64, 200, 64}, null, 5, 4, 1, 1, ProfileDpSource.Constraints.none(),
                new TargetProfileRepair.Options(null, null, false, null, null, null, preview -> new boolean[3], null))).conflict();
        assertEquals(new ProfileConflict(ProfileConflict.Reason.CUT_BUDGET, 1, 0, 190, 69), cut);
    }

    @Test void disablingCutCannotBeOverriddenByTheLocalConstructionBudget() {
        int[] terrain = {64, 79, 64};
        assertTrue(TargetProfileRepair.solve(terrain, null, 0, 4, 1, 1,
                ProfileDpSource.Constraints.none(), preview -> new boolean[3]).isEmpty());
        var legal = TargetProfileRepair.solve(terrain, null, 5, 4, 1, 1,
                ProfileDpSource.Constraints.none(), preview -> new boolean[3]).orElseThrow();
        assertEquals(0, ProfileFallback.violations(legal, 1, 1));
        assertTrue(79 - legal[1] == 10, "必须真实触发既有施工端接纳的局部路堑");
    }

    @Test void deepApproachUsesTheReachableProfileForTunnelSelection() {
        var result = TargetProfileRepair.solveForRoad(new int[]{64, 80, 64}, null, 5, 4, 1, 1,
                ProfileDpSource.Constraints.none(), new TargetProfileRepair.Options(null, null, false,
                        null, null, null, preview -> new boolean[]{false, 80 - preview.get(1) > 10, false},
                        null, new int[]{64, 80, 64})).orElseThrow();
        assertTrue(80 - result[1] > 10);
        assertEquals(0, ProfileFallback.violations(result, 1, 1));
    }

    @Test void tunnelMouthsAndShallowStationsNeverReceiveASealedCoreHeightCap() {
        assertArrayEquals(new boolean[]{false, false, true, false, false, false},
                TargetProfileRepair.coveredCore(new int[]{80, 80, 80, 80, 80, 80},
                        new int[]{64, 64, 64, 78, 64, 64},
                        new boolean[]{false, true, true, true, true, false}, 8));
    }

    @Test void missingSurfaceMouthRetainsTheWholeScannedDeepApproach() {
        assertApproach(-1, 0);
    }

    @Test void aBridgeStillCutsOffTheRetainedTunnelApproach() {
        assertApproach(1, 2);
    }

    /** 首端没有地表洞口，过去只保留洞身±1，丢掉0..2的深挖引道；桥站必须仍被排除。 */
    private static void assertApproach(int bridgeStation, int expectedStart) {
        var centers = new ArrayList<BlockPos>();
        for (int i = 0; i < 12; i++) centers.add(new BlockPos(i, i < 9 ? 90 : 64, 0));
        var segments = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
        var bridges = new boolean[12];
        if (bridgeStation >= 0) bridges[bridgeStation] = true;
        var spans = new ArrayList<net.shiroha233.roadweaver.core.model.RoadSpan>();
        var footprint = new TunnelFootprintSampler(segments, centers,
                java.util.Collections.nCopies(12, 64), java.util.Map.of(), null,
                new SurfaceGradeLimits(5, 4, 3, 3, 8, 3));
        footprint.appendTunnelWithSurfaceMouths(spans, bridges, 4, 6);
        assertEquals(1, spans.size());
        assertEquals(centers.get(expectedStart), spans.getFirst().start());
        assertEquals(centers.get(9), spans.getFirst().end());
        if (bridgeStation >= 0) assertFalse(RoadSpanProfileOps.excavationMask(centers, spans)[bridgeStation]);
    }
}
