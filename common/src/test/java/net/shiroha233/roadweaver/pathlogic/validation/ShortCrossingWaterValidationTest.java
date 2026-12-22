/* 验证短跨必须真的留出通水净空，不允许只凭跨度标签放行。 */
package net.shiroha233.roadweaver.pathlogic.validation;

import java.util.List;
import java.util.Collections;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathfinding.SpanConflictResolver;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ShortCrossingWaterValidationTest {
    @Test void safeWaterRecoveryIsIdempotentAndDoesNotGrowExistingGaps() {
        var road = recoveryRoad();
        assertSame(road, FinalRoadWaterValidator.retainProtectedGaps(road,
                candidate -> FinalRoadWaterValidator.ValidationResult.success()));
        var gapped = FinalRoadWaterValidator.retainProtectedGapAt(road, 2);
        assertSame(gapped, FinalRoadWaterValidator.retainProtectedGapAt(gapped, 2));
        assertSame(gapped, FinalRoadWaterValidator.retainProtectedGaps(gapped,
                candidate -> FinalRoadWaterValidator.ValidationResult.success()));
    }

    @Test void repeatedCollisionStopsWithoutRetryingAnAlreadyGappedStation() {
        var count = new java.util.concurrent.atomic.AtomicInteger();
        var result = FinalRoadWaterValidator.retainProtectedGaps(recoveryRoad(), candidate -> {
            count.incrementAndGet();
            return wetFailure(2);
        });
        assertNull(result);
        assertEquals(3, count.get());
    }

    @Test void explicitlyBoundedRecoveryAndAllWetRoadNeverPublishPartialSuccess() {
        var road = recoveryRoad();
        assertNull(FinalRoadWaterValidator.retainProtectedGaps(road, 1, candidate -> {
            var masks = ConstructionSpanMasks.of(candidate, 0);
            return wetFailure(masks.protectedGapAt(1) ? 3 : 1);
        }));
        assertNull(FinalRoadWaterValidator.retainProtectedGaps(road, candidate -> {
            var masks = ConstructionSpanMasks.of(candidate, 0);
            for (int i = 0; i < 7; i++) if (!masks.protectedGapAt(i)) return wetFailure(i);
            return FinalRoadWaterValidator.ValidationResult.success();
        }));
    }

    private static RoadData recoveryRoad() {
        var stations = IntStream.range(0, 7).mapToObj(i -> new BlockPos(i, 64, 0))
                .map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
        return new RoadData(3, 0, List.of(), List.of(), stations, List.of(),
                Collections.nCopies(7, 64), 1, 2);
    }

    private static FinalRoadWaterValidator.ValidationResult wetFailure(int index) {
        return new FinalRoadWaterValidator.ValidationResult(false, "ordinary_construction_in_water",
                new FinalRoadWaterValidator.Collision(index, new BlockPos(index, 64, 0),
                        64, 66, 60, null, "test"));
    }

    @Test void changingDeckClearanceOnlyAffectsTheNextRoad() {
        var centers = IntStream.range(0, 7).mapToObj(i -> new BlockPos(i, 66, 0)).toList();
        var stations = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
        var bridge = new RoadSpan(centers.get(1), centers.get(5), SpanType.BRIDGE);
        var road = new RoadData(3, 0, List.of(), List.of(), stations, List.of(bridge),
                Collections.nCopies(7, 66), 1, 2);
        FinalRoadWaterValidator.ColumnSource columns = (x, z) -> x == 3
                ? FinalRoadWaterValidator.WaterColumn.wet(64, 63, FinalRoadWaterValidator.LOADED_SURFACE_WATER)
                : FinalRoadWaterValidator.WaterColumn.dry();
        var live = ConfigService.get().bridge();
        int original = live.deckClearance();
        try {
            live.setDeckClearance(2);
            try (var scope = ConfigService.useRouteSettings(ConfigService.captureRouteSettings())) {
                live.setDeckClearance(4);
                assertTrue(FinalRoadWaterValidator.validate(road, 3, columns).safe());
            }
            assertFalse(FinalRoadWaterValidator.validate(road, 3, columns).safe());
        } finally {
            live.setDeckClearance(original);
        }
    }

    @Test
    void recomputedPhysicalSpansPreserveTheRepairedConstructionHeights() {
        var stations = IntStream.range(0, 12).mapToObj(x -> {
            var center = new BlockPos(x, 80, 0);
            return new RoadSegmentPlacement(center, List.of(center));
        }).toList();
        var repaired = new RoadData(3, 0, List.of(), List.of(), stations, List.of(),
                Collections.nCopies(12, 70), 31, 32);
        var result = RoadPlanConsistencyService.mergeRecomputedSpans(repaired, List.of());
        assertEquals(repaired.targetY(), result.targetY());
        assertEquals(repaired.roadSegmentList(), result.roadSegmentList());
    }
    @Test void recomputingTerrainSpansKeepsThePublishedOpenGallery() {
        var centers = IntStream.range(0, 12).mapToObj(x -> new BlockPos(x, 70, 0)).toList();
        var placements = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p), false,
                p.getX() >= 3 && p.getX() <= 8 ? 1 : 0)).toList();
        var gallery = new RoadSpan(centers.get(2), centers.get(9), SpanType.TUNNEL);
        var road = new RoadData(3, 0, List.of(), List.of(), placements, List.of(gallery),
                Collections.nCopies(12, 70), 31, 32);
        var result = RoadPlanConsistencyService.mergeRecomputedSpans(road, List.of());
        assertEquals(List.of(gallery), result.spans());
        assertEquals(1, result.roadSegmentList().get(5).openTunnelSide());
    }

    @Test void mergingRecomputedSpansKeepsBothBridgeLayersAcrossAJunctionRewrite() {
        var low = new BlockPos(0, 50, 0);
        var high = low.above(12);
        var centers = new java.util.ArrayList<BlockPos>();
        for (int i = 0; i <= 24; i++) centers.add(low.east(i).above(i / 2));
        for (int i = 23; i >= 2; i--) centers.add(high.east(i).north());
        centers.add(high.east(2));
        centers.add(high.east());
        centers.add(high);
        var placements = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
        var lower = new RoadSpan(low, centers.get(2), SpanType.BRIDGE);
        var upper = new RoadSpan(high.east(2), high, SpanType.BRIDGE);
        var stale = new RoadSpan(high.west(30), high, SpanType.BRIDGE);
        var road = new RoadData(3, 0, List.of(), List.of(), placements, List.of(upper, stale),
                centers.stream().map(BlockPos::getY).toList(), 31, 32);
        // 地形重算只得到下层桥。既有上层桥仍有真实端点，陈旧的桥起点没有，二者不能一起吞掉。
        var result = RoadPlanConsistencyService.mergeRecomputedSpans(road, List.of(lower));
        assertEquals(List.of(lower, upper), result.spans().stream().filter(s -> s.type() == SpanType.BRIDGE).toList());
        assertTrue(RoadDataValidator.validateFinalRoad(result).valid());
    }

    @Test void finalSpanResolutionKeepsAHighBridgeAboveALowerTunnel() {
        var low = new BlockPos(0, 42, 0);
        var high = low.above(12);
        var centers = new java.util.ArrayList<BlockPos>();
        for (int i = 0; i <= 24; i++) centers.add(low.east(i).above(i / 2));
        for (int i = 23; i >= 2; i--) centers.add(high.east(i).north());
        centers.add(high.east(2));
        centers.add(high.east());
        centers.add(high);
        var tunnel = new RoadSpan(low, centers.get(2), SpanType.TUNNEL);
        var bridge = new RoadSpan(high.east(2), high, SpanType.BRIDGE);
        var spans = List.of(tunnel, bridge);
        // 重叠的是投影，两个工段的站序和高程不同，定稿不能把桥当成洞身删掉。
        assertEquals(spans, SpanConflictResolver.resolvePhysicalSpanOverlaps(spans, centers));
        assertEquals(spans, SpanConflictResolver.resolveOverlappingWaterSpans(spans, centers));
    }

    @Test void submergedLowerTunnelDoesNotGiveItsSpanToTheUpperRoad() {
        var low = new BlockPos(0, 40, 0);
        var high = low.above(10);
        // 用隧道从水底经过，两岸各走一段陆路爬坡，最后从上层原列经过。
        var centers = new java.util.ArrayList<BlockPos>();
        centers.add(low.west());
        centers.add(low);
        for (int i = 1; i <= 20; i++) centers.add(low.east(i).above(i / 2));
        centers.add(high.east(20).north());
        for (int i = 19; i >= 0; i--) centers.add(high.east(i).north());
        centers.add(high);
        var placements = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
        var tunnel = new RoadSpan(centers.getFirst(), low, SpanType.TUNNEL);
        var road = new RoadData(3, 0, List.of(), List.of(), placements, List.of(tunnel),
                centers.stream().map(BlockPos::getY).toList(), 1, 2);
        FinalRoadWaterValidator.ColumnSource probe = (x, z) -> x == 0 && z == 0
                ? FinalRoadWaterValidator.WaterColumn.wet(48, 47, "test") : FinalRoadWaterValidator.WaterColumn.dry();
        assertTrue(FinalRoadWaterValidator.validate(road, 3, probe).safe(),
                "下层洞身在河床以下，上层路面本身高于水面");
        // 抬高水面后，只有上层路应拒绝，不能借到下层隧道的保护标签。
        var flooded = FinalRoadWaterValidator.validate(road, 3, (x, z) -> x == 0 && z == 0
                ? FinalRoadWaterValidator.WaterColumn.wet(51, 47, "test") : FinalRoadWaterValidator.WaterColumn.dry());
        assertFalse(flooded.safe());
        assertEquals(centers.size() - 1, flooded.collision().segmentIndex());
        assertNull(flooded.collision().activeSpan());
    }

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

    @Test void bridgeBelowRiverBedRequiresATunnelEvenBeforeChunksAreLoaded() {
        var centers = IntStream.range(0, 7).mapToObj(i -> new BlockPos(i, 30, 0)).toList();
        var stations = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
        var bridge = new RoadSpan(centers.get(1), centers.get(5), SpanType.BRIDGE);
        var road = new RoadData(3, 0, List.of(), List.of(), stations, List.of(bridge),
                java.util.Collections.nCopies(7, 30), 1, 2);
        assertFalse(FinalRoadWaterValidator.validate(road, 3, (x, z) ->
                FinalRoadWaterValidator.WaterColumn.wet(63, 50, "terrain_heightmap")).safe());
    }

    @Test void generatedWaterDecksAndFinalValidationUseTheSameClearance() {
        for (var type : List.of(SpanType.BRIDGE, SpanType.ROAD_CROSSING, SpanType.CULVERT)) {
            for (int clearance : new int[]{1, 4}) {
                int required = 64 + (type == SpanType.BRIDGE ? clearance : 2);
                var centers = IntStream.range(0, 80).mapToObj(i -> new BlockPos(i, 64, 0)).toList();
                var segments = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
                var base = new RoadData(3, 0, List.of(), List.of(), segments, List.of(),
                        Collections.nCopies(80, 64), 1, 2);
                var probe = (net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner.Probe) (x, z) -> x >= 30 && x <= 48
                        ? net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner.Water.wet(64, 63)
                        : net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner.Water.dry();
                var generated = type == SpanType.CULVERT
                        ? net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner.cross(base, 20, 2, 1, 30, probe).road()
                        : net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner.crossObserved(base,
                                type == SpanType.BRIDGE ? 12 : 30, 1, 8, clearance, probe).road();
                assertEquals(required, generated.targetY().get(39));
                var columns = (FinalRoadWaterValidator.ColumnSource) (x, z) -> x >= 30 && x <= 48
                        ? FinalRoadWaterValidator.WaterColumn.wet(64, 63, FinalRoadWaterValidator.LOADED_SURFACE_WATER)
                        : FinalRoadWaterValidator.WaterColumn.dry();
                assertTrue(FinalRoadWaterValidator.validate(generated, 3, clearance, columns).safe());
                var low = new java.util.ArrayList<>(generated.targetY());
                low.set(39, required - 1);
                var unsafe = new RoadData(3, 0, List.of(), List.of(), segments, generated.spans(), low, 1, 2);
                assertFalse(FinalRoadWaterValidator.validate(unsafe, 3, clearance, columns).safe());
            }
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
