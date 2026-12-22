/* 文件职责：合并延迟施工冷却期间的真实跳过刻数，避免逐刻输出诊断。 */
package net.shiroha233.roadweaver.generation;

import net.shiroha233.roadweaver.util.RoadFlowDiagnostics;

import java.util.function.Consumer;

/** 仅观察已有退避决策，不扫描世界，也不改变退避长度或续跑预算。 */
final class DeferredConstructionCooldownTiming {
    private static final int REPORT_INTERVAL_TICKS = 100;
    private final String scope;
    private final Consumer<Event> listener;
    private final boolean enabled;
    private String reason;
    private int windows;
    private int scheduledTicks;
    private int observedTicks;
    private int skippedTicks;
    private int resumeAttemptTicks;
    private int skippedWithoutResumeTicks;
    private int waitingProbes;
    private int pendingAtStart;

    DeferredConstructionCooldownTiming(String scope) {
        this(scope, null);
    }

    DeferredConstructionCooldownTiming(String scope, Consumer<Event> listener) {
        this.scope = scope;
        this.listener = listener;
        this.enabled = listener != null || RoadFlowDiagnostics.enabled();
    }

    synchronized void begin(String nextReason, int ticks, int pending, int waiting) {
        if (!enabled) return;
        if (ticks <= 0 || pending == 0) {
            flush(pending == 0 ? "queue-drained" : "drain-resumed", pending);
            return;
        }
        if (reason != null && !reason.equals(nextReason)) flush("reason-changed", pending);
        if (reason == null) {
            reason = nextReason;
            pendingAtStart = pending;
        }
        windows++;
        scheduledTicks += ticks;
        waitingProbes += waiting;
    }

    /** 续跑调用单独计数，是否成功落块沿用回填日志；只有冷却跳过选块才增加 skippedTicks。 */
    synchronized void tick(boolean skippedNewBatch, boolean resumedSlice, int pending) {
        if (!enabled || reason == null) return;
        observedTicks++;
        if (skippedNewBatch) skippedTicks++;
        if (resumedSlice) resumeAttemptTicks++;
        if (skippedNewBatch && !resumedSlice) skippedWithoutResumeTicks++;
        if (observedTicks >= REPORT_INTERVAL_TICKS) {
            String continuingReason = reason;
            flush("interval", pending);
            reason = continuingReason;
            pendingAtStart = pending;
        }
    }

    synchronized void flush(String end, int pending) {
        if (!enabled || reason == null) return;
        // 排空发生在首个冷却刻之前时，不把配置的九刻当成实际等待。
        if (observedTicks > 0) {
            var event = new Event(reason, end, new Ticks(windows, scheduledTicks, observedTicks,
                    skippedTicks, resumeAttemptTicks, skippedWithoutResumeTicks), pendingAtStart, pending, waitingProbes);
            if (listener != null) listener.accept(event);
            else RoadFlowDiagnostics.log("deferred-construction-cooldown", scope,
                    "reason=" + reason + " end=" + end + " windows=" + windows
                            + " scheduledTicks=" + scheduledTicks + " observedTicks=" + observedTicks
                            + " skippedNewBatchTicks=" + skippedTicks + " resumeAttemptTicks=" + resumeAttemptTicks
                            + " skippedWithoutResumeTicks=" + skippedWithoutResumeTicks
                            + " pendingStart=" + pendingAtStart + " pending=" + pending
                            + " waitingProbes=" + waitingProbes);
        }
        reason = null;
        windows = scheduledTicks = observedTicks = skippedTicks = resumeAttemptTicks = skippedWithoutResumeTicks = waitingProbes = 0;
    }

    record Ticks(int windows, int scheduled, int observed, int skipped, int resumeAttempts, int skippedWithoutResume) {}
    record Event(String reason, String end, Ticks ticks, int pendingAtStart, int pending, int waitingProbes) {}
}
