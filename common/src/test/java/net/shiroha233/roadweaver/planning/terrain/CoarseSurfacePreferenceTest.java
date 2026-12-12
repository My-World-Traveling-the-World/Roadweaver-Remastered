package net.shiroha233.roadweaver.planning.terrain;

import dev.streamsreflowing.api.RiverPlanApi;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntBinaryOperator;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.solverbridge.InitialBandSolveReuse;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.compat.StreamsSamplingFixture;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.PlannedRoute;
import net.shiroha233.roadweaver.pathfinding.PathResult;
import net.shiroha233.roadweaver.pathfinding.sampling.AccuratePathHeightResolver;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseRegionBounds;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainRegion;
import net.shiroha233.roadweaver.pathlogic.structures.FootprintStructureFixture;
import net.shiroha233.roadweaver.pathlogic.structures.PlanningSnapshot;
import net.shiroha233.roadweaver.planning.RouteProfileTendency;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class CoarseSurfacePreferenceTest {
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

    @Test void defaultLegacyUsesCoarseTerrainProfileBeforeExactGrading() {
        System.clearProperty("roadweaver.profileSolver");
        var grid = config();
        grid.setPathGridStep(4);
        var terrain = new Field((x, z) -> x == 0 ? 64 : 100, false);
        var corridor = IntStream.rangeClosed(0, 4)
                .mapToObj(i -> new BlockPos(i * 4, terrain.height(i * 4, 0), 0)).toList();
        var edge = new StructureConnection(corridor.getFirst(), corridor.getLast());
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var draft = RawPathSearch.solve(new RawPathSearch.CandidateSearch(null, edge, grid, null, terrain,
                edge.from(), edge.to(), 4, (a, b, w, l, c, t, g) -> {
                    calls.incrementAndGet();
                    return PathResult.raw(corridor);
                }, StreamsReflowingCompat.openSession(null)));
        assertEquals(List.of(64, 66, 68, 70, 72), draft.stream().map(BlockPos::getY).toList(),
                "默认模式也应给精采交付粗地形规划的连续参考高程");
        assertEquals(2, calls.get(), "高差初稿还需一次三维候选比较");
    }

    @Test void cliffShelfMovesToSupportedSideAndKeepsBothApproaches() {
        var path = IntStream.rangeClosed(0, 16).mapToObj(i -> new BlockPos(i * 4, 80, 0)).toList();
        var terrain = new Field((x, z) -> z < -1 && x >= 20 && x <= 44 ? 70 : 80, (x, z) -> 0);
        var sketch = new CoarseRouteSketch(new byte[path.size()], new int[path.size()], 0);
        var initial = new CoarseTerrainProfilePlanner.CoarseProfile(path, path, false, false, sketch);
        var shifted = CoarseSlopeShelf.shift(initial, terrain::height, 4, 2, 4);
        assertNotNull(shifted);
        assertEquals(path.getFirst(), shifted.getFirst());
        assertEquals(path.getLast(), shifted.getLast());
        assertTrue(shifted.get(7).getZ() >= 2, "初始外侧缺支撑，只能向靠山的一侧走");
        assertNull(CoarseSlopeShelf.shift(initial, (x, z) -> 80, 4, 2, 4));
    }

    @Test void keepsALocallyDifferentCoarseCorridorForFinalPlanning() {
        var path = IntStream.rangeClosed(0, 32).mapToObj(i -> new BlockPos(i * 4, 80, 0)).toList();
        var shelf = new ArrayList<>(path);
        shelf.set(14, path.get(14).offset(0, 0, 5));
        var sketch = new CoarseRouteSketch(new byte[path.size()], new int[path.size()], 0);
        var primary = new CoarseTerrainProfilePlanner.CoarseProfile(path, path, false, false, sketch);
        var choices = new CoarseRouteChoices(primary);
        choices.offer(new CoarseTerrainProfilePlanner.CoarseProfile(shelf, shelf, false, false, sketch));
        choices.offer(new CoarseTerrainProfilePlanner.CoarseProfile(shelf, shelf, false, false, sketch));
        var result = choices.publish(primary, sketch.plannedRoute(path));
        var alternatives = net.shiroha233.roadweaver.core.model.PlannedRoute.alternativesOf(result);
        assertEquals(1, alternatives.size());
        assertEquals(shelf, alternatives.getFirst());
    }

    @Test void foldedRoadLegNeedsSpaceFromBothAllowedHeightIntervals() {
        assertTrue(CoarseHeightAwarePlanner.overlappingFoldHeights(70, 72, 77, 79, 8));
        assertFalse(CoarseHeightAwarePlanner.overlappingFoldHeights(77, 79, 67, 69, 8));
    }

    @Test void coarseRouteGeometryKeepsStrictCrossingsAndRoadWidthChecks() {
        var horizontal = new CoarseRouteGeometry.Segment(0, 0, 10, 0);
        var crossing = new CoarseRouteGeometry.Segment(5, -4, 5, 4);
        var sharedEndpoint = new CoarseRouteGeometry.Segment(10, 0, 14, 4);
        var separated = new CoarseRouteGeometry.Segment(0, 5, 10, 5);

        assertTrue(CoarseRouteGeometry.crosses(horizontal, crossing));
        assertFalse(CoarseRouteGeometry.crosses(horizontal, sharedEndpoint));
        assertTrue(CoarseRouteGeometry.withinWidth(horizontal, separated, 5));
        assertFalse(CoarseRouteGeometry.withinWidth(horizontal, separated, 4));
    }

    @Test void fineSurfaceCanRiseOnAlternatingStationsButNotOnConsecutiveStations() {
        var grid = config();
        grid.setPathGridStep(1);
        var appearance = ConfigService.get().roadAppearance();
        boolean savedArc = appearance.slopeByArcLength();
        try {
            for (boolean byArc : new boolean[]{false, true}) {
                appearance.setSlopeByArcLength(byArc);
                for (int[] heights : new int[][]{{64, 65}, {64, 65, 65, 66}, {64, 65, 64}}) {
                    var route = unitStations(heights);
                    var terrain = new QuantizedSlope(x -> heights[x], heights.length - 1, 1);
                    // 首步升一格和反向回落都合法，不能简单地禁止相邻两步改变高度。
                    assertEquals(route, CoarseHeightAwarePlanner.findSurface(null, route.getFirst(), route.getLast(),
                            terrain, grid, 100, route, 1.0D));
                    assertEquals(route.reversed(), CoarseHeightAwarePlanner.findSurface(null,
                            route.getLast(), route.getFirst(), terrain, grid, 100, route.reversed(), 1.0D));
                    var draft = CoarseTerrainProfilePlanner.applyCoarseTerrainModes(route, terrain, grid, null);
                    assertEquals(0.0D, draft.sketch().gradeDeficit());
                    assertEquals(route, draft.stations());
                }
                int[] heights = {64, 65, 66};
                var cliff = unitStations(heights);
                var terrain = new QuantizedSlope(x -> heights[x], heights.length - 1, 1);
                assertNull(CoarseHeightAwarePlanner.findSurface(null, cliff.getFirst(), cliff.getLast(),
                        terrain, grid, 100, cliff, 1.0D));
                assertEquals(1.0D, CoarseTerrainProfilePlanner.applyCoarseTerrainModes(cliff, terrain, grid, null).sketch().gradeDeficit());
            }
        } finally {
            appearance.setSlopeByArcLength(savedArc);
        }
    }

    @Test void fineTunnelCanChooseTheRequiredOddDepthWithoutANonzeroDeficit() {
        var grid = config();
        grid.setPathGridStep(1);
        var start = new BlockPos(0, 64, 0);
        var exit = new BlockPos(4, 66, 0);
        var terrain = new QuantizedSlope(x -> x == 0 ? 64 : x == 4 ? 66 : 76, 4, 1);
        var path = CoarseHeightAwarePlanner.find(start, exit, terrain, grid, 100, 0.0D);
        assertNotNull(path);
        assertEquals(start, path.getFirst());
        assertEquals(exit, path.getLast());
        // 两个升格之间必须有平步，洞身至少有一列需要 11 格埋深。
        assertEquals(5, path.size());
        assertEquals(65, path.get(2).getY());
        var draft = CoarseTerrainProfilePlanner.applyHeightAwareModes(path, terrain, grid, null);
        assertEquals(0.0D, draft.sketch().gradeDeficit());
        assertEquals(CoarseRouteSketch.TUNNEL, draft.sketch().modes()[2]);
        for (int i = 2; i < path.size(); i++) {
            assertTrue(Math.abs(path.get(i).getY() - path.get(i - 2).getY()) <= 1);
        }
    }

    @Test void fineCoarseGradeHonorsAStricterConfiguredFractionAcrossSeveralStations() {
        var grid = config();
        grid.setPathGridStep(1);
        var plan = ConfigService.get().planning();
        double savedGrade = plan.maxGradeFraction();
        try {
            plan.setMaxGradeFraction(0.25D);
            // 四个行程格内最多跨一个整数台阶，超过四格才能再升。
            for (int[] heights : new int[][]{{64, 65, 65, 65, 65, 66}, {64, 65, 65, 65, 66}}) {
                var route = unitStations(heights);
                var terrain = new QuantizedSlope(x -> heights[x], heights.length - 1, 1);
                var path = CoarseHeightAwarePlanner.findSurface(null, route.getFirst(), route.getLast(),
                        terrain, grid, 100, route, 1.0D);
                var draft = CoarseTerrainProfilePlanner.applyCoarseTerrainModes(route, terrain, grid, null);
                if (heights.length == 6) {
                    assertEquals(route, path);
                    assertEquals(0.0D, draft.sketch().gradeDeficit());
                } else {
                    assertNull(path);
                    assertEquals(1.0D, draft.sketch().gradeDeficit());
                }
            }
        } finally {
            plan.setMaxGradeFraction(savedGrade);
        }
    }

    private static List<BlockPos> unitStations(int[] heights) {
        return IntStream.range(0, heights.length).mapToObj(i -> new BlockPos(i, heights[i], 0)).toList();
    }

    @Test void climbingTunnelNeedsRealHorizontalDistanceInsteadOfWalkingBackOverItsOwnColumns() {
        var grid = config();
        grid.setPathGridStep(4);
        var start = new BlockPos(0, 64, 0);
        var exit = new BlockPos(16, 76, 0);
        // 直线最多升 8 格。狭窄走廊只有来回踩同一列才有 12 格的账面爬升量。
        var straight = new QuantizedSlope(x -> x == 0 ? 64 : 76);
        assertNull(CoarseHeightAwarePlanner.find(start, exit, straight, grid, 4_000, 4.0));

        var broad = new Field((x, z) -> x == 0 && z == 0 ? 64 : 76, false);
        var tunnel = CoarseHeightAwarePlanner.find(start, exit, broad, grid, 6_000, 4.0);
        assertNotNull(tunnel);
        assertEquals(start, tunnel.getFirst());
        assertEquals(exit, tunnel.getLast());
        assertTrue(tunnel.size() >= 7);
        assertEquals(tunnel.size(), tunnel.stream().map(point -> point.atY(0)).distinct().count());
        assertTrue(tunnel.stream().anyMatch(point -> broad.height(point.getX(), point.getZ()) - point.getY() >= 8));
        for (int i = 1; i < tunnel.size(); i++) {
            var from = tunnel.get(i - 1);
            var to = tunnel.get(i);
            assertTrue(Math.abs(to.getY() - from.getY()) <= CoarseRouteSketch.gradeDistance(from, to, false) / 2);
        }
    }

    @Test void ascendingTunnelCanRunPastTheExitAndTurnBackAlongAnotherLeg() {
        var grid = config();
        grid.setPathGridStep(4);
        var start = new BlockPos(0, 64, 0);
        var exit = new BlockPos(16, 76, 12);
        // U 形走廊外是不可达的高岩壁，出口只能从远处拐回来接上。
        var terrain = new Field((x, z) -> {
            if (x == 0 && z == 0) return 64;
            boolean corridor = z == 0 && x >= 0 && x <= 28
                    || x == 28 && z >= 0 && z <= 12
                    || z == 12 && x >= 16 && x <= 28;
            return corridor ? 76 : 300;
        }, false);
        var path = CoarseHeightAwarePlanner.find(start, exit, terrain, grid, 1_000, 4.0);
        assertNotNull(path);
        assertEquals(start, path.getFirst());
        assertEquals(exit, path.getLast());
        assertTrue(path.stream().anyMatch(point -> point.getX() == 28 && point.getZ() > 0));
        assertEquals(path.size(), path.stream().map(point -> point.atY(0)).distinct().count());
        for (int i = 1; i < path.size(); i++) {
            var from = path.get(i - 1);
            var to = path.get(i);
            assertTrue(Math.abs(to.getY() - from.getY()) <= CoarseRouteSketch.gradeDistance(from, to, false) / 2);
        }
    }

    @Test void ascendingTunnelCannotGainLengthByCrossingItsOwnDiagonal() {
        var grid = config();
        grid.setPathGridStep(4);
        var start = new BlockPos(0, 64, 0);
        var exit = new BlockPos(4, 70, 0);
        // 唯一够长的四点走法先经过 (4,4)，再经过 (0,4)，两条斜边会在中间相交。
        var terrain = new Field((x, z) -> {
            if (x == 0 && z == 0) return 64;
            if (x == 4 && z == 0) return 70;
            if (x == 4 && z == 4) return 66;
            if (x == 0 && z == 4) return 68;
            return 300;
        }, false);
        var planning = ConfigService.get().planning();
        int fill = planning.surfaceFillMaxBlocks();
        try {
            // 禁止填方使四点夹具只有交叉走法。允许填方时确实可以从另一侧绕成正常的 U 形坡道。
            planning.setSurfaceFillMaxBlocks(0);
            assertNull(CoarseHeightAwarePlanner.find(start, exit, terrain, grid, 1_000, 4.0));
        } finally {
            planning.setSurfaceFillMaxBlocks(fill);
        }
    }

    @Test void climbingTunnelSearchCanRouteAroundAForbiddenVillageFace() {
        var grid = config();
        grid.setPathGridStep(4);
        var start = new BlockPos(0, 64, 0);
        var exit = new BlockPos(24, 68, 0);
        var terrain = new Field((x, z) -> x == 0 && z == 0 ? 64 : 74, false);
        var ban = net.shiroha233.roadweaver.pathfinding.impl.CorridorBan.villageBoxes(
                new net.minecraft.world.level.levelgen.structure.BoundingBox(8, 0, -5, 16, 128, 5), null);
        assertTrue(ban.intersectsSegment(0, 0, 24, 0));
        grid.setCorridorBan(ban);
        var path = CoarseHeightAwarePlanner.find(start, exit, terrain, grid, 4_000, 4.0);
        assertNotNull(path);
        assertEquals(start, path.getFirst());
        assertEquals(exit, path.getLast());
        assertFalse(ban.intersectsPath(path));
    }

    @Test void steepTunnelApproachCanUseAnOddDepthWithinTheConfiguredLimit() {
        var grid = config();
        grid.setPathGridStep(2);
        var start = new BlockPos(0, 64, 0);
        var exit = new BlockPos(4, 66, 0);
        var terrain = new QuantizedSlope(x -> x == 2 ? 76 : 64 + x / 2);
        assertEquals(12, ConfigService.get().planning().tunnelDepthBlocks());
        // 入口到出口各只允许抬一格。中间必须选 Y=65，即地表下 11 格。
        assertNull(CoarseHeightAwarePlanner.find(start, exit, terrain, grid, 500, 0.0D));
        assertEquals(List.of(start, new BlockPos(2, 65, 0), exit),
                CoarseHeightAwarePlanner.find(start, exit, terrain, grid, 500, 4.0D));
        var deeperMountain = new QuantizedSlope(x -> x == 2 ? 78 : 64 + x / 2);
        assertNull(CoarseHeightAwarePlanner.find(start, exit, deeperMountain, grid, 500, 4.0D));
    }

    @Test void heightAwareSketchKeepsTheSearchedClimbAndReachesTheLockedExit() {
        var terrain = new Field((x, z) -> x == 0 ? 64 : x == 56 ? 84 : 85, false);
        // 山脚进入后沿同一隧道持续爬升，最后一站使用山庄入口高度，不读取入口格的近似地表。
        int[] y = {64, 68, 72, 74, 76, 80, 84, 88};
        var route = IntStream.range(0, y.length).mapToObj(i -> new BlockPos(i * 8, y[i], 0)).toList();
        var profile = CoarseTerrainProfilePlanner.applyHeightAwareModes(route, terrain, config(), null);
        assertEquals(route, profile.stations());
        assertArrayEquals(new byte[]{0, 4, 4, 4, 4, 0, 0, 0}, profile.sketch().modes());
        assertEquals(88, profile.stations().getLast().getY());
    }

    @Test void acceptsOnlyFiniteResidualsThatImproveTheCurrentDraft() {
        // 量化地形留给精采复核，较差候选和没有完成求解的候选都不能换掉原路线。
        assertTrue(RawPathSearch.improvesCoarseGrade(12, 2));
        assertTrue(RawPathSearch.improvesCoarseGrade(0, 0));
        assertFalse(RawPathSearch.improvesCoarseGrade(0, 2));
        assertFalse(RawPathSearch.improvesCoarseGrade(2, 12));
        assertFalse(RawPathSearch.improvesCoarseGrade(12, Double.POSITIVE_INFINITY));
    }

    @Test void coastalVillageChoosesConfirmedDryFace() {
        var box = new net.minecraft.world.level.levelgen.structure.BoundingBox(16, 0, 0, 32, 100, 16);
        // 西边最接近对端，但精采只证实北边有旱地。换面路线不得切穿包围盒。
        var landing = CoarseVillageLanding.candidates(box, new BlockPos(24, 63, 8), new BlockPos(0, 64, 8),
                new Field((x, z) -> 63, false), point -> point.getZ() < 0 ? dry(65) : null).preferred();
        assertTrue(landing.getZ() < 0);
        assertEquals(65, landing.getY());
        var ban = net.shiroha233.roadweaver.pathfinding.impl.CorridorBan.villageBoxes(box, null);
        assertTrue(ban.intersectsSegment(12, 8, 36, 8));
        assertFalse(ban.intersectsSegment(12, -4, 36, -4));
    }

    @Test void coastalApproachUsesTheConfirmedDryColumnButKeepsAdjacentWater() {
        var grid = config();
        grid.setPathGridStep(4);
        var terrain = new Field((x, z) -> x == 4 || x == 20 ? 63 : x == 16 ? 65 : 64,
                (x, z) -> x == 4 || x == 20 ? 5 : 0);
        var outside = new BlockPos(0, 64, 0);
        var village = new BlockPos(28, 64, 0);
        var box = new BoundingBox(21, 55, -4, 32, 90, 4);
        var gate = new BlockPos(20, 68, 0);
        var connection = new StructureConnection(outside, village);
        try {
            assertTrue(terrain.isRoutingWater(gate.getX(), gate.getZ()));
            var streams = StreamsReflowingCompat.openSession(null);
            var draft = RawPathSearch.measure(() -> new VillageLandingSearch(null, connection, grid, null, terrain, 4,
                    (a, b, width, level, cache, field, cfg) -> {
                        // 假寻路只列出站点。确认寻路水代价也读到已核实的村口，同时保持其他水列。
                        assertEquals(gate, b);
                        assertEquals(68, field.height(20, 0));
                        assertFalse(field.isRoutingWater(20, 0));
                        assertTrue(field.isRoutingWater(4, 0));
                        assertTrue(cfg.corridorBan().intersectsSegment(20, 0, 28, 0));
                        return PathResult.raw(IntStream.rangeClosed(0, 5)
                                .mapToObj(i -> new BlockPos(4 * i, field.height(4 * i, 0), 0)).toList());
                    }, streams)
                    .find(outside, village, null, box, point -> point.getX() == 20 && point.getZ() == 0 ? dry(68) : null, null, false));
            assertEquals(0.0D, draft.deficit());
            assertNotNull(draft.path());
            assertEquals(6, draft.path().size());
            assertEquals(gate, draft.path().getLast());
            assertEquals(65, draft.path().get(1).getY(), "真正的过水段仍从水位上方通过");
        } finally {
            RouteProfileTendency.clear(connection);
        }
    }

    @Test void confirmedHighGateKeepsTheMeasuredClimbDeficit() {
        assertHighGateSelection(false);
    }

    @Test void confirmedHighGateLosesToAReachableBoundaryAlternative() {
        assertHighGateSelection(true);
    }

    @Test void villageTriesAnotherSideWhenTheFirstDryGateCannotReachTheRoad() {
        var grid = config();
        grid.setPathGridStep(4);
        var terrain = new Field((x, z) -> x == 16 && z == 0 ? 63 : 64, false);
        var village = new BlockPos(24, 64, 0);
        var outside = new BlockPos(0, 64, 0);
        var box = new BoundingBox(17, 55, -11, 28, 90, 7);
        var steep = new BlockPos(16, 76, 0);
        var north = new BlockPos(17, 64, -12);
        var south = new BlockPos(17, 64, 8);
        var connection = new StructureConnection(village, outside);
        var attempts = new ArrayList<BlockPos>();
        var safe = new ArrayList<>(IntStream.rangeClosed(0, 5)
                .mapToObj(i -> new BlockPos(Math.max(0, 17 - 4 * i), 64, -12)).toList());
        safe.add(new BlockPos(0, 64, -12));
        safe.add(new BlockPos(0, 64, -8));
        safe.add(new BlockPos(0, 64, -4));
        safe.add(outside);
        var planning = ConfigService.get().planning();
        boolean saved = planning.coarseHeightAwareEnabled();
        try {
            planning.setCoarseHeightAwareEnabled(false);
            var draft = RawPathSearch.measure(() -> new VillageLandingSearch(null, connection, grid, null, terrain, 4,
                    (a, b, width, level, cache, field, cfg) -> {
                        if (!attempts.contains(a)) attempts.add(a);
                        if (a.equals(steep)) {
                            // 西侧直接通向对端，但 16 格路长接不下 12 格高差。
                            return PathResult.raw(IntStream.rangeClosed(0, 4)
                                    .mapToObj(i -> new BlockPos(16 - 4 * i, field.height(16 - 4 * i, 0), 0)).toList());
                        }
                        if (a.equals(south)) {
                            // 南侧看似平缓，跨度跨进村庄，必须以包围盒拒绝。
                            return PathResult.raw(List.of(a, new BlockPos(24, 64, 0), b));
                        }
                        assertEquals(north, a);
                        assertNotNull(cfg.corridorBan(), "备选村口必须带包围盒禁入");
                        return PathResult.raw(safe);
                    }, StreamsReflowingCompat.openSession(null))
                    .find(village, outside, box, null, point -> {
                        if (point.getX() == 16 && point.getZ() == 0) return dry(76);
                        if (point.getX() == 17 && (point.getZ() == 8 || point.getZ() == -12)) return dry(64);
                        return null;
                    }, null, false));
            assertEquals(List.of(steep, south, north), attempts);
            assertEquals(safe, draft.path(), "首选和穿村候选均不可用时，选实际能接坡的另一侧");
            assertEquals(0.0D, draft.deficit());
            assertFalse(net.shiroha233.roadweaver.pathfinding.impl.CorridorBan.villageBoxes(box, null)
                    .intersectsPath(draft.path()));
        } finally {
            planning.setCoarseHeightAwareEnabled(saved);
            RouteProfileTendency.clear(connection);
        }
    }

    @Test void villageKeepsAnAlternativeCorridorIfItsCoarseProfileIsUnknown() {
        var grid = config();
        grid.setPathGridStep(4);
        var faultInjected = new java.util.concurrent.atomic.AtomicBoolean();
        var terrain = new Field((x, z) -> 64, (x, z) -> {
            // 首次读到该列时模拟粗剖面探测失败，后续分类仍能读取同一列。
            if (x == 13 && z == -8 && faultInjected.compareAndSet(false, true)) {
                throw new IllegalStateException("粗剖面采样暂不可用");
            }
            return 0;
        });
        var village = new BlockPos(24, 64, 0);
        var outside = new BlockPos(0, 64, 0);
        var box = new BoundingBox(17, 55, -7, 28, 90, 4);
        var preferred = new BlockPos(16, 64, 0);
        var north = new BlockPos(17, 64, -8);
        var connection = new StructureConnection(village, outside);
        var corridor = new ArrayList<>(IntStream.rangeClosed(0, 5)
                .mapToObj(i -> new BlockPos(Math.max(0, 17 - 4 * i), 64, -8)).toList());
        corridor.add(new BlockPos(0, 64, -4));
        corridor.add(outside);
        var attempts = new java.util.LinkedHashSet<BlockPos>();
        var planning = ConfigService.get().planning();
        boolean saved = planning.coarseHeightAwareEnabled();
        try {
            planning.setCoarseHeightAwareEnabled(false);
            var draft = RawPathSearch.measure(() -> new VillageLandingSearch(null, connection, grid, null, terrain, 4,
                    (a, b, width, level, cache, field, cfg) -> {
                        attempts.add(a);
                        return a.equals(north) ? PathResult.raw(corridor) : null;
                    }, StreamsReflowingCompat.openSession(null))
                    .find(village, outside, box, null, point ->
                            point.equals(preferred.atY(0)) || point.equals(north.atY(0)) ? dry(64) : null, null, false));
            assertEquals(List.of(preferred, north), List.copyOf(attempts));
            assertTrue(faultInjected.get());
            assertEquals(Double.POSITIVE_INFINITY, draft.deficit());
            assertEquals(corridor, draft.path(), "坡度未知时保留能交给精修的唯一走廊");
        } finally {
            planning.setCoarseHeightAwareEnabled(saved);
            RouteProfileTendency.clear(connection);
        }
    }

    @Test void reachableCoastalGateDoesNotSampleOtherSidesOrReroute() {
        var grid = config();
        grid.setPathGridStep(4);
        var terrain = new Field((x, z) -> 64, false);
        var village = new BlockPos(24, 64, 0);
        var outside = new BlockPos(0, 64, 0);
        var box = new BoundingBox(17, 55, -4, 28, 90, 4);
        var gate = new BlockPos(16, 64, 0);
        var connection = new StructureConnection(village, outside);
        var route = IntStream.rangeClosed(0, 4).mapToObj(i -> new BlockPos(16 - 4 * i, 64, 0)).toList();
        var samples = new ArrayList<BlockPos>();
        var starts = new ArrayList<BlockPos>();
        try {
            var result = new VillageLandingSearch(null, connection, grid, null, terrain, 4,
                    (a, b, width, level, cache, field, cfg) -> {
                        starts.add(a);
                        return PathResult.raw(route);
                    }, StreamsReflowingCompat.openSession(null))
                    .find(village, outside, box, null, point -> {
                        samples.add(point);
                        return dry(64);
                    }, null, false);
            // 确认可接坡就停止，正常沿海路线不多开任何精采列或搜索。
            assertEquals(route, result);
            assertEquals(List.of(gate), starts);
            assertEquals(List.of(gate.atY(0)), samples);
        } finally {
            RouteProfileTendency.clear(connection);
        }
    }

    @Test void steepDescentToTheVillageAlsoChecksTheOtherFaces() {
        var terrain = new Field((x, z) -> 90, false);
        var village = new BlockPos(24, 90, 0);
        var hillside = new BlockPos(0, 130, 0);
        var box = new BoundingBox(17, 55, -7, 28, 100, 4);
        var candidates = CoarseVillageLanding.candidates(box, village, hillside, terrain, point -> {
            // 两个入口都是旱地。下山来时，北侧较高的坡肩更容易接到高处。
            if (point.getX() == 16 && point.getZ() == 0) return dry(90);
            if (point.getX() == 17 && point.getZ() == -8) return dry(112);
            return null;
        });
        assertEquals(new BlockPos(16, 90, 0), candidates.preferred());
        assertTrue(candidates.options().get().contains(new BlockPos(17, 112, -8)));
    }

    @Test void villageRecoveryCapsTheNumberOfExtraSearchesWhenBothEndsHaveSeveralDryOptions() {
        var grid = config();
        grid.setPathGridStep(4);
        var terrain = new Field((x, z) -> 64, false);
        var start = new BlockPos(24, 64, 8);
        var end = new BlockPos(88, 64, -4);
        var first = new BoundingBox(12, 55, -4, 36, 90, 12);
        var last = new BoundingBox(76, 55, -12, 100, 90, 8);
        var connection = new StructureConnection(start, end);
        var attempts = new java.util.HashSet<List<BlockPos>>();
        var planning = ConfigService.get().planning();
        boolean saved = planning.coarseHeightAwareEnabled();
        try {
            planning.setCoarseHeightAwareEnabled(false);
            var result = new VillageLandingSearch(null, connection, grid, null, terrain, 4,
                    (a, b, width, level, cache, field, cfg) -> {
                        attempts.add(List.of(a, b));
                        return null;
                    }, StreamsReflowingCompat.openSession(null))
                    .find(start, end, first, last, point -> dry(64), null, false);
            // 两头都有多处旱口时仍只试首选和四个额外组合，禁止沿用全组合的计算量。
            assertNull(result);
            assertEquals(5, attempts.size());
            assertTrue(attempts.stream().noneMatch(pair -> pair.contains(start) || pair.contains(end)));
        } finally {
            planning.setCoarseHeightAwareEnabled(saved);
            RouteProfileTendency.clear(connection);
        }
    }

    @Test void sharedBridgeSearchKeepsConnectableRoadAndPinnedEntrances() {
        // 八格粗网格允许平缓的共桥引道。深落差会在引道限长处重新形成断坎。
        var route = IntStream.rangeClosed(0, 80).mapToObj(i -> new BlockPos(i * 8, 70, 0)).toList();
        var first = new RawPathSearch.Draft(route, 0);
        var poor = new RawPathSearch.Draft(route, 4);
        var shared = new net.shiroha233.roadweaver.pathlogic.junction.CrossingNegotiator.Cluster(320, 0, 72, List.of());
        var tooClose = new net.shiroha233.roadweaver.pathlogic.junction.CrossingNegotiator.Cluster(8, 0, 72, List.of());
        var tooDeep = new net.shiroha233.roadweaver.pathlogic.junction.CrossingNegotiator.Cluster(320, 0, 20, List.of());
        var pressed = CrossingNegotiation.chooseSharedDraft(first, first, shared, 8);
        assertNotNull(pressed);
        assertEquals(72, pressed.get(40).getY());
        assertEquals(route.getFirst(), pressed.getFirst());
        assertEquals(route.getLast(), pressed.getLast());
        assertNull(CrossingNegotiation.chooseSharedDraft(first, poor, shared, 8));
        assertNull(CrossingNegotiation.chooseSharedDraft(first, first, tooClose, 8));
        assertNull(CrossingNegotiation.chooseSharedDraft(first, first, tooDeep, 8));
    }

    @Test void serialCrossingKeepsTheOriginalRouteAndTendencyWhenTheRampFails() {
        // 共享甲板比两岸低 50 格，32 站的压坡窗口不够接回原水平路。
        var route = IntStream.rangeClosed(0, 80).mapToObj(x -> new BlockPos(x, 70, 0)).toList();
        var connection = new StructureConnection(route.getFirst(), route.getLast());
        var firstPass = java.util.Map.of(connection, new RawPathSearch.Draft(route, 0));
        var paths = new java.util.HashMap<StructureConnection, List<BlockPos>>();
        paths.put(connection, route);
        var attract = net.shiroha233.roadweaver.pathfinding.impl.CorridorAttract.aroundPoint(40, 0, 8, 0.8);
        var cluster = new net.shiroha233.roadweaver.pathlogic.junction.CrossingNegotiator.Cluster(40, 0, 20, List.of());
        var agreement = new CrossingNegotiation.Agreement(
                java.util.Map.of(connection, attract), java.util.Map.of(connection, cluster), 1, 1);
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        RouteProfileTendency.set(connection, RouteProfileTendency.Tendency.BRIDGE_FIRST);
        try {
            CrossingNegotiation.rerouteSerially(List.of(connection), agreement, (edge, corridor) -> {
                attempts.incrementAndGet();
                RouteProfileTendency.set(edge, RouteProfileTendency.Tendency.TUNNEL_FIRST);
                return route;
            }, firstPass, paths, 1);
            assertEquals(1, attempts.get(), "必须执行第二轮才能检验拒绝行为");
            assertSame(route, paths.get(connection));
            assertEquals(RouteProfileTendency.Tendency.BRIDGE_FIRST, RouteProfileTendency.get(connection));
        } finally {
            RouteProfileTendency.clear(connection);
        }
    }

    private void assertHighGateSelection(boolean originalIsBuildable) {
        assertHighGateSelection(originalIsBuildable, false, false);
    }

    @Test void replayKeepsTheMeasuredClimbDeficitOfTheSelectedDraft() {
        assertHighGateSelection(false, true, false);
    }

    @Test void timedOutComparisonsKeepFeasibleDraftsAndRecheckIncompleteClimbs() {
        assertHighGateSelection(true, true, true);
        assertHighGateSelection(false, true, true);
    }

    private void assertHighGateSelection(boolean alternateIsBuildable, boolean replay, boolean timedOut) {
        var grid = config();
        grid.setPathGridStep(4);
        var terrain = new Field((x, z) -> x == 16 && z == 0 ? 63 : 64, false);
        var village = new BlockPos(24, 64, 0);
        var outside = new BlockPos(0, 64, 0);
        var box = new BoundingBox(17, 55, -7, 28, 90, 4);
        var gate = new BlockPos(16, 76, 0);
        var alternate = new BlockPos(17, 64, -8);
        var connection = new StructureConnection(village, outside);
        var planning = ConfigService.get().planning();
        boolean saved = planning.coarseHeightAwareEnabled();
        try {
            // 隔离草图评分，反向从村口出发。四个 4 格步长只容许升降 8 格。
            planning.setCoarseHeightAwareEnabled(false);
            var streams = StreamsReflowingCompat.openSession(null);
            Supplier<List<BlockPos>> search = () -> new VillageLandingSearch(null, connection, grid, null, terrain, 4,
                    (a, b, width, level, cache, field, cfg) -> {
                        // 另一面旱口能接通时选它，粗稿复核不得把已解决的坡面改回高口。
                        if (timedOut && a.equals(gate)) RawPathSearch.markIncompleteSearch();
                        if (a.equals(alternate)) {
                            return PathResult.raw(List.of(a, new BlockPos(12, 64, -8), outside));
                        }
                        return PathResult.raw(IntStream.rangeClosed(0, a.getX() / 4).map(i -> a.getX() - 4 * i)
                                .mapToObj(x -> new BlockPos(x, field.height(x, 0), 0)).toList());
                    }, streams)
                    .find(village, outside, box, null, point -> point.equals(gate.atY(0)) ? dry(76)
                            : alternateIsBuildable && point.equals(alternate.atY(0)) ? dry(64) : null, null, false);
            var draft = replay ? assertClimbDeficitReplay(connection, search, !timedOut || alternateIsBuildable)
                    : RawPathSearch.measure(search);
            assertNotNull(draft.path());
            assertEquals(outside, draft.path().getLast());
            if (alternateIsBuildable) {
                assertEquals(alternate, draft.path().getFirst());
                assertEquals(0.0D, draft.deficit(), "外层收到入选北侧入口的坡度评估");
            } else {
                assertEquals(gate, draft.path().getFirst());
                assertTrue(draft.deficit() >= 4.0D, "粗网格的低地不能掩盖真实村口的爬升预算");
            }
        } finally {
            planning.setCoarseHeightAwareEnabled(saved);
            RouteProfileTendency.clear(connection);
        }
    }

    private static RawPathSearch.Draft assertClimbDeficitReplay(StructureConnection connection,
            Supplier<List<BlockPos>> search, boolean expectReplay) {
        var bounds = CoarseRegionBounds.aligned(ResourceLocation.withDefaultNamespace("overworld"), 0, -4, 32, 4, 4);
        var terrain = new CoarseTerrainRegion.SolveTerrain(bounds, 63, Map.of());
        var protection = new PlanningSnapshot(Set.of(), Map.of(), Set.of(), Set.of(), Set.of(), LongSet.of(1), 3);
        var memo = new InitialBandSolveReuse();
        java.util.function.Function<Supplier<List<BlockPos>>, List<BlockPos>> reuse = solve ->
                InitialBandSolveReuse.wholeDraft(connection.from(), connection.to(), protection, 9, solve,
                        () -> RawPathSearch.captureDraftProfile(connection),
                        new InitialBandSolveReuse.DraftWater<>(() -> 1, Integer.class, saved -> saved == 1),
                        () -> true);
        // 复核从新的候选上下文开始。第一次的度量与桥隧倾向必须一起交接。
        var first = RouteProfileTendency.evaluate(connection, RouteProfileTendency.Tendency.BALANCED,
                () -> RawPathSearch.measure(() -> memo.inPass(false, null, terrain, "step4",
                        () -> reuse.apply(search))));
        var second = RouteProfileTendency.evaluate(connection, RouteProfileTendency.Tendency.BRIDGE_FIRST,
                () -> RawPathSearch.measure(() -> memo.inPass(true, null, terrain, "step4",
                        () -> reuse.apply(expectReplay
                                ? () -> fail("已完成粗稿在输入一致时应复用") : search))));
        assertEquals(first.result(), second.result());
        assertEquals(first.tendency(), second.tendency());
        assertEquals(expectReplay ? 1 : 0, memo.draftHits());
        return second.result();
    }

    @Test void steepApproachCanTakeTheLongerPassWhenAHeightDeficitJustifiesIt() {
        var terrain = new Field((x, z) -> x >= 24 && x <= 56 && z < 24 ? 92 : 64, false);
        var direct = stations(10, terrain);
        // 同一套候选搜索，不加爬升预算走不到山口；对照仍要求实际回到同一终点。
        assertNull(CoarseHeightAwarePlanner.findSurface(null, direct.getFirst(), direct.getLast(),
                terrain, config(), 5_000, direct, 1.0D));
        var detour = CoarseHeightAwarePlanner.findSurface(null, direct.getFirst(), direct.getLast(),
                terrain, config(), 5_000, new CoarseHeightAwarePlanner.SurfaceSearch(direct, 1.0D, 20));
        assertNotNull(detour);
        assertEquals(direct.getLast(), detour.getLast());
        assertTrue(detour.stream().anyMatch(p -> p.getX() == 40 && p.getZ() >= 24));
        assertEquals(1512, CoarseHeightAwarePlanner.surfaceLengthBudget(1000, 1.25, 500, 0.5));
    }

    @Test void accurateRefreshOfSparseCorridorDoesNotFlattenALegalSlope() {
        // 每 16 格升两格，满足默认纵坡档；若按施工站高差最多一格，峰顶会被削低。
        var terrain = new Field((x, z) -> 64 + 2 * Math.min(x / 16, 6 - x / 16), false);
        var route = IntStream.rangeClosed(0, 6).mapToObj(i -> new BlockPos(i * 16, terrain.height(i * 16, 0), 0)).toList();
        assertEquals(route, AccuratePathHeightResolver.resolve(route, terrain, null, true));
        assertTrue(AccuratePathHeightResolver.resolve(route, terrain, null).get(3).getY() < route.get(3).getY());
    }

    @Test void broadHillKeepsSurfaceAtEightBlockSpacing() {
        // 同一座缓山每八格升三格；如果误按一格一站，坡顶会被压入山体。
        var terrain = new Field((x, z) -> 64 + 3 * Math.min(x / 8, 14 - x / 8), false);
        var route = stations(14, terrain);
        var profile = CoarseTerrainProfilePlanner.applyCoarseTerrainModes(route, terrain, config(), null);
        assertEquals(route, profile.stations());
        assertFalse(profile.needsTunnel());
    }

    @Test void riverQueryFailurePreservesNativeDryAndWetSketchStations() {
        var streams = StreamsSamplingFixture.open((x, z) -> {
            if (x == 8 || x == 16) throw new IllegalStateException("河流提供方查询失败");
            if (x == 24) return new RiverPlanApi.Column(true, true, 70, 64, 0.0, 6.0);
            return StreamsSamplingFixture.NO_RIVER;
        }, (x, z) -> StreamsSamplingFixture.NO_LAKE);
        var grid = config();
        grid.setPathGridStep(4);
        var terrain = new Field((x, z) -> x == 16 ? 63 : 64, (x, z) -> x == 16 ? 5 : 0);
        var route = IntStream.rangeClosed(0, 8)
                .mapToObj(i -> new BlockPos(i * 4, terrain.height(i * 4, 0), 0)).toList();
        // 两个同样的查询故障分别落在旱列和真实原版水列，另放一条只由河流模组给出的水道作正控。
        assertTrue(streams.sample(8, 0).isUnknown());
        assertTrue(streams.sample(16, 0).isUnknown());
        var profile = CoarseTerrainProfilePlanner.applyCoarseTerrainModes(route, terrain, grid, streams);
        assertEquals(CoarseRouteSketch.ROAD, profile.sketch().modes()[2]);
        assertEquals(CoarseRouteSketch.SHORT_CROSSING, profile.sketch().modes()[4]);
        assertEquals(65, profile.sketch().heights()[4]);
        assertEquals(CoarseRouteSketch.SHORT_CROSSING, profile.sketch().modes()[6]);
        assertEquals(73, profile.sketch().heights()[6]);
    }

    @Test void autoTerrainCountsOnlyConfirmedRiverChannels() {
        var streams = StreamsSamplingFixture.open((x, z) -> {
            if (x == 8) throw new IllegalStateException("河流提供方查询失败");
            return new RiverPlanApi.Column(x == 16, true, 70, 64, 0.0, 6.0);
        }, (x, z) -> StreamsSamplingFixture.NO_LAKE);
        var terrain = new Field((x, z) -> 64, false);
        // 已确认河廊、未知查询、已确认河道分列，统计结果会改变 AUTO 的桥隧偏好。
        var route = List.of(new BlockPos(0, 64, 0), new BlockPos(8, 64, 0), new BlockPos(16, 64, 0));
        assertEquals(java.util.Map.of(RoadTerrainType.PLAIN, 2, RoadTerrainType.RIVER, 1),
                RoadTerrainClassifier.classifyRoute(route, terrain, streams));
    }

    @Test void boundedSurfaceSearchUsesAnOpenPassAndRejectsAnOverlongDetour() {
        // 山脊顶高于坡限，从 z=16 的山口可连通；直走 z=0 则会进入隧道候选。
        var terrain = new Field((x, z) -> x >= 24 && x <= 56 && z < 16 ? 92 : 64, false);
        var direct = stations(10, terrain);
        assertTrue(CoarseTerrainProfilePlanner.applyCoarseTerrainModes(direct, terrain, config(), null).needsTunnel());
        var candidate = CoarseHeightAwarePlanner.findSurface(null, direct.getFirst(), direct.getLast(),
                terrain, config(), 5_000, direct, 1.25D);
        assertNotNull(candidate);
        assertEquals(direct.getFirst(), candidate.getFirst());
        assertEquals(direct.getLast(), candidate.getLast());
        assertTrue(candidate.stream().anyMatch(p -> p.getX() == 40 && p.getZ() >= 16));
        for (BlockPos p : candidate) assertEquals(terrain.height(p.getX(), p.getZ()), p.getY());
        assertNull(CoarseHeightAwarePlanner.findSurface(null, direct.getFirst(), direct.getLast(),
                terrain, config(), 5_000, direct, 1.0D));
    }

    @Test void closedRidgeKeepsTunnelHintAndWetColumnsStayProtected() {
        var ridge = new Field((x, z) -> x >= 24 && x <= 56 ? 92 : 64, false);
        var direct = stations(10, ridge);
        var profile = CoarseTerrainProfilePlanner.applyCoarseTerrainModes(direct, ridge, config(), null);
        assertTrue(profile.needsTunnel());
        assertEquals(CoarseRouteSketch.TUNNEL, profile.sketch().modes()[5]);
        assertEquals(64, profile.stations().get(5).getY());
        assertNull(CoarseHeightAwarePlanner.findSurface(null, direct.getFirst(), direct.getLast(),
                ridge, config(), 5_000, direct, 1.25D));

        var wet = new Field((x, z) -> 64, true);
        var crossing = stations(10, wet);
        var waterProfile = CoarseTerrainProfilePlanner.applyCoarseTerrainModes(crossing, wet, config(), null);
        assertTrue(waterProfile.hasWater());
        assertFalse(waterProfile.needsTunnel());
        assertEquals(crossing, waterProfile.stations());
        assertEquals(CoarseRouteSketch.BRIDGE, waterProfile.sketch().modes()[5]);
        assertNull(CoarseHeightAwarePlanner.findSurface(null, crossing.getFirst(), crossing.getLast(),
                wet, config(), 5_000, crossing, 1.25D));
    }

    @Test void mountainContourReachesTheRealEndpointOutsideTheCoarseLattice() {
        // 只有山口方向是缓地；终点在 8 格网格外，仍要原坐标进站。
        var terrain = new Field((x, z) -> x >= 24 && x <= 56 && z < 8 ? 92 : 64, false);
        var start = new BlockPos(0, 64, 0);
        for (var goal : List.of(new BlockPos(80, 64, 0), new BlockPos(83, 64, -3))) {
            var result = MountainSwitchbackPlanner.findContourRoute(start, goal, terrain, config(),
                    4_000, 10_000_000_000L);
            assertNotNull(result.path(), result.reason());
            assertEquals(start, result.path().getFirst());
            assertEquals(goal, result.path().getLast(), "不能以网格站替代真实端点");
            assertTrue(result.path().stream().anyMatch(p -> p.getX() == 40 && p.getZ() >= 8), "必须穿过山口");
            assertTrue(result.path().stream().allMatch(p -> p.getY() == 64), "不能借陡坡通过山脊");
            assertTrue(result.expanded() < 4_000, "有路时不应耗尽状态预算");
        }
    }

    @Test void quantizedGentleSlopeReachesTheGoalButSustainedCliffDoesNot() {
        var config = config();
        config.setPathGridStep(4);
        // 两个夹具都有 ΔY=4 的邻边；真陡坡靠连续台阶收窄可行区间，与孤立台阶不同。
        var gentle = new QuantizedSlope(x -> 64 + 4 * (x / 20));
        var cliff = new QuantizedSlope(x -> 64 + Math.max(0, x - 12));
        var draft = IntStream.rangeClosed(0, 16).mapToObj(i -> new BlockPos(i * 4, gentle.height(i * 4, 0), 0)).toList();
        assertEquals(4, gentle.height(20, 0) - gentle.height(16, 0));
        var found = CoarseHeightAwarePlanner.findSurface(null, draft.getFirst(), draft.getLast(),
                gentle, config, 4_000, draft, 1.0D);
        assertNotNull(found, "不能把量化后的一次四格跃升误当成垂直山崖");
        assertEquals(draft.getFirst(), found.getFirst());
        assertEquals(draft.getLast(), found.getLast());
        for (int i = 1; i < found.size(); i++) {
            var station = found.get(i);
            assertTrue(station.getY() >= gentle.height(station.getX(), 0));
            assertTrue(station.getY() - gentle.height(station.getX(), 0) < 4);
            assertTrue(Math.abs(station.getY() - found.get(i - 1).getY()) <= 2);
        }
        var result = CoarseTerrainProfilePlanner.applyCoarseTerrainModes(found, gentle, config, null, 0, found.size());
        assertEquals(found, result.stations(), "重新生成模式草图不能抹掉可行的量化窗口");
        assertEquals(0.0, result.sketch().gradeDeficit());
        assertFalse(result.needsTunnel());
        assertNull(CoarseHeightAwarePlanner.findSurface(null, draft.getFirst(), draft.getLast(),
                cliff, config, 4_000, draft, 1.0D), "不能每一步都重新获得四格高度余量");
    }

    @Test void coarseDiagonalGradeUsesTheConfiguredMetricWithoutChangingCrossingWidth() {
        var path = List.of(new BlockPos(0, 64, 0), new BlockPos(8, 69, 8), new BlockPos(16, 74, 16));
        int[] ground = {64, 69, 74}, dry = new int[3];
        var groundRules = new CoarseRouteSketch.GroundRules(5, 4, 8, 6);
        var byStation = CoarseRouteSketch.build(path, ground, ground, dry, dry,
                new CoarseRouteSketch.Rules(groundRules,
                        new CoarseRouteSketch.GradeRules(0.5, false, null),
                        new CoarseRouteSketch.CrossingRules(12, 6, 2, 2)));
        var byArc = CoarseRouteSketch.build(path, ground, ground, dry, dry,
                new CoarseRouteSketch.Rules(groundRules,
                        new CoarseRouteSketch.GradeRules(0.5, true, null),
                        new CoarseRouteSketch.CrossingRules(12, 6, 2, 2)));
        assertEquals(2.0, byStation.gradeDeficit(), "十格高差超过十六站只能爬八格的预算");
        assertEquals(0.0, byArc.gradeDeficit(), "显式按弧长时允许斜向实际长度");
        int[] water = {0, 65, 0}, depth = {0, 1, 0};
        for (boolean arc : new boolean[]{true, false}) {
            var rules = new CoarseRouteSketch.Rules(groundRules,
                    new CoarseRouteSketch.GradeRules(0.5, arc, null),
                    new CoarseRouteSketch.CrossingRules(12, 9, 2, 2));
            var sketch = CoarseRouteSketch.build(path, ground, ground, water, depth, rules);
            assertEquals(CoarseRouteSketch.SHORT_CROSSING, sketch.modes()[1],
                    "水段实际宽度超过九格，坡度口径不能把它误判成涵洞");
        }
    }

    @Test void wetRoadStillReroutesItsDryRidgeWithoutMovingTheCrossing() {
        var config = config();
        config.setPathGridStep(4);
        // 前半段是河，后半段是陡山；两段彼此无关。
        var terrain = new Field((x, z) -> x >= 68 && x <= 84 && z < 8 ? 96 : 64, true);
        var line = IntStream.rangeClosed(0, 28)
                .mapToObj(i -> new BlockPos(i * 4, terrain.height(i * 4, 0), 0)).toList();
        var original = CoarseTerrainProfilePlanner.applyCoarseTerrainModes(line, terrain, config, null);
        assertTrue(original.hasWater());
        assertTrue(original.needsTunnel());
        var detour = RawPathSearch.findLandDetour(null, original, terrain, config, null, 5_000, 1.8);
        assertNotNull(detour, "远处的河不是禁用山坡绕行的理由");
        assertTrue(detour.path().stream().anyMatch(p -> p.getX() == 76 && p.getZ() >= 8));
        assertEquals(line.stream().filter(p -> p.getX() <= 56).toList(),
                detour.path().stream().filter(p -> p.getX() <= 56).toList());
        var draft = CoarseTerrainProfilePlanner.applyCoarseTerrainModes(detour.path(), terrain, config, null, detour.from(), detour.to());
        assertTrue(detour.improves(original, draft));
        assertFalse(draft.needsTunnel());
    }

    @Test void incompleteLandDetourDoesNotHideAConnectableCoarseRoute() {
        var grid = config();
        grid.setPathGridStep(4);
        var terrain = new Field((x, z) -> x >= 2 && x <= 6 && z <= 0 ? 72
                : x >= 20 && x <= 24 && z < 4 ? 96 : 64,
                (x, z) -> x >= 2 && x <= 6 && z <= 0 ? 10 : 0);
        var primary = IntStream.rangeClosed(0, 7)
                .mapToObj(i -> new BlockPos(i * 4, terrain.height(i * 4, 0), 0)).toList();
        var streams = StreamsReflowingCompat.openSession(null);
        var original = CoarseTerrainProfilePlanner.applyCoarseTerrainModes(primary, terrain, grid, streams);
        var surface = RawPathSearch.findLandDetour(null, original, terrain, grid, streams, 6_000, 1.3);
        assertNotNull(surface);
        var partlyImproved = CoarseTerrainProfilePlanner.applyCoarseTerrainModes(
                surface.path(), terrain, grid, streams, surface.from(), surface.to());
        assertTrue(surface.improves(original, partlyImproved));
        // 陆地绕坡确实绕掉山脊，但没有替换靠近端点的高水面，仍需比较另一条走廊。
        assertTrue(partlyImproved.sketch().gradeDeficit() >= 4);
        var start = primary.getFirst();
        var exit = primary.getLast();
        var connection = new StructureConnection(start, exit);
        try {
            var draft = RawPathSearch.measure(() -> RawPathSearch.solve(new RawPathSearch.CandidateSearch(null, connection, grid, null, terrain,
                    start, exit, 4, (a, b, w, l, c, t, g) -> PathResult.raw(primary), streams)));
            assertNotNull(draft.path());
            assertEquals(0, draft.deficit());
            assertEquals(start, draft.path().getFirst());
            assertEquals(exit, draft.path().getLast());
            assertTrue(draft.path().stream().anyMatch(p -> p.getX() == 4 && p.getZ() >= 4));
            assertTrue(draft.path().stream().noneMatch(p -> terrain.isColumnWater(p.getX(), p.getZ())));
        } finally {
            RouteProfileTendency.clear(connection);
        }
    }

    @Test void alreadySearchedTunnelKeepsItsGradeWithoutRunningBandAgain() {
        var grid = config();
        grid.setPathGridStep(4);
        var terrain = new Field((x, z) -> x == 0 && z == 0 ? 64 : 76, false);
        var primary = IntStream.rangeClosed(0, 4)
                .mapToObj(i -> new BlockPos(i * 4, terrain.height(i * 4, 0), 0)).toList();
        var start = primary.getFirst();
        var exit = primary.getLast();
        var streams = StreamsReflowingCompat.openSession(null);
        var original = CoarseTerrainProfilePlanner.applyCoarseTerrainModes(primary, terrain, grid, streams);
        double deficit = original.sketch().gradeDeficit();
        assertTrue(deficit > 0);
        var searched = CoarseHeightAwarePlanner.find(start, exit, terrain, grid,
                ConfigService.get().planning().heightAwareStateLimit(), deficit);
        assertNotNull(searched);
        var expected = CoarseTerrainProfilePlanner.applyHeightAwareModes(searched, terrain, grid, streams);
        assertTrue(expected.needsTunnel());
        assertTrue(expected.sketch().gradeDeficit() < deficit);
        var connection = new StructureConnection(start, exit);
        var bandCalls = new java.util.concurrent.atomic.AtomicInteger();
        try {
            var draft = RawPathSearch.measure(() -> RawPathSearch.solve(new RawPathSearch.CandidateSearch(null, connection, grid, null, terrain,
                    start, exit, 4, (a, b, w, l, c, t, g) -> {
                        bandCalls.incrementAndGet();
                        return PathResult.raw(primary);
                    }, streams)));
            // 同一条已解洞身的逐站高程要沿生产入口交付，空提示不应再调用平面求解器。
            assertEquals(expected.stations(), draft.path());
            assertEquals(expected.sketch().gradeDeficit(), draft.deficit());
            assertEquals(1, bandCalls.get());
        } finally {
            RouteProfileTendency.clear(connection);
        }
    }

    @Test void failedPlanarPassesCanStillReturnAProtectedThreeDimensionalDraft() {
        var grid = config();
        grid.setPathGridStep(2);
        var start = new BlockPos(0, 64, 0);
        var tunnel = new BlockPos(2, 65, 0);
        var exit = new BlockPos(4, 66, 0);
        var terrain = new QuantizedSlope(x -> x == 2 ? 76 : 64 + x / 2, 4, 2);
        var connection = new StructureConnection(start, exit);
        var bandCalls = new java.util.concurrent.atomic.AtomicInteger();
        net.shiroha233.roadweaver.pathfinding.Pathfinder failedBand = (a, b, w, l, c, t, g) -> {
            bandCalls.incrementAndGet();
            return PathResult.failure();
        };
        var session = StreamsReflowingCompat.openSession(null);
        var planning = ConfigService.get().planning();
        boolean original = planning.coarseHeightAwareEnabled();
        try {
            planning.setCoarseHeightAwareEnabled(true);
            // 端点锁高和每两站坡限让中间只能走 Y=65，地表 Y=76 无法直接通过。
            var draft = FootprintStructureFixture.withSnapshot(FootprintStructureFixture.snapshot(null),
                    () -> RawPathSearch.measure(() -> RawPathSearch.solve(new RawPathSearch.CandidateSearch(null, connection, grid, null, terrain,
                            start, exit, 2, failedBand, session))));
            assertEquals(List.of(start, tunnel, exit), draft.path());
            assertEquals(0.0D, draft.deficit());
            assertEquals(2, bandCalls.get(), "不再用平面提示覆盖求出的洞身");

            var protectedDraft = FootprintStructureFixture.withSnapshot(FootprintStructureFixture.snapshot(tunnel),
                    () -> RawPathSearch.solve(new RawPathSearch.CandidateSearch(null, connection, grid, null, terrain,
                            start, exit, 2, failedBand, session)));
            assertNull(protectedDraft, "唯一可接通的洞身受保护时不得交付候选");

            planning.setCoarseHeightAwareEnabled(false);
            assertNull(RawPathSearch.solve(new RawPathSearch.CandidateSearch(null, connection, grid, null, terrain,
                    start, exit, 2, failedBand, session)), "显式关闭三维搜索仍须生效");
        } finally {
            planning.setCoarseHeightAwareEnabled(original);
            RouteProfileTendency.clear(connection);
        }
    }

    @Test void projectedTunnelStillUsesItsNonemptyBandHint() {
        var grid = config();
        var terrain = new Field((x, z) -> x >= 24 && x <= 56 ? 92 : 64, false);
        var primary = stations(10, terrain);
        var start = primary.getFirst();
        var exit = primary.getLast();
        var connection = new StructureConnection(start, exit);
        var bandCalls = new java.util.ArrayList<Integer>();
        try {
            var draft = RawPathSearch.solve(new RawPathSearch.CandidateSearch(null, connection, grid, null, terrain, start, exit, 8,
                    (a, b, w, l, c, t, g) -> {
                        bandCalls.add(t.height(40, 0));
                        return PathResult.raw(primary);
                    }, StreamsReflowingCompat.openSession(null)));
            // 地表初稿里真正降低了山脊，这个提示仍须改变第二次调用读到的高程。
            assertNotNull(draft);
            assertEquals(64, draft.get(5).getY());
            assertEquals(List.of(92, 64), bandCalls);
        } finally {
            RouteProfileTendency.clear(connection);
        }
    }

    @Test void sketchPrefersTheReachableSideOfAMountainPass() {
        var terrain = new Field((x, z) -> x <= 8 ? 110 : z > 0 ? Math.max(68, 110 - (x - 8) / 2) : 68, false);
        var shortLine = stations(13, terrain);
        var pass = IntStream.rangeClosed(0, 13).mapToObj(i -> {
            int z = i == 0 || i == 13 ? 0 : 8;
            return new BlockPos(i * 8, terrain.height(i * 8, z), z);
        }).toList();
        assertEquals(shortLine.getFirst(), pass.getFirst());
        assertEquals(shortLine.getLast(), pass.getLast());
        var blocked = CoarseTerrainProfilePlanner.applyCoarseTerrainModes(shortLine, terrain, config(), null);
        var reachable = CoarseTerrainProfilePlanner.applyCoarseTerrainModes(pass, terrain, config(), null);
        assertTrue(blocked.sketch().gradeDeficit() > 20.0, "短直线存在不可达的落差");
        assertEquals(0.0, reachable.sketch().gradeDeficit(), "缓坡可以保留在地表走廊");
    }

    @Test void narrowWetAndDryCutsUseTheBanksAtDifferentSamplingSteps() {
        for (int step : new int[]{1, 2, 4}) {
            var path = IntStream.rangeClosed(0, 64 / step).mapToObj(i -> new BlockPos(i * step, 100, 0)).toList();
            int[] ground = path.stream().mapToInt(p -> p.getX() >= 28 && p.getX() < 36 ? 10 : 100).toArray();
            int[] wet = ground.clone(), depth = new int[path.size()];
            for (int i = 0; i < depth.length; i++) if (ground[i] == 10) { wet[i] = 52; depth[i] = 42; }
            var rules = new CoarseRouteSketch.Rules(new CoarseRouteSketch.GroundRules(5, 4, 8, 6),
                    new CoarseRouteSketch.GradeRules(0.5, false, null),
                    new CoarseRouteSketch.CrossingRules(12, 6, 2, 2));
            var drySketch = CoarseRouteSketch.build(path, ground, ground,
                    new int[path.size()], new int[depth.length], rules);
            var wetSketch = CoarseRouteSketch.build(path, ground, ground, wet, depth, rules);
            int at = 32 / step;
            assertEquals(CoarseRouteSketch.SHORT_CROSSING, drySketch.modes()[at]);
            assertEquals(CoarseRouteSketch.SHORT_CROSSING, wetSketch.modes()[at]);
            assertEquals(100, drySketch.heights()[at]);
            assertEquals(100, wetSketch.heights()[at]);
            assertEquals(0.0, drySketch.gradeDeficit());
            var groundPath = IntStream.range(0, path.size()).mapToObj(i -> path.get(i).atY(ground[i])).toList();
            var exported = drySketch.seedCrossings(groundPath);
            assertEquals(100, exported.get(at).getY(), "跨越草图必须交给下一阶段");
            assertEquals(groundPath.getFirst(), exported.getFirst());
            assertEquals(groundPath.getLast(), exported.getLast());
        }
    }

    static CoarseVillageLanding.Column dry(int height) {
        return new CoarseVillageLanding.Column(height, true);
    }

    static PathfindingCostConfig config() {
        // 使用独立配置，避免把默认网格的未来改动带进夹具。
        assertEquals(0.5D, ConfigService.get().planning().maxGradeFraction());
        var config = new PathfindingCostConfig();
        config.setPathGridStep(8);
        return config;
    }

    private static List<BlockPos> stations(int last, Field field) {
        return IntStream.rangeClosed(0, last)
                .mapToObj(i -> new BlockPos(i * 8, field.height(i * 8, 0), 0)).toList();
    }

    record Field(IntBinaryOperator heights, IntBinaryOperator depths) implements PathTerrainField {
        // 普通夹具用原来的直河；高位支流的用例可另外指定水域边界和深度。
        Field(IntBinaryOperator heights, boolean river) {
            this(heights, (x, z) -> river && x >= 32 && x <= 48 ? 10 : 0);
        }
        public int seaLevel() { return 63; }
        public int height(int x, int z) { return heights.applyAsInt(x, z); }
        public int oceanFloor(int x, int z) { return height(x, z) - Math.max(1, depths.applyAsInt(x, z)); }
        public boolean isColumnWater(int x, int z) { return depths.applyAsInt(x, z) > 0; }
        public boolean isNearWater(int x, int z, int distance) { return isColumnWater(x, z); }
        public Holder<Biome> biome(int x, int z) { return null; }
        public boolean contains(int x, int z) { return x >= 0 && x <= 112 && z >= -16 && z <= 24; }
        public int step() { return 8; }
        public boolean hasAccurateSample(int x, int z) { return contains(x, z); }
        public SampleBundle sampleBundle(int x, int z) {
            int depth = depths.applyAsInt(x, z);
            int height = height(x, z);
            return new SampleBundle(height, height - Math.max(1, depth), depth > 0, depth > 0, depth);
        }
    }

    record QuantizedSlope(java.util.function.IntUnaryOperator elevations, int maxX, int gridStep)
            implements PathTerrainField {
        private QuantizedSlope(java.util.function.IntUnaryOperator elevations) { this(elevations, 64, 4); }
        public int seaLevel() { return 63; }
        public int height(int x, int z) { return elevations.applyAsInt(x); }
        public int oceanFloor(int x, int z) { return height(x, z); }
        public boolean isColumnWater(int x, int z) { return false; }
        public boolean isNearWater(int x, int z, int distance) { return false; }
        public Holder<Biome> biome(int x, int z) { return null; }
        public boolean contains(int x, int z) { return x >= 0 && x <= maxX && z == 0; }
        public int step() { return gridStep; }
        public int verticalSampleStep() { return gridStep; }
    }
}
