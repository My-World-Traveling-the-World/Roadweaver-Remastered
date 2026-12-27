/* 文件职责：逐路复用天然噪声列，开局精修与合路定稿之间只交接有界的原始列。 */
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
    private final Batch batch;
    private long batchHits;
    private final Long2ObjectOpenHashMap<NoiseColumn> columns = new Long2ObjectOpenHashMap<>();
    private long requests;
    private long computations;
    private long computeNanos;
    private long bridgeChecks;
    private long bridgeAirSkips;
    private long bridgeComputations;
    private long bridgeComputeNanos;
    private boolean closed;

    /** 只传递生成器的只读列。长世界按高度缩减留存列数，满额后照常计算，避免同序复验时逐列挤掉待用数据。 */
    public static final class Batch {
        private static final int MAX_STATES = 8 * 1024 * 1024;
        private final int capacity;
        private final Long2ObjectOpenHashMap<NoiseColumn> retained = new Long2ObjectOpenHashMap<>();

        public Batch(int worldHeight) {
            capacity = Math.min(8192, MAX_STATES / Math.max(1, worldHeight));
        }

        synchronized NoiseColumn find(long key) {
            return retained.get(key);
        }

        synchronized void remember(long key, NoiseColumn column) {
            if (retained.size() < capacity) retained.putIfAbsent(key, column);
        }
    }

    OriginalColumnReadScope(ServerLevel level, BridgeConstructionWater.OriginalColumns source, Batch batch) {
        this.previous = ACTIVE.get();
        this.level = level;
        this.source = source;
        this.batch = batch;
        ACTIVE.set(this);
    }

    public static OriginalColumnReadScope open(ServerLevel level) {
        return open(level, (Batch) null);
    }

    public static OriginalColumnReadScope open(ServerLevel level, Batch batch) {
        return new OriginalColumnReadScope(level, BridgeConstructionWater.originalColumns(level), batch);
    }

    static OriginalColumnReadScope open(ServerLevel level, BridgeConstructionWater.OriginalColumns source) {
        return new OriginalColumnReadScope(level, source, null);
    }

    static BridgeConstructionWater.OriginalColumns current(ServerLevel level) {
        var scope = active(level);
        return scope == null ? null : scope::get;
    }

    static OriginalColumnReadScope active(ServerLevel level) {
        var scope = ACTIVE.get();
        return scope != null && scope.level == level ? scope : null;
    }

    void recordBridgeCheck(boolean aboveSurface) {
        bridgeChecks++;
        if (aboveSurface) bridgeAirSkips++;
    }

    /** 只归因本次判水触发的回源，桥隧共列命中仍只记一次。 */
    NoiseColumn bridgeColumn(int x, int z) {
        return get(x, z, true);
    }

    private NoiseColumn get(int x, int z) {
        return get(x, z, false);
    }

    private NoiseColumn get(int x, int z, boolean bridge) {
        if (closed) throw new IllegalStateException("原始列会话已结束");
        requests++;
        long key = CoordKeys.blockXz(x, z);
        var column = columns.get(key);
        if (column != null) return column;
        if (batch != null) {
            column = batch.find(key);
            if (column != null) {
                batchHits++;
                columns.put(key, column);
                return column;
            }
        }
        // 生成器可能耗时很长，各条路只在查表和发布时短暂互斥。
        long started = System.nanoTime();
        computations++;
        try {
            column = java.util.Objects.requireNonNull(source.get(x, z), "原始列不可为空");
            columns.put(key, column);
            if (batch != null) batch.remember(key, column);
            return column;
        } finally {
            long elapsed = System.nanoTime() - started;
            computeNanos += elapsed;
            if (bridge) {
                bridgeComputations++;
                bridgeComputeNanos += elapsed;
            }
        }
    }

    long requests() { return requests; }
    int uniqueColumns() { return columns.size(); }
    long batchHits() { return batchHits; }

    @Override public void close() {
        if (closed) return;
        if (ACTIVE.get() != this) throw new IllegalStateException("原始列会话退出顺序错误");
        closed = true;
        if (previous == null) ACTIVE.remove();
        else ACTIVE.set(previous);
        LoggerFactory.getLogger("roadweaver").info(
                "【终验天然列复用】 [ROAD-ORIGINAL-COLUMNS] requests={} unique={} hits={} computations={} failed={} computeMs={} thread={} batchHits={} "
                        + "bridgeChecks={} bridgeAirSkips={} bridgeComputations={} bridgeComputeMs={} otherComputeMs={}",
                requests, columns.size(), requests - computations, computations,
                computations + batchHits - columns.size(), computeNanos / 1_000_000L,
                Thread.currentThread().getName(), batchHits, bridgeChecks, bridgeAirSkips, bridgeComputations,
                bridgeComputeNanos / 1_000_000L, (computeNanos - bridgeComputeNanos) / 1_000_000L);
        columns.clear();
    }
}
