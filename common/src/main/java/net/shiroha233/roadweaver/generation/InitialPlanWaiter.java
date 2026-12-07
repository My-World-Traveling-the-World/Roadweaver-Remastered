/* 文件职责：兼容既有开局阻塞入口，委托开局道路协调器执行。 */
package net.shiroha233.roadweaver.generation;

import net.minecraft.server.level.ServerLevel;

/** 旧名称入口，实际编排位于开局道路协调器。 */
public final class InitialPlanWaiter {
    public static void blockUntilDoneInternal(ServerLevel level) {
        InitialRoadGenerationCoordinator.blockUntilDoneInternal(level);
    }
}
