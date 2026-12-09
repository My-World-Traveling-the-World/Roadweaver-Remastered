/* 文件职责：通过末次修坡入口验证固定端点、工程跨度和保护缺口的高程归属。 */
package net.shiroha233.roadweaver.pathlogic.validation;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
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
    void insufficientDistanceKeepsBothEndpointsAndDoesNotInventAGap() {
        var road = road(List.of(64, 66, 68, 70, 72, 74, 76, 78), null, 0, 0);
        var repaired = RoadDataValidator.repairFinalHeightSteps(road);
        assertEquals(road.targetY().getFirst(), repaired.targetY().getFirst());
        assertEquals(road.targetY().getLast(), repaired.targetY().getLast());
        assertEquals(road.spans(), repaired.spans(), "坡道长度不足不能凭空标保护缺口");
        assertFalse(RoadDataValidator.isValidFinalRoad(repaired));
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
    void fixedEndpointsCanUseTheExistingLimitedTwoBlockTransitions() {
        var road = road(List.of(64, 66, 68, 70, 70, 70, 72, 72, 74), null, 0, 0);
        assertEquals("invalid-height-step", RoadDataValidator.validateFinalRoad(road).reason());
        var repaired = RoadDataValidator.repairFinalHeightSteps(road);
        assertTrue(RoadDataValidator.isValidFinalRoad(repaired));
        assertEquals(64, repaired.targetY().getFirst());
        assertEquals(74, repaired.targetY().getLast());
        int exceptions = 0;
        for (int i = 1; i < repaired.targetY().size(); i++) {
            if (Math.abs(repaired.targetY().get(i) - repaired.targetY().get(i - 1)) == 2) exceptions++;
        }
        assertEquals(2, exceptions, "八段提升十格只需要两次现有允许的两格过渡");
        assertTrue(repaired.spans().isEmpty());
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
