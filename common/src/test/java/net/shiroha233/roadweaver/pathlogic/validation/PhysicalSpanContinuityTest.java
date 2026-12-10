/* 文件职责：验证跨度协调保留定稿水工结构，隧道裁切后仍输出可验收的跨水余段。 */
package net.shiroha233.roadweaver.pathlogic.validation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathfinding.SpanConflictResolver;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.route.PlayerRoute;
import net.shiroha233.roadweaver.route.RouteKind;
import net.shiroha233.roadweaver.route.RouteRoadDataPatcher;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PhysicalSpanContinuityTest {
    private final List<BlockPos> centers = java.util.stream.IntStream.range(0, 10)
            .mapToObj(i -> new BlockPos(i, 64, 0)).toList();

    @Test
    void clippedCulvertRemainderKeepsAValidWaterCrossingStation() {
        var resolved = SpanConflictResolver.resolvePhysicalSpanOverlaps(List.of(
                span(2, 5, SpanType.TUNNEL), span(5, 6, SpanType.CULVERT)), centers);
        assertTrue(RoadDataValidator.validateFinalRoad(road(resolved)).valid());
        assertTrue(resolved.stream().anyMatch(s -> s.type() == SpanType.ROAD_CROSSING
                && s.start().equals(centers.get(6)) && s.end().equals(centers.get(6))));
    }

    @Test
    void resamplingKeepsExplicitCulvertAndSubmergedTunnel() {
        var culvert = span(1, 2, SpanType.CULVERT);
        var tunnel = span(4, 8, SpanType.TUNNEL);
        var result = RoadPlanConsistencyService.mergeRecomputedSpans(road(List.of(culvert, tunnel)),
                List.of(span(4, 8, SpanType.BRIDGE)));
        assertTrue(result.spans().contains(culvert));
        assertTrue(result.spans().contains(tunnel));
        assertFalse(result.spans().stream().anyMatch(s -> s.type() == SpanType.BRIDGE));
    }

    @Test
    void resamplingDoesNotBuildABridgeOverAnExplicitCulvert() {
        var culvert = span(2, 5, SpanType.CULVERT);
        var result = RoadPlanConsistencyService.mergeRecomputedSpans(road(List.of(culvert)),
                List.of(span(2, 5, SpanType.BRIDGE)));
        assertEquals(List.of(culvert), result.spans());
    }

    @Test
    void partialCulvertOverlapKeepsTheOuterBridgeRunsInEitherOrder() {
        var culvert = span(3, 5, SpanType.CULVERT);
        var bridge = span(1, 8, SpanType.BRIDGE);
        for (var input : List.of(List.of(culvert, bridge), List.of(bridge, culvert))) {
            var resolved = SpanConflictResolver.resolvePhysicalSpanOverlaps(input, centers);
            assertTrue(resolved.contains(culvert));
            assertEquals(List.of(span(1, 2, SpanType.BRIDGE), span(6, 8, SpanType.BRIDGE)),
                    resolved.stream().filter(s -> s.type() == SpanType.BRIDGE).toList());
            assertTrue(RoadDataValidator.validateFinalRoad(road(resolved)).valid());
            assertEquals(resolved, SpanConflictResolver.resolvePhysicalSpanOverlaps(resolved, centers));
        }
    }

    @Test
    void singleStationTunnelSurvivesSpanNormalizationAndLegacyLoading() {
        var tunnel = span(4, 4, SpanType.TUNNEL);
        var resolved = SpanConflictResolver.resolvePhysicalSpanOverlaps(List.of(tunnel), centers);
        assertEquals(List.of(tunnel), resolved);
        var loaded = RoadDataValidator.normalizeLegacyRoad(road(resolved));
        assertNotNull(loaded);
        assertEquals(resolved, loaded.spans());
        assertTrue(ConstructionSpanMasks.of(loaded, 0).tunnelAt(4));
    }

    @Test
    void localHeightRepairLocksEveryExistingSpecialRole() {
        for (var type : SpanType.values()) {
            var masks = ConstructionSpanMasks.of(road(List.of(span(3, 5, type))), 0);
            assertTrue(masks.fixedGradeAt(4), "局部改高必须保留跨度角色 " + type);
            assertFalse(masks.fixedGradeAt(2));
            assertFalse(masks.fixedGradeAt(6));
        }
    }

    @Test
    void singleStationPlayerTunnelReachesTheConstructionMask() {
        var route = PlayerRoute.create("短洞身")
                .append(centers.get(0), RouteKind.ROAD)
                .append(centers.get(3), RouteKind.TUNNEL)
                .append(centers.get(4), RouteKind.ROAD)
                .append(centers.get(9), RouteKind.ROAD);
        var patched = RouteRoadDataPatcher.patch(road(List.of()), route, centers);
        assertTrue(patched.spans().contains(span(4, 4, SpanType.TUNNEL)));
        assertTrue(RoadDataValidator.validateFinalRoad(patched).valid());
        var masks = ConstructionSpanMasks.of(patched, 0);
        assertEquals(1, masks.tunnelCount());
        assertTrue(masks.tunnelAt(4));
    }

    @Test
    void localPlayerFallbackRestoresTheWholeIntersectingPipelineSpan() {
        var pipeline = road(List.of(span(1, 8, SpanType.CULVERT)));
        var raised = new RoadData(3, 0, List.of(), List.of(), pipeline.roadSegmentList(),
                List.of(span(2, 7, SpanType.BRIDGE)), Collections.nCopies(10, 76), 1, 2);
        var reverted = RouteRoadDataPatcher.revertRangeToPipeline(raised, pipeline, 2);
        assertEquals(pipeline.spans(), reverted.spans());
        assertEquals(Collections.nCopies(9, 64), reverted.targetY().subList(0, 9));
        assertEquals(76, reverted.targetY().get(9));
    }

    private RoadSpan span(int from, int to, SpanType type) {
        return new RoadSpan(centers.get(from), centers.get(to), type);
    }

    private RoadData road(List<RoadSpan> spans) {
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (var center : centers) stations.add(new RoadSegmentPlacement(center, List.of(center)));
        return new RoadData(3, 0, List.of(), List.of(), stations, spans,
                Collections.nCopies(centers.size(), 64), 1, 2);
    }
}
