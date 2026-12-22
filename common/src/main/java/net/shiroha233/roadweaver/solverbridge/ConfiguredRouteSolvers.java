/* 文件职责：把配置快照翻译为数学内核参数，保持度量层和弹性带不依赖配置服务。 */
package net.shiroha233.roadweaver.solverbridge;

import net.shiroha233.roadweaver.band.ElasticBandSolver;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.metric.FinslerMetric;
import net.shiroha233.roadweaver.metric.ObstacleField;
import net.shiroha233.roadweaver.metric.TerrainField;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;

/** 拓扑与逐路选线共用参数入口，防止菜单只接到其中一条生产链。 */
public final class ConfiguredRouteSolvers {
    private ConfiguredRouteSolvers() {}

    public static FinslerMetric metric(PathfindingCostConfig config, TerrainField terrain,
                                       ObstacleField obstacles, FinslerMetric.CostScale scale,
                                       FinslerMetric.EdgeBlock block) {
        // 接收已发布的任务快照，不在数学循环中重复读取全局可变配置。
        return new FinslerMetric(terrain, obstacles, config.finslerGradeWeight(),
                config.finslerObstacleWeight(), scale, block);
    }

    /**
     * 开局选边只读粗网格。路幅小于网格间距时按路肩到中心的距离折算高差，
     * 否则直接查路幅内的采样列。分别看两侧，避免左右高坎在中心差分中抵消。
     * 超限只提高代价，保留窄口、架桥和穿山的机会。
     */
    public static FinslerMetric.CostScale shoulderCost(TerrainField terrain, int width) {
        int radius = width / 2;
        if (radius == 0) return null;
        int step = terrain.step();
        int reach = Math.max(step, radius / step * step);
        var probes = new java.util.ArrayList<ShoulderProbe>();
        for (int dz = -reach; dz <= reach; dz += step) {
            for (int dx = -reach; dx <= reach; dx += step) {
                if (dx == 0 && dz == 0) continue;
                double distance = Math.hypot(dx, dz);
                if (radius >= step && distance > width * 0.5) continue;
                double scale = Math.max(1, distance / radius);
                probes.add(new ShoulderProbe(dx, dz,
                        scale * RoadConstructionSafety.crossSectionFillLimit(0, 0),
                        scale * RoadConstructionSafety.MAX_OPEN_CROSS_SECTION_CUT_DEPTH));
            }
        }
        ShoulderProbe[] offsets = probes.toArray(ShoulderProbe[]::new);
        return (x, z) -> {
            int center = terrain.height(x, z);
            for (var offset : offsets) {
                int sx = x + offset.dx, sz = z + offset.dz;
                if (!terrain.contains(sx, sz)) continue;
                int rise = terrain.height(sx, sz) - center;
                if (rise < -offset.fill || rise > offset.cut) return 2.0;
            }
            return 1.0;
        };
    }

    private record ShoulderProbe(int dx, int dz, double fill, double cut) {}

    public static ElasticBandSolver smoother(PathfindingCostConfig config) {
        // 只开放几何偏好，迭代上限与数值精度继续由求解器负责。
        return new ElasticBandSolver(config.elasticBandStiffness(),
                ElasticBandSolver.DEFAULT_MAX_ITERATIONS, ElasticBandSolver.DEFAULT_TOLERANCE);
    }
}
