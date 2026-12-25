/* 文件职责：一条路的同步终验与恢复复用天然噪声列，离开会话即释放。 */
package net.shiroha233.roadweaver.pathlogic.bridge;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.NoiseColumn;
import net.shiroha233.roadweaver.core.model.CoordKeys;
import org.slf4j.LoggerFactory;

/** 只缓存生成器原始列，实时方块、河流水位及精采授权仍由每轮上下文重新读取。 */
public final class OriginalColumnReadScope implements AutoCloseable {
    private static final ThreadLocal<OriginalColumnReadScope> ACTIVE = new ThreadLocal<>();
    private final OriginalColumnReadScope previous;
    private final ServerLevel level;
    private final BridgeConstructionWater.OriginalColumns source;
    private final Long2ObjectOpenHashMap<NoiseColumn> columns = new Long2ObjectOpenHashMap<>();
    private long requests;
    private long computations;
    private long computeNanos;
    private boolean closed;

    private OriginalColumnReadScope(ServerLevel level, BridgeConstructionWater.OriginalColumns source) {
        this.previous = ACTIVE.get();
        this.level = level;
        this.source = source;
        ACTIVE.set(this);
    }

    public static OriginalColumnReadScope open(ServerLevel level) {
        return open(level, BridgeConstructionWater.originalColumns(level));
    }

    static OriginalColumnReadScope open(ServerLevel level, BridgeConstructionWater.OriginalColumns source) {
        return new OriginalColumnReadScope(level, source);
    }

    static BridgeConstructionWater.OriginalColumns current(ServerLevel level) {
        var scope = ACTIVE.get();
        return scope != null && scope.level == level ? scope::get : null;
    }

    private NoiseColumn get(int x, int z) {
        if (closed) throw new IllegalStateException("原始列会话已结束");
        requests++;
        long key = CoordKeys.blockXz(x, z);
        var column = columns.get(key);
        if (column != null) return column;
        long started = System.nanoTime();
        computations++;
        try {
            column = java.util.Objects.requireNonNull(source.get(x, z), "原始列不可为空");
            columns.put(key, column);
            return column;
        } finally {
            computeNanos += System.nanoTime() - started;
        }
    }

    long requests() { return requests; }
    int uniqueColumns() { return columns.size(); }

    @Override public void close() {
        if (closed) return;
        if (ACTIVE.get() != this) throw new IllegalStateException("原始列会话退出顺序错误");
        closed = true;
        if (previous == null) ACTIVE.remove();
        else ACTIVE.set(previous);
        LoggerFactory.getLogger("roadweaver").info(
                "【终验天然列复用】 [ROAD-ORIGINAL-COLUMNS] requests={} unique={} hits={} computations={} failed={} computeMs={} thread={}",
                requests, columns.size(), requests - computations, computations, computations - columns.size(), computeNanos / 1_000_000L,
                Thread.currentThread().getName());
        columns.clear();
    }
}
