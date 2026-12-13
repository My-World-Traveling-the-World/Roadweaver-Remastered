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
    void openCutStopsAtTenEvenWithFillOnTheOppositeShoulder() {
        assertTrue(RoadConstructionSafety.isExtendedCenterGrade(10, 0));
        for (int depth : new int[]{11, 19, 25}) {
            assertFalse(RoadConstructionSafety.isExtendedCenterGrade(depth, 0));
            assertFalse(RoadConstructionSafety.isExtendedCenterGrade(depth, 3));
        }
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
    void preserveThePlannedGradeThroughAShortDeepRidgeBeforeSpanExtraction() {
        var limits = new SurfaceGradeLimits(5, 2, 8, 1, 16, 3);
        int[] planned = {70, 70, 70, 70, 70};
        int[] terrain = {70, 70, 81, 70, 70};
        assertEquals(70, RoadGradePlanner.constrainProfile(planned, terrain, null, limits)[2]);
        terrain[2] = 80;
        assertTrue(RoadGradePlanner.constrainProfile(planned, terrain, null, limits)[2] > 70);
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
