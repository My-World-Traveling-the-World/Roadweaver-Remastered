/* 文件职责：加载界面的纯展示逻辑（文本与数值派生）—— 不画任何东西、不碰 GuiGraphics。 */
package net.shiroha233.roadweaver.client.loading;

import java.util.Locale;

import net.minecraft.network.chat.Component;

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

    /** 空值统一显示成 {@code -}，避免界面上出现 null。 */
    private static String printable(String value) {
        return value == null || value.isBlank() ? "-" : value;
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

    /** 只把真实经过的分支列入步进器，未来公共阶段保留空心节点。 */
    public static java.util.List<InitialGenerationStage> displayStages(java.util.List<InitialGenerationStage> visited) {
        var result = new java.util.ArrayList<InitialGenerationStage>(visited);
        for (var stage : java.util.List.of(InitialGenerationStage.ROAD_GENERATION,
                InitialGenerationStage.POST_PROCESSING, InitialGenerationStage.FINISHED)) {
            if (!result.contains(stage)) result.add(stage);
        }
        return java.util.List.copyOf(result);
    }
}
