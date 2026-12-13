/* 文件职责：让存档列高回放直接复用正式道路的求高及恢复阶段，生产入口保持原有可见性。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.lang.reflect.InvocationTargetException;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.pathfinding.impl.CorridorBan;
import java.util.ArrayList;
import java.util.List;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileSolverMode;

/**
 * 仅测试使用的阶段桥。反射绑定依赖当前 Road 私有阶段的名称和参数，接口变化由回放测试发现。
 * 求高回调、跨度细化和恢复预算仍由正式实现提供，桥只转换本轮输入输出。
 */
public final class SavedRoadProfileStages {
    private SavedRoadProfileStages() {}

    public static int bridgeDepth(Road owner) {
        return owner.routeBridgeMinWaterDepth();
    }

    public static RoadData reconcile(Road owner, RoadData road, TerrainSamplingCache cache,
            PathTerrainField terrain, StreamsReflowingCompat.SamplingSession streams) {
        return owner.reconcileSpans(road, cache, terrain, streams);
    }

    /** 自由端点也沿用同一份道路级跨度提取上下文。 */
    public static RoadData unbound(Road owner, RoadData road, ServerLevel level, TerrainSamplingCache cache,
            PathTerrainField terrain, StreamsReflowingCompat.SamplingSession streams) {
        var segments = road.roadSegmentList();
        var spans = owner.extractPhysicalSpans(segments, level, cache, terrain, streams);
        var heights = owner.computeTargetY(segments, new ArrayList<>(spans), cache, terrain, streams);
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                segments, spans, heights, road.ownerA2dKey(), road.ownerB2dKey());
    }

    /** 使用回放已安装的结构快照，与自动道路共用长回环候选。 */
    public static List<BlockPos> shorten(List<BlockPos> path, int width, ServerLevel level, CorridorBan ban) {
        return AutomaticRouteLoops.shorten(path, width, level, ban);
    }

    /** 自动道路复用正式的候选排序、重建和验收流程。 */
    public static RoadData improve(Road owner, RoadData road, TerrainSamplingCache cache,
            StreamsReflowingCompat.SamplingSession streams) {
        return owner.improveAutomaticRoute(road, cache, streams);
    }

    /** 正式首稿包含物理选洞、末次求坡和站位规范化，随后交还同一批跨度与高度。 */
    public static RoadData initial(Road owner, RoadData template, TerrainSamplingCache cache,
            PathTerrainField terrain, StreamsReflowingCompat.SamplingSession streams) {
        var profile = (RoadProfileRecovery.Profile) invoke(owner, "prepareInitialRoadProfile",
                new Class<?>[]{List.class, TerrainSamplingCache.class, PathTerrainField.class,
                        StreamsReflowingCompat.SamplingSession.class, SegmentPaver.PavementMode.class,
                        RoadData.class, boolean.class},
                template.roadSegmentList(), cache, terrain, streams, SegmentPaver.pavementMode(template), template,
                ProfileSolverMode.fromProperty() == ProfileSolverMode.LEGACY);
        return profile == null ? null : RoadProfileRecovery.withProfile(template, profile);
    }

    /** 最终全幅恢复沿用正式平台、走廊候选和局部改线，真实无解与缺少地形输入分别上抛。 */
    public static RoadData recoverFootprint(Road owner, RoadData road, TerrainSamplingCache cache,
            PathTerrainField terrain, StreamsReflowingCompat.SamplingSession streams) {
        return (RoadData) invoke(owner, "repairPostprocessedFootprint",
                new Class<?>[]{RoadData.class, TerrainSamplingCache.class, PathTerrainField.class,
                        StreamsReflowingCompat.SamplingSession.class}, road, cache, terrain, streams);
    }

    /** 包内真实求坡入口保留逐候选的物理隧道选择，供对照夹具单独定位回调差异。 */
    public static List<Integer> physicalProfile(Road owner, RoadData road, TerrainSamplingCache cache,
            PathTerrainField terrain, StreamsReflowingCompat.SamplingSession streams) {
        return owner.computeTargetY(road.roadSegmentList(), new ArrayList<>(road.spans()), cache, terrain, streams);
    }

    private static Object invoke(Road owner, String name, Class<?>[] types, Object... arguments) {
        try {
            var method = Road.class.getDeclaredMethod(name, types);
            method.setAccessible(true);
            return method.invoke(owner, arguments);
        } catch (InvocationTargetException wrapped) {
            // 取消和真实规划拒绝必须保持原异常身份，不能被反射包装成普通测试失败。
            var cause = wrapped.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            if (cause instanceof Error fatal) throw fatal;
            throw new IllegalStateException("正式道路阶段抛出受检异常，阶段 " + name, cause);
        } catch (ReflectiveOperationException mismatch) {
            throw new IllegalStateException("存档回放与正式道路阶段签名不一致，阶段 " + name, mismatch);
        }
    }
}
