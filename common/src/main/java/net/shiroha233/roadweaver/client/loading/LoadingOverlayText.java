/* 文件职责：加载界面的纯展示逻辑（文本与数值派生）—— 不画任何东西、不碰 GuiGraphics。 */
package net.shiroha233.roadweaver.client.loading;

import net.minecraft.network.chat.Component;

import net.shiroha233.roadweaver.runtime.progress.InitialGenerationStage;

/** 在加载卡片上显示真实执行的阶段和当前操作。 */
public final class LoadingOverlayText {

    private LoadingOverlayText() {}

    /** 操作有时带动态步长。未登记的操作沿用本阶段说明，内部标识只写入日志。 */
    static Component operation(String state, String fallback) {
        String key = switch (state == null ? "" : state) {
            case "waiting_for_wall_prewarm" -> "op.waiting_for_wall_prewarm";
            case "planning_coarse_topology" -> "op.planning_coarse_topology";
            case "preparing_routes", "waiting_for_initial_routes" -> "op.preparing_routes";
            case "computing_coarse_paths" -> "op.computing_coarse_paths";
            case "sampling_coarse_tiles" -> "op.sampling_coarse_tiles";
            case "generating", "generating_roads", "generating_original_routes" -> "op.generating";
            case "sampling" -> "op.sampling";
            case "planning" -> "op.planning";
            case "road_exact_height" -> "op.road_exact_height";
            case "road_grade_repair" -> "op.road_grade_repair";
            case "road_structure_snapshot_ready" -> "op.road_structure_snapshot_ready";
            case "road_segment_build" -> "op.road_segment_build";
            case "road_construction_height" -> "op.road_construction_height";
            case "road_construction_repair" -> "op.road_construction_repair";
            case "road_water_validation" -> "op.road_water_validation";
            case "road_structure_validation" -> "op.road_structure_validation";
            case "road_structure_snapshot" -> "op.road_structure_snapshot";
            case "road_structure_terrain" -> "op.road_structure_terrain";
            case "road_structure_terrain_failed" -> "op.road_structure_terrain_failed";
            case "road_structure_scan" -> "op.road_structure_scan";
            case "road_water_fluid_scan" -> "op.road_water_fluid_scan";
            case "road_water_terrain" -> "op.road_water_terrain";
            case "road_water_terrain_failed" -> "op.road_water_terrain_failed";
            case "road_water_scan" -> "op.road_water_scan";
            case "road_span_extraction" -> "op.road_span_extraction";
            case "road_target_height_ready" -> "op.road_target_height_ready";
            case "discovering_structures" -> "op.discovering_structures";
            case "predicting_road_corridor_structures" -> "op.predicting_road_corridor_structures";
            case "checking_attachment_approaches" -> "op.checking_attachment_approaches";
            case "selecting_attachments" -> "op.selecting_attachments";
            case "road_finalizing" -> "op.road_finalizing";
            case "merging_final_network" -> "op.merging_final_network";
            case "finalizing_network", "flushing_road_data" -> "op.finalizing_network";
            case "loading_exact_structure_starts" -> "op.loading_exact_structure_starts";
            case "processing_final_roads" -> "op.processing_final_roads";
            case "saving_final_network" -> "op.saving_final_network";
            default -> fallback;
        };
        return RoadLoadingPanel.text(key);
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
