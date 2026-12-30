/* 文件职责：保留异步矩形规划入口，读取既有连接后创建本次规划会话。 */
package net.shiroha233.roadweaver.planning;
import java.util.*;
import java.util.concurrent.CompletableFuture;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.generation.PublishedPavement;
import net.shiroha233.roadweaver.persistence.WorldDataProvider;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;

/** 编排异步矩形规划与已过滤连接的交付。 */
public final class AsyncPlanningOps {
    public static CompletableFuture<Void> planRectAsync(ServerLevel level, int minBlockX, int minBlockZ, int maxBlockX, int maxBlockZ) {
        return planRectAsync(
                level, minBlockX, minBlockZ, maxBlockX, maxBlockZ,
                ThreadPoolManager.TaskRole.PLANNING, false);
    }

    public static CompletableFuture<Void> planRectForChunkyAsync(
            ServerLevel level,
            int minBlockX,
            int minBlockZ,
            int maxBlockX,
            int maxBlockZ) {
        return planRectAsync(
                level, minBlockX, minBlockZ, maxBlockX, maxBlockZ,
                ThreadPoolManager.TaskRole.COORDINATOR, true);
    }

    static CompletableFuture<Void> planBatchForChunkyAsync(ServerLevel level, AdaptiveCandidateBounds.Rect bounds,
            List<RoadPlanningReadinessIndex.RegionKey> batch) {
        return plan(level, bounds.toArray(), ThreadPoolManager.TaskRole.COORDINATOR, true,
                ReadinessPlanningBatch.topologyCores(batch));
    }

    /** 创建一次自适应规划会话，核心范围保持完整，只有额外枚举余量随轮次调整。 */
    public static CompletableFuture<Void> planRectAsync(
            ServerLevel level,
            int minBlockX,
            int minBlockZ,
            int maxBlockX,
            int maxBlockZ,
            ThreadPoolManager.TaskRole taskRole,
            boolean requireCompletePaths) {
        int[] coreBounds = PlanningBoundsOps.normalizedBounds(minBlockX, minBlockZ, maxBlockX, maxBlockZ);
        return plan(level, coreBounds, taskRole, requireCompletePaths, List.of());
    }

    private static CompletableFuture<Void> plan(ServerLevel level, int[] coreBounds,
            ThreadPoolManager.TaskRole taskRole, boolean requireCompletePaths,
            List<AdaptiveCandidateBounds.Rect> topologyCores) {
        if (level == null || !Level.OVERWORLD.equals(level.dimension())) return CompletableFuture.completedFuture(null);
        long epoch = ThreadPoolManager.currentEpoch();
        final List<StructureConnection> existingSnapshot;
        {
            WorldDataProvider prov = WorldDataProvider.getInstance();
            List<StructureConnection> ex = prov.getStructureConnections(level);
            var current = ConnectionTopologyReconciler.reconcile(level, ex, List.of()).connections();
            existingSnapshot = PublishedPavement.planningView(level, current);
        }
        return new AdaptivePlanningSession(level, epoch, coreBounds, taskRole, requireCompletePaths,
                existingSnapshot, topologyCores).run();
    }
}
