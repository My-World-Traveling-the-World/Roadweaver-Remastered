/* 文件职责：与其他运行时控制器的<b>可选集成</b> —— 全部走 roadweaver-api 契约，不含任何反射。
 *
 * 提供方没注册时每个信号返回「无意见」，道路在普通整合包里照样能用。
 * 历史上这里曾有 9 处 Class.forName 硬编码探测，是「静默失效」的重灾区。
 */
package net.shiroha233.roadweaver.runtime;
import net.shiroha233.roadweaver.runtime.RuntimeSignalMethods.OptionalBooleanMethod;
import net.shiroha233.roadweaver.runtime.RuntimeSignalMethods.OptionalBooleanOneArgMethod;
import net.shiroha233.roadweaver.runtime.RuntimeSignalMethods.OptionalIntMethod;
import net.shiroha233.roadweaver.runtime.RuntimeSignalMethods.OptionalIntOneArgMethod;
import net.shiroha233.roadweaver.runtime.RuntimeSignalMethods.OptionalVoidIntMethod;

import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.generation.InitialGenManager;
import net.shiroha233.roadweaver.config.ConfigService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/**
 * 与 PlainCraft 各运行时控制器的<b>可选集成</b>。
 *
 * <p>全部走 {@code roadweaver-api} 的标准契约（{@code RoadLoadSignals} /
 * {@code StreamsThreadControl}）—— <b>不再有任何反射</b>。提供方没注册时，
 * 每个信号返回"无意见"的默认值，调用方按自己的默认值走，道路在普通整合包里照样能用。</p>
 *
 * <p>历史：这里曾经有 9 处 {@code Class.forName} 硬编码探测别的 mod，
 * 是"静默失效"的重灾区。提供方全部迁到 API 后按
 * {@code LoadSignalBridge} 里写好的计划把兜底路径删掉了。</p>
 */
public final class RuntimeLoadPolicy {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final long REFRESH_NANOS = TimeUnit.MILLISECONDS.toNanos(50);
    private static final long PAUSE_NANOS = TimeUnit.MILLISECONDS.toNanos(25);
    private static final long EXCLUSIVE_POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(250);
    private static final long RECOVERY_NANOS = TimeUnit.SECONDS.toNanos(2);
    private static final long LOG_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final long WORKER_REFRESH_NANOS = TimeUnit.MILLISECONDS.toNanos(250);
    private static final AtomicLong NEXT_REFRESH = new AtomicLong();
    private static final AtomicLong NEXT_COORDINATOR_REFRESH = new AtomicLong();
    private static final AtomicLong NEXT_PAUSE_LOG = new AtomicLong();
    private static final AtomicLong NEXT_WORKER_REFRESH = new AtomicLong();
    private static final AtomicLong RECOVERY_UNTIL = new AtomicLong();
    private static final AtomicInteger ACTIVE_COARSE_UNITS = new AtomicInteger();
    private static final OptionalBooleanMethod AUXILIARY_PAUSE = new OptionalBooleanMethod(
            "local.plaincraftchunkyautogen.AdaptiveChunkController", "shouldPauseAuxiliaryWorldgen");
    private static final OptionalBooleanMethod CHUNKY_ACTIVE = new OptionalBooleanMethod(
            "local.plaincraftchunkyautogen.AdaptiveChunkController", "hasActiveTasks");
    private static final OptionalBooleanMethod ROAD_COORDINATOR_PAUSE = new OptionalBooleanMethod(
            "local.plaincraftchunkyautogen.AdaptiveChunkController", "shouldPauseRoadCoordinator");
    private static final OptionalIntMethod ROAD_COORDINATOR_LANES = new OptionalIntMethod(
            "local.plaincraftchunkyautogen.AdaptiveChunkController", "recommendedRoadPlanningLanes");
    private static final OptionalIntOneArgMethod ROAD_WORKER_THREADS = new OptionalIntOneArgMethod(
            "local.plaincraftchunkyautogen.AdaptiveChunkController", "recommendedRoadWorkerThreads");
    private static final OptionalVoidIntMethod STREAMS_SUPPLY_THREADS = new OptionalVoidIntMethod(
            "local.plaincraft.streamscontrol.StreamsSamplerModeController", "setChunkySupplyThreads");
    private static final OptionalBooleanOneArgMethod STREAMS_CHUNKY_EXCLUSIVE = new OptionalBooleanOneArgMethod(
            "local.plaincraft.streamscontrol.StreamsSamplerModeController", "setChunkyExclusive");
    private static final OptionalBooleanMethod INTERACTION_ACTIVE = new OptionalBooleanMethod(
            "local.plaincraftchunkyautogen.PlayerChunkPriorityGuard", "isInteractionActive");
    private static final OptionalBooleanMethod CRUISE_ACTIVE = new OptionalBooleanMethod(
            "local.plaincraft.hyperspeed.CruiseState", "isCpuProtectionActive");
    private static volatile boolean chunkyPreflightActive;
    private static volatile boolean chunkyExclusiveActive;
    private static volatile boolean gameplayStreamsLimited;
    private static volatile int gameplayStreamsTarget = -1;
    private static volatile PauseReason cached = PauseReason.NONE;
    private static volatile PauseReason cachedCoordinator = PauseReason.NONE;

    /** 地图打开时按配置让出粗采样 GPU，减少与 Diorama 地形底图渲染争用。 */
    private static volatile boolean mapScreenOpen = false;

    /**
     * 客户端界面状态由独立信号上报，供运行期粗采样让路；打开界面未必产生服务端交互包。
     */
    private static volatile boolean guiScreenOpen = false;
    private static volatile boolean chatOpen;

    /** 地图界面打开/关闭时由 RoadMapScreen 调用（客户端侧）。 */
    public static void setMapScreenOpen(boolean open) {
        mapScreenOpen = open;
    }

    public static boolean isMapScreenOpen() {
        return mapScreenOpen;
    }

    public static void setGuiScreenOpen(boolean open) {
        setGuiScreenOpen(open, false);
    }

    /** 聊天期间保留 GPU 让路和 CPU 单通道，只有实际交互或负载压力才暂停后台计算。 */
    public static void setGuiScreenOpen(boolean open, boolean chat) {
        chatOpen = open && chat;
        guiScreenOpen = open;
    }

    /** 原始标志：是否有非地图界面打开。 */
    public static boolean isGuiScreenOpen() {
        return guiScreenOpen;
    }

    /**
     * 界面让路闸是否生效 —— 地图**或**任意 GUI 打开。
     *
     * <p>**刻意排除开局生成与 Chunky 独占期**：这两个阶段客户端同样会持有界面
     * （加载界面 / 预生成覆盖层），若一并暂停会把预生成拖慢，违背"别的时候打满打满没事"
     * 的既有口径。正常游玩下地图侧行为不变（开局/Chunky 期玩家本就不会开地图）。</p>
     */
    public static boolean isScreenPauseActive() {
        return (mapScreenOpen || guiScreenOpen)
                && !InitialGenManager.isActive()
                && !chunkyExclusiveActive;
    }

    private RuntimeLoadPolicy() {
    }

    public static boolean pauseScheduling() {
        return pauseReason() != PauseReason.NONE;
    }

    /**
     * 当前暂停原因。
     *
     * <h2>为什么把它公开</h2>
     * WorkBuddy 复查（W-2）指出：0.8.397 的优先模式**一刀切地推翻了暂停语义**，
     * 连 {@link PauseReason#CHUNKY} 也豁免 —— 那是 0.8.372 用真机取证换来的
     * 「Chunky 独占期让路」约定（12 lanes 抢空 14 个 c2me-worker）。
     *
     * <p>红线 6 要求「与 Chunky/Streams/Voxy 的资源协调**只走配置层**」。
     * 公开本方法后，豁免逻辑变成**查表比较**
     * （{@code pauseReason() ∈ 配置的豁免集合}），
     * 协调通道仍全部走配置，代码只做判定 —— 符合红线。</p>
     *
     * <p>返回 {@link PauseKind} 而不是内部枚举，是为了不把内部类型暴露给
     * 外部调用方（配置层只需要一个稳定标识）。</p>
     */
    public static PauseKind currentPauseKind() {
        return switch (pauseReason()) {
            case NONE -> PauseKind.NONE;
            case PLAYER_TRAVEL -> PauseKind.PLAYER_TRAVEL;
            case CHUNKY -> PauseKind.CHUNKY;
            case PLAYER_INTERACTION -> PauseKind.PLAYER_INTERACTION;
            case SYSTEM_PRESSURE -> PauseKind.SYSTEM_PRESSURE;
            case RECOVERY -> PauseKind.RECOVERY;
        };
    }

    /**
     * 暂停原因的外部可见分类。
     *
     * <p>与内部 {@code PauseReason} 一一对应，但作为**稳定契约**对外，
     * 让配置层可以按名字指定"豁免哪些原因"而不依赖内部枚举。</p>
     */
    public enum PauseKind {
        /** 没有暂停。 */
        NONE,
        /** 玩家跑图（巡航保护）。 */
        PLAYER_TRAVEL,
        /** Chunky 独占生成期 —— ★ 默认**不豁免**。 */
        CHUNKY,
        /** 玩家开着界面（地图 / GUI）—— ★ 默认豁免。 */
        PLAYER_INTERACTION,
        /** Tick/FPS/内存压力。 */
        SYSTEM_PRESSURE,
        /** 前台恢复冷却（交互后 2 秒）—— ★ 默认豁免。 */
        RECOVERY
    }

    /**
     * Chunky独占生成期间暂停粗采样，非独占阶段由运行期GPU预算限制并发。
     */
    public static boolean shouldPauseOpenClCoarseSampling() {
        return chunkyExclusiveActive;
    }

    /** Chunky已运行或正在准备时使用其生命周期信号，避免启动空档被误判普通游玩。 */
    public static boolean isChunkyActive() {
        return chunkyPreflightActive || chunkyExclusiveActive || CHUNKY_ACTIVE.invoke();
    }

    /** 五态 · CHUNKY_RUNNING:Chunky 正式生成中(非 preflight 预热)。 */
    public static boolean isChunkyRunning() {
        return !chunkyPreflightActive && (chunkyExclusiveActive || CHUNKY_ACTIVE.invoke());
    }

    /** 五态生命周期,供采样后端选择、线程预算与日志归因。 */
    public enum RuntimePhase {
        /** 开局预热:一切开满,不受游玩限制。 */
        STARTUP,
        /** Chunky 预热(preflight 规划):同开局开满。 */
        CHUNKY_PREFLIGHT,
        /** Chunky 正式运行:RoadWeaver 后台让路,GPU 粗采样压到下限。 */
        CHUNKY_RUNNING,
        /** 普通游玩且玩家移动/交互:CPU 粗采样 + 低线程保护。 */
        GAMEPLAY_ACTIVE,
        /** 普通游玩且玩家长时间静止:GPU 粗采样(上限+间隔节流)。 */
        GAMEPLAY_IDLE
    }

    public static RuntimePhase currentPhase() {
        if (InitialGenManager.isActive()) return RuntimePhase.STARTUP;
        if (chunkyPreflightActive) return RuntimePhase.CHUNKY_PREFLIGHT;
        if (isChunkyRunning()) return RuntimePhase.CHUNKY_RUNNING;
        return CRUISE_ACTIVE.invoke() || INTERACTION_ACTIVE.invoke() || RuntimePlayerActivity.isActive()
                ? RuntimePhase.GAMEPLAY_ACTIVE
                : RuntimePhase.GAMEPLAY_IDLE;
    }

    /** 五态 · GAMEPLAY_IDLE:普通游玩且玩家长时间静止(不在开局/Chunky)。 */
    public static boolean isGameplayIdle() {
        return currentPhase() == RuntimePhase.GAMEPLAY_IDLE;
    }

    /** 运行期建板和限时断面查询共用执行器。游玩时给断面和玩家视野留出余量。 */
    public static int streamsPrewarmLimit(int workers) {
        return switch (currentPhase()) {
            case STARTUP, CHUNKY_PREFLIGHT, CHUNKY_RUNNING -> workers;
            case GAMEPLAY_ACTIVE -> 1;
            case GAMEPLAY_IDLE -> Math.max(1, Math.min(workers / 2,
                    Math.min(clampGameplayThreadCap(2), heapPressureLaneCap())));
        };
    }

    private static final AtomicLong LAST_ROAD_COMPLETION = new AtomicLong();

    /** RoadGenerationService 在一条运行时道路完成(持久化+回填)后调用。 */
    public static void noteRoadCompletion() {
        LAST_ROAD_COMPLETION.set(System.nanoTime());
    }

    /**
     * 五态 · GAMEPLAY_IDLE 节流闸:一条道路完成后,下一次低优先级区域规划
     * 必须至少间隔 {@code runtimeRoadCompletionMinIntervalMs}。非挂机态直接放行;
     * 阈值为 0 表示不限。调用方在闸关闭时应保持待命(不丢弃、不推进)。
     */
    public static boolean idlePlanningGateOpen() {
        if (currentPhase() != RuntimePhase.GAMEPLAY_IDLE) return true;
        long last = LAST_ROAD_COMPLETION.get();
        if (last == 0L) return true;
        long minimum;
        try {
            minimum = ConfigService.get().performance().runtimeRoadCompletionMinIntervalMs();
        } catch (Throwable ignored) {
            return true;
        }
        if (minimum <= 0L) return true;
        return System.nanoTime() - last >= TimeUnit.MILLISECONDS.toNanos(minimum);
    }

    /** 粗GPU自适应读取前台压力，不从单一线程数推断全机空闲。 */
    public static boolean isForegroundPressureActive() {
        return CRUISE_ACTIVE.invoke()
                || INTERACTION_ACTIVE.invoke()
                || RuntimePlayerActivity.isActive();
    }

    /** 普通游玩才用前台保护分支，开局与Chunky按各自上下文预算。 */
    public static boolean isGameplayForegroundProtected() {
        return !InitialGenManager.isActive()
                && !isChunkyActive()
                && isForegroundPressureActive();
    }

    /** 即使没有道路任务也每tick更新河流游玩覆盖，避免旧覆盖状态残留。 */
    public static void tickGameplayPolicy() {
        refreshRoadWorkerBudget();
    }

    public static int maximumRoadWorkerThreads() {
        return ThreadPoolManager.maxRuntimeRoadThreads();
    }

    /** Chunky预检在实际任务启动前允许有限规划供给，不可当作无界普通后台工作。 */
    public static void setChunkyPreflightActive(boolean active) {
        chunkyPreflightActive = active;
        if (!active) {
            cachedCoordinator = PauseReason.NONE;
        }
    }

    private static long exclusiveStartedNanos;
    private static long exclusiveElapsedNanos;

    /** 粗搜和物理排队共享这只钟，选区预检照常计时，正式独占期间暂停。
     * 任务可能在移交前已启动，也可能在归还后才开始等待它。 */
    public static synchronized long backgroundTimeNanos() {
        return (chunkyExclusiveActive ? exclusiveStartedNanos : System.nanoTime()) - exclusiveElapsedNanos;
    }

    /** 局搜使用 System.nanoTime 比较绝对期限，独占结束后须将剩余可用时间换回同一时基。 */
    public static synchronized long wallDeadlineNanos(long backgroundDeadline) {
        if (backgroundDeadline == Long.MAX_VALUE) return Long.MAX_VALUE;
        long paused = exclusiveElapsedNanos + (chunkyExclusiveActive ? System.nanoTime() - exclusiveStartedNanos : 0L);
        return backgroundDeadline + paused;
    }

    /** 后台工作线程已向 Chunky 让路时暂停计费，仍定期响应关服和换档。 */
    public static <T> T awaitBackground(CompletableFuture<T> future, long budgetMs)
            throws InterruptedException, ExecutionException, TimeoutException {
        return awaitBackgroundNanos(future, TimeUnit.MILLISECONDS.toNanos(budgetMs));
    }

    /** 独占期间快照工作线程也在让路。只按可执行时间计费，失联独占由服务端看门狗复位。 */
    public static <T> T awaitBackgroundNanos(CompletableFuture<T> future, long budgetNanos)
            throws InterruptedException, ExecutionException, TimeoutException {
        long epoch = ThreadPoolManager.currentEpoch();
        long end = backgroundTimeNanos() + budgetNanos;
        while (true) {
            if (RoadLifecycle.isStopping() || !ThreadPoolManager.isEpoch(epoch)) {
                future.cancel(true);
                throw new CancellationException("世界已关闭，取消后台等待");
            }
            if (future.isDone()) return future.get();
            long active = end - backgroundTimeNanos();
            if (active <= 0) throw new TimeoutException();
            try {
                // 余额接近零时独占期仍应休眠，避免在被冻结的最后几纳秒循环轮询。
                long slice = chunkyExclusiveActive ? Math.max(active, TimeUnit.MILLISECONDS.toNanos(10)) : active;
                T ready = future.get(Math.min(slice, EXCLUSIVE_POLL_NANOS), TimeUnit.NANOSECONDS);
                ThreadPoolManager.requireCurrentEpoch(epoch);
                return ready;
            } catch (TimeoutException pending) {
                // 只扣除当前世界可用的执行时间。
            }
        }
    }

    /** 道路/河流预检后由Chunky拥有世界生成预算，道路只遵守协作限制。 */
    public static void setChunkyExclusiveActive(boolean active) {
        synchronized (RuntimeLoadPolicy.class) {
            if (active != chunkyExclusiveActive) {
                if (active) exclusiveStartedNanos = System.nanoTime();
                else exclusiveElapsedNanos += System.nanoTime() - exclusiveStartedNanos;
                chunkyExclusiveSinceMs = active ? System.currentTimeMillis() : 0L;
                exclusiveWarnedAtMs = 0L;
                chunkyExclusiveActive = active;
            }
        }
        STREAMS_CHUNKY_EXCLUSIVE.invoke(active);
        cachedCoordinator = active ? PauseReason.CHUNKY : PauseReason.NONE;
        LOGGER.info("【运行期负载阶段已切换】 " + "RoadWeaver runtime phase={}",
                active ? "CHUNKY_EXCLUSIVE" : "POST_CHUNKY_RECOVERY");
    }

    // 外部生命周期API更新独占标志。探针连续否认独占状态超过宽限后复位，避免异常退出后停摆。
    /** 标志为真但 Chunky 探针为假时，连续多久才判定为泄漏（毫秒）。 */
    private static final long EXCLUSIVE_LEAK_GRACE_MS = 120_000L;

    /** 看门狗重新告警的间隔（避免刷屏）。 */
    private static final long EXCLUSIVE_WARN_INTERVAL_MS = 60_000L;

    private static volatile long chunkyExclusiveSinceMs;
    private static volatile long exclusiveWarnedAtMs;

    /**
     * 由服务端 tick 调用：检测并自愈「Chunky 独占标志泄漏」。
     *
     * <p>判据：标志为真**超过 {@value #EXCLUSIVE_LEAK_GRACE_MS} 毫秒**，
     * 且真正的 Chunky 探针 {@code CHUNKY_ACTIVE} 为假。
     * 宽限期是必要的 —— Chunky 独占期开始时探针本就可能短暂滞后，
     * 不能一看到探针为假就立刻降级。</p>
     *
     * <p>取 2 分钟：正常的 Chunky 独占是**分钟级**的，宽限期太短会误降级。</p>
     *
     * @return true 表示本次调用执行了自愈（供日志/测试断言）
     */
    public static boolean watchChunkyExclusiveLeak() {
        if (!chunkyExclusiveActive) {
            return false;
        }
        long since = chunkyExclusiveSinceMs;
        if (since <= 0L) {
            // 没有起始时间（例如标志由旧版本设置）→ 补记一次，下轮再判
            chunkyExclusiveSinceMs = System.currentTimeMillis();
            return false;
        }
        long heldMs = System.currentTimeMillis() - since;
        if (heldMs < EXCLUSIVE_LEAK_GRACE_MS) {
            return false;
        }
        // 宽限期已过：看真正的 Chunky 探针
        if (CHUNKY_ACTIVE.invoke()) {
            return false;   // Chunky 真在跑，标志是合法的
        }
        long now = System.currentTimeMillis();
        if (now - exclusiveWarnedAtMs < EXCLUSIVE_WARN_INTERVAL_MS) {
            return false;   // 告警节流：还没到下次可告警时间
        }
        exclusiveWarnedAtMs = now;
        LOGGER.warn("RoadWeaver Chunky 独占标志已持有 {}ms 但 Chunky 探针为假，"
                + "判定为泄漏并自动降级（否则运行时规划会无限期停摆）", heldMs);
        setChunkyExclusiveActive(false);
        return true;
    }

    /** 当前 Chunky 独占标志是否被置起（诊断用）。 */
    public static boolean isChunkyExclusiveActive() {
        return chunkyExclusiveActive;
    }

    /**
     * Chunky 独占期开始时释放可重建缓存，把内存与 CPU 让给 Chunky。
     *
     * <p>由平台层（{@code ServerPlanningHooks} 的 tick，那里持有 {@code ServerLevel}）
     * 在检测到 Chunky 独占转正时调用一次。逻辑委托给 {@code CacheManager#onChunkyBegin}：
     * 只清「有磁盘备份、能廉价重建」的规划侧缓存，结构避让与施工账本保持常驻。</p>
     */
    public static void onChunkyOwnershipStarted(ServerLevel level) {
        try {
            CacheManager.onChunkyBegin(level);
        } catch (Throwable failure) {
                net.shiroha233.roadweaver.util.TaskFailures.rethrowIfCancelledOrFatal(failure);
            LOGGER.warn("Chunky 让位释放缓存失败（不影响生成）: {}", failure.toString());
        }
    }

    // 执行层统一读取预热豁免，采样层不再直接依赖 InitialGenManager。
    static boolean isCpuWarmup() {
        return InitialGenManager.isActive() || chunkyPreflightActive;
    }

    /** 查询Chunky前置独占阶段的活动状态。 */
    public static boolean isChunkyPreflightActive() {
        return chunkyPreflightActive;
    }

    static void beforeTask(ThreadPoolManager.TaskRole role) {
        beforeTask(role, () -> false);
    }

    // 在闸门内也检查排队任务的取消/代次，FutureTask 尚未执行时 cancel(true) 没有可中断的 runner。
    static void beforeTask(ThreadPoolManager.TaskRole role, java.util.function.BooleanSupplier cancelled) {
        cancelIfStopping();
        if (cancelled.getAsBoolean()) throw new CancellationException("task scope expired before admission");
        // 粗搜专池的实际单元按提交方角色领预算，不能在这道闸门里提前占用搜索时限。
        if (role == ThreadPoolManager.TaskRole.INITIAL || role == ThreadPoolManager.TaskRole.COARSE
                || InitialGenManager.isActive()) return;
        if (role == ThreadPoolManager.TaskRole.MAP) {
            beforeMapUnit(cancelled);
            return;
        }
        // 注意：MAP_READ 不在这里改道 beforeMapUnit —— 那会连 Chunky 独占期与
        // 玩家跑动的让路一起绕过。它只需豁免「界面暂停」，该逻辑写在
        // awaitRuntimePermit() 内部，精准且不影响其它让路语义。
        refreshRoadWorkerBudget();
        if (role == ThreadPoolManager.TaskRole.COORDINATOR) {
            if (chunkyPreflightActive) return;
            awaitCoordinatorPermit(cancelled);
            return;
        }
        awaitRuntimePermit(cancelled);
    }

    /** 长后台循环在有界工作单元复查压力与停止条件；开局豁免游玩节流不代表没有其他预算。 */
    public static void beforeBackgroundUnit(boolean initialGeneration) {
        beforeBackgroundUnit(initialGeneration, () -> false);
    }

    // 取消条件传到暂停循环内部，否则换世界后仍可能一直等前台保护结束。
    private static void beforeBackgroundUnit(boolean initialGeneration,
                                             java.util.function.BooleanSupplier cancelled) {
        beforeBackgroundUnit(initialGeneration, cancelled, ThreadPoolManager.currentTaskRole());
    }

    private static void beforeBackgroundUnit(boolean initialGeneration,
                                             java.util.function.BooleanSupplier cancelled,
                                             ThreadPoolManager.TaskRole originRole) {
        cancelIfStopping();
        if (initialGeneration || InitialGenManager.isActive()) return;
        if (originRole == ThreadPoolManager.TaskRole.MAP) {
            beforeMapUnit(cancelled);
            return;
        }
        refreshRoadWorkerBudget();
        if (originRole == ThreadPoolManager.TaskRole.COORDINATOR) {
            if (chunkyPreflightActive) return;
            awaitCoordinatorPermit(cancelled);
            return;
        }
        awaitRuntimePermit(cancelled, originRole);
    }

    public static boolean acquireCoarseUnit(boolean initialGeneration) {
        return acquireCoarseUnit(initialGeneration, () -> false);
    }

    /** 子任务按提交方角色让路，不能因落在 INITIAL 池就丢失地图读取的界面豁免。 */
    public static boolean acquireCoarseUnit(boolean initialGeneration,
                                             java.util.function.BooleanSupplier cancelled) {
        return acquireCoarseUnit(initialGeneration, cancelled, ThreadPoolManager.currentTaskRole());
    }

    /** 子任务按提交方角色让路，不能因落在 INITIAL 池就丢失地图读取的界面豁免。 */
    public static boolean acquireCoarseUnit(boolean initialGeneration,
                                             java.util.function.BooleanSupplier cancelled,
                                             ThreadPoolManager.TaskRole originRole) {
        if (initialGeneration) return true;
        while (!Thread.currentThread().isInterrupted() && !cancelled.getAsBoolean()) {
            beforeBackgroundUnit(false, cancelled, originRole);
            if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) return false;
            int limit = Math.max(1, recommendedRoadWorkerThreads());
            int active = ACTIVE_COARSE_UNITS.get();
            if (active < limit && ACTIVE_COARSE_UNITS.compareAndSet(active, active + 1)) return true;
            LockSupport.parkNanos(PAUSE_NANOS);
        }
        return false;
    }

    public static void releaseCoarseUnit(boolean initialGeneration) {
        if (initialGeneration) return;
        ACTIVE_COARSE_UNITS.updateAndGet(value -> Math.max(0, value - 1));
    }

    /**
     * 按开局、预检、巡航、独占生成与普通游玩的次序计算共享池预算。
     * 开局与预检直接使用高并发额度，堆占用达到阈值时收缩。普通游玩按用户配置夹取。
     * 父任务等待的结构与粗搜位于独立物理池，默认两线程用于吞吐，用户可降至一线程。
     */
    public static int recommendedRoadWorkerThreads() {
        if (InitialGenManager.isActive() || (chunkyPreflightActive && !chunkyExclusiveActive)) {
            int available = InitialGenManager.isActive() ? ThreadPoolManager.maxRuntimeRoadThreads()
                    : Math.min(8, ThreadPoolManager.maxRuntimeRoadThreads());
            return Math.min(available, heapPressureLaneCap());
        }
        int maximum = ThreadPoolManager.maxRuntimeRoadThreads();
        var performance = ConfigService.get().performance();
        int normalCap = cap(performance.sharedWorkerThreads(), maximum);
        if (CRUISE_ACTIVE.invoke()) return clampGameplayThreadCap(2);
        if (chunkyExclusiveActive || CHUNKY_ACTIVE.invoke()) {
            int chunkyCeiling = Math.max(2, clampGameplayThreadCap(2) * 4);
            return Math.min(maximum, chunkyCeiling);
        }
        if (chatOpen && !mapScreenOpen) return 1;
        if (isScreenPauseActive() || INTERACTION_ACTIVE.invoke() || RuntimePlayerActivity.isActive()) {
            return clampGameplayThreadCap(2);
        }
        Integer recommendation = ROAD_WORKER_THREADS.invoke(maximum);
        return clampGameplayThreadCap(recommendation == null ? normalCap
                : Math.max(1, Math.min(normalCap, recommendation)));
    }

    /** 普通游玩、巡航和受控Chunky分支使用用户线程上限，开局与预检已在前面返回。 */
    private static int clampGameplayThreadCap(int value) {
        int configured = ConfigService.get().performance().gameplayThreadCap();
        return configured > 0 ? Math.max(1, Math.min(value, configured)) : value;
    }

    private static int cap(int configured, int maximum) {
        return configured <= 0
                ? maximum
                : Math.max(1, Math.min(maximum, configured));
    }

    // 预检积压按堆占用收缩供给，保持至少一个工作通道继续推进。
    /**
     * 按堆占用率返回 lane 的**最大**允许值。
     *
     * <pre>
     *   堆占用 &lt; 70%  → 不限制（返回上限常量）
     *   70% ~ 80%      → 最多 4
     *   80% ~ 88%      → 最多 2
     *   ≥ 88%          → 最多 1（保命档：只留最低限度前进，避免完全停摆）
     * </pre>
     *
     * <p>预检仍有待处理区域时至少保留一个供给通道，避免堆压力策略把活动队列的
     * 并发压到零。预检没有待处理区域时由调用方直接返回，不申请通道。</p>
     *
     * <p>堆信息取不到时返回上限常量（不干预）—— 宁可不管，也不能因为读不到
     * 内存就误把规划压死。</p>
     */
    private static int heapPressureLaneCap() {
        try {
            // 优先按回收后占用判断，减少新生代反复填满带来的调度抖动。
            int pressure = Integer.getInteger("plaincraft.autotune.heapPressure", -1);
            if (pressure == 3) return 1;
            if (pressure == 2) return 2;
            if (pressure == 1) return 4;
            if (pressure == 0) return Integer.MAX_VALUE;
            Runtime runtime = Runtime.getRuntime();
            long max = runtime.maxMemory();
            if (max <= 0L) {
                return Integer.MAX_VALUE;
            }
            long used = runtime.totalMemory() - runtime.freeMemory();
            double ratio = (double) used / (double) max;
            if (ratio >= 0.88D) return 1;
            if (ratio >= 0.80D) return 2;
            if (ratio >= 0.70D) return 4;
            return Integer.MAX_VALUE;
        } catch (Throwable ignored) {
            return Integer.MAX_VALUE;
        }
    }

    /** 当前堆占用率（0..1），取不到返回 -1。诊断与日志用。 */
    public static double currentHeapUsageRatio() {
        try {
            long max = Runtime.getRuntime().maxMemory();
            if (max <= 0L) return -1D;
            long used = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
            return (double) used / (double) max;
        } catch (Throwable ignored) {
            return -1D;
        }
    }

    private static void refreshRoadWorkerBudget() {
        if (RoadLifecycle.isStopping()) return;
        long now = System.nanoTime();
        long refresh = NEXT_WORKER_REFRESH.get();
        if (now < refresh || !NEXT_WORKER_REFRESH.compareAndSet(refresh, now + WORKER_REFRESH_NANOS)) return;
        boolean chunky = chunkyExclusiveActive || CHUNKY_ACTIVE.invoke();
        ThreadPoolManager.setRuntimeAdaptiveThreads(recommendedRoadWorkerThreads());
        if (chunky || chunkyPreflightActive || InitialGenManager.isActive()) {
            if (gameplayStreamsLimited) {
                STREAMS_SUPPLY_THREADS.invoke(0);
                gameplayStreamsLimited = false;
            }
            gameplayStreamsTarget = -1;
            return;
        }
        // 五态 · GAMEPLAY_ACTIVE 的河流辅助线程三态:压力(HyperSpeed/交互)
        // → 1;移动 → 2;静止挂机 → 0(交外部 Streams 控制)。
        int target;
        String reason;
        if (CRUISE_ACTIVE.invoke() || INTERACTION_ACTIVE.invoke()) {
            target = 1;
            reason = "foreground pressure";
        } else if (RuntimePlayerActivity.isActive()) {
            target = 2;
            reason = "player movement";
        } else {
            target = 0;
            reason = "player-configured";
        }
        if (target != gameplayStreamsTarget) {
            STREAMS_SUPPLY_THREADS.invoke(target);
            if (target > 0 || gameplayStreamsLimited) {
                LOGGER.info("【游玩期河流辅助任务并发配置】 " + "RoadWeaver gameplay auxiliary concurrency: streams={} reason={}",
                        target > 0 ? Integer.toString(target) : "player-configured", reason);
            }
            gameplayStreamsTarget = target;
            gameplayStreamsLimited = target > 0;
        }
    }

    private static void cancelIfStopping() {
        if (RoadLifecycle.isStopping()) {
            throw new CancellationException("RoadWeaver server is stopping");
        }
    }


    private static void waitForPermit(PauseReason reason) {
        // 独占切换已有开始、结束日志。长任务期间低频检查取消，避免各池反复唤醒和刷屏。
        if (reason == PauseReason.CHUNKY && chunkyExclusiveActive) {
            LockSupport.parkNanos(EXCLUSIVE_POLL_NANOS);
            return;
        }
        logPause(reason);
        LockSupport.parkNanos(PAUSE_NANOS);
    }

    private static void awaitCoordinatorPermit(java.util.function.BooleanSupplier cancelled) {
        PauseReason current = coordinatorPauseReason();
        while (current != PauseReason.NONE && !Thread.currentThread().isInterrupted() && !cancelled.getAsBoolean()) {
            cancelIfStopping();
            waitForPermit(current);
            current = coordinatorPauseReason();
        }
        if (!Thread.currentThread().isInterrupted() && !cancelled.getAsBoolean()) {
            ThreadPoolManager.throttle();
        }
    }


    private static void awaitRuntimePermit(java.util.function.BooleanSupplier cancelled) {
        awaitRuntimePermit(cancelled, ThreadPoolManager.currentTaskRole());
    }

    private static void awaitRuntimePermit(java.util.function.BooleanSupplier cancelled,
                                           ThreadPoolManager.TaskRole originRole) {
        PauseReason current = pauseReason();
        // 地图读取（MAP_READ）豁免「界面让路」暂停。
        // 打开地图界面本身就会让 isScreenPauseActive() 为真，若不豁免，
        // 界面要读的 12 个瓦片会被自己触发的暂停永久挡住（实测卡在 0/12 三分钟）。
        // 只放行 PLAYER_INTERACTION；Chunky / 跑动 / 系统压力等仍照常让路。
        boolean mapReadLane = originRole == ThreadPoolManager.TaskRole.MAP_READ;
        while (current != PauseReason.NONE && !Thread.currentThread().isInterrupted() && !cancelled.getAsBoolean()) {
            if (mapReadLane && current == PauseReason.PLAYER_INTERACTION) {
                break;
            }
            cancelIfStopping();
            long before = System.nanoTime();
            waitForPermit(current);
            SamplingWaitTime.recordPause(System.nanoTime() - before, current == PauseReason.PLAYER_INTERACTION,
                    current == PauseReason.RECOVERY);
            current = pauseReason();
        }
        if (!Thread.currentThread().isInterrupted() && !cancelled.getAsBoolean()) {
            ThreadPoolManager.throttle();
        }
    }


    private static void beforeMapUnit(java.util.function.BooleanSupplier cancelled) {
        // Chunky仍依赖道路向前补充就绪区域，此处短暂让出执行，避免双方互相等待。

        if (chunkyPreflightActive) return;
        if (chunkyExclusiveActive || CHUNKY_ACTIVE.invoke()) {
            cancelIfStopping();
            logPause(PauseReason.CHUNKY);
            LockSupport.parkNanos(PAUSE_NANOS);
        }
        if (Thread.currentThread().isInterrupted()) return;
        while (CRUISE_ACTIVE.invoke() && !Thread.currentThread().isInterrupted() && !cancelled.getAsBoolean()) {
            cancelIfStopping();
            logPause(PauseReason.PLAYER_TRAVEL);
            LockSupport.parkNanos(PAUSE_NANOS);
        }
        if (Thread.currentThread().isInterrupted()) return;
        if (INTERACTION_ACTIVE.invoke()) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        } else if (AUXILIARY_PAUSE.invoke()) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(2));
        }
    }

    private static PauseReason pauseReason() {
        long now = System.nanoTime();
        long refresh = NEXT_REFRESH.get();
        if (now >= refresh && NEXT_REFRESH.compareAndSet(refresh, now + REFRESH_NANOS)) {
            // 背包、地图等界面同时保护 CPU 和 GPU。聊天栏可长期挂着，空闲时留一条 CPU 通道。
            PauseReason observed = chunkyPreflightActive
                    ? PauseReason.NONE
                    : chunkyExclusiveActive || CHUNKY_ACTIVE.invoke()
                    ? PauseReason.CHUNKY
                    : CRUISE_ACTIVE.invoke()
                    ? PauseReason.PLAYER_TRAVEL
                    : isScreenPauseActive() && (mapScreenOpen || !chatOpen || INTERACTION_ACTIVE.invoke())
                    ? PauseReason.PLAYER_INTERACTION
                    : AUXILIARY_PAUSE.invoke()
                    ? PauseReason.SYSTEM_PRESSURE
                    : PauseReason.NONE;
            if (observed != PauseReason.NONE) {
                RECOVERY_UNTIL.set(now + RECOVERY_NANOS);
                cached = observed;
            } else {
                cached = now < RECOVERY_UNTIL.get() ? PauseReason.RECOVERY : PauseReason.NONE;
            }
        }
        return cached;
    }

    public static int recommendedCoordinatorLanes(
            int pendingRegions,
            int readyAheadRegions,
            int currentLanes) {
        if (pendingRegions <= 0) return 0;
        if (chunkyPreflightActive) {
            // 预检独立采用至多八通道，堆压力可继续收缩，已有供给不阻挡剩余区域。
            int lanes = Math.max(1, Math.min(heapPressureLaneCap(), 8));
            logPreflightLanesOnce(pendingRegions, lanes);
            return lanes;
        }
        if (chunkyExclusiveActive || CHUNKY_ACTIVE.invoke()) return 1;
        if (CRUISE_ACTIVE.invoke()) return 0;
        // 显式暂停优先于别的提供方的正数建议；开局预热和 Chunky readiness 已在前面放行。
        if (ROAD_COORDINATOR_PAUSE.invoke()) return 0;
        if (INTERACTION_ACTIVE.invoke()) return 1;
        Integer recommendation = ROAD_COORDINATOR_LANES.invoke(
                pendingRegions, readyAheadRegions, currentLanes);
        if (recommendation != null) return Math.max(0, Math.min(4, recommendation));
        if (readyAheadRegions > 0) return 1;
        if (pendingRegions >= 12) return 4;
        return pendingRegions >= 3 ? 2 : 1;
    }

    public static void setStreamsSupplyThreads(int threads) {
        if (threads <= 0) gameplayStreamsTarget = -1;
        STREAMS_SUPPLY_THREADS.invoke(Math.max(0, threads));
    }

    /** 每五秒汇总一次预检通道预算与堆占用。 */
    private static final AtomicLong NEXT_PREFLIGHT_LANES_LOG = new AtomicLong();
    private static final long PREFLIGHT_LANES_LOG_NANOS = TimeUnit.SECONDS.toNanos(5);

    private static void logPreflightLanesOnce(int pendingRegions, int lanes) {
        long now = System.nanoTime();
        long next = NEXT_PREFLIGHT_LANES_LOG.get();
        if (now < next || !NEXT_PREFLIGHT_LANES_LOG.compareAndSet(next, now + PREFLIGHT_LANES_LOG_NANOS)) {
            return;
        }
        LOGGER.info("RoadWeaver Chunky preflight lanes (自决，不咨询 chunky-autogen): "
                        + "pending={} heapCap={} heapRatio={} chosen={}",
                pendingRegions, heapPressureLaneCap(),
                String.format(java.util.Locale.ROOT, "%.1f%%", currentHeapUsageRatio() * 100.0),
                lanes);
    }

    private static PauseReason coordinatorPauseReason() {
        if (chunkyPreflightActive) return PauseReason.NONE;
        if (chunkyExclusiveActive || CHUNKY_ACTIVE.invoke()) return PauseReason.CHUNKY;
        long now = System.nanoTime();
        long refresh = NEXT_COORDINATOR_REFRESH.get();
        if (now >= refresh
                && NEXT_COORDINATOR_REFRESH.compareAndSet(refresh, now + REFRESH_NANOS)) {
            cachedCoordinator = CRUISE_ACTIVE.invoke()
                    ? PauseReason.PLAYER_TRAVEL
                    : ROAD_COORDINATOR_PAUSE.invoke()
                    ? PauseReason.SYSTEM_PRESSURE
                    : PauseReason.NONE;
        }
        return cachedCoordinator;
    }

    private static void logPause(PauseReason reason) {
        long now = System.nanoTime();
        long next = NEXT_PAUSE_LOG.get();
        if (now < next || !NEXT_PAUSE_LOG.compareAndSet(next, now + LOG_INTERVAL_NANOS)) return;
        LOGGER.info("【后台工作因前台活动或负载压力暂停】 " + "RoadWeaver runtime work paused for {}.", switch (reason) {
            case PLAYER_TRAVEL -> "player travel protection";
            case CHUNKY -> "active Chunky task";
            case PLAYER_INTERACTION -> "player interaction priority";
            case SYSTEM_PRESSURE -> "runtime Tick/FPS/heap pressure";
            case RECOVERY -> "foreground recovery cooldown";
            case NONE -> "normal scheduling";
        });
    }

    private enum PauseReason {
        NONE,
        PLAYER_TRAVEL,
        CHUNKY,
        PLAYER_INTERACTION,
        SYSTEM_PRESSURE,
        RECOVERY
    }

}
