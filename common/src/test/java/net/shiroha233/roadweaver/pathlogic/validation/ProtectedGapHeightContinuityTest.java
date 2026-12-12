package net.shiroha233.roadweaver.pathlogic.validation;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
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

    @Test
    void laterGapAtBridgeHeadRollsBackAnEarlierRamp() {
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

        // 第二个缺口高侧与桥头共站，整批回退也要撤销第一个缺口的接坡。
        var spans = new ArrayList<>(gaps);
        spans.add(new RoadSpan(stations.get(51).middlePos(), stations.get(55).middlePos(), SpanType.BRIDGE));
        var locked = new RoadData(4, 1, List.of(), List.of(), stations, spans, heights, 1L, 2L);
        assertSame(locked, FinalRoadStructureValidator.smoothProtectedGapApproaches(locked));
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
