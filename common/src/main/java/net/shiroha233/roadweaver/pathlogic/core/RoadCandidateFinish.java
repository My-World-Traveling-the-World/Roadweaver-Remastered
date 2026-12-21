/* 文件职责：保存一条道路候选的终态和异常摘要，供全链路日志输出。 */
package net.shiroha233.roadweaver.pathlogic.core;

import net.shiroha233.roadweaver.util.RoadFlowDiagnostics;

/** 汇总候选的空结果原因，不改变道路候选的接受条件。 */
final class RoadCandidateFinish {
    private String outcome = "not_accepted";
    private String failure = "";

    <T> T reject(String reason) {
        outcome = reason;
        return null;
    }

    void accept() {
        outcome = "accepted";
    }

    void fail(Throwable cause, boolean diagnosticsEnabled) {
        outcome = cause instanceof java.util.concurrent.CancellationException ? "cancelled" : "exception";
        if (diagnosticsEnabled) {
            failure = cause.getClass().getSimpleName() + ":" + String.valueOf(cause.getMessage());
        }
    }

    String failureField() {
        return failure.isEmpty() ? "" : " failure=" + failure;
    }

    void log(boolean enabled, String scope, String stage, long durationMicros) {
        if (enabled) {
            RoadFlowDiagnostics.log("candidate.finish", scope,
                    "outcome=" + outcome + " last_stage=" + stage + failureField()
                            + " duration_us=" + durationMicros);
        }
    }
}
