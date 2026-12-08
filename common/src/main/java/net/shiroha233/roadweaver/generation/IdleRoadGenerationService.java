/* 文件职责：在玩家空闲预算内调度并追踪延迟道路生成任务。 */
package net.shiroha233.roadweaver.generation;

import net.minecraft.world.level.Level;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.persistence.WorldDataProvider;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.planning.RoadPlanningReadinessIndex;
import net.shiroha233.roadweaver.runtime.RuntimeLoadPolicy;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 闲时道路生成服务：
 * 1) 围绕玩家持续扩张规划半径；
 * 2) 将该半径内的 PLANNED 任务交给闲时线程专属生成；
 * 3) 玩家离开该半径后，任务自动释放给常规生成线程。
 */
public final class IdleRoadGenerationService {
    private IdleRoadGenerationService() {}

    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final int MAX_IDLE_RADIUS_CHUNKS = 16_384;

    private static final ConcurrentHashMap<UUID, IdleWindow> WINDOWS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<PlannedPathKey, Boolean> IDLE_OWNED = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<PlannedPathKey, Boolean> IN_FLIGHT = new ConcurrentHashMap<>();
    private static final AtomicInteger RUNNING = new AtomicInteger();
    private static final Set<Future<?>> ALL_RUNNING = ConcurrentHashMap.newKeySet();
    private static final ConcurrentHashMap<PlannedPathKey, RunningTask> RUNNING_TASKS = new ConcurrentHashMap<>();
    private static volatile boolean runtimePausedForDimension;

    private static final class IdleWindow {
        volatile int centerChunkX;
        volatile int centerChunkZ;
        volatile int radiusChunks;
        final ArrayDeque<RadialRegionOrder.Region> planningRegions = new ArrayDeque<>();
        RadialRegionOrder.Region activePlanningRegion;
        /** 最近一次覆盖推进时间，用于限制区域状态查询与规划请求的频率。 */
        volatile long lastCoverageAdvanceNanos;
        /** 最近一次重定中心/扩张后，是否还需要在下个周期立刻推进一次覆盖。 */
        volatile boolean coverageDirty = true;

        IdleWindow(int centerChunkX, int centerChunkZ, int radiusChunks) {
            this.centerChunkX = centerChunkX;
            this.centerChunkZ = centerChunkZ;
            this.radiusChunks = radiusChunks;
        }
    }

    /** 比外层1200刻轮询略短，避免内外各取60秒时因时钟误差跳过一次轮询。 */
    private static final long COVERAGE_ADVANCE_INTERVAL_NANOS = 50_000_000_000L;

    public static void onServerStarted() {
        WINDOWS.clear();
        IDLE_OWNED.clear();
        IN_FLIGHT.clear();
        RUNNING.set(0);
        ALL_RUNNING.clear();
        RUNNING_TASKS.clear();
        runtimePausedForDimension = false;
    }

    public static void onServerStopping() {
        ALL_RUNNING.forEach(f -> {
            try {
                if (f != null) f.cancel(true);
            } catch (Throwable ignored) {}
        });
        ALL_RUNNING.clear();
        RUNNING_TASKS.clear();
        WINDOWS.clear();
        IDLE_OWNED.clear();
        IN_FLIGHT.clear();
        RUNNING.set(0);
    }

    /** 玩家不在主世界时暂停道路后台施工，不暂停其他模组。 */
    public static void setRuntimePausedForDimension(boolean paused) {
        if (runtimePausedForDimension == paused) return;
        runtimePausedForDimension = paused;
        if (!paused) {
            LOGGER.info("【恢复主世界空闲道路任务】 " + "RoadWeaver idle Overworld road work resumed.");
            return;
        }
        ALL_RUNNING.forEach(f -> { try { if (f != null) f.cancel(true); } catch (Throwable ignored) {} });
        ALL_RUNNING.clear();
        RUNNING_TASKS.values().forEach(task -> { try { if (task.future != null) task.future.cancel(true); } catch (Throwable ignored) {} });
        RUNNING_TASKS.clear();
        WINDOWS.clear();
        IDLE_OWNED.clear();
        IN_FLIGHT.clear();
        RUNNING.set(0);
        LOGGER.info("【离开主世界，暂停空闲道路任务】 " + "RoadWeaver idle roads paused outside minecraft:overworld.");
    }

    public static void tickPlayer(ServerPlayer player) {
        if (player == null) return;
        if (runtimePausedForDimension) return;
        if (RuntimeLoadPolicy.pauseScheduling()) return;

        ServerLevel level = player.serverLevel();
        if (!Level.OVERWORLD.equals(level.dimension())) return;
        ModConfig cfg = ConfigService.get();
        if (!cfg.roadAppearance().roadsEnabled()) return;

        if (!cfg.performance().idleGenerationEnabled() && !cfg.planning().dynamicPlanEnabled()) return;

        // 前台有跑图或交互压力时延后推进，下一次闲时轮询继续使用当前窗口。
        if (RuntimeLoadPolicy.isForegroundPressureActive()) return;

        int startingRadius = resolveStartingRadiusChunks(cfg);
        int expandStep = resolveExpandStepChunks(cfg);
        int followStep = resolveFollowStepChunks(cfg);
        int pcx = player.chunkPosition().x;
        int pcz = player.chunkPosition().z;

        ConcurrentHashMap<UUID, IdleWindow> perLevel = WINDOWS;
        UUID playerId = player.getUUID();
        IdleWindow win = perLevel.get(playerId);
        if (win == null) {
            IdleWindow created = new IdleWindow(pcx, pcz, startingRadius);
            IdleWindow prev = perLevel.putIfAbsent(playerId, created);
            win = prev != null ? prev : created;
            if (prev == null) {
                resetPlanningRegions(win, -1, startingRadius);
                win.coverageDirty = true;
                advancePlanningCoverageThrottled(level, win);
                return;
            }
        }

        int dist = chebyshev(pcx, pcz, win.centerChunkX, win.centerChunkZ);
        if (dist > win.radiusChunks || dist >= followStep) {
            int oldCenterX = win.centerChunkX;
            int oldCenterZ = win.centerChunkZ;
            int oldRadius = win.radiusChunks;
            int targetRadius = dist > oldRadius ? startingRadius : oldRadius;

            win.centerChunkX = pcx;
            win.centerChunkZ = pcz;
            win.radiusChunks = targetRadius;
            resetPlanningRegions(win, -1, targetRadius);
            // 重定中心属于「玩家跑远了」的响应性动作，不节流：立刻排一次覆盖推进。
            win.coverageDirty = true;
            LOGGER.info("【游玩期径向规划中心已迁移】 " + "RoadWeaver radial runtime planning recentered: oldCenter=({},{}), center=({},{}), radius={} chunks.",
                    oldCenterX, oldCenterZ, pcx, pcz, targetRadius);
            advancePlanningCoverageThrottled(level, win);
            return;
        }

        // 窗口稳定时按50秒下限推进覆盖，首次创建、迁移和扩张由脏标记立即放行。
        if (!advancePlanningCoverageThrottled(level, win)) return;
        if (!isWindowFinished(level, win)) {
            return;
        }

        int oldRadius = win.radiusChunks;
        int nextRadius = Math.min(MAX_IDLE_RADIUS_CHUNKS, oldRadius + expandStep);
        if (nextRadius <= oldRadius) return;
        win.radiusChunks = nextRadius;
        appendPlanningRegions(win, oldRadius, nextRadius);
        win.coverageDirty = true;
        LOGGER.info("【游玩期径向规划半径已扩大】 " + "RoadWeaver radial runtime planning expanded: center=({},{}), radius={} -> {} chunks, regions={}",
                win.centerChunkX, win.centerChunkZ, oldRadius, nextRadius, win.planningRegions.size());
        advancePlanningCoverageThrottled(level, win);
    }

    /** 首次或窗口变更立即推进，其余调用服从覆盖间隔；被节流时返回false供后续轮询重试。 */
    private static boolean advancePlanningCoverageThrottled(ServerLevel level, IdleWindow window) {
        if (level == null || window == null) return false;
        long now = System.nanoTime();
        if (!window.coverageDirty
                && now - window.lastCoverageAdvanceNanos < COVERAGE_ADVANCE_INTERVAL_NANOS) {
            // 本周期已经推进过：报告「未完成」，让调用方保持待命而不做任何工作。
            return false;
        }
        window.lastCoverageAdvanceNanos = now;
        window.coverageDirty = false;
        return advancePlanningCoverage(level, window);
    }

    public static void tick(ServerLevel level) {
        if (level == null || !Level.OVERWORLD.equals(level.dimension())) return;
        if (runtimePausedForDimension) return;

        ModConfig cfg = ConfigService.get();
        cleanupWindows(level);
        ALL_RUNNING.removeIf(f -> f == null || f.isDone() || f.isCancelled());
        RoadPlanningReadinessIndex.tick(level);

        AtomicInteger running = RUNNING;
        int duty = cfg.performance().idleThreadDutyCycle();
        if (running.get() < 1 && scheduleCoordinatedRegion(level, duty)) {
            return;
        }

        if (!cfg.performance().idleGenerationEnabled()) {
            IDLE_OWNED.clear();
            return;
        }

        reservePlannedEdges(level);

        List<ServerPlayer> players = collectPlayers(level);

        int limit = Math.max(1, Math.min(128, cfg.performance().idleConcurrentGenerations()));

        while (running.get() < limit) {
            if (!RoadGenerationService.tryAcquireRuntimeSlot()) break;
            StructureConnection conn = pollNearestOwnedPlanned(level, players);
            if (conn == null) {
                RoadGenerationService.releaseRuntimeSlot();
                break;
            }

            PlannedPathKey key = PlannedPathKey.of(conn);
            ConcurrentHashMap<PlannedPathKey, Boolean> inFlight = IN_FLIGHT;
            if (inFlight.putIfAbsent(key, Boolean.TRUE) != null) {
                RoadGenerationService.releaseRuntimeSlot();
                continue;
            }
            if (!RuntimeConnectionUpdates.status(level, conn, ConnectionStatus.GENERATING, ConnectionStatus.PLANNED)) {
                inFlight.remove(key);
                RoadGenerationService.releaseRuntimeSlot();
                continue;
            }

            running.incrementAndGet();
            long epoch = ThreadPoolManager.currentEpoch();
            final StructureConnection task = conn;
            final RunningTask runningTask = new RunningTask();
            try {
                Future<?> future = ThreadPoolManager.submit(
                        ThreadPoolManager.TaskRole.IDLE,
                        () -> runIdleTask(level, task, key, duty, epoch, runningTask));
                runningTask.future = future;
                RUNNING_TASKS.put(key, runningTask);
                if (runningTask.released.get()) RUNNING_TASKS.remove(key, runningTask);
                if (ConnectionDeletionService.shouldAbort(level, task)) {
                    future.cancel(true);
                    finishRunningTask(key, runningTask);
                }
                ALL_RUNNING.add(future);
            } catch (Throwable submitFailure) {
                running.decrementAndGet();
                inFlight.remove(key);
                RuntimeConnectionUpdates.status(level, conn, ConnectionStatus.PLANNED, ConnectionStatus.GENERATING);
                RoadGenerationService.releaseRuntimeSlot();
                throw submitFailure;
            }
        }
    }

    private static boolean scheduleCoordinatedRegion(ServerLevel level, int duty) {
        StructureConnection conn = RoadPlanningReadinessIndex.nextPlannedConnection(level);
        if (conn == null) return false;
        if (!RoadGenerationService.tryAcquireRuntimeSlot()) return true;
        PlannedPathKey key = PlannedPathKey.of(conn);
        if (IN_FLIGHT.putIfAbsent(key, Boolean.TRUE) != null) {
            RoadGenerationService.releaseRuntimeSlot();
            return true;
        }
        if (!RuntimeConnectionUpdates.status(level, conn, ConnectionStatus.GENERATING, ConnectionStatus.PLANNED)) {
            IN_FLIGHT.remove(key);
            RoadGenerationService.releaseRuntimeSlot();
            return false;
        }

        RUNNING.incrementAndGet();
        long epoch = ThreadPoolManager.currentEpoch();
        RunningTask runningTask = new RunningTask();
        try {
            Future<?> future = ThreadPoolManager.submit(
                    ThreadPoolManager.TaskRole.IDLE,
                    () -> runIdleTask(level, conn, key, duty, epoch, runningTask));
            runningTask.future = future;
            RUNNING_TASKS.put(key, runningTask);
            if (runningTask.released.get()) RUNNING_TASKS.remove(key, runningTask);
            if (ConnectionDeletionService.shouldAbort(level, conn)) {
                future.cancel(true);
                finishRunningTask(key, runningTask);
            }
            ALL_RUNNING.add(future);
        } catch (Throwable submitFailure) {
            RUNNING.decrementAndGet();
            IN_FLIGHT.remove(key);
            RuntimeConnectionUpdates.status(level, conn, ConnectionStatus.PLANNED, ConnectionStatus.GENERATING);
            RoadGenerationService.releaseRuntimeSlot();
            throw submitFailure;
        }
        return true;
    }

    public static boolean shouldReserveForIdle(ServerLevel level, StructureConnection conn) {
        if (level == null || conn == null || !Level.OVERWORLD.equals(level.dimension())) return false;
        if (!ConfigService.get().performance().idleGenerationEnabled()) return false;

        ConcurrentHashMap<PlannedPathKey, Boolean> owned = IDLE_OWNED;
        if (owned.isEmpty()) return false;

        PlannedPathKey key = PlannedPathKey.of(conn);
        if (!owned.containsKey(key)) return false;
        if (isInsideAnyWindow(level, conn)) return true;

        owned.remove(key);
        return false;
    }

    public static boolean isManagedByIdle(ServerLevel level, StructureConnection conn) {
        if (level == null || conn == null || !Level.OVERWORLD.equals(level.dimension())) return false;
        if (!ConfigService.get().performance().idleGenerationEnabled()) return false;
        PlannedPathKey key = PlannedPathKey.of(conn);
        if (IN_FLIGHT.containsKey(key)) return true;
        return IDLE_OWNED.containsKey(key);
    }

    public static void cancelConnection(StructureConnection connection) {
        if (connection == null) return;
        PlannedPathKey key = PlannedPathKey.of(connection);
        IDLE_OWNED.remove(key);
        IN_FLIGHT.remove(key);
        RunningTask task = RUNNING_TASKS.remove(key);
        if (task != null) {
            Future<?> future = task.future;
            if (future != null) future.cancel(true);
            finishRunningTask(key, task);
        }
    }

    private static void runIdleTask(ServerLevel level,
                                    StructureConnection task,
                                    PlannedPathKey key,
                                    int duty,
                                    long epoch,
                                    RunningTask runningTask) {
        ThreadPoolManager.resetThrottle();
        try {
            if (runtimePausedForDimension) return;
            ThreadPoolManager.requireCurrentEpoch(epoch);

            var attempt = RoadGenerationService.generateRuntimeAttempt(level, task);
            if (!ThreadPoolManager.isEpoch(epoch) || runtimePausedForDimension
                    || ConnectionDeletionService.shouldAbort(level, task)) {
                RuntimeConnectionUpdates.discard(level, attempt);
                removeOwnership(level, key);
                return;
            }
            ConnectionStatus status = attempt.result().finalStatus();
            RuntimeConnectionUpdates.publish(level, epoch, task, attempt, playerRoute -> {
                if (attempt.supplementalConnection() != null)
                    RoadGenerationService.addCompletedSupplementalConnection(level, attempt.supplementalConnection());
                if (status == ConnectionStatus.COMPLETED || status == ConnectionStatus.PROTECTED_GAP)
                    RoadGenerationService.reconcileSavedRoadsAndBackfill(level, attempt, epoch, playerRoute);
            }, () -> removeOwnership(level, key));
        } catch (Throwable t) {
            net.shiroha233.roadweaver.util.TaskFailures.rethrowIfCancelledOrFatal(t);
            if (ConnectionDeletionService.shouldAbort(level, task)) {
                executeOnMain(level, epoch, () -> removeOwnership(level, key));
                return;
            }
            LOGGER.warn("【空闲道路生成失败】 " + "IdleRoad: generate failed {} -> {}", task.from(), task.to(), t);
            executeOnMain(level, epoch, () -> {
                if (ConnectionDeletionService.shouldAbort(level, task)) {
                    removeOwnership(level, key);
                    return;
                }
                RuntimeConnectionUpdates.status(level, task, ConnectionStatus.FAILED, ConnectionStatus.GENERATING, ConnectionStatus.PLANNED);
                removeOwnership(level, key);
            });
        } finally {
            IN_FLIGHT.remove(key);
            try {
                ThreadPoolManager.throttle(duty);
            } catch (Throwable ignored) {}
            ThreadPoolManager.clearThrottle();
            finishRunningTask(key, runningTask);
        }
    }

    private static void finishRunningTask(PlannedPathKey key, RunningTask task) {
        if (task == null || !task.released.compareAndSet(false, true)) return;
        RUNNING_TASKS.remove(key, task);
        RUNNING.updateAndGet(value -> Math.max(0, value - 1));
        RoadGenerationService.releaseRuntimeSlot();
    }

    private static void removeOwnership(ServerLevel level, PlannedPathKey key) {
        IDLE_OWNED.remove(key);
        IN_FLIGHT.remove(key);
    }

    private static void reservePlannedEdges(ServerLevel level) {
        List<StructureConnection> conns = WorldDataProvider.getInstance().getStructureConnections(level);
        if (conns == null || conns.isEmpty()) return;
        if (!hasWindows(level)) return;

        ConcurrentHashMap<PlannedPathKey, Boolean> owned = IDLE_OWNED;
        for (StructureConnection c : conns) {
            if (c == null || c.status() != ConnectionStatus.PLANNED) continue;
            if (RoadPlanningReadinessIndex.shouldReserveForCoordinator(level, c)) continue;
            if (!isInsideAnyWindow(level, c)) continue;
            owned.putIfAbsent(PlannedPathKey.of(c), Boolean.TRUE);
        }
    }

    private static StructureConnection pollNearestOwnedPlanned(ServerLevel level, List<ServerPlayer> players) {
        List<StructureConnection> conns = WorldDataProvider.getInstance().getStructureConnections(level);
        if (conns == null || conns.isEmpty()) return null;

        ConcurrentHashMap<PlannedPathKey, Boolean> owned = IDLE_OWNED;
        if (owned.isEmpty()) return null;
        ConcurrentHashMap<PlannedPathKey, Boolean> inFlight = IN_FLIGHT;

        if (WINDOWS.isEmpty()) return null;

        StructureConnection best = null;
        long bestDist = Long.MAX_VALUE;

        for (StructureConnection c : conns) {
            if (c == null || c.status() != ConnectionStatus.PLANNED) continue;
            PlannedPathKey key = PlannedPathKey.of(c);
            if (!owned.containsKey(key)) continue;
            // 归属取所有玩家窗口的并集，某位玩家离开不会撤销其他玩家仍覆盖的道路。
            if (RoadPlanningReadinessIndex.shouldReserveForCoordinator(level, c) || !isInsideAnyWindow(level, c)) {
                owned.remove(key);
                continue;
            }
            if (inFlight.containsKey(key)) continue;
            long d = playerDistance2(c, players);
            if (d < bestDist) {
                bestDist = d;
                best = c;
            }
        }
        return best;
    }

    private static void cleanupWindows(ServerLevel level) {
        ConcurrentHashMap<UUID, IdleWindow> perLevel = WINDOWS;
        if (perLevel.isEmpty()) return;

        Set<UUID> alive = new HashSet<>();
        for (ServerPlayer p : collectPlayers(level)) {
            alive.add(p.getUUID());
        }
        perLevel.keySet().removeIf(id -> !alive.contains(id));

        if (perLevel.isEmpty()) {
            IDLE_OWNED.clear();
        }
    }

    private static boolean hasWindows(ServerLevel level) {
        return !WINDOWS.isEmpty();
    }

    private static boolean isInsideAnyWindow(ServerLevel level, StructureConnection conn) {
        ConcurrentHashMap<UUID, IdleWindow> perLevel = WINDOWS;
        if (perLevel.isEmpty() || conn == null) return false;

        int mx = (conn.from().getX() + conn.to().getX()) >> 1;
        int mz = (conn.from().getZ() + conn.to().getZ()) >> 1;
        int mcx = mx >> 4;
        int mcz = mz >> 4;

        for (IdleWindow w : perLevel.values()) {
            if (w == null) continue;
            if (Math.abs(mcx - w.centerChunkX) <= w.radiusChunks
                    && Math.abs(mcz - w.centerChunkZ) <= w.radiusChunks) {
                return true;
            }
        }
        return false;
    }

    private static boolean isInsideWindow(IdleWindow window, StructureConnection conn) {
        if (window == null || conn == null) return false;
        int mx = (conn.from().getX() + conn.to().getX()) >> 1;
        int mz = (conn.from().getZ() + conn.to().getZ()) >> 1;
        int mcx = mx >> 4;
        int mcz = mz >> 4;
        return Math.abs(mcx - window.centerChunkX) <= window.radiusChunks
                && Math.abs(mcz - window.centerChunkZ) <= window.radiusChunks;
    }

    private static boolean isWindowFinished(ServerLevel level, IdleWindow window) {
        if (level == null || window == null) return false;

        List<StructureConnection> conns = WorldDataProvider.getInstance().getStructureConnections(level);
        if (conns == null || conns.isEmpty()) return true;

        for (StructureConnection c : conns) {
            if (c == null) continue;
            if (!isInsideWindow(window, c)) continue;
            if (c.status() == ConnectionStatus.PLANNED || c.status() == ConnectionStatus.GENERATING) {
                return false;
            }
        }
        return true;
    }

    private static boolean advancePlanningCoverage(ServerLevel level, IdleWindow window) {
        if (level == null || window == null) return false;

        RadialRegionOrder.Region active = window.activePlanningRegion;
        if (active != null) {
            String state = RoadPlanningReadinessIndex.regionState(level, active.x(), active.z());
            if (!"READY".equals(state)) {
                if ("FAILED".equals(state)) {
                    RoadPlanningReadinessIndex.requestRegion(level, active.x(), active.z());
                }
                return false;
            }
            window.activePlanningRegion = null;
        }

        while (!window.planningRegions.isEmpty()) {
            RadialRegionOrder.Region region = window.planningRegions.removeFirst();
            String state = RoadPlanningReadinessIndex.regionState(level, region.x(), region.z());
            if ("READY".equals(state)) continue;

            // 四态 · GAMEPLAY_IDLE 节流:一条道路完成后,下一次低优先级区域
            // 规划至少间隔 runtimeRoadCompletionMinIntervalMs。闸关闭时把
            // region 放回队首并保持待命(不丢弃,region 状态机幂等)。
            if (!RuntimeLoadPolicy.idlePlanningGateOpen()) {
                window.planningRegions.addFirst(region);
                return false;
            }

            String requested = RoadPlanningReadinessIndex.requestRegion(level, region.x(), region.z());
            if ("READY".equals(requested)) continue;
            window.activePlanningRegion = region;
            LOGGER.info("【最近规划区域已入队】 " + "RoadWeaver radial runtime planning queued nearest region [{},{}]; center=({},{}), radius={} chunks, remaining={}",
                    region.x(), region.z(), window.centerChunkX, window.centerChunkZ,
                    window.radiusChunks, window.planningRegions.size());
            return false;
        }
        return true;
    }

    private static void resetPlanningRegions(IdleWindow window, int previousRadiusChunks, int radiusChunks) {
        window.planningRegions.clear();
        window.activePlanningRegion = null;
        appendPlanningRegions(window, previousRadiusChunks, radiusChunks);
    }

    private static void appendPlanningRegions(IdleWindow window, int previousRadiusChunks, int radiusChunks) {
        window.planningRegions.addAll(RadialRegionOrder.betweenRadii(
                window.centerChunkX,
                window.centerChunkZ,
                previousRadiusChunks,
                radiusChunks));
    }

    private static int resolveStartingRadiusChunks(ModConfig cfg) {
        if (cfg == null) return 1;
        int initial = Math.max(1, cfg.planning().initialPlanRadiusChunks());
        if (!cfg.planning().dynamicPlanEnabled()) return initial;
        // 运行期窗口独立配置，不能按开局半径截断较大的动态半径。

        return Math.min(MAX_IDLE_RADIUS_CHUNKS,
                Math.max(1, cfg.planning().dynamicPlanRadiusChunks()));
    }

    private static int resolveExpandStepChunks(ModConfig cfg) {
        if (cfg == null) return 1;
        return Math.min(MAX_IDLE_RADIUS_CHUNKS,
                Math.max(1, cfg.planning().dynamicPlanStrideChunks()));
    }

    /**
     * 0.8.361：移动触发的距离阈值（单位：区块）。
     *
     * <p>原来直接复用 {@code dynamicPlanStrideChunks}（默认 32）—— 那个键的本意是
     * 「窗口扩张的步长」，被同时当成「跟随步长」后导致玩家每移动 32 区块（512 方块）
     * 就重定中心并重建 planningRegions。游玩中这个距离太短，几乎一直在重算。</p>
     *
     * <p>现在改为取「扩张步长的 4 倍」，并保证不小于 128 区块（2048 方块）：</p>
     * <ul>
     *   <li>stride=32（默认）→ followStep=128 区块，比原来远 4 倍；</li>
     *   <li>配合 60 秒的检查周期，跑动时不会频繁触发重定中心；</li>
     *   <li>窗口半径仍是 dynamicPlanRadiusChunks（默认 256），跟随变远也不会
     *       让玩家跑出已规划范围 —— 256 半径远大于 128 的步长。</li>
     * </ul>
     */
    private static int resolveFollowStepChunks(ModConfig cfg) {
        if (cfg == null) return 1;
        int stride = Math.max(1, cfg.planning().dynamicPlanStrideChunks());
        long enlarged = (long) stride * 4L;
        int follow = (int) Math.min(MAX_IDLE_RADIUS_CHUNKS, Math.max(128L, enlarged));
        return Math.min(follow, resolveStartingRadiusChunks(cfg));
    }

    private static int chebyshev(int x0, int z0, int x1, int z1) {
        return Math.max(Math.abs(x0 - x1), Math.abs(z0 - z1));
    }

    private static List<ServerPlayer> collectPlayers(ServerLevel level) {
        List<ServerPlayer> out = new ArrayList<>();
        var server = level.getServer();
        if (server == null) return out;
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            if (p != null && p.serverLevel() == level) out.add(p);
        }
        return out;
    }

    private static long playerDistance2(StructureConnection c, List<ServerPlayer> players) {
        if (players == null || players.isEmpty()) return Long.MAX_VALUE;
        long best = Long.MAX_VALUE;
        int mx = (c.from().getX() + c.to().getX()) >> 1;
        int mz = (c.from().getZ() + c.to().getZ()) >> 1;
        BlockPos mid = new BlockPos(mx, 0, mz);
        for (ServerPlayer p : players) {
            BlockPos pb = p.blockPosition();
            best = Math.min(best, dist2XZ(pb, c.from()));
            best = Math.min(best, dist2XZ(pb, c.to()));
            best = Math.min(best, dist2XZ(pb, mid));
        }
        return best;
    }

    private static final class RunningTask {
        final java.util.concurrent.atomic.AtomicBoolean released = new java.util.concurrent.atomic.AtomicBoolean(false);
        volatile Future<?> future;
    }

    private static long dist2XZ(BlockPos a, BlockPos b) {
        long dx = (long) a.getX() - b.getX();
        long dz = (long) a.getZ() - b.getZ();
        return dx * dx + dz * dz;
    }

    private static void executeOnMain(ServerLevel level, long epoch, Runnable action) {
        var server = level.getServer();
        if (server == null) {
            if (!ThreadPoolManager.isEpoch(epoch)) return;
            action.run();
            return;
        }
        server.execute(() -> {
            if (!ThreadPoolManager.isEpoch(epoch)) return;
            action.run();
        });
    }
}
