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
        var continuity = RoadPathCalculator.inspectConstructionContinuity(road, emptyLevel(),
                cacheWith(p -> p.getX() == 4 ? 55 : p.getX() == 7 ? 74 : 64), false);
        assertEquals(4, continuity.conflictSegment(), "允许的十格明挖不能掩盖超限填方");

        RoadData gapped = ConstructionHeightRepairer.retainConstructionGaps(road, continuity);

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
        var gapped = ConstructionHeightRepairer.retainConstructionGaps(road, scan);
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
        var continuity = RoadPathCalculator.inspectConstructionContinuity(road, emptyLevel(),
                cacheWith(p -> p.getX() == 4 ? 40 : 64), false);

        assertNull(ConstructionHeightRepairer.retainConstructionGaps(road, continuity));
    }

    @Test
    void nearlyWholeRouteConflictIsNotPublishedAsAUsableRoad() throws Exception {
        RoadData road = flatRoad(9);
        var continuity = RoadPathCalculator.inspectConstructionContinuity(road, emptyLevel(),
                cacheWith(p -> p.getX() > 0 && p.getX() < 8 ? 40 : 64), false);

        assertNull(ConstructionHeightRepairer.retainConstructionGaps(road, continuity));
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
            var gapped = ConstructionHeightRepairer.retainConstructionGaps(road, scan);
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
    void safeFillIsNotGappedAndAnUnresolvedEndpointCannotHideBehindAnotherGap() throws Exception {
        var road = flatRoad(9);
        for (int endpoint : List.of(64, 50)) {
            var scan = RoadPathCalculator.inspectConstructionContinuity(road, emptyLevel(),
                    cacheWith(p -> p.getX() == 0 ? endpoint : p.getX() == 4 ? endpoint - 3 : 64), false);
            assertTrue(scan.requiresRepair());
            assertNull(ConstructionHeightRepairer.retainConstructionGaps(road, scan));
        }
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
