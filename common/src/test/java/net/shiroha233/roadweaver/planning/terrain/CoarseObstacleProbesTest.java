package net.shiroha233.roadweaver.planning.terrain;

import static org.junit.jupiter.api.Assertions.*;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

class CoarseObstacleProbesTest {
    @Test void climbingSearchSharesGroundAndWaterAcrossApproachesAndHeights() {
        var heights = new java.util.concurrent.atomic.AtomicInteger();
        var depths = new java.util.concurrent.atomic.AtomicInteger();
        var terrain = new CoarseSurfacePreferenceTest.Field((x, z) -> {
            heights.incrementAndGet();
            return x == 0 && z == 0 ? 64 : 76;
        }, (x, z) -> {
            depths.incrementAndGet();
            return 0;
        });
        var config = CoarseSurfacePreferenceTest.config();
        config.setPathGridStep(4);
        var start = new BlockPos(0, 64, 0);
        var exit = new BlockPos(16, 76, 0);
        var path = CoarseHeightAwarePlanner.find(start, exit, terrain, config, 6_000, 4.0);
        assertEquals(java.util.List.of(start, new BlockPos(4, 66, -4), new BlockPos(8, 68, -8),
                new BlockPos(12, 70, -12), new BlockPos(16, 72, -8), new BlockPos(20, 74, -4), exit), path);
        // 29×11 列，允许样本和近水判断分别取数以及缓存替换，原搜索会重复取高上万次。
        assertTrue(heights.get() < 1_000, "height calls=" + heights);
        assertTrue(depths.get() < 1_500, "water calls=" + depths);
    }

    @Test void stateCostsPreserveNegativeAndTallColumnsIntervalsAndApproachDirections() {
        int x = -22_000_000, z = 24_000_000;
        var costs = new CoarseHeightAwarePlanner.StateCosts(x, z, false);
        int wrap = 1 << 22;
        int[][] states = {{x, -1, -1, z, 0}, {x, 65_535, 65_535, z, 0}, {x, -1, 1, z, 0},
                {x + wrap, -1, -1, z, 0}, {x, -1, -1, z - wrap, 0}, {x, -1, -1, z, 8},
                {x, 5_999, 5_999, z, 3}, {x, -1, -1, z, -1}, {x, -1, -1, z, 15},
                {x - wrap / 2, 0, 0, z - wrap / 2, 0}};
        for (int i = 0; i < states.length; i++) {
            var key = states[i];
            assertTrue(Double.isNaN(costs.get(key[0], key[1], key[2], key[3], key[4])));
            costs.put(key[0], key[1], key[2], key[3], key[4], i);
        }
        for (int i = 0; i < states.length; i++) {
            var key = states[i];
            assertEquals(i, costs.get(key[0], key[1], key[2], key[3], key[4]));
        }
    }

    @Test void verticalProbeBitsDistinguishAllHeightsAcrossNegativeAndPositiveBoundaries() {
        var probes = new CoarseHeightAwarePlanner.ObstacleProbes(pos -> pos.getY() % 3 == 0);
        for (int pass = 0; pass < 2; pass++) {
            for (int y = -96; y <= 96; y++) {
                assertEquals(y % 3 == 0, probes.test(new BlockPos(-8, y, 12)));
            }
        }
    }

    @Test void obstacleProbesOnlyReuseTheExactPositionDuringOneSearch() {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var probes = new CoarseHeightAwarePlanner.ObstacleProbes(pos -> {
            calls.incrementAndGet();
            return pos.getY() == 64;
        });
        var cursor = new BlockPos.MutableBlockPos(-128, 64, 70);
        var road = cursor.immutable();
        assertTrue(probes.test(cursor));
        cursor.setY(63);
        assertTrue(probes.test(road));
        assertEquals(1, calls.get());
        assertFalse(probes.test(cursor));
        var collision = road.above(4096);
        assertEquals(road.asLong(), collision.asLong());
        assertFalse(probes.test(collision));
        assertTrue(probes.test(road));
        assertFalse(new CoarseHeightAwarePlanner.ObstacleProbes(pos -> false).test(road));
    }
}
