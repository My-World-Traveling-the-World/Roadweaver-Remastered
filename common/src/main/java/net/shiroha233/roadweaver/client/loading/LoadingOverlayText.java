/* 文件职责：加载界面的纯展示逻辑（文本与数值派生）—— 不画任何东西、不碰 GuiGraphics。 */
package net.shiroha233.roadweaver.client.loading;

import java.util.Locale;

import net.minecraft.network.chat.Component;

import net.shiroha233.roadweaver.config.sub.TerrainSamplingMode;
import net.shiroha233.roadweaver.runtime.progress.InitialGenerationProgressSnapshot.RoutePhaseProgress;
import net.shiroha233.roadweaver.runtime.progress.InitialGenerationStage;

/** 将道路预热计数、内部操作和时长转换成可独立验证的界面文字，绘制入口按实际面板宽度排版。 */
public final class LoadingOverlayText {

    private LoadingOverlayText() {}

    /**
     * 把毫秒格式化成人看的时长。
     *
     * <p>约定：不足 60 秒写成 {@code 12s}，超过写成 {@code 1:05}。
     * 负数按 0 处理 —— 时钟回拨或计时器未初始化都可能产出负值，
     * 显示 {@code -1s} 会让玩家以为卡住了。</p>
     */
    public static String formatDuration(long millis) {
        long seconds = Math.max(0L, millis / 1000L);
        if (seconds >= 60L) {
            return String.format(Locale.ROOT, "%d:%02d", seconds / 60L, seconds % 60L);
        }
        return seconds + "s";
    }

    /**
     * 精确采样的剩余时间估算。
     *
     * <p>速率未知（≤0）时返回 {@code --} 而不是 0 —— 早期阶段速率为 0
     * 会让玩家看到「剩余 0 秒」然后一直等下去。</p>
     */
    public static String exactSamplingEta(double samplesPerSecond, long samplesTotal, long samplesDone) {
        if (samplesPerSecond <= 0.0) {
            return "--";
        }
        long remaining = Math.max(0L, samplesTotal - samplesDone);
        long seconds = (long) Math.ceil(remaining / samplesPerSecond);
        return formatDuration(seconds * 1000L);
    }

    /** 最近一批采样的速率（样本/秒）。没有批次数据时返回 {@code --}。 */
    public static String exactBatchRate(int lastBatchSamples, long lastBatchMillis) {
        if (lastBatchMillis <= 0L) {
            return "--";
        }
        return String.format(Locale.ROOT, "%.0f", lastBatchSamples * 1000.0 / lastBatchMillis);
    }

    /** 空值统一显示成 {@code -}，避免界面上出现 null。 */
    public static String printable(String value) {
        return value == null || value.isBlank() ? "-" : value;
    }

    /**
     * 设备名，回退到后端名。
     *
     * <p>OpenCL 可用但没枚举出设备名时，只显示后端（CPU / GPU）也比显示一个
     * 短横线有用 —— 玩家至少知道当前走的是哪条后端。</p>
     */
    public static String printableDevice(String deviceName, String backend) {
        String name = printable(deviceName);
        if (!"-".equals(name)) {
            return name;
        }
        return printable(backend);
    }

    /**
     * 把内部操作标识翻成玩家能看懂的状态。
     *
     * <h2>判定顺序是有意义的，不能重排</h2>
     * <p>{@code sampling_planning} 同时含有 sampling 与 planning，必须<b>先</b>
     * 判「两者都有」再判单个，否则永远只显示「采样中」。同理，后面的
     * {@code handed_to_candidate} / {@code retained_protected_gap} 这类长标识
     * 必须先于通用的 {@code candidate} / {@code complete} 判定。</p>
     */
    public static String statusLabel(String operation) {
        if (operation == null || operation.isBlank() || "idle".equals(operation)) return "-";
        String value = operation.toLowerCase(Locale.ROOT);
        if (value.contains("awaiting_candidate") || value.contains("pending_candidate")) return "待候补";
        if (value.equals("road_water_terrain_failed") || value.equals("road_structure_terrain_failed")) return "终验补采未完成";
        if (value.equals("road_water_terrain") || value.equals("road_structure_terrain")) return "补齐终验地形";
        if (value.equals("road_water_scan") || value.equals("road_water_fluid_scan")
                || value.equals("road_structure_scan") || value.endsWith("_validation")) return "终验中";
        if (value.equals("checking_attachment_approaches")) return "核对借道接坡";
        if (value.equals("selecting_attachments")) return "比较借道方案";
        if (value.contains("preparing")) return "准备中";
        if (value.contains("sampling") && value.contains("planning")) return "采样/规划中";
        if (value.contains("sampling") || value.contains("sample")) return "采样中";
        if (value.contains("planning") || value.contains("plan")) return "规划中";
        if (value.contains("computing") || value.contains("pathing")) return "规划中";
        if (value.contains("structure") || value.contains("corridor") || value.contains("obstacle")
                || value.contains("discovering")) return "规划中";
        if (value.contains("generating") || value.contains("generation") || value.contains("generate")) {
            return "生成中";
        }
        if (value.contains("waiting") || value.contains("queued")) return "等待中";
        if (value.contains("handed_to_candidate")) return "已转候补";
        if (value.contains("retained_protected_gap")) return "已保留保护间隙";
        if (value.contains("processing_final_roads")) return "最终道路处理中";
        if (value.contains("merging_final_network") || value.contains("finalizing_network")
                || value.contains("flushing_road_data")) return "最终网络收尾中";
        if (value.contains("no_candidate") || value.contains("candidate_unavailable")) return "无可用候补";
        if (value.contains("exhausted")) return "候补已耗尽";
        if (value.contains("finished") || value.contains("complete")) return "已完成";
        return operation;
    }

    /** 将启动期间持续展示的操作标识翻译为具体步骤，未登记的操作仍保留原标识供诊断。 */
    public static String operationLabel(String operation) {
        String value = printable(operation);
        return switch (value) {
            case "waiting_for_wall_prewarm" -> "等待长城完成";
            case "planning_coarse_topology" -> "根据粗地形选择连线";
            case "preparing_routes", "waiting_for_initial_routes" -> "准备本批路线";
            case "computing_coarse_paths" -> "计算本批粗路径与入口候选";
            case "sampling_coarse_tiles" -> "读取本批地形瓦片";
            case "generating", "generating_roads", "generating_original_routes" -> "精细生成本批道路";
            case "sampling" -> "采样本批地形";
            case "planning" -> "规划本批路线";
            case "road_exact_height" -> "采样道路精确高度";
            case "road_grade_repair" -> "求解道路纵坡";
            case "road_structure_snapshot_ready" -> "准备建筑保护与绕行";
            case "road_segment_build" -> "生成道路横断面";
            case "road_construction_height" -> "核对整幅道路挖填高度";
            case "road_construction_repair" -> "修复道路施工断面";
            case "road_water_validation" -> "核对道路水体与流体净空";
            case "road_structure_validation" -> "核对整幅建筑保护";
            case "road_structure_snapshot" -> "读取冻结建筑保护快照";
            case "road_structure_terrain" -> "补齐建筑终验地形列";
            case "road_structure_terrain_failed" -> "建筑终验地形补采未完成";
            case "road_structure_scan" -> "扫描整幅道路与建筑保护";
            case "road_water_fluid_scan" -> "读取已生成地形中的流体";
            case "road_water_terrain" -> "补齐水体终验地形列";
            case "road_water_terrain_failed" -> "水体终验地形补采未完成";
            case "road_water_scan" -> "扫描道路、桥面与隧道流体净空";
            case "road_span_extraction" -> "划分道路桥隧跨度";
            case "road_target_height_ready" -> "核对道路目标高程";
            case "discovering_structures" -> "扫描规划范围内的建筑";
            case "predicting_road_corridor_structures" -> "复查路线走廊建筑";
            case "checking_attachment_approaches" -> "核对借道接坡与交会";
            case "selecting_attachments" -> "比较借道方案并选择接入";
            case "road_finalizing" -> "定稿本批道路";
            case "merging_final_network" -> "合并路口并复核桥隧";
            case "finalizing_network", "flushing_road_data" -> "保存道路网络";
            default -> value;
        };
    }

    /** 地形采样模式的显示名。 */
    public static Component samplingModeLabel(TerrainSamplingMode mode) {
        return Component.translatable(
                "config.roadweaver.terrain_sampling_mode.option."
                        + mode.name().toLowerCase(Locale.ROOT));
    }

    /**
     * 「已用时间」那一行。
     *
     * <p>只显示已用时间、<b>不显示剩余估算</b>：早期阶段剩余时间不可靠，
     * 显示一个乱跳的数字比不显示更让人焦虑。这条取舍写在渲染器的注释里
     * 已经很久了，现在它有了测试。</p>
     */
    public static Component etaLine(long elapsedMillis) {
        return Component.translatable("gui.roadweaver.initgen.elapsed_only",
                formatDuration(elapsedMillis));
    }

    /**
     * 一条路线阶段的描述行。
     *
     * <p>状态优先级：生成中 &gt; 待处理（仅当不是生成中）&gt; 已完成但有失败
     * ⇒ 「已结束（含失败）」。最后一条是为了不把「部分失败」显示成「已完成」。</p>
     */
    public static Component routePhaseLine(String key, RoutePhaseProgress progress) {
        RoutePhaseProgress safe = progress == null ? RoutePhaseProgress.zero() : progress;
        String step = safe.samplingStep() > 0 ? Integer.toString(safe.samplingStep()) : "-";
        String status = routePhaseStatus(safe);
        return Component.translatable(key, safe.total(), safe.generating(), safe.done(), safe.failed(),
                safe.retained(), safe.handedOff(), safe.pending(), status, step);
    }

    /** 阶段操作与计数共同决定状态，空阶段和已结算阶段不继承上一次的采样提示。 */
    public static String routePhaseStatus(RoutePhaseProgress safe) {
        String status = statusLabel(safe.status());
        if (safe.total() == 0) return "-".equals(status) ? "未开始" : status;
        if (safe.generating() > 0) {
            if ("-".equals(status) || "已完成".equals(status) || status.equals(safe.status())) status = "生成中";
        } else if (safe.pending() == 0) {
            status = safe.failed() > 0 ? "已结束（含失败）"
                    : safe.handedOff() > 0 ? "已转交后续处理" : "已完成";
        } else if ("-".equals(status) || "已完成".equals(status)) {
            status = "待处理";
        }
        return status;
    }

    /** 只把真实经过的分支列入步进器，未来公共阶段保留空心节点。 */
    public static java.util.List<InitialGenerationStage> displayStages(java.util.List<InitialGenerationStage> visited) {
        var result = new java.util.ArrayList<InitialGenerationStage>(visited);
        for (var stage : java.util.List.of(InitialGenerationStage.ROAD_GENERATION,
                InitialGenerationStage.POST_PROCESSING, InitialGenerationStage.FINISHED)) {
            if (!result.contains(stage)) result.add(stage);
        }
        return java.util.List.copyOf(result);
    }

    /** 按阶段与回退原因计算详情行数，供渲染器确定面板高度。 */
    public static int detailLineCount(InitialGenerationStage stage, String fallbackReason) {
        boolean showDebug = stage == InitialGenerationStage.ROAD_GENERATION
                || stage == InitialGenerationStage.POST_PROCESSING;
        boolean showFallback = fallbackReason != null && !fallbackReason.isBlank();
        // 摘要、两段路线进度、模式、精度、设备、瓦片和吞吐率。
        return 8 + (showDebug ? 2 : 0) + (showFallback ? 1 : 0);
    }
}
