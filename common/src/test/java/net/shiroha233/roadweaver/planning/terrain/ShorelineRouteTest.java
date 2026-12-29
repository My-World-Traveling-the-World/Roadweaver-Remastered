package net.shiroha233.roadweaver.planning.terrain;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.function.BiPredicate;
import java.util.stream.IntStream;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biome;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.core.model.PlannedRoute;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathfinding.PathResult;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightBackend;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightChunk;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateSamplerFixture;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathlogic.structures.BenchmarkPlanningScope;
import net.shiroha233.roadweaver.pathlogic.structures.FootprintStructureFixture;
import net.shiroha233.roadweaver.planning.RouteProfileTendency;
import net.shiroha233.roadweaver.solverbridge.BandPathfinder;
import net.shiroha233.roadweaver.solverbridge.InitialBandSolveReuse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class ShorelineRouteTest {
    private static final Terrain RIVER = new Terrain((x, z) -> Math.abs(x) <= (z >= 48 ? 6 : 64));

    @BeforeAll static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test void wideBridgeMovesToNarrowWaterAndKeepsTheOriginalDraftAvailable() {
        try (var ignored = BenchmarkPlanningScope.openWithoutStructures()) {
            var alternative = new Terrain((x, z) -> false).draft();
            var original = (PlannedRoute) RIVER.draft().withAlternatives(List.of(alternative));
            var result = RIVER.review().compare(original, ShorelineRouteTest::search, RIVER::columns);
            assertNotSame(result, original);
            assertEquals(original.getFirst(), result.getFirst());
            assertEquals(original.getLast(), result.getLast());
            var wet = result.stream().filter(p -> RIVER.isColumnWater(p.getX(), p.getZ())).toList();
            assertFalse(wet.isEmpty(), "两岸之间仍有必须经过的水口");
            assertTrue(wet.stream().allMatch(p -> p.getZ() >= 48));
            assertSame(original, PlannedRoute.alternativesOf(result).getFirst());
            assertSame(alternative, PlannedRoute.alternativesOf(result).getLast());
        }
    }

    @Test void dryRoadAndShortCrossingSkipBothTheSearchAndTheSurvey() {
        for (int radius : new int[]{-1, 8}) {
            var field = new Terrain((x, z) -> Math.abs(x) <= radius);
            var original = field.draft();
            assertSame(original, field.review().compare(original,
                    (a, b, terrain, grid) -> fail("不应另启选线"), probes -> fail("不应精采")));
        }
    }

    @Test void secondPassRechecksTheAcceptedBankWithoutSearchingItAgain() {
        try (var ignored = BenchmarkPlanningScope.openWithoutStructures()) {
            var cache = new InitialBandSolveReuse();
            var field = new Terrain((x, z) -> Math.abs(x) <= 28 && Math.abs(z) <= 14);
            var original = field.draft();
            var bank = cache.inPass(false, null, null,
                    () -> field.review().compare(original, ShorelineRouteTest::search, field::columns));
            assertNotSame(original, bank);
            var replay = cache.inPass(true, null, null, () -> field.review().compare(original,
                    (a, b, terrain, grid) -> fail("同一已核实岸线无需重搜"), field::columns));
            assertEquals(bank, replay);
            assertSame(original, PlannedRoute.alternativesOf(replay).getFirst());
            var missing = cache.inPass(true, null, null, () -> field.review().compare(original,
                    (a, b, terrain, grid) -> List.of(), probes -> Map.of()));
            assertSame(original, missing, "缺少本轮地形证据时旧折线不得直接通过");
        }
    }

    @Test void surveyedDryBankOverridesCoarseWaterForScoringAndRepeatSearch() {
        var coarse = new Terrain((x, z) -> Math.abs(x) <= 28);
        var actual = new Terrain((x, z) -> Math.abs(x) <= 28 && Math.abs(z) <= 10);
        var bridge = coarse.draft();
        var edge = new StructureConnection(bridge.getFirst(), bridge.getLast());
        var cache = new InitialBandSolveReuse();
        var detours = new ArrayList<BlockPos>();
        var costs = new ArrayList<Double>();
        try (var ignored = BenchmarkPlanningScope.openWithoutStructures()) {
            for (boolean replay : List.of(false, true)) {
                var inputs = new VillageLandingInputs(point -> fail(), actual::columns);
                var search = new VillageLandingSearch(null, edge, new PathfindingCostConfig().withPathGridStep(4),
                        null, coarse, 4, (from, to, width, level, sampler, terrain, config) -> {
                            if (from.equals(bridge.getFirst())) return PathResult.raw(bridge);
                            detours.add(from);
                            return PathResult.raw(List.of(from, new BlockPos(-32, 65, 16), new BlockPos(32, 65, 16), to));
                        }, StreamsReflowingCompat.openSession(null), inputs);
                var selected = cache.inPass(replay, null, null, () -> inputs.inScope(() -> RawPathSearch.measure(
                        () -> search.find(edge.from(), edge.to(), null, null, inputs::sample, null, false))));
                assertTrue(selected.score().surveyedBank());
                assertTrue(selected.path().stream().noneMatch(p -> actual.isColumnWater(p.getX(), p.getZ())));
                assertEquals(bridge, PlannedRoute.alternativesOf(selected.path()).getFirst());
                costs.add(selected.score().crossingCost());
            }
            assertAll(
                    () -> assertEquals(List.of(0.0, 0.0), costs, "精采干岸仍在粗图水带内，过水代价应归零"),
                    () -> assertEquals(1, detours.size(), "复核旧岸线后无需在同一条干岸上重复选线"));
        } finally {
            RouteProfileTendency.clear(edge);
        }
    }

    @Test void aBuildingFarBeyondTheShoreDoesNotDiscardTheDryBankOrTheOriginalBridge() {
        var field = new Terrain((x, z) -> Math.abs(x) <= 28 && Math.abs(z) <= 14);
        var bridge = field.draft();
        var edge = new StructureConnection(bridge.getFirst(), bridge.getLast());
        var settings = ConfigService.get().snapshot();
        settings.planning().setCoarseHeightAwareEnabled(false);
        var checkpoint = new CoarseCorridorPlanningAdapter.DraftCheckpoint();
        var inputs = new VillageLandingInputs(point -> CoarseSurfacePreferenceTest.dry(65), field::columns);
        var building = FootprintStructureFixture.snapshot(bridge.getLast());
        try (var ignored = ConfigService.useRouteSettings(settings)) {
            var search = new VillageLandingSearch(null, edge, settings.pathfindingCost().withPathGridStep(4),
                    null, field, 4, (a, b, width, level, cache, terrain, config) -> PathResult.raw(
                            a.equals(bridge.getFirst()) ? bridge : search(a, b, terrain, 4)),
                    StreamsReflowingCompat.openSession(null), inputs);
            var selected = FootprintStructureFixture.withSnapshot(building, () -> RawPathSearch.measure(
                    () -> search.find(bridge.getFirst(), bridge.getLast(), null, null, inputs::sample, checkpoint, false)));
            assertTrue(selected.score().blocked(), "远端建筑仍须交给精修处理");
            assertTrue(selected.score().surveyedBank());
            assertTrue(selected.path().stream().noneMatch(p -> field.isColumnWater(p.getX(), p.getZ())));
            assertEquals(bridge, PlannedRoute.alternativesOf(selected.path()).getFirst());
            var saved = checkpoint.seal().result();
            assertEquals(selected, saved);
            assertEquals(bridge, PlannedRoute.alternativesOf(saved.path()).getFirst());
        } finally {
            RouteProfileTendency.clear(edge);
        }
    }

    @Test void widerCorridorAndTimeoutCompareTheChosenBankAgainstOtherVillageEntrances() {
        var bridge = RIVER.draft();
        var bank = (PlannedRoute) new PlannedRoute(List.of(bridge.getFirst(), new BlockPos(0, 65, 56),
                bridge.getLast()), java.util.Collections.nCopies(3, PlannedRoute.Mode.ROAD)).withAlternatives(List.of(bridge));
        var prior = new PlannedRoute(List.of(bridge.getFirst(), new BlockPos(0, 65, -4), bridge.getLast()),
                List.of(PlannedRoute.Mode.ROAD, PlannedRoute.Mode.BRIDGE, PlannedRoute.Mode.ROAD));
        for (boolean blocked : List.of(true, false)) {
            var first = new RawPathSearch.Draft(prior, new DraftScore(2.5, blocked, 320, false));
            var dry = new RawPathSearch.Draft(bank, new DraftScore(2.5, blocked, 0, true));
            var chosen = CoarseCorridorPlanningAdapter.chooseWider(first, dry);
            assertEquals(bank, chosen.path());
            assertEquals(List.of(bridge, prior), PlannedRoute.alternativesOf(chosen.path()));
            assertSame(chosen, CoarseCorridorPlanningAdapter.chooseWider(chosen, first));
            var checkpoint = new CoarseCorridorPlanningAdapter.DraftCheckpoint();
            checkpoint.offer(first, RouteProfileTendency.Tendency.TUNNEL_FIRST);
            checkpoint.offer(dry, RouteProfileTendency.Tendency.BRIDGE_FIRST, true);
            // 正式交接会再次提交沿岸稿，超时前保留的其他入口也应随稿交接。
            checkpoint.offer(dry, RouteProfileTendency.Tendency.BRIDGE_FIRST, true);
            checkpoint.offer(first, RouteProfileTendency.Tendency.TUNNEL_FIRST, true);
            var handoff = checkpoint.seal();
            assertEquals(chosen, handoff.result());
            assertEquals(List.of(bridge, prior), PlannedRoute.alternativesOf(handoff.result().path()));
            assertEquals(RouteProfileTendency.Tendency.BRIDGE_FIRST, handoff.tendency());
            var other = new RawPathSearch.Draft(prior, new DraftScore(1, !blocked, 100, false));
            assertSame(blocked ? other : dry, CoarseCorridorPlanningAdapter.chooseWider(dry, other));
        }
    }

    @Test void oversizedCrossingsLeaveBothSearchesAvailableInEitherDirection() {
        var field = new Terrain((x, z) -> false);
        var points = IntStream.rangeClosed(0, 4000).mapToObj(x -> new BlockPos(x, 65, 0)).toList();
        // 前两段含引道分别长 1128、1025，后三段含引道长 1024、327、223。最后一段水宽 96。
        var modes = points.stream().map(point -> {
            int x = point.getX();
            boolean bridge = x >= 100 && x <= 1100 || x >= 1300 && x <= 2197
                    || x >= 2400 && x <= 3296 || x >= 3450 && x <= 3649 || x >= 3790 && x <= 3885;
            return bridge ? PlannedRoute.Mode.BRIDGE : PlannedRoute.Mode.ROAD;
        }).toList();
        var original = new PlannedRoute(points, modes);
        for (var path : List.of(original, original.reversed())) {
            var widths = new ArrayList<Integer>();
            assertSame(path, field.review().compare(path, (a, b, terrain, grid) -> {
                widths.add(Math.abs(b.getX() - a.getX()));
                return null;
            }, probes -> fail("搜索未返回候选，无需补采")));
            assertEquals(List.of(327, 1024), widths.stream().sorted().toList());
        }
    }

    @Test void changedDepthOrMissingSurveyColumnPreventsWholeDraftReuse() {
        var point = new BlockPos(8, 0, 12);
        var first = new VillageLandingInputs(p -> fail("沿岸列已经合批查过"),
                probes -> Map.of(point, new CoarseVillageLanding.Column(63, 2)));
        first.survey(List.of(point));
        var saved = first.capture();
        assertTrue(first.unchanged(saved));
        var next = new VillageLandingInputs(p -> new CoarseVillageLanding.Column(63, 8), probes -> Map.of());
        assertFalse(next.unchanged(saved));
        next.survey(List.of(point.east()));
        assertNull(next.capture());
        var stopped = new VillageLandingInputs(p -> fail(), probes -> { throw new CancellationException(); });
        assertThrows(CancellationException.class, () -> stopped.survey(List.of(point)));
    }

    @Test void exactApproachesRemoveAFalseCliffWhereALowCoarseColumnWasStillInTheRiver() {
        var field = new Terrain((x, z) -> Math.abs(x) <= 28, true);
        var actual = new Terrain((x, z) -> Math.abs(x) <= 40);
        var path = field.draft();
        var config = new PathfindingCostConfig().withPathGridStep(4).forCoarseDetourDisk();
        var rough = CoarseTerrainProfilePlanner.applyCoarseTerrainModes(path, field, config, null);
        assertTrue(rough.sketch().gradeDeficit() > 0);
        var inputs = new VillageLandingInputs(p -> fail("必须合批确认岸线"), actual::columns);
        var checked = inputs.inScope(() ->
                CoarseTerrainProfilePlanner.applyCoarseTerrainModes(path, field, config, null));
        assertEquals(0, checked.sketch().gradeDeficit());
        assertEquals(CoarseRouteSketch.BRIDGE, checked.sketch().modes()[48 + 10]);
        assertFalse(inputs.capture().isEmpty());
        var unavailable = new VillageLandingInputs(p -> fail(), probes -> { throw new IllegalStateException(); });
        var fallback = unavailable.inScope(() ->
                CoarseTerrainProfilePlanner.applyCoarseTerrainModes(path, field, config, null));
        assertEquals(rough.sketch().gradeDeficit(), fallback.sketch().gradeDeficit());
        assertNull(unavailable.capture());
    }

    @Test void confirmedVillageThirtyNineBlocksAboveBothDensityGridsChecksOnlyTheApproach() {
        for (int step : new int[]{4, 8}) {
            var field = new PathTerrainField() {
                public int seaLevel() { return 63; }
                public int height(int x, int z) { return x <= 64 ? 268 : 307; }
                public int oceanFloor(int x, int z) { return height(x, z); }
                public int verticalSampleStep() { return 4; }
                public boolean isColumnWater(int x, int z) { return false; }
                public boolean isNearWater(int x, int z, int distance) { return false; }
                public Holder<Biome> biome(int x, int z) { return null; }
                public boolean contains(int x, int z) { return true; }
                public int step() { return step; }
            };
            var path = IntStream.rangeClosed(0, 128 / step)
                    .mapToObj(i -> new BlockPos(i * step, 307, 0)).toList();
            var checked = new ConfirmedLandingTerrain(field, path.getFirst(), null);
            var config = new PathfindingCostConfig().withPathGridStep(step).forCoarseDetourDisk();
            for (var line : List.of(path, path.reversed())) {
                var rough = CoarseTerrainProfilePlanner.applyCoarseTerrainModes(line, checked, config, null);
                assertTrue(rough.sketch().gradeDeficit() > 0);
                var inputs = new VillageLandingInputs(p -> fail("村口引道应合批补采"), probes -> {
                    var columns = new HashMap<BlockPos, CoarseVillageLanding.Column>();
                    for (var p : probes) {
                        assertTrue(p.getX() > 0 && p.getX() <= 64);
                        columns.put(p, new CoarseVillageLanding.Column(307, 0));
                    }
                    return columns;
                });
                var profile = inputs.inScope(() ->
                        CoarseTerrainProfilePlanner.applyCoarseTerrainModes(line, checked, config, null));
                assertEquals(64 / step, inputs.capture().size());
                assertEquals(0, profile.sketch().gradeDeficit());
                assertEquals(line, profile.stations());
            }
        }
    }

    @Test void sparseLowGroundChecksFindAShortUnmarkedCrossingAndSurveyBothShoulders() {
        try (var ignored = BenchmarkPlanningScope.openWithoutStructures()) {
            var field = new Terrain((x, z) -> false, true);
            var original = field.draft();
            var wet = new Terrain((x, z) -> Math.abs(x) <= 28 && Math.abs(z) <= 14);
            var result = field.review().compare(original, (a, b, terrain, grid) -> fail("短跨应先找到岸线"),
                    wet::columns);
            assertSame(original, PlannedRoute.alternativesOf(result).getFirst());
            assertTrue(result.stream().noneMatch(p -> wet.isColumnWater(p.getX(), p.getZ())));
            assertEquals(original.getFirst(), result.getFirst());
            assertEquals(original.getLast(), result.getLast());
        }
    }

    @Test void aMissingPeripheralColumnOnlyBlocksFootprintsThatActuallyNeedIt() {
        try (var ignored = BenchmarkPlanningScope.openWithoutStructures()) {
            var field = new Terrain((x, z) -> false, true);
            var wet = new Terrain((x, z) -> Math.abs(x) <= 28 && Math.abs(z) <= 14);
            var original = field.draft();
            ShorelineRoute.Search fallback = (a, b, terrain, grid) -> List.of();
            var baseline = field.review().compare(original, fallback, wet::columns);
            assertNotSame(original, baseline);
            // 粗网中心和细网点各缺一列，均位于可行岸线的另一侧。
            int otherBank = baseline.stream().filter(p -> p.getX() == 0).findFirst().orElseThrow().getZ() > 0 ? -1 : 1;
            for (var absent : List.of(new BlockPos(0, 0, 28 * otherBank), new BlockPos(-51, 0, 7 * otherBank),
                    new BlockPos(-52, 0, 0), new BlockPos(-52, 0, 1))) {
                var requested = new java.util.HashSet<BlockPos>();
                var inputs = new VillageLandingInputs(p -> fail(), probes -> {
                    requested.addAll(probes);
                    var samples = wet.columns(probes);
                    samples.remove(absent);
                    return samples;
                });
                var result = field.review().compare(original, fallback, inputs::survey);
                assertTrue(requested.contains(absent), "缺列须实际参与调查 " + absent);
                assertNull(inputs.capture(), "缺列后不能将整稿当作证据齐全的结果复用");
                if (Math.abs(absent.getZ()) <= 2) assertSame(original, result, "端点和路肩需有完整证据");
                else assertEquals(baseline, result, "外围缺列不影响两岸间的路线");
            }
        }
    }

    @Test void incompleteBackendShoreBatchStillProvidesKnownColumns() {
        var missing = new BlockPos(5, 0, 1);
        var points = List.of(missing.east(), missing, missing.west(), missing.north());
        var requests = new ArrayList<List<BlockPos>>();
        var sampler = AccurateSamplerFixture.create(new AccurateHeightBackend() {
            public String backendName() { return "shoreline"; }
            public Map<Long, AccurateHeightChunk> sampleChunks(Collection<Long> keys) { return fail(); }
            public Map<Long, AccurateHeightSample> samplePositions(Collection<BlockPos> probes) {
                requests.add(List.copyOf(probes));
                var known = new HashMap<Long, AccurateHeightSample>();
                for (var p : probes) {
                    if (!p.equals(missing)) known.put(AccurateHeightSample.key(p.getX(), p.getZ()),
                            new AccurateHeightSample(65, 65, 65));
                }
                return known;
            }
        });
        var inputs = new VillageLandingInputs(p -> fail(), probes -> CoarseVillageLanding.sampleShore(
                probes, sampler, StreamsReflowingCompat.openSession(null)));
        var sampled = inputs.survey(points);
        assertEquals(3, sampled.size());
        assertFalse(sampled.containsKey(missing));
        assertEquals(1, requests.size(), "外围缺列不能带动整批重复求解");
        assertNull(inputs.capture());
        assertThrows(IllegalStateException.class, () -> sampler.samplePositions(points), "精修采样仍需完整数据");
        assertEquals(List.of(missing), requests.getLast(), "精修只重查未知列");
    }

    @Test void shortCoastalRoadAcceptsShallowShoulderButRejectsDeepFillAndExcessCut() {
        try (var ignored = BenchmarkPlanningScope.openWithoutStructures()) {
            var field = new Terrain((x, z) -> Math.abs(x) <= 28 && Math.abs(z) <= 10);
            var original = field.draft();
            ShorelineRoute.Search detour = (a, b, terrain, grid) -> List.of(a,
                    new BlockPos(-32, 65, 16), new BlockPos(32, 65, 16), b);
            for (int depth : new int[]{1, 8}) {
                for (int cut : new int[]{7, 11}) {
                    var result = field.review().compare(original, detour, probes -> {
                        var columns = field.columns(probes);
                        // 五格路幅的里侧贴着一小片浅水，另一侧需要挖掉岸上的土坡。
                        columns.replaceAll((p, c) -> {
                            if (Math.abs(p.getX()) > 3) return c;
                            if (p.getZ() == 14) return new CoarseVillageLanding.Column(63, depth);
                            if (p.getZ() == 18) return new CoarseVillageLanding.Column(65 + cut, 0);
                            return c;
                        });
                        return columns;
                    });
                    if (depth == 1 && cut == 7) {
                        assertNotSame(original, result);
                        assertTrue(result.stream().noneMatch(p -> field.isColumnWater(p.getX(), p.getZ())));
                    } else {
                        assertSame(original, result);
                    }
                }
            }
        }
    }

    @Test void missingColumnsSteepShouldersAndAnUnavoidableWideSpanRetainTheBridge() {
        try (var ignored = BenchmarkPlanningScope.openWithoutStructures()) {
            var original = RIVER.draft();
            var review = RIVER.review();
            assertSame(original, review.compare(original, ShorelineRouteTest::search, probes -> Map.of()));
            assertSame(original, review.compare(original, ShorelineRouteTest::search, probes -> {
                var samples = RIVER.columns(probes);
                // 在绕岸线路中部布置陡坎，路中心和横向两格不能同时落在同一高程。
                samples.replaceAll((p, column) -> p.getZ() > 32 && column.dry() && Math.floorMod(p.getX(), 4) >= 2
                        ? new CoarseVillageLanding.Column(94, true) : column);
                return samples;
            }));
            var wide = new Terrain((x, z) -> Math.abs(x) <= 64);
            assertSame(original, review.compare(original, ShorelineRouteTest::search, wide::columns));
            assertSame(original, review.compare(original, (a, b, field, grid) -> List.of(),
                    probes -> fail("没有候选时无需精采")));
        }
    }

    private static List<BlockPos> search(BlockPos from, BlockPos to, PathTerrainField field, int grid) {
        var config = new PathfindingCostConfig().withPathGridStep(grid).forCoarseDetourDisk();
        var path = new BandPathfinder().findRawPath(from, to, null, null, field, config);
        assertTrue(path.success());
        return path.rawPath();
    }

    private record Terrain(BiPredicate<Integer, Integer> wet, boolean coarse) implements PathTerrainField {
        Terrain(BiPredicate<Integer, Integer> wet) { this(wet, false); }
        public int seaLevel() { return 63; }
        public int height(int x, int z) {
            if (isColumnWater(x, z)) return 63;
            return coarse && Math.abs(x) <= 48 ? 48 : 65;
        }
        public int oceanFloor(int x, int z) { return isColumnWater(x, z) ? 55 : height(x, z); }
        public int verticalSampleStep() { return coarse ? 4 : 1; }
        public boolean isColumnWater(int x, int z) { return wet.test(x, z); }
        public boolean isNearWater(int x, int z, int distance) { return isColumnWater(x, z); }
        public Holder<Biome> biome(int x, int z) { return null; }
        public boolean contains(int x, int z) { return Math.abs(x) <= 320 && Math.abs(z) <= 192; }
        public int step() { return 4; }

        ShorelineRoute review() { return new ShorelineRoute(this, 5, 1.6, 20); }

        PlannedRoute draft() {
            var path = IntStream.rangeClosed(-48, 48).mapToObj(i -> new BlockPos(i * 4, 65, 0)).toList();
            return new PlannedRoute(path, path.stream().map(p -> isColumnWater(p.getX(), p.getZ())
                    ? PlannedRoute.Mode.BRIDGE : PlannedRoute.Mode.ROAD).toList());
        }

        Map<BlockPos, CoarseVillageLanding.Column> columns(List<BlockPos> probes) {
            var result = new HashMap<BlockPos, CoarseVillageLanding.Column>();
            for (var p : probes) {
                int x = p.getX(), z = p.getZ();
                result.put(p, new CoarseVillageLanding.Column(height(x, z), height(x, z) - oceanFloor(x, z)));
            }
            return result;
        }
    }
}
