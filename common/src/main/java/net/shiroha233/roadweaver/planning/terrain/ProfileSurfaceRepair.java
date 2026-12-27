/* 文件职责：为精确纵断面冲突寻找有界地表旁路，候选能否施工由正式纵断面决定。 */
package net.shiroha233.roadweaver.planning.terrain;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntPredicate;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathlogic.core.ProfileCandidateScope;
import net.shiroha233.roadweaver.pathlogic.grade.SurfaceGradeLimits;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathFinalizeOps;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import net.shiroha233.roadweaver.pathlogic.structures.ObstacleJudge;
import net.shiroha233.roadweaver.pathlogic.structures.SnapshotOrchestrator;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import net.shiroha233.roadweaver.planning.RouteProfileTendency;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ProfileSurfaceRepair {
    private static final Logger LOGGER = LoggerFactory.getLogger("RoadWeaver/ProfileSurfaceRepair");

    private final int width;
    private final ServerLevel level;
    private final StructureConnection connection;
    private final TerrainSamplingCache cache;
    private final PathfindingCostConfig config;

    /** 同一路线的冲突窗口沿用本轮路宽、采样缓存和寻路配置。 */
    public ProfileSurfaceRepair(int width, ServerLevel level, StructureConnection connection,
            TerrainSamplingCache cache, PathfindingCostConfig config) {
        this.width = AccurateGradeRepairPlanner.effectiveRoadWidth(width);
        this.level = level;
        this.connection = connection;
        this.cache = cache;
        this.config = config;
    }

    record Window(int center, int radius, int exclusion) {}

    /** 保留按次传入整条路线环境的公开入口。 */
    public static boolean trySurface(List<BlockPos> path, int station, ProfileConflict conflict, int width,
            ServerLevel level, StructureConnection connection, TerrainSamplingCache cache,
            PathfindingCostConfig config, Predicate<List<BlockPos>> accept) {
        return new ProfileSurfaceRepair(width, level, connection, cache, config).trySurface(path, station, conflict, accept);
    }

    private static int repairRadius() {
        return SnapshotOrchestrator.clampCircleProbeRadius(AccurateGradeRepairPlanner.heightAnomalyDetourMaxBlocks());
    }

    /** 端点相距很近也可能缺少数百格坡长。先比较折返，再做逐格重试。 */
    public static boolean needsMountainDetour(List<BlockPos> path, ProfileConflict conflict) {
        var approach = pinnedApproach(path, conflict, repairRadius());
        return approach != null && approach.needsMountainDetour(conflict);
    }

    /** 优先处理锁高端点，随后在冲突附近依次比较普通和高山窗口。 */
    public boolean trySurface(List<BlockPos> path, int station, ProfileConflict conflict, Predicate<List<BlockPos>> accept) {
        if (!ProfileCandidateScope.hasRecoveryTime()) return false;
        int limit = repairRadius();
        int perTwo = CoarseHeightAwarePlanner.ordinaryGradePerTwo();
        var approach = pinnedApproach(path, conflict, limit);
        if (approach != null && approach.needsMountainDetour(conflict)
                && tryMountainDetour(path, conflict, limit, accept)) return true;
        if (approach != null && tryPinnedApproach(path, conflict, approach, accept)) return true;
        return tryGradeModes(path, station, conflict, limit, perTwo,
                grade -> tryWindows(path, station, conflict, limit, grade, perTwo == 1 && grade == 2, accept));
    }

    /** 大缺口优先借山腰延长缓坡；一条候选遇到建筑时仍能从另一侧接入。 */
    private boolean tryMountainDetour(List<BlockPos> path, ProfileConflict conflict, int limit,
            Predicate<List<BlockPos>> accept) {
        var sampler = cache.getAccurateSampler(level);
        var settings = ConfigService.captureRouteSettings();
        var limits = SurfaceGradeLimits.capture(settings, RouteProfileTendency.effectiveMode(connection));
        var terrain = new PinnedMountainDetour.Terrain(limit, width, sampler::samplePositions, sampler::surfaceHeight,
                limits, settings.bridgeDeckClearance());
        return PinnedMountainDetour.search(path, conflict, terrain,
                candidate -> tryMountainCandidate(path, conflict, candidate, accept));
    }

    private boolean tryMountainCandidate(List<BlockPos> path, ProfileConflict conflict,
            PinnedMountainDetour.Candidate candidate, Predicate<List<BlockPos>> accept) {
        if (!ProfileCandidateScope.hasRecoveryTime()) return false;
        if (!MountainDetourCandidateFilter.allowsRoute(config, candidate.path())) return false;
        var changed = candidate.changed();
        var end = path.get(conflict.station());
        var box = Bounds.around(changed, 0, 1);
        int clearance = (width + 1) / 2;
        // 桥头和高端可能相隔数百格，沿变更走廊补齐快照，不能用一个圆同时裁掉两处改线。
        PathFinalizeOps.refreshPlanningSnapshot(level, connection, candidate.path());
        try (var scope = StructureAvoidanceService.activatePlanningSnapshot(level, connection, width / 2)) {
            var approach = RawPathSearch.respectPinnedVillageBoundary(config, connection, end, conflict.station() == 0);
            var trees = ObstacleJudge.planningTreeMask(level, box.minX(), box.minZ(), box.maxX(), box.maxZ(), clearance);
            // 用完整路径栅格化，接缝横断面的方向也应与最后实际交付一致。
            var sections = PathPostProcessor.rasterizeStations(candidate.path(), width)
                    .subList(candidate.first(), candidate.last() + 1);
            boolean allowed = MountainDetourCandidateFilter.allowsFootprintChange(approach, sections,
                    pos -> StructureAvoidanceService.shouldAvoidPlanning(pos, 0)
                            || ObstacleJudge.blocksVillageCluster(pos, 0),
                    (previous, pos) -> trees != null
                            && trees.intersects(previous.getX(), previous.getZ(), pos.getX(), pos.getZ()));
            if (!allowed) return false;
            boolean accepted = scope.testInParent(() ->
                    ProfileCandidateScope.testMountainDetour(candidate.path(), candidate.elevated(), accept));
            LOGGER.info("【山腰折返求坡】 end={} window={}..{} stations={} accepted={}",
                    end, candidate.first(), candidate.last(), candidate.path().size(), accepted);
            return accepted;
        }
    }

    /** 所有普通窗口都比较完才增加一轮高山整格候选，实际交付仍由同一个正式验收回调决定。 */
    static boolean tryGradeModes(List<BlockPos> path, int station, ProfileConflict conflict, int limit,
            int ordinaryPerTwo, IntPredicate search) {
        if (search.test(ordinaryPerTwo)) return true;
        return ordinaryPerTwo == 1
                && (conflict.reason() == ProfileConflict.Reason.LOCKED_HEIGHT
                        || conflict.reason() == ProfileConflict.Reason.SLOPE_WINDOW)
                && ((long) conflict.requiredMinY() - conflict.reachableMaxY() >= 12L
                        || localHeightRange(path, station, limit) >= 12L)
                && search.test(2);
    }

    private static long localHeightRange(List<BlockPos> path, int station, int radius) {
        var center = path.get(station);
        int from = circleContextBoundary(path, station, center, radius, -1);
        int to = circleContextBoundary(path, station, center, radius, 1);
        int minY = center.getY(), maxY = center.getY();
        // 正式冲突只差一格时，附近高山仍可能需要整格接坡；远山不能影响当前普通路段。
        for (int i = from; i <= to; i++) {
            int y = path.get(i).getY();
            minY = Math.min(minY, y);
            maxY = Math.max(maxY, y);
        }
        return (long) maxY - minY;
    }

    private boolean tryWindows(List<BlockPos> path, int station, ProfileConflict conflict,
            int limit, int perTwo, boolean wholeBlock,
            Predicate<List<BlockPos>> accept) {
        int step = config.localRepairGridStep();
        var repairConfig = config.withPathGridStep(step);
        var sampler = cache.getAccurateSampler(level);
        String grade = wholeBlock ? "whole_block" : "ordinary";
        if (wholeBlock) LOGGER.info("【普通方案未接受，进入高山整格局部候选】 [ROAD-PROFILE-GRADE] grade={} perTwo={} reason={} missingY={} localRelief={} center={} radius={}",
                grade, perTwo, conflict.reason(), (long) conflict.requiredMinY() - conflict.reachableMaxY(),
                localHeightRange(path, station, limit), path.get(station), limit);
        for (Window window : windows(path, station, conflict, width, limit)) {
            if (!ProfileCandidateScope.hasRecoveryTime()) return false;
            BlockPos center = path.get(window.center());
            int radius = window.radius();
            int inside = radius - 3 * step;
            if (inside <= 0) continue;
            // 圆内的连续折返一并处理，给路宽和采样接边保留原余量。
            int from = circleContextBoundary(path, window.center(), center, inside, -1);
            int to = circleContextBoundary(path, window.center(), center, inside, 1);
            if (to <= from + 1) continue;
            var slice = new Slice(path, from, to);
            var original = slice.original();
            if (!AccurateGradeRepairPlanner.awaitLocalStructureCircle(
                    level, connection, center, radius + (width + 1) / 2)) return false;
            var exclude = from < station && station < to ? awayFromColumn(path.get(station), window.exclusion())
                    : AccurateGradeRepairPlanner.EdgeObstacle.NONE;
            var searchWindow = new LocalRouteSearch.Window(radius, step, null, center);
            var search = new LocalRouteSearch(original, sampler, repairConfig, searchWindow);
            // 地表候选被拒后在同一窗口继续比较洞内和混合走法。
            for (boolean tunnel : new boolean[]{false, true}) {
                if (!ProfileCandidateScope.hasRecoveryTime()) return false;
                List<BlockPos> replacement;
                var check = new CandidateCheck(slice, wholeBlock, accept);
                String mode = tunnel ? "tunnel" : "surface";
                // 窗外路段还能调坡，只参与代价比较。拼回整路后再按正式剖面检查净空。
                var exterior = new ExteriorRouteContext(path, from, to, width, tunnel, exclude);
                try (var scope = StructureAvoidanceService.activatePlanningSnapshot(level, connection, width / 2)) {
                    var constraints = constraints(original, exterior, tunnel, perTwo);
                    // 整路复核沿用外层保护范围，避免局部追加的路宽影响窗口以外的桥隧。
                    replacement = search.findLocalRoute(constraints, route -> scope.testInParent(() -> {
                                if (check.test(route)) return true;
                                LOGGER.info("【纵断面局部候选淘汰原因】 [ROAD-PROFILE-CANDIDATE] mode={} grade={} perTwo={} center={} candidate={} reason={} stations={}",
                                        mode, grade, perTwo, center, check.attempts, check.verdict, route.size());
                                return false;
                            }));
                } finally {
                    LOGGER.info("【局部搜索已比较窗口外草稿路腿】 [ROAD-PROFILE-EXTERIOR] mode={} grade={} window={}..{} exteriorEdges={} queries={} penalized={} peakCost={} treatment=soft_cost",
                            mode, grade, from, to, exterior.edgeCount(),
                            exterior.queries(), exterior.penalized(), exterior.peakCost());
                }
                String searchDiag = SearchBudgetPolicy.consumeLocalSearchDiag();
                if (replacement != null) {
                    LOGGER.info("【纵断面局部绕行接受】 [ROAD-PROFILE-SEARCH] mode={} grade={} perTwo={} center={} radius={} window={}..{} candidates={} {}",
                            mode, grade, perTwo, center, radius, from, to, check.attempts, searchDiag);
                    return true;
                }
                LOGGER.info("【纵断面局部绕行未接受】 [ROAD-PROFILE-SEARCH] mode={} grade={} perTwo={} center={} radius={} step={} window={}..{} reason={} candidates={} {}",
                        mode, grade, perTwo, center, radius, step, from, to, check.verdict, check.attempts, searchDiag);
            }
        }
        return false;
    }

    private LocalRouteSearch.Constraints constraints(List<BlockPos> original, ExteriorRouteContext exterior,
            boolean tunnel, int perTwo) {
        int clearance = (width + 1) / 2;
        int floor = Integer.MIN_VALUE;
        if (tunnel) {
            int lowerEnd = Math.min(original.getFirst().getY(), original.getLast().getY());
            floor = Math.max(level.getMinBuildHeight(), lowerEnd - CoarseHeightAwarePlanner.foldClearance());
        }
        return new LocalRouteSearch.Constraints(exterior, tunnel, clearance, floor, false, width, perTwo, !tunnel);
    }

    /** 拼接区间包含两端，替换时保留区间外的每一个原站。 */
    private record Slice(List<BlockPos> path, int from, int to) {
        List<BlockPos> original() {
            return path.subList(from, to + 1);
        }

        List<BlockPos> replace(List<BlockPos> replacement) {
            var candidate = new ArrayList<BlockPos>(path.size() - (to - from + 1) + replacement.size());
            candidate.addAll(path.subList(0, from));
            candidate.addAll(replacement);
            candidate.addAll(path.subList(to + 1, path.size()));
            return candidate;
        }
    }

    /** 每种走法独立累计本窗口的尝试次数和最后一次拒绝原因。 */
    private final class CandidateCheck {
        private final Slice slice;
        private final boolean wholeBlock;
        private final Predicate<List<BlockPos>> accept;
        private int attempts;
        private String verdict = "no_candidate";

        CandidateCheck(Slice slice, boolean wholeBlock, Predicate<List<BlockPos>> accept) {
            this.slice = slice;
            this.wholeBlock = wholeBlock;
            this.accept = accept;
        }

        boolean test(List<BlockPos> route) {
            attempts++;
            verdict = "missing_route";
            if (route == null || route.size() < 2) return false;
            var candidate = slice.replace(route);
            verdict = "corridor_rejected";
            if (RawPathSearch.keepAllowedReplacement(config, slice.path(), candidate) != candidate) return false;
            verdict = "profile_or_geometry_rejected";
            if (!ProfileCandidateScope.testLocalCandidate(candidate, wholeBlock, accept)) return false;
            verdict = "accepted";
            return true;
        }
    }

    record PinnedApproach(int from, int to, BlockPos center, int radius) {
        boolean needsMountainDetour(ProfileConflict conflict) {
            return conflict.reason() == ProfileConflict.Reason.LOCKED_HEIGHT && conflict.hasGradeDeficit()
                    && (conflict.limitingStation() < from || conflict.limitingStation() > to
                    // 缺少一个半径的坡长就比较盘山方案，不能先假定直达搜索能提供整个圆直径的额外路程。
                    || PinnedMountainDetour.missingRun(conflict) > radius);
        }
    }

    static int circleContextBoundary(List<BlockPos> path, int station, BlockPos center, int radius, int direction) {
        int index = station;
        long radiusSquared = (long) radius * radius;
        for (int next = index + direction; next >= 0 && next < path.size(); next += direction) {
            var point = path.get(next);
            if (Bounds.horizontalDistanceSquared(point.getX(), point.getZ(), center.getX(), center.getZ()) > radiusSquared) break;
            index = next;
        }
        return index;
    }

    static PinnedApproach pinnedApproach(List<BlockPos> path, ProfileConflict conflict, int limit) {
        int endpoint = conflict.station(), join = conflict.limitingStation();
        if (!conflict.hasGradeDeficit()
                || endpoint != 0 && endpoint != path.size() - 1
                || join < 0 || join >= path.size()) return null;
        var a = path.get(endpoint);
        var b = path.get(join);
        // 围绕两端而不是低点开窗，让搜索能把真实村口锁高和完整的接坡距离一起考虑。
        int x = (int) Math.floorDiv((long) a.getX() + b.getX(), 2L);
        int z = (int) Math.floorDiv((long) a.getZ() + b.getZ(), 2L);
        double required = Math.max(Math.hypot(a.getX() - x, a.getZ() - z),
                Math.hypot(b.getX() - x, b.getZ() - z));
        if (required == 0) return null;
        if (required > limit) return highEndWindow(path, endpoint, join, limit);
        // 过近的冲突也给折返留空间；大窗口仍受玩家设置限制。
        int radius = Math.min(limit, Math.max(24, (int) Math.ceil(required) + 32));
        return new PinnedApproach(Math.min(endpoint, join), Math.max(endpoint, join), new BlockPos(x, b.getY(), z), radius);
    }

    /** 低谷与村口装不进同一个圆窗时，先在高端借山腰延长接坡，低谷仍交给原局搜。 */
    private static PinnedApproach highEndWindow(List<BlockPos> path, int endpoint, int join, int limit) {
        int direction = Integer.signum(join - endpoint);
        var anchor = path.get(endpoint);
        // 圆心沿原路向低谷移动半径的一半，村口外侧也留出转弯空间。
        int middle = circleContextBoundary(path, endpoint, anchor, limit / 2, direction);
        var center = path.get(middle);
        int edge = circleContextBoundary(path, endpoint, center, limit, direction);
        if (Math.abs(edge - endpoint) < 2) return null;
        return new PinnedApproach(Math.min(endpoint, edge), Math.max(endpoint, edge), center, limit);
    }

    private boolean tryPinnedApproach(List<BlockPos> path, ProfileConflict conflict, PinnedApproach window,
            Predicate<List<BlockPos>> accept) {
        var sampler = cache.getAccurateSampler(level);
        var rawStart = path.get(window.from());
        var rawEnd = path.get(window.to());
        // 折返不能从粗稿的 Y 继续爬；固定端来自纵断面见证，另一端用真实接地点高度。
        var start = rawStart.atY(window.from() == conflict.station() ? conflict.requiredMinY()
                : sampler.surfaceHeight(rawStart.getX(), rawStart.getZ()));
        var end = rawEnd.atY(window.to() == conflict.station() ? conflict.requiredMinY()
                : sampler.surfaceHeight(rawEnd.getX(), rawEnd.getZ()));
        var center = window.center();
        int radius = window.radius();
        // 横断面比中心线宽，给结构探测额外保留实际路幅。
        if (!AccurateGradeRepairPlanner.awaitLocalStructureCircle(
                level, connection, center, radius + (width + 1) / 2)) return false;
        // 此处按一格爬坡。把两格网格的邻列高度当成本列，会制造不存在的断坡或放行超限填方。
        var terrain = FullRegionPlanningAdapter.sampleLocalTerrain(level, cache, center, radius, 1, start, end);
        var original = path.subList(window.from(), window.to() + 1);
        double grade = CoarseHeightAwarePlanner.surfaceGradeLimit();
        double length = AccurateGradeRepairPlanner.routeLength(original);
        // 限制站用精采地表接回，少了失败见证中的填方余量，搜索的行程要计入这部分高差。
        double rise = Math.abs((double) end.getY() - start.getY());
        double deficit = Math.max((double) conflict.requiredMinY() - conflict.reachableMaxY(),
                rise - (original.size() - 1) * grade);
        double maxLength = pinnedApproachLengthBudget(length, rise, deficit, grade, radius);
        List<BlockPos> replacement;
        try (var scope = StructureAvoidanceService.activatePlanningSnapshot(level, connection, width / 2)) {
            boolean fromStart = window.from() == conflict.station();
            var approachConfig = RawPathSearch.respectPinnedVillageBoundary(
                    config, connection, fromStart ? start : end, fromStart);
            replacement = CoarseHeightAwarePlanner.findPinnedApproach(level, start, end, terrain,
                    approachConfig, maxLength, deficit / grade,
                    // 局部硬保护的额外路幅不能影响回调重算整条路的桥隧。
                    next -> scope.testInParent(() -> acceptPinnedApproach(path, window, next, accept, maxLength)));
        } finally {
            terrain.dispose();
        }
        if (replacement == null) return rejectPinnedApproach(window, maxLength, "search_exhausted");
        LOGGER.info("【固定村口接坡接受】 center={} radius={} window={}..{} 施工站={}",
                center, radius, window.from(), window.to(), replacement.size());
        return true;
    }

    private boolean acceptPinnedApproach(List<BlockPos> path, PinnedApproach window,
            List<BlockPos> replacement, Predicate<List<BlockPos>> accept, double maxLength) {
        if (touchesExterior(path, window, replacement)) return rejectPinnedApproach(window, maxLength, "overlap");
        var candidate = new Slice(path, window.from(), window.to()).replace(replacement);
        // 新草稿仍由正式纵断面和施工检查验收，局部估算不能替代保护列、覆土和路幅检查。
        if (RawPathSearch.keepAllowedReplacement(config, path, candidate) != candidate) {
            return rejectPinnedApproach(window, maxLength, "corridor");
        }
        if (!accept.test(List.copyOf(candidate))) return rejectPinnedApproach(window, maxLength, "profile_or_geometry");
        return true;
    }

    static double pinnedApproachLengthBudget(double baseline, double rise, double deficit, double grade, int radius) {
        double ordinaryBudget = CoarseHeightAwarePlanner.surfaceLengthBudget(baseline, 1.0D, deficit, grade);
        // 逐站坡限下，斜走一站计一站爬升量，却计 √2 格水平长度。给必要的爬升站留足这部分路程。
        double climbingBudget = Math.ceil(Math.ceil(rise / grade) * Math.sqrt(2.0D));
        // 两岸近时原线的倍数会把必要的折返剪掉。空间、状态数和时限仍由搜索窗口控制。
        double gradeBudget = Math.max(climbingBudget, SearchBudgetPolicy.climbLength(rise));
        return Math.max(2.0D * radius, Math.max(ordinaryBudget, gradeBudget));
    }

    private static boolean rejectPinnedApproach(PinnedApproach window, double lengthLimit, String reason) {
        // 区分单个替代接坡被拒与整个窗口用尽，方便针对实地失败复放。
        LOGGER.info("【固定村口接坡未接受】 center={} radius={} window={}..{} lengthLimit={} reason={}",
                window.center(), window.radius(), window.from(), window.to(), Math.round(lengthLimit), reason);
        return false;
    }

    static boolean touchesExterior(List<BlockPos> path, PinnedApproach window, List<BlockPos> replacement) {
        var exterior = new Long2ObjectOpenHashMap<List<Integer>>(path.size() - (window.to() - window.from() + 1));
        // 粗筛保留每层高度。只拒绝净空不足的重叠，足够高的另一层还要交给正式全幅终验。
        for (int i = 0; i < path.size(); i++) {
            if (i < window.from() || i > window.to()) {
                var pos = path.get(i);
                exterior.computeIfAbsent(Bounds.key(pos.getX(), pos.getZ()), ignored -> new ArrayList<>()).add(pos.getY());
            }
        }
        for (var pos : replacement) {
            var levels = exterior.get(Bounds.key(pos.getX(), pos.getZ()));
            if (levels == null) continue;
            for (int y : levels) {
                if (Math.abs((long) pos.getY() - y) < CoarseHeightAwarePlanner.foldClearance() + 2) return true;
            }
        }
        return false;
    }

    /** 常规近绕失败后，第二个圆窗向锁高点挪动，给接坡一侧更多纵深。两个圆窗半径都受原设置约束。 */
    static List<Window> windows(List<BlockPos> path, int station, ProfileConflict conflict, int width, int limit) {
        int narrow = Math.min(48, limit);
        int roadHalfWidth = Math.max(1, width / 2);
        var near = new Window(station, narrow, roadHalfWidth);
        int center = station;
        int exclusion = roadHalfWidth;
        if (conflict.reason() == ProfileConflict.Reason.LOCKED_HEIGHT && conflict.station() != station) {
            int anchor = conflict.station();
            center = anchor < station
                    ? Math.max(anchor, ConflictDetector.walkContextStart(path, station, limit / 4))
                    : Math.min(anchor, ConflictDetector.walkContextEnd(path, station, limit / 4));
            // 严重落差时不再贴着同一个低洼点重试。这里只提候选，不能解除正式高程约束。
            int deficit = conflict.requiredMinY() - conflict.reachableMaxY();
            exclusion = Math.max(roadHalfWidth, Math.min(limit / 4, deficit));
        }
        var approach = new Window(center, limit, exclusion);
        return near.equals(approach) ? List.of(near) : List.of(near, approach);
    }

    /** 粗网格边可能跳过低柱；按边到低柱的距离限制，不只检查网格端点。 */
    private static AccurateGradeRepairPlanner.EdgeObstacle awayFromColumn(BlockPos center, double clearance) {
        return (from, to) -> {
            double dx = to.getX() - from.getX(), dz = to.getZ() - from.getZ();
            double x = center.getX() - from.getX(), z = center.getZ() - from.getZ();
            double lengthSquared = dx * dx + dz * dz;
            double t = lengthSquared == 0 ? 0 : Math.clamp((x * dx + z * dz) / lengthSquared, 0.0D, 1.0D);
            double ex = x - t * dx, ez = z - t * dz;
            return ex * ex + ez * ez < clearance * clearance;
        };
    }
}
