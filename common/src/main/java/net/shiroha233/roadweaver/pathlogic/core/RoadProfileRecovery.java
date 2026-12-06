/* 文件职责：纵断面或完整路幅拒绝后，复核同端点的调坡与改线候选。 */
package net.shiroha233.roadweaver.pathlogic.core;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.HashSet;
import java.util.function.ToIntBiFunction;
import java.util.function.BiConsumer;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileDpSource;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;

/** 在道路落盘前复算替代线；冲突见证对应的是当次站序，不能只把两个索引交给别的路线。 */
final class RoadProfileRecovery {
    private static final int MAX_FOOTPRINT_REPAIRS = 8;
    record Profile(List<RoadSegmentPlacement> segments, List<RoadSpan> spans, List<Integer> heights) {}
    private record RetainedHeights(List<BlockPos> centers, int[] heights, boolean[] fixed, boolean[] wholeStepPairs,
                                  boolean[] trial) {}
    private static final ThreadLocal<RetainedHeights> RETAINED_HEIGHTS = new ThreadLocal<>();

    @FunctionalInterface
    interface Search {
        void tryAround(List<BlockPos> line, int station, ProfileConflict conflict, Predicate<List<BlockPos>> test);
    }

    private RoadProfileRecovery() {}

    static Profile solve(List<RoadSegmentPlacement> segments, int width,
            Function<List<RoadSegmentPlacement>, Profile> profiles, Search search) {
        return solve(segments, width, profiles, (line, conflict, accept) -> {}, search);
    }

    @FunctionalInterface
    interface LandingSearch {
        void tryCandidates(List<RoadSegmentPlacement> line, ProfileConflict conflict,
                           Predicate<List<RoadSegmentPlacement>> accept);
    }

    static Profile solve(List<RoadSegmentPlacement> segments, int width,
            Function<List<RoadSegmentPlacement>, Profile> profiles,
            LandingSearch landing, Search search) {
        return solve(segments, width, profiles, landing, search, null);
    }

    static Profile solve(List<RoadSegmentPlacement> segments, int width,
            Function<List<RoadSegmentPlacement>, Profile> profiles, LandingSearch landing, Search search,
            Function<List<RoadSegmentPlacement>, Profile> steepApproach) {
        return solve(segments, width, profiles, landing, search, steepApproach, (profile, conflict) -> {});
    }

    static Profile solve(List<RoadSegmentPlacement> segments, int width,
            Function<List<RoadSegmentPlacement>, Profile> profiles, LandingSearch landing, Search search,
            Function<List<RoadSegmentPlacement>, Profile> steepApproach, BiConsumer<Profile, ProfileConflict> failureOutput) {
        return solve(segments, width, profiles, landing, search, steepApproach, MAX_FOOTPRINT_REPAIRS, failureOutput,
                null, new ProfileFootprintHeightRepair.Budget(MAX_FOOTPRINT_REPAIRS * 3));
    }

    private static Profile solve(List<RoadSegmentPlacement> segments, int width,
            Function<List<RoadSegmentPlacement>, Profile> profiles, LandingSearch landing, Search search,
            Function<List<RoadSegmentPlacement>, Profile> steepApproach, int repairsRemaining,
            BiConsumer<Profile, ProfileConflict> failureOutput, Profile prepared,
            ProfileFootprintHeightRepair.Budget heightBudget) {
        Function<List<RoadSegmentPlacement>, Profile> checkedProfiles = line -> checkedProfile(profiles.apply(line), width);
        Profile initial = null;
        try {
            // 继续下一处时交接刚验收的完整剖面，不能脱离局部锁高作用域再整路求解。
            initial = prepared == null ? profiles.apply(segments) : prepared;
            return checkedProfile(initial, width);
        } catch (ProfileConflict.Rejected failure) {
            var conflict = failure.conflict();
            var before = initial;
            if (before != null && repairsRemaining == 0) {
                Road.LOGGER.info("【整条路的多处路幅修复已达轮次上限】 [ROAD-PROFILE-FOOTPRINT] result=repair_limit pos={}",
                        conflict.repairCenter());
                recordFootprintFailure(failureOutput, before, conflict);
                throw failure;
            }
            var landingResult = tryLandings(segments, checkedProfiles, landing, conflict, profile -> true);
            if (landingResult != null) return landingResult;
            var heightRepair = before == null ? null : ProfileFootprintHeightRepair.tryCandidates(before, width,
                    conflict, profiles, next -> continueFootprintRepairs(next, width, profiles, landing, search,
                            steepApproach, repairsRemaining, failureOutput, heightBudget), heightBudget);
            if (heightRepair != null) return heightRepair;
            var line = segments.stream().map(RoadSegmentPlacement::middlePos).toList();
            int station = repairStation(conflict, line.size());
            if (station < 0) {
                recordFootprintFailure(failureOutput, before, conflict);
                throw failure;
            }
            Road.LOGGER.info("【规划冲突进入局部改线】 source={} 拒绝站={} 限制站={} 修复中心={} 见证高度={}/{} 类型={}",
                    before == null ? "profile_constraint" : "physical_footprint",
                    line.get(conflict.station()), line.get(conflict.limitingStation()), line.get(station),
                    conflict.requiredMinY(), conflict.reachableMaxY(), conflict.reason());
            var accepted = new AtomicReference<Profile>();
            var savedCandidateFailure = new boolean[1];
            var searchLine = before == null ? line : java.util.stream.IntStream.range(0, line.size())
                    .mapToObj(i -> line.get(i).atY(before.heights().get(i))).toList();
            search.tryAround(searchLine, station, conflict, candidate -> {
                // 两端接入位置固定；沿用正式栅格化规则，让坡度 DP 按实际施工站距重新求解。
                if (!sameColumn(line.getFirst(), candidate.getFirst()) || !sameColumn(line.getLast(), candidate.getLast())) return false;
                var rebuilt = rebuildLocalCandidate(searchLine, segments, candidate, width);
                if (rebuilt.isEmpty() || sameGeometry(segments, rebuilt)) return false;
                try {
                    var result = solveRetainingExterior(segments, before, rebuilt, profiles);
                    if (before == null) checkedProfile(result, width);
                    else {
                        var clash = localFootprintClash(before, result, width, conflict.repairCenter());
                        if (clash != null) {
                            Road.LOGGER.info("【局部改线仍有路幅冲突或引入新的冲突】 [ROAD-PROFILE-FOOTPRINT] result=local_rejected pos={} stations={}/{} profileY={}/{}",
                                    clash.column(), clash.earlier(), clash.later(), result.heights().get(clash.earlier()),
                                    result.heights().get(clash.later()));
                            if (!savedCandidateFailure[0]) {
                                savedCandidateFailure[0] = true;
                                recordFootprintFailure(failureOutput, result, new ProfileConflict(ProfileConflict.Reason.SLOPE_WINDOW,
                                        clash.later(), clash.earlier(), result.heights().get(clash.later()),
                                        result.heights().get(clash.earlier()), clash.column()));
                            }
                            return false;
                        }
                    }
                    accepted.set(result);
                    return true;
                } catch (ProfileConflict.Rejected nextConflict) {
                    Road.LOGGER.info("【地表绕行仍未通过纵断面】 原因={}", nextConflict.conflict());
                    return false;
                }
            });
            if (accepted.get() != null) {
                var next = accepted.get();
                return continueFootprintRepairs(next, width, profiles, landing, search, steepApproach,
                        repairsRemaining, failureOutput, heightBudget);
            }
            if (steepApproach != null && conflict.reason() == ProfileConflict.Reason.LOCKED_HEIGHT
                    && (conflict.station() == 0 || conflict.station() == line.size() - 1)) {
                try {
                    return checkedProfile(steepApproach.apply(segments), width);
                } catch (ProfileConflict.Rejected rejected) {
                    Road.LOGGER.debug("【高山整格接坡未通过】 [ROAD-STEEP-APPROACH] result=rejected conflict={}", rejected.conflict());
                }
            }
            // 留下能在原粗线路上重定位的坐标，下一轮只精采确知失败的局部。
            recordFootprintFailure(failureOutput, before, conflict);
            throw new ProfileConflict.Rejected(conflict.atRepairCenter(line.get(station)));
        }
    }

    private static Profile continueFootprintRepairs(Profile next, int width,
            Function<List<RoadSegmentPlacement>, Profile> profiles, LandingSearch landing, Search search,
            Function<List<RoadSegmentPlacement>, Profile> steepApproach, int repairsRemaining,
            BiConsumer<Profile, ProfileConflict> failureOutput, ProfileFootprintHeightRepair.Budget heightBudget) {
        if (clashAtNewFootprint(List.of(), next, width) == null) return next;
        // 只交接刚通过局部验收的完整剖面，下一轮不能重新求解而丢掉已修复的高度。
        Road.LOGGER.info("【当前路幅冲突已修复，继续规划其余冲突】 [ROAD-PROFILE-FOOTPRINT] remainingPasses={} stations={}",
                repairsRemaining - 1, next.segments().size());
        return solve(next.segments(), width, profiles, landing, search, steepApproach,
                repairsRemaining - 1, failureOutput, next, heightBudget);
    }

    static Profile solveRetainingExterior(List<RoadSegmentPlacement> original, Profile before,
            List<RoadSegmentPlacement> candidate, Function<List<RoadSegmentPlacement>, Profile> solve) {
        if (before == null) return solve.apply(candidate);
        int prefix = 0, suffix = 0;
        while (prefix < Math.min(original.size(), candidate.size())
                && sameColumn(original.get(prefix).middlePos(), candidate.get(prefix).middlePos())) prefix++;
        while (suffix < Math.min(original.size() - prefix, candidate.size() - prefix)
                && sameColumn(original.get(original.size() - suffix - 1).middlePos(),
                        candidate.get(candidate.size() - suffix - 1).middlePos())) suffix++;
        int[] previous = RetainedProfileConstraints.retainedStationMapping(original, candidate, prefix, suffix);
        int[] heights = new int[candidate.size()];
        boolean[] fixed = new boolean[candidate.size()];
        boolean[] wholeStepPairs = new boolean[Math.max(0, candidate.size() - 2)];
        for (int i = 0; i < candidate.size(); i++) {
            int old = previous[i];
            if (old < 0) continue;
            heights[i] = before.heights().get(old);
            fixed[i] = true;
            // 只沿用旧路腿连续三站的原整格许可，新候选仍须单独取得豁免。
            if (i >= 2 && old >= 2 && fixed[i - 1] && fixed[i - 2]
                    && previous[i - 1] == old - 1 && previous[i - 2] == old - 2
                    && original.get(old).steepGrade() && original.get(old - 1).steepGrade() && original.get(old - 2).steepGrade()) {
                wholeStepPairs[i - 2] = true;
            }
        }
        RetainedProfileConstraints.apply(original, before, candidate, previous, heights, fixed, wholeStepPairs);
        return solveWithRetainedHeights(before, candidate, solve, previous, heights, fixed, wholeStepPairs,
                !sameGeometry(original, candidate), null);
    }

    static Profile solveRetainingPlatform(Profile before, int first, int last, int platformY,
            Function<List<RoadSegmentPlacement>, Profile> solve) {
        int n = before.segments().size();
        int[] previous = java.util.stream.IntStream.range(0, n).toArray();
        int[] heights = before.heights().stream().mapToInt(Integer::intValue).toArray();
        boolean[] fixed = new boolean[n], trial = new boolean[n], anchors = RetainedProfileConstraints.retainedAnchors(before);
        boolean[] wholePairs = new boolean[Math.max(0, n - 2)];
        java.util.Arrays.fill(fixed, true);
        for (int i = first; i <= last; i++) if (!anchors[i]) {
            heights[i] = platformY;
            trial[i] = true;
        }
        for (int i = 0; i < wholePairs.length; i++) {
            wholePairs[i] = before.segments().get(i).steepGrade() && before.segments().get(i + 1).steepGrade()
                    && before.segments().get(i + 2).steepGrade();
        }
        // 新容器让正式重算入口看到同走廊候选，同时原站对象保留路幅、保护及已获准的整格标记。
        return solveWithRetainedHeights(before, new ArrayList<>(before.segments()), solve, previous,
                heights, fixed, wholePairs, true, trial);
    }

    private static Profile solveWithRetainedHeights(Profile before, List<RoadSegmentPlacement> candidate,
            Function<List<RoadSegmentPlacement>, Profile> solve, int[] previous, int[] heights, boolean[] fixed,
            boolean[] wholeStepPairs, boolean mayExtend, boolean[] trial) {
        var enclosing = RETAINED_HEIGHTS.get();
        var centers = candidate.stream().map(RoadSegmentPlacement::middlePos).toList();
        if (enclosing != null && enclosing.centers().equals(centers)) {
            // 内层可重新安排临时草稿，但不能覆盖外层仍在验收的平台或丢掉旧路腿的明确整格许可。
            if (enclosing.trial() != null) {
                if (trial == null) trial = new boolean[fixed.length];
                for (int i = 0; i < fixed.length; i++) if (enclosing.trial()[i]) {
                    if (fixed[i] && heights[i] != enclosing.heights()[i]) {
                        throw new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT,
                                i, i, enclosing.heights()[i], heights[i]));
                    }
                    heights[i] = enclosing.heights()[i];
                    fixed[i] = trial[i] = true;
                }
            }
            for (int i = 0; i < wholeStepPairs.length; i++) wholeStepPairs[i] |= enclosing.wholeStepPairs()[i];
        }
        // 同一候选的预览、正式DP和施工回落同步执行，按本线程作用域共享锁高，结束立即恢复。
        RETAINED_HEIGHTS.set(new RetainedHeights(centers, heights, fixed, wholeStepPairs, trial));
        int count = 0, wholePairCount = 0;
        for (boolean pinned : fixed) if (pinned) count++;
        for (boolean permitted : wholeStepPairs) if (permitted) wholePairCount++;
        Road.LOGGER.info("【局部重算优先保留窗口外草稿高程】 [ROAD-PROFILE-PINS] stations={} retained={} retainedWholePairs={}",
                candidate.size(), count, wholePairCount);
        try {
            boolean[] anchors = RetainedProfileConstraints.retainedAnchors(before);
            for (int attempt = 0; ; attempt++) {
                try {
                    return solve.apply(candidate);
                } catch (ProfileConflict.Rejected failure) {
                    if (!mayExtend || attempt >= MAX_FOOTPRINT_REPAIRS
                            || !RetainedProfileConstraints.releaseConflictingDraftHeights(fixed, previous, anchors, trial, failure.conflict(), attempt + 1)) {
                        throw failure;
                    }
                }
            }
        } finally {
            if (enclosing == null) RETAINED_HEIGHTS.remove();
            else RETAINED_HEIGHTS.set(enclosing);
        }
    }

    static boolean[] retainedWholeStepPairs(List<BlockPos> centers) {
        var retained = RETAINED_HEIGHTS.get();
        if (retained == null || !retained.centers().equals(centers)) return null;
        for (boolean permitted : retained.wholeStepPairs()) if (permitted) return retained.wholeStepPairs().clone();
        return null;
    }

    static ProfileDpSource.Constraints retainHeightConstraints(List<BlockPos> centers, ProfileDpSource.Constraints constraints) {
        var retained = RETAINED_HEIGHTS.get();
        if (retained == null || !retained.centers().equals(centers)) return constraints;
        int[] pin = constraints.pin().clone();
        boolean[] fixed = constraints.pinnedStations().clone();
        for (int i = 0; i < fixed.length; i++) {
            if (!retained.fixed()[i]) continue;
            if (fixed[i] && pin[i] != retained.heights()[i]) {
                throw new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT,
                        i, i, pin[i], retained.heights()[i]));
            }
            pin[i] = retained.heights()[i];
            fixed[i] = true;
        }
        return new ProfileDpSource.Constraints(pin,
                constraints.mustBeCovered(), constraints.minCover(), constraints.deckFloor(), fixed);
    }

    static List<RoadSegmentPlacement> rebuildLocalCandidate(List<BlockPos> source,
            List<RoadSegmentPlacement> original, List<BlockPos> candidate, int width) {
        // 局部重路由的接坡要按一格施工站密化，才能让普通半格坡在正式DP中看到真实站距。
        // 外侧旧路可能仍是两格稀疏站，整条路线一律密化会丢掉原站对象、整格许可和横断面标记。
        List<BlockPos> candidateForRaster = densifyChangedWindow(source, candidate, width);
        var rebuilt = PathMetricsOps.rasterizeLocalRepair(candidateForRaster, width);
        // 新接坡的单位站先按候选实际高程标出整格许可，随后才复用窗口外旧站对象。
        // 这样旧路腿的标记不会扩散到改线段，普通交错半格也不会被误标。
        if (!rebuilt.isEmpty()) {
            rebuilt = markSteepStations(rebuilt,
                    rebuilt.stream().map(station -> station.middlePos().getY()).toList(), true, null);
        }
        if (rebuilt.isEmpty() || source.size() != original.size()) return rebuilt;
        int prefix = 0;
        while (prefix < Math.min(source.size(), rebuilt.size())
                && source.get(prefix).equals(rebuilt.get(prefix).middlePos())) prefix++;
        if (prefix == source.size() && prefix == rebuilt.size()) return original;
        int suffix = 0;
        while (suffix < Math.min(source.size() - prefix, rebuilt.size() - prefix)
                && source.get(source.size() - suffix - 1).equals(rebuilt.get(rebuilt.size() - suffix - 1).middlePos())) suffix++;
        // 落列器按相邻线段及前后两站分配横断面，连接缝各留三站重建，其余复用原站点。
        // 原站点还持有原地形Y、已裁横断面、整格及开敞侧标记，不能被整路重栅格抹掉。
        int head = Math.max(0, prefix - 3), tail = Math.max(0, suffix - 3);
        var result = new ArrayList<>(rebuilt);
        for (int i = 0; i < head; i++) result.set(i, original.get(i));
        for (int i = 0; i < tail; i++) result.set(result.size() - i - 1, original.get(original.size() - i - 1));
        Road.LOGGER.info("【局部改线复用窗口外原站点】 [ROAD-PROFILE-REUSE] original={} candidate={} retainedHead={} retainedTail={}",
                original.size(), result.size(), head, tail);
        return result;
    }

    private static List<BlockPos> densifyChangedWindow(List<BlockPos> source, List<BlockPos> candidate, int width) {
        if (source == null || candidate == null || source.size() < 2 || candidate.size() < 2) return candidate;
        var denseSource = PathMetricsOps.rasterizeLocalRepair(source, width, 1).stream()
                .map(RoadSegmentPlacement::middlePos).toList();
        var denseCandidate = PathMetricsOps.rasterizeLocalRepair(candidate, width, 1).stream()
                .map(RoadSegmentPlacement::middlePos).toList();
        if (denseSource.isEmpty() || denseCandidate.isEmpty()) return candidate;
        // 输入可能是同一条折线的稀疏控制点，也可能已经逐站展开；比较单位折线才能正确识别旧路腿。
        int prefix = 0;
        while (prefix < Math.min(denseSource.size(), denseCandidate.size())
                && sameColumn(denseSource.get(prefix), denseCandidate.get(prefix))) prefix++;
        int suffix = 0;
        while (suffix < Math.min(denseSource.size() - prefix, denseCandidate.size() - prefix)
                && sameColumn(denseSource.get(denseSource.size() - suffix - 1),
                        denseCandidate.get(denseCandidate.size() - suffix - 1))) suffix++;
        if (prefix == denseSource.size() && prefix == denseCandidate.size()) return source;
        int[] distances = new int[source.size()];
        for (int i = 1; i < distances.length; i++) {
            var previous = source.get(i - 1);
            var current = source.get(i);
            distances[i] = distances[i - 1] + Math.max(1, Math.max(Math.abs(current.getX() - previous.getX()),
                    Math.abs(current.getZ() - previous.getZ())));
        }
        int head = 0;
        while (head < source.size() && distances[head] < prefix) head++;
        int tail = source.size();
        while (tail > head && distances[distances.length - 1] - distances[tail - 1] < suffix) tail--;
        int from = Math.max(0, head - 3), to = Math.min(source.size(), tail + 3);
        int denseFrom = distances[from];
        int denseTo = to == source.size() ? denseCandidate.size()
                : denseCandidate.size() - 1 - (distances[distances.length - 1] - distances[to]);
        var result = new ArrayList<BlockPos>(source.size() + denseCandidate.size());
        result.addAll(source.subList(0, from));
        result.addAll(denseCandidate.subList(denseFrom, denseTo));
        result.addAll(source.subList(to, source.size()));
        Road.LOGGER.info("【局部改线只密化新接坡窗口】 [ROAD-PROFILE-DENSIFY] originalStations={} candidateStations={} window={}..{} denseStations={}",
                source.size(), candidate.size(), from, to, denseTo - denseFrom);
        return List.copyOf(result);
    }

    private static void recordFootprintFailure(BiConsumer<Profile, ProfileConflict> output,
            Profile profile, ProfileConflict conflict) {
        if (profile == null) return;
        try {
            output.accept(profile, conflict);
        } catch (RuntimeException failure) {
            // 诊断损坏不能覆盖真实规划拒绝，也不能把未通过的路线交付施工。
            Road.LOGGER.warn("【完整路幅失败快照交接失败】 conflict={} cause={}", conflict, failure.toString());
        }
    }

    static RoadDataValidator.FootprintClash localFootprintClash(Profile before, Profile candidate,
            int width, BlockPos conflict) {
        var previous = new HashMap<BlockPos, Set<Integer>>();
        for (int i = 0; i < before.segments().size(); i++) {
            previous.computeIfAbsent(before.segments().get(i).middlePos().atY(0), ignored -> new HashSet<>())
                    .add(before.heights().get(i));
        }
        // 新占地、改高列和本次冲突邻域都必须已安全，不能用远处未修的旧冲突否决修复进展。
        // 中心携带原地形Y，局部搜索携带定稿Y，比较身份须用XZ及各层真实路面高。
        return clashAtNewFootprint(before.segments(), candidate, width, i -> {
            var center = candidate.segments().get(i).middlePos();
            Set<Integer> oldY = previous.get(center.atY(0));
            return oldY == null || !oldY.contains(candidate.heights().get(i))
                    || conflict != null && Math.max(Math.abs((long) center.getX() - conflict.getX()),
                            Math.abs((long) center.getZ() - conflict.getZ())) <= width + 4;
        });
    }

    static void requireFinalFootprint(RoadData road) {
        requireFinalFootprint(road, (profile, conflict) -> {});
    }

    static void requireFinalFootprint(RoadData road, BiConsumer<Profile, ProfileConflict> failureOutput) {
        var profile = new Profile(road.roadSegmentList(), road.spans(), road.targetY());
        try {
            checkedProfile(profile, road.width());
        } catch (ProfileConflict.Rejected failure) {
            recordFootprintFailure(failureOutput, profile, failure.conflict());
            throw failure;
        }
    }

    /** 后处理换高或重分类后也要有机会规划局部旁路，不能直到发布前才发现争用。 */
    static RoadData repairFinalFootprint(RoadData road, Function<List<RoadSegmentPlacement>, Profile> profiles,
            Search search, BiConsumer<Profile, ProfileConflict> failureOutput) {
        var initial = new Profile(road.roadSegmentList(), road.spans(), road.targetY());
        if (clashAtNewFootprint(List.of(), initial, road.width()) == null) return road;
        Road.LOGGER.info("【后处理路幅冲突交回局部规划】 [ROAD-PROFILE-FOOTPRINT] phase=postprocessing owners={}->{} stations={}",
                road.ownerA2dKey(), road.ownerB2dKey(), road.roadSegmentList().size());
        var result = solve(road.roadSegmentList(), road.width(), candidate -> {
            if (candidate == road.roadSegmentList()) return initial;
            if (!keepsConstructionMetadata(road, candidate)) {
                throw new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.NO_FEASIBLE_PROFILE, -1, -1, 0, 0));
            }
            var profile = profiles.apply(candidate);
            return new Profile(profile.segments(), retainConstructionMetadata(profile.spans(), road.spans()), profile.heights());
        }, (candidate, conflict, accept) -> {}, search, null, failureOutput);
        return withProfile(road, result);
    }

    private static Profile checkedProfile(Profile profile, int width) {
        // 首稿同样可能是紧折返，不能只验改线新增的列，让施工再互相挖掉两条路腿的路底。
        var clash = clashAtNewFootprint(List.of(), profile, width);
        if (clash == null) return profile;
        Road.LOGGER.info("【定稿完整路幅争用净空，交回规划比选】 [ROAD-PROFILE-FOOTPRINT] pos={} stations={}/{} profileY={}/{} centers={}/{}",
                clash.column(), clash.earlier(), clash.later(), profile.heights().get(clash.earlier()),
                profile.heights().get(clash.later()), profile.segments().get(clash.earlier()).middlePos(),
                profile.segments().get(clash.later()).middlePos());
        throw new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.SLOPE_WINDOW,
                clash.later(), clash.earlier(), profile.heights().get(clash.later()),
                profile.heights().get(clash.earlier()), clash.column()));
    }

    static List<RoadSegmentPlacement> markSteepStations(List<RoadSegmentPlacement> segments, List<Integer> heights) {
        return markSteepStations(segments, heights, false, null);
    }

    /** 新建整格资格关闭时，也要交付旧路腿仍实际使用的明确许可，不能全路清除或全路重授。 */
    static List<RoadSegmentPlacement> retainPermittedSteepStations(List<RoadSegmentPlacement> segments, List<Integer> heights) {
        var pairs = retainedWholeStepPairs(segments.stream().map(RoadSegmentPlacement::middlePos).toList());
        return pairs == null ? clearSteepStations(segments) : markSteepStations(segments, heights, false, pairs);
    }

    /** 搜索草稿的整格标记必须取得本次规划许可，普通求解通过也不能把未许可标记交给施工。 */
    static List<RoadSegmentPlacement> clearSteepStations(List<RoadSegmentPlacement> segments) {
        if (segments.stream().noneMatch(RoadSegmentPlacement::steepGrade)) return segments;
        return segments.stream().map(station -> station.steepGrade()
                ? new RoadSegmentPlacement(station.middlePos(), station.positions(), false, station.openTunnelSide())
                : station).toList();
    }

    private static List<RoadSegmentPlacement> markSteepStations(List<RoadSegmentPlacement> segments,
            List<Integer> heights, boolean unitStationsOnly, boolean[] permittedPairs) {
        var marked = new boolean[segments.size()];
        for (int i = 2; i < marked.length; i++) {
            if (permittedPairs != null && !permittedPairs[i - 2]) continue;
            // 新窗口的两格旧外站只是每两格升一格，不能把接缝的稀疏采样误当作整格坡。
            // 旧终验入口仍沿用原标记规则，避免已有两格站的真实许可被这里重释。
            if (unitStationsOnly && (!adjacentColumns(segments.get(i - 2).middlePos(), segments.get(i - 1).middlePos())
                    || !adjacentColumns(segments.get(i - 1).middlePos(), segments.get(i).middlePos()))) continue;
            long delta = (long) heights.get(i) - heights.get(i - 1);
            if (Math.abs(delta) == 1 && delta == (long) heights.get(i - 1) - heights.get(i - 2)) {
                marked[i - 2] = marked[i - 1] = marked[i] = true;
            }
        }
        var result = new ArrayList<>(segments);
        for (int i = 0; i < result.size(); i++) {
            var station = segments.get(i);
            if (station.steepGrade() != marked[i]) {
                result.set(i, new RoadSegmentPlacement(station.middlePos(), station.positions(), marked[i],
                        station.openTunnelSide()));
            }
        }
        return result.equals(segments) ? segments : List.copyOf(result);
    }

    private static boolean adjacentColumns(BlockPos first, BlockPos second) {
        return Math.max(Math.abs(first.getX() - second.getX()), Math.abs(first.getZ() - second.getZ())) == 1;
    }

    /** 施工改线后也可能出现新的岸口冲突；发布时把重算过的站序、跨度和高度一起替换。 */
    static RoadData resettleConstructionRepair(RoadData repaired,
            Function<List<RoadSegmentPlacement>, Profile> profiles, LandingSearch landing, Predicate<RoadData> buildable) {
        var segments = repaired.roadSegmentList();
        try {
            var next = withProfile(repaired, profiles.apply(segments));
            if (buildable.test(next)) return next;
            // 这条候选已经通过施工修复，可继续交给终验。重算纵断面不能重新引入超预算的挖填。
            Road.LOGGER.info("【重算纵断面超出施工预算，沿用已通过挖填检查的施工候选】");
            return repaired;
        } catch (ProfileConflict.Rejected failure) {
            var conflict = failure.conflict();
            var result = tryLandings(segments, candidate -> {
                if (!keepsConstructionMetadata(repaired, candidate)) return null;
                return profiles.apply(candidate);
            }, landing, conflict, profile -> buildable.test(withProfile(repaired, profile)));
            if (result != null) return withProfile(repaired, result);
            int center = repairStation(conflict, segments.size());
            if (center < 0) throw failure;
            throw new ProfileConflict.Rejected(conflict.atRepairCenter(segments.get(center).middlePos()));
        }
    }

    private static Profile tryLandings(List<RoadSegmentPlacement> segments,
            Function<List<RoadSegmentPlacement>, Profile> profiles, LandingSearch landing,
            ProfileConflict conflict, Predicate<Profile> accept) {
        // 只有端点锁高才换入口；路中固定在已有路网上的锚点留给原有合并流程。
        if (conflict.reason() != ProfileConflict.Reason.LOCKED_HEIGHT
                || (conflict.station() != 0 && conflict.station() != segments.size() - 1)) return null;
        var result = new AtomicReference<Profile>();
        landing.tryCandidates(segments, conflict, candidate -> {
            try {
                var profile = profiles.apply(candidate);
                if (profile == null || !accept.test(profile)) return false;
                result.set(profile);
                return true;
            } catch (ProfileConflict.Rejected refused) {
                Road.LOGGER.debug("【替代村口未通过纵断面】 原因={}", refused.conflict());
                return false;
            }
        });
        return result.get();
    }

    static List<RoadSpan> retainConstructionMetadata(List<RoadSpan> physical, List<RoadSpan> previous) {
        var retained = new ArrayList<>(physical);
        for (RoadSpan span : previous) {
            if (RoadCrossingOps.isConstructionRepairMetadata(span)) retained.add(span);
        }
        return retained;
    }

    private static boolean keepsConstructionMetadata(RoadData road, List<RoadSegmentPlacement> candidate) {
        if (road.spans().stream().noneMatch(RoadCrossingOps::isConstructionRepairMetadata)) return true;
        var retained = new IdentityHashMap<RoadSegmentPlacement, Integer>();
        for (int i = 0; i < candidate.size(); i++) retained.put(candidate.get(i), i);
        var old = road.roadSegmentList();
        var centers = old.stream().map(RoadSegmentPlacement::middlePos).toList();
        for (RoadSpan span : road.spans()) {
            if (!RoadCrossingOps.isConstructionRepairMetadata(span)) continue;
            int start = centers.indexOf(span.start()), end = centers.indexOf(span.end());
            if (start < 0 || end < 0) return false;
            int first = Math.min(start, end), last = Math.max(start, end);
            Integer next = retained.get(old.get(first));
            // 保护缺口和共用路段指向整段原有占地。仅有两个同坐标端点不足以证明中间没改线。
            if (next == null || next + last - first >= candidate.size()) return false;
            for (int i = first; i <= last; i++) {
                if (candidate.get(next + i - first) != old.get(i)) return false;
            }
        }
        return true;
    }

    static RoadData withProfile(RoadData road, Profile profile) {
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                profile.segments(), profile.spans(), profile.heights(), road.ownerA2dKey(), road.ownerB2dKey());
    }

    /** 河岸延伸重新求解；干谷只分类最终路面，不能再钉回原始陡岸。 */
    static Profile finish(Profile initial,
            Function<List<RoadSpan>, List<RoadSpan>> extendRiverBanks,
            Function<List<RoadSpan>, Profile> solve,
            Function<Profile, List<RoadSpan>> classifyDry) {
        var current = initial;
        for (int pass = 0; pass < 3; pass++) {
            var extended = extendRiverBanks.apply(current.spans());
            if (extended.equals(current.spans())) break;
            current = solve.apply(extended);
        }
        // 干谷来自最终路面与最低占地的差值；重新求桥弦会覆盖已经合法的缓坡。
        return new Profile(current.segments(), classifyDry.apply(current), current.heights());
    }

    static int repairStation(ProfileConflict conflict, int size) {
        int station = conflict.station(), limiter = conflict.limitingStation();
        if (station < 0 || station >= size || limiter < 0 || limiter >= size) return -1;
        // 固定入口本身不可搬；优先绕过限制它的低洼点。挖方卡在独立山体时改绕该山体。
        return switch (conflict.reason()) {
            case LOCKED_HEIGHT -> limiter > 0 && limiter < size - 1 ? limiter : (station + limiter) / 2;
            case CUT_BUDGET, SLOPE_WINDOW -> station;
            case COVER, NO_FEASIBLE_PROFILE -> -1;
        };
    }

    static RoadDataValidator.FootprintClash clashAtNewFootprint(List<RoadSegmentPlacement> before, Profile candidate, int width) {
        return clashAtNewFootprint(before, candidate, width, i -> false);
    }

    static RoadDataValidator.FootprintClash clashAtNewFootprint(List<RoadSegmentPlacement> before, Profile candidate, int width,
            java.util.function.IntPredicate heightChanged) {
        var data = new RoadData(width, 0, List.of(), List.of(), candidate.segments(), candidate.spans(),
                candidate.heights(), RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
        return RoadDataValidator.findFootprintClash(data, before, heightChanged);
    }

    private static boolean sameGeometry(List<RoadSegmentPlacement> a, List<RoadSegmentPlacement> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            if (!sameColumn(a.get(i).middlePos(), b.get(i).middlePos())) return false;
        }
        return true;
    }

    private static boolean sameColumn(BlockPos a, BlockPos b) {
        return a.getX() == b.getX() && a.getZ() == b.getZ();
    }
}

/** 在落水的村庄边界附近找旱岸，只替换能接回原路的端部。 */
final class VillageDryApproach {
    private static final int RADIUS = 24;
    private static final int LANDING_REACH = 2;
    // 换侧只替换有限的端部，避免村庄另一面的旱口把整条路线拖入重新规划。
    private static final int MAX_ALTERNATE_LEAD = 192;
    private static final int ALTERNATE_SAMPLE_STEP = 4;
    // 旱岸较远时仍只用少量候选跑完整纵断面。
    private static final int PROFILE_TRIES = 4;

    private VillageDryApproach() {}

    static List<RoadSegmentPlacement> tryEnd(List<RoadSegmentPlacement> road, boolean fromStart, int width,
            BoundingBox village, CulvertPlanner.Probe water, ToIntBiFunction<Integer, Integer> height) {
        return tryEnd(road, fromStart, width, village, water, height, candidate -> true);
    }

    static List<RoadSegmentPlacement> tryEnd(List<RoadSegmentPlacement> road, boolean fromStart, int width,
            BoundingBox village, CulvertPlanner.Probe water, ToIntBiFunction<Integer, Integer> height,
            Predicate<List<RoadSegmentPlacement>> accept) {
        return tryWetEnd(road, fromStart, width, village, water, height, false, accept);
    }

    static List<RoadSegmentPlacement> tryWetEnd(List<RoadSegmentPlacement> road, boolean fromStart, int width,
            BoundingBox village, CulvertPlanner.Probe water, ToIntBiFunction<Integer, Integer> height,
            boolean deckConflict, Predicate<List<RoadSegmentPlacement>> accept) {
        if (village == null || road.size() < 9) return road;
        var entrance = fromStart ? road.getFirst() : road.getLast();
        var end = entrance.middlePos();
        // 桥面下界读取全宽。一侧路肩碰水时，中心仍可能位于干地。
        if (!deckConflict && !wet(water, end) && entrance.positions().stream().noneMatch(p -> wet(water, p))) return road;
        var original = entranceFace(village, end);
        if (original == null) return road;

        int join = Math.min(road.size() / 3, RADIUS);
        int index = fromStart ? join : road.size() - 1 - join;
        var anchor = road.get(index).middlePos();
        var nearby = trySameFace(road, fromStart, width, village, original, end, index, water, height, accept,
                1, RADIUS);
        if (nearby != road) return nearby;
        var alternate = tryAlternateFaces(road, fromStart, width, village, original, anchor, water, height, accept);
        if (alternate != road) return alternate;
        // 两轮近口都失败后再沿原面搜远岸。逐列检查能找到恰好够放全路幅的窄口。
        var farther = trySameFace(road, fromStart, width, village, original, end, index, water, height, accept,
                RADIUS + 1, MAX_ALTERNATE_LEAD);
        if (farther != road) return farther;
        // 换口会替换一截原路。仍接不上时补一条干岸引道，让原来的湿端成为可抬升的跨越站。
        return tryRaisedApproach(road, fromStart, width, village, water, height, accept);
    }

    private static List<RoadSegmentPlacement> tryRaisedApproach(List<RoadSegmentPlacement> road, boolean fromStart, int width,
            BoundingBox village, CulvertPlanner.Probe water, ToIntBiFunction<Integer, Integer> height,
            Predicate<List<RoadSegmentPlacement>> accept) {
        int endpoint = fromStart ? 0 : road.size() - 1;
        var wetMouth = road.get(endpoint).middlePos();
        var next = road.get(fromStart ? 1 : endpoint - 1).middlePos();
        int forwardX = next.getX() - wetMouth.getX();
        int forwardZ = next.getZ() - wetMouth.getZ();
        var originalColumns = new LongOpenHashSet(road.size());
        for (var station : road) originalColumns.add(columnKey(station.middlePos()));
        int checked = 0;
        for (int distance = 1; distance <= RADIUS; distance++) {
            for (int dx = -distance; dx <= distance; dx++) {
                int dz = distance - Math.abs(dx);
                for (int sign = -1; sign <= (dz == 0 ? -1 : 1); sign += 2) {
                    int signedZ = dz * sign;
                    // 干岸应在湿口的侧面或后方，避免把引道折回正在施工的桥面。
                    if (dx * forwardX + signedZ * forwardZ > 0) continue;
                    var bank = wetMouth.offset(dx, 0, signedZ);
                    int villageX = Math.clamp(bank.getX(), village.minX(), village.maxX());
                    int villageZ = Math.clamp(bank.getZ(), village.minZ(), village.maxZ());
                    int bankGap = Math.abs(bank.getX() - villageX) + Math.abs(bank.getZ() - villageZ);
                    if (bankGap == 0 || bankGap > width + LANDING_REACH
                            || !dry(water.at(bank.getX(), bank.getZ()))) continue;
                    bank = bank.atY(height.applyAsInt(bank.getX(), bank.getZ()));
                    if (!dryFlatLink(bank, villageX, villageZ, water, height, true)
                            && !dryFlatLink(bank, villageX, villageZ, water, height, false)) continue;
                    // 短引道逐格给纵断面分配坡长，不能因站距为两格丢掉近岸可用的接坡距离。
                    var lead = clipBankLead(PathMetricsOps.rasterizeLocalRepair(List.of(bank, wetMouth), width, 1),
                            village, water);
                    if (lead.isEmpty()) continue;
                    var added = lead.subList(0, lead.size() - 1);
                    if (added.stream().anyMatch(station ->
                            originalColumns.contains(columnKey(station.middlePos())))) continue;
                    // 新端锚在实际旱地，湿端保留在路上。跨度提取与纵断面按新站序计算桥面和坡道。
                    var candidate = splice(road, fromStart, endpoint, lead);
                    if (accept.test(candidate)) return candidate;
                    if (++checked >= PROFILE_TRIES) return road;
                }
            }
        }
        return road;
    }

    private static boolean dryFlatLink(BlockPos bank, int villageX, int villageZ, CulvertPlanner.Probe water,
            ToIntBiFunction<Integer, Integer> height, boolean xFirst) {
        // 用四邻的实际同高旱地确认岸口连到村界。接村这几列保持原样，不能借村内填方消除落差。
        int x = bank.getX();
        int z = bank.getZ();
        while (x != villageX || z != villageZ) {
            if (x != villageX && (xFirst || z == villageZ)) x += Integer.signum(villageX - x);
            else z += Integer.signum(villageZ - z);
            if (!dry(water.at(x, z)) || height.applyAsInt(x, z) != bank.getY()) return false;
        }
        return true;
    }

    private static List<RoadSegmentPlacement> trySameFace(List<RoadSegmentPlacement> road, boolean fromStart,
            int width, BoundingBox village, Face face, BlockPos end, int index, CulvertPlanner.Probe water,
            ToIntBiFunction<Integer, Integer> height, Predicate<List<RoadSegmentPlacement>> accept,
            int nearOffset, int farOffset) {
        var anchor = road.get(index).middlePos();
        if (!face.outside(anchor)) return road;
        int checked = 0;
        for (int offset = nearOffset; offset <= farOffset; offset++) {
            for (int sign = -1; sign <= 1; sign += 2) {
                int side = face.along(end) + offset * sign;
                if (!face.containsAlong(village, side)) continue;
                var bank = face.position(side, 0);
                if (Math.abs(bank.getX() - anchor.getX()) + Math.abs(bank.getZ() - anchor.getZ())
                        > MAX_ALTERNATE_LEAD) continue;
                var candidate = candidate(road, fromStart, width, village, face, side, index, water, height);
                if (candidate == null) continue;
                if (accept.test(candidate)) return candidate;
                if (++checked >= PROFILE_TRIES) return road;
            }
        }
        return road;
    }

    private static List<RoadSegmentPlacement> tryAlternateFaces(List<RoadSegmentPlacement> road, boolean fromStart,
            int width, BoundingBox village, Face original, BlockPos originalAnchor, CulvertPlanner.Probe water,
            ToIntBiFunction<Integer, Integer> height, Predicate<List<RoadSegmentPlacement>> accept) {
        int checked = 0;
        for (var face : faces(village)) {
            if (face.equals(original)) continue;
            int index = joinOnFace(road, fromStart, face, water);
            if (index < 0) continue;
            var anchor = road.get(index).middlePos();
            int projection = Math.clamp(face.along(anchor), face.min(village), face.max(village));
            for (int offset = 0; offset <= MAX_ALTERNATE_LEAD; offset += ALTERNATE_SAMPLE_STEP) {
                for (int sign = -1; sign <= (offset == 0 ? -1 : 1); sign += 2) {
                    int side = projection + offset * sign;
                    if (!face.containsAlong(village, side)) continue;
                    var bank = face.position(side, 0);
                    if (Math.abs(bank.getX() - anchor.getX()) + Math.abs(bank.getZ() - anchor.getZ()) > MAX_ALTERNATE_LEAD
                            || Math.abs(bank.getX() - originalAnchor.getX()) + Math.abs(bank.getZ() - originalAnchor.getZ())
                                > MAX_ALTERNATE_LEAD * 2) continue;
                    var candidate = candidate(road, fromStart, width, village, face, side, index, water, height);
                    if (candidate == null) continue;
                    if (accept.test(candidate)) return candidate;
                    if (++checked >= PROFILE_TRIES) return road;
                }
            }
        }
        return road;
    }

    static List<RoadSegmentPlacement> tryLowerEnd(List<RoadSegmentPlacement> road, boolean fromStart, int width,
            BoundingBox village, CulvertPlanner.Probe water, ToIntBiFunction<Integer, Integer> height,
            int lockedY, Predicate<List<RoadSegmentPlacement>> accept) {
        if (village == null || road.size() < 9) return road;
        var end = (fromStart ? road.getFirst() : road.getLast()).middlePos();
        if (entranceFace(village, end) == null) return road;
        var options = new ArrayList<LowerMouth>();
        for (var face : faces(village)) {
            int index = joinOnFace(road, fromStart, face, water);
            if (index < 0) continue;
            var anchor = road.get(index).middlePos();
            int projection = Math.clamp(face.along(anchor), face.min(village), face.max(village));
            for (int offset = 0; offset <= MAX_ALTERNATE_LEAD; offset += ALTERNATE_SAMPLE_STEP) {
                for (int sign = -1; sign <= (offset == 0 ? -1 : 1); sign += 2) {
                    int side = projection + offset * sign;
                    if (!face.containsAlong(village, side)) continue;
                    var point = face.position(side, 0);
                    int distance = Math.abs(point.getX() - anchor.getX()) + Math.abs(point.getZ() - anchor.getZ());
                    if (distance > MAX_ALTERNATE_LEAD || !dry(water.at(point.getX(), point.getZ()))) continue;
                    int groundY = height.applyAsInt(point.getX(), point.getZ());
                    if (groundY < lockedY) options.add(new LowerMouth(face, side, index, groundY, distance));
                }
            }
        }
        // 先比较实际旱地高度。控制全路线复算次数，同时留一个低口在邻面的机会。
        options.sort(Comparator.comparingInt(LowerMouth::height).thenComparingInt(LowerMouth::distance));
        var tried = new ArrayList<LowerMouth>(PROFILE_TRIES);
        for (var option : options) {
            if (tried.stream().anyMatch(m -> m.face().equals(option.face()) && Math.abs(m.side() - option.side()) < 8)) continue;
            var candidate = candidate(road, fromStart, width, village, option.face(), option.side(), option.join(), water, height);
            if (candidate == null) continue;
            if (accept.test(candidate)) return candidate;
            tried.add(option);
            if (tried.size() == PROFILE_TRIES) break;
        }
        return road;
    }

    private static Face entranceFace(BoundingBox village, BlockPos end) {
        // 候选从村庄包围盒贴面引出，接回原路时不能穿过村内建筑。
        return faces(village).stream().filter(face -> face.outside(end)
                && Math.abs((face.byX() ? end.getX() : end.getZ()) - face.edge()) <= LANDING_REACH)
                .findFirst().orElse(null);
    }

    private static List<Face> faces(BoundingBox village) {
        return List.of(new Face(true, village.minX() - 1, true),
                new Face(true, village.maxX() + 1, false), new Face(false, village.minZ() - 1, true),
                new Face(false, village.maxZ() + 1, false));
    }

    private static int joinOnFace(List<RoadSegmentPlacement> road, boolean fromStart, Face face, CulvertPlanner.Probe water) {
        int join = Math.min(road.size() / 3, MAX_ALTERNATE_LEAD);
        // 原路接入站与新入口同在村界外侧半平面，直连的中心线才不会经过村庄。
        for (int offset = Math.min(join, RADIUS); offset <= join; offset++) {
            int index = fromStart ? offset : road.size() - 1 - offset;
            var point = road.get(index).middlePos();
            if (face.outside(point) && dry(water.at(point.getX(), point.getZ()))) return index;
        }
        return -1;
    }

    private static List<RoadSegmentPlacement> candidate(List<RoadSegmentPlacement> road, boolean fromStart,
            int width, BoundingBox village, Face face, int side, int index, CulvertPlanner.Probe water,
            ToIntBiFunction<Integer, Integer> height) {
        var anchor = road.get(index).middlePos();
        if (!face.outside(anchor)) return null;
        var column = face.position(side, 0);
        if (!dry(water.at(column.getX(), column.getZ()))) return null;
        var bank = column.atY(height.applyAsInt(column.getX(), column.getZ()));
        var lead = clipBankLead(PathMetricsOps.rasterizeLocalRepair(List.of(bank, anchor), width), village, water);
        return lead.isEmpty() ? null : splice(road, fromStart, index, lead);
    }

    private static List<RoadSegmentPlacement> clipBankLead(List<RoadSegmentPlacement> stations, BoundingBox village,
            CulvertPlanner.Probe water) {
        // 中心线进入村庄即判失败。只裁边缘重叠的列，保留已有的包围盒保护口径。
        var lead = stations.stream()
                .map(station -> new RoadSegmentPlacement(station.middlePos(), station.positions().stream()
                        .filter(p -> !withinVillage(village, p)).toList())).toList();
        if (lead.size() < 2 || lead.getFirst().positions().stream().anyMatch(p -> !dry(water.at(p.getX(), p.getZ())))) {
            return List.of();
        }
        // 村界裁切仍用包围盒。检查实际栅格占地，避免转角时路缘切进村里。
        if (lead.stream().anyMatch(s -> s.positions().isEmpty() || withinVillage(village, s.middlePos()))) return List.of();
        return lead;
    }

    private static List<RoadSegmentPlacement> splice(List<RoadSegmentPlacement> road, boolean fromStart, int index,
            List<RoadSegmentPlacement> lead) {
        var candidate = new ArrayList<RoadSegmentPlacement>(road.size() + lead.size());
        if (fromStart) {
            candidate.addAll(lead.subList(0, lead.size() - 1));
            candidate.addAll(road.subList(index, road.size()));
        } else {
            candidate.addAll(road.subList(0, index + 1));
            candidate.addAll(lead.subList(0, lead.size() - 1).reversed());
        }
        return List.copyOf(candidate);
    }

    private static long columnKey(BlockPos pos) {
        return pos.getX() & 0xffffffffL | (long) pos.getZ() << 32;
    }

    private static boolean dry(CulvertPlanner.Water water) {
        return water.available() && !water.water();
    }

    private static boolean wet(CulvertPlanner.Probe water, BlockPos point) {
        return water.at(point.getX(), point.getZ()).water();
    }

    private static boolean withinVillage(BoundingBox village, BlockPos point) {
        return point.getX() >= village.minX() && point.getX() <= village.maxX()
                && point.getZ() >= village.minZ() && point.getZ() <= village.maxZ();
    }

    private record Face(boolean byX, int edge, boolean low) {
        int along(BlockPos point) { return byX ? point.getZ() : point.getX(); }
        int min(BoundingBox village) { return byX ? village.minZ() : village.minX(); }
        int max(BoundingBox village) { return byX ? village.maxZ() : village.maxX(); }
        boolean containsAlong(BoundingBox village, int side) { return side >= min(village) && side <= max(village); }
        boolean outside(BlockPos point) {
            int axis = byX ? point.getX() : point.getZ();
            return low ? axis <= edge : axis >= edge;
        }
        BlockPos position(int side, int y) { return byX ? new BlockPos(edge, y, side) : new BlockPos(side, y, edge); }
    }

    private record LowerMouth(Face face, int side, int join, int height, int distance) {}
}
