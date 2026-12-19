/* 文件职责：通过程序桥实际施工入口核对桥面、护栏、桥墩及水下廊道的落块。 */
package net.shiroha233.roadweaver.pathlogic.bridge;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CrossCollisionBlock;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.phys.Vec3;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.util.Line;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class BridgeProceduralPlacementTest {
    @BeforeAll
    static void initializeRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @ParameterizedTest
    @CsvSource({"0,0,8,false,true", "3,1,15,true,false", "7,1,8,false,false"})
    void dryBridgeKeepsStationPhaseAndChunkOwnership(int stationIndex, int segmentIndex, int centerZ,
            boolean bodySupport, boolean pier) {
        var config = ConfigService.get().snapshot();
        config.bridge().setSideClear(0);
        config.bridge().setPierMaxHeight(2);
        config.bridge().setPierWidth(1);
        config.bridge().setPierInterval(3);
        var middle = new BlockPos(4, 64, centerZ);
        var columns = IntStream.rangeClosed(-3, 3).mapToObj(dz -> middle.offset(0, 0, dz)).toList();
        var station = new RoadSegmentPlacement(middle, columns);
        var road = new RoadData(7, 0, List.of(), List.of(), List.of(station), List.of(), List.of(64), 1, 2);
        var chunk = new ChunkPos(middle);
        var context = BridgeSegmentPlanner.newContext(chunk, List.of(station), null, 1, i -> 0);
        var site = new BridgePlacementWorld(null);

        assertTrue(BridgeSegmentPlanner.processSegment(site.world(), new BridgeSegmentPlanner.SegmentRequest(
                road, station, middle, middle.west(), middle.east(), 64, segmentIndex, config,
                List.of(), stationIndex, context, null)));

        assertTrue(site.writes.keySet().stream().allMatch(pos -> new ChunkPos(pos).equals(chunk)),
                "横断面跨块时，甲板、护栏和支撑都只写本站所属区块");
        assertTrue(site.state(middle.offset(0, -1, -3)).is(Blocks.CHERRY_SLAB));
        assertTrue(site.state(middle.offset(0, -1, -2)).is(Blocks.BIRCH_PLANKS));
        assertTrue(site.state(middle.below()).is(segmentIndex == 0 ? Blocks.SEA_LANTERN
                : bodySupport ? Blocks.BIRCH_PLANKS : Blocks.CHERRY_PLANKS),
                "桥面实体在脚底下一格，中心灯保留接段索引相位");
        var rail = site.state(middle.offset(0, 0, -3));
        assertTrue(rail.is(bodySupport ? Blocks.BIRCH_FENCE : Blocks.CHERRY_FENCE));
        assertTrue(rail.getValue(CrossCollisionBlock.EAST));
        assertTrue(rail.getValue(CrossCollisionBlock.WEST));
        assertFalse(rail.getValue(CrossCollisionBlock.NORTH));
        assertFalse(rail.getValue(CrossCollisionBlock.SOUTH));
        assertEquals(bodySupport, site.state(middle.offset(0, -4, -2)).is(Blocks.OAK_LOG),
                "桥身支撑跟随全局站序，不能改用接段索引");
        assertEquals(pier, site.state(middle.below(2)).is(Blocks.OAK_LOG),
                "桥墩间隔跟随接段索引，不能改用全局站序");
        assertTrue(site.state(middle.below(4)).isAir(), "桥墩必须遵守快照中的两格最大深度");
    }

    @ParameterizedTest
    @CsvSource({"0,false", "3,false", "6,true", "10,true"})
    void bridgeClearanceUsesTheCapturedOptionalCutBudget(int limit, boolean fullyCleared) {
        var surface = new BlockPos(4, 64, 8);
        var edited = ConfigService.get().snapshot();
        edited.bridge().setClearHeight(2);
        edited.roadAppearance().setForcedClearProtected(true);
        edited.roadAppearance().setBumpCutEnabled(true);
        edited.roadAppearance().setBumpCutMaxBlocks(limit);
        var captured = edited.snapshot();
        edited.bridge().setClearHeight(8);
        edited.roadAppearance().setBumpCutMaxBlocks(10);
        for (boolean side : List.of(false, true)) {
            var site = new BridgePlacementWorld(null);
            site.terrainHeight = 70;
            for (int y = 64; y < 70; y++) site.initial.put(surface.atY(y), Blocks.STONE.defaultBlockState());
            if (side) {
                net.shiroha233.roadweaver.decoration.system.AboveColumnClearer
                        .clearForcedHeadroom(site.world(), surface, null, captured);
            } else {
                assertTrue(net.shiroha233.roadweaver.decoration.system.AboveColumnClearer
                        .clearBridgeHeadroom(site.world(), List.of(surface), null, captured));
            }
            assertTrue(site.state(surface).isAir(), "必要净空始终可清");
            assertTrue(site.state(surface.above()).isAir());
            assertEquals(fullyCleared, site.state(surface.above(5)).isAir());
        }
    }

    @ParameterizedTest
    @CsvSource({"0,false", "3,true", "16,false"})
    void actualProceduralLightsUseTheRequestSnapshot(int interval, boolean expectedLight) {
        var config = ConfigService.get().snapshot();
        config.bridge().setSideClear(0);
        config.bridge().setPierMaxHeight(0);
        config.bridge().setLightIntervalBlocks(interval);
        var captured = config.snapshot();
        config.bridge().setLightIntervalBlocks(1);
        var middle = new BlockPos(4, 64, 8);
        var columns = IntStream.rangeClosed(-3, 3).mapToObj(middle::south).toList();
        var station = new RoadSegmentPlacement(middle, columns);
        var road = new RoadData(7, 0, List.of(), List.of(), List.of(station), List.of(), List.of(64), 1, 2);
        var context = BridgeSegmentPlanner.newContext(new ChunkPos(middle), List.of(station), null, 1, i -> 0);
        var site = new BridgePlacementWorld(null);
        assertTrue(BridgeSegmentPlanner.processSegment(site.world(), new BridgeSegmentPlanner.SegmentRequest(
                road, station, middle, middle.west(), middle.east(), 64, 3, captured,
                List.of(), 3, context, null)));
        assertEquals(expectedLight, site.state(middle.below()).is(Blocks.SEA_LANTERN));
    }

    @ParameterizedTest
    @CsvSource({"9,true", "10,true", "11,false"})
    void bridgeOptionalGradingHonorsTheOpenCutBoundary(int depth, boolean fullyCleared) {
        var config = ConfigService.get().snapshot();
        config.bridge().setClearHeight(2);
        config.roadAppearance().setBumpCutMaxBlocks(24);
        var surface = new BlockPos(4, 64, 8);
        var site = new BridgePlacementWorld(null);
        site.terrainHeight = 64 + depth;
        for (int y = 64; y < 64 + depth; y++) site.initial.put(surface.atY(y), Blocks.STONE.defaultBlockState());
        assertTrue(net.shiroha233.roadweaver.decoration.system.AboveColumnClearer
                .clearBridgeHeadroom(site.world(), List.of(surface), null, config));
        assertTrue(site.state(surface).isAir());
        assertEquals(fullyCleared, site.state(surface.above(depth - 1)).isAir());
    }

    @Test
    void curvedStationMapsDeckAndJoinColumnsOnce() {
        var centers = List.of(new BlockPos(-2282, 65, 735), new BlockPos(-2277, 65, 780),
                new BlockPos(-2277, 65, 781), new BlockPos(-1652, 65, 1091));
        var stations = centers.stream().map(pos -> new RoadSegmentPlacement(pos, List.of(pos.atY(0)))).toList();
        var geometry = new BridgeSegment(new boolean[]{true, true, true, true}, stations,
                new int[]{65, 65, 65, 65});
        var road = new RoadData(1, 0, List.of(), List.of(), stations, List.of(), List.of(65, 65, 65, 65), 1, 2);
        var config = ConfigService.get().snapshot();
        config.bridge().setSideClear(0);
        config.bridge().setPierMaxHeight(0);
        for (int index = 1; index <= 2; index++) {
            var station = stations.get(index);
            var line = geometry.getLine(index);
            assertTrue(line.isCurved());
            var mapped = line.mapRoadPositions(station.positions());
            assertNotEquals(station.positions(), mapped, "夹具必须触发曲线偏移及接缝补列");
            var chunk = new ChunkPos(line.mapRoadPosition(station.middlePos()));
            int current = index;
            var context = BridgeSegmentPlanner.newContext(chunk, stations, geometry, 1, i -> current);
            var site = new BridgePlacementWorld(null);
            assertTrue(BridgeSegmentPlanner.processSegment(site.world(), new BridgeSegmentPlanner.SegmentRequest(
                    road, station, centers.get(index), centers.get(index - 1), centers.get(index + 1), 65,
                    index, config, List.of(), index, context, line)));
            var expected = mapped.stream().map(pos -> pos.atY(64)).filter(context::writes).collect(Collectors.toSet());
            var actual = site.writes.entrySet().stream().filter(entry -> entry.getKey().getY() == 64
                    && !entry.getValue().isAir()).map(Map.Entry::getKey).collect(Collectors.toSet());
            assertFalse(expected.isEmpty());
            assertEquals(expected, actual, "实际甲板必须与一次映射的完整接缝列一致");
            var retrySite = new BridgePlacementWorld(null);
            retrySite.rejectedWrites.add(expected.iterator().next());
            var request = new BridgeSegmentPlanner.SegmentRequest(road, station, centers.get(index),
                    centers.get(index - 1), centers.get(index + 1), 65, index, config, List.of(), index, context, line);
            assertEquals(BridgeSegmentPlanner.ConstructionResult.RETRY,
                    BridgeSegmentPlanner.processSegmentResult(retrySite.world(), request));
            retrySite.rejectedWrites.clear();
            assertEquals(BridgeSegmentPlanner.ConstructionResult.PLACED,
                    BridgeSegmentPlanner.processSegmentResult(retrySite.world(), request));
            for (var deck : expected) assertFalse(retrySite.state(deck).isAir());
        }
    }

    @Test
    void failedStraightDeckWriteRetriesWhileProtectedDeckRemainsAGap() {
        var middle = new BlockPos(4, 64, 8);
        var station = new RoadSegmentPlacement(middle, List.of(middle));
        var config = ConfigService.get().snapshot();
        config.bridge().setSideClear(0);
        config.bridge().setPierMaxHeight(0);
        var road = new RoadData(1, 0, List.of(), List.of(), List.of(station), List.of(), List.of(64), 1, 2);
        var context = BridgeSegmentPlanner.newContext(new ChunkPos(middle), List.of(station), null, 1, i -> 0);
        var request = new BridgeSegmentPlanner.SegmentRequest(road, station, middle, middle.west(), middle.east(),
                64, 1, config, List.of(), 0, context, null);
        var site = new BridgePlacementWorld(null);
        site.rejectedWrites.add(middle.below());
        assertEquals(BridgeSegmentPlanner.ConstructionResult.RETRY,
                BridgeSegmentPlanner.processSegmentResult(site.world(), request));
        assertTrue(site.state(middle.below()).isAir());
        site.rejectedWrites.clear();
        assertEquals(BridgeSegmentPlanner.ConstructionResult.PLACED,
                BridgeSegmentPlanner.processSegmentResult(site.world(), request));
        var protectedSite = new BridgePlacementWorld(null);
        protectedSite.initial.put(middle.below(), Blocks.CHEST.defaultBlockState());
        assertEquals(BridgeSegmentPlanner.ConstructionResult.PROTECTED,
                BridgeSegmentPlanner.processSegmentResult(protectedSite.world(), request));
        assertTrue(protectedSite.state(middle.below()).is(Blocks.CHEST));
    }

    @Test
    void protectedPierBottomKeepsTheDeckAndStopsTheOptionalSupport() {
        var middle = new BlockPos(4, 64, 8);
        var station = new RoadSegmentPlacement(middle, List.of(middle));
        var config = ConfigService.get().snapshot();
        config.bridge().setSideClear(0);
        config.bridge().setPierMaxHeight(4);
        config.bridge().setPierWidth(1);
        var road = new RoadData(1, 0, List.of(), List.of(), List.of(station), List.of(), List.of(64), 1, 2);
        var context = BridgeSegmentPlanner.newContext(new ChunkPos(middle), List.of(station), null, 1, i -> 0);
        var request = new BridgeSegmentPlanner.SegmentRequest(road, station, middle, middle.west(), middle.east(),
                64, 0, config, List.of(), 0, context, null);
        var site = new BridgePlacementWorld(null);
        site.initial.put(middle.below(3), Blocks.CHEST.defaultBlockState());
        assertEquals(BridgeSegmentPlanner.ConstructionResult.PLACED,
                BridgeSegmentPlanner.processSegmentResult(site.world(), request));
        assertFalse(site.state(middle.below()).isAir());
        assertTrue(site.state(middle.below(2)).is(Blocks.OAK_LOG));
        assertTrue(site.state(middle.below(3)).is(Blocks.CHEST));
        assertTrue(site.state(middle.below(4)).isAir());
    }

    @Test
    void failedHalfStepLandingWriteDefersWithoutCreatingAProtectionGap() {
        var stations = IntStream.rangeClosed(0, 630).mapToObj(x -> {
            var center = new BlockPos(x, 65, 0);
            return new RoadSegmentPlacement(center, List.of(center));
        }).toList();
        int[] heights = new int[stations.size()];
        java.util.Arrays.fill(heights, 65);
        heights[630] = 64;
        boolean[] bridges = new boolean[stations.size()];
        java.util.Arrays.fill(bridges, true);
        var geometry = new BridgeSegment(bridges, stations, heights);
        var pavement = geometry.landingPavement(630);
        assertTrue(pavement.halfStep());
        var road = new RoadData(1, 0, List.of(), List.of(), stations, List.of(),
                java.util.Arrays.stream(heights).boxed().toList(), 1, 2);
        var built = new java.util.BitSet();
        built.set(630);
        var site = new BridgePlacementWorld(null);
        site.rejectedWrites.add(pavement.deck());
        var refusals = new java.util.TreeMap<Integer, String>();
        var config = ConfigService.get().snapshot();
        var chunk = new ChunkPos(pavement.deck());
        assertThrows(net.shiroha233.roadweaver.worldgen.road.RoadChunkPlan.Deferred.class,
                () -> BridgeBuilder.finishLandingPavement(site.world(), chunk, road, config, geometry, built,
                        refusals::put));
        assertTrue(refusals.isEmpty());
        site.rejectedWrites.clear();
        assertTrue(BridgeBuilder.finishLandingPavement(site.world(), chunk, road, config, geometry, built,
                refusals::put));
        assertTrue(site.state(pavement.deck()).is(Blocks.CHERRY_SLAB));
    }

    @Test
    void curvedOuterProtectionKeepsItsColumnWithoutBlockingTheMappedDeck() {
        var centers = List.of(new BlockPos(-2282, 65, 735), new BlockPos(-2277, 65, 780),
                new BlockPos(-2277, 65, 781), new BlockPos(-1652, 65, 1091));
        var stations = centers.stream().map(pos -> new RoadSegmentPlacement(pos,
                List.of(pos.north(), pos, pos.south()))).toList();
        var geometry = new BridgeSegment(new boolean[]{true, true, true, true}, stations,
                new int[]{65, 65, 65, 65});
        var road = new RoadData(3, 0, List.of(), List.of(), stations, List.of(), List.of(65, 65, 65, 65), 1, 2);
        int index = 1;
        var station = stations.get(index);
        var line = geometry.getLine(index);
        assertTrue(line.isCurved());
        var mapped = line.mapRoadPositions(station.positions());
        assertNotEquals(station.positions(), mapped);
        var chunk = new ChunkPos(line.mapRoadPosition(station.middlePos()));
        var context = BridgeSegmentPlanner.newContext(chunk, stations, geometry, 4, i -> i);
        var previous = line.mapRoadPosition(centers.get(0));
        var next = line.mapRoadPosition(centers.get(2));
        var width = BridgeCrossSection.projectionRange(new RoadSegmentPlacement(station.middlePos(), mapped), previous, next);
        var sides = new java.util.ArrayList<BlockPos>();
        context.visitSideColumns(mapped, 64, 2, pos -> {
            int projection = BridgeCrossSection.projection(pos, previous, next);
            if (projection < width[0] || projection > width[1]) sides.add(pos);
        });
        assertTrue(sides.size() >= 2, "夹具须确实覆盖弯桥外沿");
        var blocked = sides.getFirst();
        var open = sides.getLast();
        var outside = new BlockPos(chunk.getMaxBlockX() + 1, 64, chunk.getMinBlockZ());
        var site = new BridgePlacementWorld(null);
        site.initial.put(blocked, Blocks.STONE.defaultBlockState());
        site.initial.put(blocked.above(), Blocks.CHEST.defaultBlockState());
        site.initial.put(open, Blocks.STONE.defaultBlockState());
        site.initial.put(outside, Blocks.STONE.defaultBlockState());
        var config = ConfigService.get().snapshot();
        config.bridge().setSideClear(2);
        config.bridge().setClearHeight(2);
        config.bridge().setPierMaxHeight(0);
        config.roadAppearance().setBumpCutEnabled(false);
        assertEquals(BridgeSegmentPlanner.ConstructionResult.PLACED, BridgeSegmentPlanner.processSegmentResult(
                site.world(), new BridgeSegmentPlanner.SegmentRequest(road, station, centers.get(index),
                        centers.get(0), centers.get(2), 65, index, config, List.of(), index, context, line)));
        assertTrue(site.state(blocked).is(Blocks.STONE));
        assertTrue(site.state(blocked.above()).is(Blocks.CHEST));
        assertTrue(site.state(open).isAir());
        assertTrue(site.state(outside).is(Blocks.STONE));
        assertTrue(site.writes.keySet().stream().allMatch(pos -> new ChunkPos(pos).equals(chunk)));
        for (var deck : mapped) if (context.writes(deck)) assertFalse(site.state(deck.atY(64)).isAir());
    }

    @Test
    void extraClearanceToggleKeepsRequiredHeadroomAndSkipsOptionalSides() {
        var middle = new BlockPos(4, 64, 8);
        var station = new RoadSegmentPlacement(middle, List.of(middle.north(), middle, middle.south()));
        var geometry = new BridgeSegment(new boolean[]{true}, List.of(station), new int[]{64});
        var road = new RoadData(3, 0, List.of(), List.of(), List.of(station), List.of(), List.of(64), 1, 2);
        for (boolean enabled : List.of(false, true)) {
            var context = BridgeSegmentPlanner.newContext(new ChunkPos(middle), List.of(station), geometry, 1, i -> 0);
            var config = ConfigService.get().snapshot();
            config.roadAppearance().setForcedClearProtected(enabled);
            config.bridge().setSideClear(1);
            config.bridge().setClearHeight(2);
            config.bridge().setPierMaxHeight(0);
            var site = new BridgePlacementWorld(null);
            var side = middle.north(2).below();
            site.initial.put(side, Blocks.STONE.defaultBlockState());
            site.initial.put(middle, Blocks.STONE.defaultBlockState());
            assertEquals(BridgeSegmentPlanner.ConstructionResult.PLACED, BridgeSegmentPlanner.processSegmentResult(
                    site.world(), new BridgeSegmentPlanner.SegmentRequest(road, station, middle, middle.west(),
                            middle.east(), 64, 1, config, List.of(), 0, context, null)));
            assertEquals(enabled, site.state(side).isAir());
            assertTrue(site.state(middle).isAir(), "关闭额外清障仍须保持桥面通行");
        }
    }

    @Test
    void sideClearanceStartsAtTheEntityDeckHeight() {
        var middle = new BlockPos(4, 64, 8);
        var station = new RoadSegmentPlacement(middle, List.of(middle.north(), middle, middle.south()));
        var stations = List.of(station);
        var geometry = new BridgeSegment(new boolean[]{true}, stations, new int[]{64});
        var road = new RoadData(3, 0, List.of(), List.of(), stations, List.of(), List.of(64), 1, 2);
        var context = BridgeSegmentPlanner.newContext(new ChunkPos(middle), stations, geometry, 1, i -> 0);
        var config = ConfigService.get().snapshot();
        config.bridge().setSideClear(1);
        config.bridge().setClearHeight(2);
        config.bridge().setPierMaxHeight(0);
        var site = new BridgePlacementWorld(null);
        BlockPos side = middle.north(2).below();
        site.initial.put(side, Blocks.STONE.defaultBlockState());
        site.initial.put(side.above(), Blocks.STONE.defaultBlockState());
        site.initial.put(side.above(2), Blocks.STONE.defaultBlockState());

        assertTrue(BridgeSegmentPlanner.processSegment(site.world(), new BridgeSegmentPlanner.SegmentRequest(
                road, station, middle, middle.west(), middle.east(), 64, 1, config,
                List.of(), 1, context, null)));
        assertTrue(site.state(side).isAir());
        assertTrue(site.state(side.above()).isAir());
        assertTrue(site.state(side.above(2)).is(Blocks.STONE), "侧清高度必须从实体甲板层起算");
        assertFalse(site.state(middle.below()).isAir(), "侧清不能把已铺甲板再次挖掉");
    }

    @ParameterizedTest
    @CsvSource({"0,4,true", "4,0,false"})
    void underwaterLightsFollowTheConstructionSnapshot(int globalInterval, int capturedInterval, boolean lit) {
        var global = ConfigService.get().bridge();
        int saved = global.lightIntervalBlocks();
        try {
            var config = ConfigService.get().snapshot();
            config.bridge().setLightIntervalBlocks(capturedInterval);
            config.bridge().setClearHeight(6);
            global.setLightIntervalBlocks(globalInterval);

            var middle = new BlockPos(4, 64, 8);
            var station = new RoadSegmentPlacement(middle, List.of(middle));
            var road = new RoadData(3, 0, List.of(), List.of(), List.of(station), List.of(), List.of(64), 1, 2);
            var context = BridgeSegmentPlanner.newContext(new ChunkPos(middle), List.of(station), null,
                    1, i -> 0, true, (column, deckY) -> true);
            var line = new Line(new Vec3(0, 64, 8), new Vec3(24, 64, 8));
            var site = new BridgePlacementWorld(middle);
            assertTrue(BridgeSegmentPlanner.processSegment(site.world(), new BridgeSegmentPlanner.SegmentRequest(
                    road, station, middle, middle.west(), middle.east(), 64, 0, config,
                    List.of(), 0, context, line)));

            var lights = site.writes.entrySet().stream().filter(entry -> entry.getValue().is(Blocks.LANTERN))
                    .map(Map.Entry::getKey).collect(Collectors.toSet());
            BlockPos lamp = middle.atY(70);
            assertEquals(lit ? Set.of(lamp) : Set.of(), lights,
                    "菜单中的灯距变化只能影响后续施工快照");
            assertTrue(site.writes.containsKey(middle.below()), "关闭灯光仍需实际施工甲板");
            assertTrue(site.writes.get(lamp.above()).is(Blocks.LIGHT_BLUE_STAINED_GLASS)
                    || site.writes.get(lamp.above()).is(Blocks.CYAN_STAINED_GLASS)
                    || site.writes.get(lamp.above()).is(Blocks.BLUE_STAINED_GLASS));
            if (lit) assertTrue(site.writes.get(lamp).getValue(LanternBlock.HANGING));
            var retrySite = new BridgePlacementWorld(middle);
            retrySite.rejectedWrites.add(lamp.above());
            var request = new BridgeSegmentPlanner.SegmentRequest(road, station, middle, middle.west(), middle.east(),
                    64, 0, config, List.of(), 0, context, line);
            assertThrows(net.shiroha233.roadweaver.worldgen.road.RoadChunkPlan.Deferred.class,
                    () -> BridgeSegmentPlanner.processSegmentResult(retrySite.world(), request));
            retrySite.rejectedWrites.clear();
            assertEquals(BridgeSegmentPlanner.ConstructionResult.PLACED,
                    BridgeSegmentPlanner.processSegmentResult(retrySite.world(), request));
        } finally {
            global.setLightIntervalBlocks(saved);
        }
    }

}
