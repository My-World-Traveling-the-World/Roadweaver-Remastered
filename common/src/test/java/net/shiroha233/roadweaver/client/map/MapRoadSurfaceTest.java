/* 文件职责：核对铺面元数据从快照编码、分包到客户端缓存的完整传递。 */
package net.shiroha233.roadweaver.client.map;

import io.netty.buffer.Unpooled;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.shiroha233.roadweaver.client.map.data.MapSnapshotStore;
import net.shiroha233.roadweaver.client.map.render.MapRenderers;
import net.shiroha233.roadweaver.map.snapshot.MapRoadSurface;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshot;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshotPatch;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshotPatch.RoadPolylinePatch;
import net.shiroha233.roadweaver.network.MapNetworkPayloads;
import net.shiroha233.roadweaver.network.MapSnapshotCodec;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MapRoadSurfaceTest {
    @Test void snapshotAndPatchRetainAllSurfacesAndExtendedNegativeHeights() {
        var points = IntStream.range(0, 6).mapToObj(i -> new BlockPos(-30 + i, i % 2 == 0 ? -200 : 5000, 4)).toList();
        var road = new RoadPolylinePatch(7, points, List.of(MapRoadSurface.values()));
        var snapshot = MapSnapshot.fromPatch(patch(road));
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            MapSnapshotCodec.write(buf, snapshot);
            assertEquals(List.of(road), MapSnapshotCodec.read(buf).roadPatches());
            assertEquals(0, buf.readableBytes());
            MapSnapshotCodec.writePatch(buf, snapshot.asPatch());
            assertEquals(patch(road), MapSnapshotCodec.readPatch(buf));
            assertEquals(0, buf.readableBytes());
        } finally { buf.release(); }
    }

    @Test void oversizedPolylineKeepsSurfaceBoundariesAcrossEveryFragment() {
        int count = 170_000;
        var points = IntStream.range(0, count).mapToObj(i -> new BlockPos(i, -1, 0)).toList();
        var surfaces = IntStream.range(0, count).mapToObj(i -> MapRoadSurface.values()[i % 6]).toList();
        var road = new RoadPolylinePatch(8, points, surfaces);
        var dimension = ResourceLocation.withDefaultNamespace("overworld");
        var packets = MapNetworkPayloads.patchPackets(dimension, patch(road), true);
        assertTrue(packets.size() >= 3);
        var assembly = new MapSnapshotPatch.Assembly();
        MapSnapshotPatch joined = null;
        for (var packet : packets.reversed()) {
            var part = assertInstanceOf(MapNetworkPayloads.MapPartPayload.class, packet);
            var buf = new FriendlyByteBuf(Unpooled.buffer());
            try {
                MapNetworkPayloads.MapPartPayload.CODEC.encode(buf, part);
                assertTrue(buf.readableBytes() < 1 << 20);
                var decoded = MapNetworkPayloads.MapPartPayload.CODEC.decode(buf);
                joined = assembly.accept(decoded.part());
            } finally { buf.release(); }
        }
        assertEquals(patch(road), joined);
        var store = new MapSnapshotStore();
        store.apply(joined);
        assertEquals(List.of(road), store.snapshot().roadPatches());
    }

    @Test void downsampledSinglePacketKeepsTheSurfaceOfEachSelectedPoint() {
        int count = 100_000;
        var points = IntStream.range(0, count).mapToObj(i -> new BlockPos(i, 5000, 0)).toList();
        var surfaces = IntStream.range(0, count).mapToObj(i -> MapRoadSurface.values()[i % 6]).toList();
        var road = new RoadPolylinePatch(9, points, surfaces);
        var packets = MapNetworkPayloads.patchPackets(ResourceLocation.withDefaultNamespace("overworld"), patch(road), false);
        var sampled = assertInstanceOf(MapNetworkPayloads.MapPatchPayload.class, packets.getFirst()).patch().roads().getFirst();
        assertEquals(points.getLast(), sampled.points().getLast());
        for (int i = 0; i < sampled.points().size(); i++) {
            assertEquals(surfaces.get(sampled.points().get(i).getX()), sampled.surface(i));
        }
    }

    @Test void lodKeepsBothSidesOfHalfStepsAndEveryBridgeTunnelBoundary() {
        var road = new RoadPolylinePatch(1, IntStream.range(0, 8).mapToObj(i -> new BlockPos(i, -1, 0)).toList(),
                List.of(MapRoadSurface.ROAD, MapRoadSurface.ROAD, MapRoadSurface.ROAD_HALF,
                        MapRoadSurface.BRIDGE_HALF, MapRoadSurface.BRIDGE_HALF,
                        MapRoadSurface.TUNNEL_HALF, MapRoadSurface.TUNNEL_HALF, MapRoadSurface.ROAD));
        var lines = new ArrayList<MapRenderers.RoadLine>();
        var cache = new MapRenderers.RoadPolylineCache();
        cache.forEachSurface(List.of(road), 160, (x1, z1, x2, z2) -> true, lines::add);
        assertTrue(lines.stream().anyMatch(l -> l.from().x == 1 && l.to().x == 2
                && l.from().y == -1 && l.to().y == -0.5));
        assertTrue(lines.stream().anyMatch(l -> l.kind() == MapRoadSurface.Kind.BRIDGE));
        assertTrue(lines.stream().anyMatch(l -> l.kind() == MapRoadSurface.Kind.TUNNEL));
        assertEquals(7, lines.getLast().to().x);
    }

    @Test void singleStationTunnelRetainsItsStyleAtAnyZoom() {
        var road = new RoadPolylinePatch(1, List.of(BlockPos.ZERO, new BlockPos(1, 0, 0), new BlockPos(2, 0, 0)),
                List.of(MapRoadSurface.ROAD, MapRoadSurface.TUNNEL, MapRoadSurface.ROAD));
        var lines = new ArrayList<MapRenderers.RoadLine>();
        new MapRenderers.RoadPolylineCache().forEachSurface(List.of(road), 160,
                (x1, z1, x2, z2) -> true, lines::add);
        var tunnel = lines.stream().filter(l -> l.kind() == MapRoadSurface.Kind.TUNNEL).toList();
        assertEquals(2, tunnel.size());
        assertEquals(0.5, tunnel.getFirst().from().x);
        assertEquals(1.5, tunnel.getLast().to().x);
    }

    @Test void mutableCoordinatesFreezeWithoutLosingHalfHeightOrTunnelType() {
        var cursor = new BlockPos.MutableBlockPos(-2, -1, 0);
        var road = new RoadPolylinePatch(1, List.of(cursor, BlockPos.ZERO),
                List.of(MapRoadSurface.TUNNEL_HALF, MapRoadSurface.TUNNEL));
        var store = new MapSnapshotStore();
        store.apply(patch(road));
        cursor.set(99, 99, 99);
        var saved = store.snapshot().roadPatches().getFirst();
        assertEquals(new BlockPos(-2, -1, 0), saved.points().getFirst());
        assertEquals(MapRoadSurface.TUNNEL_HALF, saved.surface(0));
    }

    private static MapSnapshotPatch patch(RoadPolylinePatch road) {
        return new MapSnapshotPatch(List.of(), Map.of(), List.of(), List.of(road), List.of());
    }
}
