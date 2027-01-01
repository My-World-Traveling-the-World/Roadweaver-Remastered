package net.shiroha233.roadweaver.pathlogic.validation;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.construction.RoadConstructionVolumePlanner;
import net.shiroha233.roadweaver.pathlogic.structures.FootprintStructureFixture;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 核对保护缺口两缘及接近坡面的连续性。 */
final class ProtectedGapHeightContinuityTest {
    @Test
    void approachRepairKeepsTheEndpointWhenTheDropDoesNotFit() {
        var road = gapRoad(40, 64, 70, 28, 30);
        var repaired = FinalRoadStructureValidator.smoothProtectedGapApproaches(road);
        assertEquals(road.targetY().getLast(), repaired.targetY().getLast());
    }

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static RoadData gapRoad(int n, int lowY, int highY, int gapStart, int gapEnd) {
        List<RoadSegmentPlacement> segments = new ArrayList<>();
        List<Integer> heights = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            int y = i <= gapEnd ? lowY : highY;
            BlockPos center = new BlockPos(i, y, 0);
            segments.add(new RoadSegmentPlacement(center, List.of(center)));
            heights.add(y);
        }
        List<RoadSpan> spans = new ArrayList<>();
        spans.add(new RoadSpan(segments.get(gapStart).middlePos(),
                segments.get(gapEnd).middlePos(), SpanType.PROTECTED_GAP));
        return new RoadData(4, 1, List.of(), List.of(), segments, spans, heights,
                RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
    }

    /** 沿用道路校验的相邻站规则，缺口相邻对不参与普通坡差检查。 */
    private static int ordinarySteps(List<Integer> targetY, int gapStart, int gapEnd) {
        int steps = 0;
        for (int i = 1; i < targetY.size(); i++) {
            boolean gapSide = (i >= gapStart && i <= gapEnd) || (i - 1 >= gapStart && i - 1 <= gapEnd);
            if (!gapSide && Math.abs(targetY.get(i) - targetY.get(i - 1)) > 1) steps++;
        }
        return steps;
    }

    @Test
    void fortyBlockDeltaIsPulledIntoOneContinuousRamp() {
        RoadData road = gapRoad(120, 64, 104, 25, 27);
        RoadData smoothed = FinalRoadStructureValidator.smoothProtectedGapApproaches(road);
        assertNotSame(road, smoothed, "the 40-block delta must be smoothed");
        List<Integer> targetY = smoothed.targetY();
        // 缺口两侧铺面接向低位，高侧下降形成接近坡。

        assertEquals(targetY.get(24), targetY.get(28), "gap edges must be level");
        assertEquals(64, targetY.get(24), "edges seat onto the lower side");
        assertEquals(0, ordinarySteps(targetY, 25, 27),
                "no adjacent ordinary pair may exceed one block");
        assertTrue(RoadDataValidator.validateFinalRoad(smoothed).valid(),
                "smoothed road must still validate");
        // 优先挖方会把高侧远端一并压入坡道。
        assertTrue(targetY.get(59) < 104, "high side must come down, not keep its cliff");
    }

    @Test
    void alreadyContinuousGapIsUntouched() {
        RoadData road = gapRoad(40, 64, 64, 20, 22);
        RoadData smoothed = FinalRoadStructureValidator.smoothProtectedGapApproaches(road);
        assertSame(road, smoothed, "no delta means no rewrite");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void risingRoadRejoinsAfterItsFirstPlateauInEitherDirection(boolean reverse) {
        // 建筑覆盖 x=11..13。两缘相差 4 格，高侧还要再爬 8 格才转平。
        var centers = IntStream.range(0, 36)
                .mapToObj(x -> new BlockPos(x, 64 + Math.clamp(x - 10, 0, 12), 0)).toList();
        var snapshot = FootprintStructureFixture.buildings(centers.subList(11, 14));
        var context = new RoadConstructionVolumePlanner.Context(null,
                (x, z) -> 64 + Math.clamp(x - 10, 0, 12), (x, z) -> false, null);
        var path = reverse ? centers.reversed() : centers;
        var segments = path.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
        var road = new RoadData(1, 0, List.of(), List.of(), segments, List.of(),
                path.stream().map(BlockPos::getY).toList(), 1L, 2L);

        var result = FinalRoadStructureValidator.retainConstructionGaps(snapshot, road, context);
        assertNotNull(result);
        assertEquals(1, result.spans().size());
        assertEquals(SpanType.PROTECTED_GAP, result.spans().getFirst().type());
        var heights = reverse ? result.targetY().reversed() : result.targetY();
        assertEquals(heights.get(10), heights.get(14));
        for (int x = 0; x < centers.size(); x++) {
            assertEquals(64 + Math.clamp(x - 14, 0, 12), heights.get(x));
        }
        assertTrue(FinalRoadStructureValidator.validate(snapshot, result, context).safe());
        assertTrue(RoadDataValidator.validateFinalRoad(result).valid());
    }

    @Test
    void risingApproachCannotCrossAFixedBridgeToReachThePlateau() {
        var base = gapRoad(36, 64, 68, 11, 13);
        var stations = base.roadSegmentList();
        var heights = IntStream.range(0, 36).map(x -> 64 + Math.clamp(x - 10, 0, 12)).boxed().toList();
        var spans = List.of(base.spans().getFirst(),
                new RoadSpan(stations.get(24).middlePos(), stations.get(29).middlePos(), SpanType.BRIDGE));
        var road = new RoadData(1, 0, List.of(), List.of(), stations, spans, heights, 1L, 2L);
        assertSame(road, FinalRoadStructureValidator.smoothProtectedGapApproaches(road));
    }

    @Test
    void lockedBridgeHeadKeepsItsOwnHeightWithoutRollingBackAnIndependentRamp() {
        var base = gapRoad(80, 64, 68, 12, 14);
        var stations = base.roadSegmentList();
        var heights = new ArrayList<>(base.targetY());
        for (int i = 51; i < heights.size(); i++) heights.set(i, 72);
        var gaps = List.of(base.spans().getFirst(),
                new RoadSpan(stations.get(50).middlePos(), stations.get(49).middlePos(), SpanType.PROTECTED_GAP));
        var free = new RoadData(4, 1, List.of(), List.of(), stations, gaps, heights, 1L, 2L);
        var repaired = FinalRoadStructureValidator.smoothProtectedGapApproaches(free);
        assertEquals(64, repaired.targetY().get(15));
        assertEquals(68, repaired.targetY().get(51));

        // 第二个缺口高侧与桥头共站，保留桥面和接近段原有的高度。
        var spans = new ArrayList<>(gaps);
        spans.add(new RoadSpan(stations.get(51).middlePos(), stations.get(55).middlePos(), SpanType.BRIDGE));
        var locked = new RoadData(4, 1, List.of(), List.of(), stations, spans, heights, 1L, 2L);
        var partial = FinalRoadStructureValidator.smoothProtectedGapApproaches(locked);
        assertEquals(64, partial.targetY().get(15));
        assertEquals(locked.targetY().subList(40, 80), partial.targetY().subList(40, 80));
        assertEquals(locked.spans(), partial.spans());
        assertTrue(RoadDataValidator.validateFinalRoad(partial).valid());
        var reversed = new RoadData(4, 1, List.of(), List.of(), stations, spans.reversed(), heights, 1L, 2L);
        assertEquals(partial.targetY(), FinalRoadStructureValidator.smoothProtectedGapApproaches(reversed).targetY());
    }

    @Test
    void fixedLowEndpointAlreadyAtSeatAllowsTheOppositeSideToDescend() {
        var road = gapRoad(40, 64, 70, 1, 3);
        var result = FinalRoadStructureValidator.smoothProtectedGapApproaches(road);
        assertEquals(64, result.targetY().getFirst());
        assertEquals(64, result.targetY().get(4));
        assertEquals(70, result.targetY().getLast());
        assertEquals(0, ordinarySteps(result.targetY(), 1, 3));
        assertTrue(RoadDataValidator.validateFinalRoad(result).valid());
    }

    @Test
    void descendingFromTheLeftStopsBeforeAFixedStation() {
        var road = gapRoad(40, 70, 64, 18, 19);
        var result = FinalRoadStructureValidator.smoothProtectedGapApproaches(road);
        assertEquals(64, result.targetY().get(17));
        assertEquals(65, result.targetY().get(16));
        assertEquals(70, result.targetY().get(11));
        assertEquals(0, ordinarySteps(result.targetY(), 18, 19));
        var stations = road.roadSegmentList();
        var spans = List.of(road.spans().getFirst(),
                new RoadSpan(stations.get(9).middlePos(), stations.get(14).middlePos(), SpanType.BRIDGE));
        var blocked = new RoadData(4, 1, List.of(), List.of(), stations, spans, road.targetY(), 1L, 2L);
        assertSame(blocked, FinalRoadStructureValidator.smoothProtectedGapApproaches(blocked));
    }

    @Test
    void contiguousReasonsShareTheSamePhysicalGapAndKeepTheirSeparateSpans() {
        var base = gapRoad(48, 64, 70, 11, 14);
        var stations = base.roadSegmentList();
        var spans = List.of(new RoadSpan(stations.get(12).middlePos(), stations.get(11).middlePos(),
                        SpanType.PROTECTED_GAP, "building"),
                new RoadSpan(stations.get(13).middlePos(), stations.get(14).middlePos(),
                        SpanType.PROTECTED_GAP, "sanctuary"));
        var heights = new ArrayList<>(base.targetY());
        heights.set(13, 69);
        heights.set(14, 69);
        var road = new RoadData(4, 1, List.of(), List.of(), stations, spans, heights, 1L, 2L);
        var result = FinalRoadStructureValidator.smoothProtectedGapApproaches(road);
        assertEquals(result.targetY().get(10), result.targetY().get(15));
        assertEquals(spans, result.spans());
        assertEquals(0, ordinarySteps(result.targetY(), 11, 14));
    }

    @Test
    void descentTooLargeForItsWindowKeepsTheOriginalProfile() {
        // 高差60格而窗口仅48站时，保留原剖面，由上层处理候补路线。

        RoadData road = gapRoad(120, 64, 124, 25, 27);
        RoadData smoothed = FinalRoadStructureValidator.smoothProtectedGapApproaches(road);
        assertSame(road, smoothed, "unflattenable descent must not be half-smoothed");
        assertEquals(road.targetY(), smoothed.targetY());
    }
}
