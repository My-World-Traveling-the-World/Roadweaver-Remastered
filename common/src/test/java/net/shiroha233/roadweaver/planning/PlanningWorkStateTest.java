package net.shiroha233.roadweaver.planning;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PlanningWorkStateTest {
    @AfterEach
    void clear() {
        PlanningWorkState.clearAll();
    }

    @Test
    void busyOrdinaryPlanningDoesNotConsumeTheLaterBackfillOpportunity() {
        var state = new PlanningWorkState();
        var ordinary = state.begin(12, false, false);
        assertNotNull(ordinary);
        assertNull(state.begin(12, true, true));
        ordinary.finish(true);
        var backfill = state.begin(12, true, true);
        assertNotNull(backfill);
        backfill.finish(false);
        assertNotNull(state.begin(12, true, true), "失败仍有补规划资格");
    }

    @Test
    void aRepeatedOldCallbackCannotReleaseTheNewAttempt() {
        var state = new PlanningWorkState();
        var old = state.begin(12, false, false);
        old.finish(false);
        var current = state.begin(12, false, false);
        old.finish(false);
        assertNull(state.begin(12, false, false));
        current.finish(true);
        assertNotNull(state.begin(12, false, false));
    }

    @Test
    void clearingAWorldSessionKeepsItsLateCallbackOutOfTheNextSession() {
        var before = PlanningWorkState.forLevel(null);
        var old = before.begin(12, false, true);
        PlanningWorkState.clearAll();
        var after = PlanningWorkState.forLevel(null);
        var current = after.begin(12, false, true);
        assertNotSame(before, after);
        old.finish(false);
        assertNull(after.begin(12, false, true));
        current.finish(true);
        assertNull(after.begin(12, true, true), "成功补规划在本会话保留完成记录");
    }
}
