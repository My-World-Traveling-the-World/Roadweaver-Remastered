package net.shiroha233.roadweaver.pathlogic.tunnel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import org.junit.jupiter.api.Test;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;

/** 核对桥面与隧道的实际几何尺寸。 */
class RoadDeckAndTunnelGeometryTest {

    @Test
    void a1056TailHairpinKeepsItsSectionWhenItsNeighborsShareAColumn() {
        var centers = List.of(new BlockPos(1951, 215, -849),
                new BlockPos(1951, 215, -850), new BlockPos(1951, 216, -849));
        var segment = new RoadSegmentPlacement(centers.get(1),
                List.of(new BlockPos(1951, 0, -850)));
        var section = PlannedSectionBuilder.plannedSection(segment, 1, centers, new int[]{220, 220, 220}, 0);
        assertNotNull(section, "1056第1624站的回头弯不能因两邻站同列拒建");
        assertEquals(Set.of(new BlockPos(1950, 220, -850), new BlockPos(1952, 220, -850)),
                Set.copyOf(section.interior().stream().filter(p -> p.getX() != 1951).toList()));
        assertEquals(Set.of(new BlockPos(1949, 220, -850), new BlockPos(1953, 220, -850)),
                Set.copyOf(section.walls()));
    }

    @Test
    void aDiagonalTunnelBoreKeepsItsLateralOffsetsAtOneProjectionUnitPerStep() {
        // 45度中心线的法向投影为负X加Z。
        List<BlockPos> centers = List.of(new BlockPos(0, 64, 0), new BlockPos(1, 64, 1), new BlockPos(2, 64, 2));
        assertLateralSteps(centers, 1);
    }

    @Test
    void anAxisAlignedTunnelBoreKeepsItsLateralOffsetsAtOneProjectionUnitPerStep() {
        // 沿正X方向时法向为正Z，投影即Z。
        List<BlockPos> centers = List.of(new BlockPos(0, 64, 0), new BlockPos(1, 64, 0), new BlockPos(2, 64, 0));
        assertLateralSteps(centers, 0);
    }

    /** 验证洞体、净空列和衬墙的横向距离。斜向法线须归一，避免偏移翻倍并在衬墙内侧留下天然石脊。 */
    private static void assertLateralSteps(List<BlockPos> centers, int axis) {
        BlockPos middle = centers.get(centers.size() / 2);
        RoadSegmentPlacement segment = new RoadSegmentPlacement(middle, List.of(middle));
        int[] profile = new int[centers.size()];
        java.util.Arrays.fill(profile, 64);
        PlannedSection section =
                PlannedSectionBuilder.plannedSection(segment, centers.size() / 2, centers, profile, 0);
        assertNotNull(section, "a three-station centre line must produce a section");

        int nx = axis == 0 ? 0 : -1;
        int nz = axis == 0 ? 1 : 1;
        Set<Integer> interior = new HashSet<>();
        for (BlockPos pos : section.interior()) {
            interior.add(Math.abs(pos.getX() * nx + pos.getZ() * nz));
        }
        Set<Integer> walls = new HashSet<>();
        for (BlockPos pos : section.walls()) {
            walls.add(Math.abs(pos.getX() * nx + pos.getZ() * nz));
        }
        assertEquals(Set.of(0, RoadTunnelBuilder.SIDE_CLEARANCE), interior,
                "clearance columns must sit at exactly one projection unit");
        assertEquals(Set.of(RoadTunnelBuilder.WALL_OFFSET), walls,
                "wall columns must sit at exactly WALL_OFFSET projection units");
    }

    @Test
    void anUnderseaTunnelAlwaysLeavesRockBetweenItsRoofAndTheWater() {
        for (int oceanFloorWg : new int[] {40, 62, 63, 100}) {
            int roadY = net.shiroha233.roadweaver.pathfinding.UnderseaTunnelPlanner.underseaRoadY(oceanFloorWg);
            int roofY = roadY + RoadTunnelBuilder.roofOffset();
            int topmostSolid = oceanFloorWg - 1;
            assertEquals(RoadTunnelBuilder.ROCKS_ABOVE_ROOF, topmostSolid - roofY,
                    "the roof must keep ROCKS_ABOVE_ROOF solid blocks under the first water block");
        }
    }

    @Test
    void aFlatCrossSectionTakesTheCentreColumnNotTheMedian() {
        // 坡道两侧列投影到中心线的位置有差别，旧中位数可能交替选中两侧，形成0、1、0、1的铺面抖动。

        int[] profile = {64, 65, 64};
        int[] terrain = {64, 65, 64};
        RoadConstructionSafety.resolveRoadCrossSection(profile, terrain, 1);
        assertEquals(65, profile[0]);
        assertEquals(65, profile[2]);
        // 缺少中心站索引时保留原中位数处理。
        int[] median = {64, 65, 64};
        RoadConstructionSafety.resolveRoadCrossSection(median, terrain);
        assertEquals(64, median[0]);
    }
}
