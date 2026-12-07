package net.shiroha233.roadweaver.pathlogic.grade;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验证明挖与填方采用不同上限，允许预算内连续路堑，同时限制高填堤。
 */
class RoadCutFillAsymmetryTest {

    @Test
    void deepCutIsNowAnExtendedCentreGrade() {
        // 真机那两个值必须被接受，否则那两条路还是建不出来
        assertTrue(RoadConstructionSafety.isExtendedCenterGrade(19, 3),
                "cut=19（真机 seg=816）必须被视为可建造路堑");
        assertTrue(RoadConstructionSafety.isExtendedCenterGrade(25, 3),
                "cut=25（真机 seg=2200）必须被视为可建造路堑");
    }

    @Test
    void cutBeyondTheLimitIsStillRejected() {
        int limit = RoadConstructionSafety.MAX_LOCAL_CENTER_CUT_DEPTH;
        assertTrue(RoadConstructionSafety.isExtendedCenterGrade(limit, 0),
                "恰好到上限应当接受");
        assertFalse(RoadConstructionSafety.isExtendedCenterGrade(limit + 1, 0),
                "超过上限仍要拒绝 —— 那才是真的把山挖穿");
    }

    @Test
    void fillStaysCappedAtEight() {
        int fillLimit = RoadConstructionSafety.MAX_LOCAL_CENTER_GRADE_DEPTH;
        assertEquals(8, fillLimit, "填方上限必须保持 8 格：再高就是突兀的高堤");
        assertTrue(RoadConstructionSafety.isExtendedCenterGrade(0, fillLimit));
        assertFalse(RoadConstructionSafety.isExtendedCenterGrade(0, fillLimit + 1));
    }

    @Test
    void cutLimitIsStrictlyWiderThanFillLimit() {
        // 这条不变量就是整个改动的意图：两种土方的观感相反，不能用同一个数
        assertTrue(RoadConstructionSafety.MAX_LOCAL_CENTER_CUT_DEPTH
                        > RoadConstructionSafety.MAX_LOCAL_CENTER_GRADE_DEPTH,
                "挖方（路堑）上限必须比填方（高堤）宽");
    }

    @Test
    void shallowDepthsKeepTheOriginalBehaviour() {
        // 5 格以内走原来的普通路面路径，不算 extended grade —— 行为零变化
        assertFalse(RoadConstructionSafety.isExtendedCenterGrade(5, 2),
                "cut=5 且 fill=2 都在普通上限内，不应被当成 extended grade");
        assertFalse(RoadConstructionSafety.isExtendedCenterGrade(0, 0));
    }
}
