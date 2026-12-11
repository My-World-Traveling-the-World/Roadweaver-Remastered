/* 文件职责：验证端点接驳的候选顺序、保留范围、借道锚段和失败隔离。 */
package net.shiroha233.roadweaver.pathlogic.postprocess;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CancellationException;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class EndpointConnectOpsTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void stableSnapRunPrecedesACloserSharedEndpointAtEitherEnd() {
        var primary = horizontal(64);
        for (boolean atStart : List.of(true, false)) {
            var secondary = branch(atStart, 64);
            var fallback = EndpointApproachConnector.findSharedEndpointApproach(primary, null, secondary, null, atStart);
            assertNotNull(fallback);
            assertEquals(atStart ? 0 : 30, fallback.secondaryIndex(), "共有端点本身存在更近的接法");

            var connected = endpoints(primary, secondary, atStart).connect(atStart, 11, atStart);
            assertNotNull(connected);
            var reuse = span(connected, SpanType.NETWORK_REUSE);
            assertEquals(new BlockPos(atStart ? 23 : 32, 64, 0), reuse.start());
            assertEquals(new BlockPos(atStart ? 32 : 23, 64, 0), reuse.end());
            assertEquals(10, JunctionTrimOps.networkReuseStationCount(connected));
            assertSame(atStart ? secondary.roadSegmentList().getLast() : secondary.roadSegmentList().getFirst(),
                    atStart ? connected.roadSegmentList().getLast() : connected.roadSegmentList().getFirst(),
                    "远离接点的一端沿用原分站");
            assertEquals(secondary.ownerA2dKey(), connected.ownerA2dKey());
            assertEquals(secondary.ownerB2dKey(), connected.ownerB2dKey());
            assertTrue(RoadDataValidator.validateFinalRoad(connected).valid());
        }
    }

    @Test
    void retainedSpansSurviveAndRemovedEndpointSpansAreDiscarded() {
        var primary = horizontal(64);
        for (boolean atStart : List.of(true, false)) {
            var original = branch(atStart, 64);
            var retained = range(original, 12, 15, SpanType.PROTECTED_GAP);
            var removed = range(original, atStart ? 0 : 29, atStart ? 1 : 30, SpanType.CULVERT);
            var secondary = withSpans(original, List.of(retained, removed));
            var connected = endpoints(primary, secondary, atStart).connect(atStart, 11, atStart);

            assertNotNull(connected);
            assertTrue(connected.spans().contains(retained));
            assertFalse(connected.spans().contains(removed));
            var junction = span(connected, SpanType.JUNCTION_ANCHOR);
            var centers = connected.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
            assertTrue(centers.contains(junction.start()));
            assertTrue(centers.contains(junction.end()));
            assertEquals(List.of(retained, removed), secondary.spans(), "拼接不反写原次路跨度");
            assertEquals(original.roadSegmentList(), secondary.roadSegmentList());
        }
    }

    @Test
    void blockedAnchorFallsBackToTheOtherDirectionAndARejectedAttemptLeavesInputsIntact() {
        var surface = horizontal(64);
        var secondary = branch(true, 64);
        var primary = withSpans(surface, List.of(range(surface, 0, 31, SpanType.BRIDGE)));
        var accepted = endpoints(primary, secondary, true).connect(true, 11, true);
        assertNotNull(accepted);
        var reuse = span(accepted, SpanType.NETWORK_REUSE);
        assertEquals(new BlockPos(41, 64, 0), reuse.start());
        assertEquals(new BlockPos(32, 64, 0), reuse.end(), "保留掩码阻断首选方向后使用反向锚段");

        var blocked = withSpans(surface, List.of(range(surface, 0, 31, SpanType.BRIDGE),
                range(surface, 33, 60, SpanType.ROAD_CROSSING)));
        assertNull(endpoints(blocked, secondary, true).connect(true, 11, true));
        assertEquals(Collections.nCopies(61, 64), primary.targetY());
        assertEquals(Collections.nCopies(31, 64), secondary.targetY());
        assertEquals(2, blocked.spans().size());
        assertEquals(accepted, endpoints(primary, secondary, true).connect(true, 11, true),
                "后续候选不继承失败尝试的临时站序或高程");
    }

    @Test
    void ordinaryHeightTransitionKeepsItsMarkerAndTheLowBranchProfile() {
        var primary = horizontal(64);
        var secondary = branch(true, 60);
        int[] targets = new int[31];
        Arrays.fill(targets, -1);
        var context = new EndpointConnectOps.EndpointConnections(primary, null, secondary, null, targets, List.of());
        var connected = context.connect(true, RoadData.NO_OWNER_2D, null);

        assertNotNull(connected, "没有单调吸附证据时仍保留高差过渡候选");
        assertNotNull(span(connected, SpanType.JUNCTION_ANCHOR));
        assertTrue(connected.spans().stream().noneMatch(value -> value.type() == SpanType.TUNNEL_JUNCTION));
        assertEquals(60, connected.targetY().getLast());
        assertEquals(Collections.nCopies(61, 64), primary.targetY());
        assertEquals(Collections.nCopies(31, 60), secondary.targetY());
        assertTrue(RoadDataValidator.validateFinalRoad(connected).valid());
    }

    @Test
    void tunnelJoinKeepsTheLowBranchAndTunnelJunctionMetadata() {
        var surface = horizontal(64);
        var branch = branch(true, 60);
        var primary = withSpans(surface, List.of(range(surface, 0, 60, SpanType.TUNNEL)));
        var secondary = withSpans(branch, List.of(range(branch, 0, 30, SpanType.TUNNEL)));
        var connected = endpoints(primary, secondary, true).connect(true, 11, true);

        assertNotNull(connected);
        assertNotNull(span(connected, SpanType.TUNNEL_JUNCTION));
        assertTrue(connected.spans().stream().noneMatch(value -> value.type() == SpanType.JUNCTION_ANCHOR));
        assertEquals(60, connected.targetY().getLast());
        assertEquals(Collections.nCopies(61, 64), primary.targetY());
        assertEquals(Collections.nCopies(31, 60), secondary.targetY());
        for (int station = 1; station < connected.targetY().size(); station++) {
            assertTrue(Math.abs(connected.targetY().get(station) - connected.targetY().get(station - 1)) <= 1,
                    "洞内低位接坡保留连续整数台阶");
        }
    }

    @Test
    void productionCandidateSelectionUsesTheEndpointContextAndRetainsTheFarEnd() {
        var primary = horizontal(64);
        var original = branch(false, 64);
        var protectedGap = range(original, 4, 7, SpanType.PROTECTED_GAP);
        var secondary = withSpans(original, List.of(protectedGap));
        var connected = JunctionConnector.connectSecondaryToPrimaryOnce(primary, secondary);

        assertNotNull(connected);
        assertSame(secondary.roadSegmentList().getFirst(), connected.roadSegmentList().getFirst());
        assertEquals(secondary.targetY().getFirst(), connected.targetY().getFirst());
        assertTrue(connected.spans().contains(protectedGap));
        assertTrue(JunctionTrimOps.networkReuseStationCount(connected) >= 10);
        assertTrue(RoadDataValidator.validateFinalRoad(connected).valid());
        assertEquals(31, secondary.roadSegmentList().size());
        assertEquals(List.of(protectedGap), secondary.spans());
        assertEquals(Collections.nCopies(61, 64), primary.targetY());
    }

    @Test
    void cancellationDuringCandidateSearchPropagatesAndPreservesTheInterruptFlag() {
        var primary = horizontal(64);
        var secondary = branch(true, 64);
        var cancellation = new CancellationException("取消端点候选遍历");
        var runs = new AbstractList<int[]>() {
            @Override
            public int[] get(int index) {
                throw cancellation;
            }

            @Override
            public int size() {
                return 1;
            }
        };
        var context = new EndpointConnectOps.EndpointConnections(primary, null, secondary, null, new int[31], runs);
        Thread.currentThread().interrupt();
        try {
            assertSame(cancellation, assertThrows(CancellationException.class,
                    () -> context.connect(true, 11, true)));
            assertTrue(Thread.currentThread().isInterrupted());
            assertEquals(Collections.nCopies(61, 64), primary.targetY());
            assertEquals(Collections.nCopies(31, 64), secondary.targetY());
            assertTrue(secondary.spans().isEmpty());
        } finally {
            Thread.interrupted();
        }
    }

    private static EndpointConnectOps.EndpointConnections endpoints(RoadData primary, RoadData secondary, boolean atStart) {
        int[] targets = new int[secondary.roadSegmentList().size()];
        Arrays.fill(targets, -1);
        int from = atStart ? 0 : targets.length - 3;
        for (int offset = 0; offset < 3; offset++) targets[from + offset] = atStart ? 30 + offset : 32 - offset;
        return new EndpointConnectOps.EndpointConnections(primary, RoadSnapService.junctionBlockedSpanMask(primary),
                secondary, RoadSnapService.junctionBlockedSpanMask(secondary), targets, List.of(new int[]{from, from + 2}));
    }

    private static RoadData horizontal(int height) {
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int x = 0; x <= 60; x++) {
            var center = new BlockPos(x, height, 0);
            stations.add(new RoadSegmentPlacement(center, List.of(center)));
        }
        return new RoadData(5, 0, List.of(), List.of(), stations, List.of(),
                Collections.nCopies(stations.size(), height), 11, 12);
    }

    private static RoadData branch(boolean atStart, int height) {
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int index = 0; index <= 30; index++) {
            var center = new BlockPos(30, height, atStart ? index : 30 - index);
            stations.add(new RoadSegmentPlacement(center, List.of(center)));
        }
        return new RoadData(5, 0, List.of(), List.of(), stations, List.of(),
                Collections.nCopies(stations.size(), height), atStart ? 11 : 13, atStart ? 13 : 11);
    }

    private static RoadData withSpans(RoadData road, List<RoadSpan> spans) {
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                road.roadSegmentList(), spans, road.targetY(), road.ownerA2dKey(), road.ownerB2dKey());
    }

    private static RoadSpan range(RoadData road, int first, int last, SpanType type) {
        return new RoadSpan(road.roadSegmentList().get(first).middlePos(), road.roadSegmentList().get(last).middlePos(), type);
    }

    private static RoadSpan span(RoadData road, SpanType type) {
        return road.spans().stream().filter(value -> value.type() == type).findFirst().orElseThrow();
    }
}
