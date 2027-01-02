package net.shiroha233.roadweaver.pathlogic.structures;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner.Water;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 09250 平原村南侧。地表方块在 67，施工站与可通行空间从 68 开始。 */
class VillagePathConnectorTest {
    private static final BlockPos ENTRY = new BlockPos(1073, 68, -1150);
    private static final BlockPos PATH = new BlockPos(1073, 67, -1158);
    private static final StructureConnection ROUTE = new StructureConnection(
            new BlockPos(1056, 0, -1200), new BlockPos(1084, 0, -1120));
    private static final StructureOwnerKey OWNER = new StructureOwnerKey(ChunkPos.asLong(66, -75), "minecraft:village_plains");
    private static final OwnedStructureBox BOUNDS = new OwnedStructureBox(OWNER,
            new BoundingBox(972, 67, -1280, 1091, 79, -1151));
    private static final OwnedStructureBox TERMINATOR = new OwnedStructureBox(OWNER,
            BoundingBox.fromCorners(PATH, PATH.above()), Map.of(PATH, Blocks.DIRT_PATH.defaultBlockState()));
    private static final PlanningSnapshot CLEAR = PlanningSnapshot.forRoute(ROUTE, List.of(BOUNDS, TERMINATOR));

    private static RoadData road(int width, boolean reverse) {
        var centers = IntStream.range(0, 12).mapToObj(ENTRY::south).toList();
        var segments = PathPostProcessor.rasterizeStations(reverse ? centers.reversed() : centers, width);
        return new RoadData(width, 1, List.of(), List.of(), segments, List.of(),
                Collections.nCopies(segments.size(), 68), 11, 22);
    }

    @Test
    void onlyAVerifiedReplacementPathCanConsumeATerminalBuildingGap() {
        for (boolean reverse : List.of(false, true)) {
            var road = road(5, reverse);
            for (String reason : List.of("building-protection", "wall-biome", "village-passage", "fluid", "sanctuary")) {
                var gap = new RoadSpan(ENTRY, ENTRY.south(), SpanType.PROTECTED_GAP, reason);
                var gapped = new RoadData(road.width(), 1, List.of(), List.of(), road.roadSegmentList(),
                        List.of(gap), road.targetY(), 11, 22);
                var connected = VillagePathConnector.connect(gapped, ROUTE, false, CLEAR,
                        (x, z) -> 68, (x, z) -> Water.dry(), r -> RoadDataValidator.validateForPublication(r).valid());
                if (!"building-protection".equals(reason)) {
                    assertSame(gapped, connected);
                    continue;
                }
                assertFalse(connected.hasProtectedGap());
                var end = reverse ? connected.roadSegmentList().getLast() : connected.roadSegmentList().getFirst();
                assertEquals(PATH.above().south(), end.middlePos());
                assertSame(gapped, VillagePathConnector.connect(gapped, ROUTE, false, CLEAR,
                        (x, z) -> 68, (x, z) -> Water.dry(), r -> false));
                assertSame(gapped, VillagePathConnector.connect(gapped, ROUTE, false, CLEAR,
                        (x, z) -> 68, (x, z) -> Water.wet(68, 67), r -> true));
                if (reverse) assertSame(gapped, VillagePathConnector.connect(gapped, ROUTE, true, CLEAR,
                        (x, z) -> 68, (x, z) -> Water.dry(), r -> true));
            }
        }
    }

    @Test
    void bothDirectionsPaveAllSevenRowsOnceAndStopBesideTheOriginalPath() {
        for (int width : List.of(3, 5, 7)) {
            for (boolean reverse : List.of(false, true)) {
                var original = road(width, reverse);
                var result = VillagePathConnector.connect(original, ROUTE, false, CLEAR,
                        (x, z) -> 68, (x, z) -> Water.dry(), road -> RoadDataValidator.validateForPublication(road).valid());
                assertEquals(19, result.roadSegmentList().size());
                assertTrue(result.hasSameOwnerPair(original));
                var centers = result.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
                assertEquals(PATH.above().south(), reverse ? centers.getLast() : centers.getFirst());
                var spans = ConstructionSpanMasks.of(result, 0);
                int[] profile = result.targetY().stream().mapToInt(Integer::intValue).toArray();
                var pavement = new HashSet<BlockPos>();
                for (int i = 0; i < centers.size(); i++) {
                    for (var cell : SegmentPaver.plannedOrdinaryPavement(result, i, centers, profile, spans)) {
                        assertTrue(pavement.add(cell.position()), "重复铺面 " + cell.position());
                    }
                }
                assertFalse(pavement.contains(PATH));
                for (int row = 1; row <= 7; row++) {
                    for (int side = -width / 2; side <= width / 2; side++) {
                        assertTrue(pavement.contains(PATH.offset(side, 0, row)));
                    }
                }
            }
        }
    }

    @Test
    void insertedVillageApproachKeepsItsWallBiomeGapThroughAcceptanceAndPersistence() {
        java.util.function.BiPredicate<Integer, Integer> biome =
                (x, z) -> x == PATH.getX() + 2 && z == PATH.getZ() + 4;
        for (boolean reverse : List.of(false, true)) {
            var original = road(5, reverse);
            var accepted = new java.util.concurrent.atomic.AtomicBoolean();
            var connected = VillagePathConnector.connect(original, ROUTE, false, CLEAR,
                    (x, z) -> 68, (x, z) -> Water.dry(), candidate -> {
                        var protectedCandidate = ProtectedGapEvaluator.retainWallBiomeGaps(candidate, biome, () -> true);
                        assertEquals(1, ConstructionSpanMasks.of(protectedCandidate, 0).protectedGapCount());
                        accepted.set(true);
                        return RoadDataValidator.validateForPublication(protectedCandidate).valid();
                    });
            var product = ProtectedGapEvaluator.retainWallBiomeGaps(connected, biome, () -> true);
            assertTrue(accepted.get());
            assertEquals(19, product.roadSegmentList().size());
            int gap = IntStream.range(0, product.roadSegmentList().size())
                    .filter(i -> product.roadSegmentList().get(i).middlePos().getZ() == PATH.getZ() + 4)
                    .findFirst().orElseThrow();
            assertTrue(ConstructionSpanMasks.of(product, 0).protectedGapAt(gap));
            assertFalse(ConstructionSpanMasks.of(product, 0).protectedGapAt(gap - 1));
            assertFalse(ConstructionSpanMasks.of(product, 0).protectedGapAt(gap + 1));
            assertSame(product, ProtectedGapEvaluator.retainWallBiomeGaps(product, biome, () -> true));
            var encoded = RoadData.CODEC.encodeStart(net.minecraft.nbt.NbtOps.INSTANCE, product).getOrThrow();
            var reopened = RoadData.CODEC.parse(net.minecraft.nbt.NbtOps.INSTANCE, encoded).getOrThrow();
            assertTrue(ConstructionSpanMasks.of(reopened, 0).protectedGapAt(gap));
        }
    }

    @Test
    void aBlockedOuterShoulderLeavesAContinuousVillageConnection() {
        var wall = PATH.south(4).east(2).above();
        var house = new OwnedStructureBox(OWNER, BoundingBox.fromCorners(wall, wall),
                Map.of(wall, Blocks.STONE_BRICKS.defaultBlockState()));
        var blocked = PlanningSnapshot.forRoute(ROUTE, List.of(BOUNDS, TERMINATOR, house));
        for (boolean reverse : List.of(true, false)) {
            var connected = VillagePathConnector.connect(road(5, reverse), ROUTE, false, blocked,
                    (x, z) -> 68, (x, z) -> Water.dry(), r -> RoadDataValidator.validateForPublication(r).valid());
            assertEquals(19, connected.roadSegmentList().size());
            var narrowed = connected.roadSegmentList().stream()
                    .filter(s -> s.middlePos().equals(PATH.south(4).above())).findFirst().orElseThrow();
            assertEquals(4, narrowed.positions().size());
            assertFalse(narrowed.positions().contains(wall.atY(0)));
        }
    }

    @Test
    void unevenDryShoulderDoesNotCancelTheLevelCore() {
        for (boolean reverse : List.of(true, false)) {
            var connected = VillagePathConnector.connect(road(7, reverse), ROUTE, false, CLEAR,
                    (x, z) -> x == 1075 && z == -1154 ? 69 : 68, (x, z) -> Water.dry(),
                    r -> RoadDataValidator.validateForPublication(r).valid());
            assertEquals(19, connected.roadSegmentList().size());
            var strip = connected.roadSegmentList().stream()
                    .filter(s -> s.middlePos().equals(PATH.south(4).above())).findFirst().orElseThrow();
            assertEquals(5, strip.positions().size());
            assertTrue(strip.positions().stream().allMatch(pos -> pos.getX() <= 1074));
        }
    }

    @Test
    void aVillagePathWithinTheLastRowCanMeetTheRoadOffCenter() {
        for (int offset : List.of(-2, 1, 2)) {
            var path = PATH.east(offset);
            var piece = new OwnedStructureBox(OWNER, BoundingBox.fromCorners(path, path.above()),
                    Map.of(path, Blocks.DIRT_PATH.defaultBlockState()));
            var snapshot = PlanningSnapshot.forRoute(ROUTE, List.of(BOUNDS, piece));
            var connected = VillagePathConnector.connect(road(5, false), ROUTE, false, snapshot,
                    (x, z) -> 68, (x, z) -> Water.dry(), r -> RoadDataValidator.validateForPublication(r).valid());
            assertTrue(connected.roadSegmentList().getFirst().positions().contains(path.south().atY(0)));
        }
    }

    @Test
    void aLowerApproachChecksItsShoulderAtTheActualGroundHeight() {
        var pathFloor = PATH.below();
        var terminator = new OwnedStructureBox(OWNER, BoundingBox.fromCorners(pathFloor, pathFloor.above()),
                Map.of(pathFloor, Blocks.DIRT_PATH.defaultBlockState()));
        // 此檐口在原入口净空顶以内，却高于下降接坡的实际净空顶。
        var eave = PATH.south(4).east(2).atY(PlanningSnapshot.villageClearanceTop(68));
        var house = new OwnedStructureBox(OWNER, BoundingBox.fromCorners(eave, eave),
                Map.of(eave, Blocks.STONE_BRICKS.defaultBlockState()));
        var snapshot = PlanningSnapshot.forRoute(ROUTE, List.of(BOUNDS, terminator, house));
        var connected = VillagePathConnector.connect(road(5, false), ROUTE, false, snapshot,
                (x, z) -> z <= PATH.getZ() + 4 ? 67 : 68, (x, z) -> Water.dry(),
                r -> RoadDataValidator.validateForPublication(r).valid());
        assertEquals(19, connected.roadSegmentList().size());
        var row = connected.roadSegmentList().stream()
                .filter(station -> station.middlePos().equals(PATH.south(4).above())).findFirst().orElseThrow();
        assertEquals(5, row.positions().size(), "真实接坡净空之上的檐口不能误裁路肩");
    }

    @Test
    void elevatedAndLowerVillagePathsConnectAcrossGradeLimitedApproaches() {
        for (int delta : List.of(-1, 1)) {
            var pathFloor = PATH.above(delta);
            var terminator = new OwnedStructureBox(OWNER, BoundingBox.fromCorners(pathFloor, pathFloor.above()),
                    Map.of(pathFloor, Blocks.DIRT_PATH.defaultBlockState()));
            var snapshot = PlanningSnapshot.forRoute(ROUTE, List.of(BOUNDS, terminator));
            for (boolean reverse : List.of(false, true)) {
                var connected = VillagePathConnector.connect(road(5, reverse), ROUTE, false, snapshot,
                        (x, z) -> z <= PATH.getZ() + 1 ? 68 + delta : 68,
                        (x, z) -> Water.dry(), r -> RoadDataValidator.validateForPublication(r).valid());
                int approach = IntStream.range(0, connected.roadSegmentList().size())
                        .filter(i -> connected.roadSegmentList().get(i).middlePos().getX() == PATH.getX()
                                && connected.roadSegmentList().get(i).middlePos().getZ() == PATH.getZ() + 1)
                        .findFirst().orElseThrow();
                assertEquals(68 + delta, connected.targetY().get(approach));
                assertTrue(RoadDataValidator.validateForPublication(connected).valid());
            }
        }
    }

    @Test
    void twoBlockVillageRiseUsesTheAvailableFifteenBlockRun() {
        var pathFloor = PATH.above(2).north(8);
        var terminator = new OwnedStructureBox(OWNER, BoundingBox.fromCorners(pathFloor, pathFloor.above()),
                Map.of(pathFloor, Blocks.DIRT_PATH.defaultBlockState()));
        var bounds = new OwnedStructureBox(OWNER,
                new BoundingBox(972, 67, -1280, 1091, 79, -1151));
        var snapshot = PlanningSnapshot.forRoute(ROUTE, List.of(bounds, terminator));
        var connected = VillagePathConnector.connect(road(3, false), ROUTE, false, snapshot,
                (x, z) -> z <= pathFloor.getZ() + 1 ? 70 : 68,
                (x, z) -> Water.dry(), r -> RoadDataValidator.validateForPublication(r).valid());

        assertEquals(27, connected.roadSegmentList().size());
        assertEquals(70, connected.targetY().getFirst());
        assertEquals(68, connected.targetY().getLast());
        assertTrue(RoadDataValidator.validateForPublication(connected).valid());
    }

    @Test
    void wallInsideTheWalkableStripOrOverExistingPathKeepsTheMainRoad() {
        var original = road(5, false);
        for (var wall : List.of(PATH.above(), PATH.south(4).east(1).above(), PATH.south(4))) {
            var house = new OwnedStructureBox(OWNER, BoundingBox.fromCorners(wall, wall),
                    Map.of(wall, Blocks.STONE_BRICKS.defaultBlockState()));
            var blocked = PlanningSnapshot.forRoute(ROUTE, List.of(BOUNDS, TERMINATOR, house));
            assertSame(original, VillagePathConnector.connect(original, ROUTE, false, blocked,
                    (x, z) -> 68, (x, z) -> Water.dry(), candidate -> true));
        }
    }

    @Test
    void fixedSpansAtTheVillageBoundaryKeepTheirAnchors() {
        var base = road(5, false);
        for (var type : List.of(SpanType.BRIDGE, SpanType.CULVERT, SpanType.ROAD_CROSSING, SpanType.TUNNEL,
                SpanType.PROTECTED_GAP, SpanType.NETWORK_REUSE, SpanType.JUNCTION_ANCHOR)) {
            var fixed = new RoadData(base.width(), base.roadType(), base.materials(), base.slabMaterials(),
                    base.roadSegmentList(), List.of(new RoadSpan(ENTRY, ENTRY.south(3), type)), base.targetY(),
                    base.ownerA2dKey(), base.ownerB2dKey());
            assertSame(fixed, VillagePathConnector.connect(fixed, ROUTE, false, CLEAR,
                    (x, z) -> 68, (x, z) -> Water.dry(), candidate -> true), type.name());
        }
    }

    @Test
    void missingPathFixedJunctionWaterAndRejectedExtensionKeepOriginalRoad() {
        var original = road(5, true);
        var missing = PlanningSnapshot.forRoute(ROUTE, List.of(BOUNDS));
        assertSame(original, VillagePathConnector.connect(original, ROUTE, false, missing,
                (x, z) -> 68, (x, z) -> Water.dry(), candidate -> true));
        assertSame(original, VillagePathConnector.connect(original, ROUTE, true, CLEAR,
                (x, z) -> 68, (x, z) -> Water.dry(), candidate -> true));
        assertSame(original, VillagePathConnector.connect(original, ROUTE, false, CLEAR,
                (x, z) -> 68, (x, z) -> x == 1071 ? Water.wet(68, 67) : Water.dry(), candidate -> true));
        var uneven = VillagePathConnector.connect(original, ROUTE, false, CLEAR,
                (x, z) -> z == -1154 ? 69 : 68, (x, z) -> Water.dry(),
                candidate -> RoadDataValidator.validateForPublication(candidate).valid());
        assertNotSame(original, uneven);
        assertTrue(RoadDataValidator.validateForPublication(uneven).valid());
        assertSame(original, VillagePathConnector.connect(original, ROUTE, false, CLEAR,
                (x, z) -> 68, (x, z) -> Water.dry(), candidate -> false));
    }
}
