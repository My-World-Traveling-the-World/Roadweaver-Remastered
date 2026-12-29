/* 文件职责：核对共享快照、地图投影与编辑工具条的点击边界。 */
package net.shiroha233.roadweaver.client.map;

import io.netty.buffer.Unpooled;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.shiroha233.roadweaver.client.map.data.MapFilterState;
import net.shiroha233.roadweaver.client.map.interaction.MapInteraction;
import net.shiroha233.roadweaver.client.map.render.RenderUtils;
import net.shiroha233.roadweaver.client.map.ui.Rect;
import net.shiroha233.roadweaver.client.route.editor.RouteMapRenderer.Tool;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.map.snapshot.MapLoadPhase;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshot;
import net.shiroha233.roadweaver.network.MapNetworkPayloads.MapSnapshotPayload;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MapSnapshotBoundaryTest {
    @Test
    void routeButtonsRespectTheGapAfterBuildAndTheVisibleRightEdge() {
        // 三个类型色块之后是施工按钮，施工与新建之间的可见空隙为 12 像素。
        int[] leftEdges = {170, 246, 314, 382, 450, 518};
        for (Tool tool : Tool.values()) {
            var bounds = tool.bounds(8, 80, 46, 20);
            int left = leftEdges[tool.ordinal()];
            assertFalse(bounds.contains(left - 1, 90));
            assertTrue(bounds.contains(left, 80));
            assertTrue(bounds.contains(left + 64, 100));
            assertFalse(bounds.contains(left + 65, 90));
        }
    }

    @Test
    void hoverUsesDrawnPixelsAndSnapshotOrderInsidePaddedMap() {
        var first = new BlockPos(40, 0, 60);
        var second = new BlockPos(56, 0, 60);
        var visible = new MapSnapshot(List.of(first, second, BlockPos.ZERO, new BlockPos(100, 0, 100)),
                List.of(), List.of(), List.of());
        var view = new MapView();
        view.resetFromSnapshot(visible);
        var input = new MapInputHandler(new MapState(), view, null);
        input.updateLayout(10, 20, 108, 108, 4);
        var canvas = new RenderUtils(null, new Rect(14, 24, 100, 100));
        assertEquals(54, canvas.screenX(view, first.getX()));
        assertEquals(84, canvas.screenY(view, first.getZ()));

        // 两个中心相距 16 像素，中点恰好落在两个命中圆上，优先快照中靠前的结构。
        assertEquals(first, MapInteraction.hoveredStructure(input, visible, 62, 84));
        assertEquals(second, MapInteraction.hoveredStructure(input, visible, 63, 84));
        // 左边缘距离中心恰好 8 像素，额外半个像素已经在命中圆外。
        assertEquals(first, MapInteraction.hoveredStructure(input, visible, 46, 84));
        assertNull(MapInteraction.hoveredStructure(input, visible, 45.5, 84));
        assertNull(MapInteraction.hoveredStructure(input, visible, 45, 84));
        assertEquals(BlockPos.ZERO, MapInteraction.hoveredStructure(input, visible, 14, 24));
        assertNull(MapInteraction.hoveredStructure(input, visible, 13.5, 24));
    }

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

    @Test void snapshotPreservesExtendedWorldHeightsAndStackedRoads() {
        for (int height : new int[]{-64, 0, 2047, 2048, 3200, 5999}) {
            var point = new BlockPos(-30_000_000, height, 30_000_000);
            var ground = List.of(point, point.east());
            var upper = List.of(point.above(20), point.above(20).east());
            var snapshot = new MapSnapshot(List.of(point), List.of(new StructureConnection(point, point.east())),
                    List.of(new StructureInfo(point, "minecraft:village")), List.of(ground, upper));
            var payload = new MapSnapshotPayload(7, ResourceLocation.withDefaultNamespace("overworld"),
                    MapLoadPhase.ROADS, 0, snapshot);
            var buffer = new FriendlyByteBuf(Unpooled.buffer());
            try {
                MapSnapshotPayload.CODEC.encode(buffer, payload);
                var decoded = MapSnapshotPayload.CODEC.decode(buffer).snapshot();
                assertEquals(snapshot.structures(), decoded.structures());
                assertEquals(snapshot.connections(), decoded.connections());
                assertEquals(snapshot.roadPolylines(), decoded.roadPolylines());
                assertEquals(0, buffer.readableBytes());
            } finally {
                buffer.release();
            }
        }
    }
}
