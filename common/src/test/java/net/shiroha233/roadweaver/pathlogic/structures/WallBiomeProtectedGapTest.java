/* 文件职责：验证长城群系整幅停铺、边界保留与缺口持久化。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class WallBiomeProtectedGapTest {
    @Test
    void automaticRoadsLeaveBuildingsVisibleToFinalVolumeChecksButStillStopAtWallBiomes() {
        var segments = stations(0, 16, 64);
        var building = FootprintStructureFixture.snapshot(segments.get(6).middlePos());
        var gaps = ProtectedGapEvaluator.protectedGapSpans(segments, building, true, (x, z) -> x == 9, true);
        assertEquals(List.of("wall-biome"), gaps.stream().map(RoadSpan::reason).toList());
        var masks = ConstructionSpanMasks.of(road(segments, gaps), 0);
        assertTrue(masks.protectedGapAt(9));
        assertFalse(masks.protectedGapAt(6));
    }

    @Test
    void legacySpanWithoutReasonStillLoads() {
        var legacy = new CompoundTag();
        legacy.put("start", BlockPos.CODEC.encodeStart(NbtOps.INSTANCE, new BlockPos(1, 64, 2)).getOrThrow());
        legacy.put("end", BlockPos.CODEC.encodeStart(NbtOps.INSTANCE, new BlockPos(3, 64, 2)).getOrThrow());
        legacy.putString("type", SpanType.PROTECTED_GAP.name());
        assertEquals("", RoadSpan.CODEC.parse(NbtOps.INSTANCE, legacy).getOrThrow().reason());
    }

    @Test
    void savedWallStopRemainsIntentionalWhenTheLiveWallIndexIsUnavailable() {
        var segments = stations(0, 160, 64);
        var gaps = ProtectedGapEvaluator.protectedGapSpans(segments, null, false, (x, z) -> x >= 60 && x <= 70);
        var encoded = RoadData.CODEC.encodeStart(NbtOps.INSTANCE, road(segments, gaps)).getOrThrow();
        var reopened = RoadData.CODEC.parse(NbtOps.INSTANCE, encoded).getOrThrow();
        assertEquals(1, ProtectedGapMetrics.of(reopened).internalRuns());
        assertEquals("wall-biome", reopened.spans().getFirst().reason());
        assertTrue(ProtectedGapEvaluator.repairableGapMetrics(reopened, (x, z) -> false).ranges().isEmpty());
    }

    @Test
    void rebuiltShouldersReplaceOnlyTheOldWallStopsAndKeepOtherProtection() {
        var segments = stations(0, 16, 64);
        var building = FootprintStructureFixture.snapshot(segments.get(6).middlePos());
        java.util.function.BiPredicate<Integer, Integer> wall = (x, z) -> x >= 4 && x <= 9 && z == 2;
        var gaps = ProtectedGapEvaluator.protectedGapSpans(segments, building, true, wall);
        var spans = new ArrayList<>(gaps);
        var anonymous = new RoadSpan(segments.get(7).middlePos(), segments.get(7).middlePos(), SpanType.PROTECTED_GAP);
        var crossing = new RoadSpan(segments.get(5).middlePos(), segments.get(8).middlePos(), SpanType.BRIDGE);
        spans.add(anonymous);
        spans.add(crossing);
        var original = road(segments, spans);
        var changed = new ArrayList<>(segments);
        // 合路后中心站保留，只有中段外肩向内退了一列。旧跨度仍可被原站序命中。
        for (int i = 5; i <= 8; i++) {
            var center = segments.get(i).middlePos();
            changed.set(i, new RoadSegmentPlacement(center, List.of(center.north(2), center, center.south())));
        }
        var rebuilt = original.withRebuiltProfile(changed, original.targetY());
        assertEquals(6, ConstructionSpanMasks.of(rebuilt, 0).protectedGapCount());
        var refreshed = ProtectedGapEvaluator.retainWallBiomeGaps(rebuilt, wall, () -> true);
        var masks = ConstructionSpanMasks.of(refreshed, 0);
        assertEquals(4, masks.protectedGapCount());
        for (int i = 0; i < segments.size(); i++) {
            assertEquals(i == 4 || i == 6 || i == 7 || i == 9, masks.protectedGapAt(i));
        }
        assertTrue(refreshed.spans().contains(crossing));
        assertTrue(refreshed.spans().contains(anonymous));
        assertTrue(refreshed.spans().stream().anyMatch(span -> span.reason().equals("building-protection")));
        assertTrue(RoadDataValidator.validateForPublication(refreshed).valid());
        assertSame(refreshed, ProtectedGapEvaluator.retainWallBiomeGaps(refreshed, wall, () -> true));
    }

    @Test
    void unavailableOrWithdrawnIndexNeverErasesOldWallStops() {
        var segments = stations(0, 12, 64);
        var saved = road(segments, ProtectedGapEvaluator.protectedGapSpans(segments, null, false, (x, z) -> x == 3));
        assertSame(saved, ProtectedGapEvaluator.retainWallBiomeGaps(saved, (x, z) -> false, () -> false));
        var published = new java.util.concurrent.atomic.AtomicBoolean(true);
        var mixed = ProtectedGapEvaluator.retainWallBiomeGaps(saved, (x, z) -> {
            published.set(false);
            return x == 7;
        }, published::get);
        var masks = ConstructionSpanMasks.of(mixed, 0);
        assertTrue(masks.protectedGapAt(3));
        assertTrue(masks.protectedGapAt(7));
        assertEquals(2, masks.protectedGapCount());
        var clear = ProtectedGapEvaluator.retainWallBiomeGaps(mixed, (x, z) -> false, () -> true);
        assertFalse(clear.hasProtectedGap());
    }

    @Test
    void shoulderContactStopsTheWholeStationAndKeepsBothOutsideApproaches() {
        var segments = stations(-4, 12, 64);
        var gaps = ProtectedGapEvaluator.protectedGapSpans(segments, null, false,
                (x, z) -> x >= 0 && x < 4 && z == 2);
        var road = road(segments, gaps);
        var masks = ConstructionSpanMasks.of(road, 0);
        assertEquals(1, gaps.size());
        for (int i = 0; i < segments.size(); i++) {
            int x = segments.get(i).middlePos().getX();
            assertEquals(x >= 0 && x < 4, masks.protectedGapAt(i), "应按整站路幅裁出精确边界");
        }
        assertFalse(masks.protectedGapAt(0));
        assertFalse(masks.protectedGapAt(segments.size() - 1));
    }

    @Test
    void buildingSwitchDoesNotDisableWallProtection() {
        var segments = stations(-4, 12, 64);
        var disabled = ProtectedGapEvaluator.protectedGapSpans(segments, null, false, (x, z) -> x == 2);
        var enabled = ProtectedGapEvaluator.protectedGapSpans(segments, PlanningSnapshot.EMPTY, true,
                (x, z) -> x == 2);
        assertEquals(enabled, disabled);
        assertEquals(List.of(new RoadSpan(new BlockPos(2, 64, 0), new BlockPos(2, 64, 0),
                SpanType.PROTECTED_GAP, "wall-biome")), disabled);
    }

    @Test
    void footprintQueryAddsNoExtraRadiusToThePublishedBiomeBoundary() {
        var segments = stations(-4, 12, 64);
        assertTrue(ProtectedGapEvaluator.protectedGapSpans(segments, null, false,
                (x, z) -> z == 3).isEmpty(), "实际路幅之外一列的群系不应额外吞掉道路");
        var negativeQuart = ProtectedGapEvaluator.protectedGapSpans(segments, null, false,
                (x, z) -> Math.floorDiv(x, 4) == -1);
        assertEquals(new BlockPos(-4, 64, 0), negativeQuart.getFirst().start());
        assertEquals(new BlockPos(-1, 64, 0), negativeQuart.getFirst().end());
    }

    @Test
    void wallBiomeExcludesTheSameStationsAtEveryElevation() {
        for (int y : List.of(-32, 64, 200)) {
            var segments = stations(-4, 12, y);
            var gaps = ProtectedGapEvaluator.protectedGapSpans(segments, null, false,
                    (x, z) -> x >= 0 && x <= 3);
            var masks = ConstructionSpanMasks.of(road(segments, gaps), 0);
            assertEquals(4, masks.protectedGapCount());
        }
    }

    @Test
    void aFullyProtectedRouteKeepsItsCompleteGapInsteadOfPublishingAnUnprotectedDraft() {
        var segments = stations(0, 12, 64);
        var gaps = ProtectedGapEvaluator.protectedGapSpans(segments, null, false, (x, z) -> true);
        assertEquals(List.of(new RoadSpan(segments.getFirst().middlePos(), segments.getLast().middlePos(),
                SpanType.PROTECTED_GAP, "wall-biome")), gaps);
        var road = road(segments, gaps);
        assertEquals(segments.size(), ConstructionSpanMasks.of(road, 0).protectedGapCount());
        assertTrue(RoadDataValidator.validateFinalRoad(road).valid());
    }

    @Test
    void twoStationAndEmptyFootprintProductsStillReceiveWallGaps() {
        var first = new BlockPos(0, 64, 0);
        var second = first.east();
        var segments = List.of(new RoadSegmentPlacement(first, List.of()),
                new RoadSegmentPlacement(second, List.of()));
        assertEquals(List.of(new RoadSpan(first, second, SpanType.PROTECTED_GAP, "wall-biome")),
                ProtectedGapEvaluator.protectedGapSpans(segments, null, false, (x, z) -> true));
    }

    @Test
    void savedAndReopenedGapStillControlsTheExistingConstructionMask() {
        var segments = stations(-4, 12, 64);
        var gaps = ProtectedGapEvaluator.protectedGapSpans(segments, null, false,
                (x, z) -> x >= 0 && x < 4);
        var input = road(segments, gaps);
        var encoded = RoadData.CODEC.encodeStart(NbtOps.INSTANCE, input).getOrThrow();
        var reopened = RoadData.CODEC.parse(NbtOps.INSTANCE, encoded).getOrThrow();
        assertEquals(input, reopened);
        assertEquals(4, ConstructionSpanMasks.of(reopened, 0).protectedGapCount());
        assertFalse(ConstructionSpanMasks.of(reopened, 0).protectedGapAt(0));
        assertFalse(ConstructionSpanMasks.of(reopened, 0).protectedGapAt(15));
    }

    @Test
    void intentionalWallGapsDoNotTriggerBuildingRepairButOtherInternalGapsStillDo() {
        var segments = stations(0, 200, 64);
        var wall = new RoadSpan(segments.get(40).middlePos(), segments.get(44).middlePos(), SpanType.PROTECTED_GAP);
        var building = new RoadSpan(segments.get(70).middlePos(), segments.get(72).middlePos(), SpanType.PROTECTED_GAP);
        var wallOnly = road(segments, List.of(wall));
        assertEquals(1, ProtectedGapMetrics.of(wallOnly).internalRuns(), "连通性统计仍须保留真实断口");
        assertEquals(0, ProtectedGapEvaluator.repairableGapMetrics(wallOnly,
                (x, z) -> x >= 40 && x <= 44).internalRuns());
        var mixed = ProtectedGapEvaluator.repairableGapMetrics(road(segments, List.of(wall, building)),
                (x, z) -> x >= 40 && x <= 44);
        assertEquals(1, mixed.internalRuns());
        assertEquals(70, mixed.ranges().getFirst().from());
        assertEquals(72, mixed.ranges().getFirst().to());
    }

    @Test
    void rebuiltGeometryGetsItsNewWallGapAndRepeatedFinalizationKeepsTheSameProduct() {
        var original = road(stations(0, 12, 64), List.of());
        var changed = new ArrayList<>(original.roadSegmentList());
        var moved = changed.get(6).middlePos().south();
        changed.set(6, new RoadSegmentPlacement(moved, List.of(moved.north(2), moved, moved.south(2))));
        var rebuilt = original.withRebuiltProfile(changed, original.targetY());
        assertTrue(rebuilt.spans().isEmpty());
        var gapped = ProtectedGapEvaluator.retainWallBiomeGaps(rebuilt, (x, z) -> x == 6 && z == 3, () -> true);
        assertTrue(ConstructionSpanMasks.of(gapped, 0).protectedGapAt(6));
        assertFalse(ConstructionSpanMasks.of(gapped, 0).protectedGapAt(5));
        assertFalse(ConstructionSpanMasks.of(gapped, 0).protectedGapAt(7));
        assertSame(gapped, ProtectedGapEvaluator.retainWallBiomeGaps(gapped, (x, z) -> x == 6 && z == 3, () -> true));
        var encoded = RoadData.CODEC.encodeStart(NbtOps.INSTANCE, gapped).getOrThrow();
        var reopened = RoadData.CODEC.parse(NbtOps.INSTANCE, encoded).getOrThrow();
        assertEquals(gapped.spans(), reopened.spans());
        assertTrue(ConstructionSpanMasks.of(reopened, 0).protectedGapAt(6));
    }

    @Test
    void existingChunkCompilerOmitsTerrainAndOccupancyForFullyProtectedBridgeAndTunnelProducts() {
        var segments = stations(0, 12, 64);
        var gap = new RoadSpan(segments.getFirst().middlePos(), segments.getLast().middlePos(), SpanType.PROTECTED_GAP);
        for (SpanType type : List.of(SpanType.BRIDGE, SpanType.CULVERT, SpanType.TUNNEL)) {
            var physical = new RoadSpan(gap.start(), gap.end(), type);
            var product = road(segments, List.of(physical, gap));
            var plan = net.shiroha233.roadweaver.worldgen.road.RoadChunkPlanCompiler.compile(
                    new net.minecraft.world.level.ChunkPos(0, 0), List.of(product), true, 4, 1L);
            assertTrue(plan.densityStamp().isEmpty(), "保护缺口不能因物理跨度叠加恢复土方压印");
            for (int x = 0; x < 12; x++) assertFalse(plan.densityStamp().isOccupied(x, 0));
        }
    }

    @Test
    void longerIntentionalWallStopCannotOutweighAFixedBuildingGap() {
        var segments = stations(0, 200, 64);
        var original = road(segments, List.of(
                new RoadSpan(segments.get(40).middlePos(), segments.get(100).middlePos(), SpanType.PROTECTED_GAP),
                new RoadSpan(segments.get(120).middlePos(), segments.get(124).middlePos(), SpanType.PROTECTED_GAP)));
        var repaired = road(segments, List.of(
                new RoadSpan(segments.get(30).middlePos(), segments.get(110).middlePos(), SpanType.PROTECTED_GAP)));
        assertTrue(ProtectedGapMetrics.of(original).leavesFewerGapsThan(ProtectedGapMetrics.of(repaired)),
                "按全部缺口比较会错误恢复仍穿建筑的原稿");
        var first = ProtectedGapEvaluator.repairableGapMetrics(original, (x, z) -> x >= 30 && x <= 110);
        var second = ProtectedGapEvaluator.repairableGapMetrics(repaired, (x, z) -> x >= 30 && x <= 110);
        assertTrue(second.leavesFewerGapsThan(first));
        assertFalse(first.leavesFewerGapsThan(second));
        assertEquals(4, first.totalBlocks());
        assertEquals(0, second.totalBlocks());
        assertTrue(repaired.hasProtectedGap(), "候选变好不会把真实长城断口改成连通证据");
    }

    @Test
    void mergedWallAndBuildingGapKeepsEveryBuildingStationOutsideTheWall() {
        var segments = stations(0, 200, 64);
        var product = road(segments, List.of(new RoadSpan(segments.get(40).middlePos(),
                segments.get(75).middlePos(), SpanType.PROTECTED_GAP)));
        var remaining = ProtectedGapEvaluator.repairableGapMetrics(product, (x, z) -> x >= 40 && x <= 60);
        assertEquals(1, remaining.internalRuns());
        assertEquals(61, remaining.ranges().getFirst().from());
        assertEquals(75, remaining.ranges().getFirst().to());
        assertEquals(14, remaining.totalBlocks());
        assertEquals(35, ProtectedGapEvaluator.repairableGapMetrics(product, (x, z) -> false).totalBlocks());
    }

    private static List<RoadSegmentPlacement> stations(int start, int end, int y) {
        var result = new ArrayList<RoadSegmentPlacement>();
        for (int x = start; x < end; x++) {
            var center = new BlockPos(x, y, 0);
            result.add(new RoadSegmentPlacement(center,
                    List.of(center.offset(0, 0, -2), center, center.offset(0, 0, 2))));
        }
        return result;
    }

    private static RoadData road(List<RoadSegmentPlacement> segments, List<RoadSpan> spans) {
        return new RoadData(5, 0, List.of(), List.of(), segments, spans,
                segments.stream().map(s -> s.middlePos().getY()).toList(), 1, 2);
    }
}
