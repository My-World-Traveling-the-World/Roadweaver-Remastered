/* 文件职责：统计开局整网道路从入队到首块施工、队列排空的耗时。 */
package net.shiroha233.roadweaver.generation;

import java.util.Set;

/** 开局道路可能分批发布，因此始终使用最近的完整快照统计规模。 */
final class InitialRoadCoverageTiming {
    private long queuedAtNanos;
    private long firstPlacedAtNanos;
    private int roads;
    private int chunks;
    private volatile Set<Long> awaitingFirst = Set.of();

    synchronized void includeSnapshot(int roadCount, Set<Long> chunkKeys, long nowNanos) {
        if (queuedAtNanos == 0L) queuedAtNanos = nowNanos;
        roads = roadCount;
        chunks = chunkKeys.size();
        if (firstPlacedAtNanos == 0L) awaitingFirst = chunkKeys;
    }

    /** 世界生成和补建可能同时结案。首个整网回执返回入队后毫秒数，其余返回 -1。 */
    synchronized long recordFirstPlacement(long chunkKey, long nowNanos) {
        if (nowNanos < queuedAtNanos || !awaitingFirst.contains(chunkKey)) return -1L;
        awaitingFirst = Set.of();
        firstPlacedAtNanos = nowNanos;
        return firstChunkMillis();
    }

    boolean waitingForPavement() {
        return !awaitingFirst.isEmpty();
    }

    boolean awaiting(long chunkKey) {
        var pending = awaitingFirst;
        return !pending.isEmpty() && pending.contains(chunkKey);
    }

    boolean active() {
        return queuedAtNanos != 0L;
    }

    synchronized long firstChunkMillis() {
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

    synchronized void reset() {
        awaitingFirst = Set.of();
        queuedAtNanos = 0L;
        firstPlacedAtNanos = 0L;
        roads = 0;
        chunks = 0;
    }

    private static long elapsedMillis(long startNanos, long endNanos) {
        return Math.max(0L, (endNanos - startNanos) / 1_000_000L);
    }
}
