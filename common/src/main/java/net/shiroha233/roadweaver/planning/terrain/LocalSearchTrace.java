/* 文件职责：汇总单趟局修的采样、搜索、折返检查和候选验收，定位耗时与拒绝原因。 */
package net.shiroha233.roadweaver.planning.terrain;

import net.minecraft.core.BlockPos;

/** 只在显式开启诊断时按趟创建。热循环仅累加计数和耗时，退出时输出一条汇总。 */
final class LocalSearchTrace {
    static final String PROPERTY = "roadweaver.localSearchDiagnostics";
    String stage = "prepare";
    int requested;
    boolean reused;
    Integer sampledStart, sampledGoal;
    int noMove, reverseEdge, outsideBounds, outsideConflictCircle, missingHeight, wetBlocked, noTunnelLayer;
    int excessiveRise, protectedEdges, obstacleEdges, dominated, deferredDominated, offered;
    int duplicateCandidates, joinRejected;
    long foldNanos;
    private BlockPos firstMissing;
    private int acceptedCandidates, rejectedCandidates;
    private long samplingStartedAt, sampleNanos, searchStartedAt, validationNanos;

    static boolean enabled() {
        return "on".equalsIgnoreCase(System.getProperty(PROPERTY));
    }

    void startSampling() {
        stage = "sample";
        samplingStartedAt = System.nanoTime();
    }

    void endSampling() {
        sampleNanos = System.nanoTime() - samplingStartedAt;
        stage = "prepare";
    }

    void missing(BlockPos column) {
        if (firstMissing == null) firstMissing = column;
    }

    void startSearch() {
        stage = "search";
        searchStartedAt = System.nanoTime();
    }

    void endValidation(long start, boolean accepted) {
        validationNanos += System.nanoTime() - start;
        stage = "search";
        if (accepted) acceptedCandidates++;
        else rejectedCandidates++;
    }

    /** 四段计时互斥，折返检查另列为搜索的子项。嵌套窗口耗时已包含在父窗口验收内。 */
    String summary(long start, long end) {
        long preparedAt = searchStartedAt == 0L ? end : searchStartedAt;
        return "requested=" + requested + " terrain=" + (reused ? "reused" : "sampled")
                + " sampledY=" + sampledStart + "/" + sampledGoal
                + (firstMissing == null ? "" : " firstMissing=" + firstMissing.getX() + "," + firstMissing.getZ())
                + " sampleUs=" + sampleNanos / 1000L
                + " prepareUs=" + (preparedAt - start - sampleNanos) / 1000L
                + " searchUs=" + (end - preparedAt - validationNanos) / 1000L
                + " foldWithinSearchUs=" + foldNanos / 1000L + " validationUs=" + validationNanos / 1000L
                + " noMove=" + noMove + " reverse=" + reverseEdge + " outsideBounds=" + outsideBounds
                + " outsideCircle=" + outsideConflictCircle + " missingHeight=" + missingHeight
                + " wet=" + wetBlocked + " noTunnelLayer=" + noTunnelLayer + " vertical=" + excessiveRise
                + " protected=" + protectedEdges + " obstacle=" + obstacleEdges + " dominated=" + dominated
                + " deferredDominated=" + deferredDominated + " offered=" + offered
                + " joinRejected=" + joinRejected + " duplicate=" + duplicateCandidates
                + " accepted=" + acceptedCandidates + " rejected=" + rejectedCandidates;
    }

}
