/* 文件职责：路网规划器工厂，根据算法枚举返回对应实现。 */
package net.shiroha233.roadweaver.planning;

import net.shiroha233.roadweaver.config.sub.PlanningConfig.PlanningAlgorithm;
import net.shiroha233.roadweaver.planning.impl.PipelinePlanner;

import net.minecraft.server.level.ServerLevel;

/** 统一创建测地距离规划器，旧配置枚举由配置清理阶段归一为当前算法。 */
public final class NetworkPlannerFactory {
    private NetworkPlannerFactory() {}

    /** 创建暂未绑定世界的规划器；执行规划前必须提供世界上下文。 */
    public static NetworkPlanner create(PlanningAlgorithm algorithm) {
        return create(algorithm, null);
    }

    /** 生产入口：带上世界，测地距离规划器才拿得到地形。 */
    public static NetworkPlanner create(PlanningAlgorithm algorithm, ServerLevel level) {
        return new PipelinePlanner(level);
    }
}
