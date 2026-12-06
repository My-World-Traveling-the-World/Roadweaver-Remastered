package net.shiroha233.roadweaver.pathlogic.pathcalc;

import java.util.AbstractList;
import java.util.Arrays;
import java.util.List;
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
    void missingAndEndpointInputsKeepSupportIndicesValid() {
        assertEquals(-1, RoadHeightInterpolator.nearestProjectionEdgeNear(0, 0, null, 0, 2));
        assertEquals(-1, RoadHeightInterpolator.nearestProjectionEdgeNear(0, 0, List.of(), 0, 2));
        assertEquals(-1, RoadHeightInterpolator.nearestProjectionEdgeNear(0, 0, List.of(BlockPos.ZERO), 0, 2));
        var centers = List.of(BlockPos.ZERO, new BlockPos(1, 0, 0), new BlockPos(2, 0, 0));
        assertEquals(0, RoadHeightInterpolator.nearestProjectionEdgeNear(0, 0, centers, -10, 0));
        assertEquals(1, RoadHeightInterpolator.nearestProjectionEdgeNear(2, 0, centers, 10, -1));
    }
}
