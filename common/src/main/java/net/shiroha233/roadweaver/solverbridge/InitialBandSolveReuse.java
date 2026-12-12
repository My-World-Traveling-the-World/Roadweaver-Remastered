/* 文件职责：在开局的两遍粗规划之间复用输入相同的 BAND 解。 */
package net.shiroha233.roadweaver.solverbridge;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.PlannedRoute;
import net.shiroha233.roadweaver.pathfinding.PathResult;
import net.shiroha233.roadweaver.pathlogic.construction.HugeTreeReservation.PlanningMask;
import net.shiroha233.roadweaver.pathlogic.structures.PlanningSnapshot;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService.BuildingObstacleMode;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainRegion;

import java.util.List;
import java.util.IdentityHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/** 只跨一次开局交接。没有证明输入相同就执行原求解。 */
public final class InitialBandSolveReuse {
    private static final int MAX_ENTRIES = 2048;
    private static final ThreadLocal<Pass> ACTIVE = new ThreadLocal<>();
    private final ConcurrentHashMap<Key, Entry> entries = new ConcurrentHashMap<>();
    private final LongAdder hits = new LongAdder();
    private final LongAdder misses = new LongAdder();
    private final ConcurrentHashMap<Endpoints, Draft> drafts = new ConcurrentHashMap<>();
    private final LongAdder draftHits = new LongAdder();
    private final IdentityHashMap<CoarseTerrainRegion.SolveTerrain, Boolean> terrainMatches = new IdentityHashMap<>();
    private CoarseTerrainRegion.SolveTerrain replayTerrain;

    public <T> T inPass(boolean replay, CoarseTerrainRegion activeTerrain,
                        CoarseTerrainRegion.SolveTerrain terrain, Supplier<T> action) {
        return inPass(replay, activeTerrain, terrain, null, action);
    }

    public <T> T inPass(boolean replay, CoarseTerrainRegion activeTerrain,
                        CoarseTerrainRegion.SolveTerrain terrain, String config, Supplier<T> action) {
        Pass before = ACTIVE.get();
        ACTIVE.set(new Pass(this, replay, activeTerrain, terrain, config, new boolean[1]));
        try {
            return action.get();
        } finally {
            if (before == null) ACTIVE.remove();
            else ACTIVE.set(before);
        }
    }

    static Pass current() {
        return ACTIVE.get();
    }

    public long hits() { return hits.sum(); }
    public long misses() { return misses.sum(); }
    public long draftHits() { return draftHits.sum(); }

    /** 未完成的候选搜索或无可靠度量时，复核仍要重跑。 */
    public static void skipDraftCapture() {
        Pass pass = current();
        if (pass != null) pass.incomplete()[0] = true;
    }

    /** 零亏损的入选草稿沿用开局复核原有的复用规则。 */
    public static void allowFeasibleDraftCapture() {
        Pass pass = current();
        if (pass != null) pass.incomplete()[0] = false;
    }

    private record Endpoints(BlockPos from, BlockPos to) {}
    private record Draft(CoarseTerrainRegion.SolveTerrain terrain, String config,
                         PlanningSnapshot structures, long trees, Runnable restoreProfile,
                         List<BlockPos> path, Object water) {}

    /** 采集和核验绑定同一水文会话，首轮求解成功后才采集，复核时才查询已访问过的列。 */
    public record DraftWater<W>(Supplier<W> capture, Class<W> type, Predicate<W> matches) {
        private boolean unchanged(Object saved) {
            return matches.test(type.cast(saved));
        }
    }

    /** 补查得到相同保护占地时才可跳过完整求解。水文比较延后到其余字段都一致之后。 */
    public static List<BlockPos> wholeDraft(
            BlockPos from, BlockPos to, PlanningSnapshot structures, long trees,
            Supplier<List<BlockPos>> search, Supplier<Runnable> captureProfile,
            DraftWater<?> water, BooleanSupplier stableInputs) {
        Pass pass = current();
        if (pass == null || pass.config() == null || pass.terrain() == null
                || structures == null || structures == PlanningSnapshot.EMPTY
                || Thread.currentThread().isInterrupted()) return search.get();
        InitialBandSolveReuse owner = pass.owner();
        Endpoints endpoints = new Endpoints(from, to);
        if (pass.replay()) {
            Draft draft = owner.drafts.get(endpoints);
            if (draft != null && draft.config().equals(pass.config()) && draft.trees() == trees
                    && owner.sameTerrain(draft.terrain(), pass.terrain())
                    && structures.sameRoutingObstacles(draft.structures())
                    && water.unchanged(draft.water()) && stableInputs.getAsBoolean()
                    && !Thread.currentThread().isInterrupted()) {
                draft.restoreProfile().run();
                owner.draftHits.increment();
                return draft.path();
            }
            return search.get();
        }
        List<BlockPos> path = search.get();
        if (path != null && path.size() >= 2 && !pass.incomplete()[0]
                && !Thread.currentThread().isInterrupted() && stableInputs.getAsBoolean()) {
            Object evidence = water.capture().get();
            if (evidence != null) owner.captureDraft(endpoints, new Draft(pass.terrain(), pass.config(),
                    structures, trees, captureProfile.get(), PlannedRoute.freeze(path), evidence));
        }
        return path;
    }

    private synchronized void captureDraft(Endpoints endpoints, Draft draft) {
        if (drafts.size() < MAX_ENTRIES || drafts.containsKey(endpoints)) drafts.put(endpoints, draft);
    }

    record Key(BlockPos start, BlockPos end, BuildingObstacleMode mode) {}
    // 搜索窗口也决定解是否可复用，同一圆形地形上用不同边界求出的路径不能混用。
    record Parameters(int width, int clearance, int step, int paddingX, int paddingZ, double water, double land,
                      double gradeWeight, double obstacleWeight, double stiffness) {}
    private record Entry(CoarseTerrainRegion.SolveTerrain terrain, Parameters parameters,
                         PlanningSnapshot structures, PlanningMask trees, PathResult result) {}

    record Pass(InitialBandSolveReuse owner, boolean replay, CoarseTerrainRegion activeTerrain,
                CoarseTerrainRegion.SolveTerrain terrain, String config, boolean[] incomplete) {
        PathResult solve(Key key, Parameters parameters, PlanningSnapshot structures,
                         PlanningMask trees, Supplier<PathResult> search) {
            // 缺快照可能在下一遍被补齐，不能把它认成已经确认没有保护列。
            if (terrain == null || structures == null || structures == PlanningSnapshot.EMPTY
                    || Thread.currentThread().isInterrupted()) {
                if (replay) owner.misses.increment();
                return search.get();
            }
            if (replay) {
                Entry saved = owner.entries.get(key);
                if (saved != null && owner.sameTerrain(saved.terrain(), terrain)
                        && parameters.equals(saved.parameters())
                        && structures.sameRoutingObstacles(saved.structures())
                        && trees.sameColumns(saved.trees())) {
                    owner.hits.increment();
                    return saved.result();
                }
                owner.misses.increment();
                return search.get();
            }
            // 不缓存失败或中断结果，且限制大范围预热在交接时持有的路径数。
            PathResult result = search.get();
            if (result.success() && result.hasRawPath() && !Thread.currentThread().isInterrupted()) {
                owner.capture(key, new Entry(terrain, parameters, structures, trees,
                        PathResult.raw(List.copyOf(result.rawPath()))));
            }
            return result;
        }
    }

    private synchronized void capture(Key key, Entry entry) {
        if (entries.size() < MAX_ENTRIES || entries.containsKey(key)) entries.put(key, entry);
    }

    private synchronized boolean sameTerrain(CoarseTerrainRegion.SolveTerrain captured,
                                             CoarseTerrainRegion.SolveTerrain current) {
        // 同一批的路线共享同一份瓦片清单，大范围开局不能让每条路重复比较全部瓦片。
        if (replayTerrain != current) {
            terrainMatches.clear();
            replayTerrain = current;
        }
        return terrainMatches.computeIfAbsent(captured, current::equals);
    }
}
