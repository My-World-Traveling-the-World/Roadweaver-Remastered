/* 文件职责：共享优先级工作池的生命周期与线程数管理 —— 启动、停止、按配置缩放。
 *
 * 状态变更与容量调整在同一管理锁内互斥，防止停服时重新创建线程池；
 * 结果取消放在管理锁外，避免同步完成回调重入门面时互等。
 */
package net.shiroha233.roadweaver.runtime;

import net.minecraft.server.MinecraftServer;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/** 按角色分配工作池并管理容量、任务代次和停服回收。 */
public final class ThreadPoolManager {
    private ThreadPoolManager() {}

    public enum TaskRole {
        INITIAL(0),
        MAP_READ(2),
        STRUCTURE(4),
        COORDINATOR(5),
        // 结构快照预测使用独立通道，防止道路工作占满共享线程后等待排在同池的子任务。
        SNAPSHOT(6),
        PLANNING(10),
        COARSE(10),
        GENERATION(20),
        GRADE_REPAIR(20),
        MAP(30),
        POSTPROCESS(30),
        IDLE(40);

        private final int priority;

        TaskRole(int priority) {
            this.priority = priority;
        }

        // 排序实现迁出门面，仍按原角色权重与提交序号比较。
        int priority() { return priority; }
    }

    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");

    private static final AtomicReference<ThreadPoolExecutor> INITIAL_WORKERS = new AtomicReference<>();
    private static final AtomicReference<ThreadPoolExecutor> GRADE_REPAIR_WORKERS = new AtomicReference<>();
    private static final AtomicReference<ThreadPoolExecutor> COARSE_WORKERS = new AtomicReference<>();
    private static final AtomicReference<ThreadPoolExecutor> SHARED_EXEC = new AtomicReference<>();
    private static final AtomicReference<ThreadPoolExecutor> STRUCTURE_WORKERS = new AtomicReference<>();
    private static final AtomicReference<ThreadPoolExecutor> SNAPSHOT_WORKERS = new AtomicReference<>();
    private static final AtomicReference<ThreadPoolExecutor> MAP_WORKERS = new AtomicReference<>();
    private static final AtomicReference<ThreadPoolExecutor> MAP_READ_WORKERS = new AtomicReference<>();
    /** 地图计算与数据读取服务前台交互，线程保持普通优先级。 */
    private static final java.util.Set<String> MAP_PRIORITY_PREFIXES =
            java.util.Set.of("RW-MapRead", "RW-Map");
    private static final AtomicLong EPOCH = new AtomicLong(0L);
    private static final AtomicReference<StartupHardwareProfile> STARTUP_PROFILE = new AtomicReference<>();
    private static int runtimeAdaptiveThreads = 1;
    private static int chunkySupplyThreads;

    private static final ExecutorService INITIAL_EXEC = new RoleExecutorService(TaskRole.INITIAL);
    private static final ExecutorService MAP_READ_EXEC = new RoleExecutorService(TaskRole.MAP_READ);
    private static final ExecutorService STRUCTURE_EXEC = new RoleExecutorService(TaskRole.STRUCTURE);
    private static final ExecutorService SNAPSHOT_EXEC = new RoleExecutorService(TaskRole.SNAPSHOT);
    private static final ExecutorService COORDINATOR_EXEC = new RoleExecutorService(TaskRole.COORDINATOR);
    private static final ExecutorService PLANNING_EXEC = new RoleExecutorService(TaskRole.PLANNING);
    private static final ExecutorService COARSE_EXEC = new RoleExecutorService(TaskRole.COARSE);
    private static final ExecutorService GRADE_REPAIR_EXEC = new RoleExecutorService(TaskRole.GRADE_REPAIR);
    private static final ExecutorService GENERATION_EXEC = new RoleExecutorService(TaskRole.GENERATION);
    private static final ExecutorService MAP_EXEC = new RoleExecutorService(TaskRole.MAP);
    private static final ExecutorService POSTPROCESS_EXEC = new RoleExecutorService(TaskRole.POSTPROCESS);
    private static final ExecutorService IDLE_EXEC = new RoleExecutorService(TaskRole.IDLE);

    private static final ThreadLocal<Long> WORK_START = ThreadLocal.withInitial(System::currentTimeMillis);
    private static final ThreadLocal<TaskRole> CURRENT_ROLE = new ThreadLocal<>();

    // ==================== 生命周期 ====================

    public static void onServerStarted(MinecraftServer server) {
        try {
            synchronized (ThreadPoolManager.class) {
                EPOCH.incrementAndGet();
                StartupHardwareProfile startupProfile = resolveStartupHardwareProfile();
                STARTUP_PROFILE.set(startupProfile);
                SHARED_CAPACITY.reset();
                STRUCTURE_CAPACITY.reset();
                runtimeAdaptiveThreads = resolveSharedWorkerThreads();
                chunkySupplyThreads = 0;
                rebuildInitialPool(startupProfile.roadWorkers());
                rebuildCoarsePool(startupProfile.coarseWorkers());
                shutdownQuietly(GRADE_REPAIR_WORKERS.getAndSet(null));
                rebuildSharedPool(runtimeAdaptiveThreads);
                rebuildStructurePool(startupProfile.structureWorkers());
                rebuildSnapshotPool();
                rebuildMapPool();
                rebuildMapReadPool();
                var performance = ConfigService.get().performance();
                LOGGER.info("【按硬件资源生成的启动和游玩预算】 " + "RoadWeaver adaptive startup profile: processors={}, maxHeapMiB={}, roads={}, coarse={}, "
                                + "structures={}, nativeStructures={}, startupCap={}, runtimeCap={}, runtimeConcurrency={}, "
                                + "idleConcurrency={}.",
                        startupProfile.processors(), startupProfile.maxHeapMiB(), startupProfile.roadWorkers(),
                        startupProfile.coarseWorkers(), startupProfile.structureWorkers(),
                        startupProfile.nativeStructureWorkers(), performance.initialGenerationThreads(),
                        performance.sharedWorkerThreads(), performance.maxConcurrentGenerations(),
                        performance.idleConcurrentGenerations());
            }
        } finally { PoolRetirements.drain(); }
    }

    public static void onServerStopping() {
        List<ThreadPoolExecutor> closing;
        synchronized (ThreadPoolManager.class) {
            EPOCH.incrementAndGet(); chunkySupplyThreads = 0;
            SHARED_CAPACITY.reset();
            STRUCTURE_CAPACITY.reset();
            closing = java.util.stream.Stream.of(
                    INITIAL_WORKERS.getAndSet(null), COARSE_WORKERS.getAndSet(null), GRADE_REPAIR_WORKERS.getAndSet(null), SHARED_EXEC.getAndSet(null),
                    STRUCTURE_WORKERS.getAndSet(null), SNAPSHOT_WORKERS.getAndSet(null),
                    MAP_WORKERS.getAndSet(null), MAP_READ_WORKERS.getAndSet(null))
                    .filter(java.util.Objects::nonNull).toList();
            STARTUP_PROFILE.set(null);
        }
        // CompletableFuture 的完成回调可同步重入门面；不持管理锁进行取消和线程中断。
        closing.forEach(ThreadPoolManager::shutdownQuietly);
        LOGGER.debug("ThreadPoolManager: 工作池已关闭 (epoch={})", EPOCH.get());
    }

    // ==================== 运行时重建 ====================

    public static void resizeInitialPool(int threads) {
        try {
            synchronized (ThreadPoolManager.class) {
                if (RoadLifecycle.isStopping()) return;
                int resolved = threads <= 0 ? initialGenerationThreadCapacity() : Math.max(1, threads);
                rebuildInitialPool(resolved);
            }
        } finally { PoolRetirements.drain(); }
    }

    public static void resizeSharedPool(int threads) {
        try {
            synchronized (ThreadPoolManager.class) {
                if (RoadLifecycle.isStopping()) return;
                int resolved = threads <= 0 ? resolveSharedWorkerThreads() : Math.max(1, threads);
                rebuildSharedPool(resolved);
            }
        } finally { PoolRetirements.drain(); }
    }

    /** 开局恢复硬件预算时不继承普通游玩QoS缩小值，避免等待通道被错误压缩。 */
    public static void prepareInitialGeneration() {
        try {
            synchronized (ThreadPoolManager.class) {
                if (RoadLifecycle.isStopping()) return;
                StartupHardwareProfile profile = startupHardwareProfile();
                ThreadPoolExecutor initial = INITIAL_WORKERS.get();
                if (initial == null || initial.isShutdown()
                        || initial.getCorePoolSize() != profile.roadWorkers()) {
                    rebuildInitialPool(profile.roadWorkers());
                }
                ThreadPoolExecutor structure = STRUCTURE_WORKERS.get();
                if (structure == null || structure.isShutdown()
                        || structure.getCorePoolSize() != profile.structureWorkers()) {
                    rebuildStructurePool(profile.structureWorkers());
                }
                runtimeAdaptiveThreads = Math.max(configuredSharedWorkerThreads(), profile.roadWorkers());
                setSharedRuntimeThreads(runtimeAdaptiveThreads);
                LOGGER.info("【初始生成的道路、结构和共享通道已准备】 " + "RoadWeaver initial generation hardware lanes prepared: roads={} structures={} shared={}",
                        profile.roadWorkers(), profile.structureWorkers(), currentSharedRuntimeThreads());
            }
        } finally { PoolRetirements.drain(); }
    }

    /** 调整已有共享池但不取消已排队/运行工作；预检临时供给结束恢复配置预算。 */
    public static void setSharedRuntimeThreads(int requestedThreads) {
        try {
            synchronized (ThreadPoolManager.class) {
                if (RoadLifecycle.isStopping()) return;
                int target = Math.max(1, Math.min(maxRuntimeRoadThreads(), requestedThreads));
                ThreadPoolExecutor executor = sharedExecutor();
                applySharedRuntimeThreads(executor, target);
            }
        } finally { PoolRetirements.drain(); }
    }

    public static void setRuntimeAdaptiveThreads(int requestedThreads) {
        try {
            synchronized (ThreadPoolManager.class) {
                if (RoadLifecycle.isStopping()) return;
                runtimeAdaptiveThreads = clampRuntimeThreads(requestedThreads);
                applyResolvedRuntimeThreads(false);
            }
        } finally { PoolRetirements.drain(); }
    }

    public static void setChunkySupplyThreads(int requestedThreads) {
        try {
            synchronized (ThreadPoolManager.class) {
                if (RoadLifecycle.isStopping()) return;
                chunkySupplyThreads = requestedThreads <= 0 ? 0 : clampRuntimeThreads(requestedThreads);
                applyResolvedRuntimeThreads(true);
            }
        } finally { PoolRetirements.drain(); }
    }

    static int resolveRuntimeThreadTarget(int adaptiveThreads, int supplyThreads, int maximum) {
        int boundedMaximum = Math.max(1, maximum);
        int adaptive = Math.max(1, Math.min(boundedMaximum, adaptiveThreads));
        if (supplyThreads <= 0) return adaptive;
        int supply = Math.max(1, Math.min(boundedMaximum, supplyThreads));
        // Chunky就绪需求是道路供给下限，不能当作线程上限把共享池压到单线程。

        return Math.max(adaptive, supply);
    }

    private static int clampRuntimeThreads(int requestedThreads) {
        return Math.max(1, Math.min(maxRuntimeRoadThreads(), requestedThreads));
    }

    private static final WorkerCapacityController SHARED_CAPACITY = new WorkerCapacityController();
    private static final WorkerCapacityController STRUCTURE_CAPACITY = new WorkerCapacityController();

    private static void applyResolvedRuntimeThreads(boolean immediate) {
        int target = resolveRuntimeThreadTarget(
                runtimeAdaptiveThreads, chunkySupplyThreads, maxRuntimeRoadThreads());
        var shared = sharedExecutor();
        var structure = structureExecutor();
        int structureTarget = Math.min(target, maxRuntimeStructureThreads());
        long now = System.nanoTime();
        if (immediate || SHARED_CAPACITY.settled(shared.getCorePoolSize(), target, now)) {
            applySharedRuntimeThreads(shared, target);
        }
        if (immediate || STRUCTURE_CAPACITY.settled(structure.getCorePoolSize(), structureTarget, now)) {
            applyStructureRuntimeThreads(structure, structureTarget);
        }
    }

    private static void applySharedRuntimeThreads(ThreadPoolExecutor executor, int target) {
        int current = executor.getCorePoolSize();
        if (current == target && executor.getMaximumPoolSize() == target) {
            // 已达标：清掉待应用状态，避免下次抖动误判为"刚稳定"。
            SHARED_CAPACITY.reset();
            return;
        }
        if (target > executor.getMaximumPoolSize()) {
            executor.setMaximumPoolSize(target);
            executor.setCorePoolSize(target);
        } else {
            executor.setCorePoolSize(target);
            executor.setMaximumPoolSize(target);
        }
        executor.prestartAllCoreThreads();
        SHARED_CAPACITY.reset();
        LOGGER.info("【游玩期共享工作线程容量已调整】 " + "RoadWeaver shared runtime worker capacity changed: {} -> {}.", current, target);
    }

    private static void applyStructureRuntimeThreads(ThreadPoolExecutor executor, int target) {
        int bounded = Math.max(1, target);
        int current = executor.getCorePoolSize();
        if (current == bounded && executor.getMaximumPoolSize() == bounded) {
            STRUCTURE_CAPACITY.reset();
            return;
        }
        if (bounded > executor.getMaximumPoolSize()) {
            executor.setMaximumPoolSize(bounded);
            executor.setCorePoolSize(bounded);
        } else {
            executor.setCorePoolSize(bounded);
            executor.setMaximumPoolSize(bounded);
        }
        executor.prestartAllCoreThreads();
        STRUCTURE_CAPACITY.reset();
        LOGGER.info("【游玩期结构工作线程容量已调整】 " + "RoadWeaver structure runtime worker capacity changed: {} -> {}.", current, bounded);
    }

    public static int configuredSharedWorkerThreads() {
        return resolveSharedWorkerThreads();
    }

    public static int currentSharedRuntimeThreads() {
        ThreadPoolExecutor executor = sharedExecutor();
        return Math.max(1, executor.getMaximumPoolSize());
    }

    public static int initialGenerationThreadCapacity() {
        return startupHardwareProfile().roadWorkers();
    }

    public static int startupCoarseThreadCapacity() {
        return startupHardwareProfile().coarseWorkers();
    }

    public static int startupNativeStructureThreadCapacity() {
        return startupHardwareProfile().nativeCeiling();
    }

    public static int startupNativeStructureLimit() {
        return startupHardwareProfile().nativeLimit(Integer.getInteger("plaincraft.autotune.heapPressure", -1));
    }

    /** 普通工作预算预留服务端及系统余量；只约束该池，不保证全部池合计始终留出两核。 */
    public static int maxRuntimeRoadThreads() {
        int processors = Math.max(1, Runtime.getRuntime().availableProcessors());
        return Math.max(1, Math.min(12, processors - 2));
    }

    public static int maxRuntimeStructureThreads() {
        int processors = Math.max(1, Runtime.getRuntime().availableProcessors());
        return Math.max(2, Math.min(8, processors / 2));
    }

    public static void resizeGenerationPool(int threads) {
        try {
            synchronized (ThreadPoolManager.class) {
                if (RoadLifecycle.isStopping()) return;
                resizeSharedPool(threads);
            }
        } finally { PoolRetirements.drain(); }
    }

    public static void resizeComputePool(int threads) {
        try {
            synchronized (ThreadPoolManager.class) {
                if (RoadLifecycle.isStopping()) return;
                resizeSharedPool(threads);
            }
        } finally { PoolRetirements.drain(); }
    }

    // ==================== Executor 访问 ====================

    public static ExecutorService computeExecutor() {
        return roleExecutor(TaskRole.PLANNING);
    }

    public static ExecutorService generationExecutor() {
        return roleExecutor(TaskRole.GENERATION);
    }

    /**
     * 返回角色视图，实际提交时由executorFor选择物理池，共享池中的任务继续保留角色优先级。
     * <p>Future经submit或execute提交。CompletableFuture经本类runAsync或supplyAsync提交，
     * 其关联结果才能随任务代次失效或物理池退休结束。</p>
     * <p>COARSE专池供INITIAL父任务等待，并隔开粗搜中断与共享池的精细采样。</p>
     */
    public static ExecutorService roleExecutor(TaskRole role) {
        return switch (role == null ? TaskRole.PLANNING : role) {
            case INITIAL -> INITIAL_EXEC;
            case MAP_READ -> MAP_READ_EXEC;
            case STRUCTURE -> STRUCTURE_EXEC;
            case SNAPSHOT -> SNAPSHOT_EXEC;
            case COORDINATOR -> COORDINATOR_EXEC;
            case PLANNING -> PLANNING_EXEC;
            case COARSE -> COARSE_EXEC;
            case GENERATION -> GENERATION_EXEC;
            case GRADE_REPAIR -> GRADE_REPAIR_EXEC;
            case MAP -> MAP_EXEC;
            case POSTPROCESS -> POSTPROCESS_EXEC;
            case IDLE -> IDLE_EXEC;
        };
    }

    public static void execute(TaskRole role, Runnable runnable) {
        roleExecutor(role).execute(runnable);
    }

    public static java.util.concurrent.Future<?> submit(TaskRole role, Runnable runnable) {
        return roleExecutor(role).submit(runnable);
    }

    public static <T> java.util.concurrent.Future<T> submit(TaskRole role, java.util.concurrent.Callable<T> callable) {
        return roleExecutor(role).submit(callable);
    }

    public static CompletableFuture<Void> runAsync(TaskRole role, Runnable runnable) {
        java.util.Objects.requireNonNull(runnable);
        return supplyAsync(role, () -> { runnable.run(); return null; });
    }

    public static <T> CompletableFuture<T> supplyAsync(TaskRole role, Supplier<T> supplier) {
        // 自有任务同时持有可取消执行体与对外结果，不能依赖 JDK 内部包装的取消状态。
        return LifecycleCompletableTask.submit(roleExecutor(role), supplier);
    }

    // 任务代次。

    public static long currentEpoch() {
        return EPOCH.get();
    }

    public static boolean isEpoch(long epoch) {
        return EPOCH.get() == epoch;
    }

    /** 旧代次和中断均以取消结束，不能把未执行规划当成正常空结果。 */
    public static void requireCurrentEpoch(long epoch) {
        net.shiroha233.roadweaver.util.TaskFailures.throwIfInterrupted();
        if (!isEpoch(epoch) || RoadLifecycle.isStopping()) {
            throw new java.util.concurrent.CancellationException("道路任务代次已失效或服务端正在停止");
        }
    }

    /** 换代但不重建物理池，同时取消旧代次结果，避免未执行任务永远等不到 worker。 */
    public static long invalidateRuntimeEpoch() {
        long epoch;
        List<ThreadPoolExecutor> pools;
        synchronized (ThreadPoolManager.class) {
            epoch = EPOCH.incrementAndGet();
            pools = java.util.stream.Stream.of(INITIAL_WORKERS.get(), COARSE_WORKERS.get(), GRADE_REPAIR_WORKERS.get(), SHARED_EXEC.get(), STRUCTURE_WORKERS.get(),
                    SNAPSHOT_WORKERS.get(), MAP_WORKERS.get(), MAP_READ_WORKERS.get())
                    .filter(java.util.Objects::nonNull).toList();
        }
        // 单纯换代也要结束旧结果，不能只指望旧 worker 最终取得执行机会。
        pools.forEach(pool -> ((LifecycleWorkerPool) pool).cancelExpiredTasks());
        LOGGER.info("【运行任务代次已失效，旧任务应停止发布】 " + "RoadWeaver runtime epoch invalidated: {}", epoch);
        return epoch;
    }

    public static TaskRole currentTaskRole() {
        return CURRENT_ROLE.get();
    }

    // 角色上下文仍由门面持有，执行包装只借此成对进入/恢复，防止串到下一任务。
    static TaskRole enterTaskRole(TaskRole role) {
        TaskRole previous = CURRENT_ROLE.get(); CURRENT_ROLE.set(role); return previous;
    }

    static void restoreTaskRole(TaskRole previous) {
        if (previous == null) CURRENT_ROLE.remove(); else CURRENT_ROLE.set(previous);
    }

    public static boolean isCoordinatorTask() {
        return CURRENT_ROLE.get() == TaskRole.COORDINATOR;
    }

    // ==================== 占空比节流 ====================

    public static void throttle(int duty) {
        if (duty >= RoadConstants.DUTY_CYCLE_MAX) return;
        if (duty <= 0) duty = RoadConstants.DEFAULT_DUTY_CYCLE;

        long elapsed = System.currentTimeMillis() - WORK_START.get();
        if (elapsed >= RoadConstants.WORK_PERIOD_MS) {
            long sleepMs = (long) (RoadConstants.WORK_PERIOD_MS * (100.0 - duty) / duty);
            if (sleepMs > 0) {
                try {
                    Thread.sleep(Math.min(sleepMs, RoadConstants.MAX_SLEEP_MS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            WORK_START.set(System.currentTimeMillis());
        }
    }

    public static void throttle() {
        throttle(ConfigService.get().performance().threadDutyCycle());
    }

    /** 寻路热循环按工作池角色让渡占空比，休眠中收到取消后立即退出。 */
    public static void throttleSearch() {
        net.shiroha233.roadweaver.util.TaskFailures.throwIfInterrupted();
        if (currentTaskRole() != null) throttle();
        net.shiroha233.roadweaver.util.TaskFailures.throwIfInterrupted();
    }

    public static void resetThrottle() {
        WORK_START.set(System.currentTimeMillis());
    }

    public static void clearThrottle() {
        WORK_START.remove();
    }

    // ==================== 内部方法 ====================

    private static ThreadPoolExecutor executorFor(TaskRole role) {
        return switch (role == null ? TaskRole.PLANNING : role) {
            case INITIAL -> initialExecutor();
            case COARSE -> coarseExecutor();
            case MAP_READ -> mapReadExecutor();
            case STRUCTURE -> structureExecutor();
            case SNAPSHOT -> snapshotExecutor();
            case GRADE_REPAIR -> gradeRepairExecutor();
            case MAP -> mapExecutor();
            default -> sharedExecutor();
        };
    }

    private static ThreadPoolExecutor initialExecutor() {
        try {
            if (RoadLifecycle.isStopping()) throw new RejectedExecutionException("RoadWeaver is stopping");
            ThreadPoolExecutor e = INITIAL_WORKERS.get();
            if (e == null || e.isShutdown()) {
                synchronized (ThreadPoolManager.class) {
                    e = INITIAL_WORKERS.get();
                    if (e == null || e.isShutdown()) {
                        // 等管理锁期间可能已经停服；外层检查不能阻止旧调用重新创建线程池。
                        if (RoadLifecycle.isStopping()) throw new RejectedExecutionException("RoadWeaver is stopping");
                        rebuildInitialPool(initialGenerationThreadCapacity());
                        e = INITIAL_WORKERS.get();
                    }
                }
            }
            return e;
        } finally { PoolRetirements.drain(); }
    }

    private static ThreadPoolExecutor sharedExecutor() {
        try {
            if (RoadLifecycle.isStopping()) throw new RejectedExecutionException("RoadWeaver is stopping");
            ThreadPoolExecutor e = SHARED_EXEC.get();
            if (e == null || e.isShutdown()) {
                synchronized (ThreadPoolManager.class) {
                    e = SHARED_EXEC.get();
                    if (e == null || e.isShutdown()) {
                        // 等管理锁期间可能已经停服；外层检查不能阻止旧调用重新创建线程池。
                        if (RoadLifecycle.isStopping()) throw new RejectedExecutionException("RoadWeaver is stopping");
                        rebuildSharedPool(resolveSharedWorkerThreads());
                        e = SHARED_EXEC.get();
                    }
                }
            }
            return e;
        } finally { PoolRetirements.drain(); }
    }

    /** 局修可能等待结构快照，使用独立受控工作池，避免与调用者或快照任务互相占满线程。 */
    private static ThreadPoolExecutor gradeRepairExecutor() {
        try {
            synchronized (ThreadPoolManager.class) {
                if (RoadLifecycle.isStopping()) throw new RejectedExecutionException("道路执行器正在停止");
                var pool = GRADE_REPAIR_WORKERS.get();
                if (pool == null || pool.isShutdown()) {
                    rebuildGradeRepairPool();
                    pool = GRADE_REPAIR_WORKERS.get();
                }
                return pool;
            }
        } finally {
            PoolRetirements.drain();
        }
    }

    private static void rebuildGradeRepairPool() {
        shutdownQuietly(GRADE_REPAIR_WORKERS.get());
        int threads = resolvedGradeRepairParallelism();
        GRADE_REPAIR_WORKERS.set(new LifecycleWorkerPool(threads, threads, 0L, TimeUnit.MILLISECONDS,
                new PriorityBlockingQueue<>(), namedFactory("RW-GradeRepair")));
    }

    private static int resolvedGradeRepairParallelism() {
        int processors = Math.max(1, Runtime.getRuntime().availableProcessors());
        int configured = ConfigService.get().planning().gradeRepairParallelism();
        if (configured > 0) {
            return Math.max(1, Math.min(processors, configured));
        }
        // 自动模式沿用至少4个局修窗口，按道路工作预算与处理器数量扩展。

        int recommended = Math.max(4, RuntimeLoadPolicy.recommendedRoadWorkerThreads());
        return Math.max(4, Math.min(processors, recommended));
    }


    private static ThreadPoolExecutor coarseExecutor() {
        try {
            if (RoadLifecycle.isStopping()) throw new RejectedExecutionException("RoadWeaver is stopping");
            ThreadPoolExecutor pool = COARSE_WORKERS.get();
            if (pool == null || pool.isShutdown()) {
                synchronized (ThreadPoolManager.class) {
                    pool = COARSE_WORKERS.get();
                    if (pool == null || pool.isShutdown()) {
                        if (RoadLifecycle.isStopping()) throw new RejectedExecutionException("RoadWeaver is stopping");
                        rebuildCoarsePool(startupCoarseThreadCapacity());
                        pool = COARSE_WORKERS.get();
                    }
                }
            }
            return pool;
        } finally { PoolRetirements.drain(); }
    }

    private static ThreadPoolExecutor mapExecutor() {
        try {
            if (RoadLifecycle.isStopping()) throw new RejectedExecutionException("RoadWeaver is stopping");
            ThreadPoolExecutor e = MAP_WORKERS.get();
            if (e == null || e.isShutdown()) {
                synchronized (ThreadPoolManager.class) {
                    e = MAP_WORKERS.get();
                    if (e == null || e.isShutdown()) {
                        // 等管理锁期间可能已经停服；外层检查不能阻止旧调用重新创建线程池。
                        if (RoadLifecycle.isStopping()) throw new RejectedExecutionException("RoadWeaver is stopping");
                        rebuildMapPool();
                        e = MAP_WORKERS.get();
                    }
                }
            }
            return e;
        } finally { PoolRetirements.drain(); }
    }

    private static ThreadPoolExecutor structureExecutor() {
        try {
            if (RoadLifecycle.isStopping()) throw new RejectedExecutionException("RoadWeaver is stopping");
            ThreadPoolExecutor e = STRUCTURE_WORKERS.get();
            if (e == null || e.isShutdown()) {
                synchronized (ThreadPoolManager.class) {
                    e = STRUCTURE_WORKERS.get();
                    if (e == null || e.isShutdown()) {
                        // 等管理锁期间可能已经停服；外层检查不能阻止旧调用重新创建线程池。
                        if (RoadLifecycle.isStopping()) throw new RejectedExecutionException("RoadWeaver is stopping");
                        rebuildStructurePool(startupHardwareProfile().structureWorkers());
                        e = STRUCTURE_WORKERS.get();
                    }
                }
            }
            return e;
        } finally { PoolRetirements.drain(); }
    }

    private static ThreadPoolExecutor mapReadExecutor() {
        try {
            if (RoadLifecycle.isStopping()) throw new RejectedExecutionException("RoadWeaver is stopping");
            ThreadPoolExecutor e = MAP_READ_WORKERS.get();
            if (e == null || e.isShutdown()) {
                synchronized (ThreadPoolManager.class) {
                    e = MAP_READ_WORKERS.get();
                    if (e == null || e.isShutdown()) {
                        // 等管理锁期间可能已经停服；外层检查不能阻止旧调用重新创建线程池。
                        if (RoadLifecycle.isStopping()) throw new RejectedExecutionException("RoadWeaver is stopping");
                        rebuildMapReadPool();
                        e = MAP_READ_WORKERS.get();
                    }
                }
            }
            return e;
        } finally { PoolRetirements.drain(); }
    }

    /** 快照预测使用独立小通道，避免道路等待的工作被排在道路自己后面。 */
    private static ThreadPoolExecutor snapshotExecutor() {
        try {
            if (RoadLifecycle.isStopping()) throw new RejectedExecutionException("RoadWeaver is stopping");
            ThreadPoolExecutor e = SNAPSHOT_WORKERS.get();
            if (e == null || e.isShutdown()) {
                synchronized (ThreadPoolManager.class) {
                    e = SNAPSHOT_WORKERS.get();
                    if (e == null || e.isShutdown()) {
                        // 等管理锁期间可能已经停服；外层检查不能阻止旧调用重新创建线程池。
                        if (RoadLifecycle.isStopping()) throw new RejectedExecutionException("RoadWeaver is stopping");
                        rebuildSnapshotPool();
                        e = SNAPSHOT_WORKERS.get();
                    }
                }
            }
            return e;
        } finally { PoolRetirements.drain(); }
    }

    /** 开局逐路补扫与游玩快照共用独立池，避免同步等待的道路占完子任务需要的线程。 */
    private static void rebuildSnapshotPool() {
        shutdownQuietly(SNAPSHOT_WORKERS.get());
        SNAPSHOT_WORKERS.set(new LifecycleWorkerPool(
                2,
                2,
                0L,
                TimeUnit.MILLISECONDS,
                new PriorityBlockingQueue<>(),
                namedFactory("RW-Snapshot")
        ));
    }

    private static void rebuildInitialPool(int threads) {
        shutdownQuietly(INITIAL_WORKERS.get());
        INITIAL_WORKERS.set(new LifecycleWorkerPool(
                threads,
                threads,
                0L,
                TimeUnit.MILLISECONDS,
                new PriorityBlockingQueue<>(),
                namedFactory("RW-Initial")
        ));
    }

    private static void rebuildCoarsePool(int threads) {
        // 专用平台线程在执行下一任务前恢复中断状态，粗搜可继续响应真实的 Future 取消。
        shutdownQuietly(COARSE_WORKERS.get());
        LifecycleWorkerPool pool = new LifecycleWorkerPool(threads, threads, 30L, TimeUnit.SECONDS,
                new PriorityBlockingQueue<>(), namedFactory("RW-Coarse"));
        pool.allowCoreThreadTimeOut(true);
        COARSE_WORKERS.set(pool);
    }

    private static void rebuildSharedPool(int threads) {
        shutdownQuietly(SHARED_EXEC.get());
        SHARED_EXEC.set(new LifecycleWorkerPool(
                threads,
                threads,
                0L,
                TimeUnit.MILLISECONDS,
                new PriorityBlockingQueue<>(),
                namedFactory("RW-Worker")
        ));
    }

    private static void rebuildStructurePool(int threads) {
        shutdownQuietly(STRUCTURE_WORKERS.get());
        STRUCTURE_WORKERS.set(new LifecycleWorkerPool(
                threads,
                threads,
                0L,
                TimeUnit.MILLISECONDS,
                new PriorityBlockingQueue<>(),
                namedFactory("RW-Structure")
        ));
    }

    private static void rebuildMapPool() {
        shutdownQuietly(MAP_WORKERS.get());
        MAP_WORKERS.set(new LifecycleWorkerPool(
                1,
                1,
                0L,
                TimeUnit.MILLISECONDS,
                new PriorityBlockingQueue<>(),
                namedFactory("RW-Map")
        ));
    }

    private static void rebuildMapReadPool() {
        shutdownQuietly(MAP_READ_WORKERS.get());
        // 两个读取线程并行处理地图瓦片，独立于后台道路工作预算。
        MAP_READ_WORKERS.set(new LifecycleWorkerPool(
                2,
                2,
                0L,
                TimeUnit.MILLISECONDS,
                new PriorityBlockingQueue<>(),
                namedFactory("RW-MapRead")
        ));
    }

    private static void shutdownQuietly(ExecutorService exec) {
        // 已经关闭接收的池仍可能有队列。重建时先发布新池，再在管理锁外取消旧结果。
        PoolRetirements.retire(exec);
    }

    private static ThreadFactory namedFactory(String prefix) {
        AtomicLong next = new AtomicLong(1L);
        return r -> {
            Thread t = new Thread(r, prefix + "-" + next.getAndIncrement());
            t.setDaemon(true);
            // 地图响应玩家交互，其余后台工作按角色降低线程优先级。
            if (MAP_PRIORITY_PREFIXES.contains(prefix)) {
                t.setPriority(Thread.NORM_PRIORITY);
            } else if (!"RW-Initial".equals(prefix) && !"RW-Coarse".equals(prefix)) {
                t.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 2));
            }
            return t;
        };
    }

    private static int resolveSharedWorkerThreads() {
        int configured = ConfigService.get().performance().sharedWorkerThreads();
        if (configured > 0) return configured;
        int available = Runtime.getRuntime().availableProcessors();
        return Math.max(1, Math.min(4, available - 1));
    }

    private static StartupHardwareProfile startupHardwareProfile() {
        StartupHardwareProfile current = STARTUP_PROFILE.get();
        return current != null ? current : resolveStartupHardwareProfile();
    }

    private static StartupHardwareProfile resolveStartupHardwareProfile() {
        return StartupHardwareProfile.current(ConfigService.get().performance().initialGenerationThreads());
    }

    private static final class RoleExecutorService extends AbstractExecutorService {
        private final TaskRole role;

        private RoleExecutorService(TaskRole role) {
            this.role = role;
        }

        @Override
        public void shutdown() {
            // 单个角色执行器的关闭操作不能停止全部线程池，完整停机由生命周期入口负责。

        }

        @Override
        public List<Runnable> shutdownNow() {
            // 角色视图的关闭操作同样不关闭底层池。
            return List.of();
        }

        @Override
        public boolean isShutdown() {
            if (RoadLifecycle.isStopping()) return true;
            ThreadPoolExecutor e = executorFor(role);
            return e == null || e.isShutdown();
        }

        @Override
        public boolean isTerminated() {
            if (RoadLifecycle.isStopping()) {
                ThreadPoolExecutor e = existingExecutorFor(role);
                return e == null || e.isTerminated();
            }
            ThreadPoolExecutor e = executorFor(role);
            return e == null || e.isTerminated();
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
            if (RoadLifecycle.isStopping()) {
                ThreadPoolExecutor e = existingExecutorFor(role);
                return e == null || e.awaitTermination(timeout, unit);
            }
            ThreadPoolExecutor e = executorFor(role);
            return e == null || e.awaitTermination(timeout, unit);
        }

        @Override
        protected <T> java.util.concurrent.RunnableFuture<T> newTaskFor(java.util.concurrent.Callable<T> action) {
            // 标准完成服务通过此虚方法创建内层 Future，也要随实际物理池结束。
            return ((LifecycleWorkerPool) executorFor(role)).createTask(action);
        }

        @Override
        protected <T> java.util.concurrent.RunnableFuture<T> newTaskFor(Runnable action, T value) {
            return newTaskFor(java.util.concurrent.Executors.callable(action, value));
        }

        @Override
        public void execute(Runnable command) {
            if (command == null) throw new NullPointerException("command");
            if (RoadLifecycle.isStopping()) {
                throw new RejectedExecutionException("RoadWeaver server is stopping");
            }
            // JDK 的异步包装没有公开的关联结果访问口；拒收比停服后遗留 pending 更可诊断。
            if (command instanceof CompletableFuture.AsynchronousCompletionTask) {
                throw new RejectedExecutionException("Use ThreadPoolManager.runAsync/supplyAsync for lifecycle completion");
            }
            executorFor(role).execute(new PrioritizedTask(role, command));
        }
    }

    private static ThreadPoolExecutor existingExecutorFor(TaskRole role) {
        return switch (role == null ? TaskRole.PLANNING : role) {
            case INITIAL -> INITIAL_WORKERS.get();
            case COARSE -> COARSE_WORKERS.get();
            case MAP_READ -> MAP_READ_WORKERS.get();
            case STRUCTURE -> STRUCTURE_WORKERS.get();
            case SNAPSHOT -> SNAPSHOT_WORKERS.get();
            case GRADE_REPAIR -> GRADE_REPAIR_WORKERS.get();
            case MAP -> MAP_WORKERS.get();
            default -> SHARED_EXEC.get();
        };
    }

}
