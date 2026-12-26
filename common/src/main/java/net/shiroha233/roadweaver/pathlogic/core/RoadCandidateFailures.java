/* 文件职责：汇总一条连接的候选失败，向补边与续建交接仍有待补证据的路线。 */
package net.shiroha233.roadweaver.pathlogic.core;

import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.util.RouteFailureScope;
import net.shiroha233.roadweaver.util.RouteFailureScope.Reason;

final class RoadCandidateFailures {
    private ProfileConflict.Rejected firstConflict;
    private Reason incomplete = Reason.NONE;

    void record(Reason reason, ProfileConflict.Rejected rejected) {
        if (reason == Reason.NO_FEASIBLE && rejected != null) {
            if (firstConflict == null) firstConflict = rejected;
            return;
        }
        if (reason == Reason.NO_FEASIBLE) reason = Reason.SEARCH_EXHAUSTED;
        if (reason.ordinal() > incomplete.ordinal()) incomplete = reason;
    }

    void finish() {
        if (incomplete != Reason.NONE) RouteFailureScope.note(incomplete);
        else if (firstConflict != null) throw firstConflict;
    }
}
