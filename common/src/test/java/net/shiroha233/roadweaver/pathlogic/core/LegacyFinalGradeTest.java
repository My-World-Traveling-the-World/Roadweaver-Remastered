/* 文件职责：经正式旧式求高入口验证末次长坡、端点及桥涵洞身约束共同生效。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.function.IntBinaryOperator;
import java.util.function.IntUnaryOperator;
import java.util.function.IntPredicate;
import java.util.function.Function;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderOwner;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BiomeTags;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.config.sub.RoadGenerationConfig;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathfinding.UnderseaTunnelPlanner;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner.Water;
import net.shiroha233.roadweaver.pathlogic.grade.SurfaceGradeLimits;
import net.shiroha233.roadweaver.pathlogic.grade.UnknownEndpointHeightRegistry;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathWidthRasterizer;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileSolverMode;
import net.shiroha233.roadweaver.pathlogic.structures.BenchmarkPlanningScope;
import net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder;
import net.shiroha233.roadweaver.pathlogic.validation.FinalOceanTunnelPlanner;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import net.shiroha233.roadweaver.tuning.RealTerrain;
import net.shiroha233.roadweaver.tuning.RealTerrainField;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

/** 使用列高世界和生产精采，固定输入可行时必须交付平缓剖面。 */
class LegacyFinalGradeTest {
    @TempDir Path directory;
    private String previousMode;
    private String previousGrade;
    private ModConfig previousConfig;
    private Field configField;

    @BeforeEach
    void prepareLegacyProfile() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        previousMode = System.getProperty(ProfileSolverMode.PROPERTY);
        previousGrade = System.getProperty(RoadConstants.GRADE_CAP_PROPERTY);
        System.setProperty(ProfileSolverMode.PROPERTY, "legacy");
        System.setProperty(RoadConstants.GRADE_CAP_PROPERTY, "loose");
        configField = ConfigService.class.getDeclaredField("INSTANCE");
        configField.setAccessible(true);
        previousConfig = (ModConfig) configField.get(null);
        configField.set(null, new ModConfig());
    }

    @AfterEach
    void restoreProfileInputs() throws Exception {
        restoreProperty(ProfileSolverMode.PROPERTY, previousMode);
        restoreProperty(RoadConstants.GRADE_CAP_PROPERTY, previousGrade);
        configField.set(null, previousConfig);
    }

    @Test
    void lockedEndSpreadsTwoBlocksOfRiseAcrossTheAvailableFourteenBlocks() throws Exception {
        try (var fixture = terrain(15, station -> 64, station -> false)) {
            var result = fixture.compute(64, 66, null, null, true, List.of());
            assertEquals(64, result.getFirst());
            assertEquals(66, result.getLast());
            assertGentle(result);
            assertPlainConstructionWindow(result);
        }
    }

    @Test
    void lockedStartSpreadsTheSameDescentWithoutChangingEitherEndpoint() throws Exception {
        try (var fixture = terrain(15, station -> 64, station -> false)) {
            var result = fixture.compute(66, 64, null, null, true, List.of());
            assertEquals(66, result.getFirst());
            assertEquals(64, result.getLast());
            assertGentle(result);
            assertPlainConstructionWindow(result);
        }
    }

    @Test
    void sharedApproachesStayFixedWhileTheRemainingRoadSuppliesTheGradeLength() throws Exception {
        int[] start = {64, 64, 64};
        int[] end = {66, 66, 66};
        try (var fixture = terrain(29, station -> 64, station -> false)) {
            var result = fixture.compute(64, 66, start, end, true, List.of());
            for (int offset = 0; offset < start.length; offset++) {
                assertEquals(start[offset], result.get(offset));
                assertEquals(end[offset], result.get(result.size() - 1 - offset));
            }
            assertArrayEquals(new int[]{64, 64, 64}, start, "共享引道输入不能被求高改写");
            assertArrayEquals(new int[]{66, 66, 66}, end, "共享引道输入不能被求高改写");
            assertGentle(result);
            assertPlainConstructionWindow(result);
        }
    }

    @ParameterizedTest
    @EnumSource(value = SpanType.class, names = {"BRIDGE", "ROAD_CROSSING", "CULVERT"})
    void crossingClearanceSurvivesTheFinalLongGradeRepair(SpanType type) throws Exception {
        int end = type == SpanType.BRIDGE ? 35 : 25;
        int clearance = type == SpanType.BRIDGE ? ConfigService.get().bridgeDeckClearance()
                : RoadConstants.SHALLOW_WATER_DECK_CLEARANCE;
        try (var fixture = terrain(57, station -> 64, station -> station >= 22 && station < end)) {
            var span = new RoadSpan(fixture.center(21), fixture.center(end), type);
            var spans = new ArrayList<>(List.of(span));
            var result = fixture.compute(64, 64, null, null, true, spans);
            assertEquals(64, result.getFirst());
            assertEquals(64, result.getLast());
            for (int station = 22; station < end; station++) {
                assertTrue(result.get(station) >= 64 + clearance,
                        "最终求高须保留该类跨越的真实水位净空，类型=" + type + " 净空=" + clearance + " 站点=" + station);
            }
            assertEquals(List.of(span), spans, "修坡沿用已选桥涵，不能清除跨度取得地表解");
            assertGentle(result, 21, end);
            assertPlainConstructionWindow(result);
        }
    }

    /** 圆头外沿碰水时，原位收边应保留干岸锁高和真正横跨河道的桥面。 */
    @Test
    void dryLandingKeepsItsLockedCenterAndRebuildsTheWaterSpansInBothDirections() throws Exception {
        try (var fixture = terrainWithDepth(57, station -> 64,
                (station, z) -> station == -1 && z == 20 || station >= 20 && station <= 36 ? 1 : 0)) {
            var water = new BlockPos(7, 0, 20);
            var centers = fixture.segments.stream().map(RoadSegmentPlacement::middlePos).toList();
            for (int width : List.of(9, 11, 13, 15)) {
                var line = PathWidthRasterizer.rasterizeStations(centers, width);
                assertTrue(line.getFirst().positions().contains(water));
                for (boolean forward : List.of(true, false)) {
                    var input = forward ? line : line.reversed();
                    var first = input.getFirst().middlePos();
                    var last = input.getLast().middlePos();
                    var registry = UnknownEndpointHeightRegistry.forLevel(fixture.level);
                    registry.preplan(PlanningUtils.pos2dKey(first), 64);
                    registry.preplan(PlanningUtils.pos2dKey(last), 64);
                    var config = ConfigService.get().snapshot();
                    config.roadAppearance().setRoadWidth(width);
                    var owner = new Road(fixture.level, new StructureConnection(first, last), null,
                            RoadGenerationConfig.from(config));
                    var raw = new RoadData(width, 0, List.of(), List.of(), input, List.of(), List.of(),
                            PlanningUtils.pos2dKey(first), PlanningUtils.pos2dKey(last));
                    RoadData actual;
                    try (var ignored = BenchmarkPlanningScope.bindWithoutStructures(fixture.level, raw)) {
                        actual = SavedRoadProfileStages.initial(owner, raw, fixture.cache, fixture.field,
                                StreamsReflowingCompat.openSession(null));
                    }
                    assertEquals(input.stream().map(RoadSegmentPlacement::middlePos).toList(),
                            actual.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList());
                    assertEquals(64, actual.targetY().getFirst());
                    assertEquals(64, actual.targetY().getLast());
                    var endpoint = actual.roadSegmentList().get(forward ? 0 : input.size() - 1);
                    assertEquals(line.getFirst().positions().size() - 1, endpoint.positions().size());
                    assertFalse(endpoint.positions().contains(water));
                    assertTrue(line.getFirst().positions().contains(water), "初稿仍可交给其他候选");
                    assertEquals(1, actual.spans().size());
                    assertEquals(SpanType.BRIDGE, actual.spans().getFirst().type());
                    assertTrue(actual.targetY().get(28) >= 66, "主河道继续保留桥面净空");
                    assertGentle(actual.targetY());
                }
            }
        }
    }

    @Test
    void aWetCenterOrAnUnknownEntranceCannotBeCutBackToForceAConnection() {
        var centers = java.util.stream.IntStream.rangeClosed(0, 16).mapToObj(x -> new BlockPos(x, 64, 0)).toList();
        var line = PathWidthRasterizer.rasterizeStations(centers, 9);
        for (var sample : List.of(Water.wet(64, 62), Water.unavailable())) {
            assertSame(line, EndpointProfileOps.dryBankShoulders(line, 9, (x, z) -> x == 0 && z == 0
                    ? sample : Water.wet(64, 62), 0));
        }
        var clipped = EndpointProfileOps.dryBankShoulders(line, 9, (x, z) ->
                z > 0 || x == 2 ? Water.wet(64, 62) : Water.dry(), 0);
        assertTrue(clipped.getFirst().positions().contains(new BlockPos(0, 0, 1)), "保留中心通行带的涉水证据");
        assertFalse(clipped.getFirst().positions().contains(new BlockPos(0, 0, 4)));
        assertSame(line.get(2), clipped.get(2), "河道中心需要完整路幅");
        assertSame(line.get(3), clipped.get(3), "收边不得跨过主河道");
    }

    @Test
    void selectedTunnelRetainsItsCoveredCoreAfterTheSurfaceWindowsAreClosed() throws Exception {
        try (var fixture = terrain(43, station -> station >= 18 && station <= 24 ? 80 : 64,
                station -> false)) {
            var span = new RoadSpan(fixture.center(17), fixture.center(25), SpanType.TUNNEL);
            var spans = new ArrayList<>(List.of(span));
            var result = fixture.compute(64, 64, null, null, true, spans);
            assertEquals(64, result.getFirst());
            assertEquals(64, result.getLast());
            int overburden = SurfaceGradeLimits.capture().tunnelCoreOverburden();
            for (int station = 18; station <= 24; station++) {
                assertTrue(result.get(station) <= 80 - overburden,
                        "最终长坡求解须保留已选洞身覆土，站点=" + station);
            }
            for (int station = 0; station < result.size(); station++) {
                if (station < 17 || station > 25) assertPlainConstructionWindow(List.of(result.get(station)));
            }
            assertEquals(List.of(span), spans);
            assertGentle(result);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {8, 32})
    void convertedSeaBridgeUsesTheActualSeabedCeilingWithoutItsFormerDeckFloor(int overburden) throws Exception {
        ConfigService.get().terrainProfile().setOceanUnderseaChance(1.0);
        ConfigService.get().planning().setMountainOverburdenBlocks(overburden);
        IntPredicate water = station -> station >= 288 && station <= 576;
        IntUnaryOperator surface = station -> station >= 161 && station <= 287
                || station >= 577 && station <= 703 ? 80 : 64;
        // 海床55与海平面63形成八格海水；两端各留128格岩体引道供18格高差缓降。
        try (var fixture = terrainWithDepth(865, surface, station -> water.test(station) ? 9 : 0)) {
            fixture.oceanAt(water);
            var bridge = new RoadSpan(fixture.center(288), fixture.center(576), SpanType.BRIDGE);
            var spans = new ArrayList<>(List.of(bridge));
            // 先以默认关闭状态检查同一跨海段，再允许转换并执行正式旧式求坡。
            assertEquals(List.of(bridge), UnderseaTunnelPlanner.convertLongOceanBridgesToUnderseaTunnels(
                    spans, fixture.segments, fixture.level, fixture.cache, Map.of()));
            ConfigService.get().roadAppearance().setTunnelEnabled(true);
            var result = fixture.compute(64, 64, null, null, true, spans);
            assertEquals(List.of(new RoadSpan(fixture.center(160), fixture.center(704), SpanType.TUNNEL)), spans,
                    "正式旧式入口须实际完成海桥转洞，并保留两岸洞口引道");
            assertEquals(64, result.getFirst());
            assertEquals(64, result.getLast());
            int ceiling = UnderseaTunnelPlanner.underseaRoadY(55, ConfigService.get().tunnelClearHeight());
            assertEquals(46, ceiling, "海底上界来自海床、洞内净高、顶壳和岩层覆土");
            for (int station = 288; station <= 576; station++) {
                assertTrue(result.get(station) <= ceiling,
                        "转换后不能抬回海面减覆土的高度或旧桥甲板下界，站点=" + station);
            }
            assertGentle(result);
            assertPlainConstructionWindow(result.subList(0, 160));
            assertPlainConstructionWindow(result.subList(705, result.size()));
        }
    }

    @Test
    void wideBendKeepsTheWholeShellBelowTheBedAfterFinalProjection() throws Exception {
        ConfigService.get().roadAppearance().setTunnelEnabled(true);
        ConfigService.get().terrainProfile().setOceanUnderseaChance(1.0);
        IntPredicate water = station -> station >= 288 && station <= 576;
        IntUnaryOperator surface = station -> station >= 161 && station <= 287
                || station >= 577 && station <= 703 ? 80 : 64;
        // 弯道内侧第 421、423 站的侧墙共用这列，取路缘插值高度。仅这列的海床从 55 降到 49。
        IntBinaryOperator depth = (station, z) -> {
            if (!water.test(station)) return 0;
            return station == 419 && z == 21 ? 15 : 9;
        };
        try (var fixture = terrainWithDepth(865, surface, depth)) {
            fixture.oceanAt(water);
            var centers = fixture.segments.stream().map(RoadSegmentPlacement::middlePos)
                    .map(pos -> pos.offset(0, 0, Math.clamp(pos.getX() - 428, 0, 16))).toList();
            fixture.width = 7;
            fixture.segments.clear();
            fixture.segments.addAll(PathWidthRasterizer.rasterizeStations(centers, fixture.width));
            var bridge = new RoadSpan(fixture.center(288), fixture.center(576), SpanType.BRIDGE);
            var spans = new ArrayList<>(List.of(bridge));
            var result = fixture.compute(64, 64, null, null, true, spans);
            assertEquals(List.of(new RoadSpan(fixture.center(160), fixture.center(704), SpanType.TUNNEL)), spans);
            var road = new RoadData(fixture.width, 0, List.of(), List.of(), fixture.segments, List.of(bridge),
                    java.util.Collections.nCopies(centers.size(), 64), 0L, 864L);
            var selected = FinalOceanTunnelPlanner.choose(road, (x, z) -> water.test(x - 8)
                            ? Water.wet(63, 64 - depth.applyAsInt(x - 8, z)) : Water.dry(),
                    pos -> true, (x, z, roof) -> roof >= surface.applyAsInt(x - 8), -63, 1,
                    RoadDataValidator::isValidFinalRoad);
            assertCovered(fixture.segments, centers, result, depth);
            assertEquals(spans, selected.spans());
            assertCovered(fixture.segments, centers, selected.targetY(), depth);
        }
    }

    private static void assertCovered(List<RoadSegmentPlacement> segments, List<BlockPos> centers,
                                      List<Integer> result, IntBinaryOperator depth) {
        int[] profile = result.stream().mapToInt(Integer::intValue).toArray();
        assertEquals(64, result.getFirst());
        assertEquals(64, result.getLast());
        // 弯道斜边按实际水平里程计，七站可能已超过七格。
        for (int i = 0; i < centers.size(); i++) {
            double distance = 0;
            for (int j = i + 1; j < centers.size(); j++) {
                var previous = centers.get(j - 1);
                var current = centers.get(j);
                distance += Math.hypot(current.getX() - previous.getX(), current.getZ() - previous.getZ());
                if (distance > 7) break;
                assertTrue(Math.abs(result.get(i) - result.get(j)) <= 1, "七格内高差超限 " + i + "→" + j);
            }
        }
        boolean deepWall = false;
        for (int i = 160; i <= 704; i++) {
            var section = PlannedSectionBuilder.plannedSection(segments.get(i), i, centers, profile, 160);
            assertNotNull(section);
            for (var column : section.shell()) {
                int waterDepth = depth.applyAsInt(column.getX() - 8, column.getZ());
                if (waterDepth == 0) continue;
                if (waterDepth == 15 && section.walls().contains(column)) deepWall = true;
                int ceiling = UnderseaTunnelPlanner.underseaRoadY(64 - waterDepth, ConfigService.get().tunnelClearHeight());
                assertTrue(column.getY() <= ceiling, "站点=" + i + " 洞壳=" + column + " 海床上界=" + ceiling);
            }
        }
        assertTrue(deepWall, "海沟必须覆盖实际施工侧墙");
    }

    @Test
    void nearSeaSharedPlatformReportsARealConflictWhileTheSeabedCeilingStaysInForce() throws Exception {
        ConfigService.get().roadAppearance().setTunnelEnabled(true);
        ConfigService.get().terrainProfile().setOceanUnderseaChance(1.0);
        ConfigService.get().planning().setMountainOverburdenBlocks(32);
        IntPredicate water = station -> station >= 288 && station <= 576;
        IntUnaryOperator surface = station -> station >= 161 && station <= 287
                || station >= 577 && station <= 703 ? 80 : 64;
        int[] platform = new int[259];
        Arrays.fill(platform, 64);
        try (var fixture = terrainWithDepth(865, surface, station -> water.test(station) ? 9 : 0)) {
            fixture.oceanAt(water);
            var spans = new ArrayList<>(List.of(
                    new RoadSpan(fixture.center(288), fixture.center(576), SpanType.BRIDGE)));
            // 共享64平台止于258站，距首个海底46站仅30格；普通长坡无法在该距离下降18格。
            var failure = assertThrows(ProfileConflict.Rejected.class,
                    () -> fixture.compute(64, 64, platform, null, true, spans));
            assertNotNull(failure.conflict());
            assertEquals(SpanType.TUNNEL, spans.getFirst().type(), "冲突必须发生在真实海桥转洞后的同一候选");
            assertEquals(64, platform[258]);
            assertArrayEquals(platform, UnknownEndpointHeightRegistry.forLevel(fixture.level)
                    .lockedProfile(PlanningUtils.pos2dKey(fixture.center(0))),
                    "真正互斥时不能篡改已发布共享平台取得表面成功");
        }
    }

    @Test
    void disablingSlopeLimitsKeepsTheFixedEndpointWithoutAddingALongGradeConstraint() throws Exception {
        try (var fixture = terrain(15, station -> 64, station -> false)) {
            var result = fixture.compute(64, 66, null, null, false, List.of());
            assertEquals(64, result.getFirst());
            assertEquals(66, result.getLast());
            assertEquals(64, result.get(result.size() - 8));
            assertPlainConstructionWindow(result);
        }
    }

    @Test
    void impossibleEndpointDistanceReportsTheConflictWithoutChangingTheSharedPlan() throws Exception {
        try (var fixture = terrain(8, station -> 64, station -> false)) {
            var failure = assertThrows(ProfileConflict.Rejected.class,
                    () -> fixture.compute(64, 66, null, null, true, List.of()));
            assertNotNull(failure.conflict().repairCenter(), "开局局修需要能定位到原路的世界坐标");
            assertTrue(fixture.segments.stream().anyMatch(segment ->
                    segment.middlePos().equals(failure.conflict().repairCenter())));
            var registry = UnknownEndpointHeightRegistry.forLevel(fixture.level);
            assertEquals(66, registry.lockedHeight(PlanningUtils.pos2dKey(fixture.center(7)),
                    64, new int[]{64}, 0));
        }
    }

    @Test
    void cancellationBeforeSamplingLeavesTheInterruptionVisibleToTheCaller() throws Exception {
        try (var fixture = terrain(15, station -> 64, station -> false)) {
            Thread.currentThread().interrupt();
            try {
                assertThrows(CancellationException.class,
                        () -> fixture.compute(64, 66, null, null, true, List.of()));
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
        }
    }

    @Test
    void cancellationFromThePhysicalTunnelSelectorStopsTheFinalProfile() throws Exception {
        try (var fixture = terrain(15, station -> 64, station -> false)) {
            var calls = new java.util.concurrent.atomic.AtomicInteger();
            try {
                assertThrows(CancellationException.class,
                        () -> fixture.compute(64, 66, null, null, true, List.of(), preview -> {
                            calls.incrementAndGet();
                            Thread.currentThread().interrupt();
                            return new boolean[preview.size()];
                        }));
                assertEquals(1, calls.get(), "末次求坡须消费正式物理选洞入口");
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
        }
    }

    private Fixture terrain(int stations, IntUnaryOperator height, IntPredicate water) throws Exception {
        return terrainWithDepth(stations, height, station -> water.test(station) ? 1 : 0);
    }

    private Fixture terrainWithDepth(int stations, IntUnaryOperator height, IntUnaryOperator depth) throws Exception {
        return terrainWithDepth(stations, height, (station, z) -> depth.applyAsInt(station));
    }

    private Fixture terrainWithDepth(int stations, IntUnaryOperator height, IntBinaryOperator depth) throws Exception {
        Path input = directory.resolve("terrain.csv");
        var csv = new StringBuilder("x,z,surfaceY,groundY,isWater,waterDepth,biome\n");
        int width = Math.max(96, Math.ceilDiv(stations + 24, 16) * 16);
        for (int z = 0; z < 48; z++) {
            for (int x = 0; x < width; x++) {
                int station = x - 8;
                int surface = height.applyAsInt(station);
                int waterDepth = depth.applyAsInt(station, z);
                csv.append(x).append(',').append(z).append(',').append(surface).append(',')
                        .append(surface - waterDepth).append(',').append(waterDepth > 0).append(',')
                        .append(waterDepth).append(",minecraft:plains\n");
            }
        }
        Files.writeString(input, csv);
        return new Fixture(RealTerrain.load(input.toString()), stations);
    }

    private static void assertGentle(List<Integer> profile) {
        assertGentle(profile, -1, -1);
    }

    private static void assertGentle(List<Integer> profile, int crossingStart, int crossingEnd) {
        for (int station = 1; station < profile.size(); station++) {
            assertTrue(Math.abs(profile.get(station) - profile.get(station - 1)) <= 1,
                    "相邻整数站不能形成断崖，站点=" + station + " 剖面=" + profile);
            if (station >= 2) {
                assertTrue(Math.abs(profile.get(station) - profile.get(station - 2)) <= 1,
                        "普通路段隔站高差超限，站点=" + station + " 剖面=" + profile);
            }
            if (station >= 7 && (station < crossingStart || station - 7 > crossingEnd)) {
                assertTrue(Math.abs(profile.get(station) - profile.get(station - 7)) <= 1,
                        "末次锁高和桥涵处理后每七格水平距离最多升降一格，站点=" + station + " 剖面=" + profile);
            }
        }
    }

    private static void assertPlainConstructionWindow(List<Integer> profile) {
        for (int height : profile) assertTrue(height >= 59 && height <= 66,
                "普通平地须满足默认挖五填二的施工窗口，高度=" + height);
    }

    private static void restoreProperty(String name, String value) {
        if (value == null) System.clearProperty(name);
        else System.setProperty(name, value);
    }

    /** 复用存档回放的只读世界，跨测试包只取得现有入口所需的世界与精采缓存。 */
    private static final class Fixture implements AutoCloseable {
        private final AutoCloseable access;
        private final AutoCloseable planning;
        private final ServerLevel level;
        private final TerrainSamplingCache cache;
        private final RealTerrainField field;
        private final List<RoadSegmentPlacement> segments;
        private int width = 1;
        private final Map<Long, Holder<Biome>> biomes;

        Fixture(RealTerrain terrain, int stations) throws Exception {
            var type = Class.forName("net.shiroha233.roadweaver.tuning.SavedTerrainAccess");
            var constructor = type.getDeclaredConstructor(RealTerrain.class);
            constructor.setAccessible(true);
            access = (AutoCloseable) constructor.newInstance(terrain);
            var levelField = type.getDeclaredField("level");
            var cacheField = type.getDeclaredField("cache");
            levelField.setAccessible(true);
            cacheField.setAccessible(true);
            level = (ServerLevel) levelField.get(access);
            cache = (TerrainSamplingCache) cacheField.get(access);
            // 全域为陆地群系；水列来自本例列高，洞身检查无需访问未初始化的噪声生成器。
            var biome = Holder.direct(new Biome.BiomeBuilder()
                    .hasPrecipitation(true).temperature(0.5F).downfall(0.5F)
                    .specialEffects(new BiomeSpecialEffects.Builder().fogColor(0).waterColor(0)
                            .waterFogColor(0).skyColor(0).build())
                    .generationSettings(BiomeGenerationSettings.EMPTY).mobSpawnSettings(MobSpawnSettings.EMPTY).build());
            var biomeField = TerrainSamplingCache.class.getDeclaredField("biomeCache");
            biomeField.setAccessible(true);
            @SuppressWarnings("unchecked") var cachedBiomes = (Map<Long, Holder<Biome>>) biomeField.get(cache);
            biomes = cachedBiomes;
            for (int z = terrain.minZ(); z <= terrain.maxZ(); z += 4) {
                for (int x = terrain.minX(); x <= terrain.maxX(); x += 4) {
                    biomes.put(((long) (x >> 2) << 32) | ((z >> 2) & 0xffffffffL), biome);
                }
            }
            field = new RealTerrainField(terrain, 1);
            segments = new ArrayList<>();
            for (int station = 0; station < stations; station++) {
                var center = new BlockPos(station + 8, 64, 16);
                segments.add(new RoadSegmentPlacement(center, List.of(center)));
            }
            planning = BenchmarkPlanningScope.openWithoutStructures();
        }

        BlockPos center(int station) {
            return segments.get(station).middlePos();
        }

        /** 本例显式指定海洋标签，仅修改离线缓存，不接入运行中世界注册表。 */
        void oceanAt(IntPredicate water) throws Exception {
            var ocean = Holder.Reference.createStandAlone(new HolderOwner<Biome>() {}, Biomes.OCEAN);
            var value = Holder.Reference.class.getDeclaredMethod("bindValue", Object.class);
            var tags = Holder.Reference.class.getDeclaredMethod("bindTags", Collection.class);
            value.setAccessible(true);
            tags.setAccessible(true);
            value.invoke(ocean, biomes.values().iterator().next().value());
            tags.invoke(ocean, List.of(BiomeTags.IS_OCEAN));
            for (int station = 0; station < segments.size(); station++) {
                if (!water.test(station)) continue;
                int x = center(station).getX();
                for (int z = 0; z < 48; z += 4) {
                    biomes.put(((long) (x >> 2) << 32) | ((z >> 2) & 0xffffffffL), ocean);
                }
            }
        }

        List<Integer> compute(int startY, int endY, int[] startProfile, int[] endProfile,
                              boolean slopeLimit, List<RoadSpan> spans) {
            return compute(startY, endY, startProfile, endProfile, slopeLimit, spans, null);
        }

        List<Integer> compute(int startY, int endY, int[] startProfile, int[] endProfile,
                              boolean slopeLimit, List<RoadSpan> spans,
                              Function<List<Integer>, boolean[]> tunnels) {
            var start = center(0).atY(startY);
            var end = center(segments.size() - 1).atY(endY);
            var registry = UnknownEndpointHeightRegistry.forLevel(level);
            registry.preplan(PlanningUtils.pos2dKey(start), startY, startProfile);
            registry.preplan(PlanningUtils.pos2dKey(end), endY, endProfile);
            var config = ConfigService.get().snapshot();
            config.roadAppearance().setRoadWidth(width);
            config.roadAppearance().setAveragingRadius(0);
            config.roadAppearance().setSlopeLimitEnabled(slopeLimit);
            return TargetYComputation.computeTargetY(level, segments, spans, cache, field,
                    RoadGenerationConfig.from(config), StreamsReflowingCompat.openSession(null),
                    new StructureConnection(start, end), 2, null, null, tunnels);
        }

        @Override public void close() throws Exception {
            try {
                planning.close();
            } finally {
                access.close();
            }
        }
    }
}
