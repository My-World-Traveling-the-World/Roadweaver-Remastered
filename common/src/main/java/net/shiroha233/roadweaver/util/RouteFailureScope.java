/* 文件职责：在一次道路尝试内收集停止原因，交给批次结案和候补负样本判断。 */
package net.shiroha233.roadweaver.util;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.concurrent.TimeoutException;
import net.shiroha233.roadweaver.core.model.ProfileConflict;

/** 线程局部状态随尝试关闭，成功候选不携带此前试算的拒绝原因。 */
public final class RouteFailureScope implements AutoCloseable {
    /** 后列原因优先保留，缺输入或预算停止不能被旧的剖面见证覆盖成确定无解。 */
    public enum Reason { NONE, NO_FEASIBLE, SEARCH_EXHAUSTED, TRIAL_LIMIT, SEARCH_LIMIT, MISSING_INPUT, DEADLINE, ERROR }

    private static final ThreadLocal<RouteFailureScope> ACTIVE = new ThreadLocal<>();
    private final RouteFailureScope previous;
    private Reason reason = Reason.NONE;

    private RouteFailureScope() {
        previous = ACTIVE.get();
        ACTIVE.set(this);
    }

    public static RouteFailureScope open() { return new RouteFailureScope(); }

    public static void note(Reason reason) {
        var scope = ACTIVE.get();
        if (scope != null && reason.ordinal() > scope.reason.ordinal()) scope.reason = reason;
    }

    public static Reason reason(ProfileConflict conflict) {
        var scope = ACTIVE.get();
        return scope != null && scope.reason != Reason.NONE ? scope.reason
                : conflict == null ? Reason.SEARCH_EXHAUSTED : Reason.NO_FEASIBLE;
    }

    /** 取消和致命故障继续抛出，普通 I/O 缺输入与已证明的剖面互斥分别交接。 */
    public static Reason classify(Throwable failure) {
        TaskFailures.rethrowIfCancelledOrFatal(failure);
        var cause = TaskFailures.unwrap(failure);
        if (cause instanceof TimeoutException || cause instanceof RoadPlanningTimeoutException) return Reason.DEADLINE;
        if (cause instanceof RoadInputUnavailableException || cause instanceof IOException || cause instanceof UncheckedIOException)
            return Reason.MISSING_INPUT;
        return cause instanceof ProfileConflict.Rejected ? Reason.NO_FEASIBLE : Reason.ERROR;
    }

    @Override public void close() {
        if (previous == null) ACTIVE.remove();
        else ACTIVE.set(previous);
    }
}
