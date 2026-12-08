/* 文件职责：验证反向共用走廊、非零坐标跨度去重及吸附查询半径。 */
package net.shiroha233.roadweaver.postprocess;

import java.util.List;
import java.util.Collections;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class NetworkReuseDirectionTest {
    @Test
    void coincidentRunKeepsOneStationAtEachJoinAndMarksTheActualSharedRange() {
        for (boolean reverse : List.of(false, true)) {
            var primary = line(false, 0, 1, 2);
            var secondary = line(reverse, 0, 3, 4);
            int[] targets = IntStream.range(0, 80).map(i -> reverse ? 79 - i : i).toArray();
            var joined = NetworkReuseMerger.tryMergeOverlappingRun(primary, secondary, targets,
                    List.of(new int[]{0, 79}));
            assertNotNull(joined);
            assertEquals(secondary.roadSegmentList(), joined.roadSegmentList());
            assertTrue(JunctionTrimOps.networkReuseStationCount(joined) > 40);
            assertTrue(NetworkReuseMerger.validMergedSequence(joined.roadSegmentList(),
                    new java.util.ArrayList<>(joined.targetY())));
        }
    }

    @Test
    void reverseParallelRunKeepsTheSecondaryTravelDirection() {
        var primary = line(false, 0, 1, 2);
        var secondary = line(true, 1, 3, 4);
        int[] targets = IntStream.range(0, 80).map(i -> 79 - i).toArray();
        var joined = NetworkReuseMerger.tryMergeOverlappingRun(primary, secondary, targets, List.of(new int[]{0, 79}));
        assertNotNull(joined);
        assertTrue(JunctionTrimOps.networkReuseStationCount(joined) > 40);
        assertEquals(secondary.roadSegmentList().getFirst(), joined.roadSegmentList().getFirst());
        assertEquals(secondary.roadSegmentList().getLast(), joined.roadSegmentList().getLast());
        assertTrue(NetworkReuseMerger.validMergedSequence(joined.roadSegmentList(), new java.util.ArrayList<>(joined.targetY())));
    }

    @Test
    void nearbySplitStationCanBeFoundBeyondTheSnapRadius() {
        var index = new SegmentGrid();
        var station = new BlockPos(24, 64, -8);
        index.add(RoadSnapService.gridKey(station.getX() >> RoadSnapService.GRID_SHIFT,
                station.getZ() >> RoadSnapService.GRID_SHIFT), 7, station);
        var nearest = index.findNearest(new BlockPos(1, 64, -8));
        assertNotNull(nearest);
        assertEquals(7, nearest.index());
    }

    @Test
    void carryingExistingMetadataDoesNotDuplicateNonZeroCoordinateAnchors() {
        var base = line(false, 8, 1, 2);
        var anchor = new RoadSpan(base.roadSegmentList().get(15).middlePos(), base.roadSegmentList().get(20).middlePos(),
                SpanType.JUNCTION_ANCHOR);
        var source = new RoadData(3, 0, List.of(), List.of(), base.roadSegmentList(), List.of(anchor), base.targetY(), 1, 2);
        var target = JunctionConnector.carryCompatibleNonPhysicalSpans(source, source);
        assertSame(source, target);
        assertEquals(List.of(anchor), target.spans());
    }

    private static RoadData line(boolean reverse, int z, long ownerA, long ownerB) {
        var stations = IntStream.range(0, 80).mapToObj(i -> {
            var center = new BlockPos(reverse ? 79 - i : i, 64, z);
            return new RoadSegmentPlacement(center, List.of(center));
        }).toList();
        return new RoadData(3, 0, List.of(), List.of(), stations, List.of(), Collections.nCopies(80, 64), ownerA, ownerB);
    }
}
