/* 文件职责：汇总未知端点的有效来路并协商共享接近高度。 */
package net.shiroha233.roadweaver.planning;

import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.function.ToIntFunction;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.util.TaskFailures;

/** 汇总同一未知端点的有效来路，采样失败的方向不参与共享高度协商。 */
final class UnknownEndpointApproaches {
    private static final int WINDOW_STATIONS = 16;
    private int[] envelope;
    private int agreed = Integer.MAX_VALUE;
    private int lowest = Integer.MAX_VALUE;

    /** 缓存保存原路径方向，按实际站序两端与目标端点的距离选择接近窗口。 */
    void add(List<BlockPos> path, BlockPos endpoint, ToIntFunction<BlockPos> surfaceHeight) {
        if (path.size() < 2) return;
        var first = path.getFirst();
        var last = path.getLast();
        long firstX = (long) first.getX() - endpoint.getX();
        long firstZ = (long) first.getZ() - endpoint.getZ();
        long lastX = (long) last.getX() - endpoint.getX();
        long lastZ = (long) last.getZ() - endpoint.getZ();
        add(path, lastX * lastX + lastZ * lastZ < firstX * firstX + firstZ * firstZ, surfaceHeight);
    }

    void add(List<BlockPos> path, boolean tail, ToIntFunction<BlockPos> surfaceHeight) {
        if (path.size() < 2) return;
        int[] heights = new int[Math.min(WINDOW_STATIONS, path.size())];
        try {
            for (int i = 0; i < heights.length; i++) {
                BlockPos point = path.get(tail ? path.size() - 1 - i : i);
                if (point == null) return;
                heights[i] = surfaceHeight.applyAsInt(point);
            }
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (RuntimeException failure) {
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            // 整个方向采样完成后才合入，避免半份数据改变其它道路的入口高度。
            return;
        }
        for (int i = 0; i < heights.length; i++) {
            agreed = Math.min(agreed, heights[i] + i);
            lowest = Math.min(lowest, heights[i]);
        }
        if (envelope == null) {
            envelope = heights;
        } else {
            for (int i = 0; i < Math.min(envelope.length, heights.length); i++) {
                envelope[i] = Math.min(envelope[i], heights[i]);
            }
        }
    }

    /** 无有效来路时返回空引用，交由正式精采决定入口。 */
    int[] sharedProfile() {
        if (envelope == null) return null;
        int[] shared = new int[envelope.length];
        shared[0] = agreed;
        for (int i = 1; i < shared.length; i++) {
            shared[i] = Math.max(shared[i - 1] - 1, Math.min(shared[i - 1] + 1, envelope[i]));
        }
        return shared;
    }

    int lowest() {
        return lowest;
    }
}
