/* 文件职责：CPU 粗高度批量采样器。 */
package net.shiroha233.roadweaver.pathfinding.sampling;

import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.generation.InitialGenManager;
import net.shiroha233.roadweaver.runtime.progress.SamplingTelemetry;
import net.shiroha233.roadweaver.runtime.RuntimeLoadPolicy;
import java.util.concurrent.CancellationException;

/**
 * CPU 粗高度批量采样器。
 */
public final class CpuCoarseHeightBatchSampler implements CoarseHeightBatchSampler {
    private final FastHeightSampler sampler;

    private CpuCoarseHeightBatchSampler(FastHeightSampler sampler) {
        this.sampler = sampler;
    }

    public static CpuCoarseHeightBatchSampler create(ServerLevel level) {
        return new CpuCoarseHeightBatchSampler(FastHeightSampler.create(level));
    }

    @Override
    public int[] sampleHeights(CoarseHeightBatchRequest request) {
        return sample(request, true);
    }

    /** GPU结果对照只读取CPU参照，不重复登记交付样本。 */
    public int[] sampleHeightsForValidation(CoarseHeightBatchRequest request) {
        return sample(request, false);
    }

    private int[] sample(CoarseHeightBatchRequest request, boolean reportBatch) {
        long startedAt = System.currentTimeMillis();
        int[] heights = new int[request.sampleCount()];
        boolean initialGeneration = InitialGenManager.isActive()
                || RuntimeLoadPolicy.isChunkyPreflightActive();
        for (int z = 0; z < request.sampleHeight(); z++) {
            if (Thread.currentThread().isInterrupted()) throw new CancellationException("CPU 粗采样已中断");
            RuntimeLoadPolicy.beforeBackgroundUnit(initialGeneration);
            if (Thread.currentThread().isInterrupted()) throw new CancellationException("CPU 粗采样已中断");
            int blockZ = request.blockZAt(z);
            for (int x = 0; x < request.sampleWidth(); x++) {
                int blockX = request.blockXAt(x);
                heights[z * request.sampleWidth() + x] = sampler.sampleHeight(blockX, blockZ);
            }
        }
        if (reportBatch) SamplingTelemetry.recordSampleBatch("CPU", request.sampleCount(),
                System.currentTimeMillis() - startedAt, "CPU", null);
        return heights;
    }

    @Override
    public void close() {
        sampler.clearCache();
    }
}
