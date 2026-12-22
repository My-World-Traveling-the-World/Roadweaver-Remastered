package net.shiroha233.roadweaver.pathlogic.pathcalc;

import java.util.Collections;
import java.util.List;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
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
        var road = flatRoad(100);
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

    @Test
    void oneBlockLiftMakesSideFillBuildableWithoutLoweringTheTunnelMouth() {
        var road = flatRoad(367);
        var fixed = new boolean[STATIONS];
        fixed[LOW_SIDE_STATION - 2] = true;
        // 复现第 224 站的中心和低侧高差。原方案降两格会连带降固定洞口。
        var initial = inspectSideFill(road, 365, 360);
        assertEquals(365, initial.sideCaps()[LOW_SIDE_STATION]);
        assertNull(OrdinaryFillPreflight.lowerNearConflicts(
                road.targetY().stream().mapToInt(Integer::intValue).toArray(), initial.sideCaps(), fixed, 1, 1));
        var repaired = RoadPathCalculator.repairSideFillProfile(road, initial, fixed, 1,
                candidate -> inspectSideFill(candidate, 365, 360));
        assertNotNull(repaired);
        assertEquals(368, repaired.targetY().get(LOW_SIDE_STATION));
        assertEquals(367, repaired.targetY().get(LOW_SIDE_STATION - 2));
        assertTrue(RoadPathCalculator.isBuildableContinuity(inspectSideFill(repaired, 365, 360)));
        // 再深一格时，即使抬升也超出既有上限，应保留失败结果。
        assertNull(RoadPathCalculator.repairSideFillProfile(road, inspectSideFill(road, 365, 359), fixed, 1,
                candidate -> inspectSideFill(candidate, 365, 359)));
    }

    private static RoadData flatRoad(int y) {
        return flatRoad(y, STATIONS);
    }

    @Test
    void stackedTunnelOnlyBypassesItsOwnRoadLeg() {
        var stations = new java.util.ArrayList<RoadSegmentPlacement>();
        for (int y : new int[]{100, 120}) {
            for (int x = 0; x < 3; x++) {
                var center = new BlockPos(x, y, 0);
                stations.add(new RoadSegmentPlacement(center, List.of(center)));
            }
        }
        var tunnel = new RoadSpan(stations.get(3).middlePos(), stations.get(5).middlePos(), SpanType.TUNNEL);
        var road = new RoadData(1, 0, List.of(), List.of(), stations, List.of(tunnel),
                stations.stream().map(s -> s.middlePos().getY()).toList(), 0, 1);
        assertArrayEquals(new boolean[]{false, false, false, true, true, true},
                RoadPathCalculator.physicalBypassMask(road));
    }

    @Test
    void rerouteRegradingLocksDistantStationsAndTheExistingTunnel() {
        var road = flatRoad(100, 85);
        var before = road.roadSegmentList();
        var shifted = new java.util.ArrayList<>(before);
        var center = shifted.get(42).middlePos().south();
        shifted.set(42, new RoadSegmentPlacement(center, List.of(center.north(), center, center.south())));
        var tunnel = new RoadSpan(before.get(49).middlePos(), before.get(51).middlePos(), SpanType.TUNNEL);
        var bridge = new RoadSpan(before.get(58).middlePos(), before.get(61).middlePos(), SpanType.BRIDGE);
        var detour = new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                shifted, List.of(tunnel, bridge), road.targetY(), road.ownerA2dKey(), road.ownerB2dKey());
        var fixed = PathFinalizeOps.detourFixedStations(road, detour);
        assertTrue(fixed[0]);
        assertTrue(fixed[9]);
        assertFalse(fixed[10]);
        assertFalse(fixed[42]);
        assertTrue(fixed[50]);
        assertFalse(fixed[53]);
        assertTrue(fixed[54]);
        assertTrue(fixed[65]);
        assertFalse(fixed[66]);
        assertFalse(fixed[74]);
        assertTrue(fixed[75]);
        assertTrue(fixed[84]);
    }

    private static RoadData flatRoad(int y, int stations) {
        var segments = IntStream.range(0, stations).mapToObj(index -> {
            var center = new BlockPos(index, y, 0);
            return new RoadSegmentPlacement(center, List.of(center.north(), center, center.south()));
        }).toList();
        return new RoadData(3, 0, List.of(), List.of(), segments, List.of(), Collections.nCopies(stations, y), 0, 1);
    }

    private static ConstructionContinuity inspectSideFill(RoadData road) {
        return inspectSideFill(road, 97, 91);
    }

    private static ConstructionContinuity inspectSideFill(RoadData road, int centerY, int sideY) {
        var station = road.roadSegmentList().get(LOW_SIDE_STATION);
        int y = road.targetY().get(LOW_SIDE_STATION);
        var conflict = OrdinaryFillPreflight.deepestConflict(station.middlePos(), station.positions(),
                new int[]{y, y, y}, column -> column.equals(station.middlePos().north()) ? sideY : centerY);
        int[] caps = null;
        if (conflict != null) {
            caps = road.targetY().stream().mapToInt(Integer::intValue).toArray();
            caps[LOW_SIDE_STATION] -= conflict.depth() - conflict.limit();
        }
        return new ConstructionContinuity(conflict != null, caps, LOW_SIDE_STATION,
                conflict == null ? 0 : conflict.reliefLift(), Math.max(0, y - centerY),
                Math.max(0, centerY - y), LOW_SIDE_STATION, 3, new int[]{sideY}, null);
    }
}
