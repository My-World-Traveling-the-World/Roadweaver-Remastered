package net.shiroha233.roadweaver.pathlogic.bridge;

import java.util.List;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 短滩合桥不能使两座本来合规的桥同时失去施工资格。 */
final class BridgeRangeLimitTest {
    private static final List<BlockPos> CENTERS = IntStream.rangeClosed(0, 80)
            .mapToObj(x -> new BlockPos(x, 64, 0)).toList();
    private static final List<RoadSpan> SHORT_BRIDGES = List.of(bridge(5, 40), bridge(43, 78));

    @Test
    void individuallyValidBridgesRemainBuildableWhenJoiningExceedsTheLimit() {
        var result = BridgeRangeCalculator.compute(
                new BridgeRangeCalculator.Settings(true, 50, 4), CENTERS, SHORT_BRIDGES);
        assertEquals(2, result.mergedRanges().size());
        assertArrayEquals(new int[]{5, 40}, result.mergedRanges().getFirst());
        assertArrayEquals(new int[]{43, 78}, result.mergedRanges().getLast());
        for (boolean skipped : result.skipSegments()) assertFalse(skipped);
        assertFalse(result.isBridge()[41], "短滩仍由普通道路接坡");
        assertFalse(result.isBridge()[42]);

        var config = new ModConfig();
        config.bridge().setMaxLengthBlocks(50);
        config.bridge().setMergeGap(4);
        config.bridge().setUseBuoysInstead(false);
        var stations = CENTERS.stream().map(center -> new RoadSegmentPlacement(center, List.of(center))).toList();
        var road = new RoadData(1, 0, List.of(), List.of(), stations, SHORT_BRIDGES,
                CENTERS.stream().map(BlockPos::getY).toList(), 1L, 2L);
        try (var ignored = ConfigService.useRouteSettings(config)) {
            assertTrue(RoadDataValidator.validateBridgeLimit(road).valid(),
                    "发布和实际桥掩码应保留同一对合规短桥");
        }
    }

    @Test
    void unlimitedOrSufficientlyLongBridgesStillJoinAcrossTheShortBeach() {
        for (int maxLength : List.of(0, 73, 100)) {
            var result = BridgeRangeCalculator.compute(
                    new BridgeRangeCalculator.Settings(true, maxLength, 4), CENTERS, SHORT_BRIDGES);
            assertEquals(1, result.mergedRanges().size());
            assertArrayEquals(new int[]{5, 78}, result.mergedRanges().getFirst());
            assertTrue(result.isBridge()[41]);
        }
    }

    @Test
    void overlappingSpansRemainOnePhysicalBridgeAndStillEnforceTheirLimit() {
        var result = BridgeRangeCalculator.compute(new BridgeRangeCalculator.Settings(true, 50, 4),
                CENTERS, List.of(bridge(5, 40), bridge(35, 78)));
        assertTrue(result.mergedRanges().isEmpty());
        for (int index = 5; index <= 78; index++) assertTrue(result.skipSegments()[index]);
    }

    @Test
    void optionalJoiningWaitsUntilOverlappingSpansHaveTheirFinalLength() {
        var spans = List.of(bridge(5, 30), bridge(33, 50), bridge(45, 78));
        for (int gap : List.of(0, 4)) {
            var result = BridgeRangeCalculator.compute(
                    new BridgeRangeCalculator.Settings(true, 50, gap), CENTERS, spans);
            assertEquals(2, result.mergedRanges().size());
            assertArrayEquals(new int[]{5, 30}, result.mergedRanges().getFirst());
            assertArrayEquals(new int[]{33, 78}, result.mergedRanges().getLast());
            for (boolean skipped : result.skipSegments()) assertFalse(skipped);
        }
    }

    @Test
    void protectedGapSeparatesTheLengthCheckBeforeOptionalMerging() {
        var gap = new RoadSpan(CENTERS.get(40), CENTERS.get(43), SpanType.PROTECTED_GAP);
        var result = BridgeRangeCalculator.compute(new BridgeRangeCalculator.Settings(true, 50, 4),
                CENTERS, List.of(bridge(5, 78), gap));
        assertEquals(2, result.mergedRanges().size());
        assertArrayEquals(new int[]{5, 39}, result.mergedRanges().getFirst());
        assertArrayEquals(new int[]{44, 78}, result.mergedRanges().getLast());
        for (boolean skipped : result.skipSegments()) assertFalse(skipped);
    }

    private static RoadSpan bridge(int from, int to) {
        return new RoadSpan(CENTERS.get(from), CENTERS.get(to), SpanType.BRIDGE);
    }
}
