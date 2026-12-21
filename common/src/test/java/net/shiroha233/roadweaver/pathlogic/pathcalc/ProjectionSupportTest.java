package net.shiroha233.roadweaver.pathlogic.pathcalc;

import java.util.ArrayList;
import java.util.AbstractList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ProjectionSupportTest {
    @Test
    void theObservedE18ColumnUsesDifferentSupportEdgesAtTwoEqualHeightStations() {
        // 0.9.307 E18 原站730..738，保留采样中心和正式高度。洞壳列由735→736取高。
        var centers = Arrays.stream(new int[][]{
                {1966, 87, -1524}, {1967, 87, -1523}, {1966, 87, -1523},
                {1965, 87, -1523}, {1965, 87, -1524}, {1964, 87, -1524},
                {1964, 87, -1523}, {1963, 87, -1523}, {1963, 87, -1522}
        }).map(p -> new BlockPos(p[0], p[1], p[2])).toList();
        int[] profile = {137, 137, 138, 138, 139, 139, 140, 140, 140};
        var column = new BlockPos(1964, 140, -1523);
        assertEquals(2, RoadHeightInterpolator.nearestProjectionEdgeNear(1964, -1523, centers, 2, 2));
        assertEquals(5, RoadHeightInterpolator.nearestProjectionEdgeNear(1964, -1523, centers, 3, 2));
        assertEquals(profile[2], profile[3]);
        assertEquals(138, RoadHeightInterpolator.getInterpolatedYNear(1964, -1523, centers, profile, 2, 2));
        assertEquals(140, RoadHeightInterpolator.batchInterpolate(List.of(column), 3, centers, profile)[0]);

        // 只压平报错中心不会改变本列，纳入实际支撑两站后两份洞壳才同高。
        profile[5] = profile[6] = 138;
        assertEquals(138, RoadHeightInterpolator.batchInterpolate(List.of(column), 3, centers, profile)[0]);
    }

    @Test
    void supportSearchStaysInTheSameLocalWindowAsPaving() {
        var reads = new AtomicInteger();
        var centers = new AbstractList<BlockPos>() {
            @Override public int size() { return 100_000; }
            @Override public BlockPos get(int index) {
                assertTrue(index >= 498 && index <= 503, "支撑见证不能扩大到全路搜索");
                reads.incrementAndGet();
                return new BlockPos(index, 80, 0);
            }
        };
        assertEquals(502, RoadHeightInterpolator.nearestProjectionEdgeNear(99_999, 0, centers, 500, 2));
        assertEquals(10, reads.get());
    }

    @Test
    void duplicateCentersAndProjectionTiesKeepTheExistingPavingChoice() {
        var centers = List.of(BlockPos.ZERO, BlockPos.ZERO, new BlockPos(1, 0, 0), new BlockPos(1, 0, 1));
        int[] profile = {64, 80, 81, 82};
        assertEquals(0, RoadHeightInterpolator.nearestProjectionEdgeNear(0, 0, centers, 1, 2));
        assertEquals(64, RoadHeightInterpolator.getInterpolatedYNear(0, 0, centers, profile, 1, 2));
    }

    @Test
    void directHeightProjectionMatchesThePreviousProjectionResultPath() {
        var random = new Random(0xA104L);
        for (int route = 0; route < 40; route++) {
            int size = 2 + random.nextInt(48);
            var centers = new ArrayList<BlockPos>(size);
            int[] profile = new int[size];
            int x = random.nextInt(2_001) - 1_000;
            int z = random.nextInt(2_001) - 1_000;
            for (int station = 0; station < size; station++) {
                if (station > 0 && random.nextInt(8) != 0) {
                    x += random.nextInt(5) - 2;
                    z += random.nextInt(5) - 2;
                }
                centers.add(new BlockPos(x, 0, z));
                profile[station] = random.nextInt(401) - 200;
            }
            for (int sample = 0; sample < 100; sample++) {
                int queryX = random.nextInt(2_401) - 1_200;
                int queryZ = random.nextInt(2_401) - 1_200;
                int station = random.nextInt(size * 3) - size;
                int radius = random.nextInt(size + 4) - 2;
                assertEquals(previousInterpolatedY(queryX, queryZ, centers, profile, station, radius),
                        RoadHeightInterpolator.getInterpolatedYNear(
                                queryX, queryZ, centers, profile, station, radius));
            }
        }
    }

    @Test
    void missingAndEndpointInputsKeepSupportIndicesValid() {
        assertEquals(-1, RoadHeightInterpolator.nearestProjectionEdgeNear(0, 0, null, 0, 2));
        assertEquals(-1, RoadHeightInterpolator.nearestProjectionEdgeNear(0, 0, List.of(), 0, 2));
        assertEquals(-1, RoadHeightInterpolator.nearestProjectionEdgeNear(0, 0, List.of(BlockPos.ZERO), 0, 2));
        var centers = List.of(BlockPos.ZERO, new BlockPos(1, 0, 0), new BlockPos(2, 0, 0));
        assertEquals(0, RoadHeightInterpolator.nearestProjectionEdgeNear(0, 0, centers, -10, 0));
        assertEquals(1, RoadHeightInterpolator.nearestProjectionEdgeNear(2, 0, centers, 10, -1));
    }

    private static int previousInterpolatedY(int x, int z, List<BlockPos> centers,
            int[] profile, int station, int radius) {
        int anchor = Math.max(0, Math.min(centers.size() - 2, station));
        int searchRadius = Math.max(1, radius);
        int searchStart = Math.max(0, anchor - searchRadius);
        int searchEnd = Math.min(centers.size() - 2, anchor + searchRadius);
        int bestSegment = searchStart;
        double bestT = 0.0D;
        double bestDistanceSquared = Double.MAX_VALUE;
        for (int index = searchStart; index <= searchEnd; index++) {
            BlockPos start = centers.get(index);
            BlockPos end = centers.get(index + 1);
            double dx = end.getX() - start.getX();
            double dz = end.getZ() - start.getZ();
            double lengthSquared = dx * dx + dz * dz;
            double t = lengthSquared < 1e-9D ? 0.0D
                    : ((x - start.getX()) * dx + (z - start.getZ()) * dz) / lengthSquared;
            t = Math.max(0.0D, Math.min(1.0D, t));
            double projectedX = start.getX() + t * dx;
            double projectedZ = start.getZ() + t * dz;
            double offsetX = x - projectedX;
            double offsetZ = z - projectedZ;
            double distanceSquared = offsetX * offsetX + offsetZ * offsetZ;
            if (distanceSquared < bestDistanceSquared) {
                bestDistanceSquared = distanceSquared;
                bestSegment = index;
                bestT = t;
            }
        }
        return (int) Math.round(profile[bestSegment]
                + bestT * (profile[bestSegment + 1] - profile[bestSegment]));
    }
}
