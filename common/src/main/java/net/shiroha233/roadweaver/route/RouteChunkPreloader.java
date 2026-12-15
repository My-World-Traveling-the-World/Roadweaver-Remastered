/* 文件职责：按手绘路线登记预加载请求，分批申请区块票据并在服务端逐刻推进施工。 */
package net.shiroha233.roadweaver.route;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.shiroha233.roadweaver.generation.LoadedChunkRoadBackfill;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 服务端手绘路线的提交、预加载和施工调度。 */
public final class RouteChunkPreloader {

    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");

    /** 单批最多持有 32 个区块请求，跨刻等待时仍受此上限约束。 */
    private static final int BATCH_SIZE = 32;
    /** 单块允许的尝试总次数，含首次请求。 */
    private static final int MAX_CHUNK_ATTEMPTS = 3;

    private RouteChunkPreloader() {
    }

    /** 同一手绘路线可拆成多条连接，按世界和路线标记完成或停止，防止晚到的分段回调重复启动。 */
    private static final java.util.Map<ServerLevel, java.util.Set<java.util.UUID>> PRELOADED =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    private static java.util.Set<java.util.UUID> preloaded(ServerLevel level) {
        return PRELOADED.computeIfAbsent(level,
                k -> java.util.concurrent.ConcurrentHashMap.newKeySet());
    }

    /** 单条待预加载路线的重试状态。 */
    private static final class PendingState {
        /** 本路线已启动的预加载轮数。 */
        int attempts;
        /** 失败后等到此游戏刻才能启动下一轮。 */
        long nextAttemptAt;
        /** 从入队时刻起计算等待连接登记的期限。 */
        final long enqueuedAt;

        PendingState(long now) {
            this.enqueuedAt = now;
            this.nextAttemptAt = now;
        }
    }

    /** 待预加载路线：level → (routeId → 状态)。 */
    private static final java.util.Map<ServerLevel, java.util.Map<java.util.UUID, PendingState>> PENDING =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /** 入队超过 200 个游戏刻仍未登记连接时，在下一次待办扫描中移除。 */
    private static final long REGISTRATION_GRACE_TICKS = 200L;
    /** 整条路线重试前等待 100 个游戏刻。 */
    private static final long RETRY_COOLDOWN_TICKS = 100L;
    /** 主动预加载耗尽尝试次数后，剩余区块交给被动回填。 */
    private static final int MAX_PRELOAD_ATTEMPTS = 3;

    /** 没有活动路线时，每十个游戏刻检查一次待办连接是否结算，减少对整条路线的重复扫描。 */
    private static final long DRAIN_INTERVAL_TICKS = 10L;

    /** 每个 level 下一次允许检测的游戏刻（节流用）。 */
    private static final java.util.Map<ServerLevel, Long> NEXT_DRAIN =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    private static java.util.Map<java.util.UUID, PendingState> pending(ServerLevel level) {
        return PENDING.computeIfAbsent(level,
                k -> new java.util.concurrent.ConcurrentHashMap<>());
    }

    /**
     * 提交或读档时只登记意图，等连接结算后再按施工台账筛选区块，以免把尚未生成的道路跳过。
     * 同一路线重复登记时保留已用次数和冷却时间。
     */
    public static void enqueuePending(ServerLevel level, java.util.UUID routeId) {
        if (level == null || routeId == null || !level.getServer().isRunning()) {
            return;
        }
        pending(level).computeIfAbsent(routeId, k -> new PendingState(level.getGameTime()));
    }

    /** 当前待办数量（供诊断 / 测试）。 */
    public static int pendingCount(ServerLevel level) {
        if (level == null) {
            return 0;
        }
        java.util.Map<java.util.UUID, PendingState> map = PENDING.get(level);
        return map == null ? 0 : map.size();
    }

    /** 清掉某条路线的待办（玩家取消 / 重新提交时用）。 */
    public static void forgetPending(ServerLevel level, java.util.UUID routeId) {
        if (level == null || routeId == null) {
            return;
        }
        java.util.Map<java.util.UUID, PendingState> map = PENDING.get(level);
        if (map != null) {
            map.remove(routeId);
        }
        // 删除、重提都撤销旧任务，等同 UUID 的新任务会另建状态。
        ActivePreload active = ACTIVE.get(level);
        if (active != null && routeId.equals(active.route().id())) {
            finish(level, active, true, true, false);
        }
        RoutePreloadStatus.forget(level, routeId);
    }

    /**
     * 每 tick 推进至多一条正在加载的路线。仅待办的连接结算检测沿用 10 tick 节流，
     * 因为已发请求的票据、取消和施工不该跟着低频状态扫描等。
     */
    public static int drainPending(ServerLevel level, boolean dimensionPaused) {
        if (level == null) return 0;
        if (dimensionPaused) {
            pauseActive(level);
            return 0;
        }
        ActivePreload active = ACTIVE.get(level);
        if (active != null) {
            // UUID 在重新提交时可复用，因此还要核对实际登记的路线对象。
            boolean obsolete = active.route() != RouteBuildRegistry.getRoute(level, active.route().id());
            if (obsolete || RoutePreloadStatus.isStopRequested(level, active.route().id())) {
                finish(level, active, true, obsolete, true);
            } else {
                advance(level, active);
            }
            return 0;
        }

        Map<UUID, PendingState> map = PENDING.get(level);
        if (map == null || map.isEmpty()) return 0;
        long now = level.getGameTime();
        Long next = NEXT_DRAIN.get(level);
        if (next != null && now < next) return 0;
        NEXT_DRAIN.put(level, now + DRAIN_INTERVAL_TICKS);

        for (var entry : map.entrySet()) {
            UUID routeId = entry.getKey();
            PendingState state = entry.getValue();
            if (preloaded(level).contains(routeId)) {
                map.remove(routeId, state);
                continue;
            }
            PlayerRoute route = RouteBuildRegistry.getRoute(level, routeId);
            if (route == null) {
                map.remove(routeId, state);
                continue;
            }
            if (now < state.nextAttemptAt) continue;
            if (RoutePreloadStatus.isStopRequested(level, routeId)) {
                // 等待连接生成期间的停止也应生效，后续完成回调不能重新拉起。
                preloaded(level).add(routeId);
                map.remove(routeId, state);
                RoutePreloadStatus.clearStop(level, routeId);
                continue;
            }
            var progress = RouteBuildProgress.snapshot(level, routeId);
            if (progress.total() == 0) {
                if (now - state.enqueuedAt > REGISTRATION_GRACE_TICKS) {
                    LOGGER.warn("RouteWeaver 预加载待办超出登记宽容期 route={}", routeId);
                    map.remove(routeId, state);
                }
                continue;
            }
            // 连接仍在生成时，区块计划可能为空；提前回填会把将来的道路当成无需施工。
            if (!progress.isSettled()) continue;

            state.attempts++;
            ActivePreload created;
            try {
                // 所有已接纳批次复用注入路径，邻块只为覆盖道路边缘。
                Set<Long> chunks = expandOneRing(RouteBuildRegistry.routeChunks(level, routeId));
                LoadedChunkRoadBackfill.filterSettledChunks(level, chunks);
                if (chunks.isEmpty()) {
                    RouteBuildService.clearSavedPreload(level, routeId);
                    map.remove(routeId, state);
                    continue;
                }
                ChunkPos origin = originChunk(level, route);
                List<Long> ordered = new ArrayList<>(chunks);
                ordered.sort(Comparator.comparingLong(key -> distanceSquared(origin, key)));
                created = new ActivePreload(route, state,
                        new RoutePreloadWork<>(ordered, BATCH_SIZE, MAX_CHUNK_ATTEMPTS),
                        new LoadedChunkRoadBackfill.Preload(), countNotInMemory(level, ordered), System.nanoTime());
                RoutePreloadStatus.begin(level, routeId, ordered.size(), created.notInMemory());
            } catch (RuntimeException failure) {
                retryRoute(level, routeId, state);
                throw failure;
            }
            ACTIVE.put(level, created);
            if (RoutePreloadStatus.isStopRequested(level, routeId)) {
                finish(level, created, true, false, true);
            } else {
                advance(level, created);
            }
            return 1;
        }
        return 0;
    }

    private record ActivePreload(PlayerRoute route, PendingState attempt, RoutePreloadWork<LevelChunk> work,
                                 LoadedChunkRoadBackfill.Preload preload, int notInMemory, long startedAt) {}

    private static final Map<ServerLevel, ActivePreload> ACTIVE =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    public record ChunkRequest(CompletableFuture<?> future, Runnable release) {}

    @FunctionalInterface
    public interface ChunkRequester {
        ChunkRequest request(ServerLevel level, ChunkPos pos);
    }

    private static volatile ChunkRequester chunkRequester = (level, pos) -> {
        throw new IllegalStateException("Nonblocking hand-drawn chunk requester is not installed");
    };

    /** 平台提供非阻塞请求与撤票，普通回填的入口仍然只消费已经加载的区块。 */
    public static void installChunkRequester(ChunkRequester requester) {
        chunkRequester = java.util.Objects.requireNonNull(requester);
    }

    private static void pauseActive(ServerLevel level) {
        ActivePreload active = ACTIVE.get(level);
        if (active == null) return;
        // 主世界无人时仍尊重维度暂停，撤票而不丢掉已持久化的完工进度。
        if (RoutePreloadStatus.isStopRequested(level, active.route().id())) {
            finish(level, active, true, false, true);
        } else {
            active.work().pause();
        }
    }

    private static void advance(ServerLevel level, ActivePreload active) {
        RoutePreloadWork<LevelChunk> work = active.work();
        int processedBefore = work.processed();
        int failuresBefore = work.failures();
        UUID id = active.route().id();
        try {
            work.tick(new WorldAccess(level, id, active.preload()));
        } catch (RuntimeException | Error failure) {
            // 撤票并登记重试后交回道路调度器，统一传播中断、取消和致命错误。
            finish(level, active, false, false, false);
            throw failure;
        }
        if (work.done()) {
            finish(level, active, false, false, work.failures() == 0);
        } else if (processedBefore != work.processed() || failuresBefore != work.failures()) {
            RoutePreloadStatus.update(level, id, work.total(), work.processed(), work.failures(),
                    active.notInMemory(), "加载并铺设中", failedPositions(work));
        }
    }

    private record WorldAccess(ServerLevel level, UUID routeId, LoadedChunkRoadBackfill.Preload preload)
            implements RoutePreloadWork.Access<LevelChunk> {
        @Override
        public RoutePreloadWork.Request request(long key) {
            var request = chunkRequester.request(level, new ChunkPos(key));
            // 停止、暂停、路线换代和 FULL 失效均从这里撤票，旧游标只能随原票据存活。
            return new RoutePreloadWork.Request(request.future(), () -> {
                try { preload.release(key); }
                finally { request.release().run(); }
            });
        }

        @Override
        public LevelChunk loaded(long key) {
            return level.getChunkSource().getChunkNow(ChunkPos.getX(key), ChunkPos.getZ(key));
        }

        @Override
        public Set<Long> place(Map<Long, LevelChunk> ready) {
            // 铺路仍在服务端 tick；只把结案信息还给进度，不以 Future 完成代替施工。
            return LoadedChunkRoadBackfill.placePreloadedChunks(level, ready);
        }

        @Override
        public RoutePreloadWork.Placement placeBatch(Map<Long, LevelChunk> ready) {
            var attempted = new java.util.HashSet<Long>();
            Set<Long> settled = LoadedChunkRoadBackfill.placePreloadedChunks(level, ready, attempted, preload);
            return new RoutePreloadWork.Placement(settled, attempted, preload.pausedKey());
        }

        @Override
        public void failed(long key, RuntimeException failure, boolean finalAttempt) {
            if (finalAttempt) {
                LOGGER.warn("RouteWeaver 手绘预加载区块重试用尽 route={} chunk={}", routeId, new ChunkPos(key), failure);
            } else {
                LOGGER.debug("RouteWeaver 手绘预加载区块稍后重试 route={} chunk={}", routeId, new ChunkPos(key), failure);
            }
        }
    }

    private static void finish(ServerLevel level, ActivePreload active, boolean stopped,
                               boolean obsolete, boolean success) {
        UUID id = active.route().id();
        if (!ACTIVE.remove(level, active)) return;
        RoutePreloadWork<LevelChunk> work = active.work();
        work.stop();
        Map<UUID, PendingState> map = PENDING.get(level);
        if (obsolete) {
            if (map != null) map.remove(id, active.attempt());
            RoutePreloadStatus.forget(level, id);
            return;
        }
        int failures = stopped ? work.failures() : success ? 0
                : Math.max(work.failures(), work.total() - work.processed());
        RoutePreloadStatus.finish(level, id, work.total(), work.processed(), failures,
                active.notInMemory(), failedPositions(work), stopped);
        LOGGER.info("RouteWeaver 手绘预加载结束 route={} chunks={}/{} failed={} stopped={} elapsedMs={}",
                id, work.processed(), work.total(), failures, stopped, (System.nanoTime() - active.startedAt()) / 1_000_000L);
        if (stopped || success) {
            RouteBuildService.clearSavedPreload(level, id);
            if (stopped) RoutePreloadStatus.clearStop(level, id);
            // 取消也占终态，直到用户明确点重试或重新提交，旧连接的晚回调不能重启任务。
            preloaded(level).add(id);
            if (map != null) map.remove(id, active.attempt());
        } else {
            retryRoute(level, id, active.attempt());
        }
    }

    private static void retryRoute(ServerLevel level, UUID id, PendingState state) {
        if (state.attempts < MAX_PRELOAD_ATTEMPTS) {
            state.nextAttemptAt = level.getGameTime() + RETRY_COOLDOWN_TICKS;
        } else {
            Map<UUID, PendingState> map = PENDING.get(level);
            if (map != null) map.remove(id, state);
            LOGGER.warn("RouteWeaver 手绘路线预加载用尽重试，未处理区块转交被动回填 route={}", id);
        }
    }

    private static List<ChunkPos> failedPositions(RoutePreloadWork<?> work) {
        return work.failureKeys().stream().map(ChunkPos::new).toList();
    }

    /** 统计可能需要读盘或生成的区块。只查询当前内存，查询失败的区块跳过计数。 */
    private static int countNotInMemory(ServerLevel level, List<Long> ordered) {
        int n = 0;
        for (long key : ordered) {
            try {
                if (level.getChunkSource().getChunkNow(ChunkPos.getX(key), ChunkPos.getZ(key)) == null) {
                    n++;
                }
            } catch (RuntimeException | LinkageError ignored) {
                // 计数失败不影响主流程
            }
        }
        return n;
    }

    /** 把区块集合向外扩一圈（切比雪夫距离 1）。用于覆盖道路宽度的边界溢出。 */
    private static Set<Long> expandOneRing(Set<Long> chunks) {
        Set<Long> out = new LinkedHashSet<>(chunks.size() * 2);
        for (long key : chunks) {
            int cx = ChunkPos.getX(key);
            int cz = ChunkPos.getZ(key);
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    out.add(ChunkPos.asLong(cx + dx, cz + dz));
                }
            }
        }
        return out;
    }

    /** 排序基准：优先用玩家所在区块（先建玩家看得见的），拿不到就用路线首点。 */
    private static ChunkPos originChunk(ServerLevel level, PlayerRoute route) {
        try {
            List<net.minecraft.server.level.ServerPlayer> players = level.players();
            if (players != null && !players.isEmpty()) {
                return players.get(0).chunkPosition();
            }
        } catch (RuntimeException | LinkageError ignored) {
            // 取不到玩家就用路线首点
        }
        if (route.pointCount() > 0) {
            var p = route.point(0).pos();
            return new ChunkPos(p.getX() >> 4, p.getZ() >> 4);
        }
        return new ChunkPos(0, 0);
    }

    private static long distanceSquared(ChunkPos origin, long key) {
        long dx = (long) ChunkPos.getX(key) - origin.x;
        long dz = (long) ChunkPos.getZ(key) - origin.z;
        return dx * dx + dz * dz;
    }

    /** 离开世界时撤销区块票据并清除该世界的活动路线、待办和进度，重进后按持久化记录恢复。 */
    public static void clearRuntime(ServerLevel level) {
        if (level == null) {
            return;
        }
        // 客户端断开也会调用清理；票据只能在其所属服务端线程撤销。
        var server = level.getServer();
        if (!server.isSameThread()) {
            if (server.isRunning()) server.execute(() -> clearRuntime(level));
            return;
        }
        ActivePreload active = ACTIVE.remove(level);
        if (active != null) active.work().stop();
        RoutePreloadStatus.onWorldLeave(level);
        PRELOADED.remove(level);
        PENDING.remove(level);
        NEXT_DRAIN.remove(level);
    }

    /** 重新编辑或重试可沿用路线编号，提交时须先清除上一次完成或停止的标记。 */
    public static void forgetPreloaded(ServerLevel level, java.util.UUID routeId) {
        if (level == null || routeId == null) {
            return;
        }
        PRELOADED.computeIfPresent(level, (k, set) -> {
            set.remove(routeId);
            return set.isEmpty() ? null : set;   // 空了就把分区也去掉
        });
    }

}
