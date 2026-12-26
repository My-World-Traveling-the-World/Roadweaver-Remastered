/* 文件职责：通过真实施工列扫描验证挖填局修失败时的缺口定位和跨度边界。 */
package net.shiroha233.roadweaver.pathlogic.pathcalc;

import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static net.shiroha233.roadweaver.pathlogic.pathcalc.ConstructionContinuityInspectorTest.cacheWith;
import static net.shiroha233.roadweaver.pathlogic.pathcalc.ConstructionContinuityInspectorTest.emptyLevel;

class ConstructionHeightGapFallbackTest {
    @BeforeAll
    static void initializeRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void failedEarthworkRepairKeepsTheRestOfTheRoadAndPublishesOneReasonedGap() throws Exception {
        RoadData road = flatRoad(9);
        var level = emptyLevel();
        var cache = cacheWith(p -> p.getX() == 4 ? 55 : p.getX() == 7 ? 74 : 64);
        var continuity = RoadPathCalculator.inspectConstructionContinuity(road, level, cache, false);
        assertEquals(4, continuity.conflictSegment(), "允许的十格明挖不能掩盖超限填方");

        RoadData gapped = ConstructionHeightRepairer.retainConstructionGaps(road, continuity,
                candidate -> RoadPathCalculator.inspectConstructionContinuity(candidate, level, cache, false));

        assertNotNull(gapped);
        assertEquals(road.roadSegmentList(), gapped.roadSegmentList());
        assertEquals(List.of(new RoadSpan(
                road.roadSegmentList().get(4).middlePos(),
                road.roadSegmentList().get(4).middlePos(),
                SpanType.PROTECTED_GAP,
                "construction-height-limit")), gapped.spans());
        assertTrue(RoadDataValidator.validateForPublication(gapped).valid());
    }

    @Test
    void gapNextToBridgePreservesBothPhysicalEndpointsAndTheExistingWallReason() throws Exception {
        var base = flatRoad(15);
        var centers = base.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        var bridge = new RoadSpan(centers.get(4), centers.get(8), SpanType.BRIDGE);
        var wall = new RoadSpan(centers.get(11), centers.get(12), SpanType.PROTECTED_GAP, "wall-biome");
        var road = new RoadData(1, 0, List.of(), List.of(), base.roadSegmentList(), List.of(bridge, wall),
                base.targetY(), 0, 1);
        var cache = cacheWith(p -> switch (p.getX()) {
            case 4, 8, 9, 11 -> 40;
            default -> 64;
        });
        var level = emptyLevel();
        var scan = RoadPathCalculator.inspectConstructionContinuity(road, level, cache, false);
        var gapped = ConstructionHeightRepairer.retainConstructionGaps(road, scan,
                candidate -> RoadPathCalculator.inspectConstructionContinuity(candidate, level, cache, false));
        assertNotNull(gapped);
        assertEquals(List.of(bridge, wall, new RoadSpan(centers.get(9), centers.get(9),
                SpanType.PROTECTED_GAP, "construction-height-limit")), gapped.spans());
        assertTrue(RoadPathCalculator.hasBuildableConstructionHeight(gapped, level, cache));
    }

    @Test
    void physicalSpanFailureDoesNotTurnTheBridgeIntoAnOrdinaryGap() throws Exception {
        RoadData base = flatRoad(9);
        var centers = base.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        RoadData road = new RoadData(base.width(), base.roadType(), base.materials(), base.slabMaterials(),
                base.roadSegmentList(), List.of(new RoadSpan(centers.get(3), centers.get(5), SpanType.BRIDGE)),
                base.targetY(), base.ownerA2dKey(), base.ownerB2dKey());
        var level = emptyLevel();
        var cache = cacheWith(p -> p.getX() == 4 ? 40 : 64);
        var continuity = RoadPathCalculator.inspectConstructionContinuity(road, level, cache, false);

        assertNull(ConstructionHeightRepairer.retainConstructionGaps(road, continuity,
                candidate -> RoadPathCalculator.inspectConstructionContinuity(candidate, level, cache, false)));
    }

    @Test
    void nearlyWholeRouteConflictIsNotPublishedAsAUsableRoad() throws Exception {
        RoadData road = flatRoad(9);
        var level = emptyLevel();
        var cache = cacheWith(p -> p.getX() > 0 && p.getX() < 8 ? 40 : 64);
        var continuity = RoadPathCalculator.inspectConstructionContinuity(road, level, cache, false);

        assertNull(ConstructionHeightRepairer.retainConstructionGaps(road, continuity,
                candidate -> RoadPathCalculator.inspectConstructionContinuity(candidate, level, cache, false)));
    }

    @Test
    void separateShoulderCutsUseActualStationHeightsAndKeepTheTenBlockBoundary() throws Exception {
        var centers = flatRoad(15).roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        var level = emptyLevel();
        for (var order : List.of(centers, centers.reversed())) {
            var columns = order.stream().map(p -> new RoadSegmentPlacement(p, List.of(p.north(), p, p.south()))).toList();
            var road = new RoadData(3, 0, List.of(), List.of(), columns, List.of(),
                    java.util.Collections.nCopies(columns.size(), 64), 0, 1);
            var cache = cacheWith(p -> p.getZ() != 1 ? 64 : switch (p.getX()) {
                case 2, 3 -> 75;
                case 7 -> 74;
                case 12 -> 79;
                default -> 64;
            });
            var scan = RoadPathCalculator.inspectConstructionContinuity(road, level, cache, false);
            var gapped = ConstructionHeightRepairer.retainConstructionGaps(road, scan,
                    candidate -> RoadPathCalculator.inspectConstructionContinuity(candidate, level, cache, false));
            assertNotNull(gapped);
            assertEquals(2, gapped.spans().size());
            var mask = RoadPathCalculator.physicalBypassMask(gapped);
            for (int i = 0; i < order.size(); i++) {
                assertEquals(List.of(2, 3, 12).contains(order.get(i).getX()), mask[i]);
            }
            assertTrue(RoadPathCalculator.hasBuildableConstructionHeight(gapped, level, cache));
        }
    }

    @Test
    void newGapRechecksTheChangedDiagonalPavingBeforeKeepingTheRoute() throws Exception {
        var centers = java.util.stream.IntStream.range(0, 15)
                .mapToObj(i -> new BlockPos(i * 2, 64 + i / 3, i)).toList();
        var segments = net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor.rasterizeStations(centers, 5);
        var heights = centers.stream().map(BlockPos::getY).toList();
        var road = new RoadData(5, 0, List.of(), List.of(), segments, List.of(), heights, 0, 1);
        var masks = net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks.of(road, 0);
        var terrain = new java.util.HashMap<Long, Integer>();
        for (int i = 0; i < centers.size(); i++) {
            var paving = net.shiroha233.roadweaver.pathlogic.construction.RoadConstructionVolumePlanner
                    .ordinaryRoadHeights(centers, heights.stream().mapToInt(Integer::intValue).toArray(), masks, segments.get(i), i);
            for (int j = 0; j < paving.length; j++) {
                var pos = segments.get(i).positions().get(j);
                terrain.merge(net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample.key(
                        pos.getX(), pos.getZ()), paving[j] + 10, Math::min);
            }
        }
        for (var center : centers) {
            terrain.put(net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample.key(
                    center.getX(), center.getZ()), center.getY());
        }
        var gap = centers.get(3);
        terrain.put(net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample.key(gap.getX(), gap.getZ()), gap.getY() - 9);
        var cache = cacheWith(p -> terrain.getOrDefault(
                net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample.key(p.getX(), p.getZ()), 64));
        var level = emptyLevel();
        for (var order : List.of(segments, segments.reversed())) {
            var orderedHeights = order.stream().map(segment -> segment.middlePos().getY()).toList();
            var ordered = new RoadData(5, 0, List.of(), List.of(), order, List.of(), orderedHeights, 0, 1);
            var scan = RoadPathCalculator.inspectConstructionContinuity(ordered, level, cache, false);
            assertEquals(gap, order.get(scan.conflictSegment()).middlePos());
            var singleGap = new RoadData(5, 0, List.of(), List.of(), order,
                    List.of(new RoadSpan(gap, gap, SpanType.PROTECTED_GAP, "construction-height-limit")), orderedHeights, 0, 1);
            assertFalse(RoadPathCalculator.hasBuildableConstructionHeight(singleGap, level, cache),
                    "只跳过原冲突站后，邻站的对角路面下降会把十格明挖变成十一格");

            var gapped = ConstructionHeightRepairer.retainConstructionGaps(ordered, scan,
                    candidate -> RoadPathCalculator.inspectConstructionContinuity(candidate, level, cache, false));
            assertNotNull(gapped);
            assertTrue(RoadPathCalculator.hasBuildableConstructionHeight(gapped, level, cache));
            assertTrue(RoadDataValidator.validateForPublication(gapped).valid());
            assertTrue(gapped.spans().stream().allMatch(span -> "construction-height-limit".equals(span.reason())));
        }
    }

    @Test
    void safeFillIsKeptAndOrdinaryEndpointEarthworkCanLeaveALocalGap() throws Exception {
        var road = flatRoad(9);
        var level = emptyLevel();
        for (int endpoint : List.of(64, 50)) {
            var cache = cacheWith(p -> p.getX() == 0 ? endpoint : p.getX() == 4 ? endpoint - 3 : 64);
            var scan = RoadPathCalculator.inspectConstructionContinuity(road, level, cache, false);
            assertTrue(scan.requiresRepair());
            var gapped = ConstructionHeightRepairer.retainConstructionGaps(road, scan,
                    candidate -> RoadPathCalculator.inspectConstructionContinuity(candidate, level, cache, false));
            if (endpoint == 64) {
                assertNull(gapped, "施工硬限内的填方无需留缺口");
            } else {
                assertNotNull(gapped);
                var masks = net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks.of(gapped, 0);
                assertTrue(masks.protectedGapAt(0));
                assertTrue(masks.protectedGapAt(4));
                assertTrue(RoadPathCalculator.hasBuildableConstructionHeight(gapped, level, cache));
            }
        }
    }

    @Test
    void fourConsecutiveBuildableStationsAreKeptButTheActualJunctionIsNotErased() throws Exception {
        var road = flatRoad(5);
        var level = emptyLevel();
        var cache = cacheWith(p -> p.getX() == 0 ? 50 : 64);
        var scan = RoadPathCalculator.inspectConstructionContinuity(road, level, cache, false);
        var gapped = ConstructionHeightRepairer.retainConstructionGaps(road, scan,
                candidate -> RoadPathCalculator.inspectConstructionContinuity(candidate, level, cache, false));
        assertNotNull(gapped);
        assertEquals(List.of(new RoadSpan(road.roadSegmentList().getFirst().middlePos(),
                road.roadSegmentList().getFirst().middlePos(), SpanType.PROTECTED_GAP,
                "construction-height-limit")), gapped.spans());
        var endpoint = road.roadSegmentList().getFirst().middlePos();
        var junction = new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                road.roadSegmentList(), List.of(new RoadSpan(endpoint, endpoint, SpanType.JUNCTION_ANCHOR)),
                road.targetY(), road.ownerA2dKey(), road.ownerB2dKey());
        var junctionScan = RoadPathCalculator.inspectConstructionContinuity(junction, level, cache, false);
        assertNull(ConstructionHeightRepairer.retainConstructionGaps(junction, junctionScan,
                candidate -> RoadPathCalculator.inspectConstructionContinuity(candidate, level, cache, false)));
    }

    private static RoadData flatRoad(int stations) {
        var segments = java.util.stream.IntStream.range(0, stations)
                .mapToObj(index -> {
                    var center = new BlockPos(index, 64, 0);
                    return new RoadSegmentPlacement(center, List.of(center));
                }).toList();
        return new RoadData(1, 0, List.of(), List.of(), segments, List.of(),
                java.util.Collections.nCopies(stations, 64), 0, 1);
    }
}
