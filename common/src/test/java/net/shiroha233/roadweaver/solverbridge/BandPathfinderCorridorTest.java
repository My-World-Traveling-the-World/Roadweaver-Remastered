package net.shiroha233.roadweaver.solverbridge;

import com.google.gson.JsonParser;
import net.shiroha233.roadweaver.pathlogic.construction.HugeTreeReservationTest;
import net.shiroha233.roadweaver.pathlogic.construction.HugeTreeReservation;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathfinding.PathResult;
import net.shiroha233.roadweaver.pathfinding.impl.CorridorAttract;
import net.shiroha233.roadweaver.pathfinding.impl.CorridorBan;
import net.shiroha233.roadweaver.metric.FinslerMetric;
import net.shiroha233.roadweaver.metric.FastMarchingSolver;
import net.shiroha233.roadweaver.metric.GridTerrainField;
import net.shiroha233.roadweaver.metric.ObstacleField;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathlogic.structures.FootprintStructureFixture;
import net.shiroha233.roadweaver.pathlogic.structures.ObstacleJudge;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService.BuildingObstacleMode;
import net.shiroha233.roadweaver.tuning.SavedRouteProfileReplay;
import net.shiroha233.roadweaver.tuning.SharedRouteObjectiveReplay;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

final class BandPathfinderCorridorTest {
    private static final BlockPos START = new BlockPos(-64, 64, 0);
    private static final BlockPos END = new BlockPos(64, 64, 0);

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void wallBoundaryUsesRoadWidthAndAnUnavoidableCrossingStillGetsADraft() {
        var solver = new BandPathfinder(HugeTreeReservation::planningMask, ObstacleJudge::activeRoutingSnapshot,
                (minX, minZ, maxX, maxZ, radius) -> (x, z) -> Math.abs(x) <= 12 + radius && Math.abs(z) <= 8 + radius);
        var narrow = BandPathfinder.prepareRawSearch(solver, START, END, null, null, new FlatTerrain(0), config());
        try (var ignored = ObstacleJudge.withBuildingObstacleMode(BuildingObstacleMode.HARD_BUILDINGS_AND_CLUSTERS)) {
            var detour = solver.findPath(START, END, 7, null, null, new FlatTerrain(40), config());
            assertTrue(detour.success());
            assertTrue(detour.rawPath().stream().anyMatch(p -> Math.abs(p.getZ()) > 11));
            assertFalse(narrow.findRawPath().success());
        }
        try (var ignored = ObstacleJudge.withBuildingObstacleMode(BuildingObstacleMode.PENALTY)) {
            var fallback = narrow.findRawPath();
            assertTrue(fallback.success());
            assertEquals(START, fallback.rawPath().getFirst());
            assertEquals(END, fallback.rawPath().getLast());
        }
    }

    @Test
    void forbiddenStripBetweenGridPointsClosesTheOnlyPassage() {
        PathfindingCostConfig config = config();
        assertTrue(find(config, 16).success(), "正控：无禁行带时这条通道是连通的");
        // x=-4..-1 不含 x=-8 或 x=0 两边的 FMM 格点，只查格点会把整道禁行带漏掉。
        CorridorBan ban = ban(IntStream.rangeClosed(-4, 4).mapToObj(i -> new BlockPos(-4, 64, i * 4)).toList());
        assertFalse(ban.blocks(-8, 0));
        assertFalse(ban.blocks(0, 0));
        assertTrue(ban.blocks(-4, 0));
        // 生产平行路重算用线程作用域；显式配置的绕行另有下一条测试覆盖。
        assertFalse(CorridorBan.withScoped(ban, () -> find(config, 16)).success(),
                "作用域硬禁不能因为粗搜索格距大就失效");
        assertTrue(find(config, 16).success(), "作用域结束后下一条路不受上一次重算污染");
    }

    @Test
    void isolatedForbiddenCellCanBeRoutedAroundWithoutCrossingIt() {
        PathfindingCostConfig config = config();
        CorridorBan ban = ban(List.of(new BlockPos(-4, 64, 0)));
        config.setCorridorBan(ban);
        var terrain = new GridTerrainField(-192, -128, 49, 33, 8, new int[49 * 33]);
        var obstacles = new ObstacleField() {
            public double potential(int x, int z) { return 0; }
            public boolean impassable(int x, int z) { return ban.blocks(x, z); }
        };
        var metric = new FinslerMetric(terrain, obstacles, 0, 0, null, ban::intersectsSegment);
        var field = new FastMarchingSolver(metric).solve(-64, 0, 64, 0);
        assertTrue(field.reachable(64, 0), "同一粗网格的禁区边搜索必须仍有绕行路线");
        assertFalse(field.pathTo(64, 0).isEmpty(), "目标已冻结时必须回溯出绕行路线");
        PathResult result = find(config, 32);
        assertTrue(result.success(), "绕开单个禁行格后仍有解");
        List<BlockPos> path = result.rawPath();
        assertEquals(START, path.getFirst());
        assertEquals(END, path.getLast());
        assertTrue(path.stream().anyMatch(p -> p.getZ() != 0));
        assertTrue(path.stream().anyMatch(p -> Math.floorMod(p.getX(), 8) != 0
                        || Math.floorMod(p.getZ(), 8) != 0),
                "障碍投影应在真实坐标局部绕开禁区，不能退回整条粗网格路径");
        // 验证输出边的中间点，避免只检查路点而漏掉光滑后掠过禁区的情况。
        for (int i = 1; i < path.size(); i++) {
            BlockPos a = path.get(i - 1), b = path.get(i);
            int count = Math.max(Math.abs(b.getX() - a.getX()), Math.abs(b.getZ() - a.getZ()));
            for (int j = 0; j <= count; j++) {
                double t = count == 0 ? 0 : (double) j / count;
                int x = (int) Math.round(a.getX() + (b.getX() - a.getX()) * t);
                int z = (int) Math.round(a.getZ() + (b.getZ() - a.getZ()) * t);
                assertFalse(ban.blocks(x, z), "成品不得切过禁区: " + x + "," + z);
            }
        }
    }

    @Test
    void discountPullsTheActualRouteTowardAnOffsetCrossingCorridor() {
        PathfindingCostConfig config = config();
        var straight = find(config, 32);
        assertTrue(straight.success());
        config.setCorridorAttractRadius(4);
        config.setCorridorAttractFactor(0.10);
        CorridorAttract corridor = CorridorAttract.forPlanning(config).withPath(
                IntStream.rangeClosed(-10, 10).mapToObj(i -> new BlockPos(i * 4, 64, 16)).toList());
        assertTrue(corridor.hits(0, 16));
        assertFalse(corridor.hits(0, 0));
        assertTrue(straight.rawPath().stream().noneMatch(p -> corridor.hits(p.getX(), p.getZ())));
        config.setCorridorAttract(corridor);
        final var discounted = find(config, 32);
        assertTrue(discounted.success());
        assertTrue(discounted.rawPath().stream().filter(p -> corridor.hits(p.getX(), p.getZ())).count() >= 3,
                "打开优惠后实际路径要进入共用走廊");
    }

    @Test
    void sameGridRouteKeepsBothEndpointsAndDetoursAroundMissingConnectorColumn() {
        BlockPos start = new BlockPos(-5, 64, -3), end = new BlockPos(-2, 64, -3);
        BandPathfinder solver = new BandPathfinder();
        // 同格的跨度是 3 格；走生产入口可抓到 set(0)/set(last) 覆盖同一站的退化。
        PathResult open = solver.findPath(start, end, 1, null, null, new FlatTerrain(32), config());
        assertTrue(open.success(), "同一采样格不等于同一现实端点");
        assertEquals(List.of(start, end), open.rawPath(), "两端都要留给后处理");

        // x=-4 的缺口不在粗采样格上，只有真实世界坐标的短接线检查能看到。
        PathResult blocked = solver.findPath(start, end, 1, null, null, new FlatTerrain(32, true), config());
        assertTrue(blocked.success(), "短接线缺列时，周围合法格角仍能提供绕行");
        assertEquals(start, blocked.rawPath().getFirst());
        assertEquals(end, blocked.rawPath().getLast());
        var hole = CorridorBan.villageBoxes(null, new BoundingBox(-4, 0, -3, -4, 128, -3));
        assertFalse(hole.intersectsPath(blocked.rawPath()), "缺失列仍须逐边避开");
    }

    @Test
    void sameGridVillageMouthUsesTheClearShortEdgeEvenWhenTheGridPointIsInside() {
        var config = config().withPathGridStep(4);
        config.setCoarseSearchPadding(131);
        var start = new BlockPos(-8, 64, 0);
        var end = start.east();
        // 两端都吸附到 (-7,1)，但真实接边只经过村外 z=0 的两列。
        var ban = CorridorBan.villageBoxes(null, new BoundingBox(-9, 55, 1, -6, 80, 8));
        config.setCorridorBan(ban);
        assertTrue(ban.blocks(-7, 1));
        for (boolean reverse : new boolean[]{false, true}) {
            var a = reverse ? end : start;
            var b = reverse ? start : end;
            var route = new BandPathfinder().findPath(a, b, 1, null, null, new FlatTerrain(8), config);
            assertTrue(route.success());
            assertEquals(List.of(a, b), route.rawPath());
        }
    }

    @Test void endpointsInTheSameCoarseCellCanDetourAroundAProtectedColumn() {
        var config = config();
        var ban = CorridorBan.villageBoxes(new BoundingBox(2, 55, 0, 2, 80, 2), null);
        config.setCorridorBan(ban);
        var start = new BlockPos(1, 64, 1);
        var end = new BlockPos(3, 64, 1);
        for (boolean reverse : new boolean[]{false, true}) {
            var a = reverse ? end : start;
            var b = reverse ? start : end;
            var result = new BandPathfinder().findPath(a, b, 1, null, null, new FlatTerrain(32), config);
            assertTrue(result.success(), "吸附同一粗格后仍可从其它合法格角接出并绕行");
            assertEquals(a, result.rawPath().getFirst());
            assertEquals(b, result.rawPath().getLast());
            assertFalse(ban.intersectsPath(result.rawPath()));
        }
    }

    @Test
    void fineGridEndsAtTheActualColumnWithoutBacktrackingFromTheSnappedPoint() {
        var solver = new BandPathfinder();
        var end = END.west();
        for (int step : new int[]{8, 4, 2, 1}) {
            for (boolean reverse : new boolean[]{false, true}) {
                var a = reverse ? end : START;
                var b = reverse ? START : end;
                var route = solver.findPath(a, b, 1, null, null, new FlatTerrain(0), config().withPathGridStep(step));
                assertTrue(route.success());
                assertEquals(a, route.rawPath().getFirst());
                assertEquals(b, route.rawPath().getLast());
                assertFalse(route.rawPath().contains(END), "终点前已走过真实接入列，步长 " + step);
            }
        }
    }

    @Test
    void missingColumnBetweenFineNodesCannotBeCrossedInASparseCorridor() {
        var solver = new BandPathfinder();
        // z=-3 仅这一行有地形，x=-4 的缺口同时落在 8、4、2 格网格的采样点之间。
        var start = new BlockPos(-63, 64, -3);
        var end = new BlockPos(65, 64, -3);
        for (int step : new int[]{8, 4, 2, 1}) {
            var config = config().withPathGridStep(step);
            assertTrue(solver.findPath(start, end, 1, null, null, new FlatTerrain(0, false, -3), config).success());
            assertFalse(solver.findPath(start, end, 1, null, null, new FlatTerrain(0, true, -3), config).success(),
                    "粗细网格都不能借道未采样列，步长 " + step);
        }
    }

    @Test
    void missingColumnBetweenFineNodesLeavesTheOtherExitsOpen() {
        // 两端是相邻格点，原线没有可供投影的内点，只能重搜绕路。
        var start = new BlockPos(-5, 64, -3);
        var end = new BlockPos(-3, 64, -3);
        var terrain = new FlatTerrain(8, true, -3);
        var result = new BandPathfinder().findPath(start, end, 1, null, null, terrain, config().withPathGridStep(2));
        assertTrue(result.success());
        assertEquals(start, result.rawPath().getFirst());
        assertEquals(end, result.rawPath().getLast());
        assertTrue(result.rawPath().size() > 2);
        var hole = CorridorBan.villageBoxes(null, new BoundingBox(-4, 0, -3, -4, 128, -3));
        assertFalse(hole.intersectsPath(result.rawPath()), "缺列两侧有可用网格边，应保留绕路");
    }

    @Test
    void sameGridRouteCannotShortCircuitHardCorridor() {
        BlockPos start = new BlockPos(-2, 64, -2), end = new BlockPos(1, 64, 1);
        var config = config();
        var solver = new BandPathfinder();
        assertTrue(solver.findPath(start, end, 1, null, null, new FlatTerrain(32), config).success());
        // (-1,0) 在公共角另一侧；两个端点都不在这一片禁行量化格内。
        CorridorBan ban = ban(List.of(new BlockPos(-1, 64, 0)));
        assertFalse(ban.blocks(start.getX(), start.getZ()));
        assertFalse(ban.blocks(end.getX(), end.getZ()));
        assertTrue(ban.intersectsSegment(start.getX(), start.getZ(), end.getX(), end.getZ()));
        config.setCorridorBan(ban);
        var result = solver.findPath(start, end, 1, null, null, new FlatTerrain(32), config);
        assertTrue(result.success(), "同格端点仍可绕过禁行角");
        assertEquals(start, result.rawPath().getFirst());
        assertEquals(end, result.rawPath().getLast());
        assertFalse(ban.intersectsPath(result.rawPath()), "同格连接的每条边也不能从禁行角钻过");
    }

    @Test
    void villageMouthConnectsThroughAnOutsideGridCornerWhenItsNearestCornerIsBlocked() {
        var start = new BlockPos(2, 64, 0);
        var mouth = new BlockPos(58, 64, 3);
        var config = config();
        var ban = CorridorBan.villageBoxes(null, new BoundingBox(50, 60, -12, 73, 80, 2));
        config.setCorridorBan(ban);
        // 真实村口紧贴村界。最近格 z=0 落在村内，z=8 的外侧格可以安全接入。
        assertFalse(ban.blocks(mouth.getX(), mouth.getZ()));
        assertTrue(ban.blocks(mouth.getX(), 0));
        assertFalse(ban.intersectsSegment(mouth.getX(), mouth.getZ(), mouth.getX(), 8));
        var solver = new BandPathfinder();
        for (boolean reverse : new boolean[]{false, true}) {
            var a = reverse ? mouth : start;
            var b = reverse ? start : mouth;
            var route = solver.findPath(a, b, 1, null, null, new FlatTerrain(32), config);
            assertTrue(route.success(), "粗格不能堵住真实村口");
            assertEquals(a, route.rawPath().getFirst());
            assertEquals(b, route.rawPath().getLast());
            assertFalse(ban.intersectsPath(route.rawPath()));
            var adjacent = reverse ? route.rawPath().get(1) : route.rawPath().get(route.rawPath().size() - 2);
            assertEquals(new BlockPos(58, 64, 8), adjacent);
        }
        // 缩去外侧格，证实成功来自合法接边，而非放松村界判定。
        assertFalse(solver.findPath(start, mouth, 1, null, null, new FlatTerrain(7), config).success());
    }

    @Test
    void treeColumnBetweenGridPointsClosesOnlyPassage() {
        var start = new BlockPos(-64, 64, 0);
        var end = new BlockPos(64, 64, 0);
        var terrain = new FlatTerrain(0);
        var config = config();
        assertTrue(new BandPathfinder().findPath(start, end, 1, null, null, terrain, config).success());
        // 不扩大夹具，令两侧粗格都可达；必须由边检查拒绝，不能靠点掩码碰巧变红。
        var mask = HugeTreeReservationTest.mask(-128, -64, 128, 64, 0, new BlockPos(-5, 64, 0));
        assertFalse(mask.blocks(-8, 0));
        assertFalse(mask.blocks(0, 0));
        var solver = new BandPathfinder((level, x0, z0, x1, z1, radius) -> mask);
        assertFalse(solver.findPath(start, end, 1, null, null, terrain, config).success());
    }

    @Test
    void explicitWidthProtectsBuildingsOnceEvenBetweenGridNodes() {
        var solver = new BandPathfinder();
        var wall = FootprintStructureFixture.buildings(List.of(new BlockPos(4, 64, 6)));
        try (var ignored = ObstacleJudge.withBuildingObstacleMode(BuildingObstacleMode.HARD_BUILDINGS)) {
            assertTrue(FootprintStructureFixture.withSnapshot(wall,
                    () -> solver.findPath(START, END, 9, null, null, new FlatTerrain(0), config())).success(),
                    "建筑在道路净空之外一格，不能叠加默认半径封路");
            assertFalse(FootprintStructureFixture.withSnapshot(wall,
                    () -> solver.findPath(START, END, 13, null, null, new FlatTerrain(0), config())).success());
            var around = FootprintStructureFixture.withSnapshot(wall,
                    () -> solver.findPath(START, END, 13, null, null, new FlatTerrain(32), config()));
            assertTrue(around.success());
            assertTrue(around.rawPath().stream().anyMatch(p -> p.getZ() < 0));
        }
    }

    @Test
    void accurateShoulderRiskEncouragesDetoursWithoutClosingTheOnlyLane() {
        var solver = new BandPathfinder();
        // 中心高 64，侧切十格仍允许明挖，十一格起优先比较旁边的干地。
        for (int height : new int[]{52, 64, 74, 75, 78}) {
            var terrain = new ShoulderTerrain(height, 16);
            var route = solver.findPath(START, END, 5, null, null, terrain, config());
            assertTrue(route.success());
            if (height == 74) {
                assertTrue(route.rawPath().stream().allMatch(p -> p.getZ() == 0), "可明挖的路肩应保留直线");
            } else {
                assertTrue(route.rawPath().stream().filter(p -> Math.abs(p.getX()) <= 16)
                        .allMatch(p -> Math.abs(p.getZ() - 2) > 2),
                        () -> "路肩深切、深填或积水应向干地绕行，侧列高 " + height + "，路径 " + route.rawPath());
            }
            var narrow = solver.findPath(START, END, 3, null, null, terrain, config());
            assertTrue(narrow.success());
            assertTrue(narrow.rawPath().stream().allMatch(p -> p.getZ() == 0), "三格路幅不触及第二列");
            var only = solver.findPath(START, END, 5, null, null, new ShoulderTerrain(height, 2), config());
            assertTrue(only.success(), "路肩风险不封闭唯一通路");
        }
    }

    /** 同一份地形从选线送到断面回放，插站和修坡后仍触及侧壁的深切站必须进洞。 */
    @Test
    void shoulderDetourSurvivesFinalPavingInBothDirections(@TempDir Path directory) throws Exception {
        var terrain = new ShoulderTerrain(78, 32);
        var csv = directory.resolve("shoulder.csv");
        try (var writer = Files.newBufferedWriter(csv)) {
            writer.write("x,z,surfaceY,groundY,isWater,waterDepth,biome\n");
            for (int z = -32; z <= 32; z++) {
                for (int x = -80; x <= 80; x++) {
                    int y = terrain.height(x, z);
                    writer.write(x + "," + z + "," + y + "," + y + ",false,0,minecraft:plains\n");
                }
            }
        }
        for (var start : List.of(START, END)) {
            var end = start.equals(START) ? END : START;
            var route = new BandPathfinder().findPath(start, end, 5, null, null, terrain, config());
            assertTrue(route.success());
            assertTrue(route.rawPath().stream().filter(p -> Math.abs(p.getX()) <= 16)
                    .allMatch(p -> Math.abs(p.getZ() - 2) > 2), "粗选应让整幅道路避开侧壁主体");
            var path = Files.write(directory.resolve("detour.txt"), route.rawPath().stream()
                    .map(p -> "0 " + p.getX() + " " + p.getZ() + " " + p.getY()).toList());
            var output = directory.resolve("from-" + start.getX());
            SavedRouteProfileReplay.main(new String[]{csv.toString(), output.toString(), "--strict-endpoints",
                    start.getX() + ",64,0", end.getX() + ",64,0", "--width", "5", path.toString()});
            var report = JsonParser.parseString(Files.readString(output.resolve("summary.json")))
                    .getAsJsonArray().get(0).getAsJsonObject();
            assertEquals("offline-candidate-valid", report.get("result").getAsString());
            var earthwork = report.getAsJsonObject("earthwork");
            // 直线会让路肩连续 49 站深切，允许在绕行接边处用短隧道消化高差。
            assertTrue(earthwork.get("deepStations").getAsInt() < 49);
            assertEquals(0, earthwork.get("deepWithoutTunnel").getAsInt());
            assertEquals(0, report.getAsJsonObject("pavement").get("centerColumnsMissing").getAsInt());
            var road = SharedRouteObjectiveReplay.readRoad(output.resolve("detour.nbt"));
            assertEquals(5, road.width());
            assertTrue(road.spans().stream().allMatch(span -> span.type() == SpanType.TUNNEL));
            var stations = road.roadSegmentList();
            assertEquals(start, stations.getFirst().middlePos());
            assertEquals(end, stations.getLast().middlePos());
            for (int i = 1; i < stations.size(); i++) {
                assertTrue(stations.get(i - 1).middlePos().distSqr(stations.get(i).middlePos()) <= 2,
                        "平地绕行站点必须连续");
            }
        }
    }

    @Test
    void wideApproachMovesInwardBeforeTheOutsideShoulderLosesSupport() {
        // 第三列低四格，尚未触发五格深填提示。中心线单独计价会一直贴着坎边走。
        var terrain = new ShoulderTerrain(60, 12, 3);
        var solver = new BandPathfinder();
        var center = config().forPinnedGradeRetry();
        var wide = config().forPinnedGradeRetry(PathfindingCostConfig.GradeGuide.FOOTPRINT);
        for (var start : List.of(START, END)) {
            var end = start.equals(START) ? END : START;
            var original = solver.findPath(start, end, 7, null, null, terrain, center);
            assertTrue(original.success());
            assertTrue(original.rawPath().stream().allMatch(p -> p.getZ() == 0));
            var shifted = solver.findPath(start, end, 7, null, null, terrain, wide);
            assertTrue(shifted.success());
            assertEquals(start, shifted.rawPath().getFirst());
            assertEquals(end, shifted.rawPath().getLast());
            assertTrue(shifted.rawPath().stream().filter(p -> Math.abs(p.getX()) <= 16).allMatch(p -> p.getZ() < 0));
            var only = solver.findPath(start, end, 7, null, null, new ShoulderTerrain(53, 3, 3), wide);
            assertTrue(only.success(), "深填代价只用于候选排序");
        }
    }

    private record ShoulderTerrain(int shoulderY, int zBound, int edge) implements PathTerrainField {
        private ShoulderTerrain(int shoulderY, int zBound) { this(shoulderY, zBound, 2); }
        private boolean shoulder(int x, int z) { return Math.abs(x) <= 24 && z == edge; }
        public int seaLevel() { return 63; }
        public int height(int x, int z) { return shoulder(x, z) ? shoulderY : 64; }
        public int oceanFloor(int x, int z) { return height(x, z); }
        public boolean isColumnWater(int x, int z) { return shoulderY == 64 && shoulder(x, z); }
        public boolean isNearWater(int x, int z, int distance) { return false; }
        public Holder<Biome> biome(int x, int z) { return null; }
        public boolean contains(int x, int z) { return Math.abs(x) <= 80 && Math.abs(z) <= zBound; }
        public boolean hasAccurateSample(int x, int z) { return contains(x, z); }
        public int step() { return 1; }
    }

    @Test
    void roadWidthAndSmoothingClearTheLiveReservationFootprint() {
        var config = config();
        var tree = new BlockPos(0, 64, 6);
        var terrain = new FlatTerrain(32);
        assertTrue(new BandPathfinder().findPath(START, END, 15, null, null, terrain, config)
                .rawPath().stream().allMatch(p -> p.getZ() == 0));
        var solver = new BandPathfinder((level, x0, z0, x1, z1, radius) ->
                HugeTreeReservationTest.mask(x0, z0, x1, z1, radius, tree));
        var result = solver.findPath(START, END, 15, null, null, terrain, config);
        assertTrue(result.success(), "一列预留有绕路，不能直接拒绝");
        assertEquals(START, result.rawPath().getFirst());
        assertEquals(END, result.rawPath().getLast());
        assertTrue(result.rawPath().stream().anyMatch(p -> p.getZ() < 0));
        var expected = HugeTreeReservationTest.mask(-128, -64, 128, 64, 8, tree);
        for (int i = 1; i < result.rawPath().size(); i++) {
            var a = result.rawPath().get(i - 1);
            var b = result.rawPath().get(i);
            assertFalse(expected.intersects(a.getX(), a.getZ(), b.getX(), b.getZ()));
        }
    }

    private static CorridorBan ban(List<BlockPos> line) {
        List<RoadSegmentPlacement> stations = line.stream()
                .map(pos -> new RoadSegmentPlacement(pos, List.of(pos))).toList();
        RoadData road = new RoadData(4, 1, List.of(), List.of(), stations, List.of(),
                line.stream().map(BlockPos::getY).toList(), 1L, 2L);
        return CorridorBan.aroundRoadRun(road, 0, stations.size() - 1, 0);
    }

    @Test
    void widerGridKeepsTheClearLaneBetweenBuildings() {
        try (var ignored = ObstacleJudge.withBuildingObstacleMode(BuildingObstacleMode.PENALTY)) {
            // 16 格暴露衰减距离随步长放大，8 格暴露边内补采向远端多罚一格网。
            for (int offset : new int[]{16, 8}) {
                var walls = new ArrayList<BlockPos>();
                for (int x = -24; x <= 24; x += 4) {
                    walls.add(new BlockPos(x, 64, offset));
                    walls.add(new BlockPos(x, 64, -offset));
                }
                var snapshot = FootprintStructureFixture.buildings(walls);
                for (int step : new int[]{1, 2, 4, 8}) {
                    var result = FootprintStructureFixture.withSnapshot(snapshot,
                            () -> find(config().withPathGridStep(step), 48));
                    assertTrue(result.success());
                    assertTrue(result.rawPath().stream().allMatch(p -> p.getZ() == 0),
                            "两侧各留 " + offset + " 格，步长 " + step + " 时应直通");
                }
            }
        }
    }

    @Test
    void wallAcrossTheRouteStillRequiresADetour() {
        var snapshot = FootprintStructureFixture.buildings(IntStream.rangeClosed(-6, 6)
                .mapToObj(i -> new BlockPos(i * 4, 64, 0)).toList());
        try (var ignored = ObstacleJudge.withBuildingObstacleMode(BuildingObstacleMode.HARD_BUILDINGS)) {
            for (int step : new int[]{1, 2, 4, 8}) {
                var config = config().withPathGridStep(step);
                var route = FootprintStructureFixture.withSnapshot(snapshot, () -> find(config, 48));
                assertTrue(route.success());
                assertTrue(route.rawPath().stream().anyMatch(p -> Math.abs(p.getZ()) > 2));
                assertFalse(FootprintStructureFixture.withSnapshot(snapshot, () -> find(config, 0)).success());
            }
        }
    }

    @Test
    void pinnedGradeRetrySkirtsADeepDropWithoutOpeningABlockedPass() {
        var original = config();
        var retry = original.forPinnedGradeRetry().snapshot();
        assertFalse(original.pinnedGradeRetry());
        assertTrue(retry.pinnedGradeRetry());
        assertEquals(1, retry.effectivePathGridStep());
        var terrain = new FlatTerrain(48, false, 0, true);
        var route = new BandPathfinder().findPath(START, END, 1, null, null, terrain, retry);
        assertTrue(route.success());
        assertTrue(route.rawPath().stream().allMatch(p -> terrain.height(p.getX(), p.getZ()) == 64));
        assertTrue(route.rawPath().stream().anyMatch(p -> Math.abs(p.getZ()) >= 10));
        var wall = FootprintStructureFixture.snapshot(new BlockPos(0, 64, 0));
        try (var ignored = ObstacleJudge.withBuildingObstacleMode(BuildingObstacleMode.HARD_BUILDINGS)) {
            assertFalse(FootprintStructureFixture.withSnapshot(wall, () -> find(retry, 0)).success());
        }
    }

    @Test
    void blockedOutgoingEdgeDoesNotCloseTheOtherExitsOfTheStart() {
        var snapshot = FootprintStructureFixture.snapshot(START.east(4));
        try (var ignored = ObstacleJudge.withBuildingObstacleMode(BuildingObstacleMode.HARD_BUILDINGS)) {
            var result = FootprintStructureFixture.withSnapshot(snapshot, () -> find(config(), 32));
            assertTrue(result.success(), "起点东侧的建筑只封闭相交边，南北出口仍能绕行");
            assertEquals(START, result.rawPath().getFirst());
            assertEquals(END, result.rawPath().getLast());
        }
    }

    private static PathfindingCostConfig config() {
        var config = new PathfindingCostConfig();
        config.setPathGridStep(8);
        return config;
    }

    private static PathResult find(PathfindingCostConfig config, int zBound) {
        return new BandPathfinder().findPath(START, END, 1, null, null, new FlatTerrain(zBound), config);
    }

    private record FlatTerrain(int zBound, boolean missingColumn, int centerZ, boolean drop) implements PathTerrainField {
        private FlatTerrain(int zBound, boolean missingColumn, int centerZ) { this(zBound, missingColumn, centerZ, false); }
        private FlatTerrain(int zBound) { this(zBound, false, 0); }
        private FlatTerrain(int zBound, boolean missingColumn) { this(zBound, missingColumn, 0); }
        public int seaLevel() { return 63; }
        public int height(int x, int z) { return drop && x >= -58 && x <= -45 && Math.abs(z) < 10 ? 53 : 64; }
        public int oceanFloor(int x, int z) { return height(x, z); }
        public boolean isColumnWater(int x, int z) { return false; }
        public boolean isNearWater(int x, int z, int distance) { return false; }
        public Holder<Biome> biome(int x, int z) { return null; }
        public boolean contains(int x, int z) {
            return x >= -80 && x <= 80 && Math.abs(z - centerZ) <= zBound && !(missingColumn && x == -4 && z == -3);
        }
        public int step() { return drop ? 1 : 8; }
    }
}
