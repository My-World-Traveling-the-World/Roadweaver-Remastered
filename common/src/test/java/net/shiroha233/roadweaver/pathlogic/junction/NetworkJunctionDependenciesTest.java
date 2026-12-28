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
    void oneDonorChangeIndexesOnlyTheSurfacesUsedAcrossAllBranches() {
        var donor = road(0, 1, 2, false);
        var changed = new ConstructionGapReport(donor, List.of(4, 5)).mergeInto(donor);
        var backup = road(0, 3, 4, false);
        var partial = new ConstructionGapReport(backup, List.of(5)).mergeInto(backup);
        var roads = List.of(changed, partial);
        var check = new NetworkJunctionDependencies.ReuseSupport(donor, changed, roads);
        for (int i = 0; i < 32; i++) {
            assertTrue(check.lostStations(road(0, 10 + i, 50 + i, false)).isEmpty());
        }
        assertEquals(0, check.indexedRoads());
        for (int i = 0; i < 32; i++) {
            var branch = road(0, 100 + i, 200 + i, true);
            assertEquals(List.of(5), check.lostStations(branch));
        }
        assertEquals(3, check.indexedRoads(), "每个冻结版本只展开一次，跨支路复用");
        var branch = road(0, 300, 301, true);
        assertTrue(NetworkJunctionDependencies.reuseStationsLosingSupport(
                donor, changed, branch, List.of(changed, backup)).isEmpty(), "下次提交重新核对备用路面");
    }

    @Test
    void aBorrowedMiddleIsNotAPhysicallyBuiltDonorSurface() {
        assertFalse(NetworkJunctionDependencies.supports(road(0, 1, 2, true), road(0, 3, 4, true)));
    }

    @Test
    void aReuseSpanWithMissingStationsCannotPassAsAnIndependentRoad() {
        var base = road(0, 3, 4, false);
        var missing = new RoadSpan(new BlockPos(1000, 64, 1000), new BlockPos(1010, 64, 1000), SpanType.NETWORK_REUSE);
        var branch = new RoadData(base.width(), 0, List.of(), List.of(), base.roadSegmentList(), List.of(missing), base.targetY(), 3, 4);
        assertFalse(NetworkJunctionDependencies.supports(road(0, 1, 2, false), branch));
    }

    @Test
    void aOneBlockDifferenceOnBothSidesCannotCombineIntoATwoBlockCliff() {
        var original = road(0, 1, 2, false);
        var donorHeights = new ArrayList<>(original.targetY());
        donorHeights.set(2, 65);
        var donor = new RoadData(3, 0, List.of(), List.of(), original.roadSegmentList(), List.of(), donorHeights, 1, 2);
        var base = road(0, 3, 4, true);
        var branchHeights = new ArrayList<>(base.targetY());
        branchHeights.set(1, 63);
        var branch = new RoadData(3, 0, List.of(), List.of(), base.roadSegmentList(), base.spans(), branchHeights, 3, 4);
        assertFalse(NetworkJunctionDependencies.supports(donor, branch));
        donorHeights.set(2, 64);
        assertTrue(NetworkJunctionDependencies.supports(new RoadData(3, 0, List.of(), List.of(),
                donor.roadSegmentList(), List.of(), donorHeights, 1, 2), branch));
    }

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
        assertEquals(java.util.Set.of(originalB, originalC), java.util.Set.copyOf(restored));
        assertEquals(2, restored.size());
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

    @Test
    void explicitAnchorsCannotHideAMissingBorrowedMiddle() {
        var donor = road(0, 1, 2, false);
        var branch = anchoredBranch(donor, false);
        assertTrue(NetworkJunctionDependencies.supports(donor, branch));
        var gap = new RoadSpan(donor.roadSegmentList().get(4).middlePos(),
                donor.roadSegmentList().get(5).middlePos(), SpanType.PROTECTED_GAP);
        var broken = new RoadData(3, 0, List.of(), List.of(), donor.roadSegmentList(),
                List.of(gap), donor.targetY(), 1, 2);
        assertFalse(NetworkJunctionDependencies.supports(broken, branch),
                "两端仍相接时，也必须确认跳过次路施工的共用中段确实存在");
        var original = road(12, 3, 4, false);
        var roads = new ArrayList<>(List.of(broken, branch));
        NetworkJunctionDependencies.restoreIndependentRoads(roads,
                List.of(new NetworkJunctionDependencies.Dependency(original, donor)),
                candidate -> candidate, ignored -> null);
        assertSame(original, roads.get(1), "失去主路中段时恢复独立次路");
    }

    @Test
    void aProtectedGapCannotBeTheOnlyContactInsideAnAnchor() {
        var donor = road(0, 1, 2, false);
        var base = anchoredBranch(donor, true);
        var spans = new ArrayList<>(base.spans());
        spans.add(new RoadSpan(new BlockPos(1, 64, 8), new BlockPos(2, 64, 0), SpanType.PROTECTED_GAP));
        var branch = new RoadData(3, 0, List.of(), List.of(), base.roadSegmentList(), spans, base.targetY(), 3, 4);
        assertFalse(NetworkJunctionDependencies.supports(donor, branch));
    }

    @Test
    void anchorApproachesMayExtendOutsideTheActuallyBorrowedMiddle() {
        var donor = road(0, 1, 2, false);
        var branch = anchoredBranch(donor, true);
        assertTrue(NetworkJunctionDependencies.supports(donor, branch),
                "锚点窗口只需实际接触主路，窗口外侧由次路自己的接坡施工");
    }

    private static RoadData anchoredBranch(RoadData donor, boolean moveApproaches) {
        var stations = new ArrayList<>(donor.roadSegmentList());
        if (moveApproaches) {
            for (int i : new int[]{0, 1, 8, 9}) {
                var point = stations.get(i).middlePos().offset(0, 0, 8);
                stations.set(i, new RoadSegmentPlacement(point, List.of(point)));
            }
        }
        var spans = List.of(
                new RoadSpan(stations.get(2).middlePos(), stations.get(7).middlePos(), SpanType.NETWORK_REUSE),
                new RoadSpan(stations.get(0).middlePos(), stations.get(2).middlePos(), SpanType.JUNCTION_ANCHOR),
                new RoadSpan(stations.get(7).middlePos(), stations.get(9).middlePos(), SpanType.JUNCTION_ANCHOR));
        return new RoadData(3, 0, List.of(), List.of(), stations, spans, donor.targetY(), 3, 4);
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

    @Test void ownerlessDonorsKeepTheirIdentityWhenTheirGradeIsFinalized() {
        var original = road(0, RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D, false);
        var adjusted = new RoadData(original.width(), original.roadType(), original.materials(), original.slabMaterials(),
                original.roadSegmentList(), original.spans(), Collections.nCopies(12, 65),
                RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
        assertTrue(NetworkJunctionDependencies.sameRoad(original, adjusted));
        assertFalse(NetworkJunctionDependencies.sameRoad(original,
                road(3, RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D, false)));
    }

}
