/* 文件职责：统计开局整网道路从入队到首块施工、队列排空的耗时。 */
package net.shiroha233.roadweaver.generation;

/** 开局道路可能分批发布，因此始终使用最近的完整快照统计规模。 */
final class InitialRoadCoverageTiming {
    private long queuedAtNanos;
    private long firstPlacedAtNanos;
    private int roads;
    private int chunks;

    void includeSnapshot(int roadCount, int chunkCount, long nowNanos) {
        if (queuedAtNanos == 0L) queuedAtNanos = nowNanos;
        roads = roadCount;
        chunks = chunkCount;
    }

    boolean recordFirstPlacement(int placed, long nowNanos) {
        if (placed <= 0 || queuedAtNanos == 0L || firstPlacedAtNanos != 0L) return false;
        firstPlacedAtNanos = nowNanos;
        return true;
    }

    boolean active() {
        return queuedAtNanos != 0L;
    }

    long firstChunkMillis() {
        return firstPlacedAtNanos == 0L ? -1L : elapsedMillis(queuedAtNanos, firstPlacedAtNanos);
    }

    long drainMillis(long nowNanos) {
        return elapsedMillis(queuedAtNanos, nowNanos);
    }

    int roads() {
        return roads;
    }

    int chunks() {
        return chunks;
    }

    void reset() {
        queuedAtNanos = 0L;
        firstPlacedAtNanos = 0L;
        roads = 0;
        chunks = 0;
    }

    private static long elapsedMillis(long startNanos, long endNanos) {
        return Math.max(0L, (endNanos - startNanos) / 1_000_000L);
    }
}
