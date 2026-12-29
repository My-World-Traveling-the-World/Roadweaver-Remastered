/* 文件职责：通过 Fabric 共享接口和正式施工入口验证两座巨构在选线、终验和落块时的边界。 */
package net.shiroha233.roadweaver.pathlogic.validation;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.IntStream;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderOwner;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.shiroha233.roadweaver.compat.SanctuaryRoadGuard;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.decoration.system.AboveColumnClearer;
import net.shiroha233.roadweaver.decoration.system.RoadBlockPlacer;
import net.shiroha233.roadweaver.pathlogic.bridge.BuoyBuilder;
import net.shiroha233.roadweaver.pathlogic.construction.RoadConstructionVolumePlanner;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.pathlogic.structures.BenchmarkPlanningScope;
import net.shiroha233.roadweaver.pathlogic.structures.ObstacleJudge;
import net.shiroha233.roadweaver.pathlogic.structures.PlanningSnapshot;
import net.shiroha233.roadweaver.pathlogic.structures.ProtectedGapEvaluator;
import net.shiroha233.roadweaver.pathlogic.structures.RoutingObstacleArea;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import net.shiroha233.roadweaver.pathlogic.tunnel.TunnelShellGeometry;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import net.shiroha233.roadweaver.util.RoadInputUnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

final class SanctuaryProtectionTest {
    private static final String TREE = "plaincraft_erdtree_sanctuary:bounds_v1";
    private static final String CITY = "ac_nailong_1:bounds_v1";
    private static final BlockPos CITY_EDGE = new BlockPos(-8192, 64, -2048);
    private static final BlockPos TREE_EDGE = new BlockPos(12840, 64, 4096);
    // 城心在原点时，这个圆外角属于已注入区块 (-34, -55)，邻接的西、北两块均未注入。
    private static final BlockPos SNAPSHOT_CORNER = new BlockPos(-544, 64, -880);
    private static final Holder<Biome> PLAINS = Holder.Reference.createStandAlone(new HolderOwner<>() {}, Biomes.PLAINS);
    private final List<String> installed = new ArrayList<>();
    private final boolean previousBuildings = ConfigService.get().structureAvoidanceEnabled();

    private void publish(String key, Function<ServerLevel, int[]> provider) {
        assertNull(FabricLoader.getInstance().getObjectShare().putIfAbsent(key, provider));
        installed.add(key);
    }

    @AfterEach
    void restore() {
        for (var key : installed) FabricLoader.getInstance().getObjectShare().remove(key);
        ConfigService.get().structurePrediction().setStructureAvoidanceEnabled(previousBuildings);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3})
    void installedCirclesProtectEveryHeightEvenBeforeSnapshotBiomesArePainted(int mods) throws Exception {
        boolean tree = (mods & 1) != 0, city = (mods & 2) != 0;
        if (tree) publish(TREE, level -> new int[]{10240, 4096, 2600});
        if (city) publish(CITY, level -> new int[]{-9216, -2048, 1024});
        var level = level(Level.OVERWORLD);
        var world = world(level, PLAINS, new HashMap<>());
        try (var scope = StructureAvoidanceService.activatePlanningSnapshot(level, null)) {
            for (var mode : StructureAvoidanceService.BuildingObstacleMode.values()) {
                try (var ignored = ObstacleJudge.withBuildingObstacleMode(mode)) {
                    assertEquals(tree, ObstacleJudge.blocksPlanningObstacle(TREE_EDGE, 0));
                    assertEquals(city, ObstacleJudge.blocksPlanningObstacle(CITY_EDGE, 0));
                    assertEquals(city, ObstacleJudge.blocksPlanningObstacle(CITY_EDGE.offset(2, -90, 2), 2));
                    assertFalse(ObstacleJudge.blocksPlanningObstacle(CITY_EDGE.offset(2, -90, 3), 2));
                    assertFalse(ObstacleJudge.blocksPlanningObstacle(BlockPos.ZERO, 0));
                }
            }
            for (var edge : List.of(CITY_EDGE, TREE_EDGE)) {
                boolean expected = edge.equals(CITY_EDGE) ? city : tree;
                for (int y : new int[]{-40, 64, 1500}) {
                    var pos = edge.atY(y);
                    assertEquals(expected, StructureAvoidanceService.shouldAvoidPlanning(pos, 0));
                    assertEquals(expected, RoadConstructionSafety.isProtectedColumn(world, pos));
                    assertEquals(expected, RoadConstructionSafety.isProtectedPreparedBlock(world, pos, null));
                    assertEquals(expected, RoadConstructionSafety.isProtectedExactConstructionBlock(world, pos, null));
                    assertEquals(expected, RoadConstructionSafety.isProtectedTunnelVolumeWithoutStructures(world, pos, 2000));
                    assertFalse(RoadConstructionSafety.isProtectedColumn(world, pos.east()));
                    assertFalse(StructureAvoidanceService.shouldAvoidPlanning(pos.east(), 0));
                }
            }
        }
        assertFalse(SanctuaryRoadGuard.forLevel(level(Level.NETHER)).hasBounds());
        assertFalse(StructureAvoidanceService.shouldAvoidPlanning(CITY_EDGE, 0));
    }

    @Test
    void aLateCityIsRetriedAndEachWorldFreezesItsOwnLayout() throws Exception {
        var values = new AtomicReference<int[]>();
        publish(CITY, level -> {
            if (values.get() != null && values.get().length == 0) throw new IllegalStateException("临时不可用");
            return values.get();
        });
        var level = level(Level.OVERWORLD);
        assertFalse(SanctuaryRoadGuard.forLevel(level).hasBounds());
        try (var scope = StructureAvoidanceService.activatePlanningSnapshot(level, null)) {
            assertFalse(StructureAvoidanceService.shouldAvoidPlanning(CITY_EDGE, 4));
            assertFalse(StructureAvoidanceService.shouldAvoidPlanning(BlockPos.ZERO, 0));
        }
        values.set(new int[0]);
        var failure = assertThrows(RoadInputUnavailableException.class, () -> SanctuaryRoadGuard.forLevel(level));
        assertInstanceOf(IllegalStateException.class, failure.getCause());
        values.set(new int[]{-9216, -2048});
        assertThrows(RoadInputUnavailableException.class, () -> SanctuaryRoadGuard.forLevel(level));
        values.set(new int[]{-9216, -2048, 1024});
        assertTrue(SanctuaryRoadGuard.forLevel(level).contains(-8192, -2048));
        values.get()[0] = 2048;
        assertTrue(SanctuaryRoadGuard.forLevel(level).contains(-8192, -2048));
        var reopened = SanctuaryRoadGuard.forLevel(level(Level.OVERWORLD));
        assertFalse(reopened.contains(-8192, -2048));
        assertTrue(reopened.contains(2048, -2048));
        assertFalse(reopened.contains(Integer.MIN_VALUE, Integer.MAX_VALUE));
    }

    @ParameterizedTest
    @ValueSource(strings = {"plaincraft_erdtree_sanctuary", "ac_nailong_1"})
    void oldBiomeProtectionStillAppliesWhenTheLayoutIsUnavailable(String namespace) throws Exception {
        var biome = Holder.Reference.createStandAlone(new HolderOwner<Biome>() {}, ResourceKey.create(
                Registries.BIOME, ResourceLocation.fromNamespaceAndPath(namespace, "erdtree_sanctuary_transition")));
        var level = level(Level.OVERWORLD);
        assertTrue(RoadConstructionSafety.isProtectedColumn(world(level, biome, new HashMap<>()), CITY_EDGE));
        assertFalse(RoadConstructionSafety.isProtectedColumn(world(level, PLAINS, new HashMap<>()), CITY_EDGE));
    }

    @Test
    void anInactiveTreeDoesNotLetFuzzyCityBiomesExpandThePreciseCircle() throws Exception {
        publish(CITY, level -> new int[]{-9216, -2048, 1024});
        publish(TREE, level -> null);
        var level = level(Level.OVERWORLD);
        var biome = Holder.Reference.createStandAlone(new HolderOwner<Biome>() {}, ResourceKey.create(
                Registries.BIOME, ResourceLocation.fromNamespaceAndPath("ac_nailong_1", "erdtree_sanctuary_transition")));
        var world = world(level, biome, new HashMap<>());
        assertFalse(SanctuaryRoadGuard.forLevel(level).needsBiomes());
        assertTrue(RoadConstructionSafety.isProtectedColumn(world, CITY_EDGE));
        assertFalse(RoadConstructionSafety.isProtectedColumn(world, CITY_EDGE.east()));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 8, 16})
    void onlyInjectedChunksExtendTheCircleAndDoNotLeakAcrossWorlds(int marker) throws Exception {
        int[] city = marker == 0 ? new int[]{0, 0, 1024} : new int[]{0, 0, 1024, marker};
        publish(CITY, level -> city);
        publish(TREE, level -> new int[]{10240, 4096, 2600, 16});
        var level = level(Level.OVERWORLD);
        var bounds = SanctuaryRoadGuard.forLevel(level);
        assertEquals(marker == 16, bounds.contains(-544, -880));
        assertFalse(bounds.contains(-545, -880));
        assertFalse(bounds.contains(-544, -881));
        assertTrue(bounds.contains(1024, 0), "未注入区块内的精确圆边仍受保护");
        assertFalse(bounds.contains(1025, 0));
        assertTrue(bounds.contains(10240 - 1984, 4096 - 1696), "黄金树同样保留快照边角");
        assertFalse(bounds.contains(10240 - 1985, 4096 - 1696));
        try (var scope = StructureAvoidanceService.activatePlanningSnapshot(level, null)) {
            assertEquals(marker == 16, ObstacleJudge.blocksPlanningObstacle(SNAPSHOT_CORNER, 0));
            assertEquals(marker == 16, StructureAvoidanceService.shouldAvoidPlanning(SNAPSHOT_CORNER.offset(-2, 0, -2), 2));
            assertFalse(StructureAvoidanceService.shouldAvoidPlanning(SNAPSHOT_CORNER.offset(-3, 0, -2), 2));
            assertEquals(marker == 16, bounds.intersects(-560, -896, -544, -880));
            assertFalse(bounds.intersects(-560, -896, -545, -880));
        }
        if (marker == 16) {
            city[3] = 0;
            assertTrue(SanctuaryRoadGuard.forLevel(level).contains(-544, -880));
            assertFalse(SanctuaryRoadGuard.forLevel(level(Level.OVERWORLD)).contains(-544, -880));
        }
    }

    @Test
    void snapshotCornerStopsEarthworkAndPavingButItsOutsideNeighborIsBuilt() throws Exception {
        publish(CITY, level -> new int[]{0, 0, 1024, 16});
        var level = level(Level.OVERWORLD);
        var writes = new HashMap<BlockPos, BlockState>();
        var world = world(level, PLAINS, writes);
        var outside = SNAPSHOT_CORNER.west();
        var grade = RoadConstructionSafety.prepareRoadGrade(world, null, outside,
                List.of(outside, SNAPSHOT_CORNER), new int[]{64, 64}, new int[]{65, 65});
        assertTrue(grade.ready(), grade::reason);
        assertEquals(Map.of(outside, Blocks.AIR.defaultBlockState()), writes);
        for (var position : List.of(SNAPSHOT_CORNER, outside)) {
            RoadBlockPlacer.placeRoadBlock(world, Blocks.STONE.defaultBlockState(), position,
                    List.of(Blocks.STONE_BRICKS.defaultBlockState()), RandomSource.create(1), new ModConfig());
        }
        assertEquals(Blocks.STONE_BRICKS.defaultBlockState(), writes.get(outside.below()));
        assertTrue(writes.keySet().stream().allMatch(position -> position.getX() == outside.getX()));
        assertEquals(0, AboveColumnClearer.clearTunnelBoreHeadroom(world, SNAPSHOT_CORNER, null, null, 4));
    }

    @Test
    void earthworkAndIndependentWritersLeaveTheInnerColumnAloneInEitherOrder() throws Exception {
        publish(CITY, level -> new int[]{-9216, -2048, 1024});
        var level = level(Level.OVERWORLD);
        var writes = new HashMap<BlockPos, BlockState>();
        var world = world(level, PLAINS, writes);
        for (var positions : List.of(List.of(CITY_EDGE, CITY_EDGE.east()), List.of(CITY_EDGE.east(), CITY_EDGE))) {
            writes.clear();
            var grade = RoadConstructionSafety.prepareRoadGrade(world, null, CITY_EDGE.east(),
                    positions, new int[]{64, 64}, new int[]{65, 65});
            assertTrue(grade.ready(), grade::reason);
            assertEquals(Map.of(CITY_EDGE.east(), Blocks.AIR.defaultBlockState()), writes);
        }
        writes.clear();
        BuoyBuilder.placeBuoy(world, CITY_EDGE, 63, null, null);
        RoadBlockPlacer.placeRoadBlock(world, Blocks.STONE.defaultBlockState(), CITY_EDGE,
                List.of(Blocks.STONE_BRICKS.defaultBlockState()), RandomSource.create(1), null);
        assertEquals(0, AboveColumnClearer.clearTunnelBoreHeadroom(world, CITY_EDGE, null, null, 4));
        assertEquals(0, AboveColumnClearer.clearForcedHeadroom(world, CITY_EDGE, null, 4));
        assertTrue(writes.isEmpty());
        assertEquals(1, AboveColumnClearer.clearTunnelBoreHeadroom(world, CITY_EDGE.east(), null, null, 4));
    }

    @Test
    void cachedPathsAndRebuiltShouldersKeepJustTheIntersectingStationAsAGap() throws Exception {
        publish(CITY, level -> new int[]{-9216, -2048, 1024});
        var level = level(Level.OVERWORLD);
        ConfigService.get().structurePrediction().setStructureAvoidanceEnabled(false);
        var edge = new StructureConnection(CITY_EDGE.north(100), CITY_EDGE.south(100));
        assertTrue(ProtectedGapEvaluator.intersectsPreparedPath(level, edge, List.of(edge.from(), edge.to())));
        var road = road(1, null);
        assertTrue(ProtectedGapEvaluator.intersectsPreparedRoute(level, edge, road.roadSegmentList()));
        var gaps = ProtectedGapEvaluator.protectedGapSpans(level, edge, road.roadSegmentList());
        assertEquals(List.of(new RoadSpan(CITY_EDGE.east(), CITY_EDGE.east(), SpanType.PROTECTED_GAP, "sanctuary")), gaps);
        assertTrue(ProtectedGapEvaluator.protectedGapSpans(level, edge, road(2, null).roadSegmentList()).isEmpty());
    }

    @Test
    void cachedEdgeChecksInjectedShoulderAndDoesNotBlockAnEmptyDiagonal() throws Exception {
        publish(CITY, level -> new int[]{8, 8, 16, 16});
        var level = level(Level.OVERWORLD);
        ConfigService.get().structurePrediction().setStructureAvoidanceEnabled(false);
        int radius = ObstacleJudge.planningRoadRadius();
        // 最西块中心在 (-8, 8)，西缘 (-16, 8) 比精确圆多出整整 8 格。
        var shoulder = new BlockPos(-16 - radius, 64, 8);
        var edge = new StructureConnection(shoulder.north(96), shoulder.south(96));
        assertTrue(ProtectedGapEvaluator.intersectsPreparedPath(level, edge, List.of(edge.from(), edge.to())));
        assertTrue(ProtectedGapEvaluator.intersectsPreparedPath(level, edge, List.of(shoulder.west(), shoulder)));
        assertFalse(ProtectedGapEvaluator.intersectsPreparedPath(level, edge, List.of(edge.to().west(), edge.from().west())));
        var corner = new BlockPos(8, 64, 8);
        assertFalse(ProtectedGapEvaluator.intersectsPreparedPath(level, edge,
                List.of(corner.west(128), corner.north(128))), "外包矩形相交，实际斜线在城外");
    }

    @Test
    void skippingDistantEdgesKeepsTheSurveyForFutureBuildingChanges() throws Exception {
        publish(TREE, level -> new int[]{10240, 4096, 2600, 16});
        var level = level(Level.OVERWORLD);
        ConfigService.get().structurePrediction().setStructureAvoidanceEnabled(true);
        var road = road(1, null);
        var edge = new StructureConnection(PlanningUtils.posFrom2dKey(road.ownerA2dKey()),
                PlanningUtils.posFrom2dKey(road.ownerB2dKey()));
        try (var bound = BenchmarkPlanningScope.bindWithoutStructures(level, road);
             var survey = new RoutingObstacleArea.Survey(null)) {
            int radius = StructureAvoidanceService.requirePlanningSnapshot(level, edge).roadRadius();
            var a = new BlockPos(-100, 60, 0);
            var b = new BlockPos(100, 75, 40);
            var c = new BlockPos(0, 64, -70);
            assertFalse(ProtectedGapEvaluator.intersectsPreparedPath(level, edge, java.util.Arrays.asList(a, b, null, c)));
            assertEquals(new RoutingObstacleArea(-100 - radius, -70 - radius, 100 + radius, 40 + radius),
                    survey.bounds());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"ROAD", "BRIDGE", "TUNNEL"})
    void finalVolumesRespectTheCircleEvenWhenTheBuildingIndexIsEmpty(String role) throws Exception {
        publish(CITY, level -> new int[]{-9216, -2048, 1024});
        var context = contextWithoutBuildings();
        var span = role.equals("ROAD") ? null : SpanType.valueOf(role);
        // 洞身最外侧的墙在路面之外，桥面与普通路只让一格路肩压线。
        int offset = span == SpanType.TUNNEL ? 1 + TunnelShellGeometry.maxSideOffset() : 1;
        var road = road(offset, span);
        var hit = FinalRoadStructureValidator.validate(PlanningSnapshot.EMPTY, road, context);
        assertFalse(hit.safe());
        assertEquals(24, hit.collision().segmentIndex());
        assertEquals(CITY_EDGE.getX(), hit.collision().position().getX());
        var repaired = FinalRoadStructureValidator.retainConstructionGaps(PlanningSnapshot.EMPTY, road, context);
        assertNotNull(repaired);
        var center = CITY_EDGE.east(offset);
        assertTrue(repaired.spans().contains(new RoadSpan(center, center, SpanType.PROTECTED_GAP, "sanctuary")));
        assertTrue(FinalRoadStructureValidator.validate(PlanningSnapshot.EMPTY, repaired, context).safe());
        assertTrue(FinalRoadStructureValidator.validate(PlanningSnapshot.EMPTY, road(offset + 1, span), context).safe());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ROAD", "BRIDGE", "TUNNEL"})
    void expandedVolumesCatchTheFirstInjectedCornerAndReleaseTheNextColumnWest(String role) throws Exception {
        publish(CITY, level -> new int[]{0, 0, 1024, 16});
        var context = contextWithoutBuildings();
        var span = role.equals("ROAD") ? null : SpanType.valueOf(role);
        int offset = span == SpanType.TUNNEL ? 1 + TunnelShellGeometry.maxSideOffset() : 1;
        var firstHit = SNAPSHOT_CORNER.west(offset);
        var middle = firstHit.north(11);
        var road = roadAt(middle, span);
        var result = FinalRoadStructureValidator.validate(PlanningSnapshot.EMPTY, road, context);
        assertFalse(result.safe());
        assertEquals(35, result.collision().segmentIndex());
        assertEquals(SNAPSHOT_CORNER, result.collision().position().atY(64));
        var repaired = FinalRoadStructureValidator.retainConstructionGaps(PlanningSnapshot.EMPTY, road, context);
        assertNotNull(repaired);
        assertTrue(repaired.spans().stream().anyMatch(gap -> gap.type() == SpanType.PROTECTED_GAP
                && "sanctuary".equals(gap.reason()) && firstHit.equals(gap.start())));
        assertTrue(FinalRoadStructureValidator.validate(PlanningSnapshot.EMPTY, repaired, context).safe());
        assertTrue(FinalRoadStructureValidator.validate(PlanningSnapshot.EMPTY, roadAt(middle.west(), span), context).safe());
    }

    private static RoadConstructionVolumePlanner.Context contextWithoutBuildings() throws Exception {
        var guard = SanctuaryRoadGuard.forLevel(level(Level.OVERWORLD));
        var config = new ModConfig();
        config.structurePrediction().setStructureAvoidanceEnabled(false);
        return new RoadConstructionVolumePlanner.Context(config, (x, z) -> 128, (x, z) -> 40,
                (x, z) -> false, null, null, null, null, guard);
    }

    private static RoadData road(int offset, SpanType type) {
        return roadAt(CITY_EDGE.east(offset), type);
    }

    private static RoadData roadAt(BlockPos middle, SpanType type) {
        var centers = IntStream.rangeClosed(-24, 24).mapToObj(z -> middle.offset(0, 0, z)).toList();
        var segments = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p.west(), p, p.east()))).toList();
        List<RoadSpan> spans = type == null ? List.of() : List.of(new RoadSpan(centers.get(12), centers.get(36), type));
        return new RoadData(3, 0, List.of(), List.of(), segments, spans, Collections.nCopies(49, 64), 123L, 124L);
    }

    private static WorldGenLevel world(ServerLevel level, Holder<Biome> biome, Map<BlockPos, BlockState> writes) {
        return (WorldGenLevel) Proxy.newProxyInstance(WorldGenLevel.class.getClassLoader(),
                new Class<?>[]{WorldGenLevel.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getLevel" -> level;
                    case "getBiome" -> biome;
                    case "getMinBuildHeight" -> -64;
                    case "getMaxBuildHeight" -> 2048;
                    case "getHeight" -> 65;
                    case "getBlockState" -> {
                        BlockPos pos = (BlockPos) args[0];
                        yield writes.getOrDefault(pos, (pos.getY() <= 64 ? Blocks.STONE : Blocks.AIR).defaultBlockState());
                    }
                    case "setBlock" -> {
                        writes.put(((BlockPos) args[0]).immutable(), (BlockState) args[1]);
                        yield true;
                    }
                    default -> throw new AssertionError("意外访问世界 " + method.getName());
                });
    }

    private static ServerLevel level(ResourceKey<Level> dimension) throws Exception {
        var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        var level = (TestLevel) ((sun.misc.Unsafe) field.get(null)).allocateInstance(TestLevel.class);
        level.dimension = dimension;
        return level;
    }

    private static final class TestLevel extends ServerLevel {
        private ResourceKey<Level> dimension;
        private TestLevel() { super(null, null, null, null, null, null, null, false, 0, List.of(), false, null); }
        @Override public ResourceKey<Level> dimension() { return dimension; }
        @Override public long getSeed() { return 12345L; }
    }
}
