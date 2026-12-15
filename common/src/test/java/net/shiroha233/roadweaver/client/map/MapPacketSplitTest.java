/* 文件职责：通过实际自定义载荷、压缩和帧编码验证地图分包及客户端整批提交。 */
package net.shiroha233.roadweaver.client.map;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.DecoderException;
import net.minecraft.core.BlockPos;
import net.minecraft.network.CompressionEncoder;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.Varint21LengthFieldPrepender;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.network.protocol.common.custom.DiscardedPayload;
import net.minecraft.resources.ResourceLocation;
import net.shiroha233.roadweaver.client.map.data.MapSnapshotStore;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.map.snapshot.MapLoadPhase;
import net.shiroha233.roadweaver.map.snapshot.MapRequestRect;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshot;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshotPatch;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshotPatch.RoadPolylinePatch;
import net.shiroha233.roadweaver.network.MapNetworkPayloads;
import net.shiroha233.roadweaver.network.MapNetworkPayloads.MapPartPayload;
import net.shiroha233.roadweaver.network.MapNetworkPayloads.MapPatchPayload;
import net.shiroha233.roadweaver.network.MapNetworkPayloads.MapSnapshotPayload;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

import static net.shiroha233.roadweaver.map.snapshot.MapLoadPhase.ROADS;
import static org.junit.jupiter.api.Assertions.*;

final class MapPacketSplitTest {
    private static final ResourceLocation DIM = ResourceLocation.withDefaultNamespace("overworld");
    private static final MapRequestRect RECT = new MapRequestRect(-100, -100, 100, 100);
    private static final StreamCodec<FriendlyByteBuf, CustomPacketPayload> CODEC = CustomPacketPayload.codec(
            id -> DiscardedPayload.codec(id, 1 << 20), List.of(
                    new CustomPacketPayload.TypeAndCodec<>(MapNetworkPayloads.SNAP, MapSnapshotPayload.CODEC),
                    new CustomPacketPayload.TypeAndCodec<>(MapNetworkPayloads.PATCH, MapPatchPayload.CODEC),
                    new CustomPacketPayload.TypeAndCodec<>(MapNetworkPayloads.PART, MapPartPayload.CODEC)));

    @Test
    void originalFrameBoundaryNowSplitsOnBothSidesWithoutLosingTheFinalRoad() {
        var roads = IntStream.range(0, 4026).mapToObj(i -> new RoadPolylinePatch(i,
                IntStream.range(0, 64).mapToObj(x -> new BlockPos(x, 64, i)).toList())).toList();
        for (int count : List.of(4025, 4026)) {
            var patch = roadsOnly(roads.subList(0, count));
            var snapshot = new MapSnapshotPayload(1, DIM, ROADS, 0, MapSnapshot.fromPatch(patch));
            var parts = MapNetworkPayloads.snapshotPackets(snapshot, true);
            var session = session(1);
            MapSnapshot result = null;
            for (var packet : parts) {
                var part = assertInstanceOf(MapPartPayload.class, roundTrip(packet));
                result = session.assemble(part.requestSeq(), part.dimension(), part.phase(), part.responseIndex(), part.part());
            }
            assertNotNull(result);
            assertEquals(patch.roads(), result.roadPatches());
            assertEquals(patch, joinPatch(MapNetworkPayloads.patchPackets(DIM, patch, true)));
        }
    }

    @Test
    void snapshotBeyondOneBatchCompletesRequestAndKeepsEveryRoad() {
        var points = Collections.nCopies(66_000, BlockPos.ZERO);
        // 每条折线略大于半包，复用点序，避免测试为大地图制造额外内存压力。
        var road = new RoadPolylinePatch(0, points);
        var roads = IntStream.rangeClosed(0, MapSnapshotPatch.Part.MAX_PARTS)
                .mapToObj(i -> new RoadPolylinePatch(i, road.points())).toList();
        var response = new MapSnapshotPayload(7, DIM, ROADS, 0, MapSnapshot.fromPatch(roadsOnly(roads)));
        var packets = MapNetworkPayloads.snapshotPackets(response, true);
        assertEquals(257, packets.size());
        var start = assertInstanceOf(MapSnapshotPayload.class, packets.getFirst());
        var session = session(7);
        assertTrue(session.markReceived(start.phase(), start.responseIndex(), start.snapshot()));
        assertTrue(session.isComplete());
        var store = MapSnapshotStore.fromSnapshot(start.snapshot());
        for (int i = 1; i < packets.size(); i++) {
            store.apply(assertInstanceOf(MapPatchPayload.class, packets.get(i)).patch());
        }
        assertEquals(roads, store.snapshot().roadPatches());
    }

    @Test
    void randomFullRoadSnapshotAndPatchFitBothFrameModesAndReassembleInOrder() {
        var random = new Random(231);
        var roads = IntStream.range(0, 4096).mapToObj(i -> new RoadPolylinePatch(random.nextLong(),
                IntStream.range(0, 64).mapToObj(j -> BlockPos.of(random.nextLong())).toList())).toList();
        var snapshot = MapSnapshot.withRoadPatches(List.of(), List.of(), List.of(), roads, Map.of());
        var packets = MapNetworkPayloads.snapshotPackets(new MapSnapshotPayload(7, DIM, ROADS, 0, snapshot), true);
        assertTrue(packets.size() > 1);
        var session = session(7);
        var store = new MapSnapshotStore();
        for (var packet : packets.reversed()) {
            var decoded = assertInstanceOf(MapPartPayload.class, roundTrip(packet));
            var result = session.assemble(decoded.requestSeq(), decoded.dimension(), decoded.phase(),
                    decoded.responseIndex(), decoded.part());
            if (decoded.part().index() > 0) {
                assertNull(result);
                assertNull(session.assemble(7, DIM, ROADS, 0, decoded.part()));
                assertFalse(session.isComplete());
                assertTrue(store.loadedRects(ROADS).isEmpty());
            } else {
                assertNotNull(result);
                assertEquals(roads, result.roadPatches());
                assertTrue(session.markReceived(ROADS, 0, result));
                store.merge(ROADS, RECT, result);
                assertFalse(session.markReceived(ROADS, 0, result));
            }
        }
        assertEquals(List.of(RECT), store.loadedRects(ROADS));
        assertTrue(session.isComplete());
        assertEquals(4096, store.snapshot().roadPatches().size());
        var patchPackets = MapNetworkPayloads.patchPackets(DIM, snapshot.asPatch(), true);
        assertEquals(roads, joinPatch(patchPackets).roads());
    }

    @Test
    void onlyCompleteBatchRemovesStaleKeysBeforeInstallingReplacementsEvenOnReplay() {
        var roads = IntStream.range(0, 482).mapToObj(i -> road(i, i * 3)).toList();
        var keys = LongStream.range(0, 482 * 17).boxed().toList();
        var patch = new MapSnapshotPatch(List.of(), Map.of(), List.of(), roads,
                List.of(new MapSnapshotPatch.LoadedRect(ROADS, RECT)), List.of(), keys);
        var packets = MapNetworkPayloads.patchPackets(DIM, patch, true);
        assertEquals(2, packets.size());
        var first = assertInstanceOf(MapPartPayload.class, roundTrip(packets.getFirst())).part();
        var last = assertInstanceOf(MapPartPayload.class, roundTrip(packets.getLast())).part();
        assertEquals(8192, first.data().removedRoadKeys().size());
        assertEquals(2, last.data().removedRoadKeys().size());
        var store = new MapSnapshotStore();
        var old = List.of(road(1, -10), road(8193, -20));
        store.apply(roadsOnly(old));
        assertNull(store.assemblePatch(last));
        assertEquals(old, store.snapshot().roadPatches());
        assertTrue(store.loadedRects(ROADS).isEmpty());
        var complete = store.assemblePatch(first);
        assertEquals(patch, complete);
        store.apply(complete);
        assertEquals(roads, store.snapshot().roadPatches());
        assertNull(store.assemblePatch(first));
        assertNull(store.assemblePatch(last));
        assertEquals(List.of(RECT), store.loadedRects(ROADS));

        // 旧客户端逐包应用时也必须先删后写，重发整批不会误删替换线。
        var legacy = MapNetworkPayloads.patchPackets(DIM, patch, false);
        for (int copy = 0; copy < 2; copy++) {
            for (var packet : legacy) store.apply(assertInstanceOf(MapPatchPayload.class, roundTrip(packet)).patch());
            assertEquals(roads, store.snapshot().roadPatches());
            assertEquals(List.of(RECT), store.loadedRects(ROADS));
        }
    }

    @Test
    void overlongRoadKeepsEveryPointAcrossThreeFragmentsAndARepeatedKeyIsIndependent() {
        var points = IntStream.range(0, 262145).mapToObj(i -> new BlockPos(i, 0, i % 39)).toList();
        var roads = List.of(new RoadPolylinePatch(1, points), road(1, -2));
        var patch = roadsOnly(roads);
        var packets = MapNetworkPayloads.patchPackets(DIM, patch, true);
        assertTrue(packets.size() >= 3);
        assertEquals(roads, joinPatch(packets).roads());
        var legacy = MapNetworkPayloads.patchPackets(DIM, roadsOnly(roads.subList(0, 1)), false);
        var sampled = assertInstanceOf(MapPatchPayload.class, roundTrip(legacy.getFirst())).patch().roads().getFirst();
        assertEquals(1, sampled.key());
        assertEquals(points.getFirst(), sampled.points().getFirst());
        assertEquals(points.getLast(), sampled.points().getLast());
    }

    @Test
    void retriesCannotCombineOldAndNewRectanglesOrApplyLateDeletions() {
        var patch = roadsOnly(IntStream.range(0, 4097).mapToObj(i -> road(i, i)).toList());
        var snapshot = MapSnapshot.fromPatch(patch);
        var response = new MapSnapshotPayload(1, DIM, ROADS, 0, snapshot);
        var old = MapNetworkPayloads.snapshotPackets(response, true);
        var newer = MapNetworkPayloads.snapshotPackets(response, true);
        assertEquals(2, old.size());
        var oldFirst = ((MapPartPayload) old.getFirst()).part();
        var oldLast = ((MapPartPayload) old.getLast()).part();
        var first = ((MapPartPayload) newer.getFirst()).part();
        var last = ((MapPartPayload) newer.getLast()).part();
        var session = session(1);
        assertNull(session.assemble(1, DIM, ROADS, 0, oldFirst));
        assertTrue(session.needsRetry(System.currentTimeMillis() + 16_000));
        assertNull(session.assemble(1, DIM, ROADS, 0, last));
        assertNull(session.assemble(1, DIM, ROADS, 0, oldLast));
        assertNull(session.assemble(1, DIM, MapLoadPhase.CONNECTIONS, 0, first));
        assertNull(session.assemble(1, DIM, ROADS, 1, first));
        assertNull(session.assemble(2, DIM, ROADS, 0, first));
        assertNull(session.assemble(1, ResourceLocation.withDefaultNamespace("the_end"), ROADS, 0, first));
        assertFalse(session.markReceived(ROADS, -1, snapshot));
        assertFalse(session.markReceived(MapLoadPhase.STRUCTURES, 0, snapshot));
        assertEquals(patch.roads(), session.assemble(1, DIM, ROADS, 0, first).roadPatches());
        assertTrue(session.markReceived(ROADS, 0, snapshot));
        assertFalse(session.needsRetry(Long.MAX_VALUE));
        assertNull(session.assemble(1, DIM, ROADS, 0, first));
        assertNotEquals(new MapState().incrementAndGetRequestSeq(), new MapState().incrementAndGetRequestSeq());
        var store = new MapSnapshotStore();
        assertNull(store.assemblePatch(first));
        store.clearRoadLayer();
        assertNull(store.assemblePatch(last));
        assertNull(store.assemblePatch(first));
    }

    @Test
    void mixedUtf8AndCountLimitedCollectionsRoundTripWithSources() {
        var structures = IntStream.range(0, 2049).mapToObj(i -> new StructureInfo(new BlockPos(i, 0, 0),
                "村".repeat(256))).toList();
        var sources = Map.of(BlockPos.ZERO, 1, structures.getLast().pos(), 0);
        var edge = new StructureConnection(BlockPos.ZERO, BlockPos.ZERO.east(), ConnectionStatus.FAILED);
        var edges = Collections.nCopies(4097, edge);
        var rect = new MapSnapshotPatch.LoadedRect(MapLoadPhase.CONNECTIONS, RECT);
        var patch = new MapSnapshotPatch(structures, sources, edges, List.of(road(2, 10)),
                Collections.nCopies(1025, rect), edges, List.of());
        var result = joinPatch(MapNetworkPayloads.patchPackets(DIM, patch, true));
        assertEquals(structures, result.structures());
        sources.forEach((pos, source) -> assertEquals(source, result.structureSources().get(pos)));
        assertEquals(edges, result.connections());
        assertEquals(edges, result.removedConnections());
        assertEquals(patch.loadedRects(), result.loadedRects());
        assertEquals(patch.roads(), result.roads());
    }

    @Test
    void missingPatchRequestsOneRefreshAndKeepsOldRoadsVisibleUntilReplacement() {
        var store = new MapSnapshotStore();
        var original = List.of(road(17, 10));
        store.merge(ROADS, RECT, MapSnapshot.fromPatch(roadsOnly(original)));
        var patch = new MapSnapshotPatch(List.of(), Map.of(), List.of(), List.of(), List.of(),
                List.of(), LongStream.range(0, 8193).boxed().toList());
        var packets = MapNetworkPayloads.patchPackets(DIM, patch, true);
        var first = assertInstanceOf(MapPartPayload.class, roundTrip(packets.getFirst())).part();
        var last = assertInstanceOf(MapPartPayload.class, roundTrip(packets.getLast())).part();
        assertNull(store.assemblePatch(first));
        assertFalse(store.retryIncompletePatch(System.currentTimeMillis()));
        assertEquals(List.of(RECT), store.loadedRects(ROADS));
        assertTrue(store.retryIncompletePatch(System.currentTimeMillis() + 16_000));
        assertTrue(store.loadedRects(ROADS).isEmpty());
        assertEquals(original, store.snapshot().roadPatches());
        assertNull(store.assemblePatch(last));
        assertFalse(store.retryIncompletePatch(Long.MAX_VALUE));
        var assembly = new MapSnapshotPatch.Assembly();
        assertNull(assembly.accept(first));
        long progress = assembly.lastProgressMs();
        assertNull(assembly.accept(first));
        assertEquals(progress, assembly.lastProgressMs());
        assertTrue(assembly.takeRefreshRequest(progress + 15_000));
    }

    @Test
    void exactCountLimitKeepsOriginalCodecAndNextEntrySplitsWithoutDroppingTheTail() {
        var roads = IntStream.range(0, 4097).mapToObj(i -> road(i, i)).toList();
        var keys = LongStream.range(0, 8193).boxed().toList();
        var atLimit = new MapSnapshotPatch(List.of(), Map.of(), List.of(), roads.subList(0, 4096),
                List.of(), List.of(), keys.subList(0, 8192));
        var small = MapNetworkPayloads.patchPackets(DIM, atLimit, true);
        assertEquals(1, small.size());
        assertEquals(atLimit, assertInstanceOf(MapPatchPayload.class, roundTrip(small.getFirst())).patch());
        var larger = new MapSnapshotPatch(List.of(), Map.of(), List.of(), roads, List.of(), List.of(), keys);
        assertEquals(larger, joinPatch(MapNetworkPayloads.patchPackets(DIM, larger, true)));
        assertThrows(IllegalArgumentException.class, () -> new MapSnapshotPatch.Part(1, 0, 2, true, atLimit));
        assertThrows(IllegalArgumentException.class, () -> new MapSnapshotPatch.Part(1, 2, 2, false, atLimit));
        assertThrows(IllegalArgumentException.class, () -> new MapSnapshotPatch.Part(1, 0, Integer.MAX_VALUE, false, atLimit));
    }

    @Test
    void legacySnapshotUsesOneReplacementThenAdditivePatchesAndSmallPacketsStayCompatible() {
        var roads = IntStream.range(0, 4097).mapToObj(i -> road(i, i)).toList();
        var snapshot = MapSnapshot.fromPatch(roadsOnly(roads));
        var response = new MapSnapshotPayload(7, DIM, ROADS, 0, snapshot);
        var packets = MapNetworkPayloads.snapshotPackets(response, false);
        var store = new MapSnapshotStore();
        store.apply(roadsOnly(List.of(road(-1, 0))));
        store.merge(ROADS, RECT, assertInstanceOf(MapSnapshotPayload.class, roundTrip(packets.getFirst())).snapshot());
        for (int i = 1; i < packets.size(); i++) {
            store.apply(assertInstanceOf(MapPatchPayload.class, roundTrip(packets.get(i))).patch());
        }
        assertEquals(roads, store.snapshot().roadPatches());
        var empty = new MapSnapshotPayload(7, DIM, ROADS, 0, MapSnapshot.empty());
        assertSame(empty, MapNetworkPayloads.snapshotPackets(empty, true).getFirst());
        var small = roadsOnly(List.of(road(5, 0)));
        assertEquals(List.of(new MapPatchPayload(DIM, small)), MapNetworkPayloads.patchPackets(DIM, small, true));
        var tooMany = new MapPatchPayload(DIM, new MapSnapshotPatch(List.of(), Map.of(), List.of(), List.of(),
                List.of(), List.of(), Collections.nCopies(8193, 0L)));
        assertThrows(DecoderException.class, () -> roundTrip(tooMany));
    }

    private static MapLoadSession session(int seq) {
        return new MapLoadSession(seq, DIM, List.of(new MapLoadSession.ResponseRequest(ROADS, RECT)));
    }

    private static RoadPolylinePatch road(long key, int start) {
        return new RoadPolylinePatch(key, List.of(new BlockPos(start, 0, 0), new BlockPos(start + 1, 0, 0)));
    }

    private static MapSnapshotPatch roadsOnly(List<RoadPolylinePatch> roads) {
        return new MapSnapshotPatch(List.of(), Map.of(), List.of(), roads, List.of());
    }

    private static MapSnapshotPatch joinPatch(List<CustomPacketPayload> packets) {
        var assembly = new MapSnapshotPatch.Assembly();
        MapSnapshotPatch complete = null;
        for (var packet : packets.reversed()) {
            assertNull(complete);
            var decoded = assertInstanceOf(MapPartPayload.class, roundTrip(packet));
            assertNull(decoded.phase());
            complete = assembly.accept(decoded.part());
        }
        assertNotNull(complete);
        return complete;
    }

    private static CustomPacketPayload roundTrip(CustomPacketPayload packet) {
        var buffer = new FriendlyByteBuf(Unpooled.buffer());
        try {
            buffer.writeVarInt(25);
            CODEC.encode(buffer, packet);
            assertTrue(buffer.readableBytes() <= 1 << 20);
            checkFrame(buffer, false);
            checkFrame(buffer, true);
            assertEquals(25, buffer.readVarInt());
            var decoded = CODEC.decode(buffer);
            assertEquals(0, buffer.readableBytes());
            return decoded;
        } finally {
            buffer.release();
        }
    }

    private static void checkFrame(ByteBuf input, boolean compress) {
        var channel = new EmbeddedChannel(new Varint21LengthFieldPrepender());
        if (compress) channel.pipeline().addLast(new CompressionEncoder(256));
        try {
            assertTrue(channel.writeOutbound(input.retainedDuplicate()));
            ByteBuf frame = channel.readOutbound();
            try {
                int length = new FriendlyByteBuf(frame).readVarInt();
                assertEquals(frame.readableBytes(), length);
                assertTrue(length <= 2_097_151);
            } finally {
                frame.release();
            }
        } finally {
            channel.finishAndReleaseAll();
        }
    }
}
