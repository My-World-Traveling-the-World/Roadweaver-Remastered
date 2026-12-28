/* 文件职责：在开局的多波次粗规划之间复用整路草稿、完成的村口候选和 BAND 解。 */
package net.shiroha233.roadweaver.solverbridge;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.PlannedRoute;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathfinding.PathResult;
import net.shiroha233.roadweaver.pathlogic.construction.HugeTreeReservation.PlanningMask;
import net.shiroha233.roadweaver.pathlogic.structures.PlanningSnapshot;
import net.shiroha233.roadweaver.pathlogic.structures.RoutingObstacleArea;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService.BuildingObstacleMode;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainRegion;
import net.shiroha233.roadweaver.util.TaskFailures;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/** 同一轮开局的多次交接共用已完成结果，配置、地形、水文或保护变化时重新求解。 */
public final class InitialBandSolveReuse {
    private static final int MAX_ENTRIES = 2048;
    private static final ThreadLocal<Pass> ACTIVE = new ThreadLocal<>();
    private final ConcurrentHashMap<Key, Entry> entries = new ConcurrentHashMap<>();
    private final LongAdder hits = new LongAdder();
    private final LongAdder misses = new LongAdder();
    private final LongAdder solveRefusals = new LongAdder();
    private final ConcurrentHashMap<Endpoints, Draft> drafts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Endpoints, List<ShoreDetour>> shores = new ConcurrentHashMap<>();
    private final LongAdder draftHits = new LongAdder();
    private final LongAdder draftRefusals = new LongAdder();
    private final IdentityHashMap<CoarseTerrainRegion.SolveTerrain, Boolean> terrainMatches = new IdentityHashMap<>();
    private CoarseTerrainRegion.SolveTerrain replayTerrain;

    public <T> T inPass(boolean replay, CoarseTerrainRegion activeTerrain,
                        CoarseTerrainRegion.SolveTerrain terrain, Supplier<T> action) {
        return inPass(replay, activeTerrain, terrain, null, action);
    }

    public <T> T inPass(boolean replay, CoarseTerrainRegion activeTerrain,
                        CoarseTerrainRegion.SolveTerrain terrain, String config, Supplier<T> action) {
        return inPass(replay, activeTerrain, terrain, config, new Trace(), action);
    }

    public <T> T inPass(boolean replay, CoarseTerrainRegion activeTerrain,
                        CoarseTerrainRegion.SolveTerrain terrain, String config, Trace trace, Supplier<T> action) {
        Pass before = ACTIVE.get();
        ACTIVE.set(new Pass(this, replay, activeTerrain, terrain, config, trace));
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

    /** 当前会话累计准入拒绝与保留数量，用于区分容量不足和真实输入变化。 */
    public record CacheStats(int limit, int drafts, int solves, long draftRefusals, long solveRefusals) {}

    public synchronized CacheStats cacheStats() {
        return new CacheStats(MAX_ENTRIES, drafts.size(), entries.size(), draftRefusals.sum(), solveRefusals.sum());
    }

    /** 拆批时只能恢复同一轮已完成粗稿共用的地形。各路的保护、水文、村口仍由整稿入口独立核对。 */
    public CoarseTerrainRegion.SolveTerrain capturedTerrain(List<StructureConnection> connections, String config) {
        CoarseTerrainRegion.SolveTerrain shared = null;
        for (var edge : connections) {
            var draft = drafts.get(new Endpoints(edge.from(), edge.to()));
            if (draft == null || draft.complete() == null || !draft.config().equals(config)) return null;
            if (shared != null && shared != draft.terrain()) return null;
            shared = draft.terrain();
        }
        return shared;
    }

    /** 开局已有首稿时，补稿筛选也要核实它曾查过的水文列和建筑占地。 */
    public boolean retainedInputsMatch(BlockPos from, BlockPos to, PlanningSnapshot snapshot, long trees,
                                       Predicate<Object> waterMatches) {
        return retainedInputsMatch(from, to, snapshot, trees, waterMatches, null);
    }

    /** 补稿可沿用历史路径，免去整批复核则必须有本轮同一地形视图上的完整解。 */
    public boolean retainedInputsMatch(BlockPos from, BlockPos to, PlanningSnapshot snapshot, long trees,
                                       Predicate<Object> waterMatches, CoarseTerrainRegion.SolveTerrain requiredTerrain) {
        var draft = drafts.get(new Endpoints(from, to));
        if (draft == null) return requiredTerrain == null;
        return (requiredTerrain == null || draft.terrain() == requiredTerrain) && snapshot != PlanningSnapshot.EMPTY
                && draft.complete() != null && draft.trees() == trees
                // 整批筛选没有精采入口，村界及接坡证据仍须交给路线入口逐列核对。
                && (draft.villages() == null || draft.villages().isEmpty())
                && draft.matchesProtection(snapshot) && waterMatches.test(draft.water());
    }

    /** 每次只记录第一个需要重算的原因。首轮未存稿与复核输入变化分开统计。 */
    public enum Decision {
        NO_SESSION, NO_ENDPOINT, LOCAL_SPLICE, CORRIDOR_BAN, PINNED_END, SHARED_CROSSING,
        NO_CONFIG, NO_TERRAIN, NO_PROTECTION, NO_ROUTE, INCOMPLETE, NO_FRONTIER, WATER_UNKNOWN, CAPACITY,
        SAVED, SAVED_LANDINGS, SAVED_PLANAR, NO_DRAFT, CONFIG_CHANGED, TREES_CHANGED, TERRAIN_CHANGED,
        PROTECTION_CHANGED, WATER_CHANGED, LANDING_CHANGED, INPUT_CHANGED_DURING_SEARCH, RECHECK_LANDINGS, REUSED
    }

    /** 只属于当前工作线程。协调线程在对应任务完成后读取，超时任务由批次另计。 */
    public static final class Trace {
        private Decision decision = Decision.NO_SESSION;
        private Decision replayMiss;
        private int searches;
        private int reusedLandings;
        private boolean incomplete;
        private boolean comparedClearLandings;
        private boolean landingsUsed;
        private Map<Landing, SavedPath> landings;
        private Map<Landing, SavedPlanar> planar;
        private BooleanSupplier stableInputs;

        public Decision decision() { return decision; }
        public Decision replayMiss() { return replayMiss; }
        public int searches() { return searches; }
        public int reusedLandings() { return reusedLandings; }
        public boolean completeDraft() { return decision == Decision.SAVED || decision == Decision.REUSED; }
        public boolean comparedClearLandings() {
            return comparedClearLandings && completeDraft();
        }
    }

    public static void bypass(Decision reason) {
        Pass pass = current();
        if (pass != null) pass.trace().decision = reason;
    }

    /** 端点缺片会在整稿核验之前返回，仍须撤掉该连接上次留下的草稿。 */
    public static void missingEndpoint(StructureConnection edge) {
        Pass pass = current();
        if (pass == null) return;
        pass.trace().decision = Decision.NO_ENDPOINT;
        pass.owner().drafts.remove(new Endpoints(edge.from(), edge.to()));
    }

    public static void countSearch() {
        Pass pass = current();
        if (pass != null) pass.trace().searches++;
    }

    public static boolean requiresFrontier() {
        Pass pass = current();
        return pass != null && pass.activeTerrain() != null;
    }

    /** 未完成的候选搜索或无可靠度量时，复核仍要重跑。 */
    public static void skipDraftCapture() {
        Pass pass = current();
        if (pass != null) pass.trace().incomplete = true;
    }

    /** 在单候选平面求解内部读取完成状态，供本轮预比较与正式恢复共同保留。 */
    public static boolean searchIncomplete() {
        Pass pass = current();
        return pass != null && pass.trace().incomplete;
    }

    /** 部分留稿仍需确认其余入口，已经完成的入口从对应草稿和前沿恢复。 */
    public static boolean reviewingPartialLandings() {
        Pass pass = current();
        return pass != null && (pass.trace().incomplete || pass.trace().decision == Decision.RECHECK_LANDINGS);
    }

    /** 零亏损的入选草稿沿用开局复核原有的复用规则。 */
    public static void allowFeasibleDraftCapture() {
        Pass pass = current();
        if (pass != null) pass.trace().incomplete = false;
    }

    private record Endpoints(BlockPos from, BlockPos to) {}

    /** 仅交接已经走通的平面折线。原窗口以外的建筑冲突不会抹掉它，复用时必须重新验地形和保护。 */
    public record ShoreDetour(List<BlockPos> before, List<BlockPos> detour, int step, double wet) {
        public ShoreDetour {
            before = List.copyOf(before);
            detour = List.copyOf(detour);
        }
    }

    public static List<ShoreDetour> shoreDetours(PlannedRoute route) {
        var pass = current();
        if (pass == null) return List.of();
        return pass.owner().shores.getOrDefault(new Endpoints(route.getFirst(), route.getLast()), List.of());
    }

    public static void rememberShore(PlannedRoute route, ShoreDetour detour) {
        var pass = current();
        if (pass == null) return;
        var cache = pass.owner().shores;
        var key = new Endpoints(route.getFirst(), route.getLast());
        if (cache.size() >= MAX_ENTRIES && !cache.containsKey(key)) return;
        cache.compute(key, (ignored, old) -> {
            if (old == null) return List.of(detour);
            var result = new java.util.ArrayList<ShoreDetour>(old);
            result.removeIf(previous -> previous.before().equals(detour.before()));
            result.addFirst(detour);
            return List.copyOf(result.subList(0, Math.min(4, result.size())));
        });
    }
    /** 村盒由整路保护快照核对。准确列的高程和干湿决定入口及接坡能否锁高。 */
    public record Landing(BlockPos entry, BlockPos exit, boolean wetEntry, boolean wetExit) {}
    private record SavedPath(List<BlockPos> path, Runnable restoreProfile) {
        List<BlockPos> restore() {
            restoreProfile.run();
            return path;
        }
    }
    private record SavedPlanar(PathResult result, Runnable restoreFrontier) {}
    private record Draft(CoarseTerrainRegion.SolveTerrain terrain, String config,
                         PlanningSnapshot structures, RoutingObstacleArea area, long trees, Object water,
                         Map<BlockPos, VillageColumn> villages, boolean comparedClearLandings,
                         SavedPath complete, Map<Landing, SavedPath> landings, Map<Landing, SavedPlanar> planar) {
        Draft onTerrain(CoarseTerrainRegion.SolveTerrain current) {
            return new Draft(current, config, structures, area, trees, water, villages, comparedClearLandings,
                    complete, landings, planar);
        }

        boolean matchesProtection(PlanningSnapshot current) {
            return area == null ? structures.sameRoutingObstacles(current) : area.unchanged(structures, current);
        }
    }

    /** 采集和核验绑定同一水文会话，首轮求解成功后才采集，复核时才查询已访问过的列。 */
    public record DraftWater<W>(Supplier<W> capture, Class<W> type, Predicate<W> matches) {
        private boolean unchanged(Object saved) {
            return matches.test(type.cast(saved));
        }
    }

    /** 村界和接坡用地表高程与干湿，沿岸短跨还需要水深。证据不持有世界或采样器。 */
    public record VillageColumn(int height, int depth) {
        public VillageColumn(int height, boolean dry) { this(height, dry ? 0 : 1); }
        public boolean dry() { return depth == 0; }
    }

    public interface VillageInputs {
        /** 出现未知列时返回空引用，已完成的其他候选仍可单独交接。 */
        Map<BlockPos, VillageColumn> capture();
        /** 部分稿仍保留已知列，恢复完成候选之前须重新核对它们。 */
        default Map<BlockPos, VillageColumn> knownColumns() { return Map.of(); }
        boolean unchanged(Map<BlockPos, VillageColumn> saved);
    }

    public record DraftChecks(DraftWater<?> water, VillageInputs villages, BooleanSupplier stable) {}

    /** 补查得到相同保护占地时才可跳过完整求解。水文比较延后到其余字段都一致之后。 */
    public static List<BlockPos> wholeDraft(
            BlockPos from, BlockPos to, PlanningSnapshot structures, long trees,
            Supplier<List<BlockPos>> search, Supplier<Runnable> captureProfile,
            DraftWater<?> water, BooleanSupplier stableInputs) {
        return wholeDraft(from, to, structures, trees, search, captureProfile,
                new DraftChecks(water, null, stableInputs));
    }

    /** 入口列与已有地形、水文、配置和保护共同决定村口整稿能否跨批复用。 */
    public static List<BlockPos> wholeDraft(
            BlockPos from, BlockPos to, PlanningSnapshot structures, long trees,
            Supplier<List<BlockPos>> search, Supplier<Runnable> captureProfile, DraftChecks checks) {
        Pass pass = current();
        if (pass == null) return search.get();
        InitialBandSolveReuse owner = pass.owner();
        Trace trace = pass.trace();
        trace.comparedClearLandings = false;
        Endpoints endpoints = new Endpoints(from, to);
        TaskFailures.throwIfInterrupted();
        // 缺稿批次也会再次采集已选过的邻路。两种入口共用逐列核验，仍由本轮重新协商共桥和扩廊。
        Draft draft = owner.drafts.get(endpoints);
        boolean restored = false;
        try {
            trace.decision = pass.compare(draft, structures, trees, checks);
            TaskFailures.throwIfInterrupted();
            if (trace.decision == Decision.REUSED) {
                var path = draft.complete().restore();
                // 整批交接按本轮地形对象核对，等价的重建视图也要与本批新稿绑定到一起。
                if (!pass.replay() && draft.terrain() != pass.terrain()) {
                    owner.drafts.replace(endpoints, draft, draft.onTerrain(pass.terrain()));
                }
                restored = true;
                owner.draftHits.increment();
                trace.comparedClearLandings = draft.comparedClearLandings();
                return path;
            }
        } finally {
            // 核验中断、缺输入、重搜失败均不能让过期整稿或部分稿留到下一波。
            if (!restored && draft != null) owner.drafts.remove(endpoints, draft);
        }
        if (trace.decision == Decision.NO_CONFIG || trace.decision == Decision.NO_TERRAIN
                || trace.decision == Decision.NO_PROTECTION) return search.get();
        if ((pass.replay() || draft != null) && trace.replayMiss == null) trace.replayMiss = trace.decision;
        if (trace.decision == Decision.RECHECK_LANDINGS) {
            trace.landings = new HashMap<>(draft.landings());
            trace.planar = new HashMap<>(draft.planar());
        } else {
            trace.landings = new HashMap<>();
            trace.planar = new HashMap<>();
        }
        trace.stableInputs = checks.stable();
        trace.landingsUsed = false;
        var inherited = trace.decision == Decision.RECHECK_LANDINGS ? draft.area() : null;
        try (var survey = new RoutingObstacleArea.Survey(inherited)) {
            List<BlockPos> path = search.get();
            var saved = pass.save(endpoints, structures, trees, path, captureProfile, checks, survey.bounds());
            if (!pass.replay() || saved == Decision.SAVED) trace.decision = saved;
            return path;
        } finally {
            trace.landings = null;
            trace.planar = null;
            trace.stableInputs = null;
        }
    }

    /**
     * 纵坡或三维搜索超时不使已经完成的平面求解失效。
     * 仅在整路输入已核对的作用域复用原始候选，村口标高、干湿和缺片前沿也必须一致。
     */
    public static PathResult planar(Landing landing, Supplier<PathResult> search, Supplier<Runnable> captureFrontier) {
        Pass pass = current();
        if (pass == null || pass.trace().planar == null) return search.get();
        TaskFailures.throwIfInterrupted();
        Trace trace = pass.trace();
        if (pass.replay() || trace.decision == Decision.RECHECK_LANDINGS) {
            var saved = trace.planar.get(landing);
            if (saved != null && trace.stableInputs.getAsBoolean()) {
                saved.restoreFrontier().run();
                pass.owner().hits.increment();
                return saved.result();
            }
            pass.owner().misses.increment();
        }
        boolean earlierIncomplete = trace.incomplete;
        trace.incomplete = false;
        try {
            PathResult result = search.get();
            TaskFailures.throwIfInterrupted();
            if (!trace.incomplete && result != null && result.success() && result.hasRawPath()) {
                Runnable restore = captureFrontier.get();
                if (restore != null) trace.planar.put(landing,
                        new SavedPlanar(PathResult.raw(PlannedRoute.freeze(result.rawPath())), restore));
            }
            return result;
        } finally {
            trace.incomplete |= earlierIncomplete;
        }
    }

    public static boolean trackingLandings() {
        Pass pass = current();
        return pass != null && pass.trace().landings != null;
    }

    /** 本轮已完成村口预选且入选稿避开建筑，后续扩廊只是在现有草稿上争取更小的坡差。 */
    public static void markClearLandingComparison() {
        Pass pass = current();
        if (pass != null) pass.trace().comparedClearLandings = true;
    }

    /** 单个村口比较超时仍重算该口，已完成的其他候选按本轮顺序重新参与比较。 */
    public static List<BlockPos> landing(Landing key, Supplier<List<BlockPos>> search, Supplier<Runnable> captureProfile) {
        Pass pass = current();
        if (pass == null || pass.trace().landings == null) return search.get();
        TaskFailures.throwIfInterrupted();
        Trace trace = pass.trace();
        trace.landingsUsed = true;
        if (pass.replay() || trace.decision == Decision.RECHECK_LANDINGS) {
            SavedPath saved = trace.landings.get(key);
            // 另一入口重算可能耗时数秒，再次核对巨树预留和本轮水文会话。
            if (saved != null && trace.stableInputs.getAsBoolean()) {
                trace.reusedLandings++;
                return saved.restore();
            }
        }
        boolean earlierIncomplete = trace.incomplete;
        trace.incomplete = false;
        try {
            List<BlockPos> path = search.get();
            if (path != null && path.size() >= 2 && !trace.incomplete && !Thread.currentThread().isInterrupted()) {
                Runnable profile = captureProfile.get();
                if (profile != null) trace.landings.put(key, new SavedPath(PlannedRoute.freeze(path), profile));
            }
            return path;
        } finally {
            trace.incomplete |= earlierIncomplete;
        }
    }

    private synchronized Decision captureDraft(Endpoints endpoints, Draft draft) {
        TaskFailures.throwIfInterrupted();
        if (!hasDraftCapacity(endpoints)) return Decision.CAPACITY;
        drafts.put(endpoints, draft);
        return draft.complete() != null ? Decision.SAVED
                : !draft.landings().isEmpty() ? Decision.SAVED_LANDINGS : Decision.SAVED_PLANAR;
    }

    private synchronized boolean hasDraftCapacity(Endpoints endpoints) {
        if (drafts.size() < MAX_ENTRIES || drafts.containsKey(endpoints)) return true;
        draftRefusals.increment();
        return false;
    }

    record Key(BlockPos start, BlockPos end, BuildingObstacleMode mode) {}
    // 搜索窗口也决定解是否可复用，同一圆形地形上用不同边界求出的路径不能混用。
    record Parameters(int width, int clearance, int step, int paddingX, int paddingZ, double water, double land,
                      double gradeWeight, double obstacleWeight, double stiffness) {
        RoutingObstacleArea window(Key key) {
            int x = paddingX + clearance + step;
            int z = paddingZ + clearance + step;
            return new RoutingObstacleArea(Math.min(key.start().getX(), key.end().getX()) - x,
                    Math.min(key.start().getZ(), key.end().getZ()) - z,
                    Math.max(key.start().getX(), key.end().getX()) + x,
                    Math.max(key.start().getZ(), key.end().getZ()) + z);
        }
    }
    private record Entry(CoarseTerrainRegion.SolveTerrain terrain, Parameters parameters,
                         PlanningSnapshot structures, PlanningMask trees, PathResult result) {}

    record Pass(InitialBandSolveReuse owner, boolean replay, CoarseTerrainRegion activeTerrain,
                CoarseTerrainRegion.SolveTerrain terrain, String config, Trace trace) {
        Decision save(Endpoints endpoints, PlanningSnapshot structures, long trees, List<BlockPos> path,
                      Supplier<Runnable> captureProfile, DraftChecks checks, RoutingObstacleArea area) {
            TaskFailures.throwIfInterrupted();
            if (path == null || path.size() < 2) return Decision.NO_ROUTE;
            if (trace.incomplete && trace.landings.isEmpty() && trace.planar.isEmpty()) return Decision.INCOMPLETE;
            // 限额只影响留稿，不影响交付。先判断，避免复制随后立即丢弃的纵坡和水文证据。
            if (!owner.hasDraftCapacity(endpoints)) return Decision.CAPACITY;
            Runnable profile = captureProfile.get();
            if (profile == null) return Decision.NO_FRONTIER;
            Object evidence = checks.water().capture().get();
            if (evidence == null) return Decision.WATER_UNKNOWN;
            Map<BlockPos, VillageColumn> villages = checks.villages() == null ? null : checks.villages().capture();
            if (!checks.stable().getAsBoolean()) return Decision.INPUT_CHANGED_DURING_SEARCH;
            // 只保留一种结果。整稿可复用时，未入选的村口无需再占用内存。
            // 村界或普通接坡出现未知准确列，都必须在下一批重新确认。
            boolean partial = trace.incomplete || villages == null && (trace.landingsUsed || checks.villages() != null);
            if (villages == null && checks.villages() != null) villages = checks.villages().knownColumns();
            var complete = partial ? null : new SavedPath(PlannedRoute.freeze(path), profile);
            return owner.captureDraft(endpoints, new Draft(terrain, config, structures, area, trees, evidence, villages,
                    trace.comparedClearLandings, complete, partial ? Map.copyOf(trace.landings) : Map.of(),
                    partial ? Map.copyOf(trace.planar) : Map.of()));
        }

        Decision compare(Draft draft, PlanningSnapshot structures, long trees,
                         DraftChecks checks) {
            if (config == null) return Decision.NO_CONFIG;
            if (terrain == null) return Decision.NO_TERRAIN;
            if (structures == null || structures == PlanningSnapshot.EMPTY) return Decision.NO_PROTECTION;
            if (draft == null) return Decision.NO_DRAFT;
            if (!draft.config().equals(config)) return Decision.CONFIG_CHANGED;
            if (draft.trees() != trees) return Decision.TREES_CHANGED;
            if (!owner.sameTerrain(draft.terrain(), terrain)) return Decision.TERRAIN_CHANGED;
            if (!draft.matchesProtection(structures)) return Decision.PROTECTION_CHANGED;
            if (!checks.water().unchanged(draft.water())) return Decision.WATER_CHANGED;
            if (draft.villages() != null && !draft.villages().isEmpty()
                    && (checks.villages() == null || !checks.villages().unchanged(draft.villages())))
                return Decision.LANDING_CHANGED;
            if (!checks.stable().getAsBoolean()) return Decision.INPUT_CHANGED_DURING_SEARCH;
            return draft.complete() == null ? Decision.RECHECK_LANDINGS : Decision.REUSED;
        }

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
                var window = parameters.window(key);
                if (saved != null && owner.sameTerrain(saved.terrain(), terrain)
                        && parameters.equals(saved.parameters())
                        && window.unchanged(saved.structures(), structures)
                        && trees.sameColumns(saved.trees())) {
                    RoutingObstacleArea.include(window);
                    owner.hits.increment();
                    return saved.result();
                }
                owner.misses.increment();
            }
            // 复核补齐或改变输入后，成功的新解也交给下一波。失败、中断与容量限制沿用首轮规则。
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
        else solveRefusals.increment();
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
