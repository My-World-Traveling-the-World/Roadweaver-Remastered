/* 文件职责：验证反向共用走廊、非零坐标跨度去重及吸附查询半径。 */
package net.shiroha233.roadweaver.pathlogic.postprocess;

import java.util.List;
import java.util.Collections;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class NetworkReuseDirectionTest {
    @Test
    void loweringAnApproachKeepsExistingSpecialStations() {
        var heights = new java.util.ArrayList<>(List.of(68, 68, 68, 64));
        var fixed = new boolean[]{true, true, false, true};
        assertFalse(NetworkReuseMerger.lowerToward(heights, 3, -1, 64, fixed));
        assertEquals(List.of(68, 68), heights.subList(0, 2));
        assertEquals(65, heights.get(2));
    }

    @Test
    void approachReuseBoundariesFollowDeduplicatedStations() {
        var primary = line(false, 0, 1, 2);
        var base = line(false, 0, 3, 4);
        var stations = new java.util.ArrayList<>(base.roadSegmentList());
        stations.add(5, stations.get(4));
        var secondary = new RoadData(3, 0, List.of(), List.of(), stations, List.of(),
                Collections.nCopies(stations.size(), 64), 3, 4);
        int[] targets = stations.stream().mapToInt(s -> s.middlePos().getX()).toArray();
        var joined = NetworkReuseMerger.tryReuseBetweenTwoJunctions(primary, secondary, targets,
                List.of(new int[]{13, 19}, new int[]{60, 66}));
        assertNotNull(joined);
        var span = joined.spans().stream().filter(s -> s.type() == SpanType.NETWORK_REUSE).findFirst().orElseThrow();
        assertEquals(primary.roadSegmentList().get(18).middlePos(), span.start());
        assertEquals(primary.roadSegmentList().get(59).middlePos(), span.end());
    }

    @Test
    void aHigherRoadCannotTrimTheHeadOfTheRoadBelowIt() {
        var primary = line(false, 0, 1, 2);
        var base = line(false, 0, 3, 4);
        var heights = new java.util.ArrayList<>(base.targetY());
        heights.replaceAll(y -> y - 12);
        var lower = new RoadData(3, 0, List.of(), List.of(), base.roadSegmentList(),
                List.of(), heights, 3, 4);
        assertNull(JunctionTrimOps.trimSecondaryHeadAtJunction(primary, lower));
    }

    @Test
    void missingDonorPavementCannotBecomeSecondaryReuse() {
        var base = line(false, 0, 1, 2);
        for (var type : List.of(SpanType.PROTECTED_GAP, SpanType.NETWORK_REUSE)) {
            var primary = new RoadData(3, 0, List.of(), List.of(), base.roadSegmentList(),
                    List.of(new RoadSpan(base.roadSegmentList().getFirst().middlePos(),
                            base.roadSegmentList().getLast().middlePos(), type)), base.targetY(), 1, 2);
            var secondary = line(false, 1, 3, 4);
            assertSame(secondary, JunctionConnector.createSecondaryReuseAtCorridor(primary, secondary));
        }
    }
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
    void lowersApproachStepsWithoutChangingSourceOrEndpoints() {
        var primary = line(false, 0, 1, 2);
        var base = line(false, 1, 3, 4);
        var heights = new java.util.ArrayList<>(Collections.nCopies(80, 64));
        heights.set(12, 68);
        heights.set(67, 68);
        var secondary = new RoadData(3, 0, List.of(), List.of(), base.roadSegmentList(), List.of(),
                heights, 3, 4);
        int[] targets = IntStream.range(0, 80).toArray();

        var joined = NetworkReuseMerger.tryMergeOverlappingRun(primary, secondary, targets,
                List.of(new int[]{0, 79}));

        assertNotNull(joined);
        assertEquals(64, joined.targetY().getFirst());
        assertEquals(64, joined.targetY().getLast());
        assertTrue(NetworkReuseMerger.validMergedSequence(joined.roadSegmentList(),
                new java.util.ArrayList<>(joined.targetY())));
        assertEquals(68, secondary.targetY().get(12));
        assertEquals(68, secondary.targetY().get(67));
    }

    @Test
    void nearbySplitStationCanBeFoundBeyondTheSnapRadius() {
        var index = new SegmentGrid();
        var station = new BlockPos(24, 64, -8);
        index.add(RoadSnapService.gridKey(station.getX() >> RoadSnapService.GRID_SHIFT,
                station.getZ() >> RoadSnapService.GRID_SHIFT), 7, station);
        var nearest = index.findNearest(new BlockPos(1, 64, -8), List.of(), 5);
        assertNotNull(nearest);
        assertEquals(7, nearest.index());
    }

    @Test
    void elevatedStationCannotHideSameLayerAccessInTheNextColumn() {
        var index = new SegmentGrid();
        index.add(RoadSnapService.gridKey(0, 0), 0, new BlockPos(1, 64, 0));
        index.add(RoadSnapService.gridKey(0, 0), 1, new BlockPos(2, 64, 0));
        var target = new BlockPos(1, 64, 0);
        assertEquals(1, index.findNearest(target, List.of(120, 64), 5).index());
        assertEquals(0, index.findNearest(target.atY(120), List.of(120, 64), 5).index());
        assertNull(index.findNearest(target.atY(85), List.of(120, 64), 5));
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

    @Test void sequenceValidationNeverSilentlyRewritesBorrowedHeights() {
        var road = line(false, 0, 1, 2);
        var heights = new java.util.ArrayList<>(road.targetY());
        heights.set(20, 66);
        var before = List.copyOf(heights);
        NetworkReuseMerger.validMergedSequence(road.roadSegmentList(), heights);
        assertEquals(before, heights);
    }

    @Test void joinRepairKeepsBorrowedStationsAndOriginalEndpoints() {
        var primary = line(false, 0, 1, 2);
        var secondary = line(false, 1, 3, 4);
        var segments = new java.util.ArrayList<>(secondary.roadSegmentList());
        segments.set(20, primary.roadSegmentList().get(20));
        var heights = new java.util.ArrayList<>(secondary.targetY());
        heights.set(20, 66);
        heights.set(79, 66);
        NetworkReuseMerger.repairMergedSequence(primary, secondary, segments, heights);
        assertEquals(66, heights.get(20));
        assertEquals(66, heights.getLast());
        assertEquals(65, heights.get(19), "普通接入侧可向锁高接点修坡");
    }

    @Test void nearParallelInputStillTriesAUsableSharedCorridorBeforeRejectingThePair() {
        var primary = line(false, 0, 1, 2);
        var base = line(false, 0, 3, 4);
        var stations = IntStream.range(0, 80).mapToObj(index -> {
            int phase = index % 16;
            int z = (int) (Math.min(phase, 16 - phase) * 0.75) - 3;
            var point = new BlockPos(index, 64, z);
            return new RoadSegmentPlacement(point, List.of(point));
        }).toList();
        var secondary = new RoadData(3, 0, List.of(), List.of(), stations, List.of(), base.targetY(), 3, 4);
        var targets = IntStream.range(0, 80).toArray();
        assertTrue(NetworkReuseMerger.detectsBraid(primary, secondary, targets, List.of(new int[]{0, 79})));
        var joined = JunctionTrimOps.tryConnect(primary, RoadSnapService.buildGrid(primary, null),
                RoadSnapService.specialSpanMask(primary), secondary);
        assertNotNull(joined, "原稿的缠绕可以通过接驳消除，不能提前跳过所有候选");
        assertTrue(JunctionTrimOps.networkReuseStationCount(joined) > 0);
    }

    private static RoadData line(boolean reverse, int z, long ownerA, long ownerB) {
        var stations = IntStream.range(0, 80).mapToObj(i -> {
            var center = new BlockPos(reverse ? 79 - i : i, 64, z);
            return new RoadSegmentPlacement(center, List.of(center));
        }).toList();
        return new RoadData(3, 0, List.of(), List.of(), stations, List.of(), Collections.nCopies(80, 64), ownerA, ownerB);
    }
}
