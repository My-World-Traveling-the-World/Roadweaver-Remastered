/* 文件职责：通过末次修坡入口验证固定端点、工程跨度和保护缺口的高程归属。 */
package net.shiroha233.roadweaver.pathlogic.validation;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.junit.jupiter.api.Assertions.*;

class FinalRoadHeightRepairTest {
    @BeforeAll
    static void initializeRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void insufficientDistanceKeepsBothEndpointsAndRetainsPartialApproaches() {
        var road = road(List.of(64, 66, 68, 70, 72, 74, 76, 78), null, 0, 0);
        var repaired = RoadDataValidator.repairFinalHeightSteps(road);
        assertEquals(road.targetY().getFirst(), repaired.targetY().getFirst());
        assertEquals(road.targetY().getLast(), repaired.targetY().getLast());
        assertTrue(repaired.hasProtectedGap());
        assertTrue(RoadDataValidator.isValidFinalRoad(repaired));
    }

    @Test
    void feasibleOrdinarySlopeIsRepairedBetweenItsOriginalEndpoints() {
        var heights = oscillating(40);
        heights.set(39, 68);
        heights.set(38, 66);
        var road = road(heights, null, 0, 0);
        assertEquals("invalid-height-step", RoadDataValidator.validateFinalRoad(road).reason());
        var repaired = RoadDataValidator.repairFinalHeightSteps(road);
        assertTrue(RoadDataValidator.isValidFinalRoad(repaired));
        assertEquals(64, repaired.targetY().getFirst());
        assertEquals(68, repaired.targetY().getLast());
        assertTrue(repaired.spans().isEmpty());
        assertNotEquals(road.targetY(), repaired.targetY());
    }

    @ParameterizedTest
    @EnumSource(SpanType.class)
    void everySpanKeepsItsStationsWhileOrdinaryApproachesAreRepaired(SpanType type) {
        var heights = oscillating(40);
        for (int i = 0; i < heights.size(); i++) heights.set(i, 132 - heights.get(i));
        for (int i = 6; i <= 8; i++) heights.set(i, 64);
        var road = road(heights, type, 6, 8);
        assertEquals("invalid-height-step", RoadDataValidator.validateFinalRoad(road).reason());
        var repaired = RoadDataValidator.repairFinalHeightSteps(road);
        assertTrue(RoadDataValidator.isValidFinalRoad(repaired), type.toString());
        assertEquals(road.targetY().subList(6, 9), repaired.targetY().subList(6, 9));
        assertEquals(road.targetY().getFirst(), repaired.targetY().getFirst());
        assertEquals(road.targetY().getLast(), repaired.targetY().getLast());
        assertEquals(road.spans(), repaired.spans());
    }

    @Test
    void aFewTwoBlockStepsAreAcceptedWithinTheExistingExceptionBudget() {
        var heights = List.of(100, 100, 100, 102, 102, 102);
        for (var slope : List.of(heights, heights.reversed())) {
            var cliff = road(slope, null, 0, 0);
            var result = RoadDataValidator.validateForPublication(cliff);
            assertTrue(result.valid(), result::detail);
            var repaired = FinalRoadHeightRepair.repair(cliff, p -> 101);
            assertTrue(RoadDataValidator.validateForPublication(repaired).valid());
            assertEquals(slope.getFirst(), repaired.targetY().getFirst());
            assertEquals(slope.getLast(), repaired.targetY().getLast());
            assertTrue(repaired.spans().isEmpty());
        }
    }

    @Test
    void fourthAdjacentTwoBlockStepStillUsesTheExistingLimit() {
        var road = road(List.of(100, 102, 100, 102, 100), null, 0, 0);
        assertEquals("invalid-height-step", RoadDataValidator.validateFinalRoad(road).reason());
    }

    @Test
    void tenBlocksOfRiseCanUseThreeTwoBlockStepsWithoutCreatingAGap() {
        var road = road(List.of(64, 66, 68, 70, 70, 70, 72, 72, 74), null, 0, 0);
        assertEquals("invalid-height-step", RoadDataValidator.validateFinalRoad(road).reason());
        var repaired = RoadDataValidator.repairFinalHeightSteps(road);
        assertEquals(64, repaired.targetY().getFirst());
        assertEquals(74, repaired.targetY().getLast());
        assertFalse(repaired.hasProtectedGap());
        long twoBlockSteps = java.util.stream.IntStream.range(1, repaired.targetY().size())
                .filter(index -> Math.abs(repaired.targetY().get(index) - repaired.targetY().get(index - 1)) == 2)
                .count();
        assertTrue(twoBlockSteps <= RoadConstants.MAX_HEIGHT_STEP_EXCEPTIONS);
        assertTrue(RoadDataValidator.validateForPublication(repaired).valid());
    }

    @Test
    void existingProtectedGapSeparatesTwoIndependentApproachProfiles() {
        var heights = oscillating(40);
        for (int i = 18; i <= 20; i++) heights.set(i, 90);
        var road = road(heights, SpanType.PROTECTED_GAP, 18, 20);
        var repaired = RoadDataValidator.repairFinalHeightSteps(road);
        assertTrue(RoadDataValidator.isValidFinalRoad(repaired));
        assertEquals(List.of(90, 90, 90), repaired.targetY().subList(18, 21));
        assertEquals(road.spans(), repaired.spans());
        assertNotEquals(road.targetY().subList(0, 18), repaired.targetY().subList(0, 18));
        assertNotEquals(road.targetY().subList(21, 40), repaired.targetY().subList(21, 40));
    }

    private static ArrayList<Integer> oscillating(int size) {
        var heights = new ArrayList<Integer>();
        for (int i = 0; i < size; i++) heights.add(64 + (i % 2) * 2);
        heights.set(size - 1, 64);
        return heights;
    }

    @Test
    void highFixedBridgeCannotRaiseOrdinaryApproachBeyondConstructionLimit() {
        var heights = new ArrayList<>(java.util.Collections.nCopies(35, 64));
        for (int i = 16; i <= 18; i++) heights.set(i, 76);
        var original = road(heights, SpanType.BRIDGE, 16, 18);
        var repaired = FinalRoadHeightRepair.repair(original, position -> 64);
        assertTrue(repaired.hasProtectedGap());
        assertTrue(RoadDataValidator.isValidFinalRoad(repaired));
        assertEquals(original.targetY().subList(16, 19), repaired.targetY().subList(16, 19));
        var masks = net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks.of(repaired, 0);
        for (int i = 0; i < heights.size(); i++) {
            if (!masks.protectedGapAt(i) && (i < 16 || i > 18)) assertTrue(repaired.targetY().get(i) <= 72);
        }
    }

    @Test
    void precomputedCenterHeightsCannotHideExcessiveFill() {
        var heights = new ArrayList<>(java.util.Collections.nCopies(35, 64));
        for (int i = 16; i <= 18; i++) heights.set(i, 76);
        var base = road(heights, SpanType.BRIDGE, 16, 18);
        var raisedCenters = base.roadSegmentList().stream().map(segment -> {
            var center = segment.middlePos().atY(76);
            return new RoadSegmentPlacement(center, List.of(center));
        }).toList();
        var span = new RoadSpan(raisedCenters.get(16).middlePos(), raisedCenters.get(18).middlePos(), SpanType.BRIDGE);
        var original = new RoadData(base.width(), base.roadType(), base.materials(), base.slabMaterials(),
                raisedCenters, List.of(span), heights, base.ownerA2dKey(), base.ownerB2dKey());
        var repaired = FinalRoadHeightRepair.repair(original, position -> 64);
        assertTrue(repaired.hasProtectedGap());
        assertTrue(RoadDataValidator.isValidFinalRoad(repaired));
        assertFalse(RoadDataValidator.isValidFinalRoad(original));
    }

    @Test
    void staleCenterHeightsDoNotRejectABuildableApproach() {
        var heights = oscillating(40);
        heights.set(39, 68);
        var base = road(heights, null, 0, 0);
        var lowCenters = base.roadSegmentList().stream().map(segment -> {
            var center = segment.middlePos().atY(20);
            return new RoadSegmentPlacement(center, List.of(center));
        }).toList();
        var original = new RoadData(base.width(), base.roadType(), base.materials(), base.slabMaterials(),
                lowCenters, List.of(), heights, base.ownerA2dKey(), base.ownerB2dKey());
        var repaired = FinalRoadHeightRepair.repair(original, position -> 64);
        assertNotSame(original, repaired);
        assertTrue(RoadDataValidator.isValidFinalRoad(repaired));
        assertTrue(repaired.targetY().stream().allMatch(y -> y >= 64 && y <= 72));
    }

    @Test
    void ambiguousFoldedSpanKeepsCandidateForRouteRecovery() {
        int[] xs = {0, 1, 2, 3, 4, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15};
        var stations = new ArrayList<RoadSegmentPlacement>();
        var heights = new ArrayList<Integer>();
        for (int i = 0; i < xs.length; i++) {
            var center = new BlockPos(xs[i], 64, 0);
            stations.add(new RoadSegmentPlacement(center, List.of(center)));
            heights.add(i >= 8 && i < xs.length - 1 ? 64 + (i % 2) * 2 : 64);
        }
        var span = new RoadSpan(new BlockPos(3, 64, 0), new BlockPos(4, 64, 0), SpanType.BRIDGE);
        var road = new RoadData(3, 0, List.of(), List.of(), stations, List.of(span), heights, 1, 2);
        assertSame(road, assertDoesNotThrow(() -> RoadDataValidator.repairFinalHeightSteps(road)));
    }

    @Test
    void isolatedUnbuildableStationBetweenGapsReturnsToRouteRecovery() {
        var heights = new ArrayList<>(java.util.Collections.nCopies(10, 76));
        heights.set(9, 80);
        var base = road(heights, SpanType.BRIDGE, 0, 3);
        var centers = base.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        var spans = new ArrayList<>(base.spans());
        spans.add(new RoadSpan(centers.get(4), centers.get(4), SpanType.PROTECTED_GAP));
        spans.add(new RoadSpan(centers.get(6), centers.get(6), SpanType.PROTECTED_GAP));
        var original = new RoadData(base.width(), base.roadType(), base.materials(), base.slabMaterials(),
                base.roadSegmentList(), spans, heights, base.ownerA2dKey(), base.ownerB2dKey());
        assertEquals("height-step-over-hard-limit", RoadDataValidator.validateFinalRoad(original).reason());
        var repaired = assertDoesNotThrow(() -> FinalRoadHeightRepair.repair(original, position -> 64));
        assertTrue(RoadDataValidator.isValidFinalRoad(repaired));
        assertTrue(net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks.of(repaired, 0).protectedGapAt(5));
    }

    private static RoadData road(List<Integer> heights, SpanType type, int first, int last) {
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int i = 0; i < heights.size(); i++) {
            var center = new BlockPos(i, 64, 0);
            stations.add(new RoadSegmentPlacement(center, List.of(center)));
        }
        List<RoadSpan> spans = type == null ? List.of() : List.of(new RoadSpan(
                stations.get(first).middlePos(), stations.get(last).middlePos(), type));
        return new RoadData(3, 0, List.of(), List.of(), stations, spans, heights, 1, 2);
    }
}
