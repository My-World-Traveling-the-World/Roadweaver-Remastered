package net.shiroha233.roadweaver.pathlogic.validation;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.CoordKeys;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathlogic.construction.RoadConstructionVolumePlanner;
import net.shiroha233.roadweaver.pathlogic.structures.FootprintStructureFixture;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateSamplerFixture;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightBackend;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightChunk;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class FinalConstructionFootprintTest {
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

    private static final BlockPos OUTER_COLUMN = new BlockPos(-2, 64, -4);
    private static final RoadConstructionVolumePlanner.Context FLAT =
            new RoadConstructionVolumePlanner.Context(null, (x, z) -> 64, (x, z) -> false, null);

    @Test
    void registeredBarnAllowsLevelAccessButRejectsTheWallInTheActualRoadFootprint() {
        var entry = new BlockPos(15, 64, 8);
        var connection = new StructureConnection(new BlockPos(0, 0, 0), new BlockPos(16, 0, 64));
        var wall = entry.east().above();
        var barn = FootprintStructureFixture.barnEntrance(connection, entry.below(), wall, true);
        var unrelated = FootprintStructureFixture.barnEntrance(connection, entry.below(), wall, false);
        var piece = barn.boxes().iterator().next();
        assertTrue(barn.endpointOwners().contains(piece.owner()));
        assertFalse(unrelated.endpointOwners().contains(piece.owner()));
        var centers = java.util.stream.IntStream.range(0, 20).mapToObj(entry::south).toList();
        var heights = centers.stream().map(BlockPos::getY).toList();
        var segments = new ArrayList<>(centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList());
        long from = CoordKeys.blockXz(connection.from());
        long to = CoordKeys.blockXz(connection.to());
        var narrow = new RoadData(1, 0, List.of(), List.of(), segments, List.of(), heights, from, to);
        assertTrue(FinalRoadStructureValidator.validate(barn, narrow, FLAT).safe());
        assertFalse(FinalRoadStructureValidator.validate(unrelated, narrow, FLAT).safe(),
                "同区块其他结构的道路不能借用谷仓地板");
        segments.set(0, new RoadSegmentPlacement(entry, List.of(entry.west(), entry, entry.east())));
        var wide = new RoadData(3, 0, List.of(), List.of(), segments, List.of(), heights, from, to);
        var rejected = FinalRoadStructureValidator.validate(barn, wide, FLAT);
        assertFalse(rejected.safe());
        assertEquals(0, rejected.collision().segmentIndex());
        assertEquals(piece.owner(), rejected.collision().owner());
        assertSame(piece, barn.findConstructionCollision(entry.getX(), entry.getZ(), 62, 67, 62),
                "桥隧体积触及地板时仍应拒绝");
    }

    @Test
    void gapRechecksReuseSafeQueryGeometryAndKeepCollisionAttribution() {
        var snapshot = FootprintStructureFixture.snapshot(new BlockPos(2, 70, 2));
        var checks = new FinalRoadStructureValidator.VolumeRechecks(snapshot);
        var safe = new RoadConstructionVolumePlanner.ColumnVolume(
                1, RoadConstructionVolumePlanner.Kind.ROAD, 2, 2, 64, 68, 65);
        assertNull(checks.find(safe));
        assertNull(checks.find(safe));
        assertEquals(1, checks.exactChecks());
        assertNull(checks.find(new RoadConstructionVolumePlanner.ColumnVolume(
                2, RoadConstructionVolumePlanner.Kind.TUNNEL, 2, 2, 64, 68, 65)));
        assertEquals(1, checks.exactChecks(), "换站号和普通实体种类不改变同一三维碰撞查询");
        var raised = new RoadConstructionVolumePlanner.ColumnVolume(
                1, RoadConstructionVolumePlanner.Kind.ROAD, 2, 2, 64, 70, 65);
        assertNotNull(checks.find(raised), "改高后的体积必须复检");
        var collision = checks.find(new RoadConstructionVolumePlanner.ColumnVolume(
                3, RoadConstructionVolumePlanner.Kind.TUNNEL, 2, 2, 64, 70, 65));
        assertNotNull(collision, "碰撞结果不能用于跳过后续缺口归因");
        assertEquals(3, collision.segmentIndex());
        assertEquals(RoadConstructionVolumePlanner.Kind.TUNNEL, collision.kind());
        assertNull(checks.find(new RoadConstructionVolumePlanner.ColumnVolume(
                1, RoadConstructionVolumePlanner.Kind.ROAD, 2, 2, 64, 68, 66)));
        assertNull(checks.find(new RoadConstructionVolumePlanner.ColumnVolume(
                2, RoadConstructionVolumePlanner.Kind.TUNNEL_FALLING_CAP, 2, 2, 64, 68, 65)));
        assertEquals(5, checks.exactChecks(), "村口净空和落块扫描语义变化仍需要新查询");
        var later = new FinalRoadStructureValidator.VolumeRechecks(
                FootprintStructureFixture.snapshot(new BlockPos(2, 67, 2)));
        assertNotNull(later.find(safe), "后一次快照不能复用前一次的安全记录");
    }

    @Test
    void localProfileAndShoulderChangesRecheckOnlyNewQueriesAndKeepNewCollisions() {
        var centers = java.util.stream.IntStream.range(0, 31)
                .mapToObj(x -> new BlockPos(x, 64, 0)).toList();
        var original = new RoadData(3, 0, List.of(), List.of(),
                PathPostProcessor.rasterizeStations(centers, 3), List.of(),
                centers.stream().map(BlockPos::getY).toList(), RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
        var snapshot = FootprintStructureFixture.snapshot(new BlockPos(15, 65, 2));
        var retained = new FinalRoadStructureValidator.VolumeRechecks(snapshot, FLAT);
        assertTrue(RoadConstructionVolumePlanner.visit(original, FLAT, volume -> {
            if (FinalRoadStructureValidator.isRoadBodyVolume(volume.kind())) {
                assertNull(retained.find(volume));
            }
            return true;
        }));
        int originalQueries = retained.exactChecks();

        var moved = new ArrayList<>(centers);
        moved.set(15, new BlockPos(15, 65, 1));
        var repaired = new RoadData(3, 0, List.of(), List.of(),
                PathPostProcessor.rasterizeStations(moved, 3), List.of(),
                moved.stream().map(BlockPos::getY).toList(), RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
        var fresh = new FinalRoadStructureValidator.VolumeRechecks(snapshot, FLAT);
        var collisions = new ArrayList<FinalRoadStructureValidator.Collision>();
        assertTrue(RoadConstructionVolumePlanner.visit(repaired, FLAT, volume -> {
            if (!FinalRoadStructureValidator.isRoadBodyVolume(volume.kind())) return true;
            var expected = fresh.find(volume);
            var actual = retained.find(volume);
            assertEquals(expected, actual, "局部改高或移线后逐体积结果须与全新复验一致");
            if (actual != null) collisions.add(actual);
            return true;
        }));
        int addedQueries = retained.exactChecks() - originalQueries;
        assertTrue(addedQueries > 0, "改变的高程和新增路肩必须重新查询");
        assertTrue(addedQueries < fresh.exactChecks(), "未变路段继续复用已有安全证据");
        assertFalse(collisions.isEmpty(), "新增路肩触及的建筑不能被旧路线的安全结果遮蔽");
        assertTrue(collisions.stream().anyMatch(hit -> hit.segmentIndex() == 15));
    }

    @Test
    void distantOrdinaryRoadSkipsTerrainButAnOuterColumnStillProtectsItsActualHeight() {
        var centers = java.util.stream.IntStream.range(0, 5)
                .mapToObj(x -> new BlockPos(x, 64, 0)).toList();
        var road = new RoadData(5, 1, List.of(), List.of(), PathPostProcessor.rasterizeStations(centers, 5),
                List.of(), Collections.nCopies(5, 64), RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
        var noRead = new RoadConstructionVolumePlanner.Context(null,
                (x, z) -> { throw new AssertionError("整幅与建筑不相交时无需读取原始列"); },
                (x, z) -> false, null);
        assertTrue(FinalRoadStructureValidator.validate(
                FootprintStructureFixture.snapshot(new BlockPos(200, 65, 200)), road, noRead).safe());
        assertFalse(FinalRoadStructureValidator.validate(
                FootprintStructureFixture.snapshot(new BlockPos(2, 65, 2)), road, FLAT).safe(),
                "中心线旁的整幅施工仍须保护");
        assertTrue(FinalRoadStructureValidator.validate(
                FootprintStructureFixture.snapshot(new BlockPos(2, 180, 2)), road, FLAT).safe(),
                "同列高空建筑不能按全高度挡住地面路");
    }

    @Test
    void rebuildingAnEndpointShoulderCannotPutTheWallBackIntoTheRoad() {
        var snapshot = FootprintStructureFixture.fortEntrance();
        var entry = new BlockPos(1862, 171, 403);
        var centers = java.util.stream.IntStream.range(0, 12).mapToObj(entry::north).toList();
        var terrain = new RoadConstructionVolumePlanner.Context(null, (x, z) -> 171, (x, z) -> false, null);
        for (int width : List.of(3, 5)) {
            var road = new RoadData(width, 1, List.of(), List.of(), PathPostProcessor.rasterizeStations(centers, width),
                    List.of(), centers.stream().map(BlockPos::getY).toList(), RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
            var result = FinalRoadStructureValidator.validate(snapshot, road, terrain);
            assertEquals(width == 3, result.safe());
            if (width == 5) {
                assertEquals(0, result.collision().segmentIndex());
                assertEquals(405, result.collision().position().getZ());
                var fitted = FinalRoadStructureValidator.fitOrdinaryShoulders(snapshot, road, terrain);
                assertTrue(FinalRoadStructureValidator.validate(snapshot, fitted, terrain).safe());
                assertFalse(fitted.hasProtectedGap());
                assertEquals(centers, fitted.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList());
                assertEquals(road.targetY(), fitted.targetY());
            }
        }
    }

    @Test
    void aFixedEntranceRemainsProtectedWhileTheNextIndependentWallGetsARetry() {
        var centers = java.util.stream.IntStream.range(0, 12).mapToObj(x -> new BlockPos(x, 64, 0)).toList();
        var road = new RoadData(1, 0, List.of(), List.of(), PathPostProcessor.rasterizeStations(centers, 1),
                List.of(), Collections.nCopies(12, 64), 1, 2);
        var buildings = FootprintStructureFixture.buildings(List.of(centers.get(0), centers.get(1), centers.get(7)));
        assertEquals(0, FinalRoadStructureValidator.validate(buildings, road, FLAT).collision().segmentIndex());
        assertEquals(7, FinalRoadStructureValidator.validate(buildings, road, FLAT, null, true).collision().segmentIndex());
        var prefix = FootprintStructureFixture.buildings(List.of(centers.get(0), centers.get(1)));
        assertEquals(0, FinalRoadStructureValidator.validate(prefix, road, FLAT, null, true).collision().segmentIndex());
    }

    @Test
    void unrepairableBuildingCannotHideAnIndependentCollisionOrAuthorizeConstruction() {
        var centers = java.util.stream.IntStream.range(0, 12).mapToObj(x -> new BlockPos(x, 64, 0)).toList();
        var road = new RoadData(1, 0, List.of(), List.of(), PathPostProcessor.rasterizeStations(centers, 1),
                List.of(), Collections.nCopies(12, 64), 1, 2);
        var buildings = FootprintStructureFixture.buildings(List.of(centers.get(3), centers.get(8)));
        var first = FinalRoadStructureValidator.validate(buildings, road, FLAT, null, true).collision();
        assertEquals(3, first.segmentIndex());
        var second = FinalRoadStructureValidator.validate(buildings, road, FLAT, null, true,
                java.util.Set.of(first.componentBox())).collision();
        assertEquals(8, second.segmentIndex());
        var remaining = FinalRoadStructureValidator.validate(buildings, road, FLAT, null, true,
                java.util.Set.of(first.componentBox(), second.componentBox()));
        assertFalse(remaining.safe());
        assertEquals(first, remaining.collision());
    }

    @Test
    void failedDetourCanShiftOrdinaryPavementWithoutExposingTheBuilding() {
        var centers = java.util.stream.IntStream.range(0, 12).mapToObj(x -> new BlockPos(x, 64, 0)).toList();
        var stations = centers.stream().map(c -> new RoadSegmentPlacement(c,
                java.util.stream.IntStream.rangeClosed(-2, 2).mapToObj(c::south).toList())).toList();
        var road = new RoadData(5, 0, List.of(), List.of(), stations, List.of(), Collections.nCopies(12, 64), 1, 2);
        var center = centers.get(4);
        var building = FootprintStructureFixture.snapshot(center.south());
        var result = FinalRoadStructureValidator.retainConstructionGaps(building, road, FLAT);
        assertFalse(result.hasProtectedGap());
        assertEquals(List.of(center.north(2), center.north(), center), result.roadSegmentList().get(4).positions());
        assertTrue(FinalRoadStructureValidator.validate(building, result, FLAT).safe());
        var blocked = FinalRoadStructureValidator.retainConstructionGaps(
                FootprintStructureFixture.buildings(List.of(center.south(), center)), road, FLAT);
        assertTrue(blocked.hasProtectedGap());
    }

    @Test
    void aSevenWideShoulderCannotLeaveAnIsolatedColumnBeyondTheWall() {
        var middle = new BlockPos(4, 64, 0);
        var snapshot = FootprintStructureFixture.snapshot(middle.south(2));
        var centers = java.util.stream.IntStream.range(0, 12).mapToObj(x -> new BlockPos(x, 64, 0)).toList();
        var segments = centers.stream().map(c -> new RoadSegmentPlacement(c,
                java.util.stream.IntStream.rangeClosed(-3, 3).mapToObj(c::south).toList())).toList();
        var road = new RoadData(7, 0, List.of(), List.of(), segments, List.of(), Collections.nCopies(12, 64), 1, 2);
        var fitted = FinalRoadStructureValidator.fitOrdinaryShoulders(snapshot, road, FLAT);
        assertEquals(List.of(middle.north(3), middle.north(2), middle.north(), middle, middle.south()),
                fitted.roadSegmentList().get(4).positions());
        assertTrue(FinalRoadStructureValidator.validate(snapshot, fitted, FLAT).safe());
        assertSame(road, FinalRoadStructureValidator.fitOrdinaryShoulders(
                FootprintStructureFixture.snapshot(middle.south()), road, FLAT));
    }

    @Test
    void legacyAndDpBothRejectAFullWidthConstructionConflict() {
        System.clearProperty("roadweaver.profileSolver");
        var road = sharedWholeStepApproach(List.of());
        assertTrue(RoadDataValidator.validateFinalRoad(road).valid());
        assertEquals("full-width-clearance-conflict", RoadDataValidator.validateForPublication(road).reason());
        System.setProperty("roadweaver.profileSolver", "dp");
        assertEquals("full-width-clearance-conflict", RoadDataValidator.validateForPublication(road).reason());
    }

    @Test
    void continuousCentersDoNotAuthorizeClearingAnotherStationsPavement() {
        var road = sharedWholeStepApproach(List.of());
        assertTrue(RoadDataValidator.validateFinalRoad(road).valid(), "中心坡及具体整格标记应先通过原高度校验");
        var clash = RoadDataValidator.findFootprintClash(road, List.of(), i -> false);
        assertNotNull(clash);
        assertEquals(0, clash.earlier());
        assertEquals(3, clash.later());
        var witness = clash.pavementConflict();
        assertNotNull(witness, "拒绝必须有真实铺面进入低站净空的三维见证");
        assertEquals(0, witness.pavedStation());
        assertEquals(3, witness.clearingStation());
        assertEquals(new BlockPos(1348, 302, 1746), witness.pavement());
        assertEquals(300, witness.clearanceMinY());
        assertEquals(300L + ConfigService.get().roadClearHeight() - 1, witness.clearanceMaxY());
        assertEquals("full-width-clearance-conflict", RoadDataValidator.validateForPublication(road).reason());
    }

    @Test
    void rebuildingAChangedColumnRechecksItsExistingPavementConflict() {
        var road = sharedWholeStepApproach(List.of());
        assertNull(RoadDataValidator.findFootprintClash(road, road.roadSegmentList(), i -> false));
        assertNotNull(RoadDataValidator.findFootprintClash(road, road.roadSegmentList(), i -> i == 3),
                "同中心改高的列必须重新进入施工体积验收");
    }

    @Test
    void localScanIncludesTheOtherLegWhenOnlyOuterTunnelWallsMeet() {
        var centers = List.of(new BlockPos(0, 64, 0), new BlockPos(6, 64, 0), new BlockPos(12, 64, 0),
                new BlockPos(12, 65, 3), new BlockPos(12, 66, 6), new BlockPos(6, 67, 6), new BlockPos(0, 67, 6));
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (var center : centers) stations.add(new RoadSegmentPlacement(center, List.of(center)));
        // 两端中心列已经裁给其它道路，剩余路肩间隔四格，只有最外侧的衬墙共列。
        stations.set(0, new RoadSegmentPlacement(centers.getFirst(), List.of(centers.getFirst().south())));
        stations.set(6, new RoadSegmentPlacement(centers.getLast(), List.of(centers.getLast().north())));
        var tunnel = new RoadSpan(centers.getFirst(), centers.getLast(), SpanType.TUNNEL);
        var heights = centers.stream().map(BlockPos::getY).toList();
        var road = new RoadData(3, 0, List.of(), List.of(), stations, List.of(tunnel), heights,
                RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
        var full = RoadDataValidator.findFootprintClash(road, List.of(), i -> false);
        assertNotNull(full);
        assertEquals(0, full.earlier());
        assertEquals(6, full.later());
        assertEquals(new BlockPos(0, 67, 3), full.column());
        assertEquals(full, RoadDataValidator.findFootprintClash(road, stations, i -> i == 0));
        assertEquals(full, RoadDataValidator.findFootprintClash(road, stations, i -> i == 6));
        assertNull(RoadDataValidator.findFootprintClash(road, stations, i -> i == 3));
        stations.set(6, new RoadSegmentPlacement(centers.getLast(), stations.getLast().positions(), false, 1));
        var open = new RoadData(3, 0, List.of(), List.of(), stations, List.of(tunnel), heights,
                RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
        assertNull(RoadDataValidator.findFootprintClash(open, stations, i -> i == 0),
                "单侧开洞撤去衬墙后，粗筛命中不能阻止通行");
    }

    @Test
    void aGapExcludesItsOwnPavementWithoutHidingAnotherSharedColumn() {
        var road = sharedWholeStepApproach(List.of());
        var first = road.roadSegmentList().getFirst().middlePos();
        assertNull(RoadDataValidator.findFootprintClash(sharedWholeStepApproach(
                List.of(new RoadSpan(first, first, SpanType.PROTECTED_GAP))), List.of(), i -> false));
        var elsewhere = road.roadSegmentList().get(2).middlePos();
        assertNotNull(RoadDataValidator.findFootprintClash(sharedWholeStepApproach(
                List.of(new RoadSpan(elsewhere, elsewhere, SpanType.PROTECTED_GAP))), List.of(), i -> false),
                "其它站留缺口不能豁免仍会互挖的两站");
    }

    @Test
    void ordinaryHalfStepStraightDiagonalAndBendingRoadsRetainTheirSharedColumns() {
        for (int shape = 0; shape < 4; shape++) {
            var centers = new ArrayList<BlockPos>();
            for (int i = 0; i < 33; i++) {
                int z = switch (shape) {
                    case 0 -> 0;
                    case 1 -> i;
                    case 2 -> i / 4;
                    default -> (int) Math.round(4 * Math.sin(i / 12.0));
                };
                centers.add(new BlockPos(i, 100 + i / 2, z));
            }
            var road = new RoadData(5, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                    List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()), PathPostProcessor.rasterizeStations(centers, 5),
                    List.of(), centers.stream().map(BlockPos::getY).toList(), 30601, 30602);
            assertTrue(RoadDataValidator.validateForPublication(road).valid(), "普通半格坡仍须可发布 shape=" + shape);
        }
    }

    private static RoadData sharedWholeStepApproach(List<RoadSpan> spans) {
        // E17 原23..27的中心与冲突列，只留足以独立触发问题的完整站序，材料由实际纯铺面解析。
        var centers = List.of(new BlockPos(1349, 303, 1748), new BlockPos(1350, 302, 1748),
                new BlockPos(1350, 301, 1747), new BlockPos(1350, 300, 1746), new BlockPos(1350, 299, 1745));
        var stations = new ArrayList<RoadSegmentPlacement>();
        var shared = new BlockPos(1348, 0, 1746);
        for (int i = 0; i < centers.size(); i++) {
            var center = centers.get(i);
            stations.add(new RoadSegmentPlacement(center,
                    i == 0 || i == 3 ? List.of(center, shared) : List.of(center), true));
        }
        return new RoadData(5, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()), stations, spans,
                centers.stream().map(BlockPos::getY).toList(), 30611, 30612);
    }

    @Test
    void constructionEnvelopeIncludesTheRaisedDiagonalSideColumn() {
        var mouth = new BlockPos(100, 68, 100);
        var centers = List.of(mouth.offset(2, 0, -2), mouth, mouth.offset(-2, -2, 2),
                mouth.offset(-4, -4, 4), mouth.offset(-2, -4, 6), mouth.offset(0, -5, 8));
        var road = new RoadData(5, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()), PathPostProcessor.rasterizeStations(centers, 5),
                List.of(), centers.stream().map(BlockPos::getY).toList(), 1L, 2L);
        // 低站的斜坡第一列升高一格，头顶校验也必须跟着上移一格。
        var side = mouth.offset(-2, -1, 0);
        var height = new ArrayList<RoadConstructionVolumePlanner.ColumnVolume>();
        assertTrue(RoadConstructionVolumePlanner.visit(road, FLAT, volume -> {
            if (volume.kind() == RoadConstructionVolumePlanner.Kind.ROAD
                    && volume.x() == side.getX() && volume.z() == side.getZ()) height.add(volume);
            return true;
        }));
        assertEquals(1, height.size(), "须验证参与施工的真实归属列");
        assertEquals(2, height.getFirst().segmentIndex(), "高出低站一格的侧列必须仍归低站");
        assertEquals(side.getY() + FLAT.config().roadClearHeight() - 1, height.getFirst().maxY());
    }

    @Test
    void structureAtOuterColumnIsRejectedUnlessStationIsAnExplicitGap() {
        var road = footprint(null);
        var snapshot = FootprintStructureFixture.snapshot(OUTER_COLUMN);
        var rejected = FinalRoadStructureValidator.validate(snapshot, road, FLAT);
        assertFalse(rejected.safe());
        assertEquals("protected-structure-intersection", rejected.reason());
        assertEquals(RoadConstructionVolumePlanner.Kind.ROAD, rejected.collision().kind());
        assertEquals(2, rejected.collision().segmentIndex());
        assertEquals(OUTER_COLUMN.getX(), rejected.collision().position().getX());
        assertEquals(OUTER_COLUMN.getZ(), rejected.collision().position().getZ());
        assertTrue(FinalRoadStructureValidator.validate(snapshot, footprint(SpanType.PROTECTED_GAP), FLAT).safe());
        assertTrue(FinalRoadStructureValidator.validate(snapshot, footprint(SpanType.NETWORK_REUSE), FLAT).safe(),
                "共用路段不再由此道路写入");
    }

    @Test
    void aConfirmedSideCollisionLeavesOnlyOneUnbuiltStation() {
        var road = footprint(null);
        var snapshot = FootprintStructureFixture.snapshot(OUTER_COLUMN);
        assertFalse(FinalRoadStructureValidator.validate(snapshot, road, FLAT).safe());
        var repaired = FinalRoadStructureValidator.retainConstructionGaps(snapshot, road, FLAT);
        assertNotNull(repaired, "确有占地碰撞，不应丢掉两侧的合法路面");
        var center = road.roadSegmentList().get(2).middlePos();
        assertEquals(List.of(new RoadSpan(center, center, SpanType.PROTECTED_GAP, "building-protection")), repaired.spans());
        assertEquals(road.targetY(), repaired.targetY());
        var writtenStations = new java.util.TreeSet<Integer>();
        assertTrue(RoadConstructionVolumePlanner.visit(repaired, FLAT, volume -> {
            if (volume.kind() == RoadConstructionVolumePlanner.Kind.ROAD) writtenStations.add(volume.segmentIndex());
            return true;
        }));
        assertEquals(java.util.Set.of(0, 1, 3, 4), writtenStations);
        assertTrue(FinalRoadStructureValidator.validate(snapshot, repaired, FLAT).safe());
        assertSame(road, FinalRoadStructureValidator.retainConstructionGaps(FootprintStructureFixture.snapshot(null), road, FLAT));
        var end = road.roadSegmentList().getFirst().middlePos();
        assertFalse(FinalRoadStructureValidator.validate(FootprintStructureFixture.snapshot(end), road, FLAT).safe());
        var endpointGap = FinalRoadStructureValidator.retainConstructionGaps(
                FootprintStructureFixture.snapshot(end), road, FLAT);
        assertNotNull(endpointGap, "入口碰撞可以停铺该站，其余合法路面仍应保留");
        assertTrue(FinalRoadStructureValidator.validate(
                FootprintStructureFixture.snapshot(end), endpointGap, FLAT).safe());
    }

    @Test
    void adjacentBuildingCollisionsLeaveOneGap() {
        var road = footprint(null);
        var second = road.roadSegmentList().get(3).middlePos();
        var snapshot = FootprintStructureFixture.buildings(List.of(OUTER_COLUMN, second));
        var candidate = FinalRoadStructureValidator.retainConstructionGaps(snapshot, road, FLAT);
        assertNotNull(candidate);
        var first = road.roadSegmentList().get(2).middlePos();
        assertEquals(List.of(new RoadSpan(first, second, SpanType.PROTECTED_GAP, "building-protection")), candidate.spans());
        assertTrue(FinalRoadStructureValidator.validate(snapshot, candidate, FLAT).safe());
    }

    @Test
    void ordinaryEndpointAndBridgeCollisionsCanBeRetainedInOneRoad() {
        var centers = java.util.stream.IntStream.range(0, 100).mapToObj(i -> new BlockPos(i, 64, 0)).toList();
        var stations = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
        var bridge = new RoadSpan(centers.get(20), centers.get(30), SpanType.BRIDGE);
        var road = new RoadData(1, 0, List.of(), List.of(), stations, List.of(bridge),
                java.util.Collections.nCopies(100, 64), RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
        var snapshot = FootprintStructureFixture.buildings(List.of(centers.getFirst(), centers.get(25).below()));
        var candidate = FinalRoadStructureValidator.retainConstructionGaps(snapshot, road, FLAT);
        assertNotNull(candidate, "两类可局部停铺的碰撞不应互相阻止整稿恢复");
        var masks = net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks.of(candidate, 0);
        assertTrue(masks.protectedGapAt(0));
        assertTrue(masks.protectedGapAt(25));
        assertFalse(masks.protectedGapAt(60));
        assertEquals(road.targetY(), candidate.targetY());
        assertTrue(candidate.spans().contains(bridge));
        assertTrue(FinalRoadStructureValidator.validate(snapshot, candidate, FLAT).safe());
    }

    @Test
    void aWetTunnelCanCloseWhileAnUnrelatedEndpointBuildingBecomesALocalGap() {
        var centers = java.util.stream.IntStream.range(0, 60).mapToObj(x -> new BlockPos(x, 64, 0)).toList();
        var stations = new ArrayList<>(PathPostProcessor.rasterizeStations(centers, 5));
        for (int i = 21; i < 40; i++) {
            var station = stations.get(i);
            stations.set(i, new RoadSegmentPlacement(station.middlePos(), station.positions(), false, 1));
        }
        var shelf = new RoadData(5, 0, List.of(), List.of(), stations,
                List.of(new RoadSpan(centers.get(20), centers.get(40), SpanType.TUNNEL)),
                Collections.nCopies(60, 64), 121L, 122L);
        java.util.function.ToIntFunction<BlockPos> ground = column -> {
            if (column.getX() < 20 || column.getX() > 40) return 64;
            return column.getZ() <= -3 ? 66 : column.getZ() < 0 ? 64 : 55;
        };
        assertEquals(1, shelf.roadSegmentList().get(30).openTunnelSide());
        var wet = new BlockPos(30, 65, -3);
        var context = new RoadConstructionVolumePlanner.Context(null,
                (x, z) -> ground.applyAsInt(new BlockPos(x, 0, z)),
                (x, z) -> ground.applyAsInt(new BlockPos(x, 0, z)),
                (x, z) -> false, null, null, null,
                position -> position.equals(wet) ? Blocks.WATER.defaultBlockState() : Blocks.STONE.defaultBlockState());
        var snapshot = FootprintStructureFixture.buildings(List.of(centers.getFirst()));
        var accepted = new java.util.concurrent.atomic.AtomicReference<RoadData>();
        var closed = net.shiroha233.roadweaver.pathlogic.tunnel.HalfOpenTunnelRecovery.recover(
                shelf, context, candidate -> {
                    var complete = FinalRoadStructureValidator.retainConstructionGaps(
                            snapshot, candidate, context);
                    if (complete == null || !RoadConstructionVolumePlanner.visit(complete, context, volume -> true))
                        return false;
                    accepted.set(complete);
                    return true;
                });
        assertNotSame(shelf, closed, "端点建筑不能阻止另一处隐水断面闭洞");
        var result = accepted.get();
        assertNotNull(result);
        assertEquals(0, result.roadSegmentList().get(30).openTunnelSide());
        assertTrue(net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks.of(result, 0).protectedGapAt(0));
        assertTrue(FinalRoadStructureValidator.validate(snapshot, result, context).safe());
        assertTrue(RoadConstructionVolumePlanner.visit(result, context, volume -> true));
    }

    @Test
    void observesTreeReservationAtFinalOuterColumnWithoutChangingTheRoadDecision() {
        var snapshot = FootprintStructureFixture.snapshot(null);
        var lookup = (FinalRoadStructureValidator.ReservationLookup)
                (x, z) -> x == OUTER_COLUMN.getX() && z == OUTER_COLUMN.getZ();
        var hit = new FinalRoadStructureValidator.FootprintAudit(lookup);
        var unchanged = FinalRoadStructureValidator.validate(snapshot, footprint(null), FLAT, hit);
        assertTrue(unchanged.safe(), "影子核查不能自行改变规划成功或失败");
        assertNotNull(hit.firstHit());
        assertEquals(2, hit.firstHit().segmentIndex());
        assertEquals(OUTER_COLUMN.getZ(), hit.firstHit().z());
        for (SpanType exempt : List.of(SpanType.PROTECTED_GAP, SpanType.NETWORK_REUSE)) {
            var skipped = new FinalRoadStructureValidator.FootprintAudit(lookup);
            assertTrue(FinalRoadStructureValidator.validate(snapshot, footprint(exempt), FLAT, skipped).safe());
            assertNull(skipped.firstHit());
        }
    }

    @Test
    void templateHeadroomUsesTheCurvedDeckAndTheBridgeHeight() {
        var road = curvedBridge(0);
        var cfg = new ModConfig();
        cfg.roadAppearance().setRoadClearHeight(4);
        cfg.bridge().setClearHeight(8);
        var context = templateBridge(cfg, false);
        var obstruction = new BlockPos(64, 71, 5);
        var snapshot = FootprintStructureFixture.snapshot(obstruction);
        var blocked = FinalRoadStructureValidator.validate(snapshot, road, context);
        assertFalse(blocked.safe());
        assertNotNull(blocked.collision());
        assertEquals(RoadConstructionVolumePlanner.Kind.BRIDGE_HEADROOM, blocked.collision().kind());
        assertEquals(64, blocked.collision().minY());
        assertEquals(71, blocked.collision().maxY());
        assertTrue(FinalRoadStructureValidator.validate(
                FootprintStructureFixture.snapshot(obstruction.atY(72)), road, context).safe());
        assertTrue(FinalRoadStructureValidator.validate(
                FootprintStructureFixture.snapshot(new BlockPos(64, 71, 0)), road, context).safe());
        // 整坡开关只影响额外施工，不能让保护终验漏掉必需的净空。
        cfg.roadAppearance().setForcedClearProtected(false);
        assertFalse(FinalRoadStructureValidator.validate(snapshot, road, context).safe());
        assertFalse(FinalRoadStructureValidator.validate(
                FootprintStructureFixture.snapshot(obstruction.atY(63)), road, context).safe());
    }

    @Test
    void fallingCapsFollowTheBuilderThatOwnsEachDeckColumn() {
        var road = curvedBridge(11);
        var cfg = new ModConfig();
        cfg.bridge().setClearHeight(8);
        var nearest = new BlockPos(64, 72, 15);
        var sand = Blocks.SAND.defaultBlockState();
        var context = templateBridge(cfg, true);
        var blocked = FinalRoadStructureValidator.validate(
                FootprintStructureFixture.snapshot(nearest, sand), road, context);
        assertFalse(blocked.safe());
        assertNotNull(blocked.collision());
        assertEquals(RoadConstructionVolumePlanner.Kind.BRIDGE_FALLING_CAP, blocked.collision().kind());
        assertEquals(72, blocked.collision().minY());
        var neighboring = FinalRoadStructureValidator.validate(
                FootprintStructureFixture.snapshot(nearest.south(), sand), road, context);
        assertFalse(neighboring.safe(), "邻块由程序桥补足甲板，仍然需要检查它净空上方的落沙");
        assertEquals(RoadConstructionVolumePlanner.Kind.BRIDGE_FALLING_CAP, neighboring.collision().kind());
        assertTrue(FinalRoadStructureValidator.validate(
                FootprintStructureFixture.snapshot(nearest.south(3), sand), road, context).safe());
    }

    @Test
    void portalProtectsTheActualExcavationAndOnlyRemovableBlocksAboveIt() {
        var centers = java.util.stream.IntStream.range(0, 9).mapToObj(x -> new BlockPos(x, 64, 0)).toList();
        var tunnel = new RoadSpan(centers.getFirst(), centers.getLast(), SpanType.TUNNEL);
        var road = new RoadData(3, 0, List.of(), List.of(), PathPostProcessor.rasterizeStations(centers, 3),
                List.of(tunnel), Collections.nCopies(9, 64), 1, 2);
        var columns = new ArrayList<RoadConstructionVolumePlanner.ColumnVolume>();
        assertTrue(RoadConstructionVolumePlanner.visit(road, FLAT, volume -> columns.add(volume)));
        var portal = columns.stream().filter(volume -> volume.kind() == RoadConstructionVolumePlanner.Kind.TUNNEL_PORTAL
                && volume.x() == 0 && volume.z() == 0).findFirst().orElseThrow();
        var ceiling = new BlockPos(0, portal.maxY(), 0);
        var blocked = FinalRoadStructureValidator.validate(FootprintStructureFixture.snapshot(ceiling), road, FLAT);
        assertFalse(blocked.safe(), "洞口开挖到达建筑时仍须绕行");
        assertEquals(RoadConstructionVolumePlanner.Kind.TUNNEL_PORTAL, blocked.collision().kind());
        // 1056 的塔基比落块探测起点高七格，探测范围经过塔基不代表会凿掉塔基。
        assertTrue(FinalRoadStructureValidator.validate(
                FootprintStructureFixture.snapshot(ceiling.above(8)), road, FLAT).safe());
        var falling = FinalRoadStructureValidator.validate(
                FootprintStructureFixture.snapshot(ceiling.above(), Blocks.SAND.defaultBlockState()), road, FLAT);
        assertFalse(falling.safe());
        assertEquals(RoadConstructionVolumePlanner.Kind.TUNNEL_FALLING_CAP, falling.collision().kind());
    }

    @Test
    void protectedOptionalBridgeSideDoesNotRejectTheDeck() {
        var road = bridge(0, 24);
        var cfg = new ModConfig();
        cfg.roadAppearance().setForcedClearProtected(true);
        cfg.bridge().setSideClear(2);
        cfg.bridge().setPierMaxHeight(0);
        var context = new RoadConstructionVolumePlanner.Context(cfg, (x, z) -> 64, (x, z) -> false, null);
        assertTrue(FinalRoadStructureValidator.validate(FootprintStructureFixture.snapshot(
                new BlockPos(10, 64, 2)), road, context).safe(), "桥侧保护不能阻止净空合格的桥面");
        assertFalse(FinalRoadStructureValidator.validate(FootprintStructureFixture.snapshot(
                new BlockPos(10, 64, 1)), road, context).safe(), "甲板上的必需净空继续保护");
    }

    @Test
    void proceduralBridgeValidatesItsOwnHeadroomAndFallingCap() {
        var road = bridge(0, 24);
        var cfg = new ModConfig();
        cfg.roadAppearance().setRoadClearHeight(4);
        cfg.bridge().setClearHeight(8);
        var context = new RoadConstructionVolumePlanner.Context(cfg, (x, z) -> 64, (x, z) -> false, null);
        var top = new BlockPos(10, 71, 0);
        var blocked = FinalRoadStructureValidator.validate(FootprintStructureFixture.snapshot(top), road, context);
        assertFalse(blocked.safe());
        assertEquals(RoadConstructionVolumePlanner.Kind.BRIDGE_DECK, blocked.collision().kind());
        assertEquals(71, blocked.collision().maxY());
        // 净空外的实心块可以保留，沙砾则要按紧邻净空的落块规则检查。
        assertTrue(FinalRoadStructureValidator.validate(
                FootprintStructureFixture.snapshot(top.above()), road, context).safe());
        var falling = FinalRoadStructureValidator.validate(
                FootprintStructureFixture.snapshot(top.above(), Blocks.SAND.defaultBlockState()), road, context);
        assertFalse(falling.safe());
        assertEquals(RoadConstructionVolumePlanner.Kind.BRIDGE_FALLING_CAP, falling.collision().kind());
        assertEquals(72, falling.collision().minY());
    }

    @Test
    void aTemplateInTheCenterChunkDoesNotHideTheNeighborDeckInValidation() {
        var road = bridge(15, 24);
        var cfg = new ModConfig();
        var context = templateBridge(cfg, false);
        // 桥中心在 Z=15 的块内，Z=16 的一格仍由邻块程序施工。
        var neighborDeck = new BlockPos(11, 63, 16);
        var result = FinalRoadStructureValidator.validate(
                FootprintStructureFixture.snapshot(neighborDeck), road, context);
        assertFalse(result.safe(), "不能用中心块的模板遮盖邻块甲板的真实冲突");
        assertEquals(RoadConstructionVolumePlanner.Kind.BRIDGE_DECK, result.collision().kind());
    }

    @Test
    void optionalTemplatePierReportsProtectionWithoutRejectingTheDeck() {
        var road = bridge(0, 24);
        var cfg = new ModConfig();
        cfg.bridge().setPierInterval(8);
        cfg.bridge().setPierMaxHeight(4);
        var context = templateBridge(cfg, false);
        var pierHazard = new BlockPos(4, 60, 0);
        var audit = new FinalRoadStructureValidator.FootprintAudit((x, z) -> false);
        // 桥下保护块处于独立墩探深内，但在甲板和步行净空外。
        assertTrue(FinalRoadStructureValidator.validate(
                FootprintStructureFixture.snapshot(pierHazard), road, context, audit).safe());
        var hit = audit.firstProtectedTemplatePier();
        assertNotNull(hit);
        assertEquals(new BlockPos(4, 59, 0), hit.position());
        assertEquals(62, hit.maxY());
        var volumes = new ArrayList<RoadConstructionVolumePlanner.ColumnVolume>();
        assertTrue(RoadConstructionVolumePlanner.visit(road, context, volume -> true, volumes::add));
        assertEquals(3, volumes.size(), "同区块的相邻桥站不能重复扫描同一根支撑");
        assertEquals(java.util.Set.of(4, 12, 20),
                volumes.stream().map(RoadConstructionVolumePlanner.ColumnVolume::x)
                        .collect(java.util.stream.Collectors.toSet()));
    }

    @Test
    void optionalProceduralPierStopsAtProtectionWithoutRejectingTheDeck() {
        var road = bridge(0, 24);
        var cfg = new ModConfig();
        cfg.bridge().setPierInterval(3);
        cfg.bridge().setPierMaxHeight(4);
        var context = new RoadConstructionVolumePlanner.Context(cfg, (x, z) -> 0, (x, z) -> false, null);
        var audit = new FinalRoadStructureValidator.FootprintAudit((x, z) -> false);
        var hazard = new BlockPos(1, 60, 0);
        assertTrue(FinalRoadStructureValidator.validate(
                FootprintStructureFixture.snapshot(hazard), road, context, audit).safe());
        assertNotNull(audit.firstProtectedTemplatePier());
        assertEquals(RoadConstructionVolumePlanner.Kind.BRIDGE_PIER, audit.firstProtectedTemplatePier().kind());
        assertFalse(FinalRoadStructureValidator.validate(
                FootprintStructureFixture.snapshot(new BlockPos(0, 63, 0)), road, context).safe());
    }

    @Test
    void optionalShortBridgeSupportCannotCreateAProtectionGap() {
        var base = bridge(0, 24);
        var segments = base.roadSegmentList().stream().map(station -> {
            var center = station.middlePos();
            return new RoadSegmentPlacement(center, java.util.stream.IntStream.rangeClosed(-3, 3)
                    .mapToObj(center::south).toList());
        }).toList();
        var road = new RoadData(7, 0, List.of(), List.of(), segments, base.spans(), base.targetY(),
                RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
        var context = new RoadConstructionVolumePlanner.Context(new ModConfig(), (x, z) -> 0, (x, z) -> false, null);
        var hazard = new BlockPos(1, 60, -2);
        var volumes = new ArrayList<RoadConstructionVolumePlanner.ColumnVolume>();
        assertTrue(RoadConstructionVolumePlanner.visit(road, context, volume -> { volumes.add(volume); return true; }));
        assertTrue(volumes.stream().anyMatch(volume -> volume.kind() == RoadConstructionVolumePlanner.Kind.BRIDGE_SUPPORT
                && volume.x() == hazard.getX() && volume.z() == hazard.getZ()
                && volume.minY() <= hazard.getY() && volume.maxY() >= hazard.getY()));
        assertTrue(FinalRoadStructureValidator.validate(FootprintStructureFixture.snapshot(hazard), road, context).safe());
    }

    private static RoadConstructionVolumePlanner.Context templateBridge(ModConfig cfg, boolean onlyNorthColumn) {
        return new RoadConstructionVolumePlanner.Context(cfg, (x, z) -> 64, (x, z) -> false, station -> {
            var center = station.line().mapRoadPosition(station.middle()).atY(station.deckY() - 1);
            // 假模板只写实体甲板，让上方的冲突必须经由真实净空规划发现。
            var block = onlyNorthColumn ? center.north() : center;
            return new RoadConstructionVolumePlanner.TemplateBridgePlan(List.of(block), true);
        });
    }

    private static RoadData curvedBridge(int z) {
        return bridge(z, 128);
    }

    private static RoadData bridge(int z, int endX) {
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int x = -2; x <= endX + 2; x++) {
            var center = new BlockPos(x, 64, z);
            stations.add(new RoadSegmentPlacement(center, List.of(center.north(), center, center.south())));
        }
        var span = new RoadSpan(new BlockPos(0, 64, z), new BlockPos(endX, 64, z), SpanType.BRIDGE);
        var road = new RoadData(3, 0, List.of(), List.of(), stations, List.of(span),
                Collections.nCopies(stations.size(), 64), RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
        // 真正进入终态校验的桥需要合法站距与跨度，不能只构造一个绕过前置门的点。
        assertTrue(RoadDataValidator.validateFinalRoad(road).valid());
        return road;
    }

    private static RoadData footprint(SpanType exempt) {
        var centers = List.of(new BlockPos(-5, 64, -1), new BlockPos(-4, 64, -2),
                new BlockPos(-2, 64, -2), new BlockPos(0, 64, -1), new BlockPos(1, 64, 0));
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int i = 0; i < centers.size(); i++) {
            BlockPos center = centers.get(i);
            stations.add(new RoadSegmentPlacement(center, i == 2
                    ? List.of(OUTER_COLUMN, center.north(), center, center.south(), center.south(2))
                    : List.of(center.north(2), center.north(), center, center.south(), center.south(2))));
        }
        var spans = exempt == null ? List.<RoadSpan>of()
                : List.of(new RoadSpan(centers.get(2),
                        centers.get(exempt == SpanType.NETWORK_REUSE ? 3 : 2), exempt));
        var road = new RoadData(5, 1, List.of(), List.of(), stations, spans, List.of(64, 64, 64, 64, 64),
                RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
        // 中心线始终没撞保护列，且站距合法；只验证最终加宽后的施工列。
        var valid = RoadDataValidator.validateFinalRoad(road);
        assertTrue(valid.valid(), () -> "夹具必须是候选前置校验能接受的最终路: " + valid);
        assertFalse(centers.contains(OUTER_COLUMN));
        return road;
    }

    @Test
    void duplicateFootprintColumnsAreSampledOnceWithoutExpandingTheChunk() {
        var columns = List.of(new BlockPos(-5, 68, -2), new BlockPos(-4, 68, -2),
                new BlockPos(-3, 68, -2), new BlockPos(-2, 68, -2), new BlockPos(-1, 68, -2));
        // 施工体积已提供路幅；同列的路面换了 Y，仍只算一次精确地形取样。
        var station = new RoadSegmentPlacement(columns.getFirst().above(), List.of(columns.getLast().below()));
        var unique = FinalRoadStructureValidator.validationColumns(columns, List.of(station));
        assertEquals(columns, unique);

        // 补充只出现在站点描述的列，防止去重实现误删整个路幅来源。
        var extra = new BlockPos(0, 68, -2);
        var beside = new RoadSegmentPlacement(extra, List.of(extra.above(), columns.getLast()));
        var expanded = FinalRoadStructureValidator.validationColumns(columns, List.of(station, beside));
        assertEquals(6, expanded.size());
        assertEquals(extra, expanded.getLast());
        var backend = new ValidationSamplingBackend();
        var sampler = AccurateSamplerFixture.create(backend);
        try {
            var road = samplingRoad(List.of(station, beside));
            var samples = FinalRoadStructureValidator.prefetchMissingValidationColumns(road, sampler);
            assertEquals(3, samples.size());
            assertEquals(1, backend.requests.size(), "跨块缺列合并为一个正式后端请求");
            assertEquals(java.util.Set.of(columns.getLast().below(), extra.above(), columns.getFirst().above()),
                    java.util.Set.copyOf(backend.requests.getFirst()));
            assertEquals(0, backend.chunkRequests, "三列路幅不能放大成两块完整地形");
        } finally {
            sampler.clear();
        }
    }

    @Test
    void finalValidationSamplesOnlyMissingColumnsAndReusesTheResult() {
        var backend = new ValidationSamplingBackend();
        var sampler = AccurateSamplerFixture.create(backend);
        var columns = List.of(new BlockPos(-2, 64, -1), new BlockPos(-1, 64, -1),
                new BlockPos(0, 64, -1), new BlockPos(1, 64, -1));
        var road = samplingRoad(List.of(new RoadSegmentPlacement(columns.getFirst(), columns),
                new RoadSegmentPlacement(columns.getLast().above(), List.of(columns.getFirst().above()))));
        try {
            var cold = FinalRoadStructureValidator.prefetchMissingValidationColumns(road, sampler);
            assertEquals(4, cold.size());
            assertEquals(List.of(columns), backend.requests, "冷请求只计算跨块的四个占地列");
            assertEquals(cold, FinalRoadStructureValidator.prefetchMissingValidationColumns(road, sampler));
            assertEquals(1, backend.requests.size(), "同输入复验复用四列结果");

            var extra = columns.getLast().east();
            var changed = samplingRoad(List.of(new RoadSegmentPlacement(columns.getFirst(), columns),
                    new RoadSegmentPlacement(extra, List.of(extra, columns.getFirst().below()))));
            var repaired = FinalRoadStructureValidator.prefetchMissingValidationColumns(changed, sampler);
            assertEquals(5, repaired.size());
            assertEquals(List.of(extra), backend.requests.getLast(), "改线后只补新增的一列");
            assertEquals(2, backend.requests.size());
            assertEquals(0, backend.chunkRequests);
        } finally {
            sampler.clear();
        }
    }

    @Test
    void finalValidationPropagatesSamplingCancellationAndFailure() {
        var road = samplingRoad(List.of(new RoadSegmentPlacement(OUTER_COLUMN, List.of(OUTER_COLUMN))));
        for (var failure : List.of(new java.util.concurrent.CancellationException("取消补采"),
                new IllegalStateException("补采失败"))) {
            var backend = new ValidationSamplingBackend();
            backend.failure = failure;
            var sampler = AccurateSamplerFixture.create(backend);
            try {
                assertSame(failure, assertThrows(RuntimeException.class,
                        () -> FinalRoadStructureValidator.prefetchMissingValidationColumns(road, sampler)));
                assertTrue(sampler.cachedSamples(List.of(OUTER_COLUMN)).isEmpty(), "失败不能发布空地样本");
            } finally {
                sampler.clear();
            }
        }
    }

    @Test
    void finalValidationRejectsAnOmittedSampleInsteadOfTreatingItAsClearGround() {
        var backend = new ValidationSamplingBackend();
        backend.omit = true;
        var sampler = AccurateSamplerFixture.create(backend);
        var road = samplingRoad(List.of(new RoadSegmentPlacement(OUTER_COLUMN, List.of(OUTER_COLUMN))));
        try {
            assertThrows(IllegalStateException.class,
                    () -> FinalRoadStructureValidator.prefetchMissingValidationColumns(road, sampler));
            assertTrue(sampler.cachedSamples(List.of(OUTER_COLUMN)).isEmpty());
        } finally {
            sampler.clear();
        }
    }

    private static RoadData samplingRoad(List<RoadSegmentPlacement> segments) {
        return new RoadData(1, 0, List.of(), List.of(), segments, List.of(),
                segments.stream().map(segment -> segment.middlePos().getY()).toList(),
                RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
    }

    /** 记录正式采样门面的后端请求，整块调用会使测试明确失败。 */
    private static final class ValidationSamplingBackend
            implements AccurateHeightBackend {
        private final List<List<BlockPos>> requests = new ArrayList<>();
        private int chunkRequests;
        private RuntimeException failure;
        private boolean omit;

        @Override
        public Map<Long, AccurateHeightChunk> sampleChunks(
                Collection<Long> keys) {
            chunkRequests++;
            throw new AssertionError("最终校验只需请求真实缺失列");
        }

        @Override
        public Map<Long, AccurateHeightSample> samplePositions(
                Collection<BlockPos> positions) {
            requests.add(List.copyOf(positions));
            if (failure != null) throw failure;
            if (omit) return Map.of();
            var samples = new LinkedHashMap<Long,
                    AccurateHeightSample>();
            for (var position : positions) {
                samples.put(AccurateHeightSample.key(
                        position.getX(), position.getZ()),
                        new AccurateHeightSample(64, 63, 64));
            }
            return samples;
        }

        @Override public String backendName() { return "validation-fixture"; }
    }

}
