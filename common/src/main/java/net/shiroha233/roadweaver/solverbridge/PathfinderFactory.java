/* 文件职责：在求解适配层创建正式寻路器，统一处理历史诊断模式标签。 */
package net.shiroha233.roadweaver.solverbridge;

import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig.PathfindingAlgorithm;
import net.shiroha233.roadweaver.pathfinding.Pathfinder;
import net.shiroha233.roadweaver.pipeline.ab.SolverMode;

/** 规划层通过工厂取得寻路接口，具体求解器与工厂归属同一适配层。 */
public final class PathfinderFactory {
    private PathfinderFactory() {}

    /** 保留历史调用名，创建当前求解器。 */
    public static Pathfinder createClassic(PathfindingAlgorithm algorithm) {
        return new BandPathfinder();
    }

    /** 正式创建入口，兼容解析历史诊断属性。 */
    public static Pathfinder create(PathfindingAlgorithm algorithm) {
        return decide(algorithm, SolverMode.fromProperty());
    }

    /** 每次调用只创建一个 BAND 实例，包括指定 AB 标签的调用。双臂对照由离线工具执行。 */
    public static Pathfinder decide(PathfindingAlgorithm algorithm, SolverMode mode) {
        return createClassic(algorithm);
    }
}
