package net.shiroha233.roadweaver.pathfinding.sampling;

import java.util.List;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ExactCrossingSeedsTest {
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
        AccuratePathHeightResolver.applyCrossings(path, ground, new int[9], wet, tunnel, target, splits, 6);
        assertEquals(80, target[4]);
        assertTrue(splits[4]);
        int[] peak = {64, 64, 64, 64, 85, 64, 64, 64, 64};
        splits = new boolean[9];
        target = peak.clone();
        AccuratePathHeightResolver.applyCrossings(path, peak, new int[9], wet, tunnel, target, splits, 6);
        assertArrayEquals(peak, target);
        for (boolean split : splits) assertFalse(split);
    }

    @Test
    void wetSeedStaysBetweenTrueBanksAndDoesNotDipUnderWater() {
        List<BlockPos> path = List.of(new BlockPos(0, 78, 0), new BlockPos(1, 81, 0),
                new BlockPos(2, 100, 0), new BlockPos(3, 84, 0));
        int[] ground = {78, 63, 63, 84}, floor = {0, 65, 66, 0};
        boolean[] wet = {false, true, true, false};
        int[] target = ground.clone();
        AccuratePathHeightResolver.applyCrossings(path, ground, floor, wet, new boolean[4],
                target, wet.clone(), 6);
        assertArrayEquals(new int[]{78, 81, 84, 84}, target);
        // Water above both banks still supplies a hard minimum for the crossing.
        floor[2] = 86;
        AccuratePathHeightResolver.applyCrossings(path, ground, floor, wet, new boolean[4],
                target, wet.clone(), 6);
        assertEquals(86, target[1]);
        assertEquals(86, target[2]);
    }
}
