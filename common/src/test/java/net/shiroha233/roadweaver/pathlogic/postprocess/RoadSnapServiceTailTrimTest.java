package net.shiroha233.roadweaver.pathlogic.postprocess;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 覆盖路口裁尾与跨度元数据保留。 */
final class RoadSnapServiceTailTrimTest {

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static RoadData road(List<int[]> stations, List<RoadSpan> spans) {
        List<RoadSegmentPlacement> segments = new ArrayList<>();
        List<Integer> heights = new ArrayList<>();
        for (int[] station : stations) {
            BlockPos center = new BlockPos(station[0], station[1], station[2]);
            segments.add(new RoadSegmentPlacement(center, List.of(center)));
            heights.add(station[1]);
        }
        return new RoadData(4, 1, List.of(), List.of(), segments,
                spans == null ? List.of() : List.of(spans.toArray(new RoadSpan[0])), heights,
                RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
    }

    private static RoadData primary() {
        List<int[]> stations = new ArrayList<>();
        for (int x = 0; x <= 9; x++) {
            stations.add(new int[]{x, 64, 0});
        }
        return road(stations, null);
    }

    /** 先构造16个Y=64、站距2格的引道站，再追加主路上的3站尾段。 */
    private static RoadData secondaryWithTail(int tailX, int tailZ) {
        List<int[]> stations = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            stations.add(new int[]{40 - i * 2, 64, 0});
        }
        stations.add(new int[]{8, 64, 0});
        stations.add(new int[]{6, 64, 0});
        stations.add(new int[]{4, 64, 0});
        return road(stations, null);
    }

    @Test
    void tailOverlappingPrimaryIsTrimmedToTheJunction() {
        RoadData primary = primary();
        RoadData candidate = secondaryWithTail(8, 0);
        List<RoadSpan> spans = new ArrayList<>();
        spans.add(new RoadSpan(candidate.roadSegmentList().get(2).middlePos(),
                candidate.roadSegmentList().get(5).middlePos(), SpanType.BRIDGE));
        spans.add(new RoadSpan(candidate.roadSegmentList().get(17).middlePos(),
                candidate.roadSegmentList().get(18).middlePos(), SpanType.BRIDGE));
        List<int[]> stations = new ArrayList<>();
        for (RoadSegmentPlacement segment : candidate.roadSegmentList()) {
            BlockPos p = segment.middlePos();
            stations.add(new int[]{p.getX(), p.getY(), p.getZ()});
        }
        RoadData withSpans = road(stations, spans);

        RoadData trimmed = JunctionTrimOps.trimSecondaryTailAtJunction(primary, withSpans, "spatial-end");
        assertNotNull(trimmed, "the pressing tail must be trimmed");
        // 路口位于尾段首站，即索引16，只保留0至16站。
        assertEquals(17, trimmed.roadSegmentList().size(), "keep up to the junction station");
        assertEquals(17, trimmed.targetY().size(), "target heights are cut together");
        assertEquals(8, trimmed.roadSegmentList().get(16).middlePos().getX(),
                "the junction station is the first tail station on the primary");
        // 裁切后只有最后的接点与主路重叠。

        Set<Long> primaryKeys = new HashSet<>();
        for (RoadSegmentPlacement segment : primary.roadSegmentList()) {
            BlockPos p = segment.middlePos();
            primaryKeys.add(((long) p.getX() << 32) ^ (p.getZ() & 0xffffffffL));
        }
        int overlaps = 0;
        for (RoadSegmentPlacement segment : trimmed.roadSegmentList()) {
            BlockPos p = segment.middlePos();
            long key = ((long) p.getX() << 32) ^ (p.getZ() & 0xffffffffL);
            if (primaryKeys.contains(key)) overlaps++;
        }
        assertEquals(1, overlaps, "only the junction station may remain on the primary");
        BlockPos last = trimmed.roadSegmentList().get(trimmed.roadSegmentList().size() - 1).middlePos();
        long lastKey = ((long) last.getX() << 32) ^ (last.getZ() & 0xffffffffL);
        assertTrue(primaryKeys.contains(lastKey), "the junction is the final retained station");
        // 保留区间内的跨度留下，尾段跨度同步移除。
        assertEquals(1, trimmed.spans().size());
        assertEquals(SpanType.BRIDGE, trimmed.spans().get(0).type());
        assertEquals(candidate.roadSegmentList().get(5).middlePos(),
                trimmed.spans().get(0).end());
    }

    @Test
    void crossingTheCutRetainsBothDirectionsAndTheConstructionRole() {
        var secondary = secondaryWithTail(8, 0);
        var stations = secondary.roadSegmentList();
        for (var type : List.of(SpanType.BRIDGE, SpanType.TUNNEL, SpanType.CULVERT,
                SpanType.ROAD_CROSSING, SpanType.PROTECTED_GAP)) {
            for (boolean reverse : List.of(false, true)) {
                var start = stations.get(reverse ? 18 : 12).middlePos();
                var end = stations.get(reverse ? 12 : 18).middlePos();
                var road = new RoadData(4, 1, List.of(), List.of(), stations, List.of(new RoadSpan(start, end, type)),
                        secondary.targetY(), 1, 2);
                var trimmed = JunctionTrimOps.trimSecondaryTailAtJunction(primary(), road, "spatial-end");
                assertNotNull(trimmed);
                assertEquals(List.of(new RoadSpan(stations.get(reverse ? 16 : 12).middlePos(),
                        stations.get(reverse ? 12 : 16).middlePos(), type)), trimmed.spans());
                assertTrue(RoadDataValidator.validateForPublication(trimmed).valid());
                var masks = ConstructionSpanMasks.of(trimmed, 0);
                assertEquals(0, masks.unmatchedCount());
                for (int i = 11; i <= 16; i++) {
                    assertEquals(i >= 12, masks.fixedGradeAt(i));
                    assertEquals(i >= 12 && type == SpanType.TUNNEL, masks.tunnelAt(i));
                    assertEquals(i >= 12 && type == SpanType.PROTECTED_GAP, masks.protectedGapAt(i));
                    assertEquals(i >= 12 && (type == SpanType.CULVERT || type == SpanType.ROAD_CROSSING),
                            masks.directCrossingAt(i));
                }
            }
        }
    }

    @Test
    void oneRetainedWaterStationKeepsItsDeckWithoutInvalidBridgeEndpoints() {
        var secondary = secondaryWithTail(8, 0);
        var stations = secondary.roadSegmentList();
        var contact = stations.get(16).middlePos();
        for (var type : List.of(SpanType.BRIDGE, SpanType.CULVERT)) {
            var span = new RoadSpan(contact, stations.getLast().middlePos(), type);
            var road = new RoadData(4, 1, List.of(), List.of(), stations, List.of(span), secondary.targetY(), 1, 2);
            var trimmed = JunctionTrimOps.trimSecondaryTailAtJunction(primary(), road, "shared-endpoint");
            assertNotNull(trimmed);
            assertEquals(List.of(new RoadSpan(contact, contact, SpanType.ROAD_CROSSING)), trimmed.spans());
            assertTrue(ConstructionSpanMasks.of(trimmed, 0).directCrossingAt(16));
            assertTrue(RoadDataValidator.validateForPublication(trimmed).valid());
        }
    }

    @Test
    void stackedGapsKeepTheirOwnStationsAndCannotMigrateToTheOtherLevel() {
        var stations = List.of(new int[]{0, 64, 0}, new int[]{1, 64, 0}, new int[]{2, 64, 0},
                new int[]{2, 80, 0}, new int[]{1, 80, 0}, new int[]{0, 80, 0});
        var low = new RoadSpan(new BlockPos(0, 64, 0), new BlockPos(1, 64, 0), SpanType.PROTECTED_GAP);
        var high = new RoadSpan(new BlockPos(0, 80, 0), new BlockPos(1, 80, 0), SpanType.PROTECTED_GAP);
        var both = RoadSnapService.deduplicateExactSpans(road(stations, List.of(low, high, low)));
        assertEquals(List.of(low, high), both.spans());
        assertEquals(List.of(low), JunctionTrimOps.retainSpans(both, 0, 3));
        var target = JunctionConnector.carryCompatibleNonPhysicalSpans(road(stations, List.of(low)),
                road(stations.subList(3, 6), List.of()));
        assertTrue(target.spans().isEmpty());
    }

    @Test
    void partialReusePreservesTheRestOfATunnelEvenWhenTheSpanCountStaysEqual() {
        var base = primary();
        var stations = base.roadSegmentList();
        var a = stations.get(1).middlePos();
        var b = stations.get(6).middlePos();
        var c = stations.get(8).middlePos();
        var tunnel = new RoadSpan(a, c, SpanType.TUNNEL);
        var reuse = new RoadSpan(b, c, SpanType.NETWORK_REUSE);
        var secondary = new RoadData(4, 1, List.of(), List.of(), stations, List.of(tunnel, reuse), base.targetY(), 1, 2);
        var primary = new RoadData(4, 1, List.of(), List.of(), stations,
                List.of(new RoadSpan(b, c, SpanType.TUNNEL)), base.targetY(), 3, 4);
        var owned = RoadSnapService.enforceNetworkReuseConstructionOwnership(secondary, primary);
        assertEquals(List.of(new RoadSpan(a, stations.get(5).middlePos(), SpanType.TUNNEL), reuse), owned.spans());
        var masks = ConstructionSpanMasks.of(owned, 0);
        assertEquals(5, masks.tunnelCount());
        assertEquals(3, masks.networkReuseCount());
        assertEquals(owned, RoadSnapService.enforceNetworkReuseConstructionOwnership(owned, primary));
        var upper = new RoadData(4, 1, List.of(), List.of(), stations, primary.spans(),
                java.util.Collections.nCopies(stations.size(), 80), 3, 4);
        assertEquals(secondary, RoadSnapService.enforceNetworkReuseConstructionOwnership(secondary, upper));
    }

    @Test
    void retainsAValidLongerConnectionForTheFinalCandidateRanking() {
        var options = new ArrayList<ConnectionOption>();
        var secondary = secondaryWithTail(8, 0);
        JunctionTrimOps.addConnectionOption(options, "spatial-end", secondary, primary());
        assertEquals(1, options.size());
        assertEquals(36, options.getFirst().constructionLength(), 1e-9);
    }

    @Test
    void tailWithoutPrimaryOverlapIsKept() {
        List<int[]> stations = new ArrayList<>();
        for (int i = 0; i < 17; i++) {
            stations.add(new int[]{100 - i * 4, 64, 200});
        }
        stations.add(new int[]{208, 64, 208});
        stations.add(new int[]{212, 64, 212});
        stations.add(new int[]{216, 64, 216});
        RoadData detached = road(stations, null);
        assertNull(JunctionTrimOps.trimSecondaryTailAtJunction(primary(), detached, "spatial-end"));
    }

    @Test
    void junctionMetadataInTheTailSuppressesTrimming() {
        RoadData candidate = secondaryWithTail(8, 0);
        List<int[]> stations = new ArrayList<>();
        for (RoadSegmentPlacement segment : candidate.roadSegmentList()) {
            BlockPos p = segment.middlePos();
            stations.add(new int[]{p.getX(), p.getY(), p.getZ()});
        }
        List<RoadSpan> spans = new ArrayList<>();
        spans.add(new RoadSpan(candidate.roadSegmentList().get(17).middlePos(),
                candidate.roadSegmentList().get(18).middlePos(), SpanType.NETWORK_REUSE));
        RoadData withReuse = road(stations, spans);
        assertNull(JunctionTrimOps.trimSecondaryTailAtJunction(primary(), withReuse, "shared-endpoint"));
    }

    @Test
    void trimThatWouldLeaveTooFewSegmentsIsRefused() {
        List<int[]> stations = new ArrayList<>();
        stations.add(new int[]{200, 64, 200});
        // 主路上的尾段有5站，裁切后路口会落在索引1。
        stations.add(new int[]{9, 64, 0});
        stations.add(new int[]{7, 64, 0});
        stations.add(new int[]{5, 64, 0});
        stations.add(new int[]{3, 64, 0});
        stations.add(new int[]{1, 64, 0});
        RoadData shortTail = road(stations, null);
        assertNull(JunctionTrimOps.trimSecondaryTailAtJunction(primary(), shortTail, "endpoint-corridor"));
    }

    @Test
    void reuseCorridorModesAreNeverTailTrimmed() {
        RoadData candidate = secondaryWithTail(8, 0);
        assertNull(JunctionTrimOps.trimSecondaryTailAtJunction(primary(), candidate, "parallel-overlap"));
        assertNull(JunctionTrimOps.trimSecondaryTailAtJunction(primary(), candidate, "two-junctions"));
    }
}
