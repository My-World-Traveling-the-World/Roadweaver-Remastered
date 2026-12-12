package net.shiroha233.roadweaver.planning.terrain;

import net.shiroha233.roadweaver.config.sub.PlanningConfig;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 默认短跨宽度上限为十二格，选线时窄水价覆盖至二十格。
 * 对照两项阈值，核实十三至二十格的累计水价。
 */
final class WaterTierAlignmentTest {

    private static final double CULVERT_PER = 2.0D;
    private static final int CULVERT_MAX_STATIONS = 6;
    private static final int CULVERT_MAX_DEPTH = 2;
    private static final double WIDE_BASE = 600.0D;
    private static final double WIDE_PER = 80.0D;
    private static final int NARROW_MAX_WIDTH = new PlanningConfig().narrowWaterMaxWidth();
    private static final double NARROW_PER = 20.0D;
    private static final WaterCostModel.LocalCosts COSTS = new WaterCostModel.LocalCosts(
            WIDE_BASE, WIDE_PER, CULVERT_PER, CULVERT_MAX_STATIONS, CULVERT_MAX_DEPTH,
            NARROW_MAX_WIDTH, NARROW_PER, 0.0D, 0);

    private static double cost(int run, int depth) {
        return COSTS.crossingCost(run, depth, 1);
    }

    @Test
    void buildBoundaryIsStillTwelve() {
        // 建造档：width > 12 就建 BRIDGE。这个数字一改，「错位带」的位置就整体平移。
        assertEquals(12, new PlanningConfig().shortCrossingMaxWidthBlocks());
    }

    @Test
    void mismatchBandIsExactlyThirteenThroughTwenty() {
        int buildBoundary = new PlanningConfig().shortCrossingMaxWidthBlocks();
        assertTrue(NARROW_MAX_WIDTH > buildBoundary, "narrow tier must extend past the build boundary");

        // 带内 (buildBoundary, NARROW_MAX_WIDTH]：计价仍是窄水（run × narrowPer）。
        for (int run = buildBoundary + 1; run <= NARROW_MAX_WIDTH; run++) {
            assertEquals(run * NARROW_PER, cost(run, 1), 1e-9,
                    "run=" + run + " is inside the mismatch band and must still be priced as narrow water");
        }

        // 负控：带外两侧都不该再是窄水价 —— 否则上面的断言就是同义反复。
        assertEquals(CULVERT_MAX_STATIONS * CULVERT_PER, cost(CULVERT_MAX_STATIONS, 1), 1e-9);
        assertTrue(cost(NARROW_MAX_WIDTH + 1, 1) > (NARROW_MAX_WIDTH + 1) * NARROW_PER,
                "run beyond the narrow tier must switch to the wide price, which is far more expensive");
        assertEquals(WIDE_BASE + WIDE_PER * (NARROW_MAX_WIDTH + 1), cost(NARROW_MAX_WIDTH + 1, 1), 1e-9);
    }

    @Test
    void theBandIsWherePricedCheapButBuiltExpensive() {
        // 带内最贵的一格（20 格宽）按窄水只花 400；一出带（21 格）立刻跳到 600 + 80×21 = 2280。
        double insideBand = cost(NARROW_MAX_WIDTH, 1);
        double justOutside = cost(NARROW_MAX_WIDTH + 1, 1);
        assertEquals(400.0D, insideBand, 1e-9);
        assertEquals(2280.0D, justOutside, 1e-9);
        assertTrue(justOutside / insideBand > 5.0D,
                "the 20 -> 21 cliff is what makes the band attractive to the router in the first place");
    }
}
