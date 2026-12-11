/* 文件职责：为共同拓扑回放注入平坦地形，仍调用正式PipelinePlanner.plan。 */
package net.shiroha233.roadweaver.planning.impl;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightGrid;

import java.util.List;

/** 同包测试适配器只替换地形读取，布局、测地矩阵、限长和选树均经过生产入口。 */
public final class PipelineTopologyReplay {
    private PipelineTopologyReplay() {}

    public static List<StructureConnection> plan(List<BlockPos> points, int maxEdge, int step) {
        var planner = new PipelinePlanner(step, () -> request -> {
            int[] height = new int[request.sampleCount()];
            return new AccurateHeightGrid(request, height, height, height);
        });
        return planner.plan(points, maxEdge);
    }

    public static String source() {
        return PipelinePlanner.class.getProtectionDomain().getCodeSource().getLocation().toString();
    }
}
