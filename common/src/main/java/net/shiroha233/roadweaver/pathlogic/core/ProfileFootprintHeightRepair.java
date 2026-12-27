/* 文件职责：完整路幅相交时，先在同走廊试平缓平台，再交回几何搜索。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.List;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadHeightInterpolator;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps;
import net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator.FootprintClash;
import net.shiroha233.roadweaver.util.TaskFailures;
import net.shiroha233.roadweaver.util.RouteFailureScope;

/** 平台只是候选约束。真实接点、桥面、覆土、坡限和整幅净空仍经原入口重验。 */
final class ProfileFootprintHeightRepair {
    private ProfileFootprintHeightRepair() {}
    private record TrialFailure(RoadProfileRecovery.Profile profile, FootprintClash clash) {}

    static final class Budget {
        private int remaining;
        private Set<List<net.minecraft.core.BlockPos>> reservedGeometry = new HashSet<>();
        private final java.util.Set<List<net.minecraft.core.BlockPos>> geometry = new HashSet<>();

        Budget(int limit) { remaining = limit; }

        boolean canTryCombinedWindow() {
            return remaining - reservedGeometry.size() > 1;
        }

        boolean take() {
            if (!ProfileCandidateScope.hasRecoveryTime()) return false;
            if (remaining <= 0) RouteFailureScope.note(RouteFailureScope.Reason.TRIAL_LIMIT);
            if (remaining <= reservedGeometry.size()) return false;
            remaining--;
            return true;
        }

        <T> T preservingGeometryTrials(List<List<net.minecraft.core.BlockPos>> candidates,
                java.util.function.Supplier<T> action) {
            var previous = reservedGeometry;
            var active = new LinkedHashSet<List<net.minecraft.core.BlockPos>>();
            for (var candidate : candidates) {
                var key = List.copyOf(candidate);
                if (geometry.contains(key) || active.contains(key)) continue;
                if (active.size() >= remaining) break;
                active.add(key);
            }
            reservedGeometry = active;
            try {
                // 只保留当前分支的兄弟首次试算，子分支运行时暂挂祖先后备，退出后再恢复未试项。
                return action.get();
            } finally {
                var restored = new LinkedHashSet<List<net.minecraft.core.BlockPos>>();
                for (var candidate : previous) {
                    if (restored.size() == remaining) break;
                    if (!geometry.contains(candidate)) restored.add(candidate);
                }
                reservedGeometry = restored;
            }
        }

        boolean takeGeometry(List<net.minecraft.core.BlockPos> candidate) {
            if (!ProfileCandidateScope.hasRecoveryTime()) return false;
            // 全路恢复沿用同一额度和候选集合，递归遇到同一个弯道时不能重复评估相同走线。
            var key = List.copyOf(candidate);
            if (geometry.contains(key)) return false;
            boolean reserved = reservedGeometry.remove(key);
            if (remaining <= 0) RouteFailureScope.note(RouteFailureScope.Reason.TRIAL_LIMIT);
            if (!reserved && remaining <= reservedGeometry.size()) return false;
            remaining--;
            return geometry.add(key);
        }
    }

    static RoadProfileRecovery.Profile tryCandidates(RoadProfileRecovery.Profile before, int width,
            ProfileConflict conflict, Function<List<RoadSegmentPlacement>, RoadProfileRecovery.Profile> profiles) {
        return tryCandidates(before, width, conflict, profiles, Function.identity(), new Budget(3));
    }

    static RoadProfileRecovery.Profile tryCandidates(RoadProfileRecovery.Profile before, int width,
            ProfileConflict conflict, Function<List<RoadSegmentPlacement>, RoadProfileRecovery.Profile> profiles,
            Function<RoadProfileRecovery.Profile, RoadProfileRecovery.Profile> continuation, Budget budget) {
        return tryCandidates(before, width, conflict, profiles, continuation, budget, false);
    }

    static RoadProfileRecovery.Profile tryCandidates(RoadProfileRecovery.Profile before, int width,
            ProfileConflict conflict, Function<List<RoadSegmentPlacement>, RoadProfileRecovery.Profile> profiles,
            Function<RoadProfileRecovery.Profile, RoadProfileRecovery.Profile> continuation, Budget budget,
            boolean continueIndependentClashes) {
        return new PlatformRecovery(before, width, conflict, profiles, continuation, budget,
                continueIndependentClashes).run();
    }

    private record PlatformWindow(int first, int last, int repairFirst, int repairLast) {}

    private record SupportWindow(int first, int last, int earlierEdge, int laterEdge,
            int earlierOwner, int laterOwner) {}

    private record PlatformTrial(RoadProfileRecovery.Profile accepted, TrialFailure failure) {
        boolean completed() { return failure == null; }
    }

    private enum AttemptStatus { ACCEPTED, NEXT_HEIGHT, BUDGET_EXHAUSTED }

    private record AttemptResult(AttemptStatus status, RoadProfileRecovery.Profile profile) {}

    /** 候选恢复共用高度去重与额度，单个高度的扩展窗口只在该高度内沿用。 */
    private static final class PlatformRecovery {
        private final RoadProfileRecovery.Profile before;
        private final int width;
        private final ProfileConflict conflict;
        private final Function<List<RoadSegmentPlacement>, RoadProfileRecovery.Profile> profiles;
        private final Function<RoadProfileRecovery.Profile, RoadProfileRecovery.Profile> continuation;
        private final Budget budget;
        private final boolean continueIndependentClashes;
        private final int context;
        private boolean platformBlockedByPin;
        private boolean combinedWindowTried;

        PlatformRecovery(RoadProfileRecovery.Profile before, int width, ProfileConflict conflict,
                Function<List<RoadSegmentPlacement>, RoadProfileRecovery.Profile> profiles,
                Function<RoadProfileRecovery.Profile, RoadProfileRecovery.Profile> continuation, Budget budget,
                boolean continueIndependentClashes) {
            this.before = before;
            this.width = width;
            this.conflict = conflict;
            this.profiles = profiles;
            this.continuation = continuation;
            this.budget = budget;
            this.continueIndependentClashes = continueIndependentClashes;
            this.context = Math.max(2, width);
        }

        RoadProfileRecovery.Profile run() {
            int a = conflict.station(), b = conflict.limitingStation(), count = before.segments().size();
            if (a < 0 || b < 0 || a >= count || b >= count || a == b) return null;
            int low = Math.min(before.heights().get(a), before.heights().get(b));
            int high = Math.max(before.heights().get(a), before.heights().get(b));
            var result = tryHeights(Math.min(a, b), Math.max(a, b), low, low + (high - low) / 2, high);
            if (result.status() != AttemptStatus.NEXT_HEIGHT || !platformBlockedByPin
                    || low == high || conflict.repairCenter() == null) {
                return result.profile();
            }
            return tryPavingOwners(a, b, high, low);
        }

        /** 两中心之间铺平可能吃掉入口坡长。普通路共列由别站铺设时，把平台移到实际取高区间再试。 */
        private RoadProfileRecovery.Profile tryPavingOwners(int a, int b, int high, int low) {
            var centers = before.segments().stream().map(RoadSegmentPlacement::middlePos).toList();
            // 纵坡草稿可能只改了站高，跨度仍挂在原来的 Y 上。按施工归属排除特殊站，保留原跨度约束。
            var masks = ConstructionSpanMasks.forSpans(centers, before.spans(), 0);
            if (masks.fixedGradeAt(a) || masks.fixedGradeAt(b)) return null;
            int[] profile = before.heights().stream().mapToInt(Integer::intValue).toArray();
            var column = conflict.repairCenter();
            int left = RoadHeightInterpolator.stationPavingOwner(column, before.segments().get(a).positions(), a, centers, profile);
            int right = RoadHeightInterpolator.stationPavingOwner(column, before.segments().get(b).positions(), b, centers, profile);
            if (left < 0 || right < 0 || Math.abs((long) profile[left] - profile[right]) < 2) return null;
            int first = Math.min(left, right), last = Math.max(left, right);
            if (first == Math.min(a, b) && last == Math.max(a, b)) return null;
            return tryHeights(first, last, high, low).profile();
        }

        private AttemptResult tryHeights(int first, int last, int... heights) {
            var triedHeights = new HashSet<Integer>();
            for (int attempt = 0; attempt < heights.length; attempt++) {
                int height = heights[attempt];
                // 两中心等高仍可能因邻站插值争用洞壳，同高平台只保留一个高度候选。
                if (!triedHeights.add(height)) continue;
                var result = tryHeight(attempt + 1, height, first, last, triedHeights);
                if (result.status() != AttemptStatus.NEXT_HEIGHT) return result;
            }
            return new AttemptResult(AttemptStatus.NEXT_HEIGHT, null);
        }

        /** 当前高度只在邻接见证实际扩大核心时重算，锁高见证可以在同案中补试高度。 */
        private AttemptResult tryHeight(int attempt, int height, int first, int last, Set<Integer> triedHeights) {
            int a = conflict.station(), b = conflict.limitingStation();
            int count = before.segments().size();
            var window = new PlatformWindow(first, last, Math.max(0, first - context),
                    Math.min(count - 1, last + context));
            PlatformWindow incremental = null;
            int incrementalHeight = height;
            var combinedHeights = new HashSet<Integer>();
            while (true) {
                if (incremental != null && !budget.canTryCombinedWindow()) {
                    window = incremental;
                    height = incrementalHeight;
                    incremental = null;
                }
                // 平台试案、扩核心和后续恢复共用本路额度。
                if (!budget.take()) {
                    Road.LOGGER.info("【同走廊平台候选已达本路总额度】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_footprint result=trial_limit platform={}..{} repairWindow={}..{}",
                            window.first(), window.last(), window.repairFirst(), window.repairLast());
                    return new AttemptResult(AttemptStatus.BUDGET_EXHAUSTED, null);
                }
                long started = System.nanoTime();
                boolean[] continuing = {false};
                Road.LOGGER.info("【完整路幅冲突先试同走廊平台调坡】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_footprint attempt={} platform={}..{} repairWindow={}..{} platformY={} remainingTrials={} witnessStations={}/{} witnessY={}/{}",
                        attempt, window.first(), window.last(), window.repairFirst(), window.repairLast(), height,
                        budget.remaining, b, a, before.heights().get(b), before.heights().get(a));
                try {
                    var trial = solvePlatformTrial(attempt, window, height, started, continuing);
                    if (trial.completed()) {
                        if (trial.accepted() != null || incremental == null) {
                            return new AttemptResult(AttemptStatus.ACCEPTED, trial.accepted());
                        }
                        window = incremental;
                        height = incrementalHeight;
                        incremental = null;
                        continue;
                    }
                    var result = trial.failure().profile();
                    var clash = trial.failure().clash();
                    Road.LOGGER.info("【同走廊平台调坡仍有完整路幅冲突】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_footprint attempt={} platform={}..{} repairWindow={}..{} platformY={} result=footprint_rejected pos={} stations={}/{} profileY={}/{} elapsedMs={}",
                            attempt, window.first(), window.last(), window.repairFirst(), window.repairLast(), height,
                            clash.column(), clash.earlier(), clash.later(), result.heights().get(clash.earlier()),
                            result.heights().get(clash.later()), elapsedMillis(started));
                    var expanded = expandWindow(window, height, result, clash, count);
                    if (expanded == null) {
                        if (incremental == null) break;
                        window = incremental;
                        height = incrementalHeight;
                        incremental = null;
                        continue;
                    }
                    window = expanded;
                    if (!combinedWindowTried && budget.canTryCombinedWindow()) {
                        combinedWindowTried = true;
                        var combined = combineWindow(window, result, width, conflict.repairCenter(), context);
                        if (combined != null) {
                            incremental = window;
                            incrementalHeight = height;
                            combinedHeights.add(height);
                            window = combined;
                            Road.LOGGER.info("【合并连续路幅冲突的调坡窗口】 [ROAD-FIXED-CORRIDOR] result=combined_window platform={}..{} nextPlatform={}..{}",
                                    incremental.first(), incremental.last(), window.first(), window.last());
                        }
                    }
                    continue;
                } catch (ProfileConflict.Rejected rejected) {
                    Road.LOGGER.info("【同走廊平台候选未通过验收】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_footprint attempt={} platform={}..{} repairWindow={}..{} platformY={} result={} conflict={} elapsedMs={}",
                            attempt, window.first(), window.last(), window.repairFirst(), window.repairLast(), height,
                            continuing[0] ? "continuation_rejected" : "profile_rejected",
                            rejected.conflict(), elapsedMillis(started));
                    // 两种窗口各自按锚点补试高度，合并失败时不能跳过原窗口的同一高度。
                    boolean speculative = incremental != null;
                    boolean previouslyBlocked = platformBlockedByPin;
                    Integer nextHeight = speculative && !budget.canTryCombinedWindow()
                            ? null : guidedHeight(height, window, continuing[0], rejected.conflict());
                    if (speculative) platformBlockedByPin = previouslyBlocked;
                    if (nextHeight != null && (speculative ? combinedHeights : triedHeights).add(nextHeight)) {
                        Road.LOGGER.info("【按真实锁高见证补试平台高度】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_footprint result=bound_guided_height oldPlatformY={} nextPlatformY={} platform={}..{} repairWindow={}..{} conflict={} remainingTrials={}",
                                height, nextHeight, window.first(), window.last(), window.repairFirst(),
                                window.repairLast(), rejected.conflict(), budget.remaining);
                        height = nextHeight;
                        continue;
                    }
                } catch (RuntimeException rejected) {
                    TaskFailures.rethrowIfCancelledOrFatal(rejected);
                    // 普通重算失败按当前候选拒绝处理，取消与致命错误仍沿原异常出口传播。
                    Road.LOGGER.info("【同走廊平台调坡重算失败】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_footprint attempt={} platform={}..{} repairWindow={}..{} platformY={} result=evaluation_rejected cause={} elapsedMs={}",
                            attempt, window.first(), window.last(), window.repairFirst(), window.repairLast(),
                            height, rejected.toString(), elapsedMillis(started));
                }
                if (incremental != null) {
                    // 合并是候选顺序优化。窗口受硬锚限制时，恢复逐步扩张的接坡机会。
                    window = incremental;
                    height = incrementalHeight;
                    incremental = null;
                    continue;
                }
                break;
            }
            return new AttemptResult(AttemptStatus.NEXT_HEIGHT, null);
        }

        private PlatformTrial solvePlatformTrial(int attempt, PlatformWindow window, int height,
                long started, boolean[] continuing) {
            int platformFirst = window.first(), platformLast = window.last();
            int approachFirst = window.repairFirst(), approachLast = window.repairLast();
            var rejected = new TrialFailure[1];
            var accepted = RoadProfileRecovery.solveRetainingPlatform(before, platformFirst, platformLast, height,
                    approachFirst, approachLast, profiles, result -> {
                        var clash = RoadProfileRecovery.localFootprintClash(before, result, width, conflict.repairCenter());
                        if (clash != null) {
                            long gap = Math.max(0L, (long) Math.max(platformFirst, clash.earlier())
                                    - Math.min(platformLast, clash.later()));
                            if (continueIndependentClashes && (gap > context
                                    || spatiallyIndependentClash(result, width, conflict, clash,
                                            platformFirst, platformLast, context))) {
                                // 保持当前核心锁定，在同一恢复作用域内联立另一个空间冲突。
                                Road.LOGGER.info("【当前平台继续联立独立路幅冲突】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_footprint result=independent_clash_handoff platform={}..{} repairWindow={}..{} platformY={} pos={} stations={}/{} gap={} remainingTrials={} budget=shared",
                                        platformFirst, platformLast, approachFirst, approachLast, height,
                                        clash.column(), clash.earlier(), clash.later(), gap, budget.remaining);
                                continuing[0] = true;
                                var completed = continuation.apply(result);
                                return completed == null ? null : RoadProfileRecovery.checkedProfile(completed, width);
                            }
                            rejected[0] = new TrialFailure(result, clash);
                            return null;
                        }
                        Road.LOGGER.info("【同走廊平台调坡已通过局部完整路幅验收】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_footprint attempt={} platform={}..{} repairWindow={}..{} platformY={} result=local_ready elapsedMs={}",
                                attempt, platformFirst, platformLast, approachFirst, approachLast, height,
                                elapsedMillis(started));
                        ProfileCandidateScope.rememberVerifiedPlatform(result, conflict.station());
                        // continuation运行在RetainedSolve内，外层已验核心继续作为硬约束。
                        continuing[0] = true;
                        return continuation.apply(result);
                    });
            return new PlatformTrial(accepted, rejected[0]);
        }

        private PlatformWindow expandWindow(PlatformWindow current, int height,
                RoadProfileRecovery.Profile result, FootprintClash clash, int count) {
            var support = expandToActualSupport(current, result, clash);
            long gap = Math.max(0L, (long) Math.max(current.first(), clash.earlier())
                    - Math.min(current.last(), clash.later()));
            long growth = (long) support.last() - support.first()
                    - ((long) current.last() - current.first());
            // 新增很长的站段只并入与本地争用见证连通的同一空间簇。
            boolean spatialClosure = growth > 2L * context && gap <= context
                    && sameSpatialCluster(result, width, current.first(), current.last(), support.first(),
                            support.last(), conflict.repairCenter(), context);
            if (growth > 0 && gap <= context && (growth <= 2L * context || spatialClosure)) {
                int repairFirst = Math.max(0, support.first() - context);
                int repairLast = Math.min(count - 1, support.last() + context);
                Road.LOGGER.info("【邻接路幅争用沿实际见证扩大平台核心并重留接坡】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_footprint result=core_expanded platform={}..{} nextPlatform={}..{} repairWindow={}..{} nextRepairWindow={}..{} gap={} addedStations={} supportEdge={}/{} supportOwner={}/{} platformY={} remainingTrials={} stations={}/{} spatialClosure={}",
                        current.first(), current.last(), support.first(), support.last(), current.repairFirst(),
                        current.repairLast(), repairFirst, repairLast, gap, growth, support.earlierEdge(),
                        support.laterEdge(), support.earlierOwner(), support.laterOwner(), height, budget.remaining,
                        clash.earlier(), clash.later(), spatialClosure);
                return new PlatformWindow(support.first(), support.last(), repairFirst, repairLast);
            }
            if (growth > 0) {
                Road.LOGGER.info("【当前平台不合并远处或跨度过大的争用，保留其他候选】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_footprint result=expansion_deferred reason={} platform={}..{} proposedPlatform={}..{} repairWindow={}..{} gap={} addedStations={} context={} supportOwner={}/{} stations={}/{}",
                        gap > context ? "independent_witness" : "outside_spatial_cluster", current.first(),
                        current.last(), support.first(), support.last(), current.repairFirst(), current.repairLast(),
                        gap, growth, context, support.earlierOwner(), support.laterOwner(), clash.earlier(), clash.later());
            }
            return null;
        }

        /** 同高中心由邻边或铺面列支撑冲突时，核心须包含实际改变候选高程的支撑站。 */
        private SupportWindow expandToActualSupport(PlatformWindow current,
                RoadProfileRecovery.Profile result, FootprintClash clash) {
            int first = Math.min(current.first(), clash.earlier());
            int last = Math.max(current.last(), clash.later());
            int earlierEdge = -1, laterEdge = -1, earlierOwner = -1, laterOwner = -1;
            if (first == current.first() && last == current.last()
                    && result.heights().get(clash.earlier()).equals(result.heights().get(clash.later()))) {
                var centers = result.segments().stream().map(RoadSegmentPlacement::middlePos).toList();
                earlierEdge = RoadHeightInterpolator.nearestProjectionEdgeNear(clash.column().getX(),
                        clash.column().getZ(), centers, clash.earlier(), 2);
                laterEdge = RoadHeightInterpolator.nearestProjectionEdgeNear(clash.column().getX(),
                        clash.column().getZ(), centers, clash.later(), 2);
                if (earlierEdge >= 0) {
                    first = Math.min(first, earlierEdge);
                    last = Math.max(last, earlierEdge + 1);
                }
                if (laterEdge >= 0) {
                    first = Math.min(first, laterEdge);
                    last = Math.max(last, laterEdge + 1);
                }
                if (first == current.first() && last == current.last() && clash.pavementConflict() != null) {
                    // 普通路按实际铺装归属补支撑站，洞身继续采用原投影判据。
                    var excavated = RoadSpanProfileOps.excavationMask(centers, result.spans());
                    int[] heights = result.heights().stream().mapToInt(Integer::intValue).toArray();
                    if (!excavated[clash.earlier()]) {
                        earlierOwner = RoadHeightInterpolator.stationPavingOwner(clash.column(),
                                result.segments().get(clash.earlier()).positions(), clash.earlier(), centers, heights);
                    }
                    if (!excavated[clash.later()]) {
                        laterOwner = RoadHeightInterpolator.stationPavingOwner(clash.column(),
                                result.segments().get(clash.later()).positions(), clash.later(), centers, heights);
                    }
                    if (earlierOwner >= 0) {
                        first = Math.min(first, earlierOwner);
                        last = Math.max(last, earlierOwner);
                    }
                    if (laterOwner >= 0) {
                        first = Math.min(first, laterOwner);
                        last = Math.max(last, laterOwner);
                    }
                }
            }
            return new SupportWindow(first, last, earlierEdge, laterEdge, earlierOwner, laterOwner);
        }

        private Integer guidedHeight(int height, PlatformWindow window, boolean continuing, ProfileConflict blocked) {
            if (continuing || blocked.reason() != ProfileConflict.Reason.LOCKED_HEIGHT) return null;
            boolean pinnedInCore = blocked.station() >= window.first() && blocked.station() <= window.last();
            boolean limitInCore = blocked.limitingStation() >= window.first() && blocked.limitingStation() <= window.last();
            if (!pinnedInCore && !limitInCore) return null;
            platformBlockedByPin = true;
            if (!pinnedInCore && blocked.hasGradeDeficit()) {
                // 平台限制了远端锁高时，可达上界已经包含接坡能爬升的高度。只把缺口补回平台再重算。
                long next = (long) height + blocked.requiredMinY() - blocked.reachableMaxY();
                return next <= Integer.MAX_VALUE ? (int) next : null;
            }
            int next = height == blocked.requiredMinY() ? blocked.reachableMaxY()
                    : height == blocked.reachableMaxY() ? blocked.requiredMinY() : height;
            return next == height ? null : next;
        }
    }

    /** 站序相接而无法并入原空间簇时，保留硬核心并交后续恢复联立，最终仍须验收整路。 */
    private static boolean spatiallyIndependentClash(RoadProfileRecovery.Profile candidate, int width,
            ProfileConflict conflict, FootprintClash clash,
            int first, int last, int context) {
        int expandedFirst = Math.min(first, clash.earlier());
        int expandedLast = Math.max(last, clash.later());
        long growth = (long) expandedLast - expandedFirst - ((long) last - first);
        long gap = Math.max(0L, (long) Math.max(first, clash.earlier()) - Math.min(last, clash.later()));
        if (growth <= 2L * context || gap > context || conflict.repairCenter() == null) return false;
        var origin = conflict.repairCenter();
        long radius = width + 4L;
        if (Math.max(Math.abs((long) clash.column().getX() - origin.getX()),
                Math.abs((long) clash.column().getZ() - origin.getZ())) <= radius) return false;
        return !sameSpatialCluster(candidate, width, first, last, expandedFirst, expandedLast, origin, context);
    }

    /** 只扫描本次拟并入区间，以原见证所在的连续共列争用簇约束新增路段。 */
    private static boolean sameSpatialCluster(RoadProfileRecovery.Profile profile, int width,
            int first, int last, int expandedFirst, int expandedLast, BlockPos witness, int context) {
        if (witness == null) return false;
        var contested = contestedColumns(profile, width, expandedFirst, expandedLast).keySet();
        var cluster = spatialCluster(contested, witness);
        if (cluster.isEmpty()) return false;
        return staysNearCluster(profile, first, last, expandedFirst, expandedLast, cluster, context);
    }

    private static Set<BlockPos> spatialCluster(Set<BlockPos> contested, BlockPos witness) {
        var origin = witness.atY(0);
        if (!contested.contains(origin)) return Set.of();
        var cluster = new HashSet<BlockPos>();
        var pending = new ArrayDeque<BlockPos>();
        cluster.add(origin);
        pending.add(origin);
        while (!pending.isEmpty()) {
            TaskFailures.throwIfInterrupted();
            var column = pending.remove();
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    var neighbor = column.offset(dx, 0, dz);
                    if (contested.contains(neighbor) && cluster.add(neighbor)) pending.add(neighbor);
                }
            }
        }
        return cluster;
    }

    private static boolean staysNearCluster(RoadProfileRecovery.Profile profile,
            int first, int last, int expandedFirst, int expandedLast, Set<BlockPos> cluster, int context) {
        for (int station = expandedFirst; station <= expandedLast; station++) {
            if (station >= first && station <= last) continue;
            TaskFailures.throwIfInterrupted();
            // 保留共列争用所需的路幅与插值支撑邻域，区间中途离开簇的远腿不能被一起压平。
            if (!nearCluster(profile.segments().get(station).middlePos(), cluster, context)) return false;
        }
        return true;
    }

    /** 一次收集同一空间簇的站序边界，避免每遇到下一列就重新求整条路的高程。 */
    private static PlatformWindow combineWindow(PlatformWindow current, RoadProfileRecovery.Profile profile,
            int width, BlockPos witness, int context) {
        if (witness == null) return null;
        int count = profile.segments().size();
        var contested = contestedColumns(profile, width, 0, count - 1);
        var cluster = spatialCluster(contested.keySet(), witness);
        int first = current.first(), last = current.last();
        for (var column : cluster) {
            var range = contested.get(column);
            first = Math.min(first, range.first);
            last = Math.max(last, range.last);
        }
        if ((long) last - first - (current.last() - current.first()) <= 2L * context
                || !staysNearCluster(profile, current.first(), current.last(), first, last, cluster, context)) return null;
        return new PlatformWindow(first, last, Math.max(0, first - context), Math.min(count - 1, last + context));
    }

    private static final class ContestedRun {
        private int first = Integer.MAX_VALUE;
        private int last;

        void add(int earlier, int later) {
            first = Math.min(first, earlier);
            last = later;
        }
    }

    /** 连续接坡沿用终验的同路腿判据，普通路幅与已选洞壳采用同一套横断面。 */
    private static HashMap<BlockPos, ContestedRun> contestedColumns(
            RoadProfileRecovery.Profile profile, int width, int first, int last) {
        var centers = profile.segments().stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] heights = profile.heights().stream().mapToInt(Integer::intValue).toArray();
        boolean[] excavation = RoadSpanProfileOps.excavationMask(centers, profile.spans());
        double[] distance = new double[centers.size()];
        for (int i = first + 1; i <= last; i++) {
            distance[i] = distance[i - 1] + PathMetricsOps.horizontalDistance(centers.get(i - 1), centers.get(i));
        }
        var visits = new HashMap<BlockPos, List<Integer>>();
        var contested = new HashMap<BlockPos, ContestedRun>();
        for (int i = first; i <= last; i++) {
            TaskFailures.throwIfInterrupted();
            var station = profile.segments().get(i);
            var section = excavation[i] ? PlannedSectionBuilder.plannedSection(station, i, centers, heights, i) : null;
            var footprint = section == null ? station.positions() : section.shell();
            var stationColumns = new HashSet<BlockPos>();
            for (var position : footprint) {
                var column = position.atY(0);
                // 斜坡洞壳可在同列保留不同Y，一站只能占一次，不能把本身识别成另一条路腿。
                if (!stationColumns.add(column)) continue;
                var previous = visits.computeIfAbsent(column, ignored -> new ArrayList<>());
                for (int earlier : previous) {
                    int sectionWidth = excavation[earlier] || excavation[i] ? width + 4 : width;
                    if (!RoadDataValidator.sharesApproach(centers, distance, column, earlier, i, sectionWidth)) {
                        contested.computeIfAbsent(column, unused -> new ContestedRun()).add(earlier, i);
                        break;
                    }
                }
                previous.add(i);
            }
        }
        return contested;
    }

    private static boolean nearCluster(BlockPos center, Set<BlockPos> cluster, int context) {
        for (int dx = -context; dx <= context; dx++) {
            for (int dz = -context; dz <= context; dz++) {
                if (cluster.contains(new BlockPos(center.getX() + dx, 0, center.getZ() + dz))) return true;
            }
        }
        return false;
    }

    private static long elapsedMillis(long started) {
        return (System.nanoTime() - started) / 1_000_000L;
    }
}
