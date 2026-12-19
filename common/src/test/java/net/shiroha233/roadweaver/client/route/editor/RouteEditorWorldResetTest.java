/* 文件职责：验证地图施工回执的归属、草稿保护及世界切换时的状态清理。 */
package net.shiroha233.roadweaver.client.route.editor;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.route.PlayerRoute;
import net.shiroha233.roadweaver.route.RouteKind;
import net.shiroha233.roadweaver.route.RouteStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RouteEditorWorldResetTest {
    private final RouteEditorSession session = RouteEditorSession.get();

    @BeforeEach
    @AfterEach
    void resetSession() {
        session.clearAll();
    }

    private PlayerRoute draw(String name) {
        PlayerRoute route = PlayerRoute.create(name)
                .append(BlockPos.ZERO, RouteKind.ROAD)
                .append(new BlockPos(12, 0, 0), RouteKind.ROAD)
                .append(new BlockPos(24, 0, 0), RouteKind.ROAD);
        session.update(route);
        return route;
    }

    @Test
    void lateGroundHeightOnlyUpdatesTheUneditedPointOfItsOriginalDraft() {
        var bridge = new RouteEditorBridge(null);
        var original = draw("等待地表");
        bridge.state().setPointY(1, 81);
        bridge.applyGroundY(original, 1, 64);
        assertEquals(81, session.current().point(1).pos().getY());
        bridge.applyGroundY(original, 2, 64);
        assertEquals(64, session.current().point(2).pos().getY());
        var other = draw("同位置新草稿");
        bridge.applyGroundY(original, 0, 67);
        assertSame(other, session.current());
    }

    @Test
    void mapWaitsForActualCountAndSharesFeedbackAcrossScreens() throws Exception {
        var state = new RouteEditorState();
        var request = session.beginSubmission(draw("预估两段"));
        assertTrue(session.submitFeedback().pending());
        assertEquals(Integer.MIN_VALUE, state.lastSubmitResult());
        // 模拟回执晚于首次提示，收到回执后应重新计时。
        expireFeedback();
        session.finishSubmission(null, request, 1);
        assertEquals(1, state.lastSubmitResult());
        assertEquals(1, session.consumeSubmitResult());
        assertEquals(Integer.MIN_VALUE, session.consumeSubmitResult());
        assertEquals(1, new RouteEditorState().lastSubmitResult());
        assertEquals(1, session.lastSubmitted().segments());
        assertEquals(0, session.current().pointCount());
        expireFeedback();
        assertEquals(Integer.MIN_VALUE, state.lastSubmitResult());
    }

    @Test void lateObliquePickReplacesOnlyAnUneditedPointOfTheOriginalDraft() {
        var bridge = new RouteEditorBridge(null);
        var original = draw("斜视拾取");
        var picked = new BlockPos(-20, 150, 80);
        bridge.applyPickedPosition(original, 1, picked);
        assertEquals(picked, session.current().point(1).pos());
        bridge.applyPickedPosition(original, 1, picked.above());
        assertEquals(picked, session.current().point(1).pos());
        bridge.state().setPointY(2, 81);
        bridge.applyPickedPosition(original, 2, picked);
        assertEquals(81, session.current().point(2).pos().getY());
        var other = draw("新草稿");
        bridge.applyPickedPosition(original, 0, picked);
        assertSame(other, session.current());
    }

    private void expireFeedback() throws Exception {
        var feedback = session.submitFeedback();
        set(session, "submitFeedback", new RouteEditorSession.SubmitFeedback(
                feedback.result(), feedback.unsupported(), System.nanoTime() - 7_000_000_000L));
        assertNull(session.submitFeedback());
    }

    @Test
    void lateSuccessSettlesItsOwnRouteWithoutReplacingNewerSuccess() {
        var first = session.beginSubmission(draw("先提交"));
        var second = session.beginSubmission(draw("后提交"));
        session.finishSubmission(null, second, 1);
        var draft = session.current();
        session.finishSubmission(null, first, 2);
        assertSame(draft, session.current());
        assertEquals(RouteStatus.READY, session.byId(first.route().id()).status());
        assertEquals(RouteStatus.READY, session.byId(second.route().id()).status());
        assertEquals("后提交", session.lastSubmitted().name());
        assertEquals(1, new RouteEditorState().lastSubmitResult());
        assertEquals(1, session.consumeSubmitResult());
    }

    @Test
    void sameRouteClicksReportZeroAndFailureWithoutReusingPriorResult() {
        var state = new RouteEditorState();
        var route = draw("重复提交");
        var first = session.beginSubmission(route);
        var second = session.beginSubmission(route);
        session.finishSubmission(null, first, 2);
        assertTrue(session.submitFeedback().pending());
        assertEquals(Integer.MIN_VALUE, session.consumeSubmitResult());
        session.finishSubmission(null, second, 0);
        assertEquals(0, state.lastSubmitResult());
        assertEquals(1, session.submitCount(route));
        var third = session.beginSubmission(draw("异常"));
        assertEquals(Integer.MIN_VALUE, session.consumeSubmitResult());
        session.finishSubmission(null, third, -1);
        assertEquals(-1, state.lastSubmitResult());
        assertFalse(session.submitFeedback().unsupported());
        assertEquals(-1, session.submitForBuild(null));
        assertTrue(session.submitFeedback().unsupported());
        assertEquals(Integer.MIN_VALUE, session.consumeSubmitResult());
    }

    @Test
    void changedOrDeletedDraftSurvivesLateCallback() {
        var first = session.beginSubmission(draw("编辑中"));
        var edited = first.route().withName("已修改");
        session.update(edited);
        session.finishSubmission(null, first, 1);
        assertSame(edited, session.current());
        var second = session.beginSubmission(edited);
        assertTrue(session.deleteRoute(edited.id()));
        session.finishSubmission(null, second, 1);
        assertNull(session.byId(edited.id()));
    }

    @Test
    void oldWorldCannotSettleTheSameRouteAndSequenceInANewSession() {
        var state = new RouteEditorState();
        var old = session.beginSubmission(draw("重载存档"));
        session.clearAll();
        assertNull(session.submitFeedback());
        session.update(old.route());
        var current = session.beginSubmission(old.route());
        session.finishSubmission(null, old, 2);
        assertTrue(session.submitFeedback().pending());
        assertSame(old.route(), session.current());
        assertEquals(0, session.submitCount(old.route()));
        assertNull(session.lastSubmitted());
        session.finishSubmission(null, current, 1);
        assertEquals(1, state.lastSubmitResult());
    }

    @Test
    void changingWorldDropsThePreviousWorldsSubmissionAndSaveState() throws Exception {
        var route = PlayerRoute.create("旧世界路线");
        session.update(route);
        session.noteSubmit(route);
        session.noteSubmitted(route, 2);
        set(session, "pendingSubmitResult", 2);
        set(session, "dirty", true);
        set(session, "saveFailed", true);
        set(session, "lastAutoSaveAtMs", 42L);
        set(session, "lastMoveUndoAtMs", 42L);
        session.clearAll();
        assertNull(session.current());
        assertNull(session.lastSubmitted());
        assertEquals(0, session.submitCount(route));
        assertEquals(Integer.MIN_VALUE, session.consumeSubmitResult());
        assertEquals(false, get(session, "dirty"));
        assertEquals(false, get(session, "saveFailed"));
        assertEquals(0L, get(session, "lastAutoSaveAtMs"));
        assertEquals(0L, get(session, "lastMoveUndoAtMs"));
    }

    private static void set(RouteEditorSession session, String name, Object value) throws Exception {
        var field = RouteEditorSession.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(session, value);
    }

    private static Object get(RouteEditorSession session, String name) throws Exception {
        var field = RouteEditorSession.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(session);
    }
}
