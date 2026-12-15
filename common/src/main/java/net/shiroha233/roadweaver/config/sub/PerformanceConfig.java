/* 文件职责：保存线程调度与 OpenCL 地形采样性能配置。 */
package net.shiroha233.roadweaver.config.sub;

import net.shiroha233.roadweaver.config.SubConfig;
import net.shiroha233.roadweaver.core.constants.RoadConstants;

/**
 * 性能与线程配置
 */
public final class PerformanceConfig implements SubConfig {
    /** 零值交给硬件策略选择普通工作线程上限，避免把自动预算误作禁用。 */
    private int sharedWorkerThreads = 0;
    /** 零值使用硬件自适应开局预算，避免写死某台机器的并行度。 */
    private int initialGenerationThreads = 0;
    /** 开局先交付出生点到村庄的道路，其余初始连接按游玩期预算继续。 */
    private boolean spawnFirst = true;
    /** 限制开局结束后的普通道路在途任务数，控制后台工作积压。 */
    private int maxConcurrentGenerations = 3;
    /** 单独限制空闲低优先级任务，避免其占满普通道路通道。 */
    private int idleConcurrentGenerations = 1;

    // 手绘优先的暂停豁免、并发与持续时间均由配置决定。

    /** 是否启用手绘路线施工优先（关掉则完全退回让路规则）。 */
    private boolean playerRoutePriorityEnabled = true;

    /** 手绘优先可豁免的PauseKind名称，以逗号分隔；默认允许交互、恢复和跑图，其他暂停原因仍生效。 */
    private String playerRoutePriorityExemptPauseReasons =
            "PLAYER_INTERACTION,RECOVERY,PLAYER_TRAVEL";

    /** 手绘优先的并发上限，零值沿用普通道路并发配置。 */
    private int playerRoutePriorityMaxThreads = 0;

    /** 手绘优先持续上限，单位分钟；零值持续到任务结算。 */
    private int playerRoutePriorityHardLimitMinutes = 10;

    private int threadDutyCycle = RoadConstants.DEFAULT_DUTY_CYCLE;
    private boolean idleGenerationEnabled = false;
    private int idleThreadDutyCycle = 20;
    /** 粗采样GPU入口仍受运行压力预算约束；不要与已废弃的精确GPU开关混淆。 */
    private boolean openclCoarseSamplingEnabled = true;
    private String openclDevicePreference = "AUTO";
    private int openclMinSamples = 1024;
    private boolean openclValidateSamples = false;
    /** 游玩期粗采样GPU请求上限；零值由运行策略决定。 */
    private int openclCoarseGpuConcurrencyCap = 0;
    /** 普通游玩默认用CPU粗采样，避免GPU突发影响前台；开局和Chunky走各自预算。 */
    private boolean runtimeCoarseUseCpuInGameplay = true;
    /**
     * 五态策略 · 挂机(idle)态 GPU 粗采样并发上限;0 = 沿用硬件/自动推导。
     * 仅在普通游玩且玩家长时间静止(非开局、非 Chunky)时生效。
     */
    private int runtimeCoarseMaxThreads = 2;
    /** 五态策略 · 压力态(前台保护/Chunky 运行)GPU 粗采样并发下限。 */
    private int runtimeCoarseMinThreads = 1;
    /** 五态策略 · 挂机态两次 GPU 粗采样提交之间的最小间隔;0 = 不限。 */
    private int runtimeCoarseGpuMinIntervalMs = 1500;
    /** 普通游玩活跃期间GPU粗采样的最小提交间隔，单位毫秒，零值不限。 */
    private int runtimeCoarseGpuActiveMinIntervalMs = 1500;
    /** 地图打开时暂停GPU粗采样，为地图渲染释放设备提交时间。 */
    private boolean pauseCoarseGpuWhileMapOpen = true;
    /**
     * 任意客户端界面打开时暂停GPU粗采样，包含聊天栏。关闭此项时仍由独立地图选项控制地图让路。
     */
    private boolean pauseCoarseGpuWhileGuiOpen = true;
    /** 普通游玩的结构解析与粗采样共享线程上限，零值不限；开局与Chunky阶段使用各自预算。 */
    private int gameplayThreadCap = 2;
    /**
     * 沿Z轴将高度采样拆为独立横带，在带间检查让路信号，缩短玩家交互等待。每个样本的坐标与临时缓冲独立，拆分保持采样结果。
     */
    private int coarseHeightBandCount = 4;
    /** 五态策略 · 一条道路完成后,下一次低优先级道路/区域规划的最小间隔;0 = 不限。 */
    private int runtimeRoadCompletionMinIntervalMs = 1500;
    /** 可用显存预算比例，优先按全卡空闲显存计算，读取失败时按设备总显存估计。 */
    private double gpuBudgetFreeFraction = 0.70;
    /** 显存预算的绝对上限，单位MiB，与比例预算共同限制单批申请；零值取消绝对封顶。 */
    private int gpuBudgetHardCapMiB = 4096;

    @Override
    public void sanitize() {
        sharedWorkerThreads = sanitizeOptionalThreadCap(sharedWorkerThreads);
        initialGenerationThreads = sanitizeInitialGenerationThreads(initialGenerationThreads);
        maxConcurrentGenerations = Math.max(1, Math.min(128, maxConcurrentGenerations));
        idleConcurrentGenerations = Math.max(1, Math.min(128, idleConcurrentGenerations));
        // 手绘优先配置
        if (playerRoutePriorityExemptPauseReasons == null) {
            playerRoutePriorityExemptPauseReasons = "PLAYER_INTERACTION,RECOVERY,PLAYER_TRAVEL";
        }
        // 零值自动，显式并发范围为1至128。
        playerRoutePriorityMaxThreads = (playerRoutePriorityMaxThreads <= 0)
                ? 0 : Math.max(1, Math.min(128, playerRoutePriorityMaxThreads));
        // 0 = 不限；负值当 0
        playerRoutePriorityHardLimitMinutes = Math.max(0, playerRoutePriorityHardLimitMinutes);
        if (threadDutyCycle < RoadConstants.DUTY_CYCLE_MIN || threadDutyCycle > RoadConstants.DUTY_CYCLE_MAX) {
            threadDutyCycle = RoadConstants.DEFAULT_DUTY_CYCLE;
        }
        if (idleThreadDutyCycle < RoadConstants.DUTY_CYCLE_MIN || idleThreadDutyCycle > RoadConstants.DUTY_CYCLE_MAX) {
            idleThreadDutyCycle = 20;
        }
        openclDevicePreference = normalizeOpenCLDevicePreference(openclDevicePreference);
        openclMinSamples = Math.max(0, Math.min(RoadConstants.COARSE_REGION_MAX_SAMPLES, openclMinSamples));
        openclCoarseGpuConcurrencyCap = sanitizeGpuConcurrencyCap(openclCoarseGpuConcurrencyCap);
        runtimeCoarseMaxThreads = sanitizeGpuConcurrencyCap(runtimeCoarseMaxThreads);
        runtimeCoarseMinThreads = Math.max(1, Math.min(16, runtimeCoarseMinThreads));
        runtimeCoarseGpuMinIntervalMs = Math.max(0, Math.min(60_000, runtimeCoarseGpuMinIntervalMs));
        runtimeCoarseGpuActiveMinIntervalMs = Math.max(0, Math.min(60_000, runtimeCoarseGpuActiveMinIntervalMs));
        gameplayThreadCap = Math.max(0, Math.min(16, gameplayThreadCap));
        coarseHeightBandCount = Math.max(1, Math.min(64, coarseHeightBandCount));
        runtimeRoadCompletionMinIntervalMs = Math.max(0, Math.min(60_000, runtimeRoadCompletionMinIntervalMs));
        gpuBudgetFreeFraction = sanitizeGpuBudgetFraction(gpuBudgetFreeFraction);
        gpuBudgetHardCapMiB = Math.max(0, Math.min(65536, gpuBudgetHardCapMiB));
    }

    @Override
    public PerformanceConfig snapshot() {
        PerformanceConfig copy = new PerformanceConfig();
        copy.sharedWorkerThreads = this.sharedWorkerThreads;
        copy.initialGenerationThreads = this.initialGenerationThreads;
        copy.spawnFirst = this.spawnFirst;
        copy.maxConcurrentGenerations = this.maxConcurrentGenerations;
        copy.idleConcurrentGenerations = this.idleConcurrentGenerations;
        // 手绘优先配置
        copy.playerRoutePriorityEnabled = this.playerRoutePriorityEnabled;
        copy.playerRoutePriorityExemptPauseReasons = this.playerRoutePriorityExemptPauseReasons;
        copy.playerRoutePriorityMaxThreads = this.playerRoutePriorityMaxThreads;
        copy.playerRoutePriorityHardLimitMinutes = this.playerRoutePriorityHardLimitMinutes;
        copy.threadDutyCycle = this.threadDutyCycle;
        copy.idleGenerationEnabled = this.idleGenerationEnabled;
        copy.idleThreadDutyCycle = this.idleThreadDutyCycle;
        copy.openclCoarseSamplingEnabled = this.openclCoarseSamplingEnabled;
        copy.openclDevicePreference = this.openclDevicePreference;
        copy.openclMinSamples = this.openclMinSamples;
        copy.openclValidateSamples = this.openclValidateSamples;
        copy.openclCoarseGpuConcurrencyCap = this.openclCoarseGpuConcurrencyCap;
        copy.runtimeCoarseUseCpuInGameplay = this.runtimeCoarseUseCpuInGameplay;
        copy.runtimeCoarseMaxThreads = this.runtimeCoarseMaxThreads;
        copy.runtimeCoarseMinThreads = this.runtimeCoarseMinThreads;
        copy.runtimeCoarseGpuMinIntervalMs = this.runtimeCoarseGpuMinIntervalMs;
        copy.runtimeCoarseGpuActiveMinIntervalMs = this.runtimeCoarseGpuActiveMinIntervalMs;
        copy.pauseCoarseGpuWhileMapOpen = this.pauseCoarseGpuWhileMapOpen;
        copy.pauseCoarseGpuWhileGuiOpen = this.pauseCoarseGpuWhileGuiOpen;
        copy.gameplayThreadCap = this.gameplayThreadCap;
        copy.coarseHeightBandCount = this.coarseHeightBandCount;
        copy.runtimeRoadCompletionMinIntervalMs = this.runtimeRoadCompletionMinIntervalMs;
        copy.gpuBudgetFreeFraction = this.gpuBudgetFreeFraction;
        copy.gpuBudgetHardCapMiB = this.gpuBudgetHardCapMiB;
        return copy;
    }

    public int sharedWorkerThreads() { return sharedWorkerThreads; }
    public void setSharedWorkerThreads(int v) { this.sharedWorkerThreads = sanitizeOptionalThreadCap(v); }
    public int initialGenerationThreads() { return initialGenerationThreads; }
    public void setInitialGenerationThreads(int v) { this.initialGenerationThreads = sanitizeInitialGenerationThreads(v); }
    public boolean spawnFirst() { return spawnFirst; }
    public void setSpawnFirst(boolean value) { spawnFirst = value; }
    public int maxConcurrentGenerations() { return maxConcurrentGenerations; }
    public void setMaxConcurrentGenerations(int v) { this.maxConcurrentGenerations = Math.max(1, Math.min(128, v)); }

    // 手绘路线优先配置
    public boolean playerRoutePriorityEnabled() { return playerRoutePriorityEnabled; }
    public void setPlayerRoutePriorityEnabled(boolean v) { this.playerRoutePriorityEnabled = v; }
    public String playerRoutePriorityExemptPauseReasons() { return playerRoutePriorityExemptPauseReasons; }
    public void setPlayerRoutePriorityExemptPauseReasons(String v) { this.playerRoutePriorityExemptPauseReasons = v; }
    public int playerRoutePriorityMaxThreads() { return playerRoutePriorityMaxThreads; }
    public void setPlayerRoutePriorityMaxThreads(int v) {
        this.playerRoutePriorityMaxThreads = (v <= 0) ? 0 : Math.max(1, Math.min(128, v));
    }
    public int playerRoutePriorityHardLimitMinutes() { return playerRoutePriorityHardLimitMinutes; }
    public void setPlayerRoutePriorityHardLimitMinutes(int v) { this.playerRoutePriorityHardLimitMinutes = Math.max(0, v); }
    public int idleConcurrentGenerations() { return idleConcurrentGenerations; }
    public void setIdleConcurrentGenerations(int v) { this.idleConcurrentGenerations = Math.max(1, Math.min(128, v)); }
    public int threadDutyCycle() { return threadDutyCycle; }
    public void setThreadDutyCycle(int v) { this.threadDutyCycle = Math.max(RoadConstants.DUTY_CYCLE_MIN, Math.min(RoadConstants.DUTY_CYCLE_MAX, v)); }
    public boolean idleGenerationEnabled() { return idleGenerationEnabled; }
    public void setIdleGenerationEnabled(boolean v) { this.idleGenerationEnabled = v; }
    public int idleThreadDutyCycle() { return idleThreadDutyCycle; }
    public void setIdleThreadDutyCycle(int v) { this.idleThreadDutyCycle = Math.max(RoadConstants.DUTY_CYCLE_MIN, Math.min(RoadConstants.DUTY_CYCLE_MAX, v)); }
    public boolean openclCoarseSamplingEnabled() { return openclCoarseSamplingEnabled; }
    public void setOpenclCoarseSamplingEnabled(boolean v) { this.openclCoarseSamplingEnabled = v; }
    public String openclDevicePreference() { return normalizeOpenCLDevicePreference(openclDevicePreference); }
    public void setOpenclDevicePreference(String v) { this.openclDevicePreference = normalizeOpenCLDevicePreference(v); }
    public int openclMinSamples() { return Math.max(0, openclMinSamples); }
    public void setOpenclMinSamples(int v) { this.openclMinSamples = Math.max(0, Math.min(RoadConstants.COARSE_REGION_MAX_SAMPLES, v)); }
    public boolean openclValidateSamples() { return openclValidateSamples; }
    public void setOpenclValidateSamples(boolean v) { this.openclValidateSamples = v; }
    public int openclCoarseGpuConcurrencyCap() { return openclCoarseGpuConcurrencyCap; }
    public boolean runtimeCoarseUseCpuInGameplay() { return runtimeCoarseUseCpuInGameplay; }
    public void setRuntimeCoarseUseCpuInGameplay(boolean v) { this.runtimeCoarseUseCpuInGameplay = v; }
    public int runtimeCoarseMaxThreads() { return runtimeCoarseMaxThreads; }
    public void setRuntimeCoarseMaxThreads(int v) { this.runtimeCoarseMaxThreads = sanitizeGpuConcurrencyCap(v); }
    public int runtimeCoarseMinThreads() { return runtimeCoarseMinThreads; }
    public void setRuntimeCoarseMinThreads(int v) { this.runtimeCoarseMinThreads = Math.max(1, Math.min(16, v)); }
    public int runtimeCoarseGpuMinIntervalMs() { return runtimeCoarseGpuMinIntervalMs; }
    public void setRuntimeCoarseGpuMinIntervalMs(int v) { this.runtimeCoarseGpuMinIntervalMs = Math.max(0, Math.min(60_000, v)); }
    public int runtimeCoarseGpuActiveMinIntervalMs() { return runtimeCoarseGpuActiveMinIntervalMs; }
    public void setRuntimeCoarseGpuActiveMinIntervalMs(int v) { this.runtimeCoarseGpuActiveMinIntervalMs = Math.max(0, Math.min(60_000, v)); }
    public boolean pauseCoarseGpuWhileMapOpen() { return pauseCoarseGpuWhileMapOpen; }
    public void setPauseCoarseGpuWhileMapOpen(boolean v) { this.pauseCoarseGpuWhileMapOpen = v; }
    public boolean pauseCoarseGpuWhileGuiOpen() { return pauseCoarseGpuWhileGuiOpen; }
    public void setPauseCoarseGpuWhileGuiOpen(boolean v) { this.pauseCoarseGpuWhileGuiOpen = v; }
    public int gameplayThreadCap() { return gameplayThreadCap; }
    public void setGameplayThreadCap(int v) { this.gameplayThreadCap = Math.max(0, Math.min(16, v)); }
    public int coarseHeightBandCount() { return Math.max(1, Math.min(64, coarseHeightBandCount)); }
    public void setCoarseHeightBandCount(int v) { this.coarseHeightBandCount = Math.max(1, Math.min(64, v)); }
    public int runtimeRoadCompletionMinIntervalMs() { return runtimeRoadCompletionMinIntervalMs; }
    public void setRuntimeRoadCompletionMinIntervalMs(int v) { this.runtimeRoadCompletionMinIntervalMs = Math.max(0, Math.min(60_000, v)); }
    public double gpuBudgetFreeFraction() { return sanitizeGpuBudgetFraction(gpuBudgetFreeFraction); }
    public void setGpuBudgetFreeFraction(double v) { this.gpuBudgetFreeFraction = sanitizeGpuBudgetFraction(v); }
    public int gpuBudgetHardCapMiB() { return Math.max(0, gpuBudgetHardCapMiB); }
    public void setGpuBudgetHardCapMiB(int v) { this.gpuBudgetHardCapMiB = Math.max(0, Math.min(65536, v)); }
    /** 硬上限换算成字节；0 表示不设上限。 */
    public long gpuBudgetHardCapBytes() {
        long mib = Math.max(0, gpuBudgetHardCapMiB);
        return mib == 0L ? 0L : mib * 1024L * 1024L;
    }
    public void setOpenclCoarseGpuConcurrencyCap(int v) { this.openclCoarseGpuConcurrencyCap = sanitizeGpuConcurrencyCap(v); }

    public boolean shouldThrottle() { return threadDutyCycle < RoadConstants.DUTY_CYCLE_MAX; }

    private static int sanitizeInitialGenerationThreads(int value) {
        if (value <= 0) return 0;
        return Math.max(1, Math.min(RoadConstants.COMPUTE_THREADS_MAX, value));
    }

    private static int sanitizeOptionalThreadCap(int value) {
        if (value <= 0) return 0;
        return Math.max(1, Math.min(RoadConstants.COMPUTE_THREADS_MAX, value));
    }

    private static int sanitizeGpuConcurrencyCap(int value) {
        return Math.max(0, Math.min(16, value));
    }

    /** 空闲显存占比必须落在 (0, 1]；越界或 NaN 回到默认 0.70。 */
    private static double sanitizeGpuBudgetFraction(double value) {
        if (Double.isNaN(value) || value <= 0.0D || value > 1.0D) return 0.70D;
        return value;
    }

    private static String normalizeOpenCLDevicePreference(String value) {
        if (value == null || value.isBlank()) {
            return "AUTO";
        }
        String normalized = value.trim().toUpperCase(java.util.Locale.ROOT);
        return switch (normalized) {
            case "AUTO", "GPU", "CPU" -> normalized;
            default -> "AUTO";
        };
    }
}
