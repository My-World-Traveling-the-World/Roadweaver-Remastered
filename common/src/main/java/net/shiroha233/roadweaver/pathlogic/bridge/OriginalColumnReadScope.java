/* 文件职责：逐路复用天然噪声列，开局精修与合路定稿之间只交接有界的原始列。 */
package net.shiroha233.roadweaver.pathlogic.bridge;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.HashSet;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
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
    private long batchWaits;
    private long batchWaitNanos;
    private final int worldHeight;
    private final OriginalColumnCache columns;
    private long failures;
    private long requests;
    private long computations;
    private long computeNanos;
    private long bridgeChecks;
    private long bridgeAirSkips;
    private long bridgeComputations;
    private long bridgeComputeNanos;
    private boolean closed;

    /** 只传递生成器的只读列。按裁掉顶部普通空气后的实际槽数和条目数同时限额。 */
    public static final class Batch {
        private static final int BATCH_STATES = 8 * 1024 * 1024;
        private static final int MAX_COLUMNS = 8192;
        private final int worldHeight;
        private int remainingSlots = BATCH_STATES;
        private final Long2ObjectOpenHashMap<OriginalColumnCache.Entry> retained = new Long2ObjectOpenHashMap<>();
        private final Long2ObjectOpenHashMap<CompletableFuture<OriginalColumnCache.Entry>> pending =
                new Long2ObjectOpenHashMap<>();
        private final HashSet<Thread> producers = new HashSet<>();

        public Batch(int worldHeight) {
            this.worldHeight = Math.max(1, worldHeight);
        }

        /** 并行终验遇到同一冷列只回源一次。生成器及等待均在锁外，递归取列不等自己或别的生产者。 */
        private OriginalColumnCache.Entry read(long key, int x, int z, boolean bridge, OriginalColumnReadScope scope) {
            var thread = Thread.currentThread();
            CompletableFuture<OriginalColumnCache.Entry> future;
            while (true) {
                synchronized (this) {
                    var cached = retained.get(key);
                    if (cached != null) {
                        scope.batchHits++;
                        return cached;
                    }
                    if (producers.contains(thread)) {
                        future = null;
                        break;
                    }
                    future = pending.get(key);
                    if (future == null) {
                        future = new CompletableFuture<>();
                        pending.put(key, future);
                        producers.add(thread);
                        break;
                    }
                }
                var shared = scope.await(future);
                if (shared != null) {
                    scope.batchHits++;
                    return shared;
                }
                // 另一条路线取消或回源失败，重新争取一次独立取列的机会。
            }
            if (future == null) return scope.compute(x, z, bridge);
            OriginalColumnCache.Entry loaded = null;
            try {
                loaded = scope.compute(x, z, bridge);
                return loaded;
            } finally {
                synchronized (this) {
                    producers.remove(thread);
                    pending.remove(key);
                    future.complete(loaded);
                    if (loaded != null && retained.size() < MAX_COLUMNS) {
                        int slots = scope.worldHeight == worldHeight ? loaded.slots() : Math.max(worldHeight, loaded.slots());
                        if (slots <= remainingSlots) {
                            retained.put(key, loaded);
                            remainingSlots -= slots;
                        }
                    }
                }
            }
        }
    }

    OriginalColumnReadScope(ServerLevel level, BridgeConstructionWater.OriginalColumns source, Batch batch) {
        this(level, source, batch, level == null ? 384 : level.getHeight());
    }

    OriginalColumnReadScope(ServerLevel level, BridgeConstructionWater.OriginalColumns source, Batch batch, int height) {
        this.previous = ACTIVE.get();
        this.level = level;
        this.source = source;
        this.batch = batch;
        worldHeight = Math.max(1, height);
        columns = new OriginalColumnCache(level == null ? 0 : level.getMinBuildHeight(), worldHeight);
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
        var entry = batch == null ? compute(x, z, bridge) : batch.read(key, x, z, bridge, this);
        columns.remember(key, entry);
        return entry.column();
    }

    private OriginalColumnCache.Entry await(CompletableFuture<OriginalColumnCache.Entry> future) {
        long started = System.nanoTime();
        batchWaits++;
        try {
            return future.get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException("等待同批原始列时任务中断");
        } catch (ExecutionException failure) {
            throw new IllegalStateException("同批原始列交接失败", failure.getCause());
        } finally {
            batchWaitNanos += System.nanoTime() - started;
        }
    }

    private OriginalColumnCache.Entry compute(int x, int z, boolean bridge) {
        long started = System.nanoTime();
        computations++;
        try {
            var column = java.util.Objects.requireNonNull(source.get(x, z), "原始列不可为空");
            return columns.compact(column);
        } catch (RuntimeException | Error failure) {
            failures++;
            throw failure;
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
    int uniqueColumns() { return columns.uniqueColumns(); }
    int retainedColumns() { return columns.retainedColumns(); }
    long evictions() { return columns.evictions(); }
    long batchHits() { return batchHits; }

    @Override public void close() {
        if (closed) return;
        if (ACTIVE.get() != this) throw new IllegalStateException("原始列会话退出顺序错误");
        closed = true;
        if (previous == null) ACTIVE.remove();
        else ACTIVE.set(previous);
        LoggerFactory.getLogger("roadweaver").info(
                "【终验天然列复用】 [ROAD-ORIGINAL-COLUMNS] requests={} unique={} hits={} computations={} failed={} computeMs={} thread={} batchHits={} "
                        + "bridgeChecks={} bridgeAirSkips={} bridgeComputations={} bridgeComputeMs={} otherComputeMs={} "
                        + "worldHeight={} peakColumns={} peakStateSlots={} evictions={} batchWaits={} batchWaitMs={}",
                requests, uniqueColumns(), requests - computations, computations,
                failures, computeNanos / 1_000_000L,
                Thread.currentThread().getName(), batchHits, bridgeChecks, bridgeAirSkips, bridgeComputations,
                bridgeComputeNanos / 1_000_000L, (computeNanos - bridgeComputeNanos) / 1_000_000L,
                worldHeight, retainedColumns(), columns.peakSlots(), evictions(), batchWaits, batchWaitNanos / 1_000_000L);
        columns.clear();
    }
}
