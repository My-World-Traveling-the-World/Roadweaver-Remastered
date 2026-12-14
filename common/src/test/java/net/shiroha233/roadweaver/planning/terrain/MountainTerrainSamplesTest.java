/* 文件职责：核对折返候选精采复用只限本轮且缺列可以重试。 */
package net.shiroha233.roadweaver.planning.terrain;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class MountainTerrainSamplesTest {
    @Test
    void candidatesReuseReturnedColumnsAndRetryMissingOnes() {
        var calls = new AtomicInteger();
        var requests = new ArrayList<List<BlockPos>>();
        var a = new BlockPos(1, 0, 2);
        var b = new BlockPos(3, 0, 4);
        var samples = new MountainTerrainSamples(points -> {
            calls.incrementAndGet();
            requests.add(List.copyOf(points));
            var result = new HashMap<Long, AccurateHeightSample>();
            for (var point : points) {
                if (point.equals(b) && calls.get() == 1) continue;
                result.put(AccurateHeightSample.key(point.getX(), point.getZ()), new AccurateHeightSample(70, 60, 65));
            }
            return result;
        });

        var first = samples.sample(List.of(a, b, b.atY(10)));
        assertEquals(1, first.size());
        assertFalse(first.containsKey(AccurateHeightSample.key(b.getX(), b.getZ())));
        var second = samples.sample(List.of(a, b));
        assertEquals(2, second.size());
        assertEquals(1, first.size());
        assertEquals(1, samples.sample(List.of(b)).size());
        assertEquals(List.of(List.of(a, b), List.of(b)), requests);
        assertEquals(2, calls.get());

        var isolated = new MountainTerrainSamples(points -> {
            calls.incrementAndGet();
            requests.add(List.copyOf(points));
            return Map.of(AccurateHeightSample.key(a.getX(), a.getZ()), new AccurateHeightSample(70, 60, 65));
        });
        assertEquals(1, isolated.sample(List.of(a)).size());
        assertEquals(List.of(a), requests.getLast());
        assertEquals(3, calls.get());
    }
}
