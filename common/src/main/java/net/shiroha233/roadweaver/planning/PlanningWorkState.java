/* 文件职责：按世界保存动态规划占位与修复提示，每个异步任务只释放自己的占位。 */
package net.shiroha233.roadweaver.planning;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.planning.path.PlannedPathKey;

final class PlanningWorkState {
    private static final Map<ServerLevel, PlanningWorkState> WORLDS = new WeakHashMap<>();
    private final Set<Long> backfilled = new HashSet<>();
    private final Map<Long, Attempt> inFlight = new HashMap<>();
    final Map<PlannedPathKey, List<BlockPos>> protectedGapHints = new ConcurrentHashMap<>();

    static synchronized PlanningWorkState forLevel(ServerLevel level) {
        return WORLDS.computeIfAbsent(level, ignored -> new PlanningWorkState());
    }

    static synchronized void clearAll() {
        WORLDS.clear();
    }

    synchronized Attempt begin(long tile, boolean alreadyPlanned, boolean hasExistingRoads) {
        if (inFlight.containsKey(tile)) return null;
        boolean backfill = hasExistingRoads && !backfilled.contains(tile);
        if (alreadyPlanned && !backfill) return null;
        var attempt = new Attempt(this, tile, backfill);
        inFlight.put(tile, attempt);
        if (backfill) backfilled.add(tile);
        return attempt;
    }

    private synchronized void finish(Attempt attempt, boolean success) {
        if (inFlight.remove(attempt.tile, attempt) && attempt.backfill && !success) backfilled.remove(attempt.tile);
    }

    /** 保留发起时的世界状态，清表或重复回调都不能移除后来任务的占位。 */
    static final class Attempt {
        private final PlanningWorkState owner;
        private final long tile;
        private final boolean backfill;

        private Attempt(PlanningWorkState owner, long tile, boolean backfill) {
            this.owner = owner;
            this.tile = tile;
            this.backfill = backfill;
        }

        void finish(boolean success) {
            owner.finish(this, success);
        }
    }
}
