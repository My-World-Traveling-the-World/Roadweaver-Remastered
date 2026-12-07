package net.shiroha233.roadweaver.pathlogic.junction;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class NetworkJunctionDependenciesTest {
    @Test
    void missingDonorRestoresIndependentRoadsThroughTheDependencyChain() {
        var donor = road(0, 1, 2, false);
        var originalB = road(12, 3, 4, false);
        var originalC = road(24, 5, 6, false);
        var mergedB = road(0, 3, 4, true);
        var mergedC = road(0, 5, 6, true);
        var roads = new ArrayList<>(List.of(mergedB, mergedC));
        var restored = new ArrayList<RoadData>();
        NetworkJunctionDependencies.restoreIndependentRoads(roads, List.of(
                new NetworkJunctionDependencies.Dependency(originalC, mergedB),
                new NetworkJunctionDependencies.Dependency(originalB, donor)), original -> {
                    restored.add(original);
                    return original;
                }, ignored -> null);
        assertEquals(List.of(originalB, originalC), roads);
        assertEquals(List.of(originalB, originalC), restored);
    }

    @Test
    void unrelatedDonorChangeKeepsTheActualSharedSurfaceAndOtherLayers() {
        var donor = road(0, 1, 2, false);
        var branch = road(0, 3, 4, true);
        var heights = new ArrayList<>(donor.targetY());
        heights.set(11, 65);
        var changed = new RoadData(3, 0, List.of(), List.of(), donor.roadSegmentList(), List.of(), heights, 1, 2);
        assertTrue(NetworkJunctionDependencies.supports(changed, branch));
        heights.set(4, 66);
        changed = new RoadData(3, 0, List.of(), List.of(), donor.roadSegmentList(), List.of(), heights, 1, 2);
        assertFalse(NetworkJunctionDependencies.supports(changed, branch));
        assertFalse(NetworkJunctionDependencies.supports(null, branch));
    }

    private static RoadData road(int z, long a, long b, boolean reuse) {
        var stations = java.util.stream.IntStream.range(0, 12).mapToObj(x -> {
            var point = new BlockPos(x, 64, z);
            return new RoadSegmentPlacement(point, List.of(point));
        }).toList();
        var spans = reuse ? List.of(new RoadSpan(stations.get(2).middlePos(), stations.get(7).middlePos(),
                SpanType.NETWORK_REUSE)) : List.<RoadSpan>of();
        return new RoadData(3, 0, List.of(), List.of(), stations, spans, Collections.nCopies(12, 64), a, b);
    }
}
