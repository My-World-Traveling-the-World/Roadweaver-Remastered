/* 文件职责：将粗地形采样进度适配到初始道路生成进度。 */
package net.shiroha233.roadweaver.runtime.progress;

import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainSamplingProgress;
import java.util.function.BooleanSupplier;

/**
 * 初始道路生成阶段使用的粗采样进度适配器。
 */
public enum InitialGenerationCoarseSamplingProgress implements CoarseTerrainSamplingProgress {
    INSTANCE;

    /** 先累计瓦片，结构先完成时展示尚未采完的瓦片进度，避免覆盖正在解析的结构计数。 */
    public static CoarseTerrainSamplingProgress alongsideStructures(BooleanSupplier snapshotsReady) {
        return new CoarseTerrainSamplingProgress() {
            private boolean displayed;

            @Override public void onPlan(int totalTiles, long totalSamples) {
                SamplingTelemetry.setTilePlan(totalTiles, totalSamples, null);
                showWhenReady();
            }

            @Override public void onTileCompleted(int completedTiles, int totalTiles) {
                SamplingTelemetry.recordTileLoaded();
                showWhenReady();
            }

            private void showWhenReady() {
                if (!displayed && snapshotsReady.getAsBoolean()) {
                    SamplingTelemetry.enterStage(InitialGenerationStage.COARSE_SAMPLING, "sampling_coarse_tiles");
                    displayed = true;
                }
            }
        };
    }

    @Override
    public void onPlan(int totalTiles, long totalSamples) {
        SamplingTelemetry.enterStage(
                InitialGenerationStage.COARSE_SAMPLING, "sampling_coarse_tiles");
        SamplingTelemetry.setTilePlan(
                totalTiles, totalSamples, "sampling_coarse_tiles");
    }

    @Override
    public void onTileCompleted(int completedTiles, int totalTiles) {
        SamplingTelemetry.recordTileLoaded();
    }
}
