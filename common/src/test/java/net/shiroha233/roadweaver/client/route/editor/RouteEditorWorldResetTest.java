/* 文件职责：验证离开世界时清除提交摘要、计数、待回传结果和自动保存状态。 */
package net.shiroha233.roadweaver.client.route.editor;

import net.shiroha233.roadweaver.route.PlayerRoute;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RouteEditorWorldResetTest {
    @Test
    void changingWorldDropsThePreviousWorldsSubmissionAndSaveState() throws Exception {
        var session = RouteEditorSession.get();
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
