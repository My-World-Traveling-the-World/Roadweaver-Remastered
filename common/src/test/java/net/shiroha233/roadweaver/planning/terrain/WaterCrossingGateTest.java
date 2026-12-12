package net.shiroha233.roadweaver.planning.terrain;

import net.shiroha233.roadweaver.config.sub.PlanningConfig;
import net.shiroha233.roadweaver.config.ConfigService;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 核对过水计价边界、临河配置快照和陆路绕行上限。 */
final class WaterCrossingGateTest {

    private static final double CULVERT_PER = 2.0D;
    private static final int CULVERT_MAX_STATIONS = 6;
    private static final int CULVERT_MAX_DEPTH = 2;
    private static final double WIDE_BASE = 600.0D;
    private static final double WIDE_PER = 80.0D;
    private static final int NARROW_MAX_WIDTH = 20;
    private static final double NARROW_PER = 20.0D;

    private static final WaterCostModel.LocalCosts COSTS = costs(NARROW_MAX_WIDTH);

    private static WaterCostModel.LocalCosts costs(int narrowWidth) {
        return new WaterCostModel.LocalCosts(WIDE_BASE, WIDE_PER, CULVERT_PER, CULVERT_MAX_STATIONS,
                CULVERT_MAX_DEPTH, narrowWidth, NARROW_PER, 0.0D, 0);
    }

    private static double cost(int run, int depth) {
        return COSTS.crossingCost(run, depth, 1);
    }

    @Test
    void coarseStepsPriceCulvertsByStationsAndNarrowWaterByBlocks() {
        assertEquals(12.0D, COSTS.crossingCost(6, 2, 4), "六站浅水仍按涵洞计价");
        assertEquals(100.0D, COSTS.crossingCost(5, 3, 4), "五站深水正好二十格");
        assertEquals(980.0D, COSTS.crossingIncrement(6, 3, 4), "第六站转宽水价，扣除前五站费用");
        assertEquals(80.0D, COSTS.crossingIncrement(7, 3, 4), "跨入宽水后只增加一站费用");
    }

    @Test
    void culvertTierStillWinsForShallowNarrowStreams() {
        // 5 格宽、水深 1：仍走涵洞桶价 5 × 2 = 10
        assertEquals(5 * CULVERT_PER, cost(5, 1), 1e-9);
        assertEquals(0.0D, cost(0, 1), 1e-9);
    }

    @Test
    void narrowWaterUsesSmallBridgePriceInsteadOfWidePrice() {
        // 10 格宽、水深 1：越过涵洞档但仍在窄水档 ⇒ 10 × 20 = 200
        assertEquals(200.0D, cost(10, 1), 1e-9);
        assertTrue(cost(10, 1) < WIDE_BASE + WIDE_PER * 10);
        // 窄水档上界
        assertEquals(400.0D, cost(20, 1), 1e-9);
    }

    @Test
    void wideWaterJumpsToWidePrice() {
        // 21 格：只多一格就进宽水档 ⇒ 600 + 80×21 = 2280
        assertEquals(WIDE_BASE + WIDE_PER * 21, cost(21, 1), 1e-9);
        // 断崖必须真的有崖：20 → 400，21 → 2280（≥5 倍）
        assertTrue(cost(21, 1) > cost(20, 1) * 5.0D);
    }

    @Test
    void deepWaterSkipsCulvertTierEvenWhenNarrow() {
        // 5 格宽但水深 3 > culvertMaxWaterDepth(2) ⇒ 落到窄水档 5 × 20 = 100
        assertEquals(100.0D, cost(5, 3), 1e-9);
    }

    @Test
    void disablingNarrowTierRestoresTwoTierBehaviour() {
        assertEquals(WIDE_BASE + WIDE_PER * 10, costs(0).crossingCost(10, 1, 1), 1e-9);
    }

    @Test
    void configDefaultsMatchTheAgreedDesign() {
        PlanningConfig cfg = new PlanningConfig();
        assertEquals(1.6D, cfg.landDetourFactor(), 1e-9);
        assertEquals(20, cfg.narrowWaterMaxWidth());
        assertEquals(20.0D, cfg.narrowWaterPerStation(), 1e-9);
        assertEquals(600.0D, cfg.wideWaterBase(), 1e-9);
        assertEquals(80.0D, cfg.wideWaterPerStation(), 1e-9);
        // 临河惩罚缩到「离水 5 格窄带 + 轻罚 8」，不再把路赶出河谷
        assertEquals(5, cfg.riverProximityRadius());
        assertEquals(8.0D, cfg.riverProximityPenalty(), 1e-9);
    }

    @Test
    void configSanitizeAndSnapshotCarryTheNewFields() {
        PlanningConfig cfg = new PlanningConfig();
        cfg.setLandDetourFactor(-3.0D);
        cfg.setNarrowWaterMaxWidth(9999);
        cfg.setWideWaterPerStation(-1.0D);
        cfg.setWideWaterBase(-5.0D);
        cfg.setNarrowWaterPerStation(-2.0D);
        cfg.sanitize();
        assertEquals(0.0D, cfg.landDetourFactor(), 1e-9);
        assertEquals(256, cfg.narrowWaterMaxWidth());
        assertEquals(0.0D, cfg.wideWaterPerStation(), 1e-9);
        assertEquals(0.0D, cfg.wideWaterBase(), 1e-9);
        assertEquals(0.0D, cfg.narrowWaterPerStation(), 1e-9);

        cfg.setLandDetourFactor(2.4D);
        cfg.setNarrowWaterMaxWidth(30);
        PlanningConfig copy = cfg.snapshot();
        assertEquals(2.4D, copy.landDetourFactor(), 1e-9);
        assertEquals(30, copy.narrowWaterMaxWidth());
        assertEquals(cfg.wideWaterBase(), copy.wideWaterBase(), 1e-9);
    }

    @Test
    void localCostsCaptureConfiguredTiersAndKeepTheirOwnValues() {
        var planning = ConfigService.get().planning();
        var appearance = ConfigService.get().roadAppearance();
        var previous = planning.snapshot();
        boolean culvertEnabled = appearance.culvertEnabled();
        try {
            planning.setLandDetourFactor(1.6D);
            planning.setNarrowWaterMaxWidth(20);
            planning.setNarrowWaterPerStation(37.0D);
            appearance.setCulvertEnabled(false);
            var captured = WaterCostModel.captureLocalCosts();
            assertEquals(37.0D, captured.crossingIncrement(1, 2, 1));

            planning.setNarrowWaterPerStation(5.0D);
            assertEquals(37.0D, captured.crossingIncrement(1, 2, 1), "本轮水价不读取后续配置修改");
            assertEquals(5.0D, WaterCostModel.captureLocalCosts().crossingIncrement(1, 2, 1));

            planning.setLandDetourFactor(0.0D);
            planning.setBaseWaterPenalty(12.0D);
            planning.setPerStationWaterPenalty(3.0D);
            assertEquals(15.0D, WaterCostModel.captureLocalCosts().crossingIncrement(1, 2, 1),
                    "关闭分档闸门后使用基础水价，已关闭涵洞的低价档也应停用");
        } finally {
            planning.setLandDetourFactor(previous.landDetourFactor());
            planning.setNarrowWaterMaxWidth(previous.narrowWaterMaxWidth());
            planning.setNarrowWaterPerStation(previous.narrowWaterPerStation());
            planning.setBaseWaterPenalty(previous.baseWaterPenalty());
            planning.setPerStationWaterPenalty(previous.perStationWaterPenalty());
            appearance.setCulvertEnabled(culvertEnabled);
        }
    }

    /** 原走廊已包含折返时，陆路比选至少保留原长度及百分之五余量。 */
    @Test
    void landDetourCapUsesTheLooserOfDirectAndExistingCorridor() {
        // 直走廊：直连 100、原路 100、1.6 倍 ⇒ 160
        assertEquals(160.0D,
                WaterCostModel.landDetourCap(100.0D, 100.0D, 1.6D), 1e-9);
        // 之字形走廊：直连仍是 100，但原路已 300 长 ⇒ 上限必须放宽到 315
        assertEquals(315.0D,
                WaterCostModel.landDetourCap(100.0D, 300.0D, 1.6D), 1e-9);
        assertTrue(WaterCostModel.landDetourCap(100.0D, 300.0D, 1.6D) >= 300.0D);
        // 退化窗口：直连接近 0 时不再无条件接受任意陆路（8 格下限 ⇒ 12.8）
        assertEquals(12.8D,
                WaterCostModel.landDetourCap(0.5D, 0.5D, 1.6D), 1e-9);
    }
}
