/* 文件职责：验证开局道路界面的时长和当前操作文字。 */
package net.shiroha233.roadweaver.client.loading;


import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LoadingOverlayTextTest {

    // ── 时长格式 ─────────────────────────────────────────────

    @Test
    void 总用时和单条用时均显示分秒() {
        assertEquals("00:00", RoadLoadingPanel.clock(0L));
        assertEquals("00:00", RoadLoadingPanel.clock(999L), "不足 1 秒按 0 秒");
        assertEquals("00:01", RoadLoadingPanel.clock(1000L));
        assertEquals("00:59", RoadLoadingPanel.clock(59_999L), "59.999 秒还没进位");
        assertEquals("01:00", RoadLoadingPanel.clock(60_000L));
        assertEquals("01:05", RoadLoadingPanel.clock(65_000L), "秒数必须补零到两位");
        assertEquals("60:00", RoadLoadingPanel.clock(3_600_000L));
        assertEquals("61:01", RoadLoadingPanel.clock(3_661_000L));
    }

    @Test
    void 负数时长必须显示为零而不是负数() {
        // 时钟回拨或计时器未初始化都可能产出负值。
        // 显示 -1s 会让玩家以为卡住了。
        assertEquals("00:00", RoadLoadingPanel.clock(-1L));
        assertEquals("00:00", RoadLoadingPanel.clock(-60_000L));
    }

    @Test
    void 操作映射到可翻译文案且动态状态使用阶段说明() {
        for (String state : java.util.List.of("waiting_for_wall_prewarm", "generating", "computing_coarse_paths",
                "road_water_validation", "road_water_terrain", "road_structure_scan", "checking_attachment_approaches")) {
            assertEquals(RoadLoadingPanel.text("op." + state), LoadingOverlayText.operation(state, "repair"));
        }
        assertEquals(RoadLoadingPanel.text("repair"), LoadingOverlayText.operation("local_repair_step_2", "repair"));
        assertEquals(RoadLoadingPanel.text("repair"), LoadingOverlayText.operation(null, "repair"));
    }
}
