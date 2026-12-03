/* 验证短跨必须真的留出通水净空，不允许只凭跨度标签放行。 */
package net.shiroha233.roadweaver.pathlogic.validation;

import java.util.List;
import java.util.Collections;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathfinding.SpanConflictResolver;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ShortCrossingWaterValidationTest {
    @Test void tunnelTrimmingKeepsASingleStationDirectCrossing() {
        var centers = IntStream.range(0, 12).mapToObj(i -> new BlockPos(i, 70, 0)).toList();
        var placements = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
        var remaining = centers.get(9);
        var tunnel = new RoadSpan(centers.get(5), centers.get(8), SpanType.TUNNEL);
        var before = new RoadSpan(centers.get(1), remaining, SpanType.ROAD_CROSSING);
        var spans = SpanConflictResolver.resolvePhysicalSpanOverlaps(List.of(before, tunnel), centers);
        var pointCrossing = new RoadSpan(remaining, remaining, SpanType.ROAD_CROSSING);
        // 实机 318..326 的干谷短跨让出隧道后，末尾 326 仍须按短跨铺设。
        assertEquals(List.of(new RoadSpan(centers.get(1), centers.get(4), SpanType.ROAD_CROSSING),
                pointCrossing, tunnel), spans);
        var road = new RoadData(3, 0, List.of(), List.of(), placements, spans,
                Collections.nCopies(centers.size(), 72), 1, 2);
        assertTrue(RoadDataValidator.validateFinalRoad(road).valid());
        var masks = ConstructionSpanMasks.build(centers, road, 0);
        assertTrue(masks.directCrossingAt(9));
        assertTrue(masks.preserveGradeAt(9));
        assertTrue(masks.tunnelAt(8));
        assertFalse(masks.directCrossingAt(8));
        assertFalse(masks.directCrossingAt(10));
        var restored = RoadDataValidator.normalizeLegacyRoad(road);
        assertNotNull(restored);
        assertEquals(spans, restored.spans(), "读取时仍须保留单站的施工语义");

        // 单站短跨也必须满足水面净空。只让残段的目标高度从 72 降为 71。
        var low = new java.util.ArrayList<>(road.targetY());
        low.set(9, 71);
        var unsafe = new RoadData(3, 0, List.of(), List.of(), placements, spans, low, 1, 2);
        FinalRoadWaterValidator.ColumnSource probe = (x, z) -> x == 9
                ? FinalRoadWaterValidator.WaterColumn.wet(70, 20, "test") : FinalRoadWaterValidator.WaterColumn.dry();
        var failure = FinalRoadWaterValidator.validate(unsafe, 3, probe);
        assertFalse(failure.safe());
        assertEquals(SpanType.ROAD_CROSSING, failure.collision().activeSpan());
        assertTrue(FinalRoadWaterValidator.validate(road, 3, probe).safe());
    }

    @Test void sameColumnFallbackDoesNotTurnMalformedEndpointsIntoASingleCrossing() {
        var centers = IntStream.range(0, 7).mapToObj(i -> new BlockPos(i, 70, 0)).toList();
        var placements = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
        var center = centers.get(3);
        // 两端是不同三维坐标。仅靠回查 XZ 映射到同站时，仍是无效的跨越。
        var bad = new RoadSpan(center, center.above(), SpanType.ROAD_CROSSING);
        var bridge = new RoadSpan(center, center, SpanType.BRIDGE);
        for (var invalid : List.of(bad, bridge)) {
            var road = new RoadData(3, 0, List.of(), List.of(), placements, List.of(invalid),
                    Collections.nCopies(centers.size(), 70), 1, 2);
            assertEquals("invalid-span-endpoint", RoadDataValidator.validateFinalRoad(road).reason());
        }
    }

    @Test void finalWaterCheckNeedsADryDeckNotJustASpanLabel() {
        var centers = IntStream.range(0, 7).mapToObj(i -> new BlockPos(i, 70, 0)).toList();
        var placements = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
        for (var type : List.of(SpanType.CULVERT, SpanType.ROAD_CROSSING)) {
            var spans = List.of(new RoadSpan(centers.get(2), centers.get(4), type));
            var unsafe = new RoadData(3, 0, List.of(), List.of(), placements, spans,
                    List.of(70, 70, 70, 70, 70, 70, 70), 1, 2);
            var raised = new RoadData(3, 0, List.of(), List.of(), placements, spans,
                    List.of(70, 70, 71, 72, 72, 71, 71), 1, 2);
            FinalRoadWaterValidator.ColumnSource probe = (x, z) -> x == 3
                    ? FinalRoadWaterValidator.WaterColumn.wet(70, 20, "test") : FinalRoadWaterValidator.WaterColumn.dry();
            var failed = FinalRoadWaterValidator.validate(unsafe, 3, probe);
            assertFalse(failed.safe());
            assertEquals(type, failed.collision().activeSpan());
            assertTrue(FinalRoadWaterValidator.validate(raised, 3, probe).safe());
        }
    }

}
