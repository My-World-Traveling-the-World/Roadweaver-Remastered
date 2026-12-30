package net.shiroha233.roadweaver.pathlogic.structures;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.CoordKeys;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.pathlogic.junction.ExistingRoadJunctionService;
import net.shiroha233.roadweaver.pathlogic.junction.RoadPavementConnectivity;
import net.shiroha233.roadweaver.pathlogic.postprocess.JunctionTrimOps;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.AbstractList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

/** 直接核对过滤产物及整批撤销原因，防止统计不变却误删真实对外道路。 */
class VillageEndpointFilterTest {
    @BeforeAll
    static void bootstrap() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test
    void equidistantVillagePiecesKeepTheSameApproachAcrossSnapshotOrders() {
        // 按复测中三个村口方向还原水平边界。三片都离锚点一格，用对角实块固定各自的碰撞范围。
        var anchor = new BlockPos(-2400, 0, 2048);
        var connection = new StructureConnection(anchor, new BlockPos(-1888, 0, 1184));
        var owner = new StructureOwnerKey(new ChunkPos(anchor).toLong(), "towns_and_towers:village_wooded_badlands");
        var west = villagePiece(owner, new BlockPos(-2405, 308, 2042), new BlockPos(-2401, 309, 2048));
        var east = villagePiece(owner, new BlockPos(-2399, 306, 2042), new BlockPos(-2392, 315, 2048));
        var south = villagePiece(owner, new BlockPos(-2406, 306, 2049), new BlockPos(-2400, 316, 2056));
        var original = PlanningSnapshot.forRoute(connection, List.of(west, east, south));
        for (var order : List.of(List.of(west, east, south), List.of(east, south, west), List.of(south, west, east))) {
            // Set.copyOf 不保证按插入顺序遍历，显式模拟不同进程和增补快照的顺序。
            var snapshot = new PlanningSnapshot(Collections.unmodifiableSet(new LinkedHashSet<>(order)), original.boxesByChunk(),
                    original.endpointOwners(), original.forcedVerticalOwners(), original.resolvedStarts(),
                    original.coveredCandidateChunks(), original.roadRadius());
            assertTrue(original.sameRoutingObstacles(snapshot));
            assertEquals(south.box(), FootprintStructureFixture.withSnapshot(snapshot,
                    () -> ObstacleJudge.activeVillageApproachBox(connection, true)));
            assertEquals(west.box(), snapshot.villageApproachBox(connection, anchor.west().atY(308), true));
        }
    }

    @Test
    void overlappingVillagePiecesKeepTheirLandingWhenTheCorridorGrows() {
        // 模拟锚点落在两片的水平交界处，用分层的实块核对高度过滤优先于同距决胜。
        var anchor = new BlockPos(-3152, 0, 848);
        var connection = new StructureConnection(anchor, new BlockPos(-1888, 0, 1184));
        var owner = new StructureOwnerKey(new ChunkPos(anchor).toLong(), "towns_and_towers:village_old_growth_taiga");
        var upper = villagePiece(owner, new BlockPos(-3156, 82, 836), new BlockPos(-3152, 83, 848));
        var lower = villagePiece(owner, new BlockPos(-3155, 68, 848), new BlockPos(-3145, 69, 860));
        var original = PlanningSnapshot.forRoute(connection, List.of(lower, upper));
        var extra = new OwnedStructureBox(new StructureOwnerKey(1L, "test:tower"),
                new BoundingBox(-2500, 64, 900, -2490, 80, 910));
        var merged = PlanningSnapshot.merge(connection, original, List.of(extra), Set.of(), Set.of());
        for (var snapshot : List.of(original, merged)) {
            assertEquals(upper.box(), snapshot.villageApproachBox(connection, anchor, true));
            assertEquals(lower.box(), snapshot.villageApproachBox(connection, anchor.atY(68), true),
                    "精采高度已知时只比较实际挡住接入高度的构件");
            assertTrue(snapshot.blocksEndpointBuildingFootprint(anchor.atY(83)));
            assertTrue(snapshot.blocksEndpointBuildingFootprint(anchor.offset(-3, 68, 0)));
        }
    }

    private static OwnedStructureBox villagePiece(StructureOwnerKey owner, BlockPos first, BlockPos last) {
        var solid = Blocks.STONE_BRICKS.defaultBlockState();
        return new OwnedStructureBox(owner, BoundingBox.fromCorners(first, last), Map.of(first, solid, last, solid));
    }

    @Test
    void softOffsetReservesFiveStationsOutsideTheVillageInEitherDirection() {
        var start = new BlockPos(1073, 68, -1152);
        var boundary = new BoundingBox(972, 67, -1280, 1091, 79, -1151);
        var stations = java.util.stream.IntStream.rangeClosed(0, 9)
                .mapToObj(i -> new RoadSegmentPlacement(start.south(i), List.of(start.south(i)))).toList();
        for (int offset : List.of(4, 5, 7)) {
            var forward = StructureRoadOffsetService.trimToBoundaries(stations,
                    start, start.south(9), boundary, null, 0, offset);
            var reverse = StructureRoadOffsetService.trimToBoundaries(stations.reversed(),
                    start.south(9), start, null, boundary, offset, 0);
            assertEquals(stations.subList(2, 7), forward);
            assertEquals(forward.reversed(), reverse);
        }
    }

    @Test
    void savedPlainsPathMeetsTheRoadButItsHeadroomStaysProtected() {
        var path = new BlockPos(1073, 67, -1158);
        var owner = new StructureOwnerKey(ChunkPos.asLong(66, -75), "minecraft:village_plains");
        var connection = new StructureConnection(new BlockPos(1056, 0, -1200), new BlockPos(1084, 0, -1120));
        var bounds = new OwnedStructureBox(owner, new BoundingBox(972, 67, -1280, 1091, 79, -1151));
        var end = BoundingBox.fromCorners(path, path.above());
        var road = new OwnedStructureBox(owner, end, java.util.Map.of(path, Blocks.DIRT_PATH.defaultBlockState()));
        var clear = PlanningSnapshot.forRoute(connection, List.of(bounds, road));
        assertFalse(clear.blocksEndpointBuildingFootprint(path.above()));
        assertNull(clear.findConstructionCollision(1073, -1158, 65, 72, 68));
        assertEquals(road, clear.findConstructionCollision(1073, -1158, 65, 72, 65), "洞壳检查完整施工高度");
        var wall = new OwnedStructureBox(owner, end, java.util.Map.of(path.above(), Blocks.STONE_BRICKS.defaultBlockState()));
        var blocked = PlanningSnapshot.forRoute(connection, List.of(bounds, road, wall));
        assertTrue(blocked.blocksEndpointBuildingFootprint(path.above()));
        assertEquals(wall, blocked.findConstructionCollision(1073, -1158, 65, 72, 68));
    }

    @Test
    void savedBoundaryBelongsToVillageEvenWhenOppositeAnchorIsCloser() {
        // 两个存档的村庄起始区块、全部拼图片聚合范围和实际地面。对端用于构造偏向另一侧的短连接。
        checkLanding(new BlockPos(1056, 0, -1200), new BlockPos(1084, 0, -1120),
                new BoundingBox(972, 67, -1280, 1091, 79, -1151), new BlockPos(1073, 68, -1150));
        checkLanding(new BlockPos(832, 0, 304), new BlockPos(912, 0, 321),
                new BoundingBox(790, 320, 253, 880, 383, 336), new BlockPos(881, 360, 315));
    }

    private static void checkLanding(BlockPos village, BlockPos other, BoundingBox box, BlockPos entry) {
        var owner = new StructureOwnerKey(new ChunkPos(village).toLong(), "test:village");
        var connection = new StructureConnection(village, other);
        var snapshot = PlanningSnapshot.forRoute(connection, List.of(new OwnedStructureBox(owner, box)));
        assertEquals(box, snapshot.villageApproachBox(connection, entry, true));
        assertEquals(box, snapshot.villageApproachBox(connection, entry, false), "反向路径也按实际村口归属");
        assertNull(snapshot.villageApproachBox(connection, other, false), "外侧普通锚点不能变成村口");
        var centers = PathPostProcessor.densifyStationGaps(List.of(village.atY(entry.getY()), entry, other.atY(entry.getY())), 1);
        var road = PathPostProcessor.rasterizeStations(centers, 5);
        var trimmed = snapshot.stopAtVillageBuilding(connection, road);
        assertEquals(entry, trimmed.getFirst().middlePos());
        assertEquals(road.getLast(), trimmed.getLast());
        assertEquals(trimmed.reversed(), snapshot.stopAtVillageBuilding(connection, road.reversed()));
    }

    @Test
    void savedFortWallClipsOnlyOverlappingShoulder() {
        // 09278 北界第117片的墙在村界内一格。5格路的圆头会碰墙，3格路能直接靠到村界。
        var owner = new StructureOwnerKey(ChunkPos.asLong(115, 29), "ctov:medium/village_plains_fortified");
        var connection = new StructureConnection(new BlockPos(1840, 0, 464), new BlockPos(1862, 0, 300));
        var bounds = new OwnedStructureBox(owner, new BoundingBox(1757, 127, 404, 1889, 181, 535));
        var snapshot = FootprintStructureFixture.fortEntrance();
        var entry = new BlockPos(1862, 171, 403);
        var centers = java.util.stream.IntStream.range(0, 12).mapToObj(entry::north).toList();
        var narrow = PathPostProcessor.rasterizeStations(centers, 3);
        var wide = PathPostProcessor.rasterizeStations(centers, 5);
        assertTrue(snapshot.blocksEndpointBuildingSegmentFootprint(wide.getFirst()));
        assertSame(wide, PlanningSnapshot.forRoute(connection, List.of(bounds)).stopAtVillageBuilding(connection, wide));
        assertSame(narrow, snapshot.stopAtVillageBuilding(connection, narrow));
        var safe = snapshot.stopAtVillageBuilding(connection, wide);
        assertEquals(centers, safe.stream().map(RoadSegmentPlacement::middlePos).toList());
        assertFalse(safe.stream().anyMatch(snapshot::blocksEndpointBuildingSegmentFootprint));
        assertEquals(wide.getFirst().positions().size() - 1, safe.getFirst().positions().size());
        assertEquals(safe.reversed(), snapshot.stopAtVillageBuilding(connection, wide.reversed()));
    }

    @Test
    void savedFortShoulderStaysOutsideTheWallWhenTwoApproachesShareTheirEntrance() {
        var snapshot = FootprintStructureFixture.fortEntrance();
        var village = new BlockPos(1840, 0, 464);
        var entry = new BlockPos(1862, 171, 403);
        var primaryCenters = new ArrayList<BlockPos>();
        for (int i = 0; i <= 8; i++) primaryCenters.add(entry.north(i));
        for (int i = 1; i <= 28; i++) primaryCenters.add(entry.north(8).east(i));
        var secondaryCenters = java.util.stream.IntStream.rangeClosed(0, 36).mapToObj(entry::north).toList();
        var primary = fortApproach(snapshot, village, primaryCenters);
        var secondary = fortApproach(snapshot, village, secondaryCenters);
        assertEquals(primary.roadSegmentList().getFirst(), secondary.roadSegmentList().getFirst());
        var merged = ExistingRoadJunctionService.connectPlannedBatchDetailed(null, List.of(primary, secondary));
        assertEquals(2, merged.roads().size());
        assertNotSame(secondary, merged.roads().getLast());
        assertTrue(JunctionTrimOps.networkReuseStationCount(merged.roads().getLast()) > 0);
        var pavement = new RoadPavementConnectivity();
        for (var road : merged.roads()) {
            assertTrue(RoadDataValidator.validateFinalRoad(road).valid());
            assertFalse(road.roadSegmentList().stream().anyMatch(snapshot::blocksEndpointBuildingSegmentFootprint),
                    "合路不能把已裁掉的实物墙脚重新铺回路肩");
            pavement.add(road);
        }
        assertTrue(pavement.connects(entry, primaryCenters.getLast()));
        assertTrue(pavement.connects(entry, secondaryCenters.getLast()));
    }

    private static RoadData fortApproach(PlanningSnapshot snapshot,
            BlockPos village, List<BlockPos> centers) {
        var connection = new StructureConnection(village, centers.getLast());
        var safe = snapshot.stopAtVillageBuilding(connection, PathPostProcessor.rasterizeStations(centers, 5));
        return new RoadData(5, 0, List.of(), List.of(), safe, List.of(),
                safe.stream().map(s -> s.middlePos().getY()).toList(),
                CoordKeys.blockXz(village), CoordKeys.blockXz(centers.getLast()));
    }

    @Test
    void villageCourtyardUsesPiecesOnBothSidesOfTheEmptyChunk() {
        var owner = new StructureOwnerKey(0, "minecraft:village_plains");
        var connection = new StructureConnection(new BlockPos(-8, 0, 8), new BlockPos(200, 0, 8));
        var snapshot = PlanningSnapshot.forRoute(connection, List.of(
                new OwnedStructureBox(owner, new BoundingBox(-12, 64, 2, -2, 80, 14)),
                new OwnedStructureBox(owner, new BoundingBox(34, 64, 2, 46, 80, 14))));
        assertEquals(owner, snapshot.villageOwnerAt(16, 8), "中间广场所在区块没有建筑片盒，仍属于村庄聚合范围");
        assertNull(snapshot.villageOwnerAt(64, 8));
    }

    @Test
    void boundaryTrimUsesSnapshotBoxAcrossDifferentEndpointAndTerrainHeights() {
        var connection = new StructureConnection(new BlockPos(0, 0, 0), new BlockPos(200, 0, 0));
        var owner = new StructureOwnerKey(0L, "minecraft:village_plains");
        var box = new BoundingBox(-20, 100, -20, 80, 160, 20);
        var snapshot = PlanningSnapshot.forRoute(connection, List.of(new OwnedStructureBox(owner, box)),
                Set.of(), Set.of(), Set.of(owner));
        var boundary = snapshot.villageApproachBox(connection, connection.from(), true);
        assertNotNull(boundary, "冷区块直接复用预热盒，不依赖现场区块");
        var segments = java.util.stream.IntStream.rangeClosed(0, 200).mapToObj(x -> {
            var center = new BlockPos(x, 190, 0);
            return new RoadSegmentPlacement(center, List.of(center));
        }).toList();
        var trimmed = StructureRoadOffsetService.trimToBoundaries(segments, connection.from(), connection.to(),
                boundary, null, 0, 0);
        assertEquals(new BlockPos(81, 190, 0), trimmed.getFirst().middlePos());
        assertEquals(segments.getLast(), trimmed.getLast(), "已定稿主路接点继续保留");
    }

    private static final BlockPos VILLAGE = new BlockPos(0, 64, 0);
    private static final BlockPos UNKNOWN = new BlockPos(80, 200, 0);
    private static final BlockPos OUTSIDE = new BlockPos(-160, 64, 0);
    private static final String ID = "test:village_a";
    private static final StructureOwnerKey OWNER = new StructureOwnerKey(ChunkPos.asLong(0, 0), ID);

    private static PlanningSnapshot snapshot(int minX) {
        // 未知点离村庄原点超过旧 24 格；Y 也不同，过滤必须按包围盒 X/Z 判断。
        var box = new OwnedStructureBox(OWNER, new BoundingBox(minX, 50, -4, 100, 90, 4));
        return PlanningSnapshot.forRoute(new StructureConnection(VILLAGE, UNKNOWN),
                List.of(box), Set.of(), Set.of(), Set.of(OWNER));
    }

    private static List<StructureInfo> known() {
        return List.of(new StructureInfo(VILLAGE, ID), new StructureInfo(OUTSIDE, "test:village_b"));
    }

    @Test
    void filtersInternalEdgeInBothDirectionsButPreservesAnotherVillagesRoute() {
        var internal = new StructureConnection(VILLAGE, UNKNOWN);
        var reverse = new StructureConnection(UNKNOWN, VILLAGE);
        var incoming = new StructureConnection(OUTSIDE, UNKNOWN);
        var result = VillageEndpointFilter.filter(List.of(internal, incoming, reverse), known(), c -> snapshot(-4));
        assertEquals(List.of(internal, reverse), result.filtered());
        assertEquals(List.of(incoming), result.kept());
        assertFalse(result.heldBack(), "村内连接不占用对外连通性安全阀");
    }

    @Test
    void unknownAndEmptySnapshotsKeepConnectionsInOriginalOrder() {
        var first = new StructureConnection(VILLAGE, UNKNOWN);
        var second = new StructureConnection(UNKNOWN, OUTSIDE);
        var result = VillageEndpointFilter.filter(List.of(first, second), known(),
                c -> c == first ? null : PlanningSnapshot.EMPTY);
        assertEquals(List.of(first, second), result.kept());
        assertEquals(List.of(), result.filtered());
        assertFalse(result.heldBack());
    }

    @Test
    void fifthCandidateRevertsWholeRoundAndRetainsReason() {
        var edges = new ArrayList<StructureConnection>();
        for (int i = 0; i < 5; i++) edges.add(new StructureConnection(VILLAGE, UNKNOWN.offset(i, 0, 0)));
        var result = VillageEndpointFilter.filter(edges, known(), c -> snapshot(-4));
        assertEquals(edges, result.kept());
        assertEquals(List.of(), result.filtered());
        assertTrue(result.heldBack());
        assertEquals("too_many_per_round", result.heldBackReason());
    }

    @Test
    void fourInternalCandidatesAreAllowedAtThreshold() {
        var edges = new ArrayList<StructureConnection>();
        for (int i = 0; i < 4; i++) edges.add(new StructureConnection(VILLAGE, UNKNOWN.offset(i, 0, 0)));
        var result = VillageEndpointFilter.filter(edges, known(), c -> snapshot(-4));
        assertEquals(edges, result.filtered());
        assertEquals(List.of(), result.kept());
        assertFalse(result.heldBack());
    }

    @Test
    void removingLastExternalConnectionRevertsWholeRound() {
        var edge = new StructureConnection(VILLAGE, UNKNOWN);
        // 村庄原点在聚合盒外，因此本连接不能按“村内道路”绕过孤立端点检查。
        var result = VillageEndpointFilter.filter(List.of(edge), known(), c -> snapshot(40));
        assertEquals(List.of(edge), result.kept());
        assertEquals(List.of(), result.filtered());
        assertTrue(result.heldBack());
        assertEquals("endpoint_left_without_connection", result.heldBackReason());
    }

    @Test
    void externalCandidateCanBeRemovedWhenBothEndpointsKeepOtherConnections() {
        var candidate = new StructureConnection(VILLAGE, UNKNOWN);
        var villageExit = new StructureConnection(VILLAGE, OUTSIDE);
        var unknownExit = new StructureConnection(UNKNOWN, OUTSIDE);
        var result = VillageEndpointFilter.filter(List.of(villageExit, candidate, unknownExit), known(),
                c -> c == candidate ? snapshot(40) : PlanningSnapshot.EMPTY);
        assertEquals(List.of(candidate), result.filtered());
        assertEquals(List.of(villageExit, unknownExit), result.kept());
        assertFalse(result.heldBack());
    }

    @Test
    void endpointOwnershipRequiresExactPositionChunkAndFirstVerifiedId() {
        var duplicate = List.of(new StructureInfo(VILLAGE, "unknown"),
                new StructureInfo(VILLAGE, ID), new StructureInfo(VILLAGE, "test:village_b"));
        var verified = new VillageEndpointFilter.VerifiedEndpoints(duplicate);
        assertFalse(verified.isUnknown(VILLAGE.above(70)));
        assertTrue(verified.matches(VILLAGE, OWNER));
        assertFalse(verified.matches(VILLAGE,
                new StructureOwnerKey(OWNER.startChunkKey(), "test:village_b")),
                "同 X/Z 多条结构记录仍由第一条有效 ID 决定，不能悄悄改成任意匹配");
        assertFalse(verified.matches(VILLAGE,
                new StructureOwnerKey(ChunkPos.asLong(1, 0), ID)));
        assertFalse(verified.matches(VILLAGE.east(), OWNER));
        assertTrue(verified.isUnknown(UNKNOWN));
    }

    @Test
    void readsKnownPositionsOncePerRoundAndSkipsIndexWithoutSnapshots() {
        var data = new ArrayList<>(known());
        for (int i = 0; i < 198; i++) data.add(new StructureInfo(OUTSIDE.west(i + 1), "test:village_far"));
        var reads = new int[1];
        List<StructureInfo> counted = new AbstractList<>() {
            @Override public int size() { return data.size(); }
            @Override public StructureInfo get(int i) { reads[0]++; return data.get(i); }
        };
        var edges = new ArrayList<StructureConnection>();
        for (int i = 0; i < 20; i++) edges.add(new StructureConnection(VILLAGE, UNKNOWN.offset(i, 0, 0)));
        var result = VillageEndpointFilter.filter(edges, counted, c -> snapshot(-4));
        assertEquals(edges, result.kept(), "超过阈值的整轮撤销语义保持不变");
        assertEquals("too_many_per_round", result.heldBackReason());
        assertEquals(200, reads[0], "20 条连接也只遍历一遍结构列表");
        reads[0] = 0;
        assertEquals(edges, VillageEndpointFilter.filter(edges, counted, c -> PlanningSnapshot.EMPTY).kept());
        assertEquals(0, reads[0], "快照不可用时无需建立索引");
    }

    @Test
    void indexedQueriesMatchLegacyScanIncludingDuplicateAndNegativeCoordinates() {
        var random = new Random(2401);
        var infos = new ArrayList<StructureInfo>();
        for (int i = 0; i < 256; i++) {
            var pos = new BlockPos(random.nextInt(32) - 16, random.nextInt(128), random.nextInt(32) - 16);
            infos.add(new StructureInfo(pos, i % 5 == 0 ? "unknown" : "test:village_" + i % 3));
        }
        infos.add(null);
        infos.add(new StructureInfo(null, ID));
        var index = new VillageEndpointFilter.VerifiedEndpoints(infos);
        int knownQueries = 0;
        for (int i = 0; i < 1024; i++) {
            var pos = new BlockPos(random.nextInt(32) - 16, 200, random.nextInt(32) - 16);
            // 独立保留旧扫描规则，不能拿索引结果反过来生成期望值。
            String first = null;
            for (var info : infos) {
                if (info == null || info.pos() == null || !StructureInfo.isKnownId(info.structureId())) continue;
                if (info.pos().getX() == pos.getX() && info.pos().getZ() == pos.getZ()) {
                    first = info.structureId();
                    break;
                }
            }
            if (first != null) knownQueries++;
            assertEquals(first == null, index.isUnknown(pos));
            for (int id = 0; id < 3; id++) {
                var owner = new StructureOwnerKey(ChunkPos.asLong(pos.getX() >> 4, pos.getZ() >> 4),
                        "test:village_" + id);
                assertEquals(owner.structureId().equals(first), index.matches(pos, owner));
            }
        }
        assertTrue(knownQueries > 100, "必须实际命中有效位点，不能让全未知夹具空转");
        assertTrue(knownQueries < 900, "也必须实际覆盖未知位点");
    }
}
