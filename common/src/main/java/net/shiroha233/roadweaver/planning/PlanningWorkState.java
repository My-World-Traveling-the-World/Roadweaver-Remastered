/* 文件职责：按世界保存局部修复使用的保护缺口提示，并在规划生命周期结束时清理。 */
package net.shiroha233.roadweaver.planning;

import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.planning.path.PlannedPathKey;

final class PlanningWorkState {
    private static final Map<ServerLevel, PlanningWorkState> WORLDS = new WeakHashMap<>();
    final Map<PlannedPathKey, List<BlockPos>> protectedGapHints = new ConcurrentHashMap<>();

    static synchronized PlanningWorkState forLevel(ServerLevel level) {
        return WORLDS.computeIfAbsent(level, ignored -> new PlanningWorkState());
    }

    static synchronized void clearAll() {
        WORLDS.clear();
    }
}
