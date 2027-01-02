/* 文件职责：按世界会话缓存不可变道路区块计划，隔离持久化与世界生成热路径。 */
package net.shiroha233.roadweaver.worldgen.road;

import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.pathlogic.construction.BuildFrame;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.util.RoadFlowDiagnostics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * 世界生成计划的会话入口。磁盘存储只在首次编译计划时被访问，计划本身不可变。
 */
public final class RoadWorldgenPlanCache {
    private static final int QUERY_MARGIN_BLOCKS = 32;
    private static final int INVALIDATION_RADIUS_CHUNKS =
            (QUERY_MARGIN_BLOCKS + 15) / 16;
    /** 有内容计划的 LRU 上限(与旧版一致)。 */
    private static final int MAX_PLANS_PER_LEVEL = 4096;
    /** T-20B:空计划(擦边/无道路)单独预算,远大于有内容计划,避免 Chunky
    * 海量擦边 chunk 把真正需要施工的计划挤出缓存。 */
    private static final int MAX_EMPTY_PLANS_PER_LEVEL = 16384;
    private static final long FAILURE_RETRY_NANOS = 5_000_000_000L;
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final ConcurrentHashMap<ServerLevel, Session> SESSIONS = new ConcurrentHashMap<>();

    private RoadWorldgenPlanCache() {
    }

    public static RoadChunkPlan get(ServerLevel level, ChunkPos chunkPos, ModConfig config) {
        if (level == null || chunkPos == null || !Level.OVERWORLD.equals(level.dimension())
                || config == null || !config.roadAppearance().roadsEnabled()) {
            return RoadChunkPlan.unavailable(chunkPos == null ? new ChunkPos(0, 0) : chunkPos,
                    config == null ? 4 : config.roadAppearance().roadClearHeight(), 0L, RoadChunkPlan.Outcome.DISABLED);
        }
        PlanConfig planConfig = PlanConfig.from(config);
        Session session = session(level);
        return session.get(level, chunkPos, planConfig);
    }

    /** 后台缺口提交只刷新仍然打开的会话，关闭后的旧任务不能重新创建计划缓存。 */
    static RoadChunkPlan refreshExisting(ServerLevel level, ChunkPos chunkPos, ModConfig config) {
        var session = SESSIONS.get(level);
        if (session == null) throw new RoadChunkPlan.Deferred();
        var plan = session.get(level, chunkPos, PlanConfig.from(config));
        if (SESSIONS.get(level) != session) throw new RoadChunkPlan.Deferred();
        prepareInputs(plan, config);
        return plan;
    }

    /** 已加载回填只消费准备好的计划，冷编译交后台，沿用原队列在后续刻重试。 */
    public static RoadChunkPlan prepared(ServerLevel level, ChunkPos chunk, ModConfig config) {
        if (level == null || chunk == null || !Level.OVERWORLD.equals(level.dimension())
                || config == null || !config.roadAppearance().roadsEnabled()) return get(level, chunk, config);
        var session = session(level);
        return session.prepared(chunk, PlanConfig.from(config),
                (pos, settings, revision) -> compile(level, pos, settings, revision, session.geometry),
                System::nanoTime, () -> SESSIONS.get(level) == session, plan -> prepareInputs(plan, config));
    }

    /** 开局与旧档恢复可提前初始化安全施工类，仍不访问或生成世界区块。 */
    public static void prewarmClasses(ServerLevel level) {
        if (level == null || !Level.OVERWORLD.equals(level.dimension())) return;
        var session = session(level);
        session.prewarm.request(null, () -> SESSIONS.get(level) == session, session.prewarm::prepareClasses);
    }

    /** 只给近期候选提交有界预备，排队上限之外的键仍由原施工待办轮询。 */
    public static void prewarm(ServerLevel level, Collection<Long> chunks, ModConfig config) {
        if (level == null || chunks == null || !Level.OVERWORLD.equals(level.dimension()) || config == null
                || !config.roadAppearance().roadsEnabled()) return;
        var nearby = chunks.size() <= 1 ? chunks
                : RoadConstructionPrewarm.nearest(chunks, new ChunkPos(level.getSharedSpawnPos()));
        for (long key : nearby) {
            prepared(level, new ChunkPos(key), config);
        }
    }

    static void prepareInputs(RoadChunkPlan plan, ModConfig config) {
        for (var slice : plan.slices()) {
            var road = slice.road();
            var frame = BuildFrame.of(slice.fingerprint(), road.roadSegmentList(), road.spans(), config);
            ConstructionSpanMasks.of(road, config.bridgeRampSegments());
            if (road.targetY().size() == road.roadSegmentList().size()) {
                RoadSliceConstruction.prepareGeometry(road, frame, config);
            }
        }
    }

    public static void invalidate(ServerLevel level) {
        if (level == null) return;
        Session session = SESSIONS.get(level);
        if (session != null) session.invalidate();
    }

    public static void invalidate(ServerLevel level, Collection<Long> chunkKeys) {
        if (level == null || chunkKeys == null || chunkKeys.isEmpty()) return;
        Session session = SESSIONS.get(level);
        if (session != null) session.invalidate(chunkKeys);
    }

    public static void clear(ServerLevel level) {
        if (level == null) return;
        var session = SESSIONS.remove(level);
        if (session != null) session.prewarm.close();
    }

    public static void clearAll() {
        SESSIONS.values().forEach(session -> session.prewarm.close());
        SESSIONS.clear();
    }

    /** 诊断线程只读取各主世界的已发布计数，不进缓存锁或触发区块加载。 */
    public static long estimatedHeapBytes() {
        long total = 0;
        for (var session : SESSIONS.values()) total += session.estimatedHeapBytes();
        return total;
    }

    /** 远景只能读取当前版本缓存，不能因查询触发磁盘加载或区块计划编译。 */
    public static RoadChunkPlan peek(ServerLevel level,ChunkPos pos,ModConfig config) {
        var session=SESSIONS.get(level);
        return session==null?null:session.peek(pos,PlanConfig.from(config));
    }

    private static Session session(ServerLevel level) {
        return SESSIONS.computeIfAbsent(level, ignored -> new Session());
    }

    private static RoadChunkPlan compile(ServerLevel level, ChunkPos chunkPos,
                                         PlanConfig config, long revision, RoadChunkIntersection.GeometryCache geometry) {
        long startedAt = System.nanoTime();
        RoadChunkPlan result = compileSafely(chunkPos, config.clearHeight(), revision, () -> {
            var snapshot = RoadShardStorage.constructionSnapshot(level);
            if (snapshot == null) {
                // 只读降级允许地图查看部分道路。施工计划不可据此写地形或把区块标空。
                return RoadChunkPlan.unavailable(chunkPos, config.clearHeight(), revision,
                        RoadChunkPlan.Outcome.RETRYABLE_FAILURE);
            }
            return compile(chunkPos, config, revision, new RoadChunkPlanCompiler.Query(
                    snapshot::queryRect, chunk -> snapshot.queryChunk(chunk.x, chunk.z), fingerprint -> {
                        var entry = snapshot.entries().get(fingerprint);
                        return entry == null ? null : new RoadChunkSlice.Source(entry.road(), entry.constructionVersion());
                    }), geometry);
        });
        if (RoadFlowDiagnostics.enabled()) {
            RoadFlowDiagnostics.log("worldgen.plan.compile",
                    level.dimension().location() + ":" + chunkPos.x + "," + chunkPos.z,
                    "outcome=" + result.outcome() + " slices=" + result.slices().size()
                            + " revision=" + revision
                            + " duration_us=" + (System.nanoTime() - startedAt) / 1_000L);
        }
        return result;
    }

    // 离线与生产执行同一编译正文，只有真正读取世界的两处调用允许注入。
    static RoadChunkPlan compile(ChunkPos chunkPos, PlanConfig config, long revision, RoadChunkPlanCompiler.Query query) {
        return compile(chunkPos, config, revision, query, null);
    }

    static RoadChunkPlan compile(ChunkPos chunkPos, PlanConfig config, long revision, RoadChunkPlanCompiler.Query query,
                                 RoadChunkIntersection.GeometryCache geometry) {
        int minX = chunkPos.getMinBlockX() - QUERY_MARGIN_BLOCKS;
        int minZ = chunkPos.getMinBlockZ() - QUERY_MARGIN_BLOCKS;
        int maxX = chunkPos.getMaxBlockX() + QUERY_MARGIN_BLOCKS;
        int maxZ = chunkPos.getMaxBlockZ() + QUERY_MARGIN_BLOCKS;
        return compileSafely(chunkPos, config.clearHeight(), revision, () -> {
            var roads = query.rectangle().read(minX, minZ, maxX, maxZ);
            RoadChunkPlan plan = RoadChunkPlanCompiler.compile(chunkPos, roads,
                    !config.bridgeEnabled(), config.clearHeight(), revision, geometry,
                    RoadChunkPlanCompiler.PHYSICAL_NORMALIZER, query.source());
            // 大矩形协调为空而本区块仍有道路分片时，按本区块精确分片重编译，防止附近主路的共用归属误抑制实际施工。

            if (plan.slices().isEmpty()) {
                var shardRoads = query.chunk().apply(chunkPos);
                if (shardRoads != null && !shardRoads.isEmpty()) {
                    RoadChunkPlan shardPlan = RoadChunkPlanCompiler.compile(chunkPos, shardRoads,
                            !config.bridgeEnabled(), config.clearHeight(), revision, geometry,
                            RoadChunkPlanCompiler.PHYSICAL_NORMALIZER, query.source());
                    if (!shardPlan.slices().isEmpty()) {
                        plan = shardPlan;
                    }
                }
            }
            if (LOGGER.isDebugEnabled() && roads != null && !roads.isEmpty()) {
                RoadDensityStamp stamp = plan.densityStamp();
                int carveColumns = 0;
                if (stamp != null) {
                    for (int z = 0; z < 16; z++) {
                        for (int x = 0; x < 16; x++) {
                            if (stamp.carveLateral(x, z) > 0.0F) carveColumns++;
                        }
                    }
                }
                LOGGER.debug("【区块世界生成计划编译结果】 RoadWeaver worldgen plan chunk={},{} roads={} slices={} revision={}",
                        chunkPos.x, chunkPos.z, roads.size(), plan.slices().size(), revision);
                if (!plan.slices().isEmpty() && carveColumns == 0) {
                    // 桥、隧道、共用段和缺口可使密度开挖为零，逐站施工仍可有铺面。
                    LOGGER.debug("【区块无需地形雕刻，桥隧及其他跨度仍按站点施工】 RoadWeaver chunk={},{} has {} slice(s) but 0 carve column(s); "
                                    + "expected when all stations are tunnel/bridge/reuse/gap spans, "
                                    + "paving is station-based and unaffected",
                            chunkPos.x, chunkPos.z, plan.slices().size());
                }
            }
            return plan;
        });
    }

    static RoadChunkPlan compileSafely(ChunkPos chunk, int height, long revision, Supplier<RoadChunkPlan> compile) {
        try { return compile.get(); }
        catch (RuntimeException failure) {
            LOGGER.warn("【道路区块计划编译失败，保留重试资格】 chunk={}", chunk, failure);
            return RoadChunkPlan.unavailable(chunk, height, revision, RoadChunkPlan.Outcome.RETRYABLE_FAILURE);
        }
    }

    @FunctionalInterface
    interface Compiler { RoadChunkPlan compile(ChunkPos chunk, PlanConfig config, long revision); }

    static final class Session {
        private final RoadConstructionPrewarm prewarm;
        Session() { this(new RoadConstructionPrewarm()); }
        Session(RoadConstructionPrewarm prewarm) { this.prewarm = prewarm; }
        private final Object cacheLock = new Object();
        private final ChunkPlanVersions versions = new ChunkPlanVersions();
        // 相邻区块可复用同一组冻结道路的归属与跨度，版本凭据、局部切片及地形密度按块生成。
        private final RoadChunkIntersection.GeometryCache geometry = new RoadChunkIntersection.GeometryCache();
        // 配置或版本不同的编译不能互相等候；表项只活到真实编译退出，不保留历史。
        private final Map<ChunkPlanFlight.Key, ChunkPlanFlight> flights = new java.util.HashMap<>();
        /**
         * T-20B:access-order LRU。旧实现是 ConcurrentHashMap + trimIfNeeded()
         * 任意驱逐 —— Chunky 海量生成区块把缓存顶过上限后,玩家周边热点计划被
         * 随机挤出,同一 (chunk,road) 反复全量重编译(日志实证单组合 106 次)。
         * 空计划与有内容计划分表独立预算,热条目只按最久未用顺序驱逐。
         */
        private final LinkedHashMap<Long, CachedPlan> nonEmptyPlans = plans(256, MAX_PLANS_PER_LEVEL);
        private final LinkedHashMap<Long, CachedPlan> emptyPlans = plans(256, MAX_EMPTY_PLANS_PER_LEVEL);
        // 故障只在独立的短期表退避，不污染正常空计划；大量坏块也有容量上限。
        private final LinkedHashMap<Long, CachedPlan> failures = plans(64, 1024);
        // 只在 cacheLock 内改动，锁外诊断可以看到更新前或更新后的计数。
        private volatile long cachedBytes;

        long estimatedHeapBytes() {
            return cachedBytes;
        }

        private LinkedHashMap<Long, CachedPlan> plans(int initialCapacity, int capacity) {
            return new LinkedHashMap<>(initialCapacity, 0.75F, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Long, CachedPlan> eldest) {
                    if (size() <= capacity) return false;
                    cachedBytes -= eldest.getValue().estimatedHeapBytes();
                    versions.evicted(eldest.getKey());
                    return true;
                }
            };
        }

        RoadChunkPlan get(ServerLevel level, ChunkPos chunkPos, PlanConfig requested) {
            return get(chunkPos, requested, (chunk, config, revision) -> compile(level, chunk, config, revision, geometry),
                    System::nanoTime);
        }

        RoadChunkPlan prepared(ChunkPos pos, PlanConfig config, Compiler compiler, LongSupplier clock,
                BooleanSupplier current, Consumer<RoadChunkPlan> prepare) {
            synchronized (cacheLock) {
                var cached = lookup(pos.toLong());
                if (cached != null && cached.matches(config, versions.revision(pos.toLong()), clock.getAsLong())
                        && !prewarm.pending(pos)) return cached.plan();
            }
            prewarm.request(pos, current, () -> {
                var plan = get(pos, config, compiler, clock);
                if (current.getAsBoolean() && plan.isAvailable()) prepare.accept(plan);
            });
            return null;
        }

        RoadChunkPlan get(ChunkPos chunkPos, PlanConfig requested, Compiler compiler, LongSupplier clock) {
            long key = chunkPos.toLong();
            while (true) {
                ChunkPlanVersions.Claim claim;
                long compileRevision;
                ChunkPlanFlight.Key flightKey;
                ChunkPlanFlight flight;
                boolean owner;
                synchronized (cacheLock) {
                    CachedPlan cached = lookup(key);
                    if (cached != null && cached.matches(requested, versions.revision(key), clock.getAsLong()))
                        return cached.plan();
                    compileRevision = versions.revision(key);
                    flightKey = new ChunkPlanFlight.Key(key, requested, compileRevision);
                    flight = flights.get(flightKey);
                    owner = flight == null;
                    if (owner) {
                        flight = new ChunkPlanFlight();
                        flights.put(flightKey, flight);
                        claim = versions.acquire(key);
                    } else {
                        claim = null;
                        flight.waiters++;
                    }
                }
                if (!owner) {
                    try { flight.await(); }
                    finally { synchronized (cacheLock) { flight.waiters--; } }
                    // 等待期间可能失效或换配置，醒来必须重新核验，不能直接消费旧结果。
                    continue;
                }
                Throwable failure = null;
                try {
                    if (Thread.currentThread().isInterrupted()) throw new RoadChunkPlan.Deferred();
                    // 不同键仍在锁外并行，同键仅拥有者取证和编译。
                    RoadChunkPlan compiled = compiler.compile(chunkPos, requested, compileRevision);
                    synchronized (cacheLock) {
                        if (Thread.currentThread().isInterrupted()) throw new RoadChunkPlan.Deferred();
                        if (claim.revision != compileRevision) continue;
                        // 失效与发布同锁，避免“检查版本后、put 前”出现过期结果发布缝隙。
                        store(key, requested, compiled, clock.getAsLong());
                        return compiled;
                    }
                } catch (RuntimeException | Error error) {
                    failure = error;
                    throw error;
                } finally {
                    synchronized (cacheLock) {
                        flights.remove(flightKey, flight);
                        versions.release(key, claim);
                    }
                    // 完成通知放在锁外，避免等待链/外部回调进入会话时产生锁环。
                    if (failure == null) flight.completed.complete(null);
                    else flight.completed.completeExceptionally(failure);
                }
            }
        }

        private CachedPlan lookup(long key) {
            synchronized (cacheLock) {
                CachedPlan plan = nonEmptyPlans.get(key);
                if (plan == null) plan = emptyPlans.get(key);
                return plan != null ? plan : failures.get(key);
            }
        }

        RoadChunkPlan peek(ChunkPos pos,PlanConfig requested) {
            synchronized(cacheLock) {
                var cached=lookup(pos.toLong());
                return cached!=null&&cached.plan().isAvailable()
                        &&cached.matches(requested,versions.revision(pos.toLong()),System.nanoTime())?cached.plan():null;
            }
        }

        private void store(long key, PlanConfig requested, RoadChunkPlan compiled, long now) {
            CachedPlan cached = new CachedPlan(requested, compiled, now + FAILURE_RETRY_NANOS);
            synchronized (cacheLock) {
                removeCached(key);
                versions.retained(key);
                cachedBytes += cached.estimatedHeapBytes();
                if (!compiled.isAvailable()) {
                    failures.put(key, cached);
                    return;
                }
                var plans = compiled.slices().isEmpty() ? emptyPlans : nonEmptyPlans;
                plans.put(key, cached);
            }
        }

        void invalidate() {
            synchronized (cacheLock) {
                geometry.latest = null;
                nonEmptyPlans.clear();
                emptyPlans.clear();
                failures.clear();
                cachedBytes = 0;
                versions.invalidateAll();
            }
        }

        void invalidate(Collection<Long> chunkKeys) {
            synchronized (cacheLock) {
                long revision = versions.advance();
                // 从未缓存、也没有在途编译的区块无需失效；斜向重叠只更新同一版本一次。
                if (versions.size() == 0) return;
                ChunkPlanNeighborhood.visit(chunkKeys, INVALIDATION_RADIUS_CHUNKS, affected -> {
                    if (!versions.needsInvalidation(affected, revision)) return;
                    removeCached(affected);
                    versions.invalidate(affected, revision);
                });
            }
        }

        private void removeCached(long key) {
            var previous = nonEmptyPlans.remove(key);
            if (previous == null) previous = emptyPlans.remove(key);
            if (previous == null) previous = failures.remove(key);
            if (previous != null) cachedBytes -= previous.estimatedHeapBytes();
            versions.evicted(key);
        }

        int trackedChunks() {
            synchronized (cacheLock) { return versions.size(); }
        }
        int runningCompilations() {
            synchronized (cacheLock) { return flights.size(); }
        }
        int waitingCompilations() {
            synchronized (cacheLock) { return flights.values().stream().mapToInt(f -> f.waiters).sum(); }
        }
    }

    static int invalidationRadiusChunksForTests() {
        return INVALIDATION_RADIUS_CHUNKS;
    }

    private record CachedPlan(PlanConfig config, RoadChunkPlan plan, long retryAt) {
        long estimatedHeapBytes() {
            // 压缩指针下按区块估算计划、密度对象、版本和 LRU 索引。切片只计独有数据。
            long bytes = 320L + plan.densityStamp().estimatedArrayBytes();
            for (var slice : plan.slices()) bytes += slice.estimatedHeapBytes();
            return bytes;
        }

        boolean matches(PlanConfig requested, long revision, long now) {
            return config.equals(requested) && plan.revision() == revision
                    && (plan.isAvailable() || now - retryAt < 0);
        }
    }

    record PlanConfig(int clearHeight, boolean bridgeEnabled) {
        static PlanConfig from(ModConfig config) {
            return new PlanConfig(config.roadAppearance().roadClearHeight(), config.bridgeEnabled());
        }
    }
}
