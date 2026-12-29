package net.shiroha233.roadweaver.pathlogic.bridge;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.structures.registry.BridgeTemplateStructureRegistry.BridgeTemplate;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegmentPlannerNew.PlacementResult;
import net.shiroha233.roadweaver.util.Line;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import java.util.List;

class BridgeTemplatePlacementTest {
    @Test
    void templatePierSpacingUsesTheSameMinimumAsTheConfiguration() {
        var line = new Line(new Vec3(0, 64, 8), new Vec3(24, 64, 8));
        var clamped = new ArrayList<BlockPos>();
        var explicit = new ArrayList<BlockPos>();
        BridgeSegmentPlannerNew.visitTemplatePierColumns(line, new ChunkPos(0, 0), 2,
                (x, z) -> clamped.add(new BlockPos(x, 0, z)));
        BridgeSegmentPlannerNew.visitTemplatePierColumns(line, new ChunkPos(0, 0), 3,
                (x, z) -> explicit.add(new BlockPos(x, 0, z)));
        assertEquals(explicit, clamped);
        assertFalse(explicit.isEmpty());
    }

    private static final int DECK = 64;
    private static final Line LINE = new Line(new Vec3(15, DECK, 8), new Vec3(39, DECK, 8));
    private static final BlockPos MOUTH = new BlockPos(15, DECK, 8);
    private static final BlockPos FLOOR = MOUTH.below();
    private static final BlockPos PREVIOUS = new BlockPos(14, DECK, 8);
    private static final ChunkPos CHUNK = new ChunkPos(0, 0);
    private static final RoadSegmentPlacement SEGMENT = new RoadSegmentPlacement(MOUTH, List.of(MOUTH));
    private static final RoadData ROAD = new RoadData(3, 0, List.of(), List.of(), List.of(SEGMENT),
            List.of(), List.of(DECK), 1L, 2L);

    @Test
    void bentShoreCrossingRejectsTheChordTemplateEvenAtItsStraightEnds() {
        // 首桥两端弦长约 61 格，实际站线在前段已经到达西岸一侧，弦线不能穿过桥身路幅。
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int i = 0; i <= 60; i++) {
            var p = new BlockPos(-52 - Math.min(13, i), DECK, -1 - i);
            stations.add(new RoadSegmentPlacement(p, List.of(p)));
        }
        var span = span(stations);
        var site = new Site(null);
        for (int i = 0; i < stations.size(); i++) {
            var station = stations.get(i);
            var middle = station.middlePos();
            var previous = stations.get(Math.max(0, i - 2)).middlePos();
            assertEquals(BridgeSegmentPlannerNew.PlannedBridge.none(),
                    BridgeSegmentPlannerNew.plannedBridgeWithAccess(site, span.getLine(i), station,
                            middle, previous, DECK, span.isLanding(i)));
            var request = new BridgeSegmentPlannerNew.PlacementRequest(new ChunkPos(middle), ROAD,
                    span.getLine(i), station, middle, previous, DECK, span.isLanding(i));
            assertEquals(PlacementResult.NO_DECK, BridgeSegmentPlannerNew.processSegment(site, request));
        }
        assertTrue(site.written.isEmpty());
        assertTrue(site.cleared.isEmpty());
    }

    @Test
    void alignedSpanKeepsOneTemplateAcrossTheSideChunkAndDryLandings() {
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int x = 6; x <= 70; x++) {
            var p = new BlockPos(x, DECK, 15);
            stations.add(new RoadSegmentPlacement(p, List.of(p.north(), p, p.south())));
        }
        var span = span(stations);
        var site = new Site(null);
        site.lowAbutment = true;
        for (int i = 0; i < stations.size(); i++) {
            var station = stations.get(i);
            var middle = station.middlePos();
            var previous = stations.get(Math.max(0, i - 2)).middlePos();
            var plan = BridgeSegmentPlannerNew.plannedBridgeWithAccess(site, span.getLine(i), station,
                    middle, previous, DECK, span.isLanding(i));
            for (var chunk : List.of(new ChunkPos(middle.south()), new ChunkPos(middle))) {
                assertTrue(plan.handles(chunk));
                var request = new BridgeSegmentPlannerNew.PlacementRequest(chunk, ROAD, span.getLine(i),
                        station, middle, previous, DECK, span.isLanding(i));
                assertEquals(PlacementResult.PLACED, BridgeSegmentPlannerNew.processSegment(site, request));
            }
            for (var p : station.positions()) {
                assertTrue(plan.blocks().contains(p.below()));
                assertEquals(Blocks.OAK_PLANKS.defaultBlockState(), site.written.get(p.below()));
            }
        }
        assertEquals(0, site.waterReads);
        var first = stations.getFirst();
        var outside = new BridgeSegmentPlannerNew.PlacementRequest(new ChunkPos(2, 1), ROAD, span.getLine(0),
                first, first.middlePos(), first.middlePos(), DECK, true);
        assertEquals(PlacementResult.OUTSIDE, BridgeSegmentPlannerNew.processSegment(site, outside));
    }

    @Test
    void submergedFarLandingSelectsTheProceduralSpanBeforeTheDryEndWrites() {
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int x = 0; x <= 36; x++) {
            var p = new BlockPos(x, DECK, 8);
            stations.add(new RoadSegmentPlacement(p, List.of(p)));
        }
        var span = span(stations);
        var site = new Site(null);
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        BridgeConstructionWater water = (p, y) -> {
            reads.incrementAndGet();
            return p.getX() == 36 && y == DECK - 1;
        };
        for (int i : new int[]{0, 24, 36}) {
            var seg = stations.get(i);
            var request = new BridgeSegmentPlannerNew.PlacementRequest(new ChunkPos(seg.middlePos()), ROAD,
                    span.getLine(i), seg, seg.middlePos(), seg.middlePos(), DECK, span.isLanding(i),
                    () -> span.drySpan(i, stations, water));
            assertEquals(PlacementResult.NO_DECK, BridgeSegmentPlannerNew.processSegment(site, request));
        }
        assertEquals(stations.size(), reads.get());
        assertTrue(site.written.isEmpty());
    }

    private static BridgeSegment span(List<RoadSegmentPlacement> stations) {
        var mask = new boolean[stations.size()];
        var heights = new int[stations.size()];
        java.util.Arrays.fill(mask, true);
        java.util.Arrays.fill(heights, DECK);
        return new BridgeSegment(mask, stations, heights);
    }

    @Test
    void configuredBridgeLightsRespectBlockSpacingAndZeroDisablesAddedLights() {
        var bridge = net.shiroha233.roadweaver.config.ConfigService.get().bridge();
        int saved = bridge.lightIntervalBlocks();
        try {
            var line = new Line(new Vec3(0, DECK, 8), new Vec3(24, DECK, 8));
            var middle = new BlockPos(10, DECK, 8);
            var previous = middle.west();
            var segment = new RoadSegmentPlacement(middle, List.of(middle));
            for (int interval : new int[]{0, 4, 16}) {
                bridge.setLightIntervalBlocks(interval);
                var site = new Site(null);
                site.water = true;
                site.fullBlocks = true;
                var plan = BridgeSegmentPlannerNew.plannedBridgeWithAccess(site, line, segment, middle, previous, DECK, false);
                assertEquals(PlacementResult.PLACED,BridgeSegmentPlannerNew.processSegment(site, new BridgeSegmentPlannerNew.PlacementRequest(
                        CHUNK, ROAD, line, segment, middle, previous, DECK, false)));
                assertFalse(site.written.isEmpty(), "关灯也必须实际放出模板");
                var lights = site.written.entrySet().stream().filter(e -> e.getValue().is(Blocks.SEA_LANTERN))
                        .map(Map.Entry::getKey).collect(java.util.stream.Collectors.toSet());
                // 原模板按当前区块收集整列；跨度16的灯可落在相邻的最后一列15，保留既有贴边规则。
                var expected = interval == 4 ? Set.of(new BlockPos(0, DECK - 1, 8), new BlockPos(4, DECK - 1, 8),
                        new BlockPos(8, DECK - 1, 8), new BlockPos(12, DECK - 1, 8), new BlockPos(15, DECK - 1, 8))
                        : interval == 16 ? Set.of(new BlockPos(0, DECK - 1, 8), new BlockPos(15, DECK - 1, 8)) : Set.<BlockPos>of();
                assertEquals(expected, lights, "必须按跨度格距而不是陆路站号放灯");
                assertEquals(expected, new HashSet<>(BridgeSegmentPlannerNew.plannedCenterLightPositions(
                        line, CHUNK, DECK, plan.cells())), "严格助手只接收正式允许替换的灯位");
            }
        } finally {
            bridge.setLightIntervalBlocks(saved);
        }
    }

    @Test
    void templateWorldAdapterClearsOnlyTheCapturedHeight() throws Exception {
        var global = net.shiroha233.roadweaver.config.ConfigService.get().bridge();
        int saved = global.clearHeight();
        try {
            for (int height : new int[]{2, 6}) {
                var config = net.shiroha233.roadweaver.config.ConfigService.get().snapshot();
                config.bridge().setClearHeight(height);
                config.roadAppearance().setBumpCutEnabled(false);
                global.setClearHeight(height == 2 ? 6 : 2);
                var site = new BridgePlacementWorld(null);
                for (int y = DECK; y <= DECK + 7; y++) site.initial.put(MOUTH.atY(y), Blocks.STONE.defaultBlockState());
                // 只替换世界边界，实际净空读写仍经过模板桥的正式世界适配器。
                var access = new WorldTemplateBridgeAccess(site.world(), config);
                assertTrue(access.clearHeadroom(List.of(MOUTH), ROAD, config));
                assertEquals(height, site.writes.size());
                for (int y = DECK; y < DECK + height; y++) assertTrue(site.state(MOUTH.atY(y)).isAir());
                assertTrue(site.state(MOUTH.atY(DECK + height)).is(Blocks.STONE));
            }
        } finally {
            global.setClearHeight(saved);
        }
    }

    @Test
    void templatePlacementKeepsCapturedClearanceLightsAndPiersAfterGlobalChanges() {
        var global = net.shiroha233.roadweaver.config.ConfigService.get().bridge();
        var saved = global.snapshot();
        try {
            // 两个方向都测，既要捕获漏灯、漏墩，也要捕获热更新后的额外施工。
            for (boolean enabled : new boolean[]{true, false}) {
                var site = new Site(null);
                site.water = true;
                site.fullBlocks = true;
                site.minBuildY = 0;
                site.config.bridge().setClearHeight(2);
                site.config.bridge().setLightIntervalBlocks(enabled ? 4 : 0);
                site.config.bridge().setPierInterval(6);
                site.config.bridge().setPierMaxHeight(enabled ? 4 : 0);
                global.setClearHeight(7);
                global.setLightIntervalBlocks(enabled ? 0 : 4);
                global.setPierInterval(12);
                global.setPierMaxHeight(enabled ? 0 : 8);

                var line = new Line(new Vec3(0, DECK, 8), new Vec3(24, DECK, 8));
                var middle = new BlockPos(10, DECK, 8);
                var segment = new RoadSegmentPlacement(middle, List.of(middle));
                var plan = BridgeSegmentPlannerNew.plannedBridgeWithAccess(
                        site, line, segment, middle, middle.west(), DECK, false);
                assertEquals(PlacementResult.PLACED, BridgeSegmentPlannerNew.processSegment(site, new BridgeSegmentPlannerNew.PlacementRequest(
                        CHUNK, ROAD, line, segment, middle, middle.west(), DECK, false)));
                assertSame(site.config, site.clearanceConfig, "净空必须使用同一片段配置");
                assertEquals(2, net.shiroha233.roadweaver.decoration.system.AboveColumnClearer
                        .bridgeHeadroom(site.clearanceConfig));
                var expectedLights = enabled ? Set.of(new BlockPos(0, DECK - 1, 8),
                        new BlockPos(4, DECK - 1, 8), new BlockPos(8, DECK - 1, 8),
                        new BlockPos(12, DECK - 1, 8), new BlockPos(15, DECK - 1, 8)) : Set.<BlockPos>of();
                var lights = site.written.entrySet().stream().filter(e -> e.getValue().is(Blocks.SEA_LANTERN))
                        .map(Map.Entry::getKey).collect(java.util.stream.Collectors.toSet());
                assertEquals(expectedLights, lights);
                assertEquals(expectedLights, new HashSet<>(BridgeSegmentPlannerNew.plannedCenterLightPositions(
                        line, CHUNK, DECK, plan.cells(), site.config)));
                try (var ignored = net.shiroha233.roadweaver.config.ConfigService.useRouteSettings(site.config)) {
                    assertEquals(expectedLights, new HashSet<>(BridgeSegmentPlannerNew.plannedCenterLightPositions(
                            line, CHUNK, DECK, plan.cells())), "兼容入口也须使用本路绑定的灯距");
                }
                var expectedPiers = new HashSet<BlockPos>();
                if (enabled) {
                    for (int x : new int[]{3, 9, 15}) {
                        for (int y = DECK - 2; y >= DECK - 5; y--) expectedPiers.add(new BlockPos(x, y, 8));
                    }
                }
                var piers = site.written.keySet().stream().filter(p -> p.getY() < DECK - 1)
                        .collect(java.util.stream.Collectors.toSet());
                assertEquals(expectedPiers, piers, "桥墩位置和深度必须使用施工快照");
            }
        } finally {
            global.setClearHeight(saved.clearHeight());
            global.setLightIntervalBlocks(saved.lightIntervalBlocks());
            global.setPierInterval(saved.pierInterval());
            global.setPierMaxHeight(saved.pierMaxHeight());
        }
    }

    @Test
    void exactTemplateCellsPreserveMaterialShapeAndHandledChunks() {
        var line = Line.withHorizontalBend(new Vec3(6, DECK, 15), new Vec3(136, DECK, 15), 5);
        var middle = new BlockPos(55, DECK, 15);
        var segment = new RoadSegmentPlacement(middle, List.of(middle.north(), middle, middle.south()));
        var site = new Site(null);
        site.asymmetric = true;
        var plan = BridgeSegmentPlannerNew.plannedBridgeWithAccess(site, line, segment, middle, middle.west(), DECK, false);
        assertFalse(plan.cells().isEmpty());
        assertEquals(plan.blocks(), plan.cells().stream().map(BridgeSegmentPlannerNew.PlannedBlock::position).toList());
        var expected = new HashMap<BlockPos, BlockState>();
        plan.cells().forEach(cell -> expected.put(cell.position(), cell.state()));
        var chunks = expected.keySet().stream().map(ChunkPos::new).collect(java.util.stream.Collectors.toSet());
        for (var chunk : chunks) {
            assertTrue(plan.handles(chunk));
            assertEquals(PlacementResult.PLACED, BridgeSegmentPlannerNew.processSegment(site, new BridgeSegmentPlannerNew.PlacementRequest(
                        chunk, ROAD, line, segment, middle, middle.west(), DECK, false)));
        }
        assertEquals(expected, site.written, "模板状态须逐格等于正式施工，保留木种和半砖属性");
        assertFalse(plan.handles(new ChunkPos(500, 500)));
        assertThrows(UnsupportedOperationException.class, () -> plan.cells().clear());
        assertThrows(UnsupportedOperationException.class, () -> plan.handledChunks().clear());
    }

    @Test
    void legacyPlannedBridgeConstructorStillProvidesPositionsWithoutInventingStates() {
        var plan = new BridgeSegmentPlannerNew.PlannedBridge(List.of(FLOOR), true);
        assertEquals(List.of(FLOOR), plan.blocks());
        assertTrue(plan.centerChunkHandles());
        assertTrue(plan.cells().isEmpty());
        assertTrue(plan.handledChunks().isEmpty());
        assertEquals(BridgeSegmentPlannerNew.PlannedBridge.none(), new BridgeSegmentPlannerNew.PlannedBridge(null, false));
    }

    @Test
    void landingReplacesLowAbutmentWithWalkableDeckOnlyInCurrentChunk() {
        Site site = new Site(null);
        site.lowAbutment = true;
        // 两块都必须有自己的路面列，否则邻块本来就不会接受这个桥头。
        var acrossEdge = new RoadSegmentPlacement(MOUTH, List.of(MOUTH, MOUTH.east()));
        var plan = BridgeSegmentPlannerNew.plannedBridgeWithAccess(site, LINE, acrossEdge, MOUTH, PREVIOUS, DECK, true);
        assertTrue(plan.centerChunkHandles());
        assertTrue(plan.blocks().contains(FLOOR));
        assertTrue(plan.blocks().contains(FLOOR.east()), "跨区块列应存在于规划，否则施工边界断言会空转");
        assertEquals(PlacementResult.PLACED,BridgeSegmentPlannerNew.processSegment(site, new BridgeSegmentPlannerNew.PlacementRequest(
                        CHUNK, ROAD, LINE, acrossEdge, MOUTH, PREVIOUS, DECK, true)));
        assertEquals(Blocks.OAK_PLANKS.defaultBlockState(), site.written.get(FLOOR),
                "M2：桥返回已处理时，桥口中心实际必须有模板甲板");
        assertEquals(Blocks.OAK_PLANKS.defaultBlockState(), site.written.get(FLOOR.north()));
        assertFalse(site.written.containsKey(FLOOR.below()), "低半砖不能当作接岸甲板");
        assertFalse(site.written.containsKey(FLOOR.east()));
        assertFalse(site.written.isEmpty());
        assertTrue(site.written.keySet().stream().allMatch(pos -> BridgeSegmentPlannerNew.ownsTarget(CHUNK, pos)));
    }

    @Test
    void landingPredictionReplaysTheDeckDecisionInEachChunk() {
        var middle = new BlockPos(6, DECK, 15);
        var previous = middle.west();
        var neighbor = new ChunkPos(0, 1);
        var segment = new RoadSegmentPlacement(middle, List.of(middle, middle.south()));
        var line = new Line(new Vec3(6, DECK, 15), new Vec3(36, DECK, 15));
        var site = new Site(null);
        site.splitAbutment = true;
        var plan = BridgeSegmentPlannerNew.plannedBridgeWithAccess(
                site, line, segment, middle, previous, DECK, true);
        assertTrue(plan.centerChunkHandles());
        assertEquals(PlacementResult.PLACED,BridgeSegmentPlannerNew.processSegment(site, new BridgeSegmentPlannerNew.PlacementRequest(
                        CHUNK, ROAD, line, segment, middle, previous, DECK, true)));
        assertEquals(PlacementResult.PLACED,BridgeSegmentPlannerNew.processSegment(site, new BridgeSegmentPlannerNew.PlacementRequest(
                        neighbor, ROAD, line, segment, middle, previous, DECK, true)));
        // 中心块保留原桥台，邻块的低半砖不能算接岸，须改用桥身。这两列会写不同的模板材质。
        assertEquals(Blocks.BIRCH_PLANKS.defaultBlockState(), site.written.get(middle.below()));
        assertEquals(Blocks.OAK_PLANKS.defaultBlockState(), site.written.get(middle.south().below()));
        assertFalse(site.written.containsKey(middle.south().below(2)));
        assertEquals(site.written.keySet(), new HashSet<>(plan.blocks()),
                "每块实际写出的桥头体素都必须进入施工占地验收");
    }

    @Test
    void predictedWaterUsesTheSameTemplateBodyAsThePopulatedChunk() {
        for (boolean wet : new boolean[]{false, true}) {
            var site = new Site(null);
            site.lowAbutment = true;
            site.water = wet;
            // 用桥身站观察湿列的选择，桥头站会自动补甲板，无法区分预报是否吃到了站心水面。
            var plan = BridgeSegmentPlannerNew.plannedBridgeWithAccess(
                    site, LINE, SEGMENT, MOUTH, PREVIOUS, DECK, false);
            assertTrue(plan.centerChunkHandles());
            assertEquals(PlacementResult.PLACED,BridgeSegmentPlannerNew.processSegment(site, new BridgeSegmentPlannerNew.PlacementRequest(
                        CHUNK, ROAD, LINE, SEGMENT, MOUTH, PREVIOUS, DECK, false)));
            // 干岸和水面都必须接到定稿脚底，近岸的桥身站也不能把低半砖当甲板。
            assertEquals(Blocks.OAK_PLANKS.defaultBlockState(), site.written.get(FLOOR));
            assertTrue(plan.blocks().contains(FLOOR), "预报必须核对真正落下的体素");
            assertFalse(plan.blocks().contains(FLOOR.below()), "低桥台不可代替桥面");
            assertEquals(site.written.keySet(), plan.blocks().stream()
                    .filter(pos -> CHUNK.equals(new ChunkPos(pos))).collect(java.util.stream.Collectors.toSet()));
        }
    }

    @Test
    void fenceOverATopSlabCannotTakeTheNeighborChunksDeck() {
        var middle = new BlockPos(42, DECK, 15);
        var owner = new ChunkPos(2, 0);
        var line = new Line(new Vec3(0.5, DECK, 15), new Vec3(90.5, DECK, 15));
        var seg = new RoadSegmentPlacement(middle, List.of(middle, middle.south(), middle.south(2)));
        var neighbor = new ChunkPos(2, 1);
        var site = new Site(null);
        site.fenceEdge = true;
        // 邻块只有栏杆及其顶半砖，中心块已有可走模板。邻块仍要交给程序桥。
        var plan = BridgeSegmentPlannerNew.plannedBridgeWithAccess(site, line, seg, middle, middle.west(), DECK, false);
        assertTrue(plan.centerChunkHandles());
        assertTrue(plan.blocks().contains(middle.below()));
        assertFalse(plan.blocks().stream().anyMatch(pos -> neighbor.equals(new ChunkPos(pos))));
        assertEquals(PlacementResult.NO_DECK, BridgeSegmentPlannerNew.processSegment(site, new BridgeSegmentPlannerNew.PlacementRequest(
                        neighbor, ROAD, line, seg, middle, middle.west(), DECK, false)));
        assertTrue(site.written.isEmpty());
        assertTrue(site.cleared.isEmpty());
        assertEquals(PlacementResult.PLACED, BridgeSegmentPlannerNew.processSegment(site, new BridgeSegmentPlannerNew.PlacementRequest(
                        owner, ROAD, line, seg, middle, middle.west(), DECK, false)));
        assertEquals(Blocks.OAK_PLANKS.defaultBlockState(), site.written.get(middle.below()));
        assertEquals(0, site.waterReads, "两块都在重复桥身，水线不应查询");
    }

    @Test
    void protectionStillRefusesTheDeckWhenDryAbutmentUsesBodyColumns() {
        var site = new Site(FLOOR);
        site.lowAbutment = true;
        assertEquals(PlacementResult.BLOCKED, build(site));
        assertTrue(site.protectedHits > 0);
        assertTrue(site.cleared.isEmpty());
        assertTrue(site.written.isEmpty());
    }

    @Test
    void protectedCellOutsideWalkwayDoesNotDiscardACompleteTemplateDeck() {
        var clean = new Site(null);
        clean.water = true;
        assertEquals(PlacementResult.PLACED, build(clean));
        for (BlockPos protectedDetail : List.of(FLOOR.north(), FLOOR.west())) {
            // 实机桥口投影还包含侧件和前后余量。先确认这两个位置本来都会落块。
            assertTrue(clean.written.containsKey(protectedDetail), () -> "模板投影漏掉保护夹具 " + protectedDetail);
            var site = new Site(protectedDetail);
            site.water = true;
            var expected = new HashMap<>(clean.written);
            expected.remove(protectedDetail);
            assertEquals(PlacementResult.PLACED, build(site));
            assertTrue(site.protectedHits > 0);
            assertEquals(Blocks.OAK_PLANKS.defaultBlockState(), site.written.get(FLOOR));
            assertEquals(List.of(MOUTH), site.cleared, "施工仍要检查同一列实际净空");
            assertEquals(expected, site.written, "保护方块不能被改写，其他模板体素仍需落块");
        }
    }

    @Test
    void gradedBodyKeepsTheTemplateAtItsVoxelHeight() {
        var middle = new BlockPos(18, 65, 8);
        var line = new Line(new Vec3(0.5, 64, 8.5), new Vec3(64.5, 68, 8.5));
        var seg = new RoadSegmentPlacement(middle, List.of(middle));
        var site = new Site(null);
        site.voxelFloor = true;
        // 投影线在此处已经超过 65，原模板的实体木板落在 Y=65，脚底是 66。
        assertTrue(line.getFrame(Vec3.atLowerCornerOf(middle)).closestPoint.y > 65);
        var plan = BridgeSegmentPlannerNew.plannedBridgeWithAccess(
                site, line, seg, middle, middle.west(), 65, false);
        assertTrue(plan.centerChunkHandles());
        assertTrue(plan.blocks().contains(middle));
        assertEquals(PlacementResult.PLACED, BridgeSegmentPlannerNew.processSegment(site, new BridgeSegmentPlannerNew.PlacementRequest(
                        new ChunkPos(middle), ROAD, line, seg, middle, middle.west(), 65, false)));
        assertEquals(Blocks.OAK_PLANKS.defaultBlockState(), site.written.get(middle));
    }

    @Test
    void curvedTemplateFollowsRaisedDeckBetweenLowerSpanEnds() {
        // E1 桥内定稿高出两端一格。模板站和邻近程序补列必须仍在同一标高。
        var stations = new ArrayList<RoadSegmentPlacement>();
        var heights = new int[129];
        var bridge = new boolean[129];
        for (int i = 0; i < heights.length; i++) {
            var center = new BlockPos(i - 64, DECK, 0);
            stations.add(new RoadSegmentPlacement(center, List.of(center, center.north(), center.south())));
            bridge[i] = true;
            heights[i] = i > 0 && i < heights.length - 1 ? DECK + 1 : DECK;
        }
        int station = 64;
        var line = new BridgeSegment(bridge, stations, heights).getLine(station);
        var segment = stations.get(station);
        var previous = stations.get(station - 1).middlePos();
        var center = line.mapRoadPosition(segment.middlePos()).atY(DECK + 1);
        var site = new Site(null);
        var plan = BridgeSegmentPlannerNew.plannedBridgeWithAccess(
                site, line, segment, segment.middlePos(), previous, DECK + 1, false);
        assertTrue(plan.centerChunkHandles());
        assertTrue(plan.blocks().contains(center.below()));
        assertFalse(plan.blocks().contains(center.below(2)));
        assertEquals(PlacementResult.PLACED, BridgeSegmentPlannerNew.processSegment(site, new BridgeSegmentPlannerNew.PlacementRequest(
                        new ChunkPos(center), ROAD, line, segment, segment.middlePos(), previous, DECK + 1, false)));
        assertEquals(Blocks.OAK_PLANKS.defaultBlockState(), site.written.get(center.below()));
        assertFalse(site.written.containsKey(center.below(2)));
    }

    @Test
    void 模板甲板撞保护块时拒绝且不落块() {
        // 水上桥口直接用桥身列；确保保护 veto 落在实际访问的体素上。
        Site site = new Site(FLOOR);
        site.water = true;
        assertEquals(PlacementResult.BLOCKED, build(site));
        assertTrue(site.protectedHits > 0);
        assertTrue(site.written.isEmpty());
    }

    @Test
    void templatePiersStopBeforeSolidGroundOrProtectionWithoutLosingTheDeck() {
        var bridge = net.shiroha233.roadweaver.config.ConfigService.get().bridge();
        int savedInterval = bridge.pierInterval(), savedCap = bridge.pierMaxHeight();
        var center = new BlockPos(18, DECK, 8);
        var stop = center.below(3);
        var segment = new RoadSegmentPlacement(center, List.of(center));
        try {
            bridge.setPierInterval(6);
            bridge.setPierMaxHeight(4);
            // 第一根墩位于 X=18 的邻区块。允许先写一层，接下来必须停在实心或保护之前。
            for (boolean solid : new boolean[]{false, true}) {
                var site = new Site(solid ? null : stop);
                site.water = true;
                site.minBuildY = 0;
                if (solid) site.solidGround = stop;
                assertEquals(PlacementResult.PLACED,BridgeSegmentPlannerNew.processSegment(site, new BridgeSegmentPlannerNew.PlacementRequest(
                        new ChunkPos(center), ROAD, LINE, segment, center, center.west(), DECK, false)));
                assertEquals(Blocks.OAK_PLANKS.defaultBlockState(), site.written.get(center.below()));
                assertTrue(site.written.containsKey(center.below(2)));
                assertFalse(site.written.containsKey(stop));
                assertFalse(site.written.containsKey(stop.below()));
                assertEquals(solid ? 0 : 1, site.protectedHits);
            }
        } finally {
            bridge.setPierInterval(savedInterval);
            bridge.setPierMaxHeight(savedCap);
        }
    }

    @Test
    void curvedTemplateKeepsOrderedPredictionAndWritesSameShapeAcrossAdjacentChunks() {
        // 独立核对平面曲线和体素序。缓坡的体素取整另有专门的夹具。
        Line line = Line.withHorizontalBend(new Vec3(-72, DECK, 0), new Vec3(72, DECK, 0), 5);
        BlockPos middle = new BlockPos(0, 64, 0);
        BlockPos previous = new BlockPos(-1, 64, 0);
        var segment = new RoadSegmentPlacement(middle, List.of(middle, middle.north(), middle.south()));
        var access = new Site(null);
        access.water = true;
        access.asymmetric = true;
        var expected = legacyCurvedProjection(access.template, line, middle, previous);
        var prediction = BridgeSegmentPlannerNew.plannedBridgeWithAccess(
                access, line, segment, middle, previous, DECK, false);
        assertTrue(prediction.centerChunkHandles());
        assertEquals(List.copyOf(expected.keySet()), prediction.blocks(), "预报保持原有点序和曲线栅格边界");
        assertTrue(expected.keySet().stream().anyMatch(p -> p.getX() < 0));
        assertTrue(expected.keySet().stream().anyMatch(p -> p.getX() >= 0));
        assertTrue(expected.containsValue(Blocks.BIRCH_PLANKS.defaultBlockState()), "夹具必须能区分曲线两侧");
        assertTrue(expected.containsValue(Blocks.OAK_PLANKS.defaultBlockState()));

        ChunkPos left = new ChunkPos(-1, 0), right = new ChunkPos(0, 0);
        Map<BlockPos, BlockState> first = buildChunks(access, line, segment, middle, previous, List.of(left, right));
        var reversed = new Site(null);
        reversed.water = true;
        reversed.asymmetric = true;
        assertEquals(expected, first);
        assertEquals(expected, buildChunks(reversed, line, segment, middle, previous, List.of(right, left)));
    }

    @Test
    void templateHeightWindowKeepsBothOccupiedEndsOnSlopes() {
        // 用独立的整窗扫描验证高低边界，负高度和斜桥会暴露把站点高度当模板原点的错误。
        int deck = -34;
        Line line = Line.withHorizontalBend(new Vec3(-72, -44, 0), new Vec3(72, -24, 0), 5);
        var middle = new BlockPos(0, deck, 0);
        var previous = middle.west();
        var segment = new RoadSegmentPlacement(middle, List.of(middle, middle.north(), middle.south()));
        var site = new Site(null);
        site.water = true;
        site.fullHeight = true;
        var expected = legacyCurvedProjection(site.template, line, middle, previous, deck);
        assertTrue(expected.containsValue(Blocks.BIRCH_PLANKS.defaultBlockState()), "夹具应占模板最低层");
        assertTrue(expected.containsValue(Blocks.SPRUCE_PLANKS.defaultBlockState()), "夹具应占模板最高层");
        site.blockReads = 0;
        var plan = BridgeSegmentPlannerNew.plannedBridgeWithAccess(site, line, segment, middle, previous, deck, false);
        assertTrue(plan.centerChunkHandles());
        assertEquals(List.copyOf(expected.keySet()), plan.blocks());
        // 对照每列实际方块查询次数，防止扫描恢复为 81 层后结果一致、性能守卫却仍全绿。
        assertTrue(site.blockReads > 0 && site.blockReads <= expected.size() * 3);
    }

    @Test
    void curvedTemplateClearsMappedColumnsOnlyInTheOwningChunk() {
        var line = Line.withHorizontalBend(new Vec3(-72, DECK, 10.5), new Vec3(72, DECK, 10.5), 5);
        var middle = new BlockPos(8, DECK, 10);
        var segment = new RoadSegmentPlacement(middle, List.of(middle.north(), middle, middle.south()));
        // 弯后路面跨过 Z=16，原三列都在 Z=16 之前。两个区块都必须实际铺出桥面并只清自己的列。
        for (int chunkZ : new int[]{0, 1}) {
            var site = new Site(null);
            site.water = true;
            assertEquals(PlacementResult.PLACED,BridgeSegmentPlannerNew.processSegment(site, new BridgeSegmentPlannerNew.PlacementRequest(
                        new ChunkPos(0, chunkZ), ROAD, line, segment, middle, middle.west(), DECK, false)));
            var expected = chunkZ == 0 ? List.of(new BlockPos(8, DECK, 14), new BlockPos(8, DECK, 15))
                    : List.of(new BlockPos(8, DECK, 16));
            assertEquals(expected, site.cleared);
            int centerZ = chunkZ == 0 ? 15 : 16;
            assertEquals(Blocks.OAK_PLANKS.defaultBlockState(),
                    site.written.get(new BlockPos(8, DECK - 1, centerZ)));
        }
    }

    @Test
    void oceanLengthSinusoidalBridgeWritesEveryCenterColumnAcrossChunks() {
        // 1408 格接近实机断续跨度，16 格整段桥不足以暴露无量纲的投影误差。
        var line = Line.withHorizontalBend(new Vec3(0, DECK, 0), new Vec3(0, DECK, 1408), 5);
        var access = new Site(null);
        access.water = true;
        for (int z = 656; z < 752; z += 16) {
            var middle = new BlockPos(0, DECK, z + 7);
            var previous = middle.north();
            var segment = new RoadSegmentPlacement(middle, List.of(middle));
            assertEquals(PlacementResult.PLACED,BridgeSegmentPlannerNew.processSegment(access, new BridgeSegmentPlannerNew.PlacementRequest(
                        new ChunkPos(middle.west(5)), ROAD, line, segment, middle, previous, DECK, false)), "必须铺出区块 " + z);
        }
        // 弯顶真实中心在 x=-5 附近；逐列检查不是用总写块数代替桥面的连续性。
        assertEquals(-5.0D, line.pointAt(0.5D).x, 1.0E-9D);
        for (int z = 656; z < 752; z++) {
            assertEquals(Blocks.OAK_PLANKS.defaultBlockState(), access.written.get(new BlockPos(-5, DECK - 1, z)),
                    "断桥列 z=" + z);
        }
    }

    @Test
    void pierAndLightWindowsKeepTheFullSweepSamplesAtChunkEdges() {
        var straight = new Line(new Vec3(0, DECK, 0), new Vec3(32, DECK, 32));
        var acrossSea = Line.withHorizontalBend(new Vec3(732.5, DECK + 2, -711.5),
                new Vec3(-680.5, DECK, 714.5), -5);
        var reflected = Line.withHorizontalBend(new Vec3(-680.5, DECK, 714.5),
                new Vec3(732.5, DECK + 2, -711.5), 5);
        for (var line : List.of(straight, acrossSea, reflected)) {
            double length = line.getTotalLength();
            for (int pad : new int[]{0, 1}) {
                int interval = pad == 0 ? 6 : 16;
                double offset = pad == 0 ? 3.0D : 0.0D;
                int checkedPositions = 0;
                for (double t : new double[]{0, 0.25, 0.5, 0.75, 1}) {
                    var point = line.pointAt(t);
                    var chunk = new ChunkPos(BlockPos.containing(point));
                    var samples = BridgeSegmentPlannerNew.samplesNearChunk(line, chunk, pad, length, offset, interval);
                    var expected = new ArrayList<Double>();
                    var actual = new ArrayList<Double>();
                    int examined = collectSpanSamples(line, chunk, pad, length, samples.first(), samples.last(),
                            interval, actual);
                    // 用原先的整跨枚举对拍，含负坐标、反向斜桥和桥端。
                    int full = collectSpanSamples(line, chunk, pad, length, offset, length, interval, expected);
                    assertEquals(expected, actual);
                    checkedPositions += expected.size();
                    if (line.isCurved()) assertTrue(examined <= 9 && examined < full);
                }
                // 桥端附近可以合法没有采样点，整组边界仍必须覆盖多个实际落点。
                assertTrue(checkedPositions >= 2);
            }
        }
    }

    private static int collectSpanSamples(Line line, ChunkPos chunk, int pad, double length,
            double first, double last, int interval, List<Double> accepted) {
        int count = 0;
        for (double distance = first; distance <= last && (pad == 0 ? distance < length : distance <= length);
                distance += interval) {
            var pos = BlockPos.containing(line.pointAt(distance / length));
            count++;
            if (pos.getX() >= chunk.getMinBlockX() - pad && pos.getX() <= chunk.getMaxBlockX() + pad
                    && pos.getZ() >= chunk.getMinBlockZ() - pad && pos.getZ() <= chunk.getMaxBlockZ() + pad) {
                accepted.add(distance);
            }
        }
        return count;
    }

    private static Map<BlockPos, BlockState> buildChunks(Site access, Line line, RoadSegmentPlacement segment,
            BlockPos middle, BlockPos previous, List<ChunkPos> order) {
        for (ChunkPos chunk : order) {
            Set<BlockPos> existing = new HashSet<>(access.written.keySet());
            assertEquals(PlacementResult.PLACED,BridgeSegmentPlannerNew.processSegment(access, new BridgeSegmentPlannerNew.PlacementRequest(
                        chunk, ROAD, line, segment, middle, previous, DECK, false)));
            Set<BlockPos> added = new HashSet<>(access.written.keySet());
            added.removeAll(existing);
            assertFalse(added.isEmpty(), "两个区块都必须真正写出一段");
            assertTrue(added.stream().allMatch(p -> chunk.equals(new ChunkPos(p))));
        }
        return access.written;
    }

    private static Map<BlockPos, BlockState> legacyCurvedProjection(BridgeTemplate bridge, Line line,
            BlockPos middle, BlockPos previous) {
        return legacyCurvedProjection(bridge, line, middle, previous, DECK);
    }

    private static Map<BlockPos, BlockState> legacyCurvedProjection(BridgeTemplate bridge, Line line,
            BlockPos middle, BlockPos previous, int deck) {
        // 直接保留旧逐块投影作独立对照，测试不从新列缓存的字段恢复期望。
        Map<BlockPos, BlockState> expected = new java.util.LinkedHashMap<>();
        double length = line.getTotalLength();
        for (int x = previous.getX() - 10; x <= middle.getX() + 10; x++) {
            for (int z = middle.getZ() - 10; z <= middle.getZ() + 10; z++) {
                Vec3 point = new Vec3(x, deck, z);
                Line.Frame frame = line.getFrame(point);
                Vec3 offset = point.subtract(frame.closestPoint);
                if (Math.abs(offset.dot(frame.tangent0)) > 2
                        || !bridge.isInVoxelGrid(0, 0, offset.dot(frame.binormal0))) continue;
                double mapped = BridgeSegmentPlannerNew.mapTemplateX(
                        Math.min(Math.max(0, frame.globalT), 1) * length, length, 4, 4, 4, 12);
                for (int y = deck + 20; y >= deck - 60; y--) {
                    Vec3 local = new Vec3(x, y, z).subtract(frame.closestPoint);
                    BlockState state = bridge.getBlock(Math.max(4, Math.min(7.9999, mapped)),
                            local.dot(frame.normal0), local.dot(frame.binormal0));
                    if (state != null) expected.put(new BlockPos(x, y, z), state);
                }
            }
        }
        return expected;
    }

    private static PlacementResult build(Site site) {
        return BridgeSegmentPlannerNew.processSegment(site, new BridgeSegmentPlannerNew.PlacementRequest(
                        CHUNK, ROAD, LINE, SEGMENT, MOUTH, PREVIOUS, DECK, true));
    }

    @Test
    void repeatedProjectionKeepsOnlyTheEnabledLightsInPlace() {
        var site = new Site(null);
        site.fullBlocks = true;
        site.config.bridge().setLightIntervalBlocks(4);
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int x = 0; x <= 24; x++) {
            var center = new BlockPos(x, DECK, 8);
            stations.add(new RoadSegmentPlacement(center, List.of(center)));
        }
        var line = span(stations).getLine(10);
        var segment = stations.get(10);
        var middle = segment.middlePos();
        var request = new BridgeSegmentPlannerNew.PlacementRequest(
                CHUNK, ROAD, line, segment, middle, middle.west(), DECK, false);
        assertEquals(PlacementResult.PLACED, BridgeSegmentPlannerNew.processSegment(site, request));
        assertEquals(4, site.written.values().stream().filter(state -> state.is(Blocks.SEA_LANTERN)).count());
        int writes = site.writes;
        assertEquals(PlacementResult.PLACED, BridgeSegmentPlannerNew.processSegment(site, request));
        assertEquals(writes, site.writes, "重叠投影不能拆掉再装回同一盏灯");
        site.config.bridge().setLightIntervalBlocks(0);
        assertEquals(PlacementResult.PLACED, BridgeSegmentPlannerNew.processSegment(site, request));
        assertEquals(writes + 4, site.writes);
        assertTrue(site.written.values().stream().allMatch(state -> state.is(Blocks.OAK_PLANKS)));
    }

    @Test
    void outOfHeightDeckIsBlockedBeforeClearingOrWriting() {
        var below = new Site(null);
        below.minBuildY = DECK;
        var above = new Site(null);
        above.minBuildY = -64;
        above.maxBuildY = DECK - 1;
        for (var site : List.of(below, above)) {
            assertEquals(PlacementResult.BLOCKED, build(site));
            assertTrue(site.cleared.isEmpty());
            assertTrue(site.written.isEmpty());
        }

        var top = new Site(null);
        top.maxBuildY = DECK;
        assertEquals(PlacementResult.PLACED, build(top));
        assertTrue(top.written.containsKey(FLOOR));
    }

    @Test
    void missingLandingDeckDefersAndRetryFillsOnlyTheMissingCell() {
        var site = new Site(null);
        site.config.bridge().setLightIntervalBlocks(0);
        site.rejectedWrite = FLOOR;
        assertThrows(net.shiroha233.roadweaver.worldgen.road.RoadChunkPlan.Deferred.class, () -> build(site));
        assertFalse(site.written.containsKey(FLOOR));
        assertFalse(site.written.isEmpty());
        site.rejectedWrite = null;
        assertEquals(PlacementResult.PLACED, build(site));
        assertTrue(site.written.get(FLOOR).is(Blocks.OAK_PLANKS));
        assertEquals(site.written.size(), site.writes);
        var outside = new Site(null);
        outside.rejectedWrite = FLOOR.north();
        assertEquals(PlacementResult.PLACED, build(outside));
        assertTrue(outside.written.get(FLOOR).is(Blocks.OAK_PLANKS));
        assertFalse(outside.written.containsKey(FLOOR.north()));
    }

    @Test
    void flatSpanAddsHalfStepsOnlyAtTheLowerEndsAgainstHigherBanks() {
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int x = 14; x <= 18; x++) {
            var middle = new BlockPos(x, DECK, 8);
            stations.add(new RoadSegmentPlacement(middle, List.of(middle)));
        }
        var bridges = new boolean[]{false, true, true, true, false};
        var heights = new int[]{65, 64, 64, 64, 65};
        var geometry = new BridgeSegment(bridges, stations, heights, pos -> pos.getX() < 15 || pos.getX() > 17);
        var road = new RoadData(1, 0, List.of(), List.of(), stations, List.of(), List.of(65, 64, 64, 64, 65), 1, 2);
        var site = new Site(null);
        site.config.bridge().setLightIntervalBlocks(0);
        var built = new java.util.BitSet();
        for (int i = 1; i <= 3; i++) {
            var station = stations.get(i);
            var request = new BridgeSegmentPlannerNew.PlacementRequest(new ChunkPos(station.middlePos()), road,
                    geometry.getLine(i), station, station.middlePos(), stations.get(i - 1).middlePos(), DECK,
                    geometry.isLanding(i));
            assertEquals(PlacementResult.PLACED, BridgeSegmentPlannerNew.processSegment(site, request));
            built.set(i);
        }
        var world = new BridgePlacementWorld(null);
        world.initial.putAll(site.written);
        for (var end : List.of(MOUTH, MOUTH.east(2))) {
            assertTrue(world.state(end.below()).is(Blocks.OAK_PLANKS));
            assertTrue(BridgeBuilder.finishLandingPavement(world.world(), new ChunkPos(end), road, site.config, geometry, built));
            assertEquals(Set.of(end), world.writes.keySet());
            assertEquals(net.minecraft.world.level.block.state.properties.SlabType.BOTTOM,
                    world.state(end).getValue(net.minecraft.world.level.block.SlabBlock.TYPE));
            world.initial.putAll(world.writes);
            world.writes.clear();
            assertTrue(BridgeBuilder.finishLandingPavement(world.world(), new ChunkPos(end), road, site.config, geometry, built));
            assertTrue(world.writes.isEmpty());
        }
        assertFalse(new BridgeSegment(bridges, stations, new int[]{63, 64, 64, 64, 64}).hasLandingPavement());
        var diagonalBank = stations.getFirst().middlePos().north();
        stations.set(0, new RoadSegmentPlacement(diagonalBank, List.of(diagonalBank)));
        var stairs = stations.getLast();
        stations.set(4, new RoadSegmentPlacement(stairs.middlePos(), stairs.positions(), true));
        assertFalse(new BridgeSegment(bridges, stations, heights).hasLandingPavement());
    }

    @Test
    void repeatedProjectionOnlyWritesChangedBlocksAndStillChecksNeighbors() {
        var site = new Site(null);
        site.config.bridge().setLightIntervalBlocks(0);
        assertEquals(PlacementResult.PLACED, build(site));
        int cells = site.written.size();
        assertTrue(cells > 0);
        assertEquals(cells, site.writes);
        assertEquals(PlacementResult.PLACED, build(site));
        assertEquals(cells, site.writes, "同站重复投影无需覆盖相同木板");
        site.neighborChange = FLOOR;
        assertEquals(PlacementResult.PLACED, build(site));
        assertEquals(cells + 1, site.writes);
        assertTrue(site.written.get(FLOOR).is(Blocks.BIRCH_PLANKS));
        site.headroomReady = false;
        assertEquals(PlacementResult.BLOCKED, build(site));
        assertEquals(cells + 1, site.writes, "净空检查仍在首次写入前生效");
    }

    @Test
    void blockedHeadroomRefusesTheTemplateBeforeWritingDeck() {
        var site = new Site(null);
        site.headroomReady = false;
        assertEquals(PlacementResult.BLOCKED, build(site));
        // 夹具必须到达真桥的清障步骤，不能被前面的模板检查拦下。
        assertFalse(site.cleared.isEmpty());
        assertTrue(site.written.isEmpty());
    }

    private static final class Site implements BridgeSegmentPlannerNew.PlacementAccess {
        private final net.shiroha233.roadweaver.config.ModConfig config =
                net.shiroha233.roadweaver.config.ConfigService.get().snapshot();
        private net.shiroha233.roadweaver.config.ModConfig clearanceConfig;
        // 低桥台保留模板体素，但不能冒充和普通道路齐平的桥面。
        private final BridgeTemplate template = new BridgeTemplate(
                ResourceLocation.parse("roadweaver:test_bridge"), null, null, null) {
            @Override public int getStartLength() { return 4; }
            @Override public int getEndLength() { return 4; }
            @Override public int getDeckLength() { return 4; }
            @Override public int getTotalLength() { return 12; }
            @Override public double voxelMinY() { return fullHeight ? -4 : -2; }
            @Override public int voxelHeight() { return fullHeight ? 8 : 3; }
            @Override public boolean isInVoxelGrid(double x, double y, double z) { return Math.abs(z) <= 1; }
            @Override public BlockState getBlock(double x, double y, double z) {
                blockReads++;
                if (Math.abs(z) > 1) return null;
                if (fullHeight) {
                    // 模拟 height_offset=2 的八层 NBT，覆土上方保留整段通行净空。
                    return switch ((int) Math.floor(y + 4)) {
                        case 0 -> Blocks.BIRCH_PLANKS.defaultBlockState();
                        case 3 -> Blocks.OAK_PLANKS.defaultBlockState();
                        case 7 -> Blocks.SPRUCE_PLANKS.defaultBlockState();
                        default -> null;
                    };
                }
                // 真实模板这一层只占一个体素，不能沿用旧夹具的宽容匹配叠出第二层木板。
                if (voxelFloor) {
                    return x >= 4 && x < 8 && y >= -1 && y < 0 ? Blocks.OAK_PLANKS.defaultBlockState() : null;
                }
                if (fenceEdge && z > 0.5 && x >= 4 && x < 8) {
                    if (Math.abs(y) < 0.1) return Blocks.OAK_FENCE.defaultBlockState();
                    if (Math.abs(y + 1) < 0.1) return Blocks.OAK_SLAB.defaultBlockState().setValue(
                            net.minecraft.world.level.block.SlabBlock.TYPE,
                            net.minecraft.world.level.block.state.properties.SlabType.TOP);
                }
                // 一样的桥台在两侧保留不同体素，才能发现用中心块代替邻块判断的错误。
                if (splitAbutment && x < 4) {
                    if (z <= 0.5 && Math.abs(y + 1) < 0.1) return Blocks.BIRCH_PLANKS.defaultBlockState();
                    if (z > 0.5 && Math.abs(y + 2) < 0.1) return Blocks.OAK_SLAB.defaultBlockState();
                    return null;
                }
                if (lowAbutment && x < 4 && Math.abs(y + 2) < 0.15) return Blocks.OAK_SLAB.defaultBlockState();
                if (!(x >= 4 && x < 8 && Math.abs(y + 1) < 0.1)) return null;
                return asymmetric && z < -0.3 ? Blocks.BIRCH_PLANKS.defaultBlockState()
                        : Blocks.OAK_PLANKS.defaultBlockState();
            }
        };
        private final Map<BlockPos, BlockState> written = new HashMap<>();
        private int writes;
        private BlockPos neighborChange;
        private BlockPos rejectedWrite;
        private final List<BlockPos> cleared = new ArrayList<>();
        private final BlockPos protectedBlock;
        private boolean water;
        private boolean fullHeight;
        private int blockReads;
        private boolean fullBlocks;
        private boolean lowAbutment;
        private boolean splitAbutment;
        private boolean fenceEdge;
        private boolean voxelFloor;
        private int waterReads;
        private boolean headroomReady = true;
        // 横向坐标反号时不能靠同一材质把错误藏过去。
        private boolean asymmetric;
        private int protectedHits;
        private int minBuildY = DECK - 1;
        private int maxBuildY = 320;
        private BlockPos solidGround;

        private Site(BlockPos protectedBlock) { this.protectedBlock = protectedBlock; }
        public net.shiroha233.roadweaver.config.ModConfig config() { return config; }
        public BridgeTemplate template(int seed) { return template; }
        public boolean isOpenWater(BlockPos pos) { waterReads++; return water; }
        public String dimensionId() { return "roadweaver:test"; }
        public boolean isProtected(BlockPos pos, RoadData road) {
            if (!pos.equals(protectedBlock)) return false;
            protectedHits++;
            return true;
        }
        public boolean clearHeadroom(List<BlockPos> surfaceColumns, RoadData road,
                net.shiroha233.roadweaver.config.ModConfig config) {
            clearanceConfig = config;
            cleared.addAll(surfaceColumns);
            return headroomReady;
        }
        // 地面紧贴甲板，不让桥墩或灯光替代模板甲板，从而冒充模板落块。
        public int minBuildHeight() { return minBuildY; }
        public int maxBuildHeight() { return maxBuildY; }
        public BlockState getBlockState(BlockPos pos) {
            return written.getOrDefault(pos, pos.equals(solidGround)
                    ? Blocks.STONE.defaultBlockState() : Blocks.AIR.defaultBlockState());
        }
        public boolean isFullBlock(BlockState state, BlockPos pos) { return fullBlocks; }
        public BlockState updateFromNeighbourShapes(BlockState state, BlockPos pos) {
            return pos.equals(neighborChange) ? Blocks.BIRCH_PLANKS.defaultBlockState() : state;
        }
        public void setBlock(BlockPos pos, BlockState state) {
            if (pos.equals(rejectedWrite)) return;
            writes++;
            written.put(pos, state);
        }
    }
}
