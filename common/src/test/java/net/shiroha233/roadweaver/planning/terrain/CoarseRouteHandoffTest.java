package net.shiroha233.roadweaver.planning.terrain;

import java.util.List;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.solverbridge.BandPathfinder;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.PlannedRoute;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathfinding.impl.CorridorBan;
import net.shiroha233.roadweaver.pathfinding.PathResult;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseRegionBounds;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainRegion;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainTile;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainTileKey;
import net.shiroha233.roadweaver.planning.RouteProfileTendency;
import net.shiroha233.roadweaver.planning.terrain.CoarseSurfacePreferenceTest.Field;
import net.shiroha233.roadweaver.planning.terrain.CoarseSurfacePreferenceTest.QuantizedSlope;
import org.junit.jupiter.api.Test;
import static net.shiroha233.roadweaver.planning.terrain.CoarseSurfacePreferenceTest.config;
import static net.shiroha233.roadweaver.planning.terrain.CoarseSurfacePreferenceTest.dry;
import static org.junit.jupiter.api.Assertions.*;

/** 从实际粗搜入口验证村口与路面类型，避免用最终精修掩盖粗稿计算错误。 */
final class CoarseRouteHandoffTest {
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

    @Test void frontierRetryKeepsTheUnchangedLegAndItsCrossing() {
        var points = IntStream.rangeClosed(0, 20).mapToObj(i -> new BlockPos(i * 4, 80, 0)).toList();
        var modes = new java.util.ArrayList<>(java.util.Collections.nCopies(points.size(), PlannedRoute.Mode.ROAD));
        modes.set(8, PlannedRoute.Mode.BRIDGE);
        modes.set(9, PlannedRoute.Mode.BRIDGE);
        var draft = new PlannedRoute(points, modes);
        var dimension = net.minecraft.resources.ResourceLocation.withDefaultNamespace("overworld");
        var nearby = net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainTileKey
                .forBlock(dimension, 32, 16, 4, 1);
        var remote = net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainTileKey
                .forBlock(dimension, 128, -128, 4, 1);
        assertFalse(CoarseFrontierRetry.touchesDraft(draft, List.of(remote), 16));
        assertTrue(CoarseFrontierRetry.touchesDraft(draft, List.of(nearby), 16));
        var window = CoarseFrontierRetry.Window.near(draft, List.of(nearby), 0);
        assertNull(window, "补片投影不应凭空切到另一侧走廊");
        var adjacent = net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainTileKey
                .forBlock(dimension, 32, 0, 4, 1);
        window = CoarseFrontierRetry.Window.near(draft, List.of(adjacent), 0);
        assertEquals(new CoarseFrontierRetry.Window(7, 12), window);
        assertSame(PlannedRoute.Mode.ROAD, draft.modeAt(window.first()));
        assertSame(PlannedRoute.Mode.ROAD, draft.modeAt(window.last()));
    }

    @Test void frontierSpliceKeepsBothRetainedLegsAndHandsOffTheFirstDraftAsFallback() {
        var points = IntStream.rangeClosed(0, 20).mapToObj(i -> new BlockPos(i * 4, 80, 0)).toList();
        var route = new PlannedRoute(points, java.util.Collections.nCopies(points.size(), PlannedRoute.Mode.ROAD));
        var window = new CoarseFrontierRetry.Window(6, 10);
        var section = List.of(points.get(6), new BlockPos(28, 80, 4), new BlockPos(32, 80, 4),
                new BlockPos(36, 80, 4), points.get(10));
        var replacement = new PlannedRoute(section, java.util.Collections.nCopies(section.size(), PlannedRoute.Mode.ROAD));
        var first = new RawPathSearch.Draft(route, 12);
        var improved = CoarseFrontierRetry.merge(first, route, new RawPathSearch.Draft(replacement, 0), window,
                new Field((x, z) -> 80, false), config(), null);
        assertEquals(0, improved.deficit());
        assertEquals(points.subList(0, 6), improved.path().subList(0, 6));
        assertEquals(section, improved.path().subList(6, 11));
        assertEquals(points.subList(11, points.size()), improved.path().subList(11, points.size()));
        assertSame(route, PlannedRoute.alternativesOf(improved.path()).getFirst());
    }

    @Test void aConcentratedGradeDeficitRefinesOnlyTheAffectedStationsInBothDirections() {
        var terrain = ridgeTerrain();
        var config = config().withPathGridStep(4);
        var line = IntStream.rangeClosed(0, 64)
                .mapToObj(i -> new BlockPos(256 + i * 8, i == 32 ? 84 : 64, 512)).toList();
        var modes = java.util.Collections.nCopies(line.size(), PlannedRoute.Mode.ROAD);
        for (var points : List.of(line, line.reversed())) {
            var otherGate = new PlannedRoute(List.of(points.getFirst().north(), points.getLast().north()),
                    java.util.Collections.nCopies(2, PlannedRoute.Mode.ROAD));
            var road = (PlannedRoute) new PlannedRoute(points, modes).withAlternatives(List.of(otherGate));
            var edge = new StructureConnection(road.getFirst(), road.getLast());
            var sketch = CoarseTerrainProfilePlanner.applyHeightAwareModes(road, terrain, config, null).sketch();
            assertEquals(32, sketch.firstWorst());
            assertEquals(32, sketch.lastWorst());
            assertTrue(sketch.gradeDeficit() > 0 && sketch.gradeDeficit() < 12);
            var first = new RawPathSearch.Draft(road, sketch.gradeDeficit());
            var window = CoarseFrontierRetry.Window.grade(road, sketch, 256);
            assertNotNull(window);
            assertTrue(window.first() > 0 && window.last() < road.size() - 1);
            var improved = CoarseFrontierRetry.tryGradeSplice(null, edge, config, null, first, terrain, 256);
            assertEquals(0, improved.deficit());
            assertEquals(road.subList(0, window.first() + 1), improved.path().subList(0, window.first() + 1));
            int suffix = road.size() - window.last();
            int end = improved.path().size();
            assertEquals(road.subList(window.last(), road.size()), improved.path().subList(end - suffix, end));
            assertEquals(List.of(road, otherGate), PlannedRoute.alternativesOf(improved.path()));
        }
    }

    @Test void clippedOrScatteredGradeRepairsHandBackTheFirstDraftForWideSearch() {
        var terrain = ridgeTerrain();
        var config = config().withPathGridStep(4);
        var line = IntStream.rangeClosed(0, 64)
                .mapToObj(i -> new BlockPos(256 + i * 8, i == 32 ? 84 : 64, 512)).toList();
        var road = new PlannedRoute(line, java.util.Collections.nCopies(line.size(), PlannedRoute.Mode.ROAD));
        var edge = new StructureConnection(line.getFirst(), line.getLast());
        var sketch = CoarseTerrainProfilePlanner.applyHeightAwareModes(road, terrain, config, null).sketch();
        var first = new RawPathSearch.Draft(road, sketch.gradeDeficit());
        var clipped = terrain.slice(0, 508, 1020, 516);
        assertTrue(CoarseFrontierRetry.touchesBoundary(line, clipped, 4));
        assertSame(first, CoarseFrontierRetry.tryGradeSplice(null, edge, config, null, first, clipped, 256));
        var missingEnd = terrain.slice(0, 0, 640, 1020);
        assertSame(first, CoarseFrontierRetry.tryGradeSplice(null, edge, config, null, first, missingEnd, 256));
        var scattered = new CoarseRouteSketch(sketch.modes(), sketch.heights(), 6, null, 4, 59);
        assertNull(CoarseFrontierRetry.Window.grade(road, scattered, 256));
        var unchanged = new PlannedRoute(line.subList(28, 37), java.util.Collections.nCopies(9, PlannedRoute.Mode.ROAD));
        assertSame(first, CoarseFrontierRetry.merge(first, road, new RawPathSearch.Draft(unchanged, 0),
                new CoarseFrontierRetry.Window(28, 36), terrain, config, null));
    }

    private static CoarseTerrainRegion ridgeTerrain() {
        var dimension = net.minecraft.resources.ResourceLocation.withDefaultNamespace("overworld");
        var key = CoarseTerrainTileKey.forBlock(dimension, 0, 0, 4, 64);
        var heights = new short[key.sampleWidth() * key.sampleHeight()];
        java.util.Arrays.fill(heights, (short) 64);
        heights[128 * key.sampleWidth() + 128] = 84;
        var tile = new CoarseTerrainTile(key, 63, key.sampleWidth(), key.sampleHeight(),
                heights, heights.clone(), new byte[heights.length]);
        return new CoarseTerrainRegion(CoarseRegionBounds.aligned(dimension, 0, 0, 1020, 1020, 4),
                63, java.util.Map.of(key, tile));
    }

    @Test void shelfChecksInteriorColumnsAndKeepsTheOpenCutLimit() {
        var path = IntStream.rangeClosed(0, 16).mapToObj(i -> new BlockPos(i * 4, 80, 0)).toList();
        var sketch = new CoarseRouteSketch(new byte[path.size()], new int[path.size()], 0);
        var initial = new CoarseTerrainProfilePlanner.CoarseProfile(path, path, false, false, sketch);
        // 七格宽的中心和最外两列均为平地，只有左侧第一列需要挖填。
        for (int y : new int[]{75, 91}) {
            var shifted = CoarseSlopeShelf.shift(initial, (x, z) -> x == 32 && z == -1 ? y : 80, 4, 3, 4);
            assertNotNull(shifted, "中间列超出挖填预算时应提供侧移候选");
            assertTrue(shifted.get(8).getZ() > 0);
            assertEquals(path.getFirst(), shifted.getFirst());
            assertEquals(path.getLast(), shifted.getLast());
            var choices = new CoarseRouteChoices(initial);
            choices.offer(new CoarseTerrainProfilePlanner.CoarseProfile(shifted, shifted, false, false, sketch));
            var published = choices.publish(initial, sketch.plannedRoute(path));
            assertEquals(path, published, "原稿继续留给隧道与精修比较");
            assertEquals(List.of(shifted), PlannedRoute.alternativesOf(published));
        }
        assertNull(CoarseSlopeShelf.shift(initial, (x, z) -> x == 32 && z == -1 ? 90 : 80, 4, 3, 4),
                "恰好十格可明挖，保留原始走廊");
    }

    @Test void finerGridRetryFindsAPassageMissedByTheConfiguredGrid() {
        var start = new BlockPos(0, 64, 0);
        var end = new BlockPos(64, 64, 0);
        var ban = CorridorBan.villageBoxes(
                new BoundingBox(24, 55, -16, 40, 90, 1),
                new BoundingBox(24, 55, 7, 40, 90, 24));
        var config = config();
        config.setCorridorBan(ban);
        var solver = new BandPathfinder();
        assertFalse(solver.findPath(start, end, 1, null, null, new PassageTerrain(8), config).success(),
                "8格网格的两侧节点都落在硬禁区内");

        var steps = new java.util.ArrayList<Integer>();
        int step = config.effectivePathGridStep();
        while (step > 1) {
            step = CoarseCorridorPlanningAdapter.nextFineStep(step);
            steps.add(step);
        }
        assertEquals(List.of(4, 2, 1), steps);
        var refined = solver.findPath(start, end, 1, null, null, new PassageTerrain(steps.getFirst()),
                config.withPathGridStep(steps.getFirst()));
        assertTrue(refined.success(), "4格细网格应找到唯一通道");
        assertEquals(start, refined.rawPath().getFirst());
        assertEquals(end, refined.rawPath().getLast());
        assertFalse(ban.intersectsPath(refined.rawPath()));
        assertTrue(refined.rawPath().stream().anyMatch(pos -> pos.getX() >= 24 && pos.getX() <= 40
                        && pos.getZ() >= 2 && pos.getZ() <= 6));
    }

    @Test void singleColumnPassageStopsAtTheFirstAlignedRetryForEveryGridPhase() {
        var ban = CorridorBan.villageBoxes(
                new BoundingBox(24, 55, -16, 40, 90, -1),
                new BoundingBox(24, 55, 1, 40, 90, 24));
        var configured = config();
        configured.setCorridorBan(ban);
        var solver = new BandPathfinder();
        // 两道墙之间只留 z=0。改变起点相对通道的位置，同一条缝依次在不同精度显现。
        int[] expectedSteps = {8, 1, 2, 1, 4, 1, 2, 1};
        for (int phase = 0; phase < expectedSteps.length; phase++) {
            var start = new BlockPos(0, 64, -phase);
            var end = new BlockPos(64, 64, -phase);
            int step = configured.effectivePathGridStep();
            while (true) {
                var route = solver.findPath(start, end, 1, null, null, new PassageTerrain(step),
                        configured.withPathGridStep(step));
                if (route.success()) {
                    assertEquals(expectedSteps[phase], step, "网格偏移 " + phase);
                    assertEquals(start, route.rawPath().getFirst());
                    assertEquals(end, route.rawPath().getLast());
                    assertFalse(ban.intersectsPath(route.rawPath()));
                    break;
                }
                assertTrue(step > 1, "逐格重试仍未通过，网格偏移 " + phase);
                step = CoarseCorridorPlanningAdapter.nextFineStep(step);
            }
        }
    }

    @Test void fineGridCanReachTheOnlyDistantPassageOnAlreadySampledTerrain() {
        var edge = new StructureConnection(new BlockPos(0, 64, 0), new BlockPos(64, 64, 0));
        // 仅 z=546..550 能过，八格采样点 544 和 552 都在墙里。
        var ban = CorridorBan.villageBoxes(new BoundingBox(24, 55, -700, 40, 90, 545),
                new BoundingBox(24, 55, 551, 40, 90, 700));
        var configured = config().forCoarseDetourDisk();
        configured.setCorridorBan(ban);
        configured.setCoarseSearchPadding(640);
        var wide = new PassageTerrain(8, -640, 640);
        try {
            var first = RawPathSearch.measure(() -> RawPathSearch.find(null, edge, configured, null, wide));
            assertNull(first.path());
            var attempts = new java.util.ArrayList<String>();
            var result = CoarseCorridorPlanningAdapter.refineCorridor(8, first, (step, radius) -> {
                attempts.add(step + "/" + radius);
                var terrain = radius == 640 ? wide : new PassageTerrain(step, -radius, radius);
                var retry = configured.forCoarseRetry(terrain.step(), step, radius);
                assertEquals(radius == 640, retry.snapshot().obstacleGridRetry());
                return RawPathSearch.measure(() -> RawPathSearch.find(null, edge, retry, null, terrain));
            });
            assertNotNull(result.path(), attempts::toString);
            assertEquals(List.of("4/256", "2/256", "1/256", "4/640"), attempts);
            assertEquals(edge.from(), result.path().getFirst());
            assertEquals(edge.to(), result.path().getLast());
            assertFalse(ban.intersectsPath(result.path()));
            assertTrue(result.path().stream().anyMatch(pos -> pos.getX() >= 24 && pos.getX() <= 40
                    && pos.getZ() >= 546 && pos.getZ() <= 550));
        } finally {
            RouteProfileTendency.clear(edge);
        }
    }

    @Test void firstFinerGridKeepsTheCoarseCorridorWhenTheOnlyPassageIsBeyond128Blocks() {
        var edge = new StructureConnection(new BlockPos(0, 64, 0), new BlockPos(64, 64, 0));
        var ban = CorridorBan.villageBoxes(new BoundingBox(24, 55, -300, 40, 90, 178),
                new BoundingBox(24, 55, 182, 40, 90, 300));
        var configured = config().forCoarseDetourDisk();
        configured.setCorridorBan(ban);
        for (var direction : List.of(edge, new StructureConnection(edge.to(), edge.from()))) {
            try {
                var first = RawPathSearch.measure(() -> RawPathSearch.find(null, direction, configured, null,
                        new PassageTerrain(8, -256, 256)));
                assertNull(first.path(), "八格节点漏掉 z=179..181 的唯一通道");
                var attempts = new java.util.ArrayList<String>();
                var result = CoarseCorridorPlanningAdapter.refineCorridor(8, first, (step, radius) -> {
                    attempts.add(step + "/" + radius);
                    var terrain = new PassageTerrain(step, -radius, radius);
                    return RawPathSearch.measure(() -> RawPathSearch.find(null, direction,
                            configured.forCoarseRetry(terrain.step(), step, radius), null, terrain));
                });
                assertNotNull(result.path(), attempts::toString);
                assertEquals(List.of("4/256"), attempts);
                assertEquals(direction.from(), result.path().getFirst());
                assertEquals(direction.to(), result.path().getLast());
                assertFalse(ban.intersectsPath(result.path()));
                assertTrue(result.path().stream().anyMatch(pos -> pos.getX() >= 24 && pos.getX() <= 40
                        && pos.getZ() >= 179 && pos.getZ() <= 181));
            } finally {
                RouteProfileTendency.clear(direction);
            }
        }
    }

    @Test void refinementStopsBeforeExpandingACancelledSearch() {
        var miss = new RawPathSearch.Draft(null, 0);
        var attempted = new java.util.ArrayList<Integer>();
        try {
            assertThrows(java.util.concurrent.CancellationException.class, () ->
                    CoarseCorridorPlanningAdapter.refineCorridor(8, miss, (step, radius) -> {
                        attempted.add(step);
                        if (step == 1) Thread.currentThread().interrupt();
                        return miss;
                    }));
            assertTrue(Thread.currentThread().isInterrupted());
            assertEquals(List.of(4, 2, 1), attempted);
        } finally {
            Thread.interrupted();
        }
    }

    @Test void localSpliceKeepsOffGridDeckEndsAndSamplesTheirActualWaterColumns() {
        var owner = new StructureConnection(new BlockPos(0, 64, 0), new BlockPos(112, 64, 0));
        var dry = new BlockPos(11, 65, -3);
        var wet = new BlockPos(61, 66, -3);
        var terrain = new Field((x, z) -> 64, (x, z) -> x == wet.getX() && z == wet.getZ() ? 9 : 0);
        for (boolean reverse : new boolean[]{false, true}) {
            var slice = new StructureConnection(reverse ? wet : dry, reverse ? dry : wet);
            try {
                var result = RawPathSearch.find(null, slice, config(), null, terrain, 0, owner);
                var path = assertInstanceOf(PlannedRoute.class, result);
                assertEquals(slice.from(), path.getFirst());
                assertEquals(slice.to(), path.getLast());
                assertEquals(PlannedRoute.Mode.ROAD, path.modeAt(reverse ? path.size() - 1 : 0));
                assertEquals(PlannedRoute.Mode.SHORT_CROSSING, path.modeAt(reverse ? 0 : path.size() - 1),
                        "原桥面标高只约束接边，不能把水下列改判成已确认的旱地村口");
            } finally {
                RouteProfileTendency.clear(slice);
            }
        }
    }

    @Test void localSpliceCannotReplaceAnUnsampledEndpointWithItsNearestInBoundsNode() {
        var owner = new StructureConnection(new BlockPos(0, 64, 0), new BlockPos(96, 64, 0));
        var slice = new StructureConnection(new BlockPos(16, 64, 0), new BlockPos(65, 64, 0));
        try {
            var terrain = new PassageTerrain(8);
            assertNull(RawPathSearch.find(null, slice, config(), null, terrain, 0, owner));
            var regular = RawPathSearch.find(null, slice, config(), null, terrain);
            assertNotNull(regular);
            assertEquals(new BlockPos(64, 64, 0), regular.getLast(), "整路规划仍按配置网格选端点");
        } finally {
            RouteProfileTendency.clear(slice);
        }
    }

    @Test void missingPinnedEndpointsAreRecordedForTargetedTerrainExpansion() {
        var owner = new StructureConnection(new BlockPos(0, 64, 0), new BlockPos(96, 64, 0));
        var slice = new StructureConnection(new BlockPos(16, 64, 0), new BlockPos(65, 64, 0));
        var missing = new java.util.ArrayList<BlockPos>();
        var result = RawPathSearch.measure(() -> RawPathSearch.find(null, slice, config(), null,
                new PassageTerrain(8), 0, owner), (x, z) -> missing.add(new BlockPos(x, 0, z)));
        assertNull(result.path());
        assertEquals(List.of(new BlockPos(65, 0, 0)), missing,
                "缺失的真实接点须进入补采见证，不能被静默退成普通无路");
    }

    @Test void validEndpointIsRetainedWhenItsSnappedGridNodeFallsOutsideTheSampledArea() {
        var edge = new StructureConnection(new BlockPos(1, 64, 1), new BlockPos(63, 64, 1));
        try {
            var result = RawPathSearch.find(null, edge, config(), null,
                    new PassageTerrain(8, 1, 24));
            assertNotNull(result, "真实端点和中间列都已采齐，最近粗格越界不能拒掉整路");
            assertEquals(edge.from(), result.getFirst());
            assertEquals(edge.to(), result.getLast());
        } finally {
            RouteProfileTendency.clear(edge);
        }
    }

    @Test void mountainClimbUsesDynamicDepthAndTwoBlockVerticalQuantization() {
        assertEquals(new CoarseHeightAwarePlanner.TunnelLayers(68, 3, 2),
                CoarseHeightAwarePlanner.coarseClimbLayers(12, 3, 56.0D, 4));
        assertEquals(new CoarseHeightAwarePlanner.TunnelLayers(96, 2, 2),
                CoarseHeightAwarePlanner.coarseClimbLayers(12, 2, 200.0D, 4));
        assertEquals(new CoarseHeightAwarePlanner.TunnelLayers(80, 2, 1),
                CoarseHeightAwarePlanner.coarseClimbLayers(80, 2, 12.0D, 4));
        assertEquals(new CoarseHeightAwarePlanner.TunnelLayers(48, 2, 1),
                CoarseHeightAwarePlanner.coarseClimbLayers(12, 2, 36.0D, 2));
    }

    @Test void footOfMountainCanEnterADeepBoreBeforeGainingHeight() {
        var grid = config().forCoarseDetourDisk();
        grid.setPathGridStep(4);
        var low = new BlockPos(0, 64, 0);
        var high = new BlockPos(80, 104, 0);
        var terrain = new Field((x, z) -> x == 0 && z == 0 ? 64 : 104, false);
        var result = CoarseHeightAwarePlanner.findCoarseClimb(null, low, high, terrain, grid, 30_000, 36.0D,
                candidate -> true);
        assertNotNull(result.path(), result::outcome);
        assertEquals(low, result.path().getFirst());
        assertEquals(high, result.path().getLast());
        assertTrue(result.path().stream().anyMatch(p -> terrain.height(p.getX(), p.getZ()) - p.getY() >= 36),
                "山脚第一步必须能进入真实深洞，不能被十二格贴地层剪掉");
        assertTrue(result.path().stream().allMatch(p -> terrain.contains(p.getX(), p.getZ())),
                "返回候选全部来自同一份已有地形，探到范围外的边不会凭空产生高度");
    }

    @Test void coarseEnvelopeReplansOnlyTheClimbFromTheLimitingColumn() {
        var line = IntStream.range(0, 5).mapToObj(i -> new BlockPos(i * 4, i < 3 ? 64 : 100, 0)).toList();
        var heights = line.stream().mapToInt(BlockPos::getY).toArray();
        var sketch = CoarseRouteSketch.build(line, heights, heights, new int[5], new int[5],
                new CoarseRouteSketch.Rules(new CoarseRouteSketch.GroundRules(2, 2, 8, 10),
                        new CoarseRouteSketch.GradeRules(0.5, false, null),
                        new CoarseRouteSketch.CrossingRules(12, 6, 2, 2)));
        assertEquals(new CoarseRouteSketch.EndpointClimb(4, 2, 30), sketch.climb());
        // 低点之后需要额外路程，保留前缀。搜索端按低到高传递。
        var detour = List.of(line.get(2), new BlockPos(8, 67, 6), line.getLast());
        var profile = new CoarseTerrainProfilePlanner.CoarseProfile(line, line, false, false, sketch);
        var window = CoarseClimbSplice.findWindow(profile);
        assertNotNull(window);
        assertEquals(line.get(2), window.low());
        assertEquals(line.getLast(), window.high());
        var joined = window.splice(line, detour, 4, 8);
        assertEquals(List.of(line.get(0), line.get(1), detour.get(0), detour.get(1), detour.get(2)), joined);
        assertNull(window.splice(line, List.of(window.low(), line.getFirst(), window.high()), 4, 8));
    }

    @Test void coarseClimbSplicesAcrossARetainedLegOnlyWhenTheWholeWidthClears() {
        var low = new BlockPos(16, 64, 0);
        var high = new BlockPos(8, 81, 12);
        var atLowHeight = List.of(new BlockPos(0, 64, 0), new BlockPos(8, 64, 0), low, high);
        var window = new CoarseClimbSplice.Window(new CoarseRouteSketch.EndpointClimb(3, 2, 12), low, high, 2, 3);
        var roofClear = List.of(low, new BlockPos(24, 68, 0), new BlockPos(24, 72, -12),
                new BlockPos(8, 76, -12), new BlockPos(8, 80, 0), high);
        var joined = window.splice(atLowHeight, roofClear, 4, 8);
        assertNotNull(joined);
        assertEquals(List.of(64, 80), joined.stream().filter(p -> p.getX() == 8 && p.getZ() == 0)
                .map(BlockPos::getY).toList());
        // 折返点的中心列没有重复，但整条接坡的宽度已伸入较高的旧路体积。
        var raised = List.of(new BlockPos(0, 73, 2), new BlockPos(8, 72, 2), low, high);
        assertNull(window.splice(raised, roofClear, 4, 8));
    }

    @Test void lockedEntryProbesOnlyItsNeighborsBeforeSpendingTheCoarseBudget() {
        var goal = new BlockPos(21, 88, -3);
        var terrain = new Field((x, z) -> x == 28 ? 83 : 79, false);
        var usable = new BlockPos(24, 0, -4);
        var sampled = new java.util.HashSet<BlockPos>();
        var check = CoarseClimbLanding.check(terrain, goal, 4, false, 0.5, 12, 3, pos -> {
            sampled.add(pos);
            return dry(pos.equals(usable) ? 84 : 79);
        });
        assertFalse(check.blocked());
        assertEquals(java.util.Set.of(new BlockPos(20, 0, -4), new BlockPos(20, 0, 0),
                usable, new BlockPos(24, 0, 0)), sampled);
        assertEquals(4, check.sampled());
        assertEquals(84, check.terrain().height(usable.getX(), usable.getZ()));
        assertEquals(83, check.terrain().height(28, -4));
        assertTrue(CoarseClimbLanding.check(terrain, goal, 4, false, 0.5, 12, 3, pos -> dry(79)).blocked());
        assertFalse(CoarseClimbLanding.check(terrain, goal, 4, false, 0.5, 12, 3, pos -> null).blocked());
        var alreadyReachable = new Field((x, z) -> 85, false);
        assertSame(alreadyReachable, CoarseClimbLanding.check(alreadyReachable, goal, 4, false, 0.5, 12, 3,
                pos -> fail("可接的粗入口不触发精采")).terrain());
    }

    @Test void lockedEntryMendsASecondRingWhenTheCoarseBoundaryCannotConnect() {
        var goal = new BlockPos(20, 88, 0);
        var field = new Field((x, z) -> x >= 32 ? 82 : 74, false);
        var grid = config().forCoarseDetourDisk();
        grid.setPathGridStep(4);
        var start = new BlockPos(40, 82, 0);
        assertNull(CoarseHeightAwarePlanner.findCoarseClimb(null, start, goal, field, grid, 4_000, 4.0,
                path -> true).path());
        var sampled = new java.util.HashSet<BlockPos>();
        var landing = CoarseClimbLanding.check(field, goal, 4, false, 0.5, 12, 3, pos -> {
            sampled.add(pos);
            int height = pos.getX() == 24 ? 85 : pos.getX() == 28 ? 83 : 74;
            return dry(height);
        });
        assertFalse(landing.blocked());
        assertTrue(sampled.contains(new BlockPos(28, 0, 0)));
        assertTrue(sampled.stream().allMatch(pos -> Math.abs(pos.getX() - 20) <= 8 && Math.abs(pos.getZ()) <= 8));
        var path = CoarseHeightAwarePlanner.findCoarseClimb(null, start, goal, landing.terrain(), grid, 4_000, 4.0,
                candidate -> true).path();
        assertNotNull(path);
        assertEquals(start, path.getFirst());
        assertEquals(goal, path.getLast());
    }

    @Test void diagonalApproachUsesArcLengthAndFillOnBothRings() {
        var goal = new BlockPos(16, 88, 0);
        var field = new Field((x, z) -> x == 8 && z == -8 ? 79 : 74, false);
        // 两条对角边各需下降三格。精测内圈填至 85，外圈粗地形填至 82，刚好相接。
        var inner = new BlockPos(12, 0, -4);
        var arc = CoarseClimbLanding.check(field, goal, 4, true, 0.6, 12, 3,
                pos -> dry(pos.equals(inner) ? 82 : 74));
        assertFalse(arc.blocked());
        assertEquals(8, arc.sampled(), "外圈粗地形已能接坡，只需精采内圈");
        var grid = CoarseClimbLanding.check(field, goal, 4, false, 0.6, 12, 3,
                pos -> dry(pos.equals(inner) ? 82 : 74));
        assertTrue(grid.blocked(), "按网格距离每条边只能下降两格");
    }

    @Test void rejectedCoarseClimbKeepsTheQueueForADifferentApproach() {
        var grid = config();
        grid.setPathGridStep(2);
        var start = new BlockPos(0, 64, 0);
        var exit = new BlockPos(16, 68, 0);
        // 地形足够宽，可从多个方向接近高点。验收首条失败后，必须从原队列交出另一路线。
        var field = new Field((x, z) -> 64 + Math.clamp(x / 4, 0, 4), false);
        var attempts = new java.util.ArrayList<List<BlockPos>>();
        var search = CoarseHeightAwarePlanner.findCoarseClimb(null, start, exit, field,
                grid, 10_000, 4.0D, path -> {
                    attempts.add(path);
                    return attempts.size() == 2;
                });
        assertEquals(2, search.candidates());
        assertNotEquals(attempts.getFirst(), attempts.getLast());
        assertEquals(attempts.getLast(), search.path());
        assertEquals(exit, search.path().getLast());
        assertTrue(search.expanded() <= 10_000);
    }

    @Test void hardClimbContinuesPastItsInitialStateBudgetOnTheSameTerrain() {
        var grid = config().forCoarseDetourDisk();
        grid.setPathGridStep(2);
        var start = new BlockPos(0, 64, 0);
        var exit = new BlockPos(24, 70, 0);
        var field = new Field((x, z) -> 64 + Math.clamp(x / 4, 0, 6), false);
        var baseline = CoarseHeightAwarePlanner.findCoarseClimb(null, start, exit, field, grid, 10_000,
                12, path -> true);
        assertNotNull(baseline.path(), baseline::outcome);
        int initialStates = (baseline.expanded() + 1) / 2;
        var search = CoarseHeightAwarePlanner.findCoarseClimb(null, start, exit, field, grid, initialStates,
                12, path -> true);
        assertEquals(initialStates * 2, search.addedStates());
        assertTrue(search.expanded() > initialStates);
        assertEquals(baseline.expanded(), search.expanded(), "继续展开原队列，首轮状态只计算一次");
        assertEquals(baseline.path(), search.path());
    }

    @Test void coarseClimbCanReturnAboveItsFirstPassButNeedsRoomForBothRoadLegs() {
        var grid = config().forCoarseDetourDisk();
        grid.setPathGridStep(4);
        // 低线从西向东经过交点，沿北侧折返，再从高线向南经过同列。
        var start = new BlockPos(4, 64, 0);
        var exit = new BlockPos(20, 88, 8);
        var terrain = new Field((x, z) -> {
            if (z == 0 && x >= 4 && x <= 40) return x == 20 ? 82 : 64 + (x - 4) / 2;
            if (x == 40 && z >= -16 && z <= 0 || z == -16 && x >= 20 && x <= 40) return 86;
            if (x == 20 && z >= -16 && z <= 8) return 87;
            return 400;
        }, false);
        // 山体占住交点四个斜角，使一次普通转向不能偷走折返后的通道。
        var ban = CorridorBan.NONE;
        for (int x : new int[]{18, 22}) {
            for (int z : new int[]{-2, 2}) ban = ban.withVillageBox(new BoundingBox(x, 0, z, x, 255, z));
        }
        grid.setCorridorBan(ban);
        var appearance = ConfigService.get().roadAppearance();
        int width = appearance.roadWidth();
        int previousClearance = appearance.tunnelClearHeight();
        try {
            appearance.setRoadWidth(3);
            appearance.setTunnelClearHeight(3);
            var search = CoarseHeightAwarePlanner.findCoarseClimb(null, start, exit, terrain, grid, 30_000, 12,
                    path -> true);
            assertNotNull(search.path(), search::outcome);
            var decks = search.path().stream().filter(p -> p.getX() == 20 && p.getZ() == 0).toList();
            assertEquals(2, decks.size());
            assertTrue(decks.getLast().getY() - decks.getFirst().getY() >= 8);

            appearance.setTunnelClearHeight(18);
            assertNull(CoarseHeightAwarePlanner.findCoarseClimb(null, start, exit, terrain, grid, 30_000, 12,
                    path -> true).path(), "更高洞顶与上层坡面相冲突");
        } finally {
            appearance.setTunnelClearHeight(previousClearance);
            appearance.setRoadWidth(width);
        }
    }

    @Test void failedClimbReportsTheUnsampledEdgeItTriedToEnter() {
        var grid = config();
        grid.setPathGridStep(2);
        var start = new BlockPos(0, 64, 0);
        var exit = new BlockPos(16, 68, 0);
        var missing = new java.util.HashSet<BlockPos>();
        // 地形只提供一列正常走廊，拒绝所有送验结果以使搜索真正触到采样边缘。
        var terrain = new QuantizedSlope(x -> 64 + x / 4, 16, 2);
        var draft = RawPathSearch.measure(() -> CoarseHeightAwarePlanner.findCoarseClimb(null, start, exit,
                terrain, grid, 200, 4.0, candidate -> false).path(),
                (x, z) -> missing.add(new BlockPos(x, 0, z)));
        assertNull(draft.path());
        assertTrue(missing.contains(new BlockPos(0, 0, 2)) || missing.contains(new BlockPos(2, 0, 2)));
        assertTrue(missing.stream().noneMatch(pos -> terrain.contains(pos.getX(), pos.getZ())));
        assertNull(RawPathSearch.missingTerrainProbe());
    }

    @Test void failedNearestApproachTriesAllFourSidesAtBothVillagesWithinFivePairs() {
        var terrain = new Field((x, z) -> 80, false);
        var first = new BoundingBox(16, 64, -4, 32, 96, 12);
        var last = new BoundingBox(72, 64, -4, 88, 96, 12);
        var from = new BlockPos(24, 80, 4);
        var to = new BlockPos(80, 80, 4);
        var edge = new StructureConnection(from, to);
        var entries = new java.util.HashSet<Integer>();
        var exits = new java.util.HashSet<Integer>();
        var pairs = new java.util.HashSet<List<BlockPos>>();
        var settings = ConfigService.captureRouteSettings();
        settings.planning().setCoarseHeightAwareEnabled(false);
        try (var scope = ConfigService.useRouteSettings(settings)) {
            var result = new VillageLandingSearch(null, edge, config(), null, terrain, 4,
                    (a, b, width, level, cache, field, cfg) -> {
                        pairs.add(List.of(a, b));
                        entries.add(side(a, first));
                        exits.add(side(b, last));
                        return PathResult.failure();
                    }, StreamsReflowingCompat.openSession(null))
                    .find(from, to, first, last, point -> dry(80), null, false);
            assertNull(result);
            assertEquals(java.util.Set.of(0, 1, 2, 3), entries);
            assertEquals(java.util.Set.of(0, 1, 2, 3), exits);
            assertTrue(pairs.size() <= 5, "同一组入口的建筑硬避让与软避让搜索共用入口名额");
        } finally {
            RouteProfileTendency.clear(edge);
        }
    }

    private static int side(BlockPos point, BoundingBox box) {
        if (point.getX() < box.minX()) return 0;
        if (point.getX() > box.maxX()) return 1;
        return point.getZ() < box.minZ() ? 2 : 3;
    }

    @Test void dryVillagesStartAtTheBoundingBoxIntersectionsBeforeSearching() {
        var grid = config();
        var terrain = new Field((x, z) -> 80, false);
        var from = new BlockPos(16, 80, 0);
        var to = new BlockPos(80, 80, 24);
        var first = new BoundingBox(8, 64, -16, 31, 96, 16);
        var last = new BoundingBox(64, 64, 8, 96, 96, 40);
        var entry = new BlockPos(32, 79, 6);
        var exit = new BlockPos(63, 81, 18);
        var connection = new StructureConnection(from, to);
        var attempts = new java.util.ArrayList<List<BlockPos>>();
        try {
            // 斜线出盒点与村中心、另一端的坐标投影都不同，不能围绕中心先解整段路。
            var draft = RawPathSearch.measure(() -> new VillageLandingSearch(null, connection, grid, null, terrain, 8,
                    (a, b, width, level, cache, field, cfg) -> {
                        attempts.add(List.of(a, b));
                        assertFalse(first.isInside(a), "平面预比较必须从村界外的真实高程开始");
                        assertFalse(last.isInside(b));
                        assertTrue(cfg.corridorBan().intersectsSegment(8, 0, 32, 0));
                        assertTrue(cfg.corridorBan().intersectsSegment(63, 18, 80, 18));
                        return PathResult.raw(List.of(a, new BlockPos(40, 80, 8), new BlockPos(48, 80, 16), b));
                    }, StreamsReflowingCompat.openSession(null))
                    .find(from, to, first, last, point -> dry(point.getX() == 32 ? 79 : 81), null, false));
            assertNotNull(draft.path());
            assertEquals(List.of(entry, exit), attempts.getFirst(), "首选仍是两村连线的精确出盒点");
            assertTrue(attempts.contains(List.of(draft.path().getFirst(), draft.path().getLast())));
            assertEquals(0.0D, draft.deficit());
        } finally {
            RouteProfileTendency.clear(connection);
        }
    }

    @Test void borrowingKeepsTheExactDonorStationWhenBothEndsHaveVillageBoxes() {
        var grid = config();
        grid.setPathGridStep(4);
        var terrain = new Field((x, z) -> 80, false);
        var source = new BlockPos(16, 0, 0);
        var pin = new BlockPos(61, 82, 0);
        var connection = new StructureConnection(source, pin.atY(0));
        var sourceBox = new BoundingBox(8, 64, -8, 31, 96, 8);
        var donorVillage = new BoundingBox(62, 64, -8, 80, 96, 8);
        var entry = new BlockPos(32, 80, 0);
        var checkpoint = new CoarseCorridorPlanningAdapter.DraftCheckpoint();
        var attempts = new java.util.ArrayList<BlockPos>();
        try {
            var path = new VillageLandingSearch(null, connection, grid, null, terrain, 4,
                    (a, b, width, level, cache, field, cfg) -> {
                        attempts.add(a);
                        assertFalse(sourceBox.isInside(a), "源村允许比较四侧入口");
                        assertEquals(pin, b);
                        assertEquals(82, field.height(b.getX(), b.getZ()));
                        assertTrue(cfg.corridorBan().intersectsSegment(16, 0, 32, 0));
                        assertTrue(cfg.corridorBan().intersectsSegment(61, 0, 64, 0));
                        return PathResult.raw(List.of(a, new BlockPos(44, 80, 0), new BlockPos(56, 81, 0), b));
                    }, StreamsReflowingCompat.openSession(null))
                    .find(source.atY(80), pin, sourceBox, donorVillage, point -> dry(80), checkpoint, true);
            assertNotNull(path);
            assertEquals(entry, attempts.getFirst());
            assertTrue(attempts.contains(path.getFirst()));
            assertEquals(pin, path.getLast());
        } finally {
            RouteProfileTendency.clear(connection);
        }
    }

    @Test void aWetBoundaryStaysAtTheIntersectionAndNeedsAnApproach() {
        var grid = config();
        grid.setPathGridStep(4);
        var village = new BlockPos(24, 64, 0);
        var destination = new BlockPos(0, 64, 0);
        var terrain = new Field((x, z) -> x == 16 && z == 0 ? 63 : 64, (x, z) -> x == 16 && z == 0 ? 5 : 0);
        var connection = new StructureConnection(village, destination);
        var box = new BoundingBox(17, 55, -4, 28, 90, 4);
        var route = IntStream.rangeClosed(0, 4)
                .mapToObj(i -> new BlockPos(16 - 4 * i, i == 0 ? 63 : 64, 0)).toList();
        try {
            // 湿口也从盒外精采坐标出发，只有接岸后的方案才算完成。
            var draft = RawPathSearch.measure(() -> new VillageLandingSearch(null, connection, grid, null, terrain, 4,
                    (a, b, width, level, cache, field, cfg) -> {
                        assertEquals(route.getFirst(), a);
                        return PathResult.raw(route);
                    }, StreamsReflowingCompat.openSession(null))
                    .find(village, destination, box, null, point -> point.equals(route.getFirst().atY(0))
                            ? new CoarseVillageLanding.Column(63, false) : null, null, false));
            assertNotNull(draft.path());
            assertEquals(65, draft.path().getFirst().getY(), "草稿已有可抬升的湿站");
            assertTrue(draft.deficit() > 0, "村界湿站不可当成已经接通的干端点");
        } finally {
            RouteProfileTendency.clear(connection);
        }
    }

    @Test void refiningClimbNeighborsPreservesBothEntranceHeightsInEitherDirection() {
        var start = new BlockPos(0, 307, 0);
        var end = new BlockPos(64, 130, 0);
        var middle = new BlockPos(32, 201, 0);
        var coarse = new Field((x, z) -> x < 32 ? 268 : 120, false);
        var pinned = new ConfirmedLandingTerrain(coarse, start, end);
        var refined = new ConfirmedLandingTerrain(pinned, null, null,
                java.util.Map.of(middle.atY(0).asLong(), middle));
        assertEquals(201, refined.height(32, 0));
        int[] forward = {268, 201, 120};
        refined.pinEnds(List.of(start, middle, end), forward);
        assertArrayEquals(new int[]{307, 201, 130}, forward);
        int[] reverse = {120, 201, 268};
        refined.pinEnds(List.of(end, middle, start), reverse);
        assertArrayEquals(new int[]{130, 201, 307}, reverse);
    }

    @Test void realBandAndThreeDimensionalSolverKeepOffGridBoundaryCoordinates() {
        var grid = config();
        grid.setPathGridStep(4);
        var start = new BlockPos(5, 72, 1);
        var exit = new BlockPos(30, 74, 1);
        var left = new BoundingBox(0, 55, -5, 4, 90, 6);
        var right = new BoundingBox(31, 55, -5, 36, 90, 6);
        var field = new Field((x, z) -> 73, false);
        var terrain = new ConfirmedLandingTerrain(field, start, exit);
        var ban = net.shiroha233.roadweaver.pathfinding.impl.CorridorBan.villageBoxes(left, right);
        grid.setCorridorBan(ban);
        // 两端最近的格子有一面贴村。真实寻路器须把短接线算进坡度与禁区，而不是改坐标。
        var band = new BandPathfinder().findRawPath(start, exit, null, null, terrain, grid).rawPath();
        var heights = CoarseHeightAwarePlanner.findAfterPlanarMiss(null, start, exit, terrain, grid, 5_000);
        assertFalse(band.isEmpty(), "平面寻路应能接上盒外的两个真实端点");
        assertNotNull(heights, "三维候选也须用同一对端点");
        for (var route : List.of(band, heights)) {
            assertEquals(start, route.getFirst());
            assertEquals(exit, route.getLast());
            assertFalse(ban.intersectsPath(route));
        }
    }

    @Test void coarseSearchCanFillTheApproachThenClimbThroughAMountain() {
        var grid = config();
        grid.setPathGridStep(2);
        int[] ground = {64, 64, 64, 79, 80, 81, 82, 83, 72};
        var terrain = new QuantizedSlope(x -> ground[x / 2], 16, 2);
        var start = new BlockPos(0, 64, 0);
        var exit = new BlockPos(16, 72, 0);
        var connection = new StructureConnection(start, exit);
        var planning = ConfigService.get().planning();
        int oldFill = planning.surfaceFillMaxBlocks();
        int oldDepth = planning.tunnelDepthBlocks();
        try {
            planning.setTunnelDepthBlocks(12);
            planning.setSurfaceFillMaxBlocks(2);
            var streams = StreamsReflowingCompat.openSession(null);
            // 平面没有可用草稿。唯一可施工的线须先垫高 1、2 格，之后才能进入持续爬升的洞身。
            var draft = RawPathSearch.measure(() -> RawPathSearch.solve(new RawPathSearch.CandidateSearch(null, connection, grid, null, terrain,
                    start, exit, 2, (a, b, w, l, c, t, g) -> PathResult.failure(), streams)));
            var expected = IntStream.rangeClosed(0, 8).mapToObj(i -> new BlockPos(2 * i, 64 + i, 0)).toList();
            assertEquals(expected, draft.path());
            assertEquals(0.0D, draft.deficit());
            var profile = CoarseTerrainProfilePlanner.applyHeightAwareModes(draft.path(), terrain, grid, streams);
            assertArrayEquals(new byte[]{0, 0, 0, 4, 4, 4, 4, 4, 0}, profile.sketch().modes());
            planning.setSurfaceFillMaxBlocks(1);
            assertNull(CoarseHeightAwarePlanner.findAfterPlanarMiss(null, start, exit, terrain, grid, 260_000),
                    "玩家只允许填一格时，不能以违规路基交付同一条线");
        } finally {
            planning.setSurfaceFillMaxBlocks(oldFill);
            planning.setTunnelDepthBlocks(oldDepth);
            RouteProfileTendency.clear(connection);
        }
    }

    private record PassageTerrain(int gridStep, int minZ, int maxZ) implements PathTerrainField {
        PassageTerrain(int gridStep) { this(gridStep, -16, 24); }
        public int seaLevel() { return 63; }
        public int height(int x, int z) { return 64; }
        public int oceanFloor(int x, int z) { return 64; }
        public boolean isColumnWater(int x, int z) { return false; }
        public boolean isNearWater(int x, int z, int distance) { return false; }
        public Holder<Biome> biome(int x, int z) { return null; }
        public boolean contains(int x, int z) { return x >= 0 && x <= 64 && z >= minZ && z <= maxZ; }
        public int step() { return gridStep; }
    }

}
