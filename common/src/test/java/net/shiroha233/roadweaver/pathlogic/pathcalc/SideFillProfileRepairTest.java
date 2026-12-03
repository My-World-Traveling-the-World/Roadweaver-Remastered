package net.shiroha233.roadweaver.pathlogic.pathcalc;

import java.util.Collections;
import java.util.List;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.construction.OrdinaryFillPreflight;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator.ConstructionContinuity;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SideFillProfileRepairTest {
    private static final int STATIONS = 21;
    private static final int LOW_SIDE_STATION = 10;

    @Test
    void rechecksSideFillWhenLoweringAlsoReducesTheCrossSectionBudget() {
        var segments = IntStream.range(0, STATIONS).mapToObj(index -> {
            var center = new BlockPos(index, 100, 0);
            return new RoadSegmentPlacement(center, List.of(center.north(), center, center.south()));
        }).toList();
        var road = new RoadData(3, 0, List.of(), List.of(), segments, List.of(),
                Collections.nCopies(STATIONS, 100), 0, 1);
        assertTrue(RoadDataValidator.validateFinalRoad(road).valid());
        var initial = inspectSideFill(road);
        assertEquals(99, initial.sideCaps()[LOW_SIDE_STATION]);
        // 中心填方从三格降到两格时，侧填预算从八格降到五格，才露出下一轮约束。
        var repaired = RoadPathCalculator.repairSideFillProfile(road, initial, new boolean[STATIONS], 1,
                SideFillProfileRepairTest::inspectSideFill);
        assertNotNull(repaired);
        assertEquals(List.of(100, 100, 100, 100, 99, 99, 98, 98, 97, 97, 96,
                97, 97, 98, 98, 99, 99, 100, 100, 100, 100), repaired.targetY());
        assertEquals(road.roadSegmentList(), repaired.roadSegmentList());
        assertTrue(RoadPathCalculator.isBuildableContinuity(inspectSideFill(repaired)));

        var fixed = new boolean[STATIONS];
        fixed[LOW_SIDE_STATION + 3] = true;
        // 第一轮可走到第二步，第二步却会降低固定站，因此整份新剖面必须丢弃。
        assertNull(RoadPathCalculator.repairSideFillProfile(road, initial, fixed, 1, SideFillProfileRepairTest::inspectSideFill));
    }

    private static ConstructionContinuity inspectSideFill(RoadData road) {
        var station = road.roadSegmentList().get(LOW_SIDE_STATION);
        int y = road.targetY().get(LOW_SIDE_STATION);
        var conflict = OrdinaryFillPreflight.deepestConflict(station.middlePos(), station.positions(),
                new int[]{y, y, y}, column -> column.equals(station.middlePos().north()) ? 91 : 97);
        int[] caps = null;
        if (conflict != null) {
            caps = road.targetY().stream().mapToInt(Integer::intValue).toArray();
            caps[LOW_SIDE_STATION] -= conflict.depth() - conflict.limit();
        }
        return new ConstructionContinuity(conflict != null, caps, Math.max(0, y - 97),
                Math.max(0, 97 - y), LOW_SIDE_STATION, 3, new int[]{91});
    }
}
