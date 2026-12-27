package net.shiroha233.roadweaver.pathlogic.construction;

import java.awt.geom.Line2D;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.util.RandomSource;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.decoration.system.AboveColumnClearer;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

/** 用真实施工循环记录全部写块；只有外部墙查询和世界读写替换为可控边界。 */
class WallPavementProtectionTest {
    private static final BlockPos WALL = new BlockPos(-1, 64, 0);
    private static final BlockPos OPEN = new BlockPos(4, 64, 0);
    private static final Holder<Biome> BIOME = Holder.direct(new Biome.BiomeBuilder()
            .hasPrecipitation(true).temperature(0.5F).downfall(0.5F)
            .specialEffects(new BiomeSpecialEffects.Builder().fogColor(0).waterColor(0)
                    .waterFogColor(0).skyColor(0).build())
            .generationSettings(BiomeGenerationSettings.EMPTY).mobSpawnSettings(MobSpawnSettings.EMPTY).build());

    @Test void a1056SharedTailColumnsKeepTheirHalfSlabsInEitherConstructionOrder() throws Exception {
        var road = a1056Road();
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        var profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        var masks = ConstructionSpanMasks.of(road, 4);
        for (var column : List.of(new BlockPos(1941, 218, -860), new BlockPos(1953, 216, -874))) {
            var shared = SharedPavementStations.at(road, column).stream()
                    .filter(i -> profile[i] == column.getY()).toList();
            assertTrue(shared.size() > 2, "真实尾部列须覆盖多个重铺站");
            var owners = shared.stream().map(i -> SegmentPaver.isHalfStepColumn(
                    road, masks, centers, profile, i, column, column.getY())).distinct().toList();
            assertEquals(List.of(true), owners, "同列所有写入者须选取同一半砖归属");
            for (boolean reverse : List.of(false, true)) {
                var site = new Site(false);
                var order = reverse ? shared.reversed() : shared;
                for (int i : order) {
                    var segment = road.roadSegmentList().get(i);
                    var heights = new int[segment.positions().size()];
                    java.util.Arrays.fill(heights, column.getY());
                    for (var position : segment.positions()) site.initial.put(position.atY(column.getY() - 1),
                            Blocks.STONE.defaultBlockState());
                    var grade = new SegmentPaver.SegmentGrade(heights, heights.clone(), false, true, false);
                    assertTrue(SegmentPaver.paveSegment(site.world(), new SegmentPaver.PaveRequest(road,
                            segment, i, centers, profile, grade, 0, road.materials(), road.slabMaterials(),
                            RandomSource.create(8), new ModConfig(), new HashMap<>(), false, false, null),
                            ignored -> false));
                }
                var actual = site.state(column);
                assertTrue(actual.getBlock() instanceof SlabBlock, "共享列重铺后须留下实际半砖");
                assertEquals(SlabType.BOTTOM, actual.getValue(SlabBlock.TYPE));
            }
        }
    }

    @Test void a1056UpperShoulderCrossesOverTheLowerTunnelWithoutFillingIt() throws Exception {
        var road = a1056Road();
        var before = ConstructionSpanMasks.of(road, 0);
        assertTrue(before.tunnelAt(1498));
        assertFalse(before.directCrossingAt(1638), "实测拒建站漏了上层短跨");
        var completed = SelfCrossingSpans.complete(road);
        var after = ConstructionSpanMasks.of(completed, 0);
        assertTrue(after.directCrossingAt(1638), "路肩也须跨过下层洞身，不能填掉其净空");
        assertTrue(after.tunnelAt(1498));
        assertEquals(road.targetY(), completed.targetY());
        assertEquals(road.roadSegmentList(), completed.roadSegmentList());
        assertTrue(net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator
                .validateFinalRoad(completed).valid());
        assertSame(completed, SelfCrossingSpans.complete(completed), "重复定稿不增加重复跨度");
    }

    @Test void a1056MixedHeightTunnelColumnsAgreeAfterForwardAndReverseConstruction() throws Exception {
        RoadData road;
        try (var stream = getClass().getResourceAsStream("/construction/1056-a103-r3-road.json.gz");
             var gzip = new java.util.zip.GZIPInputStream(java.util.Objects.requireNonNull(stream));
             var reader = new java.io.InputStreamReader(gzip, java.nio.charset.StandardCharsets.UTF_8)) {
            road = RoadData.CODEC.parse(com.mojang.serialization.JsonOps.INSTANCE,
                    com.google.gson.JsonParser.parseReader(reader)).getOrThrow();
        }
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        var profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        var masks = ConstructionSpanMasks.of(road, 0);
        var columns = road.roadSegmentList().stream().flatMap(segment -> segment.positions().stream())
                .map(pos -> pos.atY(0)).distinct().toList();
        int checked = 0;
        for (var column : columns) {
            var shared = SharedPavementStations.at(road, column);
            if (!shared.stream().allMatch(masks::tunnelAt)) continue;
            var surfaces = shared.stream().map(i -> net.shiroha233.roadweaver.pathlogic.pathcalc.RoadHeightInterpolator
                    .getInterpolatedYNear(column.getX(), column.getZ(), centers, profile, i, 2))
                    .distinct().sorted().toList();
            if (surfaces.size() != 2 || surfaces.getLast() - surfaces.getFirst() != 1) continue;
            checked++;
            var expected = shared.stream().flatMap(i -> SegmentPaver.plannedTunnelPavement(
                    road, i, centers, profile, masks).stream()).filter(cell -> sameColumn(cell.position(), column)).toList();
            for (boolean reverse : List.of(false, true)) {
                var site = new Site(false);
                for (int i : shared) {
                    var segment = road.roadSegmentList().get(i);
                    var heights = net.shiroha233.roadweaver.pathlogic.pathcalc.RoadHeightInterpolator
                            .batchInterpolate(segment.positions(), i, centers, profile);
                    for (int n = 0; n < heights.length; n++) site.initial.put(
                            segment.positions().get(n).atY(heights[n] - 1), Blocks.STONE.defaultBlockState());
                }
                var world = site.world();
                for (int i : reverse ? shared.reversed() : shared) {
                    var segment = road.roadSegmentList().get(i);
                    var grade = SegmentPaver.planGrade(world, segment, i, centers, profile, true);
                    assertTrue(SegmentPaver.paveSegment(world, new SegmentPaver.PaveRequest(road,
                            segment, i, centers, profile, grade, 0, road.materials(), road.slabMaterials(),
                            RandomSource.create(8), new ModConfig(), new HashMap<>(), false, true, null),
                            ignored -> false));
                }
                for (var cell : expected) assertTrue(SegmentPaver.matchesPavementCell(
                        world, road, cell, site.state(cell.position())),
                        () -> "实际共列铺面须符合所有写入站，column=" + column + " reverse=" + reverse + " cell=" + cell);
                assertTrue(site.state(column.atY(surfaces.getLast() - 1)).getBlock() instanceof SlabBlock,
                        "一格高差共列不能被高站整砖重新堵住");
                for (int dy = 1; dy < new ModConfig().tunnelClearHeight(); dy++) {
                    assertTrue(site.state(column.atY(surfaces.getLast() + dy)).isAir());
                }
            }
        }
        assertEquals(25, checked, "完整1554站路稿的25处一格共列都须覆盖");
    }

    private RoadData a1056Road() throws Exception {
        try (var stream = getClass().getResourceAsStream("/construction/1056-a102-road.json.gz");
             var gzip = new java.util.zip.GZIPInputStream(java.util.Objects.requireNonNull(stream));
             var reader = new java.io.InputStreamReader(gzip, java.nio.charset.StandardCharsets.UTF_8)) {
            return RoadData.CODEC.parse(com.mojang.serialization.JsonOps.INSTANCE,
                    com.google.gson.JsonParser.parseReader(reader)).getOrThrow();
        }
    }

    @Test void materialFreeProfileStillExposesItsPurePavementGeometry() {
        for (boolean tunnel : List.of(false, true)) {
            var road = geometryRoad(0, List.of(), List.of(), tunnel);
            var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
            int[] profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
            var masks = ConstructionSpanMasks.of(road, 0);
            var mode = SegmentPaver.pavementMode(road);
            assertEquals(new SegmentPaver.PavementMode(false, false, false), mode);
            var geometry = SegmentPaver.plannedPavementGeometry(road, 1, centers, profile, masks, tunnel, mode);
            assertEquals(road.roadSegmentList().get(1).positions().size(), geometry.size());
            assertTrue(geometry.stream().allMatch(cell -> cell.material() == SegmentPaver.PavementMaterial.BASE));
            assertTrue(SegmentPaver.plannedOrdinaryPavement(road, 1, centers, profile, masks).isEmpty());
            assertTrue(SegmentPaver.plannedTunnelPavement(road, 1, centers, profile, masks).isEmpty(),
                    "材料未配置时，实际施工查询继续沿用不铺设的原行为");
        }
    }

    @Test void materialFreeProfileKeepsTheExplicitHalfStepModeOfItsSourceRoad() {
        for (boolean tunnel : List.of(false, true)) {
            var thin = geometryRoad(0, List.of(), List.of(), tunnel);
            var centers = thin.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
            int[] profile = thin.targetY().stream().mapToInt(Integer::intValue).toArray();
            var masks = ConstructionSpanMasks.of(thin, 0);
            var half = SegmentPaver.pavementMode(0, List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()));
            var geometry = SegmentPaver.plannedPavementGeometry(thin, 1, centers, profile, masks, tunnel, half);
            var midpoint = new BlockPos(1, 64, 1);
            assertTrue(geometry.contains(new SegmentPaver.PavementCell(midpoint, 65,
                    SegmentPaver.PavementMaterial.BOTTOM_SLAB)), "稀疏斜边中点必须保留实际底半砖形状");
            var whole = SegmentPaver.plannedPavementGeometry(thin, 1, centers, profile, masks, tunnel,
                    new SegmentPaver.PavementMode(false, false, false));
            assertTrue(whole.contains(new SegmentPaver.PavementCell(midpoint, 65, SegmentPaver.PavementMaterial.BASE)));
            assertFalse(whole.stream().anyMatch(cell -> cell.material() == SegmentPaver.PavementMaterial.BOTTOM_SLAB
                    || cell.material() == SegmentPaver.PavementMaterial.SLAB_CHOICE));
        }
    }

    @Test void pureGeometryUsesTheSuppliedModeEvenWhenRoadListsSuggestAnotherShape() {
        var road = geometryRoad(0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()), true);
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        var geometry = SegmentPaver.plannedPavementGeometry(road, 1, centers, profile,
                ConstructionSpanMasks.of(road, 0), true, new SegmentPaver.PavementMode(false, false, false));
        assertTrue(geometry.stream().allMatch(cell -> cell.material() == SegmentPaver.PavementMaterial.BASE),
                "纯入口不能再从临时RoadData的材料列表覆盖调用方携带的真实模式");
    }

    @Test void naturalAndNonSlabModesKeepTheirWholeBlockFallback() {
        var natural = SegmentPaver.pavementMode(1, List.of());
        var nonSlab = SegmentPaver.pavementMode(0, List.of(Blocks.COBBLESTONE.defaultBlockState()));
        assertEquals(new SegmentPaver.PavementMode(true, true, true), natural);
        assertEquals(new SegmentPaver.PavementMode(false, true, true), nonSlab);
        assertEquals(new SegmentPaver.PavementMode(false, true, false), SegmentPaver.pavementMode(0,
                List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState())));
        for (boolean tunnel : List.of(false, true)) {
            var road = geometryRoad(0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                    List.of(Blocks.COBBLESTONE.defaultBlockState()), tunnel);
            var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
            int[] profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
            var masks = ConstructionSpanMasks.of(road, 0);
            for (var mode : List.of(natural, nonSlab)) {
                var geometry = SegmentPaver.plannedPavementGeometry(road, 1, centers, profile, masks, tunnel, mode);
                var fallback = new SegmentPaver.PavementCell(new BlockPos(1, 64, 1), 65,
                        SegmentPaver.PavementMaterial.BASE_FALLBACK);
                assertTrue(geometry.contains(fallback), "自然路或非半砖候选都可能在原路基格放整块");
                assertTrue(SegmentPaver.matchesPavementCell(null, road, fallback, Blocks.STONE_BRICKS.defaultBlockState()));
            }
        }
    }

    @Test void actualAndPurePavementQueriesAgreeAcrossEveryStationAndSupportedMode() {
        var slabs = List.of(List.<BlockState>of(), List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()),
                List.of(Blocks.COBBLESTONE.defaultBlockState()),
                List.of(Blocks.COBBLESTONE.defaultBlockState(), Blocks.STONE_BRICK_SLAB.defaultBlockState()));
        for (boolean tunnel : List.of(false, true)) {
            for (int roadType : List.of(0, 1)) {
                for (var selected : slabs) {
                    var road = geometryRoad(roadType,
                            roadType == 1 ? List.of() : List.of(Blocks.STONE_BRICKS.defaultBlockState()), selected, tunnel);
                    var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
                    int[] profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
                    var masks = ConstructionSpanMasks.of(road, 0);
                    for (int station = 0; station < centers.size(); station++) {
                        var expected = tunnel ? SegmentPaver.plannedTunnelPavement(road, station, centers, profile, masks)
                                : SegmentPaver.plannedOrdinaryPavement(road, station, centers, profile, masks);
                        assertFalse(expected.isEmpty());
                        assertEquals(expected, SegmentPaver.plannedPavementGeometry(road, station, centers, profile,
                                masks, tunnel, SegmentPaver.pavementMode(road)));
                    }
                }
            }
        }
    }

    private static RoadData geometryRoad(int roadType, List<BlockState> materials, List<BlockState> slabs,
            boolean tunnel) {
        var centers = java.util.stream.IntStream.range(0, 5).mapToObj(i -> new BlockPos(i * 2, 64 + i, i * 2)).toList();
        var stations = centers.stream().map(p -> new RoadSegmentPlacement(p,
                List.of(p.atY(0), p.offset(-1, 0, -1).atY(0)))).toList();
        var spans = tunnel ? List.of(new RoadSpan(centers.getFirst(), centers.getLast(), SpanType.TUNNEL))
                : List.<RoadSpan>of();
        return new RoadData(3, roadType, materials, slabs, stations, spans, centers.stream().map(BlockPos::getY).toList(), 1, 2);
    }

    @Test void lavaBesideWestRoadShoulderLeavesTheDryCenterOpenAndReportsTheMissingEdge() {
        // 堡垒村西路第 231、465 站的相对列位，统一平移到脚面 Y=64。
        for (boolean portal : List.of(false, true)) {
            var shoulder = portal ? OPEN.south(2) : OPEN.north().east();
            var lava = portal ? shoulder.south().above() : shoulder.east().above(2);
            var site = new Site(false);
            site.initial.put(lava, Blocks.LAVA.defaultBlockState());
            site.initial.put(shoulder, Blocks.STONE.defaultBlockState());
            site.initial.put(OPEN, Blocks.STONE.defaultBlockState());
            site.initial.put(OPEN.above(), Blocks.STONE.defaultBlockState());
            var refusals = new HashMap<Integer, String>();
            assertFalse(paveBesideLava(site, shoulder, portal, refusals));
            assertEquals(Map.of(0, RoadFluidClearance.REFUSAL), refusals);
            assertEquals(Blocks.STONE_BRICKS.defaultBlockState(), site.writes.get(OPEN.below()));
            assertTrue(site.state(OPEN).isAir() && site.state(OPEN.above()).isAir());
            assertFalse(site.writes.keySet().stream().anyMatch(p -> sameColumn(p, shoulder) || sameColumn(p, lava)));
        }
    }

    @Test void lavaThreateningTheCenterStillStopsTheEntireStationBeforeAnyWrite() {
        var site = new Site(false);
        site.initial.put(OPEN.north(), Blocks.LAVA.defaultBlockState());
        var refusals = new HashMap<Integer, String>();
        assertFalse(paveBesideLava(site, OPEN.north().east(), false, refusals));
        assertEquals(Map.of(0, RoadFluidClearance.REFUSAL), refusals);
        assertTrue(site.writes.isEmpty());
    }

    @Test void lavaOnWestShoulderNeedsAnIntactSeparatorBeforePavingTheDrySide() {
        // 第 279 站：岩浆在外缘列内，紧贴中线的黑石是隔挡。两列均不能清理或填挖。
        var separator = OPEN.north();
        var lava = separator.north().above();
        var segment = new RoadSegmentPlacement(OPEN, List.of(OPEN, lava.below(), separator, OPEN.south()));
        for (boolean sealed : List.of(true, false)) {
            var site = new Site(false);
            site.initial.put(lava, Blocks.LAVA.defaultBlockState());
            if (sealed) site.initial.put(separator.above(), Blocks.BLACKSTONE.defaultBlockState());
            var refusals = new HashMap<Integer, String>();
            var heights = new int[]{64, 64, 64, 64};
            var grade = new SegmentPaver.SegmentGrade(heights, new int[]{64, 66, 66, 64}, false, false, false);
            assertFalse(SegmentPaver.paveSegment(site.world(), new SegmentPaver.PaveRequest(null, segment, 0,
                    List.of(OPEN), new int[]{64}, grade, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                    List.of(), RandomSource.create(8), new ModConfig(), refusals, false, false, null), ignored -> false));
            assertEquals(Map.of(0, RoadFluidClearance.REFUSAL), refusals);
            assertEquals(sealed, site.writes.containsKey(OPEN.below()));
            assertEquals(sealed, site.writes.containsKey(OPEN.south().below()));
            assertFalse(site.writes.keySet().stream().anyMatch(p -> sameColumn(p, separator) || sameColumn(p, lava)));
        }
    }

    private static boolean paveBesideLava(Site site, BlockPos shoulder, boolean portal, Map<Integer, String> refusals) {
        var segment = new RoadSegmentPlacement(OPEN, List.of(shoulder, OPEN, OPEN.west()));
        var heights = new int[]{64, 64, 64};
        var grade = new SegmentPaver.SegmentGrade(heights, heights.clone(), portal, false, false);
        return SegmentPaver.paveSegment(site.world(), new SegmentPaver.PaveRequest(null, segment, 0,
                List.of(OPEN), new int[]{64}, grade, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(), RandomSource.create(8), new ModConfig(), refusals, portal, portal, null), ignored -> false);
    }

    @Test void wallVetoStopsSurfaceOnlyWritesButNeighborStillPaves() {
        Site site = new Site(true);
        site.initial.put(OPEN.below(), Blocks.STONE.defaultBlockState());
        var refusals = new HashMap<Integer, String>();
        assertFalse(pave(site, List.of(WALL, OPEN), true, refusals));
        assertEquals(Map.of(0, "protected-column:great-wall"), refusals);
        assertEquals(Blocks.STONE_BRICKS.defaultBlockState(), site.writes.get(OPEN.below()),
                "安全邻列仍须按定稿高度完成铺装");
        assertFalse(site.writes.keySet().stream().anyMatch(p -> sameColumn(p, WALL)),
                "墙列不能写路面、支撑、半砖或净空");
        assertTrue(site.queries.containsAll(List.of(WALL, OPEN)));
        assertTrue(site.state(WALL.below()).is(Blocks.CHEST));
    }

    @Test void protectedRoadbedKeepsContainerAndReportsGapWithoutRaisingTheSurface() {
        Site site = new Site(true);
        var refusals = new HashMap<Integer, String>();
        assertFalse(pave(site, List.of(WALL), false, refusals));
        assertEquals(Map.of(0, "protected-column:roadbed"), refusals);
        assertTrue(site.writes.isEmpty());
        assertTrue(site.state(WALL.below()).is(Blocks.CHEST));
    }

    @Test void ordinaryPreflightReportsProtectedFoundationWithoutChangingFinalHeight() {
        var site = new Site(true);
        var center = new BlockPos(4, 64, 0);
        var segment = new RoadSegmentPlacement(center, List.of(center));
        var centers = java.util.stream.IntStream.rangeClosed(2, 6).mapToObj(x -> new BlockPos(x, 64, 0)).toList();
        var segments = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
        var road = new RoadData(1, 0, List.of(), List.of(), segments, List.of(),
                java.util.Collections.nCopies(5, 64), 1, 2);
        var refusals = new HashMap<Integer, String>();
        var profile = new int[]{64, 64, 64, 64, 64};
        var grade = SegmentPaver.planGrade(site.world(), segment, 2, centers, profile, false);
        assertFalse(SegmentPaver.paveSegment(site.world(), new SegmentPaver.PaveRequest(road, segment, 2,
                centers, profile, grade, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(), RandomSource.create(8), new ModConfig(), refusals, false, false, null), ignored -> false), refusals::toString);
        assertEquals(Map.of(2, "protected-column:roadbed"), refusals);
        assertFalse(site.writes.containsKey(center));
        assertFalse(site.writes.containsKey(center.below()));
        assertTrue(site.state(center.below()).is(Blocks.CHEST));
    }

    @Test void legacyRoadWithoutTargetHeightsKeepsItsSuppliedSurface() {
        var site = new Site(false);
        var centers = java.util.stream.IntStream.rangeClosed(2, 6).mapToObj(x -> new BlockPos(x, 64, 0)).toList();
        var segments = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
        var road = new RoadData(1, 0, List.of(), List.of(), segments, List.of(), List.of(), 1, 2);
        var grade = new SegmentPaver.SegmentGrade(new int[]{64}, new int[]{64}, false, false, false);
        var refusals = new HashMap<Integer, String>();
        assertTrue(SegmentPaver.paveSegment(site.world(), new SegmentPaver.PaveRequest(road, segments.get(2), 2,
                centers, null, grade, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()), RandomSource.create(8), new ModConfig(), refusals, false, false, null), ignored -> false), refusals::toString);
        assertEquals(Blocks.STONE_BRICKS.defaultBlockState(), site.writes.get(centers.get(2).below()));
    }

    @Test void wallVetoAlsoStopsOrdinaryRoadbedAndSlabWrites() {
        Site site = new Site(false);
        assertFalse(pave(site, List.of(WALL, OPEN), true));
        assertEquals(Blocks.STONE_BRICKS.defaultBlockState(), site.writes.get(OPEN.below()),
                "普通分支必须确实铺出路基");
        assertFalse(site.writes.keySet().stream().anyMatch(p -> sameColumn(p, WALL)));
    }

    @Test void protectedSurfaceKeepsItsBlockAndBuildsSafeColumnsBeforeReportingTheGap() {
        for (var columns : List.of(List.of(WALL, OPEN), List.of(OPEN, WALL))) {
            var site = new Site(false);
            site.initial.put(WALL, Blocks.BEDROCK.defaultBlockState());
            var refusals = new HashMap<Integer, String>();
            assertFalse(pave(site, columns, false, refusals));
            assertEquals(Map.of(0, "protected-column:surface"), refusals);
            assertTrue(site.state(WALL).is(Blocks.BEDROCK));
            assertFalse(site.writes.keySet().stream().anyMatch(p -> sameColumn(p, WALL)));
            assertTrue(site.state(OPEN.below()).is(Blocks.STONE_BRICKS),
                    "受保护列前后出现时，其余路面仍须真正落块");
        }
    }

    @Test void skippedProtectionIsIncompleteEvenWithoutARefusalCollector() {
        var site = new Site(false);
        assertFalse(pave(site, List.of(WALL, OPEN), true, null));
        assertTrue(site.state(OPEN.below()).is(Blocks.STONE_BRICKS));
    }

    @Test void rejectedProtectedRoadbedKeepsSafeNeighborPavingInEitherOrder() {
        for (var columns : List.of(List.of(WALL, OPEN), List.of(OPEN, WALL))) {
            var site = new Site(true);
            site.initial.put(OPEN.below(), Blocks.STONE.defaultBlockState());
            var refusals = new HashMap<Integer, String>();
            assertFalse(pave(site, columns, false, refusals));
            assertEquals(Map.of(0, "protected-column:roadbed"), refusals);
            assertTrue(site.state(OPEN.below()).is(Blocks.STONE_BRICKS));
            assertTrue(site.state(OPEN).isAir());
            assertTrue(site.state(WALL.below()).is(Blocks.CHEST));
            assertFalse(site.writes.keySet().stream().anyMatch(p -> sameColumn(p, WALL)));
        }
    }

    @Test void existingProtectedPavementMustMatchThePlannedMaterialAndHalfBlockShape() {
        var full = Blocks.STONE_BRICKS.defaultBlockState();
        var slab = Blocks.STONE_BRICK_SLAB.defaultBlockState();
        var materials = List.of(full);
        var slabs = List.of(slab);
        assertTrue(SegmentPaver.protectedRoadbedFits(full, materials, slabs, false));
        assertFalse(SegmentPaver.protectedRoadbedFits(Blocks.CHEST.defaultBlockState(), materials, slabs, false));
        assertFalse(SegmentPaver.protectedRoadbedFits(Blocks.CHEST.defaultBlockState(),
                List.of(Blocks.CHEST.defaultBlockState()), slabs, false));
        assertFalse(SegmentPaver.protectedRoadbedFits(full, materials, slabs, true));
        assertTrue(SegmentPaver.protectedRoadbedFits(slab, materials, slabs, true));
        assertFalse(SegmentPaver.protectedRoadbedFits(slab.setValue(
                net.minecraft.world.level.block.SlabBlock.TYPE,
                net.minecraft.world.level.block.state.properties.SlabType.TOP), materials, slabs, true));
        assertFalse(SegmentPaver.protectedRoadbedFits(slab.setValue(
                net.minecraft.world.level.block.state.properties.BlockStateProperties.WATERLOGGED, true), materials, slabs, true));
    }

    @Test void villagePathAndCoarseDirtCanJoinAtGradeWithoutReplacingTheProtectedBase() {
        var materials = List.of(Blocks.STONE_BRICKS.defaultBlockState());
        var slabs = List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState());
        for (var block : List.of(Blocks.DIRT_PATH, Blocks.COARSE_DIRT)) {
            assertTrue(SegmentPaver.protectedRoadbedFits(block.defaultBlockState(), materials, slabs, false));
            assertFalse(SegmentPaver.protectedRoadbedFits(block.defaultBlockState(), materials, slabs, true));
        }
        assertFalse(SegmentPaver.protectedRoadbedFits(Blocks.OAK_PLANKS.defaultBlockState(), materials, slabs, false));
        assertFalse(SegmentPaver.protectedRoadbedFits(Blocks.DIRT.defaultBlockState(), materials, slabs, false));
    }

    @Test void matchingExistingFullPavementKeepsItsHeightAndReceivesThePlannedHalfStep() {
        var site = new Site(false);
        site.initial.put(OPEN.below(), Blocks.BEDROCK.defaultBlockState());
        var refusals = new HashMap<Integer, String>();
        assertTrue(SegmentPaver.paveSegment(site.world(), new SegmentPaver.PaveRequest(null, new RoadSegmentPlacement(OPEN, List.of(OPEN)), 0,
                List.of(OPEN), new int[]{64}, new SegmentPaver.SegmentGrade(new int[]{64}, new int[]{64}, false, true, true), 0, List.of(Blocks.BEDROCK.defaultBlockState()),
                List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()), RandomSource.create(8), new ModConfig(), refusals, false, false, null), ignored -> false));
        assertTrue(refusals.isEmpty());
        assertFalse(site.writes.containsKey(OPEN.below()));
        assertTrue(site.state(OPEN.below()).is(Blocks.BEDROCK));
        assertEquals(Blocks.STONE_BRICK_SLAB.defaultBlockState(), site.state(OPEN));
    }

    @Test void legacyProfileAlsoRefusesAnUnexpectedProtectedRoadbed() {
        var site = new Site(true);
        var centers = java.util.stream.IntStream.range(0, 5).mapToObj(x -> new BlockPos(x, 64, 0)).toList();
        var segments = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
        var road = new RoadData(1, 0, List.of(), List.of(), segments, List.of(), List.of(), 1, 2);
        var refusals = new HashMap<Integer, String>();
        assertFalse(SegmentPaver.paveSegment(site.world(), new SegmentPaver.PaveRequest(road, segments.get(2), 2,
                centers, null, new SegmentPaver.SegmentGrade(new int[]{64}, new int[]{64}, false, true, false), 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(), RandomSource.create(8), new ModConfig(), refusals, false, false, null), ignored -> false));
        assertEquals(Map.of(2, "protected-column:roadbed"), refusals);
        assertTrue(site.writes.isEmpty());
    }

    @Test void preservedDryApproachBuildsItsRoadbedAndHalfStep() {
        var site = new Site(false);
        var world = site.world();
        var heights = new int[]{66, 66, 66, 67, 67, 68, 68, 68, 68};
        var segments = new ArrayList<RoadSegmentPlacement>();
        for (int i = 0; i < heights.length; i++) {
            var center = new BlockPos(i, heights[i], 0);
            segments.add(new RoadSegmentPlacement(center, List.of(center)));
        }
        var centers = segments.stream().map(RoadSegmentPlacement::middlePos).toList();
        var road = new RoadData(3, 0, List.of(), List.of(), segments,
                List.of(new RoadSpan(centers.get(6), centers.getLast(), SpanType.ROAD_CROSSING)),
                java.util.Arrays.stream(heights).boxed().toList(), RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
        var cfg = new ModConfig();
        cfg.bridge().setRampSegments(8);
        int i = 4;
        var grade = SegmentPaver.planGrade(world, segments.get(i), i, centers, heights, false,
                ConstructionSpanMasks.of(road, 8).preserveGradeAt(i));
        assertTrue(SegmentPaver.paveSegment(world, new SegmentPaver.PaveRequest(road, segments.get(i), i,
                centers, heights, grade, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()), RandomSource.create(8), cfg, new HashMap<>(), false, false, null), ignored -> false));
        // 桥头在回填时没有原生密度填土，路基必须由铺设直接补上。
        var surface = centers.get(i);
        assertTrue(site.state(surface.below(2)).is(Blocks.DIRT));
        assertTrue(site.state(surface.below()).is(Blocks.STONE_BRICKS));
        assertTrue(site.state(surface).is(Blocks.STONE_BRICK_SLAB));

        // 同一条线进入短跨本体后仍铺路面，但应保留路面下的空槽。
        int crossing = 6;
        var crossingGrade = SegmentPaver.planGrade(world, segments.get(crossing), crossing, centers, heights, false,
                ConstructionSpanMasks.of(road, 8).preserveGradeAt(crossing));
        assertTrue(SegmentPaver.paveSegment(world, new SegmentPaver.PaveRequest(road, segments.get(crossing), crossing,
                centers, heights, crossingGrade, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()), RandomSource.create(8), cfg, new HashMap<>(), false, false, null), ignored -> false));
        var deck = centers.get(crossing);
        assertTrue(site.state(deck.below()).is(Blocks.STONE_BRICKS));
        assertTrue(site.state(deck.below(2)).isAir());
    }

    @Test void bridgeClearanceKeepsSupportWhenANecessaryCellIsProtected() {
        var blocked = new Site(true);
        var surface = OPEN.below(2);
        assertEquals(0, AboveColumnClearer.clearForcedHeadroom(blocked.world(), surface, null, 4));
        assertTrue(blocked.writes.isEmpty(), "发现保护容器后不可先挖掉它所在列的支撑");
        assertTrue(blocked.state(surface).is(Blocks.STONE));
        assertTrue(blocked.state(surface.above()).is(Blocks.CHEST));
        var open = new Site(false);
        assertEquals(2, AboveColumnClearer.clearForcedHeadroom(open.world(), surface, null, 4));
        assertTrue(open.state(surface).isAir());
        assertTrue(open.state(surface.above()).isAir());
    }

    @Test void actualRoadGradePavesBothDirectionsWithFullBlocksAndBottomSlabs() {
        // 低平台→高平台→低平台：每个边界各需一个低侧底半砖，施工按反序执行。
        var heights = new int[]{64, 64, 65, 65, 65, 64, 64};
        var centers = new ArrayList<BlockPos>();
        for (int i = 0; i < heights.length; i++) centers.add(new BlockPos(i, heights[i], 0));
        var site = new Site(false);
        var world = site.world();
        for (int i : new int[]{6, 5, 4, 3, 2, 1, 0}) {
            var pos = centers.get(i);
            var seg = new RoadSegmentPlacement(pos, List.of(pos));
            var grade = SegmentPaver.planGrade(world, seg, i, centers, heights, false);
            assertTrue(SegmentPaver.paveSegment(world, new SegmentPaver.PaveRequest(null, seg, i,
                centers, heights, grade, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()), RandomSource.create(8), new ModConfig(), new HashMap<>(), false, false, null), ignored -> false));
        }
        var tops = centers.stream().map(pos -> {
            var placed = site.writes.get(pos);
            assertEquals(Blocks.STONE_BRICKS.defaultBlockState(), site.writes.get(pos.below()),
                    "测试须实际铺出这一站的整砖");
            if (placed != null && placed.is(Blocks.STONE_BRICK_SLAB)) {
                assertEquals(net.minecraft.world.level.block.state.properties.SlabType.BOTTOM,
                        placed.getValue(net.minecraft.world.level.block.SlabBlock.TYPE));
                return pos.getY() * 2 + 1;
            }
            assertTrue(placed == null || placed.isAir());
            return pos.getY() * 2;
        }).toList();
        assertEquals(List.of(128, 129, 130, 130, 130, 129, 128), tops);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 3, 5, 7, 9, 11, 13, 15})
    void curvedRoadKeepsBothShouldersAndWalkableHalfStepsInEitherPavingOrder(int width) {
        // 两个弯之间斜穿区块。上坡和下坡分别经过直段与斜段，最高处需填两格。
        var centers = new ArrayList<BlockPos>();
        for (int i = 0; i <= 48; i++) {
            int distance = Math.min(i, 48 - i);
            int y = distance >= 20 ? 66 : distance >= 8 ? 65 : 64;
            centers.add(new BlockPos(Math.min(i - 16, 16), y, Math.max(0, i - 16)));
        }
        var road = new RoadData(width, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()), PathPostProcessor.rasterizeStations(centers, width),
                List.of(), centers.stream().map(BlockPos::getY).toList(), 1, 2);
        var forward = paveCurve(road, centers, false);
        var reverse = paveCurve(road, centers, true);
        assertEquals(forward.writes, reverse.writes, "弯道共列和接坡半砖应与施工顺序无关");
        assertCurveSurface(forward, centers, width);
    }

    private static Site paveCurve(RoadData road, List<BlockPos> centers, boolean reverse) {
        var site = new Site(false);
        var world = site.world();
        var profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        var random = RandomSource.create(309);
        var config = new ModConfig();
        var refusals = new HashMap<Integer, String>();
        for (int step = 0; step < centers.size(); step++) {
            int station = reverse ? centers.size() - 1 - step : step;
            var segment = road.roadSegmentList().get(station);
            var grade = SegmentPaver.planGrade(world, segment, station, centers, profile, false);
            var request = new SegmentPaver.PaveRequest(road, segment, station, centers, profile, grade,
                    road.roadType(), road.materials(), road.slabMaterials(), random, config, refusals, false, false, null);
            assertTrue(SegmentPaver.paveSegment(world, request), () -> "拒建站 " + station + " 原因 " + refusals);
        }
        assertTrue(refusals.isEmpty(), refusals::toString);
        return site;
    }

    private static void assertCurveSurface(Site site, List<BlockPos> centers, int width) {
        var tops = new HashMap<BlockPos, Integer>();
        for (var entry : site.writes.entrySet()) {
            if (!entry.getValue().is(Blocks.STONE_BRICKS)) continue;
            var base = entry.getKey();
            assertTrue(site.state(base.below()).blocksMotion(), () -> "路基悬空 " + base);
            var surface = base.above();
            boolean slab = site.state(surface).is(Blocks.STONE_BRICK_SLAB);
            if (slab) assertEquals(SlabType.BOTTOM, site.state(surface).getValue(SlabBlock.TYPE));
            var feet = slab ? surface.above() : surface;
            assertTrue(site.state(feet).isAir() && site.state(feet.above()).isAir(), () -> "净空受阻 " + feet);
            assertNull(tops.put(base.atY(0), 2 * surface.getY() + (slab ? 1 : 0)), () -> "重复铺面 " + base);
        }
        // 直接量三条线段到方块中心的距离，避免栅格化漏列时仍用同一份缺列清单验收。
        int expected = 0;
        for (int x = -16 - width / 2; x <= 16 + width / 2; x++) {
            for (int z = -width / 2; z <= 32 + width / 2; z++) {
                double distance = Math.min(Line2D.ptSegDistSq(-16, 0, 0, 0, x, z),
                        Math.min(Line2D.ptSegDistSq(0, 0, 16, 16, x, z), Line2D.ptSegDistSq(16, 16, 16, 32, x, z)));
                if (distance > width * width / 4.0) continue;
                var column = new BlockPos(x, 0, z);
                assertTrue(tops.containsKey(column), () -> "弯道路幅缺列 " + column);
                expected++;
            }
        }
        assertEquals(expected, tops.size(), "路幅外多铺了方块");
        int previous = centers.getFirst().getY() * 2;
        for (var center : centers) {
            int top = tops.get(center.atY(0));
            assertTrue(top == center.getY() * 2 || top == center.getY() * 2 + 1, () -> "偏离定稿 " + center);
            assertTrue(Math.abs(top - previous) <= 1, () -> "中心线出现整格台阶 " + center);
            previous = top;
        }
    }

    @Test void clippedDiagonalNeighborUsesTheColumnThatWillActuallyBePaved() {
        // 裁切后的邻站中心列已不归本路。保留列插值为 65，计划中心仍是 64。
        var centers = List.of(new BlockPos(0, 64, 0), new BlockPos(1, 64, 0), new BlockPos(2, 64, 0),
                new BlockPos(3, 65, 1), new BlockPos(4, 65, 2));
        var heights = new int[]{64, 64, 64, 65, 65};
        var segments = new ArrayList<RoadSegmentPlacement>();
        for (var center : centers) segments.add(new RoadSegmentPlacement(center, List.of(center)));
        var clippedColumn = new BlockPos(3, 64, 0);
        segments.set(2, new RoadSegmentPlacement(centers.get(2), List.of(clippedColumn)));
        var road = new RoadData(3, 0, List.of(), List.of(), segments, List.of(),
                List.of(64, 64, 64, 65, 65), 1, 2);
        var site = new Site(false);
        var world = site.world();
        // 低侧可以先建，不能依赖相邻区块已经放过方块。
        for (int i : new int[]{1, 2, 0}) {
            var seg = segments.get(i);
            var grade = SegmentPaver.planGrade(world, seg, i, centers, heights, false);
            assertTrue(SegmentPaver.paveSegment(world, new SegmentPaver.PaveRequest(road, seg, i,
                centers, heights, grade, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()), RandomSource.create(8), new ModConfig(), new HashMap<>(), false, false, null), ignored -> false));
        }
        assertEquals(Blocks.STONE_BRICKS.defaultBlockState(), site.writes.get(centers.get(0).below()));
        assertEquals(Blocks.STONE_BRICKS.defaultBlockState(), site.writes.get(clippedColumn));
        assertEquals(Blocks.STONE_BRICK_SLAB.defaultBlockState()
                .setValue(net.minecraft.world.level.block.SlabBlock.TYPE,
                        net.minecraft.world.level.block.state.properties.SlabType.BOTTOM),
                site.writes.get(centers.get(1)));
    }

    @Test void publicEntryUsesRealWallQueryRatherThanAnUnprotectedAdapter() throws Exception {
        // 行为用例替换了外部查询，还需证明公开入口真的把长城API接进同一生产循环。
        var compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler);
        try (var manager = compiler.getStandardFileManager(null, null, java.nio.charset.StandardCharsets.UTF_8)) {
            var files = manager.getJavaFileObjects(java.nio.file.Path.of(
                    "src/main/java/net/shiroha233/roadweaver/pathlogic/construction/SegmentPaver.java"));
            var task = (com.sun.source.util.JavacTask) compiler.getTask(null, manager, null,
                    List.of("-proc:none"), null, files);
            var methods = new ArrayList<com.sun.source.tree.MethodTree>();
            for (var unit : task.parse()) new com.sun.source.util.TreeScanner<Void, Void>() {
                @Override public Void visitMethod(com.sun.source.tree.MethodTree method, Void ignored) {
                    methods.add(method);
                    return super.visitMethod(method, ignored);
                }
            }.scan(unit, null);
            // 统一请求入口须把实际长城API接到同一个落块循环。
            var entry = methods.stream().filter(m -> m.getName().contentEquals("paveSegment")
                    && m.getParameters().size() == 2).findFirst().orElseThrow();
            var returned = (com.sun.source.tree.ReturnTree) entry.getBody().getStatements().getFirst();
            var call = (com.sun.source.tree.MethodInvocationTree) returned.getExpression();
            assertEquals("paveSegment", call.getMethodSelect().toString());
            assertEquals("SegmentPaver::isWallOwned", call.getArguments().getLast().toString());
            var adapter = methods.stream().filter(m -> m.getName().contentEquals("isWallOwned")).findFirst().orElseThrow();
            var query = (com.sun.source.tree.MethodInvocationTree)
                    ((com.sun.source.tree.ReturnTree) adapter.getBody().getStatements().getFirst()).getExpression();
            assertEquals("net.shiroha233.roadweaver.compat.GreatWallRoadGuard.blocksFor", query.getMethodSelect().toString());
            assertEquals(List.of("net.shiroha233.roadweaver.compat.GreatWallRoadGuard.Ch.SURFACE",
                    "pos.getX()", "pos.getY()", "pos.getZ()"), query.getArguments().stream().map(Object::toString).toList());
        }
    }

    private static boolean pave(Site site, List<BlockPos> columns, boolean protect) {
        return pave(site, columns, protect, new HashMap<>());
    }

    private static boolean pave(Site site, List<BlockPos> columns, boolean protect, Map<Integer, String> refusals) {
        int[] heights = columns.stream().mapToInt(BlockPos::getY).toArray();
        // 采用桥头已确定纵断面，跳过地形预算，仍走正式的单列保护和全部铺材分支。
        return SegmentPaver.paveSegment(site.world(), new SegmentPaver.PaveRequest(null, new RoadSegmentPlacement(OPEN, columns), 0,
                List.of(OPEN), new int[]{64}, new SegmentPaver.SegmentGrade(heights, heights.clone(), false, true, !site.containers), 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()), RandomSource.create(8), new ModConfig(), refusals, false, false, null), pos -> {
                    site.queries.add(pos);
                    return protect && sameColumn(pos, WALL);
                });
    }

    private static boolean sameColumn(BlockPos a, BlockPos b) {
        return a.getX() == b.getX() && a.getZ() == b.getZ();
    }

    private static final class Site {
        final boolean containers;
        final Map<BlockPos, BlockState> initial = new HashMap<>();
        final Map<BlockPos, BlockState> writes = new HashMap<>();
        final List<BlockPos> queries = new ArrayList<>();
        Site(boolean containers) { this.containers = containers; }
        BlockState state(BlockPos pos) {
            if (writes.containsKey(pos)) return writes.get(pos);
            if (initial.containsKey(pos)) return initial.get(pos);
            if (pos.getY() == 63) return (containers ? Blocks.CHEST : Blocks.STONE).defaultBlockState();
            return (pos.getY() < 63 ? Blocks.STONE : Blocks.AIR).defaultBlockState();
        }
        WorldGenLevel world() {
            return (WorldGenLevel) Proxy.newProxyInstance(WorldGenLevel.class.getClassLoader(),
                    new Class<?>[]{WorldGenLevel.class}, (proxy, method, args) -> switch (method.getName()) {
                        case "getLevel" -> null;
                        case "getBiome" -> BIOME;
                        case "getMinBuildHeight" -> -64;
                        case "getMaxBuildHeight" -> 320;
                        case "getSeaLevel" -> 63;
                        case "getHeight" -> 64;
                        case "getBlockState" -> state((BlockPos) args[0]);
                        case "isEmptyBlock" -> state((BlockPos) args[0]).isAir();
                        // 夹具内的方块都已加载，流体状态与同一份方块状态一致。
                        case "hasChunk" -> true;
                        case "getFluidState" -> state((BlockPos) args[0]).getFluidState();
                        case "setBlock" -> {
                            writes.put(((BlockPos) args[0]).immutable(), (BlockState) args[1]);
                            yield true;
                        }
                        default -> throw new AssertionError("未声明的世界访问：" + method.getName());
                    });
        }
    }
}
