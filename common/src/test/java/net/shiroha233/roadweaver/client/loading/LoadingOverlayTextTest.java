/* 文件职责：验证开局道路界面的时长和当前操作文字。 */
package net.shiroha233.roadweaver.client.loading;


import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LoadingOverlayTextTest {

    // ── 时长格式 ─────────────────────────────────────────────

    @Test
    void 时长格式必须不足一分钟用秒超过一分钟用分秒() {
        assertEquals("0s", LoadingOverlayText.formatDuration(0L));
        assertEquals("0s", LoadingOverlayText.formatDuration(999L), "不足 1 秒按 0 秒");
        assertEquals("1s", LoadingOverlayText.formatDuration(1000L));
        assertEquals("59s", LoadingOverlayText.formatDuration(59_999L), "59.999 秒还没进位");
        assertEquals("1:00", LoadingOverlayText.formatDuration(60_000L));
        assertEquals("1:05", LoadingOverlayText.formatDuration(65_000L), "秒数必须补零到两位");
        assertEquals("60:00", LoadingOverlayText.formatDuration(3_600_000L));
        assertEquals("61:01", LoadingOverlayText.formatDuration(3_661_000L));
    }

    @Test
    void 负数时长必须显示为零而不是负数() {
        // 时钟回拨或计时器未初始化都可能产出负值。
        // 显示 -1s 会让玩家以为卡住了。
        assertEquals("0s", LoadingOverlayText.formatDuration(-1L));
        assertEquals("0s", LoadingOverlayText.formatDuration(-60_000L));
    }

    @Test
    void 路线计算和终验操作显示具体中文步骤() {
        assertEquals("等待长城完成", LoadingOverlayText.operationLabel("waiting_for_wall_prewarm"), "case=wall");
        assertEquals("精细生成本批道路", LoadingOverlayText.operationLabel("generating"));
        assertEquals("计算本批粗路径与入口候选", LoadingOverlayText.operationLabel("computing_coarse_paths"));
        assertEquals("核对道路水体与流体净空", LoadingOverlayText.operationLabel("road_water_validation"));
        assertEquals("补齐水体终验地形列", LoadingOverlayText.operationLabel("road_water_terrain"));
        assertEquals("扫描整幅道路与建筑保护", LoadingOverlayText.operationLabel("road_structure_scan"));
        assertEquals("核对借道接坡与交会", LoadingOverlayText.operationLabel("checking_attachment_approaches"));
        assertEquals("-", LoadingOverlayText.operationLabel(null));
    }
}
