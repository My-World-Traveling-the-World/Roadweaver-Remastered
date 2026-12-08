/* 文件职责：核对共享快照编解码与客户端端点显示切换。 */
package net.shiroha233.roadweaver.client.map;

import io.netty.buffer.Unpooled;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.shiroha233.roadweaver.client.map.data.MapFilterState;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.map.snapshot.MapLoadPhase;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshot;
import net.shiroha233.roadweaver.network.MapNetworkPayloads.MapSnapshotPayload;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MapSnapshotBoundaryTest {
    @Test
    void hidingSyntheticMarkersKeepsRealStructuresAndConnectionLines() {
        var known = new BlockPos(16, 0, 16);
        var endpoint = new BlockPos(48, 0, 32);
        var connection = new StructureConnection(known, endpoint);
        var snapshot = new MapSnapshot(List.of(known, endpoint), List.of(connection),
                List.of(new StructureInfo(known, "minecraft:village")), List.of());
        var filter = new MapFilterState();
        var hidden = filter.apply(snapshot, false);
        assertEquals(List.of(known), hidden.structures());
        assertEquals(List.of(connection), hidden.connections());
        assertEquals(snapshot.structures(), filter.apply(snapshot, true).structures());
        assertEquals(2, snapshot.structuresCount());
    }

    @Test
    void snapshotPayloadRoundTripsWithNoTrailingRetiredBounds() {
        var dimension = ResourceLocation.withDefaultNamespace("overworld");
        var point = new BlockPos(16, 0, 16);
        var snapshot = new MapSnapshot(List.of(point), List.of(),
                List.of(new StructureInfo(point, "minecraft:village")), List.of());
        var payload = new MapSnapshotPayload(7, dimension, MapLoadPhase.STRUCTURES, 2, snapshot);
        var buffer = new FriendlyByteBuf(Unpooled.buffer());
        try {
            MapSnapshotPayload.CODEC.encode(buffer, payload);
            var decoded = MapSnapshotPayload.CODEC.decode(buffer);
            assertEquals(payload.requestSeq(), decoded.requestSeq());
            assertEquals(dimension, decoded.dimension());
            assertEquals(payload.phase(), decoded.phase());
            assertEquals(2, decoded.responseIndex());
            assertEquals(snapshot.structures(), decoded.snapshot().structures());
            assertEquals("minecraft:village", decoded.snapshot().structureName(point));
            assertEquals(0, buffer.readableBytes());
        } finally {
            buffer.release();
        }
    }
}
