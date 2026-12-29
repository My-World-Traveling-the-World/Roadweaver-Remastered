package net.shiroha233.roadweaver.pathlogic.core;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.config.sub.RoadGenerationConfig;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.grade.SurfaceGradeLimits;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileAbObserver;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileDpSource;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileGradeWindow;
import net.shiroha233.roadweaver.core.constants.GradeCap;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileSolverMode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileFallback;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

/** 直接测生产编排的输入与产物，尤其异常分支不能丢掉已采集的硬约束。 */
class TargetProfileSolverTest {
    @Test
    void returnedVillageEntryUsesAPlatformInBothDirectionsWithoutChangingTheInput() {
        var points = new ArrayList<BlockPos>();
        int[] terrain = new int[100];
        Arrays.fill(terrain, 80);
        for (int x = 0; x < terrain.length; x++) points.add(new BlockPos(x, 80, 0));
        assertSame(terrain, TargetProfileRepair.approachPreference(points, 0, 99, 108, terrain, 4, terrain));
        points.set(5, points.get(3).atY(83));
        var forward = TargetProfileRepair.approachPreference(points, 0, 99, 108, terrain, 4, terrain);
        var reverse = TargetProfileRepair.approachPreference(points.reversed(), 99, 0, 108, terrain, 4, terrain);
        assertEquals(108, forward[5]);
        assertEquals(108, forward[8]);
        assertEquals(82, forward[99]);
        for (int i = 0; i < terrain.length; i++) {
            assertEquals(80, terrain[i]);
            assertEquals(forward[i], reverse[99 - i]);
            if (i > 0) assertTrue(forward[i - 1] - forward[i] >= 0 && forward[i - 1] - forward[i] <= 1);
        }
    }

    @Test
    void mountainDescentUsesTheWholeAvailableApproachBeforeAnEarlySteepBend() {
        var centers = new ArrayList<BlockPos>();
        int[] terrain = new int[246];
        int[] seed = new int[terrain.length];
        for (int i = 0; i < terrain.length; i++) {
            centers.add(new BlockPos(-1888 - i / 2, 0, 1160 - (i + 1) / 2));
            terrain[i] = 131 - (int) Math.round(74.0 * i / 244);
            seed[i] = Math.max(57, 131 - (i + 1) / 2);
        }
        var forward = TargetProfileRepair.approachPreference(centers, 0, 244, 131, terrain, 2, seed);
        assertEquals(131, forward[0]);
        assertEquals(58, forward[244]);
        assertEquals(seed[245], forward[245], "限制站外的原走廊偏好继续保留");
        assertEquals(2, seed[9] - seed[13]);
        assertTrue(forward[9] - forward[13] <= 1, "入口急弯共列不可沿用两格陡坎");
        for (int i = 2; i <= 244; i++) assertTrue(forward[i - 2] - forward[i] <= 1);
        int[] reversedTerrain = new int[terrain.length], reversedSeed = new int[terrain.length];
        for (int i = 0; i < terrain.length; i++) {
            reversedTerrain[245 - i] = terrain[i];
            reversedSeed[245 - i] = seed[i];
        }
        var reverse = TargetProfileRepair.approachPreference(centers.reversed(), 245, 1, 131,
                reversedTerrain, 2, reversedSeed);
        for (int i = 0; i < terrain.length; i++) assertEquals(forward[i], reverse[245 - i]);
        assertSame(forward, TargetProfileRepair.approachPreference(centers, 0, 244, 131, terrain, 2, forward),
                "已经平缓的入口不需要再次调坡");
    }

    @Test
    void closeParallelArmsOfAVillageHairpinShareTheLanding() {
        int[] terrain = new int[100];
        Arrays.fill(terrain, 80);
        var centers = new ArrayList<BlockPos>();
        for (int z = 0; z <= 7; z++) centers.add(new BlockPos(0, 80, z));
        for (int z = 7; z >= 5; z--) centers.add(new BlockPos(1, 80, z));
        while (centers.size() < terrain.length) centers.add(new BlockPos(centers.size() - 9, 80, 5));
        var preferred = TargetProfileRepair.approachPreference(centers, 0, 99, 108, terrain, 4, terrain);
        assertEquals(108, preferred[5]);
        assertEquals(108, preferred[10]);
        assertEquals(82, preferred[99]);
        assertEquals(80, terrain[5]);
    }

    @Test
    void emptyRepairUsesTheRecoverableProfileFailureType() {
        var request = new TargetProfileSolver.Request(null, centers(), TERRAIN, TERRAIN, CROSSING, TUNNEL,
                PINNED, 71, 71, config(true), LIMITS, null);
        TargetProfileSolver.Solver empty = (terrain, crossing, cut, fill, step, two, constraints) -> Optional.empty();
        var failure = assertThrows(ProfileConflict.Rejected.class,
                () -> TargetProfileSolver.solve(request, (station, clearance) -> 72, empty, empty, null, null));
        assertEquals(ProfileConflict.Reason.NO_FEASIBLE_PROFILE, failure.conflict().reason());
    }

    @Test
    void pinnedApproachUsesOnlyTheFillNeededToCrossTheHollow() {
        int[] terrain = {364, 360, 355, 364, 364, 364, 364, 364, 364, 364, 364, 364, 364, 364, 364};
        int[] profile = solveApproach(terrain, 2, null, null);
        assertEquals(364, profile[0]);
        assertEquals(364, profile[14]);
        assertEquals(363, profile[2], "锁高只需要补到八格路堤，不能继续抬高");
        assertEquals(363, profile[1], "较浅站仅补到最低可接高度");
        for (int i = 7; i < profile.length; i++) assertTrue(Math.abs(profile[i] - profile[i - 7]) <= 1);
        terrain[2]--;
        var failure = assertThrows(ProfileConflict.Rejected.class, () -> solveApproach(terrain, 2, null, null));
        assertEquals(ProfileConflict.Reason.LOCKED_HEIGHT, failure.conflict().reason());
        assertEquals(2, failure.conflict().limitingStation());
    }

    @Test
    void approachFillRespectsReducedBudgetsShortCrossingsAndPhysicalCeilings() {
        int[] terrain = {364, 364, 360, 360, 360, 364, 364, 364, 364, 364, 364, 364, 364, 364, 364};
        for (int fill : new int[]{0, 1}) {
            assertThrows(ProfileConflict.Rejected.class, () -> solveApproach(terrain, fill, null, null));
        }
        boolean[] shortSpan = new boolean[terrain.length];
        shortSpan[2] = true;
        assertThrows(ProfileConflict.Rejected.class, () -> solveApproach(terrain, 2, shortSpan, null));
        int[] ceiling = new int[terrain.length];
        Arrays.fill(ceiling, Integer.MAX_VALUE);
        ceiling[2] = 362;
        assertThrows(ProfileConflict.Rejected.class, () -> solveApproach(terrain, 2, null, ceiling));
    }

    private static int[] solveApproach(int[] terrain, int fill, boolean[] crossing, int[] ceiling) {
        var centers = java.util.stream.IntStream.range(0, terrain.length)
                .mapToObj(i -> new BlockPos(i, terrain[i], 0)).toList();
        boolean[] fixed = new boolean[terrain.length];
        fixed[0] = fixed[terrain.length - 1] = true;
        var window = ProfileGradeWindow.from(centers, crossing, null, GradeCap.Mode.LOOSE);
        var constraints = new ProfileDpSource.Constraints(terrain, null, 8, null, fixed, window, ceiling);
        var options = new TargetProfileRepair.Options(null, null, false, null, crossing, null,
                ignored -> new boolean[terrain.length], centers, terrain);
        return TargetProfileRepair.solveForRoad(terrain, null, 5, fill, 1, 1, constraints, options).orElseThrow();
    }

    @Test
    void fixedCorridorUsesTheSelectedBoreToLimitTheAdjacentOpenCuts() {
        int[] terrain = {80, 80, 80, 91, 81, 88, 120, 88, 81, 91, 80, 80, 80};
        int[] seed = new int[terrain.length];
        Arrays.fill(seed, 80);
        boolean[] pinned = new boolean[terrain.length];
        pinned[0] = pinned[terrain.length - 1] = true;
        var constraints = new ProfileDpSource.Constraints(seed, null, 8, null, pinned);
        var options = new TargetProfileRepair.Options(null, null, false, null, null, () -> seed, preview -> {
            var tunnel = new boolean[terrain.length];
            if (preview.get(5) <= 80 && preview.get(7) <= 80) Arrays.fill(tunnel, 4, 9, true);
            return tunnel;
        }, null);
        // 原可达上界为 82。洞身覆土压到 80 后，隔两站的地表只能到 81。
        for (int shoulder : new int[]{87, 91}) {
            terrain[3] = terrain[9] = shoulder;
            var profile = TargetProfileRepair.solveForRoad(terrain, null, 5, 4, 1, 1, constraints, options).orElseThrow();
            assertEquals(81, profile[3]);
            assertEquals(81, profile[9]);
            assertEquals(80, profile[0]);
            assertEquals(80, profile[12]);
            assertTrue(profile[5] <= 80 && profile[7] <= 80);
            assertEquals(0, ProfileFallback.violations(profile, 1, 1));
        }
        terrain[3] = 92;
        assertThrows(ProfileConflict.Rejected.class, () ->
                TargetProfileRepair.solveForRoad(terrain, null, 5, 4, 1, 1, constraints, options),
                "洞口外需要明挖十一格时仍应拒绝");
    }

    @Test
    void unreachablePinRejectsBeforeBuildingTheFixedCorridorProposal() {
        int[] terrain = {80, 80, 80};
        var constraints = new ProfileDpSource.Constraints(new int[]{80, -1, 82}, null, 8);
        var options = new TargetProfileRepair.Options(null, null, false, null, null,
                () -> fail("备用走廊不能改变端点锁高和坡限"), ignored -> fail("锁高预检失败时无需选洞"), null);
        var rejected = assertThrows(ProfileConflict.Rejected.class, () ->
                TargetProfileRepair.solveForRoad(terrain, null, 5, 4, 1, 1, constraints, options));
        assertEquals(new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT, 2, 0, 82, 81), rejected.conflict());
    }

    @Test
    void fixedCorridorProposalIsLazyAndStillNeedsPhysicalTunnelPermission() {
        int[] terrain = {80, 88, 120, 88, 80};
        int[] seed = {80, 80, 80, 80, 80};
        var centers = java.util.stream.IntStream.range(0, terrain.length)
                .mapToObj(i -> new BlockPos(i, terrain[i], 0)).toList();
        boolean[] pinned = {true, false, false, false, true};
        int[] pin = {80, 0, 0, 0, 80};
        var constraints = new ProfileDpSource.Constraints(pin, null, 8, null, pinned);
        var proposals = new java.util.concurrent.atomic.AtomicInteger();
        java.util.function.Supplier<int[]> proposal = () -> {
            proposals.incrementAndGet();
            return seed;
        };
        java.util.function.Function<List<Integer>, boolean[]> tunnels = preview -> {
            var selected = new boolean[terrain.length];
            if (preview.get(1) <= 80 && preview.get(2) <= 112 && preview.get(3) <= 80) {
                selected[1] = selected[2] = selected[3] = true;
            }
            return selected;
        };
        assertThrows(ProfileConflict.Rejected.class, () -> TargetProfileRepair.solveForRoad(terrain, null, 5, 4, 1, 1, constraints,
                new TargetProfileRepair.Options(null, null, false, null, null, null, tunnels, null)));
        var result = TargetProfileRepair.solveForRoad(terrain, null, 5, 4, 1, 1, constraints,
                new TargetProfileRepair.Options(null, null, false, null, null, proposal, tunnels, centers)).orElseThrow();
        assertEquals(1, proposals.get(), "普通严格修复失败后只生成一次固定走廊候选");
        assertEquals(80, result[0]);
        assertEquals(80, result[4]);
        assertTrue(result[1] <= 80 && result[3] <= 80, "获准洞身仍满足真实覆土");
        assertEquals(0, ProfileFallback.violations(result, 1, 1));
        assertArrayEquals(new int[]{80, 88, 120, 88, 80}, terrain, "候选不能代替真实地形输入");
        assertArrayEquals(new int[]{80, 80, 80, 80, 80}, seed);
        assertThrows(ProfileConflict.Rejected.class, () -> TargetProfileRepair.solveForRoad(terrain, null, 5, 4, 1, 1, constraints,
                new TargetProfileRepair.Options(null, null, false, null, null, proposal, ignored -> new boolean[terrain.length], centers)), "没有物理洞身许可时不能直接交付旧数组");
        var flat = new int[]{80, 80, 80, 80, 80};
        int previousCalls = proposals.get();
        assertTrue(TargetProfileRepair.solveForRoad(flat, null, 5, 4, 1, 1, constraints,
                new TargetProfileRepair.Options(null, null, false, null, null, proposal, tunnels, centers)).isPresent());
        assertEquals(previousCalls, proposals.get(), "普通方案已通过时无需重复整段调坡");
    }

    @Test
    void fixedCorridorProposalKeepsRealPinsDecksAndShortDryCrossings() {
        int[] terrain = {80, 88, 120, 88, 80};
        boolean[] pinned = {true, false, false, false, true};
        int[] pin = {80, 0, 0, 0, 80};
        int[] seed = {80, 80, 80, 80, 80};
        java.util.function.Function<List<Integer>, boolean[]> tunnels = preview -> preview.get(1) <= 80 && preview.get(3) <= 80
                ? new boolean[]{false, true, true, true, false} : new boolean[terrain.length];
        var constraints = new ProfileDpSource.Constraints(pin, null, 8, null, pinned);
        var shortCrossing = new boolean[]{false, false, true, false, false};
        assertThrows(ProfileConflict.Rejected.class, () -> TargetProfileRepair.solveForRoad(terrain, null, 5, 4, 1, 1, constraints,
                new TargetProfileRepair.Options(null, null, false, null, shortCrossing, () -> seed, tunnels, null)), "短干跨没有水位下界也不能被深洞候选取代");
        int[] deckFloor = {Integer.MIN_VALUE, Integer.MIN_VALUE, 100, Integer.MIN_VALUE, Integer.MIN_VALUE};
        var deck = new ProfileDpSource.Constraints(pin, null, 8, deckFloor, pinned);
        assertThrows(ProfileConflict.Rejected.class, () -> TargetProfileRepair.solveForRoad(terrain, null, 5, 4, 1, 1, deck,
                new TargetProfileRepair.Options(null, null, false, null, null, () -> seed, tunnels, null)), "固定走廊候选仍须服从桥面净空下界");
        var innerPin = pin.clone();
        var innerFixed = pinned.clone();
        innerPin[1] = 81;
        innerFixed[1] = true;
        var coveredPin = new ProfileDpSource.Constraints(innerPin, null, 8, null, innerFixed);
        assertThrows(ProfileConflict.Rejected.class, () -> TargetProfileRepair.solveForRoad(terrain, null, 5, 4, 1, 1, coveredPin,
                new TargetProfileRepair.Options(null, null, false, null, null, () -> seed, tunnels, null)), "候选覆土与真实主路锁高互斥时必须拒绝");
    }

    @Test
    void newlyPlannedWholeBlockGradesReachTheSolverOnlyAtTheirMarkedStations() {
        int[] ground = {64, 64, 64, 65, 66, 67, 67, 67, 67};
        var centers = java.util.stream.IntStream.range(0, ground.length)
                .mapToObj(i -> new BlockPos(i, ground[i], 0)).toList();
        var segments = java.util.stream.IntStream.range(0, ground.length)
                .mapToObj(i -> new RoadSegmentPlacement(centers.get(i), List.of(centers.get(i)), i >= 2 && i <= 5)).toList();
        var constraints = new ProfileDpSource.Constraints(new int[ground.length], null, 8, null, new boolean[ground.length]);
        var tunnels = (java.util.function.Function<List<Integer>, boolean[]>) ignored -> new boolean[ground.length];
        assertThrows(ProfileConflict.Rejected.class, () -> TargetProfileRepair.solveForRoad(ground, null, 0, 0, 1, 1, constraints,
                new TargetProfileRepair.Options(null, null, false, TargetYComputation.plannedWholeStepPairs(segments), null, null, tunnels, centers)));
        assertArrayEquals(ground, TargetProfileRepair.solveForRoad(ground, null, 0, 0, 1, 1, constraints,
                new TargetProfileRepair.Options(null, null, true, TargetYComputation.plannedWholeStepPairs(segments), null, null, tunnels, centers)).orElseThrow());

        int[] anotherClimb = {64, 65, 66, 66, 66, 67, 68, 68, 68};
        var firstOnly = java.util.stream.IntStream.range(0, ground.length)
                .mapToObj(i -> new RoadSegmentPlacement(centers.get(i), List.of(centers.get(i)), i <= 2)).toList();
        assertThrows(ProfileConflict.Rejected.class, () -> TargetProfileRepair.solveForRoad(anotherClimb, null, 0, 0, 1, 1, constraints,
                new TargetProfileRepair.Options(null, null, true, TargetYComputation.plannedWholeStepPairs(firstOnly), null, null, tunnels, centers)),
                "一处高山许可不能放宽其它未标记普通坡段");
        boolean[] crossing = new boolean[ground.length];
        crossing[4] = true;
        assertThrows(ProfileConflict.Rejected.class, () -> TargetProfileRepair.solveForRoad(ground, crossing, 0, 0, 1, 1, constraints,
                new TargetProfileRepair.Options(null, null, true, TargetYComputation.plannedWholeStepPairs(segments), crossing, null, tunnels, centers)),
                "标记过的高山段也不能从跨越本体取得整格坡许可");
        assertThrows(ProfileConflict.Rejected.class, () -> TargetProfileRepair.solveForRoad(ground, null, 0, 0, 1, 1, constraints,
                new TargetProfileRepair.Options(null, null, true, TargetYComputation.plannedWholeStepPairs(segments), crossing, null, tunnels, centers)),
                "没有桥掩码和水位下界的短干跨也必须排除整格许可");
        var previous = new RoadProfileRecovery.Profile(segments, List.of(), Arrays.stream(ground).boxed().toList());
        assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.solveRetainingExterior(
                segments, previous, segments, retained -> {
                    var profile = TargetProfileRepair.solveForRoad(ground, crossing, 0, 0, 1, 1, constraints,
                new TargetProfileRepair.Options(null, null, false, null, crossing, null, tunnels, centers)).orElseThrow();
                    return new RoadProfileRecovery.Profile(retained, List.of(), Arrays.stream(profile).boxed().toList());
                }), "继承的旧整格许可同样需要排除本次已确认的跨越站");
    }

    @Test
    void wholeBlockFallbackOnlyRelaxesTheFailedDryApproach() {
        int[] ground = new int[36];
        for (int i = 0; i < ground.length; i++) ground[i] = 64 + Math.max(0, i - 6);
        int[] pin = new int[ground.length];
        boolean[] fixed = new boolean[ground.length];
        pin[0] = ground[0];
        pin[ground.length - 1] = ground[ground.length - 1];
        fixed[0] = fixed[ground.length - 1] = true;
        var constraints = new ProfileDpSource.Constraints(pin, null, 8, null, fixed);
        var flatModes = (java.util.function.Function<List<Integer>, boolean[]>) ignored -> new boolean[ground.length];
        assertThrows(ProfileConflict.Rejected.class, () -> TargetProfileRepair.solveForRoad(ground, null, 0, 0, 1, 1, constraints,
                new TargetProfileRepair.Options(null, null, false, null, null, null, flatModes, null)));
        assertArrayEquals(ground, TargetProfileRepair.solveForRoad(ground, null, 0, 0, 1, 1, constraints,
                new TargetProfileRepair.Options(null, null, true, null, null, null, flatModes, null)).orElseThrow());
        boolean[] crossing = new boolean[ground.length];
        crossing[17] = true;
        assertThrows(ProfileConflict.Rejected.class, () -> TargetProfileRepair.solveForRoad(ground, crossing, 0, 0, 1, 1, constraints,
                new TargetProfileRepair.Options(null, null, true, null, crossing, null, flatModes, null)));
    }

    @Test
    void productionDpAndFallbackKeepTheConfiguredLongGradeWithLockedEndpoints() {
        String property = net.shiroha233.roadweaver.core.constants.RoadConstants.GRADE_CAP_PROPERTY;
        String previous = System.getProperty(property);
        System.setProperty(property, "loose");
        try {
            int[] terrain = new int[36];
            int[] preferred = new int[terrain.length];
            Arrays.fill(preferred, 64);
            for (int i = 0; i < terrain.length; i++) terrain[i] = 64 + i / 2;
            var stations = java.util.stream.IntStream.range(0, terrain.length)
                    .mapToObj(i -> new BlockPos(i, terrain[i], 0)).toList();
            boolean[] fixed = new boolean[terrain.length];
            fixed[0] = fixed[terrain.length - 1] = true;
            var cfg = RoadGenerationConfig.from(new ModConfig());
            var limits = new SurfaceGradeLimits(32, 8, 8, 9, 4, 3);
            var request = new TargetProfileSolver.Request(null, stations, preferred, terrain, null, null,
                    fixed, 64, 68, cfg, limits, null, new boolean[terrain.length]);
            for (int strategy = 0; strategy < 3; strategy++) {
                var result = TargetProfileSolver.solve(request, null,
                        strategy > 0 ? (t, c, cut, fill, step, two, constraints) -> Optional.empty() : ProfileDpSource::solve,
                        strategy == 2 ? (t, c, cut, fill, step, two, constraints) -> TargetProfileRepair.solveForRoad(
                                t, c, cut, fill, step, two, constraints, new TargetProfileRepair.Options(
                                        null, null, false, null, c, null, ignored -> new boolean[t.length], stations)) : null,
                        null, null).orElseThrow();
                assertEquals(64, result[0]);
                assertEquals(68, result[result.length - 1]);
                for (int i = 0; i < result.length; i++) {
                    assertTrue(result[i] >= terrain[i] - 32 && result[i] <= terrain[i] + 8);
                    if (i >= 7) assertTrue(Math.abs(result[i] - result[i - 7]) <= 1,
                            "正常求解与回落都应保留七格一升的长坡约束，station=" + i + " strategy=" + strategy);
                }
            }
        } finally {
            if (previous == null) System.clearProperty(property);
            else System.setProperty(property, previous);
        }
    }

    private String oldMode;
    private static final SurfaceGradeLimits LIMITS = new SurfaceGradeLimits(3, 5, 8, 9, 4, 3);
    private static final int[] TERRAIN = {70, 70, 70, 74, 74, 74, 70, 70, 70};
    private static final boolean[] CROSSING = {false, true, true, false, false, false, false, false, false};
    private static final boolean[] TUNNEL = {false, false, false, false, true, false, false, false, false};
    private static final boolean[] PINNED = {true, false, false, false, false, false, false, false, true};

    @BeforeEach
    void chooseDp() {
        oldMode = System.getProperty(ProfileSolverMode.PROPERTY);
        System.setProperty(ProfileSolverMode.PROPERTY, "dp");
    }

    @AfterEach
    void restoreMode() {
        if (oldMode == null) System.clearProperty(ProfileSolverMode.PROPERTY);
        else System.setProperty(ProfileSolverMode.PROPERTY, oldMode);
    }

    private static RoadGenerationConfig config(boolean slope) {
        var config = new ModConfig();
        config.roadAppearance().setMaxSlopeStepPerTwoSegments(4);
        config.roadAppearance().setSlopeLimitEnabled(slope);
        return RoadGenerationConfig.from(config);
    }

    private static List<BlockPos> centers() {
        var centers = new ArrayList<BlockPos>();
        for (int i = 0; i < TERRAIN.length; i++) centers.add(new BlockPos(i * 2, 0, 0));
        return centers;
    }

    private static Optional<int[]> solve(TargetProfileSolver.DeckFloorSampler sampler,
                                         TargetProfileSolver.Solver solver) {
        // 旧平滑值故意与地形分离，防止编排误把旧产物作为 DP 的地形证据。
        var old = new int[TERRAIN.length];
        Arrays.fill(old, 99);
        return TargetProfileSolver.solve(new TargetProfileSolver.Request(null, centers(), old, TERRAIN.clone(), CROSSING.clone(), TUNNEL.clone(), PINNED.clone(), 71, 71, config(true), LIMITS, null),
                sampler, solver, null, null, null);
    }

    private record Call(int[] terrain, boolean[] crossing, int cut, int fill, int step, int perTwo,
                        ProfileDpSource.Constraints constraints) {}

    @Test
    void negativeEndpointsStayPinnedThroughDpAndConstraintRecovery() {
        // -1 正好是旧哨兵；两端地面故意不等于锁高，让丢锁的产物一定不同。
        for (int requested : new int[]{-16, -1}) {
            int[] terrain = new int[TERRAIN.length];
            Arrays.fill(terrain, requested + 2);
            for (TargetProfileSolver.Solver solver : List.<TargetProfileSolver.Solver>of(
                    ProfileDpSource::solve, (t, c, cut, fill, step, two, constraints) -> Optional.empty())) {
                var profile = TargetProfileSolver.solve(new TargetProfileSolver.Request(null, centers(), terrain, terrain, null, null, PINNED, requested, requested, config(true), LIMITS, null),
                (i, c) -> Integer.MIN_VALUE, solver, null, null, null).orElseThrow();
                assertEquals(requested, profile[0]);
                assertEquals(requested, profile[profile.length - 1]);
                assertEquals(0, ProfileFallback.violations(profile, 2, 4));
                assertTrue(profile[4] >= requested && profile[4] <= requested + 2,
                        "没有锁高的中间站仍能贴地，并受长坡窗口限制");
            }
        }
    }

    @Test
    void zeroNormalizesToOneAndExplicitSwitchAloneDisablesSlope() {
        for (int requested : new int[]{0, 1, 8}) {
            var config = new ModConfig();
            config.roadAppearance().setMaxSlopeStepPerTwoSegments(requested);
            config.sanitize();
            int expected = Math.max(1, requested);
            assertEquals(expected, config.maxSlopeStepPerTwoSegments());
            var runtime = RoadGenerationConfig.from(config);
            assertEquals(expected, runtime.snapshot().maxSlopeStepPerTwoSegments());
            var called = new AtomicReference<Call>();
            var result = TargetProfileSolver.solve(new TargetProfileSolver.Request(null, centers(), TERRAIN, TERRAIN, CROSSING, TUNNEL, PINNED, 71, 71, runtime, LIMITS, null),
                (i, c) -> 72, (t, c, cut, fill, step, two, constraints) -> {
                        called.set(new Call(t, c, cut, fill, step, two, constraints));
                        return Optional.of(t);
                    }, null, null, null);
            assertTrue(result.isPresent());
            assertNotNull(called.get());
            assertEquals(expected, called.get().perTwo());
        }
        var config = new ModConfig();
        config.roadAppearance().setMaxSlopeStepPerTwoSegments(0);
        config.roadAppearance().setSlopeLimitEnabled(false);
        var result = TargetProfileSolver.solve(new TargetProfileSolver.Request(null, centers(), TERRAIN, TERRAIN, CROSSING, TUNNEL, PINNED, 71, 71, RoadGenerationConfig.from(config), LIMITS, null),
                (i, c) -> { throw new AssertionError("关闭后不应采样"); }, (t, c, cut, fill, step, two, constraints) -> { throw new AssertionError("关闭后不应求解"); }, null, null, null);
        assertTrue(result.isEmpty());
    }

    @Test
    void passesSeparateBridgeTunnelPinsAndProductionLimitsThenReturnsSolvedProfile() {
        var calls = new AtomicReference<Call>();
        var samples = new ArrayList<Integer>();
        int[] answer = {71, 72, 72, 71, 70, 70, 70, 70, 71};
        var result = solve((station, clearance) -> {
            samples.add(station);
            return 72;
        }, (terrain, crossing, cut, fill, step, two, constraints) -> {
            calls.set(new Call(terrain, crossing, cut, fill, step, two, constraints));
            return Optional.of(answer);
        });
        // 断言放在端口回调外，避免 AssertionError 被生产的异常回落捕获而掩盖。
        assertSame(answer, result.orElseThrow());
        assertEquals(List.of(1, 2), samples);
        var call = calls.get();
        assertNotNull(call);
        assertArrayEquals(TERRAIN, call.terrain());
        assertArrayEquals(CROSSING, call.crossing());
        assertEquals(3, call.cut());
        assertEquals(5, call.fill());
        assertEquals(2, call.step());
        assertEquals(4, call.perTwo());
        assertArrayEquals(new int[]{71, -1, -1, -1, -1, -1, -1, -1, 71}, call.constraints().pin());
        assertArrayEquals(TUNNEL, call.constraints().mustBeCovered());
        assertEquals(4, call.constraints().minCover());
        int none = Integer.MIN_VALUE;
        assertArrayEquals(new int[]{none, 72, 72, none, none, none, none, none, none},
                call.constraints().deckFloor());
    }

    @Test
    void mountainDetourKeepsItsFillBudgetThroughTheFinalProfileProjection() {
        for (int[] fillLimits : new int[][]{{2, 1}, {0, 3}}) {
            int[] observedFill = {-1};
            int[] terrain = new int[TERRAIN.length];
            Arrays.fill(terrain, 64);
            var centers = java.util.stream.IntStream.range(0, terrain.length)
                    .mapToObj(i -> new BlockPos(i, 64, 0)).toList();
            var request = new TargetProfileSolver.Request(null, centers, terrain, terrain,
                    null, null, PINNED, 64, 64, config(true),
                    new SurfaceGradeLimits(8, fillLimits[0], 8, fillLimits[1], 4, 3), null);
            assertTrue(ProfileCandidateScope.testMountainDetour(centers, candidate -> {
                var result = TargetProfileSolver.solve(request, null,
                        (t, c, cut, fill, step, two, constraints) -> Optional.empty(),
                        (t, c, cut, fill, step, two, constraints) -> {
                            observedFill[0] = fill;
                            return Optional.of(ProfileFallback.terrainFollowing(t, cut, fill, step, two, constraints));
                        }, null, null);
                assertTrue(result.isPresent());
                return true;
            }));
            assertEquals(fillLimits[1], observedFill[0]);
        }
    }

    private static void assertFallbackContracts(int[] result) {
        assertEquals(TERRAIN.length, result.length);
        assertEquals(71, result[0], "起点钉高不能在回落时丢失");
        assertEquals(71, result[8], "终点钉高不能在回落时丢失");
        assertTrue(result[1] >= 72 && result[2] >= 72, "桥面下界必须保留");
        assertTrue(result[4] <= 70, "隧道覆土是上界");
        for (int i = 1; i < result.length; i++) assertTrue(Math.abs(result[i] - result[i - 1]) <= 2);
    }

    @Test
    void infeasibleDpProducesNewConstraintFallback() {
        var samples = new ArrayList<Integer>();
        var result = solve((station, clearance) -> { samples.add(station); return 72; },
                (terrain, crossing, cut, fill, step, two, constraints) -> Optional.empty());
        assertEquals(List.of(1, 2), samples);
        assertFallbackContracts(result.orElseThrow());
    }

    @Test
    void throwingDpRetainsExactlyTheSameFallbackConstraints() {
        var result = solve((station, clearance) -> 72,
                (terrain, crossing, cut, fill, step, two, constraints) -> {
                    throw new IllegalStateException("故障注入：求解异常");
                });
        assertFallbackContracts(result.orElseThrow());
    }

    @Test
    void cancelledWaterSamplingStopsBeforeTheOptimizerRuns() {
        var cancelled = new java.util.concurrent.CancellationException("取消水位采样");
        var optimized = new java.util.concurrent.atomic.AtomicInteger();
        var actual = assertThrows(java.util.concurrent.CancellationException.class,
                () -> solve((station, clearance) -> { throw cancelled; },
                        (terrain, crossing, cut, fill, step, two, constraints) -> {
                            optimized.incrementAndGet();
                            return Optional.empty();
                        }));
        assertSame(cancelled, actual);
        assertEquals(0, optimized.get(), "取消后不能继续无水位约束求解");
    }

    @Test
    void cancelledOptimizerStopsBeforeConstructionRecoveryRuns() {
        var cancelled = new java.util.concurrent.CancellationException("取消高程求解");
        var recovered = new java.util.concurrent.atomic.AtomicInteger();
        var actual = assertThrows(java.util.concurrent.CancellationException.class,
                () -> TargetProfileSolver.solve(new TargetProfileSolver.Request(null, centers(), TERRAIN, TERRAIN, CROSSING, TUNNEL, PINNED, 71, 71, config(true), LIMITS, null),
                (station, clearance) -> 72, (terrain, crossing, cut, fill, step, two, constraints) -> { throw cancelled; }, (terrain, crossing, cut, fill, step, two, constraints) -> {
                            recovered.incrementAndGet();
                            return Optional.of(terrain);
                        }, null, null));
        assertSame(cancelled, actual);
        assertEquals(0, recovered.get(), "取消后不能重新启动施工恢复");
    }

    @Test
    void fatalWaterSamplingErrorPropagatesWithoutRunningTheOptimizer() {
        var fatal = new LinkageError("水位采样依赖失效");
        var optimized = new java.util.concurrent.atomic.AtomicInteger();
        var actual = assertThrows(LinkageError.class,
                () -> solve((station, clearance) -> { throw fatal; },
                        (terrain, crossing, cut, fill, step, two, constraints) -> {
                            optimized.incrementAndGet();
                            return Optional.empty();
                        }));
        assertSame(fatal, actual);
        assertEquals(0, optimized.get(), "致命错误须保留原异常并停止求解");
    }

    @Test
    void samplingFailureClearsPartialDecksButPreservesOtherConstraints() {
        var calls = new AtomicReference<ProfileDpSource.Constraints>();
        var stations = new ArrayList<Integer>();
        var result = solve((station, clearance) -> {
            stations.add(station);
            if (station == 2) throw new IllegalStateException("故障注入：第二个水位采样失败");
            return 72;
        }, (terrain, crossing, cut, fill, step, two, constraints) -> {
            calls.set(constraints);
            return Optional.empty();
        }).orElseThrow();
        assertEquals(List.of(1, 2), stations);
        assertNotNull(calls.get());
        int[] none = new int[TERRAIN.length];
        Arrays.fill(none, Integer.MIN_VALUE);
        assertArrayEquals(none, calls.get().deckFloor(), "保持既有全批水位作废语义，不能残留前半段");
        assertEquals(71, result[0]);
        assertEquals(71, result[8]);
        assertTrue(result[4] <= 70);
    }

    @Test
    void legacyObservationUsesTheSameLongGradeAndPhysicalCeilingWithoutResampling() {
        observeLegacy(() -> {
            int[] ground = new int[15], ceiling = new int[15];
            Arrays.fill(ground, 64);
            Arrays.fill(ceiling, Integer.MAX_VALUE);
            ceiling[7] = 62;
            var centers = java.util.stream.IntStream.range(0, ground.length)
                    .mapToObj(i -> new BlockPos(i, 64, 0)).toList();
            boolean[] fixed = new boolean[15], bridge = new boolean[15];
            fixed[0] = fixed[14] = true;
            bridge[13] = true;
            var request = new TargetProfileSolver.Request(null, centers, ground, ground, bridge, null, fixed,
                    64, 64, config(true), LIMITS, null, bridge, ceiling);
            var samples = new ArrayList<Integer>();
            // 用独立的旧解隔离观测臂。只有同时保留长坡和洞顶上界，DP 才能发现七格内降两格不可行。
            int[] legacy = ground.clone();
            int[] result = TargetProfileSolver.closeLegacyProfile(request,
                    (terrain, crossing, cut, fill, step, two, constraints) -> Optional.of(legacy),
                    (station, clearance) -> {
                        samples.add(station);
                        return Integer.MIN_VALUE;
                    }, null);
            assertSame(legacy, result);
            assertArrayEquals(ground, result);
            assertEquals(List.of(13), samples, "对照必须复用正式窗口，避免重复采样桥面");
            assertEquals(1, ProfileAbObserver.calls());
            assertTrue(ProfileAbObserver.summarize().contains("不可行=1"), ProfileAbObserver::summarize);
        });
    }

    @Test
    void legacyObservationDoesNotLockAShortCrossingToThePreviousBridgeChord() {
        observeLegacy(() -> {
            int[] ground = {64, 67, 64, 64, 64, 64};
            var centers = java.util.stream.IntStream.range(0, ground.length)
                    .mapToObj(i -> new BlockPos(i, ground[i], 0)).toList();
            var segments = centers.stream().map(pos -> new RoadSegmentPlacement(pos, List.of(pos))).toList();
            var span = new RoadSpan(centers.get(1), centers.get(2), SpanType.ROAD_CROSSING);
            var cfg = config(true);
            var request = new TargetYComputation.Request(null, segments, List.of(span), null, null, cfg,
                    null, null, cfg.bridgeMinWaterDepth());
            boolean[] bridge = {false, true, true, false, false, false};
            boolean[] pins = {true, false, false, false, false, true};
            var profile = new TargetProfileSolver.Request(null, centers, ground, ground, bridge, null, pins,
                    64, 64, cfg, LIMITS, null, bridge);
            int[] water = new int[ground.length], ceilings = new int[ground.length];
            Arrays.fill(water, Integer.MIN_VALUE);
            Arrays.fill(ceilings, Integer.MAX_VALUE);
            var prepared = new TargetYComputation.PreparedProfile(profile, List.of(), null, null, water, null);
            var options = new TargetYComputation.Options(null, null, false, null);
            // 首站锁在 64，短跨可削低 67 格的岸头。沿用旧长桥或把短跨当长桥都会强制首步上升三格。
            int[] result = TargetYComputation.closeLegacyProfile(request, options, prepared, ground, ceilings, ground, null);
            assertEquals(64, result[0]);
            assertTrue(result[1] <= 66);
            assertEquals(1, ProfileAbObserver.calls());
            assertTrue(ProfileAbObserver.summarize().contains("不可行=0"), ProfileAbObserver::summarize);
            assertEquals(1, ProfileAbObserver.modeCalls());
        });
    }

    private static void observeLegacy(Runnable check) {
        String oldAb = System.setProperty("roadweaver.profileAb", "on");
        String oldGrade = System.setProperty(RoadConstants.GRADE_CAP_PROPERTY, "loose");
        ProfileAbObserver.resetStats();
        try {
            System.setProperty(ProfileSolverMode.PROPERTY, "legacy");
            check.run();
        } finally {
            ProfileAbObserver.resetStats();
            if (oldGrade == null) System.clearProperty(RoadConstants.GRADE_CAP_PROPERTY);
            else System.setProperty(RoadConstants.GRADE_CAP_PROPERTY, oldGrade);
            if (oldAb == null) System.clearProperty("roadweaver.profileAb");
            else System.setProperty("roadweaver.profileAb", oldAb);
        }
    }

    @Test
    void explicitLegacyAndDisabledSlopeNeverSampleOrInvokeDp() {
        var calls = new int[1];
        TargetProfileSolver.DeckFloorSampler sampler = (station, clearance) -> { calls[0]++; return 72; };
        TargetProfileSolver.Solver solver = (terrain, crossing, cut, fill, step, two, constraints) -> {
            calls[0]++;
            return Optional.empty();
        };
        System.setProperty(ProfileSolverMode.PROPERTY, "legacy");
        assertTrue(solve(sampler, solver).isEmpty());
        System.setProperty(ProfileSolverMode.PROPERTY, "dp");
        assertTrue(TargetProfileSolver.solve(new TargetProfileSolver.Request(null, centers(), TERRAIN, TERRAIN, CROSSING, TUNNEL, PINNED, 71, 71, config(false), LIMITS, null),
                sampler, solver, null, null, null).isEmpty());
        assertEquals(0, calls[0]);
    }

    @Test
    void sampledWaterRaisesTheDeckAndKeepsDryBridgeLandingsUnconstrained() {
        int[] ground = new int[TERRAIN.length];
        Arrays.fill(ground, 70);
        boolean[] bridge = new boolean[ground.length];
        bridge[3] = bridge[4] = bridge[5] = true;
        var cfg = config(true);
        int[] profile = TargetProfileSolver.applyProfileSolver(new TargetProfileSolver.Request(null, centers(), ground, ground, bridge, null, PINNED, 70, 70, cfg, LIMITS, null),
                (t, c, cut, fill, step, two, constraints) -> fail("采样桥面应由正常 DP 求出"), // 水只占桥身中间站；桥台根据引坡求解，不凭空增加水位约束。
                (i, clearance) -> TargetProfileSolver.deckFloorFromWater(
                        i == 4 ? 72 - cfg.bridgeDeckClearance() : Integer.MIN_VALUE, clearance), null).orElseThrow();
        assertEquals(70, profile[0]);
        assertEquals(70, profile[8]);
        assertEquals(72, profile[4], "已采样水面和净空必须约束实际纵断面");
        assertTrue(profile[3] < profile[4] && profile[5] < profile[4], "干岸接坡不强行平抬");
        assertEquals(0, ProfileFallback.violations(profile, 2, 4));
    }

    @Test
    void productionAdapterUsesActualDpRatherThanUnconditionallyFallingBack() {
        int stations = 41;
        var route = java.util.stream.IntStream.range(0, stations)
                .mapToObj(i -> new BlockPos(i, 0, 0)).toList();
        boolean[] pinned = new boolean[stations];
        pinned[0] = pinned[stations - 1] = true;
        int[] ignoredOld = new int[stations];
        Arrays.fill(ignoredOld, 99);
        var random = new Random(2402);
        int discriminatingCases = 0;
        for (int attempt = 0; attempt < 64; attempt++) {
            int[] terrain = new int[stations];
            for (int i = 0; i < terrain.length; i++) terrain[i] = 72 + random.nextInt(2);
            terrain[0] = terrain[stations - 1] = 70;
            // 长平台中的孤立浅坑让土方优化有机会填坑，确定性贴地投影会保留更低的偏好。
            terrain[stations / 2] = 67 + attempt % 3;
            int[] pin = new int[stations];
            Arrays.fill(pin, -1);
            pin[0] = pin[stations - 1] = 70;
            var window = ProfileGradeWindow.from(route, null, null, GradeCap.current());
            var constraints = new ProfileDpSource.Constraints(pin, null, 4, null, pinned, window);
            var expected = ProfileDpSource.solve(terrain, new boolean[terrain.length], 3, 5, 2, 4, constraints);
            if (expected.isEmpty()) continue;
            var fallback = ProfileFallback.terrainFollowing(terrain, 3, 5, 2, 4, constraints);
            if (Arrays.equals(expected.get(), fallback)) continue;
            // 平地上 DP 与回落完全相同，无法分辨错误接线；只选两者产物不同的有效夹具。
            discriminatingCases++;
            var result = TargetProfileSolver.applyProfileSolver(new TargetProfileSolver.Request(null, route, ignoredOld, terrain, new boolean[terrain.length], null, pinned, 70, 70, config(true), LIMITS, null, new boolean[terrain.length]),
                null, null, null);
            assertArrayEquals(expected.get(), result.orElseThrow());
        }
        assertTrue(discriminatingCases > 0, "必须实际遇到能分辨 DP 与回落的夹具，禁止空转");
    }

    @Test void sharedApproachStationsRemainPinnedThroughTheActualSolver() {
        int[] terrain = {80, 80, 80, 80, 80, 80, 80};
        int[] preferred = {80, 81, 81, 80, 80, 80, 80};
        boolean[] fixed = {true, true, true, false, false, false, true};
        var centers = java.util.stream.IntStream.range(0, terrain.length)
                .mapToObj(i -> new BlockPos(i, 80, 0)).toList();
        var config = RoadGenerationConfig.from(new ModConfig());
        var request = new TargetProfileSolver.Request(null, centers, preferred, terrain, null, null,
                fixed, 80, 80, config, LIMITS, null);
        var result = TargetProfileSolver.applyProfileSolver(request, null, null, null).orElseThrow();
        assertEquals(81, result[1]);
        assertEquals(81, result[2]);
        assertEquals(80, result[0]);
        assertEquals(80, result[result.length - 1]);
    }

    @Test void sharedBoundaryMaskIncludesBothCompleteApproachProfiles() {
        var locks = new LegacyTargetProfile.BoundaryLocks(true, false, false, true, true,
                new int[]{80, 81, 81}, new int[]{80, 80}, 80, 80);
        assertArrayEquals(new boolean[]{true, true, true, false, false, true, true}, locks.pinnedMask(7));
    }

    @Test
    void physicalCeilingIsRecordedAndReplaysTheSameLimitingStation(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
        int[] terrain = new int[15], ceiling = new int[15];
        Arrays.fill(terrain, 64);
        Arrays.fill(ceiling, Integer.MAX_VALUE);
        ceiling[7] = 60;
        boolean[] fixed = new boolean[15];
        fixed[0] = fixed[14] = true;
        var centers = java.util.stream.IntStream.range(0, 15).mapToObj(i -> new BlockPos(i, 64, 0)).toList();
        var snapshots = new ArrayList<net.shiroha233.roadweaver.pathlogic.profile.ProfileFailureSnapshot>();
        TargetProfileSolver.Solver repair = (heights, crossing, cut, fill, step, two, constraints) ->
                TargetProfileRepair.solveForRoad(heights, crossing, cut, fill, step, two, constraints,
                        new TargetProfileRepair.Options(null, null, false, null, crossing, null,
                                ignored -> { throw new AssertionError("硬上界已与固定端点冲突，无须访问世界"); }, centers));
        var request = new TargetProfileSolver.Request(null, centers, terrain, terrain, null, null, fixed,
                64, 64, RoadGenerationConfig.from(new ModConfig()), LIMITS, null, new boolean[15], ceiling);
        var rejected = assertThrows(ProfileConflict.Rejected.class,
                () -> TargetProfileSolver.solve(request, null, ProfileDpSource::solve, repair, snapshots::add, null));
        assertEquals(1, snapshots.size());
        var snapshot = ProfileFailureFiles.read(ProfileFailureFiles.write(directory, snapshots.getFirst()));
        assertArrayEquals(ceiling, snapshot.ceilingY());
        assertTrue(snapshot.beforePhysicalSelection());
        var replay = assertThrows(ProfileConflict.Rejected.class, () -> repair.solve(snapshot.terrain(),
                snapshot.crossing(), snapshot.cut(), snapshot.fill(), snapshot.step(), snapshot.perTwo(), snapshot.constraints()));
        assertEquals(rejected.conflict(), replay.conflict());
        assertEquals(7, replay.conflict().limitingStation());
        assertEquals(61, replay.conflict().reachableMaxY());
    }

}
