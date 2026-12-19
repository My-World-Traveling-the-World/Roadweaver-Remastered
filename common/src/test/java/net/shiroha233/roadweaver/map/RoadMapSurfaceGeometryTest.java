/* 文件职责：用真实施工铺面枚举验证地图的洞内、桥头和保护缺口输出。 */
package net.shiroha233.roadweaver.map;

import java.util.List;
import java.util.stream.IntStream;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.map.snapshot.MapRoadSurface;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RoadMapSurfaceGeometryTest {
    @BeforeAll static void bootstrap() { SharedConstants.tryDetectVersion(); Bootstrap.bootStrap(); }

    @Test void tunnelLowSideIsHalfAHigherPavementInsteadOfTheIntegerProfile() {
        var road = road(SpanType.TUNNEL);
        var line = RoadMapGeometry.visiblePatches(road, 1).getFirst();
        assertEquals(MapRoadSurface.TUNNEL_HALF, line.surface(2));
        assertEquals(64, line.points().get(2).getY());
        assertEquals(MapRoadSurface.TUNNEL, line.surface(3));
        assertEquals(65, line.points().get(3).getY());
        assertEquals(1, line.key());
    }

    @Test void bridgeUsesTheLandingTreadAndCrossingsKeepTheirSpanType() {
        var bridge = RoadMapGeometry.visiblePatches(road(SpanType.BRIDGE), 2).getFirst();
        assertEquals(MapRoadSurface.BRIDGE_HALF, bridge.surface(2));
        assertEquals(64, bridge.points().get(2).getY());
        for (var type : List.of(SpanType.CULVERT, SpanType.ROAD_CROSSING)) {
            var line = RoadMapGeometry.visiblePatches(road(type), 3).getFirst();
            assertTrue(line.surfaces().stream().allMatch(s -> s.kind() == MapRoadSurface.Kind.BRIDGE));
        }
    }

    @Test void fullBlockSlabChoicesKeepTheirFullHeightInsteadOfClaimingAHalfStep() {
        var base = road(SpanType.TUNNEL);
        var full = new RoadData(1, 0, base.materials(), List.of(Blocks.STONE.defaultBlockState()),
                base.roadSegmentList(), base.spans(), base.targetY(), 1, 2);
        var line = RoadMapGeometry.visiblePatches(full, 4).getFirst();
        assertEquals(MapRoadSurface.TUNNEL, line.surface(2));
        assertEquals(65, line.points().get(2).getY());
    }

    @Test void protectedAndReusedStationsStayBrokenAndDifferentOwnerKeysReuseOnlyGeometry() {
        var base = road(SpanType.TUNNEL);
        for (var type : List.of(SpanType.PROTECTED_GAP, SpanType.NETWORK_REUSE)) {
            var road = new RoadData(1, 0, base.materials(), base.slabMaterials(), base.roadSegmentList(),
                    List.of(new RoadSpan(new BlockPos(3, 60, 0), new BlockPos(5, 60, 0), type)), base.targetY(), 1, 2);
            var lines = RoadMapGeometry.visiblePatches(road, 8);
            assertEquals(2, lines.size());
            assertEquals(2, lines.getFirst().points().getLast().getX());
            assertEquals(6, lines.getLast().points().getFirst().getX());
        }
        var a = RoadMapGeometry.visiblePatches(base, 1).getFirst();
        var b = RoadMapGeometry.visiblePatches(base, 2).getFirst();
        assertEquals(a.points(), b.points());
        assertEquals(a.surfaces(), b.surfaces());
        assertNotEquals(a.key(), b.key());
    }

    private static RoadData road(SpanType type) {
        var stations = IntStream.range(0, 12).mapToObj(i -> {
            var point = new BlockPos(i, 60, 0);
            return new RoadSegmentPlacement(point, List.of(point));
        }).toList();
        return new RoadData(1, 0, List.of(Blocks.STONE.defaultBlockState()), List.of(Blocks.STONE_SLAB.defaultBlockState()),
                stations, List.of(new RoadSpan(stations.getFirst().middlePos(), stations.getLast().middlePos(), type)),
                List.of(64, 64, 64, 65, 65, 65, 65, 65, 66, 66, 66, 66), 1, 2);
    }
}
