package net.shiroha233.roadweaver.planning;

import org.junit.jupiter.api.Test;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import java.util.List;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/** 从原始端点、已定稿站高与跨度选择接入站。 */
class ExistingRoadAttachmentTest {

    @Test
    void preservesTheIsolatedEndpointInBothDirections() {
        var orphan = new BlockPos(0, 64, 64);
        var connected = new BlockPos(256, 64, 0);
        var anchor = new BlockPos(0, 64, 0);
        var roads = List.of(road(List.of(anchor, connected), List.of()));
        var forward = ExistingRoadAttachment.find(connection(orphan, connected), 128, roads);
        assertNotNull(forward);
        assertEquals(orphan, forward.from());
        assertEquals(anchor, forward.to());
        var reverse = ExistingRoadAttachment.find(connection(connected, orphan), 128, roads);
        assertNotNull(reverse);
        assertEquals(anchor, reverse.from());
        assertEquals(orphan, reverse.to());
    }

    @Test
    void aNearSideSpurCannotReplaceTheFarVillage() {
        var start = new BlockPos(-2400, 0, 2048);
        var far = new BlockPos(-3264, 0, 2848);
        var junction = new BlockPos(-2400, 308, 2042);
        var roads = List.of(road(List.of(junction, junction.north(12)), List.of()));
        assertEquals(new StructureConnection(junction, far, ConnectionStatus.PLANNED),
                ExistingRoadAttachment.find(connection(start, far), 256, roads));
        assertEquals(new StructureConnection(far, junction, ConnectionStatus.PLANNED),
                ExistingRoadAttachment.find(connection(far, start), 256, roads));
        var separate = List.of(roads.getFirst(), road(List.of(far.east(11), far.east(15)), List.of()));
        assertEquals(new StructureConnection(junction, far, ConnectionStatus.PLANNED),
                ExistingRoadAttachment.find(connection(start, far), 256, separate));
    }

    @Test
    void oneRoadInsideBothSearchCirclesCanStillBeOnTheSameBank() {
        var village = new BlockPos(672, 0, -3584);
        var far = new BlockPos(432, 0, -3840);
        var near = new BlockPos(680, 107, -3585);
        var roads = List.of(road(List.of(near, near.east(1)), List.of()));
        for (int radius : new int[]{128, 256, 512}) {
            assertEquals(new StructureConnection(near, far, ConnectionStatus.PLANNED),
                    ExistingRoadAttachment.find(connection(village, far), radius, roads));
            assertEquals(new StructureConnection(far, near, ConnectionStatus.PLANNED),
                    ExistingRoadAttachment.find(connection(far, village), radius, roads));
        }
    }

    @Test
    void twoIsolatedEndpointsKeepTheEndpointWithTheShorterUsableAccess() {
        var from = new BlockPos(0, 64, 80);
        var to = new BlockPos(256, 64, 48);
        var anchor = new BlockPos(256, 64, 0);
        var selected = ExistingRoadAttachment.find(connection(from, to), 128,
                List.of(road(List.of(new BlockPos(0, 64, 0), anchor), List.of())));
        assertNotNull(selected);
        assertEquals(anchor, selected.from());
        assertEquals(to, selected.to());
    }

    @Test
    void doesNotReplaceTwoAlreadyConnectedEndpoints() {
        var a = new BlockPos(0, 64, 0);
        var b = new BlockPos(256, 64, 0);
        assertNull(ExistingRoadAttachment.find(connection(a, b), 128,
                List.of(road(List.of(a, b), List.of()))));
    }

    @Test
    void unavailableAndBorrowedStationsCannotServeAsPhysicalAnchors() {
        for (var type : List.of(SpanType.PROTECTED_GAP, SpanType.NETWORK_REUSE)) {
            var a = new BlockPos(0, 64, 0);
            var b = new BlockPos(256, 64, 0);
            assertNull(ExistingRoadAttachment.find(connection(a.south(64), b.south(64)), 128,
                    List.of(road(List.of(a, b), List.of(new RoadSpan(a, b, type))))));
        }
    }

    private static StructureConnection connection(BlockPos a, BlockPos b) {
        return new StructureConnection(a, b, ConnectionStatus.FAILED);
    }

    private static RoadData road(List<BlockPos> centers, List<RoadSpan> spans) {
        return new RoadData(3, 0, List.of(), List.of(),
                centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList(),
                spans, centers.stream().map(BlockPos::getY).toList(), 1, 2);
    }

    @Test
    void choosesTheBankAtItsFinalElevationInsteadOfTheCloserBridgeOrTunnel() {
        var isolated = new BlockPos(0, 64, 40);
        var connected = new BlockPos(256, 64, 0);
        var bank = new BlockPos(0, 71, -32);
        var a = new BlockPos(0, 82, 4);
        var b = new BlockPos(0, 82, 0);
        for (var type : List.of(SpanType.BRIDGE, SpanType.TUNNEL, SpanType.CULVERT, SpanType.ROAD_CROSSING)) {
            var base = road(List.of(bank, a, b, connected), List.of(new RoadSpan(a, b, type)));
            var existing = new RoadData(3, 0, List.of(), List.of(), base.roadSegmentList(), base.spans(),
                    List.of(65, 82, 82, 64), 1, 2);
            var selected = ExistingRoadAttachment.find(connection(isolated, connected), 128, List.of(existing));
            assertNotNull(selected);
            assertEquals(bank.atY(65), selected.to());
        }
    }

    @Test
    void nearbyRoadIsOnlyConnectedWhereItsPavementActuallyReachesTheEndpoint() {
        var anchor = new BlockPos(1073, 68, -1158);
        var other = anchor.east(60);
        var existing = road(List.of(anchor, other), List.of());
        for (int gap : new int[]{4, 7, 8, 12}) {
            var entry = anchor.south(gap);
            assertEquals(anchor, ExistingRoadAttachment.find(connection(entry, other), 64, List.of(existing)).to());
        }
        var high = anchor.south(8).above(56);
        var stacked = road(List.of(high, anchor, other), List.of());
        assertEquals(anchor, ExistingRoadAttachment.find(connection(high.below(56), other), 64, List.of(stacked)).to());
        assertNull(ExistingRoadAttachment.find(connection(high, other), 64, List.of(stacked)));
    }

    @Test
    void failedDirectLinkCanUseALongerOrShortButDistinctAccess() {
        var from = new BlockPos(0, 64, 0);
        var to = new BlockPos(40, 64, 0);
        for (int gap : new int[]{13, 31, 40, 64}) {
            var anchor = from.west(gap);
            var roads = List.of(road(List.of(anchor, anchor.west(2)), List.of()));
            assertEquals(anchor, ExistingRoadAttachment.find(connection(from, to), 64, roads).to());
            assertEquals(anchor, ExistingRoadAttachment.find(connection(to, from), 64, roads).from());
            assertNull(ExistingRoadAttachment.find(connection(from, to), gap - 1, roads));
        }
        assertNull(ExistingRoadAttachment.find(connection(from, to), 64,
                List.of(road(List.of(to, to.east(1)), List.of()))), "仅能原样重试时跳过改接");
    }

    @Test
    void measuredVillageOffsetsPreferTheNearestUnconnectedEnd() {
        for (int[] sample : new int[][]{{17, 49, 784}, {64, 873, 1062}, {0, 55, 1098}}) {
            var from = new BlockPos(0, 64, 0);
            var to = from.east(sample[2]);
            var a = from.north(sample[0]);
            var b = to.south(sample[1]);
            var selected = ExistingRoadAttachment.find(connection(from, to), 256,
                    List.of(road(List.of(a, b), List.of())));
            assertNotNull(selected);
            if (sample[0] == 0) assertEquals(b, selected.from());
            else assertEquals(a, selected.to());
        }
    }
}
