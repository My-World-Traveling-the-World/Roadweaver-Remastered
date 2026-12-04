package net.shiroha233.roadweaver.pathfinding.sampling;

import java.util.List;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.PlannedRoute;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ExactCrossingSeedsTest {
    @Test
    void aShortPlannedTunnelKeepsItsRampOnlyWithEnoughCover() {
        var positions = List.of(new BlockPos(0, 64, 0), new BlockPos(4, 65, 0),
                new BlockPos(8, 66, 0), new BlockPos(12, 67, 0), new BlockPos(16, 68, 0));
        var modes = List.of(PlannedRoute.Mode.ROAD, PlannedRoute.Mode.ROAD, PlannedRoute.Mode.ROAD,
                PlannedRoute.Mode.TUNNEL, PlannedRoute.Mode.ROAD);
        var path = new PlannedRoute(positions, modes);
        int[] ground = {64, 64, 64, 80, 68};
        int[] target = ground.clone();
        boolean[] tunnel = new boolean[ground.length], wet = new boolean[ground.length];
        // 四格粗网格只有一站落到山心，连续三站的旧判据会丢掉有实测覆土的洞。
        AccuratePathHeightResolver.applyPlannedDryTerrain(path, ground, wet, target, tunnel, 8, 2);
        assertArrayEquals(new boolean[]{false, false, false, true, false}, tunnel);
        assertArrayEquals(new int[]{64, 65, 66, 80, 68}, target);

        ground[3] = 72;
        target = ground.clone();
        AccuratePathHeightResolver.applyPlannedDryTerrain(path, ground, wet, target, tunnel, 8, 2);
        assertFalse(tunnel[3]);
        assertArrayEquals(ground, target, "洞身精采不通过，相关填方一起撤销");

        ground[3] = 80;
        wet[3] = true;
        target = ground.clone();
        AccuratePathHeightResolver.applyPlannedDryTerrain(path, ground, wet, target, tunnel, 8, 2);
        assertFalse(tunnel[3]);
        assertArrayEquals(ground, target, "发现水文变化时继续由跨越规则处理");
    }

    @Test
    void waterAndTunnelShareAnApproachWithoutLoweringTheDeck() {
        // 水边紧贴低洞身时，为桥面保留净空，同时需要几站引坡。
        int[] target = {52, 52, 52, 65, 65, 52, 52, 52};
        boolean[] crossing = {false, false, false, true, true, false, false, false};
        boolean[] tunnel = {true, true, true, false, false, true, true, true};
        var profile = net.shiroha233.roadweaver.pathlogic.grade.RoadGradePlanner
                .planContinuousCrossingProfile(target, crossing, 1, true, tunnel, null, false);
        assertTrue(profile[3] >= 65 && profile[4] >= 65);
        for (int i = 1; i < profile.length; i++) assertTrue(Math.abs(profile[i] - profile[i - 1]) <= 1);
        for (int i = 2; i < profile.length; i++) assertTrue(Math.abs(profile[i] - profile[i - 2]) <= 1);
    }

    @Test
    void dryNotchUsesBothBanksButHighSpurDoesNotBecomeCrossing() {
        List<BlockPos> path = IntStream.range(0, 9).mapToObj(i -> new BlockPos(i, 80, 0)).toList();
        // 两岸各有三格稳地，只有中段突然下凹才允许抬升；一个山尖不能创造另一侧岸。
        boolean[] wet = new boolean[9], tunnel = new boolean[9], splits = new boolean[9];
        int[] ground = {80, 80, 80, 80, 55, 80, 80, 80, 80};
        int[] target = ground.clone();
        AccuratePathHeightResolver.applyCrossings(path, ground, new int[9], wet, tunnel, target, splits, 6, 12);
        assertEquals(80, target[4]);
        assertTrue(splits[4]);
        int[] peak = {64, 64, 64, 64, 85, 64, 64, 64, 64};
        splits = new boolean[9];
        target = peak.clone();
        AccuratePathHeightResolver.applyCrossings(path, peak, new int[9], wet, tunnel, target, splits, 6, 12);
        assertArrayEquals(peak, target);
        for (boolean split : splits) assertFalse(split);
    }

    @Test
    void dryCrossingLimitMeasuresTheGapWithoutChargingForTheBanks() {
        int[] ground = {80, 80, 80, 80, 20, 20, 20, 20, 80, 80, 80, 80};
        var path = IntStream.range(0, ground.length).mapToObj(x -> new BlockPos(x, ground[x], 0)).toList();
        for (int width : new int[]{3, 4}) {
            // 用同一块四格深沟对拍精采口径，只有把岸排除在沟宽外才会在四格档抬升。
            var target = ground.clone();
            var crossing = new boolean[ground.length];
            AccuratePathHeightResolver.applyCrossings(path, ground, new int[ground.length],
                    new boolean[ground.length], new boolean[ground.length], target, crossing, 6, width);
            assertEquals(width == 4 ? 80 : 20, target[4]);
            assertEquals(width == 4, crossing[7]);
        }
    }

    @Test
    void wetSeedStaysBetweenTrueBanksAndDoesNotDipUnderWater() {
        List<BlockPos> path = List.of(new BlockPos(0, 78, 0), new BlockPos(1, 81, 0),
                new BlockPos(2, 100, 0), new BlockPos(3, 84, 0));
        int[] ground = {78, 63, 63, 84}, floor = {0, 65, 66, 0};
        boolean[] wet = {false, true, true, false};
        int[] target = ground.clone();
        AccuratePathHeightResolver.applyCrossings(path, ground, floor, wet, new boolean[4],
                target, wet.clone(), 6, 12);
        assertArrayEquals(new int[]{78, 81, 84, 84}, target);
        // Water above both banks still supplies a hard minimum for the crossing.
        floor[2] = 86;
        AccuratePathHeightResolver.applyCrossings(path, ground, floor, wet, new boolean[4],
                target, wet.clone(), 6, 12);
        assertEquals(86, target[1]);
        assertEquals(86, target[2]);
    }

    @Test
    void newWaterUnderAnOrdinaryRoadDoesNotInheritItsHighGradeAsABridge() {
        var draft = new PlannedRoute(List.of(new BlockPos(0, 78, 0), new BlockPos(1, 90, 0),
                new BlockPos(2, 90, 0), new BlockPos(3, 84, 0)),
                List.of(PlannedRoute.Mode.ROAD, PlannedRoute.Mode.ROAD, PlannedRoute.Mode.BRIDGE, PlannedRoute.Mode.ROAD));
        int[] ground = {78, 63, 63, 84}, floor = {0, 65, 66, 0};
        boolean[] wet = {false, true, true, false};
        int[] target = ground.clone();
        // 精采看到水后仍做跨越。只有已选桥站携带有界的桥面高度。
        AccuratePathHeightResolver.applyCrossings(draft, ground, floor, wet, new boolean[4], target, wet.clone(), 6, 12);
        assertArrayEquals(new int[]{78, 80, 84, 84}, target);
    }
}
