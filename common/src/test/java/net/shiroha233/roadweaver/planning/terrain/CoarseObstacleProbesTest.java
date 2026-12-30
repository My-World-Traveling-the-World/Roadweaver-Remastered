package net.shiroha233.roadweaver.planning.terrain;

import static org.junit.jupiter.api.Assertions.*;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

class CoarseObstacleProbesTest {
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
