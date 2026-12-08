/* 文件职责：保持算法和诊断模式入口兼容，创建当前Band求解器。 */
package net.shiroha233.roadweaver.pathfinding;

import net.shiroha233.roadweaver.solverbridge.BandPathfinder;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig.PathfindingAlgorithm;
import net.shiroha233.roadweaver.pipeline.ab.SolverMode;

/** 旧配置经规范化后继续使用统一的场求解与弹性带实现。 */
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

    /** 当前各模式均使用单个Band实例，离线对照工具归测试源集。 */
    public static Pathfinder decide(PathfindingAlgorithm algorithm, SolverMode mode) {
        return createClassic(algorithm);
    }
}
