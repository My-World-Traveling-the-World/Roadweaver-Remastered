package net.shiroha233.roadweaver.pathlogic.core;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.zip.GZIPInputStream;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.config.sub.RoadGenerationConfig;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.grade.SurfaceGradeLimits;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileDpSource;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileFailureSnapshot;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 完整旧走廊与同XY新剖面必须真正进入生产恢复入口，最后仍按真实约束和整幅拒绝。 */
class CompleteCorridorRecoveryTest {
    private String previousProfileMode;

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

    private record Fixture(String name, RoadData road, ProfileFailureSnapshot input, int[] verticalReference) {}

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void rejectedShortLoopRetryKeepsOriginalStationNumbers() {
        var stations = java.util.stream.IntStream.of(0, 1, 2, 3, 4, 5, 4, 5, 6, 7, 8, 9, 10)
                .mapToObj(BlockPos.ZERO::east).map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
        var original = new ProfileConflict(ProfileConflict.Reason.NO_FEASIBLE_PROFILE, 6, 4, 0, 0);
        var attempts = new AtomicInteger();
        var failure = assertThrows(ProfileConflict.Rejected.class, () ->
                RoadProfileRecovery.solve(stations, 3, true, candidate -> {
                    attempts.incrementAndGet();
                    if (candidate == stations) throw new ProfileConflict.Rejected(original);
                    assertTrue(candidate.size() < stations.size());
                    throw new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.COVER, 2, 1, 3, 2));
                }, (line, conflict, accept) -> fail(), (line, station, conflict, accept) -> fail(),
                        null, (profile, conflict) -> fail()));
        assertEquals(2, attempts.get());
        assertEquals(original, failure.conflict());
    }

    @Test
    void postprocessingCanRequestTheCompleteLegacyProfileBeforeAnyTerrainCallbackHasRun() throws Exception {
        RoadData road;
        try (var reader = new InputStreamReader(Objects.requireNonNull(getClass().getResourceAsStream(
                "/construction/1056-sparse-corner.json")), StandardCharsets.UTF_8)) {
            road = RoadData.CODEC.parse(JsonOps.INSTANCE, JsonParser.parseReader(reader).getAsJsonObject()
                    .getAsJsonObject("case").get("road")).getOrThrow();
        }
        var before = RoadProfileRecovery.Profile.fromRoad(road);
        int n = before.segments().size();
        int[] reference = before.heights().stream().mapToInt(Integer::intValue).toArray();
        for (int station : new int[]{11, 13, 15}) reference[station]--;
        int[] terrain = new int[n];
        Arrays.fill(terrain, 169);
        var covered = new boolean[n];
        Arrays.fill(covered, true);
        var pins = new boolean[n];
        pins[0] = pins[n - 1] = true;
        var proposals = new AtomicInteger();
        var calls = new AtomicInteger();
        var config = ordinaryConfig();
        var repaired = RoadProfileRecovery.repairFinalFootprint(road, ProfileCandidateScope.recoverable(line -> {
            calls.incrementAndGet();
            var centers = line.stream().map(RoadSegmentPlacement::middlePos).toList();
            assertTrue(ProfileCandidateScope.requested(centers), "冷入口须直接请求完整候选，不能先耗掉整批平台额度");
            var proposal = LegacyTargetProfile.candidate(reference, new LegacyTargetProfile.Stations(centers,
                    terrain, new boolean[n], covered, pins, List.of()), config,
                    locks(before.heights().getFirst(), before.heights().getLast()));
            return formalProfile(line, before, terrain, null, covered, null, config, 8, 8,
                    () -> { proposals.incrementAndGet(); return proposal.get(); }, ignored -> covered.clone(), false,
                    new AtomicInteger());
        }), (line, station, conflict, accept) -> fail("合法完整走廊不应提前交回几何"),
                (profile, conflict) -> fail("通过的完整候选不能记录终态失败"));
        assertEquals(1, calls.get());
        assertEquals(1, proposals.get());
        assertArrayEquals(reference, repaired.targetY().stream().mapToInt(Integer::intValue).toArray());
        assertTrue(RoadDataValidator.validateForPublication(repaired).valid());
    }

    @Test
    void aSuccessfulDpFollowedByFootprintFailureStillTriesTheCompleteLegacyCorridor() {
        var points = new ArrayList<BlockPos>();
        for (int x = -28; x < 0; x++) points.add(new BlockPos(x, 80, 0));
        int[][] turn = {{0,80,0},{1,81,0},{2,81,0},{3,82,0},{4,82,0},{5,83,0},{6,83,0},
                {7,84,1},{8,84,1},{7,85,0},{6,85,-1},{5,86,-2},{4,86,-3},{4,87,-4}};
        for (var point : turn) points.add(new BlockPos(point[0], point[1], point[2]));
        for (int i = 1; i <= 28; i++) points.add(new BlockPos(4, Math.max(80, 87 - i / 2), -4 - i));
        var stations = net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps.rasterizeLocalRepair(points, 5, 1);
        var centers = stations.stream().map(RoadSegmentPlacement::middlePos).toList();
        int n = stations.size();
        int[] terrain = new int[n], legacyInitial = new int[n];
        Arrays.fill(terrain, 120);
        Arrays.fill(legacyInitial, 80);
        var covered = new boolean[n];
        Arrays.fill(covered, true);
        var pins = new boolean[n];
        pins[0] = pins[n - 1] = true;
        var tunnel = new RoadSpan(centers.getFirst(), centers.getLast(), SpanType.TUNNEL);
        var before = new RoadProfileRecovery.Profile(stations, List.of(tunnel),
                centers.stream().map(BlockPos::getY).toList());
        var proposals = new AtomicInteger();
        var ordinaryDp = new AtomicInteger();
        var config = ordinaryConfig();
        var repaired = RoadProfileRecovery.solve(stations, 5, line -> {
            var actualCenters = line.stream().map(RoadSegmentPlacement::middlePos).toList();
            var proposal = LegacyTargetProfile.candidate(legacyInitial,
                    new LegacyTargetProfile.Stations(actualCenters, terrain, new boolean[n], covered, pins, List.of()),
                    config, locks(80, 80));
            Supplier<int[]> counted = () -> { proposals.incrementAndGet(); return proposal.get(); };
            return formalProfile(line, before, terrain, null, covered, null, config, 8, 8, counted,
                    ignored -> covered.clone(), false, ordinaryDp);
        }, (line, station, conflict, accept) -> fail("完整旧走廊在同XY已可通过，不应被DP成功短路或提前交回几何"));
        assertEquals(1, ordinaryDp.get(), "普通DP首稿确实成功后才由完整路幅见证触发旧走廊候选");
        assertEquals(1, proposals.get());
        assertTrue(repaired.heights().stream().allMatch(height -> height == 80),
                "旧提案必须成为正式投影和CostModel的偏好，不能被真实地形目标覆盖回原剖面");
        for (int i = 0; i < stations.size(); i++) assertSame(stations.get(i), repaired.segments().get(i));
        assertNull(RoadProfileRecovery.clashAtNewFootprint(List.of(), repaired, 5));
        assertTrue(RoadDataValidator.validateForPublication(new RoadData(5, 0,
                List.of(Blocks.STONE_BRICKS.defaultBlockState()), List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()),
                repaired.segments(), repaired.spans(), repaired.heights(), 17, 18)).valid());
        assertFalse(ProfileCandidateScope.requested(centers));
        assertFalse(ProfileCandidateScope.takeLegacy(centers), "整路作用域退出后不得把另一连接的提案留在线程上");
    }

    @Test
    void completeFrozenE17AndE18ActuallyReachTheOldCorridorCandidateAndKeepRealRejections() throws Exception {
        for (var fixture : fixtures()) {
            var road = fixture.road();
            var before = RoadProfileRecovery.Profile.fromRoad(road);
            assertEquals(fixture.name().equals("E18") ? 1101 : 1601, before.segments().size());
            assertNotNull(RoadProfileRecovery.clashAtNewFootprint(List.of(), before, road.width()));
            var calls = new AtomicInteger();
            var completeCandidates = java.util.Collections.newSetFromMap(
                    new java.util.IdentityHashMap<List<RoadSegmentPlacement>, Boolean>());
            var proposals = new AtomicInteger();
            var input = fixture.input();
            var config = ordinaryConfig();
            int[] originalHeights = road.targetY().stream().mapToInt(Integer::intValue).toArray();
            try {
                RoadProfileRecovery.solve(before.segments(), road.width(), line -> {
                    var centers = line.stream().map(RoadSegmentPlacement::middlePos).toList();
                    var nativePins = new boolean[line.size()];
                    nativePins[0] = nativePins[nativePins.length - 1] = true;
                    var proposal = LegacyTargetProfile.candidate(originalHeights,
                            new LegacyTargetProfile.Stations(centers, input.terrain(), input.crossing(),
                                    input.mustBeCovered(), nativePins, List.of()),
                            config, locks(originalHeights[0], originalHeights[originalHeights.length - 1]));
                    if (calls.getAndIncrement() == 0) return before;
                    if (ProfileCandidateScope.requested(centers)) completeCandidates.add(line);
                    Supplier<int[]> counted = () -> { proposals.incrementAndGet(); return proposal.get(); };
                    return formalProfile(line, before, input.terrain(), input.crossing(), input.mustBeCovered(),
                            input.deckFloor(), config, input.cut(), input.fill(), counted,
                            ignored -> RoadSpanProfileOps.excavationMask(centers, road.spans()), false, new AtomicInteger());
                }, (line, station, conflict, accept) -> {});
            } catch (ProfileConflict.Rejected expected) {
                // 冻结跨度和地形只证明正式交接，保留真实失败，不把候选回调次数写成整路通过。
                assertNotNull(expected.conflict());
            }
            assertEquals(1, completeCandidates.size(), fixture.name() + "相同完整XY只允许一份旧式候选，后续恢复不能成环");
            assertTrue(proposals.get() > 0, fixture.name() + "旧式整段主动入山与边界接坡必须实际被调用");
            assertArrayEquals(originalHeights, road.targetY().stream().mapToInt(Integer::intValue).toArray());
            assertFalse(ProfileCandidateScope.requested(road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList()));
        }
    }

    @Test
    void theCompleteE18VerticalCandidateKeepsItsQualifiedWholeStepsAndStillRejectsItsRemainingFootprint() throws Exception {
        var fixture = fixtures().stream().filter(value -> value.name().equals("E18")).findFirst().orElseThrow();
        var road = fixture.road();
        var input = fixture.input();
        int[] reference = fixture.verticalReference();
        var before = new RoadProfileRecovery.Profile(road.roadSegmentList(), road.spans(),
                Arrays.stream(reference).boxed().toList(), SegmentPaver.pavementMode(road));
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        var fixed = new boolean[reference.length];
        Arrays.fill(fixed, 0, 1063, true);
        fixed[1078] = fixed[1100] = true;
        int[] pins = reference.clone();
        pins[1078] = 254;
        var constraints = new ProfileDpSource.Constraints(pins, input.mustBeCovered(), input.minCover(), input.deckFloor(), fixed);
        var excavation = RoadSpanProfileOps.excavationMask(centers, road.spans());
        boolean[] pairs = new boolean[reference.length - 2];
        Arrays.fill(pairs, 1062, 1084, true);
        assertThrows(ProfileConflict.Rejected.class, () -> TargetProfileRepair.solveForRoad(input.terrain(), input.crossing(), input.cut(), input.fill(), input.step(), input.perTwo(), constraints,
                new TargetProfileRepair.Options(null, null, false, null, input.crossing(), null, ignored -> excavation.clone(), centers)));
        int[] qualified = TargetProfileRepair.solveForRoad(input.terrain(), input.crossing(), input.cut(), input.fill(), input.step(), input.perTwo(), constraints,
                new TargetProfileRepair.Options(null, null, true, pairs, input.crossing(), null, ignored -> excavation.clone(), centers)).orElseThrow();
        var candidate = java.util.stream.IntStream.range(0, qualified.length)
                .mapToObj(i -> centers.get(i).atY(qualified[i])).toList();
        var source = java.util.stream.IntStream.range(0, reference.length)
                .mapToObj(i -> centers.get(i).atY(reference[i])).toList();
        var ordinary = ProfileCandidateGeometry.rebuildLocalCandidate(source, road.roadSegmentList(), candidate, road.width());
        assertEquals(0, ordinary.stream().filter(RoadSegmentPlacement::steepGrade).count(),
                "仅改变草稿Y不能隐式取得高山整格资格");
        var verticalCalls = new AtomicInteger();
        var solvedVertical = new AtomicInteger();
        assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.solve(before.segments(), road.width(), line -> {
            if (line == before.segments()) return before;
            var nextCenters = line.stream().map(RoadSegmentPlacement::middlePos).toList();
            if (!ProfileCandidateScope.requested(nextCenters)) {
                throw new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.COVER, 1078, 1078, 254, 253));
            }
            verticalCalls.incrementAndGet();
            var retained = RoadProfileRecovery.retainHeightConstraints(nextCenters, constraints, input.step(), input.perTwo());
            var solved = TargetProfileRepair.solveForRoad(input.terrain(), input.crossing(), input.cut(), input.fill(), input.step(), input.perTwo(), retained,
                new TargetProfileRepair.Options(null, null, true, TargetYComputation.plannedWholeStepPairs(line), input.crossing(), null, ignored -> excavation.clone(), nextCenters)).orElseThrow();
            solvedVertical.incrementAndGet();
            assertEquals(244, solved[1062]);
            assertEquals(254, solved[1078]);
            assertEquals(258, solved[1100]);
            for (int i = 0; i <= 1062; i++) assertEquals(reference[i], solved[i]);
            return new RoadProfileRecovery.Profile(line, road.spans(), Arrays.stream(solved).boxed().toList(), before.pavementMode());
        }, (line, station, conflict, accept) -> {
            assertFalse(accept.test(candidate), "普通候选仍应被真实半格锁高约束拒绝");
            assertFalse(ProfileCandidateScope.testLocalCandidate(candidate, true, accept),
                    "明确整格只补纵断面容量，1071/1075整幅冲突不能被交接入口放行");
        }));
        assertTrue(verticalCalls.get() >= 2, "相同XY的新高度与明确许可必须进入正式profile回调，不能被同形门槛吞掉");
        assertEquals(1, solvedVertical.get(), "只有明确获准的同XY高山候选可交出正式合法纵断面，随后仍须拒绝整幅冲突");
        assertFalse(ProfileCandidateScope.permitsWholeSteps(candidate));
        assertFalse(ProfileCandidateScope.requested(centers));
    }

    @Test
    void sameCoordinatesWithNewWholeStepPermissionReachTheSolverBeforeAnyProfileExists() {
        int n = 9;
        var centers = java.util.stream.IntStream.range(0, n)
                .mapToObj(i -> new BlockPos(i, 64 + i, 0)).toList();
        var stations = centers.stream().map(point -> new RoadSegmentPlacement(point,
                List.of(point.atY(0)))).toList();
        var before = new RoadProfileRecovery.Profile(stations, List.of(),
                centers.stream().map(BlockPos::getY).toList());
        int[] terrain = centers.stream().mapToInt(BlockPos::getY).toArray();
        var calls = new AtomicInteger();
        var config = ordinaryConfig();
        var result = RoadProfileRecovery.solve(stations, 1, line -> {
            calls.incrementAndGet();
            if (line != stations) {
                assertTrue(ProfileCandidateScope.requested(centers));
                assertTrue(line.stream().allMatch(RoadSegmentPlacement::steepGrade));
            }
            return formalProfile(line, before, terrain, null, null, null, config, 3, 3,
                    null, ignored -> new boolean[n], line != stations, new AtomicInteger());
        }, (line, station, conflict, accept) -> {
            assertFalse(accept.test(centers), "原候选继续受普通坡限约束");
            assertTrue(ProfileCandidateScope.testLocalCandidate(centers, true, accept),
                    "明确高山许可必须可在同坐标同高度下交给正式求解");
        });
        assertEquals(2, calls.get(), "原普通候选与明确许可候选各求解一次");
        assertEquals(before.heights(), result.heights());
        assertEquals(centers, result.segments().stream().map(RoadSegmentPlacement::middlePos).toList());
        assertTrue(result.segments().stream().allMatch(RoadSegmentPlacement::steepGrade));
        assertFalse(ProfileCandidateScope.permitsWholeSteps(centers));
        assertFalse(ProfileCandidateScope.requested(centers));
    }

    @Test
    void explicitReferencesCannotMoveNativePinsDecksCoverageOrAnEnclosingTrial() {
        int n = 21;
        var centers = java.util.stream.IntStream.range(0, n).mapToObj(i -> new BlockPos(i, 80, 0)).toList();
        var stations = centers.stream().map(point -> new RoadSegmentPlacement(point, List.of(point.atY(0)))).toList();
        var before = new RoadProfileRecovery.Profile(stations, List.of(), java.util.Collections.nCopies(n, 80));
        var terrain = new int[n];
        Arrays.fill(terrain, 120);
        var covered = new boolean[n];
        Arrays.fill(covered, true);
        var reference = new int[n];
        Arrays.fill(reference, 80);
        var config = ordinaryConfig();
        RoadProfileRecovery.solveRetainingPlatform(before, 8, 12, 82, 5, line -> {
            var result = ProfileCandidateScope.vertical(centers, reference, () -> formalProfile(line, before, terrain,
                    null, covered, null, config, 8, 8, () -> reference, ignored -> covered.clone(), false, new AtomicInteger()));
            for (int i = 8; i <= 12; i++) assertEquals(82, result.heights().get(i));
            assertEquals(80, result.heights().getFirst());
            assertEquals(80, result.heights().getLast());
            assertThrows(CancellationException.class, () -> ProfileCandidateScope.legacy(centers,
                    () -> { throw new CancellationException("cancel-complete-corridor"); }));
            assertFalse(ProfileCandidateScope.requested(centers));
            return result;
        });
        assertFalse(RoadProfileRecovery.retainHeightConstraints(centers, new ProfileDpSource.Constraints(
                new int[n], null, 8, null, new boolean[n])).pinnedStations()[10]);
        int[] pin = new int[n], deck = new int[n];
        boolean[] fixed = new boolean[n];
        fixed[0] = fixed[n - 1] = true;
        pin[0] = pin[n - 1] = 80;
        Arrays.fill(deck, Integer.MIN_VALUE);
        deck[0] = 90;
        var bridge = new ProfileDpSource.Constraints(pin, covered, 8, deck, fixed);
        assertThrows(ProfileConflict.Rejected.class, () -> ProfileCandidateScope.vertical(centers, reference,
                () -> TargetProfileRepair.solveForRoad(terrain, null, 8, 8, 1, 1, bridge,
                new TargetProfileRepair.Options(null, null, false, null, null, () -> reference, ignored -> covered.clone(), centers))));
        terrain[0] = 85;
        var shallow = new ProfileDpSource.Constraints(pin, covered, 8, null, fixed);
        assertThrows(ProfileConflict.Rejected.class, () -> ProfileCandidateScope.vertical(centers, reference,
                () -> TargetProfileRepair.solveForRoad(terrain, null, 8, 8, 1, 1, shallow,
                new TargetProfileRepair.Options(null, null, false, null, null, () -> reference, ignored -> covered.clone(), centers))));
    }

    private static RoadProfileRecovery.Profile formalProfile(List<RoadSegmentPlacement> line,
            RoadProfileRecovery.Profile before, int[] terrain, boolean[] crossing, boolean[] covered, int[] deck,
            RoadGenerationConfig config, int cutBudget, int fillBudget, Supplier<int[]> proposal, Function<List<Integer>, boolean[]> tunnels,
            boolean steep, AtomicInteger ordinaryDp) {
        var centers = line.stream().map(RoadSegmentPlacement::middlePos).toList();
        var pinned = new boolean[line.size()];
        pinned[0] = pinned[pinned.length - 1] = true;
        int[] reference = centers.stream().mapToInt(BlockPos::getY).toArray();
        TargetProfileSolver.Solver optimizer = (t, c, cut, fill, step, two, constraints) -> {
            ordinaryDp.incrementAndGet();
            return ProfileDpSource.solve(t, c, cut, fill, step, two, constraints, reference);
        };
        TargetProfileSolver.Solver repair = (t, c, cut, fill, step, two, constraints) -> TargetProfileRepair.solveForRoad(t, c, cut, fill, step, two, constraints,
                new TargetProfileRepair.Options(null, null, steep, TargetYComputation.plannedWholeStepPairs(line), crossing, proposal, tunnels, centers));
        var limits = new SurfaceGradeLimits(cutBudget, fillBudget, cutBudget, fillBudget, 8, 3);
        var solved = TargetProfileSolver.solve(new TargetProfileSolver.Request(null, centers, reference, terrain, crossing, covered, pinned, before.heights().getFirst(), before.heights().getLast(), config, limits, null),
                (station, clearance) -> deck == null ? Integer.MIN_VALUE : deck[station], optimizer, repair, null, null).orElseThrow();
        return new RoadProfileRecovery.Profile(line, before.spans(), Arrays.stream(solved).boxed().toList(), before.pavementMode());
    }

    private static RoadGenerationConfig ordinaryConfig() {
        var config = new ModConfig();
        config.roadAppearance().setSlopeLimitEnabled(true);
        config.roadAppearance().setMaxSlopeStepPerTwoSegments(1);
        return RoadGenerationConfig.from(config);
    }

    private static LegacyTargetProfile.BoundaryLocks locks(int first, int last) {
        return new LegacyTargetProfile.BoundaryLocks(true, false, false, true, true, null, null, first, last);
    }

    private static List<Fixture> fixtures() throws Exception {
        try (var input = new GZIPInputStream(Objects.requireNonNull(CompleteCorridorRecoveryTest.class.getResourceAsStream(
                "/construction/complete-corridors-307.json.gz")));
                var reader = new InputStreamReader(input, StandardCharsets.UTF_8)) {
            var root = JsonParser.parseReader(reader).getAsJsonObject();
            var result = new ArrayList<Fixture>();
            for (var value : root.getAsJsonArray("cases")) {
                JsonObject item = value.getAsJsonObject();
                result.add(new Fixture(item.get("name").getAsString(),
                        RoadData.CODEC.parse(JsonOps.INSTANCE, item.get("road")).getOrThrow(),
                        new Gson().fromJson(item.get("profile"), ProfileFailureSnapshot.class),
                        item.has("verticalReference") ? new Gson().fromJson(item.get("verticalReference"), int[].class) : null));
            }
            return result;
        }
    }

}
