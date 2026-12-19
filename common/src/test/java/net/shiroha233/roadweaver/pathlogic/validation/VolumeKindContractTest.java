/* 文件职责：钉住「体积规划产出的种类，校验端必须全部认可」这条不变式。 */
package net.shiroha233.roadweaver.pathlogic.validation;

import net.shiroha233.roadweaver.pathlogic.construction.RoadConstructionVolumePlanner;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * 核对规划器体积种类与最终校验器认可种类，保持完整路体检查并禁止恢复已停用的路肩体积。
 */
class VolumeKindContractTest {

    @Test
    void 体积规划产出的必要路体都必须被校验器认可() {
        for (RoadConstructionVolumePlanner.Kind kind : RoadConstructionVolumePlanner.Kind.values()) {
            if (kind == RoadConstructionVolumePlanner.Kind.BRIDGE_PIER
                    || kind == RoadConstructionVolumePlanner.Kind.BRIDGE_SUPPORT) {
                assertFalse(FinalRoadStructureValidator.isRoadBodyVolume(kind), "可选支撑遇保护可截停");
                continue;
            }
            assertTrue(FinalRoadStructureValidator.isRoadBodyVolume(kind),
                    "种类 " + kind + " 会被体积规划产出，但校验器不认可它 —— "
                            + "要么把它加进 isRoadBodyVolume，要么从 Kind 里删掉它。"
                            + "（2026-11-15 删 SHOULDER 就是因为这类不一致："
                            + "Planner 每站白算两侧各 5 列，校验端立刻丢弃。）");
        }
    }

    @Test
    void 路肩不会作为体积种类复活() {
        for (RoadConstructionVolumePlanner.Kind kind : RoadConstructionVolumePlanner.Kind.values()) {
            assertFalse("SHOULDER".equals(kind.name()),
                    "SHOULDER 不该回到 Kind 里：施工端明确写着"
                            + "「Road shoulders are intentionally disabled」，"
                            + "gradeShoulders 全仓无调用方。若确实要恢复路肩，"
                            + "请同时接回施工侧（SegmentPaver）再删掉这条测试，"
                            + "不要只让规划多算一遍。");
        }
    }
}
