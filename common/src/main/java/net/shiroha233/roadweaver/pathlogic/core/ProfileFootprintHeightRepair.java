/* 文件职责：完整路幅相交时，先在同走廊试平缓平台，再交回几何搜索。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.List;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadHeightInterpolator;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps;
import net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator.FootprintClash;
import net.shiroha233.roadweaver.util.TaskFailures;

/** 平台只是候选约束。真实接点、桥面、覆土、坡限和整幅净空仍经原入口重验。 */
final class ProfileFootprintHeightRepair {
    private ProfileFootprintHeightRepair() {}
    private record TrialFailure(RoadProfileRecovery.Profile profile, FootprintClash clash) {}

    static final class Budget {
        private int remaining;
        private int reservedGeometry;
        private final java.util.Set<List<net.minecraft.core.BlockPos>> geometry = new HashSet<>();

        Budget(int limit) { remaining = limit; }

        boolean take() {
            if (remaining <= reservedGeometry) return false;
            remaining--;
            return true;
        }

        <T> T preservingGeometryTrials(List<List<net.minecraft.core.BlockPos>> candidates,
                java.util.function.Supplier<T> action) {
            int untried = 0;
            for (var candidate : candidates) if (!geometry.contains(candidate)) untried++;
            int reserved = Math.min(untried, Math.max(0, remaining - reservedGeometry));
            reservedGeometry += reserved;
            try {
                // 只给已经生成的实际走法留份额，嵌套平台也共用48次，退出即释放未用份额。
                return action.get();
            } finally {
                reservedGeometry -= reserved;
            }
        }

        boolean takeGeometry(List<net.minecraft.core.BlockPos> candidate) {
            // 全路恢复沿用同一额度和候选集合，递归遇到同一个弯道时不能重复评估相同走线。
            return !geometry.contains(candidate) && take() && geometry.add(List.copyOf(candidate));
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
        int a = conflict.station(), b = conflict.limitingStation(), n = before.segments().size();
        if (a < 0 || b < 0 || a >= n || b >= n || a == b) return null;
        int low = Math.min(before.heights().get(a), before.heights().get(b));
        int high = Math.max(before.heights().get(a), before.heights().get(b));
        int context = Math.max(2, width);
        int[] trials = {low, low + (high - low) / 2, high};
        var triedHeights = new HashSet<Integer>();
        for (int attempt = 0; attempt < trials.length; attempt++) {
            int height = trials[attempt];
            // 两中心等高仍可能因邻站插值争用洞壳，同高平台只保留一个高度候选。
            if (!triedHeights.add(height)) continue;
            int first = Math.min(a, b), last = Math.max(a, b);
            int repairFirst = Math.max(0, first - context);
            int repairLast = Math.min(n - 1, last + context);
            while (true) {
                // 平台试案、扩核心和后续恢复共用原总额度；同一试案内部的依赖重解另有原轮次限制。
                if (!budget.take()) {
                    Road.LOGGER.info("【同走廊平台候选已达本路总额度】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_footprint result=trial_limit platform={}..{} repairWindow={}..{}",
                            first, last, repairFirst, repairLast);
                    return null;
                }
                long started = System.nanoTime();
                boolean[] continuing = {false};
                Road.LOGGER.info("【完整路幅冲突先试同走廊平台调坡】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_footprint attempt={} platform={}..{} repairWindow={}..{} platformY={} remainingTrials={} witnessStations={}/{} witnessY={}/{}",
                        attempt + 1, first, last, repairFirst, repairLast, height, budget.remaining, b, a,
                        before.heights().get(b), before.heights().get(a));
                try {
                    int trial = attempt + 1, platformFirst = first, platformLast = last, trialHeight = height;
                    int approachFirst = repairFirst, approachLast = repairLast;
                    var rejected = new TrialFailure[1];
                    var accepted = RoadProfileRecovery.solveRetainingPlatform(before, first, last, height,
                            repairFirst, repairLast, profiles, result -> {
                                var clash = RoadProfileRecovery.localFootprintClash(before, result, width, conflict.repairCenter());
                                if (clash != null) {
                                    long gap = Math.max(0L, (long) Math.max(platformFirst, clash.earlier())
                                            - Math.min(platformLast, clash.later()));
                                    if (continueIndependentClashes && (gap > context
                                            || spatiallyIndependentClash(result, width, conflict, clash,
                                                    platformFirst, platformLast, context))) {
                                        // 释放草稿可能显露另一处需不同高度的平台，保留本核心并交整路恢复联立。
                                        // 此入口只能返回已完成全幅验收的整路，不能把新占地的未修冲突当作局部成功。
                                        Road.LOGGER.info("【当前平台继续联立独立路幅冲突】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_footprint result=independent_clash_handoff platform={}..{} repairWindow={}..{} platformY={} pos={} stations={}/{} gap={} remainingTrials={} budget=shared",
                                                platformFirst, platformLast, approachFirst, approachLast, trialHeight,
                                                clash.column(), clash.earlier(), clash.later(), gap, budget.remaining);
                                        continuing[0] = true;
                                        var completed = continuation.apply(result);
                                        return completed == null ? null : RoadProfileRecovery.checkedProfile(completed, width);
                                    }
                                    rejected[0] = new TrialFailure(result, clash);
                                    return null;
                                }
                                Road.LOGGER.info("【同走廊平台调坡已通过局部完整路幅验收】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_footprint attempt={} platform={}..{} repairWindow={}..{} platformY={} result=local_ready elapsedMs={}",
                                        trial, platformFirst, platformLast, approachFirst, approachLast, trialHeight, elapsedMillis(started));
                                // 后续恢复仍在本平台作用域内，先前已验核心不能退化成可释放的草稿。
                                continuing[0] = true;
                                return continuation.apply(result);
                            });
                    if (rejected[0] == null) return accepted;
                    var result = rejected[0].profile();
                    var clash = rejected[0].clash();
                    Road.LOGGER.info("【同走廊平台调坡仍有完整路幅冲突】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_footprint attempt={} platform={}..{} repairWindow={}..{} platformY={} result=footprint_rejected pos={} stations={}/{} profileY={}/{} elapsedMs={}",
                            attempt + 1, first, last, repairFirst, repairLast, height, clash.column(),
                            clash.earlier(), clash.later(), result.heights().get(clash.earlier()),
                            result.heights().get(clash.later()), elapsedMillis(started));
                    int expandedFirst = Math.min(first, clash.earlier());
                    int expandedLast = Math.max(last, clash.later());
                    int earlierEdge = -1, laterEdge = -1, earlierOwner = -1, laterOwner = -1;
                    if (expandedFirst == first && expandedLast == last
                            && result.heights().get(clash.earlier()).equals(result.heights().get(clash.later()))) {
                        // 同高中心仍可能由邻边给共列插出不同高度。只补真正支撑边，不能重复钉住原两站空转。
                        var centers = result.segments().stream().map(RoadSegmentPlacement::middlePos).toList();
                        earlierEdge = RoadHeightInterpolator.nearestProjectionEdgeNear(clash.column().getX(),
                                clash.column().getZ(), centers, clash.earlier(), 2);
                        laterEdge = RoadHeightInterpolator.nearestProjectionEdgeNear(clash.column().getX(),
                                clash.column().getZ(), centers, clash.later(), 2);
                        if (earlierEdge >= 0) {
                            expandedFirst = Math.min(expandedFirst, earlierEdge);
                            expandedLast = Math.max(expandedLast, earlierEdge + 1);
                        }
                        if (laterEdge >= 0) {
                            expandedFirst = Math.min(expandedFirst, laterEdge);
                            expandedLast = Math.max(expandedLast, laterEdge + 1);
                        }
                        if (expandedFirst == first && expandedLast == last && clash.pavementConflict() != null) {
                            // 普通路按列数窗口选最近站取高，实际支撑可能超出投影窗口；洞身仍只用原投影。
                            var excavated = RoadSpanProfileOps.excavationMask(centers, result.spans());
                            int[] profile = result.heights().stream().mapToInt(Integer::intValue).toArray();
                            if (!excavated[clash.earlier()]) {
                                earlierOwner = RoadHeightInterpolator.stationPavingOwner(clash.column(),
                                        result.segments().get(clash.earlier()).positions(), clash.earlier(), centers, profile);
                            }
                            if (!excavated[clash.later()]) {
                                laterOwner = RoadHeightInterpolator.stationPavingOwner(clash.column(),
                                        result.segments().get(clash.later()).positions(), clash.later(), centers, profile);
                            }
                            if (earlierOwner >= 0) {
                                expandedFirst = Math.min(expandedFirst, earlierOwner);
                                expandedLast = Math.max(expandedLast, earlierOwner);
                            }
                            if (laterOwner >= 0) {
                                expandedFirst = Math.min(expandedFirst, laterOwner);
                                expandedLast = Math.max(expandedLast, laterOwner);
                            }
                        }
                    }
                    long gap = Math.max(0L, (long) Math.max(first, clash.earlier()) - Math.min(last, clash.later()));
                    long growth = (long) expandedLast - expandedFirst - ((long) last - first);
                    // 实测平台会把争用传到相隔几站的下个弯道，不能把最初接坡窗口当作永久边界。
                    // 常规小步直接延伸支撑；更长的新增站段须完整留在同一空间争用簇，不能跨过远行路腿。
                    boolean spatialClosure = growth > 2L * context && gap <= context
                            && sameSpatialCluster(result, width, first, last, expandedFirst, expandedLast,
                                    conflict.repairCenter(), context);
                    if (growth > 0 && gap <= context && (growth <= 2L * context || spatialClosure)) {
                        int nextRepairFirst = Math.max(0, expandedFirst - context);
                        int nextRepairLast = Math.min(n - 1, expandedLast + context);
                        Road.LOGGER.info("【邻接路幅争用沿实际见证扩大平台核心并重留接坡】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_footprint result=core_expanded platform={}..{} nextPlatform={}..{} repairWindow={}..{} nextRepairWindow={}..{} gap={} addedStations={} supportEdge={}/{} supportOwner={}/{} platformY={} remainingTrials={} stations={}/{} spatialClosure={}",
                                first, last, expandedFirst, expandedLast, repairFirst, repairLast,
                                nextRepairFirst, nextRepairLast, gap, growth, earlierEdge, laterEdge, earlierOwner, laterOwner, height, budget.remaining,
                                clash.earlier(), clash.later(), spatialClosure);
                        first = expandedFirst;
                        last = expandedLast;
                        repairFirst = nextRepairFirst;
                        repairLast = nextRepairLast;
                        continue;
                    }
                    if (growth > 0) {
                        Road.LOGGER.info("【当前平台不合并远处或跨度过大的争用，保留其他候选】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_footprint result=expansion_deferred reason={} platform={}..{} proposedPlatform={}..{} repairWindow={}..{} gap={} addedStations={} context={} supportOwner={}/{} stations={}/{}",
                                gap > context ? "independent_witness" : "outside_spatial_cluster", first, last,
                                expandedFirst, expandedLast, repairFirst, repairLast, gap, growth, context, earlierOwner, laterOwner,
                                clash.earlier(), clash.later());
                    }
                } catch (ProfileConflict.Rejected rejected) {
                    Road.LOGGER.info("【同走廊平台候选未通过验收】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_footprint attempt={} platform={}..{} repairWindow={}..{} platformY={} result={} conflict={} elapsedMs={}",
                            attempt + 1, first, last, repairFirst, repairLast, height,
                            continuing[0] ? "continuation_rejected" : "profile_rejected", rejected.conflict(), elapsedMillis(started));
                    var blocked = rejected.conflict();
                    boolean touchesCore = blocked.station() >= first && blocked.station() <= last
                            || blocked.limitingStation() >= first && blocked.limitingStation() <= last;
                    if (!continuing[0] && blocked.reason() == ProfileConflict.Reason.LOCKED_HEIGHT && touchesCore) {
                        int nextHeight = height == blocked.requiredMinY() ? blocked.reachableMaxY()
                                : height == blocked.reachableMaxY() ? blocked.requiredMinY() : height;
                        // 真实接坡界可落在低/中/高之间。只试见证给出的另一界，不能释放前核心或重置额度。
                        if (nextHeight != height && triedHeights.add(nextHeight)) {
                            Road.LOGGER.info("【按真实锁高见证补试平台高度】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_footprint result=bound_guided_height oldPlatformY={} nextPlatformY={} platform={}..{} repairWindow={}..{} conflict={} remainingTrials={}",
                                    height, nextHeight, first, last, repairFirst, repairLast, blocked, budget.remaining);
                            height = nextHeight;
                            continue;
                        }
                    }
                } catch (java.util.concurrent.CancellationException cancelled) {
                    throw cancelled;
                } catch (RuntimeException rejected) {
                    // 兼容仍以普通异常报告无解的严格剖面入口，失败试案不阻断后续合法几何候选。
                    Road.LOGGER.info("【同走廊平台调坡重算失败】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_footprint attempt={} platform={}..{} repairWindow={}..{} platformY={} result=evaluation_rejected cause={} elapsedMs={}",
                            attempt + 1, first, last, repairFirst, repairLast, height, rejected.toString(), elapsedMillis(started));
                }
                break;
            }
        }
        return null;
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
        var contested = contestedColumns(profile, width, expandedFirst, expandedLast);
        var origin = witness.atY(0);
        if (!contested.contains(origin)) return false;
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
        for (int station = expandedFirst; station <= expandedLast; station++) {
            if (station >= first && station <= last) continue;
            TaskFailures.throwIfInterrupted();
            // 保留共列争用所需的路幅与插值支撑邻域，区间中途离开簇的远腿不能被一起压平。
            if (!nearCluster(profile.segments().get(station).middlePos(), cluster, context)) return false;
        }
        return true;
    }

    /** 连续接坡沿用终验的同路腿判据，普通路幅与已选洞壳采用同一套横断面。 */
    private static Set<BlockPos> contestedColumns(RoadProfileRecovery.Profile profile, int width, int first, int last) {
        var centers = profile.segments().stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] heights = profile.heights().stream().mapToInt(Integer::intValue).toArray();
        boolean[] excavation = RoadSpanProfileOps.excavationMask(centers, profile.spans());
        double[] distance = new double[centers.size()];
        for (int i = first + 1; i <= last; i++) {
            distance[i] = distance[i - 1] + PathMetricsOps.horizontalDistance(centers.get(i - 1), centers.get(i));
        }
        var visits = new HashMap<BlockPos, List<Integer>>();
        var contested = new HashSet<BlockPos>();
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
                if (!contested.contains(column)) {
                    for (int earlier : previous) {
                        int sectionWidth = excavation[earlier] || excavation[i] ? width + 4 : width;
                        if (!RoadDataValidator.sharesApproach(centers, distance, column, earlier, i, sectionWidth)) {
                            contested.add(column);
                            break;
                        }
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
