/* 文件职责：纵断面或完整路幅拒绝后，复核同端点的调坡与改线候选。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.HashSet;
import java.util.function.BiConsumer;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver.PavementMode;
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
    // 实测长路有超过八处独立争用，逐处已能修复，不能仍由原短链额度提前否决整路。
    private static final int MAX_FOOTPRINT_REPAIRS = 12;
    private static final int MAX_PLATFORM_TRIALS = 48;
    private static final int MAX_RETAINED_PROFILE_RETRIES = 8;
    record Profile(List<RoadSegmentPlacement> segments, List<RoadSpan> spans, List<Integer> heights,
                   PavementMode pavementMode) {
        Profile(List<RoadSegmentPlacement> segments, List<RoadSpan> spans, List<Integer> heights) {
            this(segments, spans, heights, new PavementMode(false, false, false));
        }

        static Profile fromRoad(RoadData road) {
            return new Profile(road.roadSegmentList(), road.spans(), road.targetY(), SegmentPaver.pavementMode(road));
        }
    }
    private record RetainedHeights(List<BlockPos> centers, int[] heights, boolean[] fixed, boolean[] wholeStepPairs,
                                  boolean[] trial, boolean[] soft) {}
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
        var heightBudget = new ProfileFootprintHeightRepair.Budget(MAX_PLATFORM_TRIALS);
        return ProfileCandidateScope.inRoute(heightBudget::take, () -> {
            if (ProfileCandidateScope.supportsLegacy(profiles)) {
                ProfileCandidateScope.registerLegacy(segments.stream().map(RoadSegmentPlacement::middlePos).toList());
            }
            return solve(segments, width, profiles, landing, search, steepApproach,
                    MAX_FOOTPRINT_REPAIRS, failureOutput, null, heightBudget);
        });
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
            var footprintClash = before == null ? null : clashAtNewFootprint(List.of(), before, width);
            var lateralCandidates = ProfileLateralDetour.candidates(before, width, footprintClash);
            var heightRepair = heightBudget.preservingGeometryTrials(lateralCandidates, () -> {
                if (before != null && ProfileCandidateScope.takeLegacy(
                        segments.stream().map(RoadSegmentPlacement::middlePos).toList()) && heightBudget.take()) {
                    try {
                        var complete = solveCorridorCandidate(before, new ArrayList<>(segments), profiles, null);
                        if (!complete.heights().equals(before.heights())) {
                            Road.LOGGER.info("【完整旧式走廊剖面已定高，继续整路施工验收】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_legacy result=profile_ready stations={} budget=shared",
                                    complete.segments().size());
                            return continueFootprintRepairs(complete, width, profiles, landing, search, steepApproach,
                                    repairsRemaining, failureOutput, heightBudget);
                        }
                        Road.LOGGER.info("【完整旧式走廊未交出不同剖面】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_legacy result=unchanged_profile");
                    } catch (java.util.concurrent.CancellationException cancelled) {
                        throw cancelled;
                    } catch (RuntimeException rejected) {
                        Road.LOGGER.info("【完整旧式走廊未通过整路验收，继续其它方案】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_legacy result=rejected cause={}",
                                rejected.toString());
                    }
                }
                return before == null ? null : ProfileFootprintHeightRepair.tryCandidates(before, width,
                    conflict, profiles, next -> continueFootprintRepairs(next, width, profiles, landing, search,
                            steepApproach, repairsRemaining, failureOutput, heightBudget), heightBudget, true);
            });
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
            var candidateVerdict = new AtomicReference<>("not_evaluated");
            var savedCandidateFailure = new boolean[1];
            var searchLine = before == null ? line : java.util.stream.IntStream.range(0, line.size())
                    .mapToObj(i -> line.get(i).atY(before.heights().get(i))).toList();
            Predicate<List<BlockPos>> acceptCandidate = candidate -> {
                candidateVerdict.set("endpoint_changed");
                // 两端接入位置固定；沿用正式栅格化规则，让坡度 DP 按实际施工站距重新求解。
                if (!sameColumn(line.getFirst(), candidate.getFirst()) || !sameColumn(line.getLast(), candidate.getLast())) return false;
                var rebuilt = rebuildLocalCandidate(searchLine, segments, candidate, width);
                candidateVerdict.set("empty_geometry");
                if (rebuilt.isEmpty()) return false;
                // 同列同高也可能取得新的局部整格资格，这份候选仍须进入正式求解。
                boolean vertical = sameGeometry(segments, rebuilt) && !rebuilt.equals(segments)
                        && ProfileCandidateScope.sameColumns(candidate, searchLine);
                candidateVerdict.set("unchanged_geometry");
                if (sameGeometry(segments, rebuilt) && !vertical) return false;
                candidateVerdict.set("vertical_duplicate_or_budget");
                if (vertical && (!ProfileCandidateScope.takeVertical(candidate) || !heightBudget.take())) return false;
                try {
                    Function<Profile, Profile> finishCandidate = result -> {
                        var clash = before == null ? clashAtNewFootprint(List.of(), result, width)
                                : localFootprintClash(before, result, width, conflict.repairCenter());
                        if (clash != null) {
                            var localConflict = new ProfileConflict(ProfileConflict.Reason.SLOPE_WINDOW,
                                    clash.later(), clash.earlier(), result.heights().get(clash.later()),
                                    result.heights().get(clash.earlier()), clash.column());
                            // 新几何已通过正式定高，仍可能只差局部平台，不能直接丢弃其可修的宽路幅。
                            // 无旧稿时整路验收；有旧稿时对照所有新增、改高列，不能只看平台附近。
                            Road.LOGGER.info("【局部改线已定高，复用平台额度修复完整路幅】 [ROAD-PROFILE-FOOTPRINT] result=local_profile_ready action=fixed_corridor pos={} stations={}/{} budget=shared",
                                    clash.column(), clash.earlier(), clash.later());
                            var repaired = ProfileFootprintHeightRepair.tryCandidates(result, width, localConflict,
                                    profiles, next -> {
                                        var remaining = before == null ? clashAtNewFootprint(List.of(), next, width)
                                                : localFootprintClash(before, next, width, conflict.repairCenter());
                                        if (remaining != null) {
                                            throw new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.SLOPE_WINDOW,
                                                    remaining.later(), remaining.earlier(), next.heights().get(remaining.later()),
                                                    next.heights().get(remaining.earlier()), remaining.column()));
                                        }
                                        return continueFootprintRepairs(next, width, profiles, landing, search,
                                                steepApproach, repairsRemaining, failureOutput, heightBudget);
                                    }, heightBudget);
                            if (repaired != null) {
                                candidateVerdict.set("accepted_after_footprint_repair");
                                return repaired;
                            }
                            Road.LOGGER.info("【局部改线仍有路幅冲突或引入新的冲突】 [ROAD-PROFILE-FOOTPRINT] result=local_rejected pos={} stations={}/{} profileY={}/{}",
                                    clash.column(), clash.earlier(), clash.later(), result.heights().get(clash.earlier()),
                                    result.heights().get(clash.later()));
                            if (!savedCandidateFailure[0]) {
                                savedCandidateFailure[0] = true;
                                recordFootprintFailure(failureOutput, result, localConflict);
                            }
                            candidateVerdict.set("full_width_rejected");
                            return null;
                        }
                        var complete = continueFootprintRepairs(result, width, profiles, landing, search,
                                steepApproach, repairsRemaining, failureOutput, heightBudget);
                        candidateVerdict.set("accepted");
                        return complete;
                    };
                    // 侧移后的平台与后续整路恢复必须继承新站序的锁高，不能先退回旧几何作用域。
                    Profile result;
                    if (vertical && before == null) {
                        var centers = rebuilt.stream().map(RoadSegmentPlacement::middlePos).toList();
                        result = ProfileCandidateScope.vertical(centers,
                                candidate.stream().mapToInt(BlockPos::getY).toArray(),
                                () -> finishCandidate.apply(profiles.apply(rebuilt)));
                    } else {
                        result = vertical ? solveCorridorCandidate(before, rebuilt, profiles,
                                candidate.stream().mapToInt(BlockPos::getY).toArray(), finishCandidate)
                                : solveRetainingExterior(segments, before, rebuilt, profiles, finishCandidate);
                    }
                    accepted.set(result);
                    return result != null;
                } catch (ProfileConflict.Rejected nextConflict) {
                    Road.LOGGER.info("【地表绕行仍未通过纵断面】 原因={}", nextConflict.conflict());
                    candidateVerdict.set("profile_rejected_" + nextConflict.conflict().reason());
                    return false;
                }
            };
            if (footprintClash != null) {
                for (int candidateIndex = 0; candidateIndex < lateralCandidates.size(); candidateIndex++) {
                    var candidate = lateralCandidates.get(candidateIndex);
                    if (!heightBudget.takeGeometry(candidate)) {
                        Road.LOGGER.info("【横向分离候选跳过】 [ROAD-PROFILE-LATERAL] stations={}/{} candidate={} result=duplicate_or_budget budget=shared",
                                footprintClash.earlier(), footprintClash.later(), candidateIndex + 1);
                        continue;
                    }
                    long started = System.nanoTime();
                    int changedFirst = -1, changedLast = -1;
                    double maxShift = 0;
                    for (int i = 0; i < candidate.size(); i++) {
                        double shift = PathMetricsOps.horizontalDistance(searchLine.get(i), candidate.get(i));
                        if (shift == 0) continue;
                        if (changedFirst < 0) changedFirst = i;
                        changedLast = i;
                        maxShift = Math.max(maxShift, shift);
                    }
                    // 当前候选内部也会尝试断面和平台，必须给后面的实际走法留下首次求解额度。
                    var remainingCandidates = lateralCandidates.subList(candidateIndex + 1, lateralCandidates.size());
                    boolean ready = heightBudget.preservingGeometryTrials(remainingCandidates,
                            () -> acceptCandidate.test(candidate));
                    Road.LOGGER.info("【完整路幅横向分离候选复核结果】 [ROAD-PROFILE-LATERAL] stations={}/{} window={}..{} shift={} from={} to={} candidateStations={} result={} elapsedMs={} budget=shared",
                            footprintClash.earlier(), footprintClash.later(), changedFirst, changedLast, maxShift,
                            changedFirst < 0 ? null : searchLine.get(changedFirst),
                            changedFirst < 0 ? null : candidate.get(changedFirst), candidate.size(),
                            candidateVerdict.get(), (System.nanoTime() - started) / 1_000_000L);
                    if (ready) break;
                }
            }
            if (accepted.get() == null) search.tryAround(searchLine, station, conflict, acceptCandidate);
            if (accepted.get() != null) {
                return accepted.get();
            }
            if (steepApproach != null && conflict.reason() == ProfileConflict.Reason.LOCKED_HEIGHT
                    && (conflict.station() == 0 || conflict.station() == line.size() - 1)) {
                Profile steep = null;
                try {
                    steep = steepApproach.apply(segments);
                } catch (ProfileConflict.Rejected rejected) {
                    Road.LOGGER.debug("【高山整格接坡未通过】 [ROAD-STEEP-APPROACH] result=rejected conflict={}", rejected.conflict());
                }
                if (steep != null) {
                    // 整格许可只解决纵断面，宽路幅仍须走原平台与改线恢复，不能被旧普通坡失败吞掉。
                    // 复用同一额度并关闭重复整格回落；随后失败要保留当前全幅见证，不能退回最初锁高原因。
                    Road.LOGGER.info("【高山整格剖面已定高，继续完整路幅恢复】 [ROAD-STEEP-APPROACH] result=profile_ready action=full_width_recovery stations={} remainingRepairs={} budget=shared",
                            steep.segments().size(), repairsRemaining);
                    return solve(steep.segments(), width, profiles, landing, search, null, repairsRemaining,
                            failureOutput, steep, heightBudget);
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
        return solveRetainingExterior(original, before, candidate, solve, Function.identity());
    }

    static Profile solveRetainingExterior(List<RoadSegmentPlacement> original, Profile before,
            List<RoadSegmentPlacement> candidate, Function<List<RoadSegmentPlacement>, Profile> solve,
            Function<Profile, Profile> continuation) {
        if (before == null) return continuation.apply(solve.apply(candidate));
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
                !sameGeometry(original, candidate), null, continuation);
    }

    private static Profile solveCorridorCandidate(Profile before, List<RoadSegmentPlacement> candidate,
            Function<List<RoadSegmentPlacement>, Profile> solve, int[] reference) {
        return solveCorridorCandidate(before, candidate, solve, reference, Function.identity());
    }

    private static Profile solveCorridorCandidate(Profile before, List<RoadSegmentPlacement> candidate,
            Function<List<RoadSegmentPlacement>, Profile> solve, int[] reference,
            Function<Profile, Profile> continuation) {
        boolean legacy = reference == null;
        int n = candidate.size();
        int[] previous = java.util.stream.IntStream.range(0, n).toArray();
        int[] heights = before.heights().stream().mapToInt(Integer::intValue).toArray();
        boolean[] anchors = RetainedProfileConstraints.retainedAnchors(before), fixed = anchors.clone();
        boolean[] pairs = new boolean[Math.max(0, n - 2)];
        for (int i = 0; i < n; i++) {
            if (!legacy && reference[i] == heights[i]) fixed[i] = true;
            if (!legacy && anchors[i] && reference[i] != heights[i]) {
                throw new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT,
                        i, i, heights[i], reference[i]));
            }
            // 新标记仍由本轮正式规划入口审查资格，不能混入“旧路既有许可”绕过借道路口等限制。
            if (i >= 2) pairs[i - 2] = before.segments().get(i - 2).steepGrade()
                    && before.segments().get(i - 1).steepGrade() && before.segments().get(i).steepGrade();
        }
        Function<List<RoadSegmentPlacement>, Profile> proposed = line -> {
            var centers = line.stream().map(RoadSegmentPlacement::middlePos).toList();
            return legacy ? ProfileCandidateScope.legacy(centers, () -> solve.apply(line))
                    : ProfileCandidateScope.vertical(centers, reference, () -> solve.apply(line));
        };
        return solveWithRetainedHeights(before, candidate, proposed, previous, heights, fixed, pairs,
                true, null, continuation);
    }

    static Profile solveRetainingPlatform(Profile before, int first, int last, int platformY,
            Function<List<RoadSegmentPlacement>, Profile> solve) {
        return solveRetainingPlatform(before, first, last, platformY, 0, solve);
    }

    static Profile solveRetainingPlatform(Profile before, int first, int last, int platformY, int context,
            Function<List<RoadSegmentPlacement>, Profile> solve) {
        return solveRetainingPlatform(before, first, last, platformY,
                Math.max(0, first - Math.max(0, context)),
                Math.min(before.segments().size() - 1, last + Math.max(0, context)), solve);
    }

    static Profile solveRetainingPlatform(Profile before, int first, int last, int platformY,
            int repairFirst, int repairLast, Function<List<RoadSegmentPlacement>, Profile> solve) {
        return solveRetainingPlatform(before, first, last, platformY, repairFirst, repairLast, solve, Function.identity());
    }

    static Profile solveRetainingPlatform(Profile before, int first, int last, int platformY,
            int repairFirst, int repairLast, Function<List<RoadSegmentPlacement>, Profile> solve,
            Function<Profile, Profile> continuation) {
        int n = before.segments().size();
        int[] previous = java.util.stream.IntStream.range(0, n).toArray();
        int[] heights = before.heights().stream().mapToInt(Integer::intValue).toArray();
        boolean[] fixed = new boolean[n], trial = new boolean[n], anchors = RetainedProfileConstraints.retainedAnchors(before);
        boolean[] wholePairs = new boolean[Math.max(0, n - 2)];
        java.util.Arrays.fill(fixed, true);
        // 扩大接坡窗口只释放草稿，不把引道也钉成平台，否则近端会凭空失去可用坡长。
        for (int i = repairFirst; i <= repairLast; i++) if (!anchors[i]) fixed[i] = false;
        for (int i = first; i <= last; i++) if (!anchors[i]) {
            heights[i] = platformY;
            fixed[i] = trial[i] = true;
        }
        for (int i = 0; i < wholePairs.length; i++) {
            wholePairs[i] = before.segments().get(i).steepGrade() && before.segments().get(i + 1).steepGrade()
                    && before.segments().get(i + 2).steepGrade();
        }
        // 新容器让正式重算入口看到同走廊候选，同时原站对象保留路幅、保护及已获准的整格标记。
        return solveWithRetainedHeights(before, new ArrayList<>(before.segments()), solve, previous,
                heights, fixed, wholePairs, true, trial, continuation);
    }

    private static Profile solveWithRetainedHeights(Profile before, List<RoadSegmentPlacement> candidate,
            Function<List<RoadSegmentPlacement>, Profile> solve, int[] previous, int[] heights, boolean[] fixed,
            boolean[] wholeStepPairs, boolean mayExtend, boolean[] trial) {
        return solveWithRetainedHeights(before, candidate, solve, previous, heights, fixed, wholeStepPairs,
                mayExtend, trial, Function.identity());
    }

    private static Profile solveWithRetainedHeights(Profile before, List<RoadSegmentPlacement> candidate,
            Function<List<RoadSegmentPlacement>, Profile> solve, int[] previous, int[] heights, boolean[] fixed,
            boolean[] wholeStepPairs, boolean mayExtend, boolean[] trial, Function<Profile, Profile> continuation) {
        var enclosing = RETAINED_HEIGHTS.get();
        var centers = candidate.stream().map(RoadSegmentPlacement::middlePos).toList();
        if (enclosing != null) {
            int[] inherited = RetainedProfileConstraints.trialMapping(enclosing.centers(), enclosing.trial(),
                    before.segments(), candidate, previous);
            // 内层可重新安排临时草稿，但不能覆盖外层仍在验收的平台或丢掉旧路腿的明确整格许可。
            if (enclosing.trial() != null) {
                if (trial == null) trial = new boolean[fixed.length];
                for (int i = 0; i < fixed.length; i++) {
                    int old = inherited[i];
                    if (old < 0 || !enclosing.trial()[old]) continue;
                    if (fixed[i] && heights[i] != enclosing.heights()[old]) {
                        throw new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT,
                                i, i, enclosing.heights()[old], heights[i]));
                    }
                    heights[i] = enclosing.heights()[old];
                    fixed[i] = trial[i] = true;
                }
            }
            for (int i = 0; i < wholeStepPairs.length; i++) {
                int old = inherited[i];
                if (old >= 0 && old < enclosing.wholeStepPairs().length
                        && inherited[i + 1] == old + 1 && inherited[i + 2] == old + 2) {
                    wholeStepPairs[i] |= enclosing.wholeStepPairs()[old];
                }
            }
        }
        // 同一候选的预览、正式DP和施工回落同步执行，按本线程作用域共享锁高，结束立即恢复。
        boolean[] anchors = RetainedProfileConstraints.retainedAnchors(before);
        boolean[] soft = new boolean[fixed.length];
        for (int i = 0; i < fixed.length; i++) {
            soft[i] = mayExtend && fixed[i] && previous[i] >= 0 && !anchors[previous[i]]
                    && (trial == null || !trial[i]);
        }
        RETAINED_HEIGHTS.set(new RetainedHeights(centers, heights, fixed, wholeStepPairs, trial, soft));
        int count = 0, wholePairCount = 0;
        for (boolean pinned : fixed) if (pinned) count++;
        for (boolean permitted : wholeStepPairs) if (permitted) wholePairCount++;
        Road.LOGGER.info("【局部重算优先保留窗口外草稿高程】 [ROAD-PROFILE-PINS] stations={} retained={} retainedWholePairs={}",
                candidate.size(), count, wholePairCount);
        try {
            Profile result;
            for (int attempt = 0; ; attempt++) {
                try {
                    result = solve.apply(candidate);
                    break;
                } catch (ProfileConflict.Rejected failure) {
                    if (!mayExtend || attempt >= MAX_RETAINED_PROFILE_RETRIES
                            || !RetainedProfileConstraints.releaseConflictingDraftHeights(fixed, previous, anchors, trial, failure.conflict(), attempt + 1)) {
                        throw failure;
                    }
                }
            }
            // 后续平台仍要继承本核心的来源；下游拒绝不能误入本次求解的草稿释放与重算循环。
            return continuation.apply(result);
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

    static boolean[] retainedTrialStations(List<RoadSegmentPlacement> segments) {
        var retained = RETAINED_HEIGHTS.get();
        var centers = segments.stream().map(RoadSegmentPlacement::middlePos).toList();
        if (retained == null || retained.trial() == null
                || !ProfileCandidateScope.sameColumns(retained.centers(), centers)) return new boolean[segments.size()];
        return retained.trial().clone();
    }

    static ProfileDpSource.Constraints retainHeightConstraints(List<BlockPos> centers, ProfileDpSource.Constraints constraints) {
        return retainHeightConstraints(centers, constraints, -1, -1);
    }

    static ProfileDpSource.Constraints retainHeightConstraints(List<BlockPos> centers,
            ProfileDpSource.Constraints constraints, int step, int perTwo) {
        var retained = RETAINED_HEIGHTS.get();
        if (retained == null || !retained.centers().equals(centers)) return constraints;
        if (step >= 0) {
            // 按正式坡限一次找出必然矛盾的草稿锁高，避免每次只放两站就耗尽依赖重解轮次。
            RetainedProfileConstraints.releaseIncompatibleDraftHeights(retained.heights(), retained.fixed(),
                    retained.soft(), constraints, step, perTwo,
                    step == 1 && perTwo == 1 ? retained.wholeStepPairs() : null);
        }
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
        if (source.size() == original.size() && ProfileCandidateScope.sameColumns(source, candidate)) {
            if (source.equals(candidate) && !ProfileCandidateScope.permitsWholeSteps(candidate)) return original;
            var result = new ArrayList<RoadSegmentPlacement>(original.size());
            for (int i = 0; i < original.size(); i++) {
                var previous = original.get(i);
                result.add(source.get(i).equals(candidate.get(i)) ? previous
                        : new RoadSegmentPlacement(candidate.get(i), previous.positions(), previous.steepGrade(),
                                previous.openTunnelSide()));
            }
            if (ProfileCandidateScope.permitsWholeSteps(candidate)) {
                var marked = markSteepStations(result, candidate.stream().map(BlockPos::getY).toList(), true, null);
                for (int i = 0; i < result.size(); i++) if (marked.get(i).steepGrade() && !result.get(i).steepGrade()) {
                    var station = result.get(i);
                    result.set(i, new RoadSegmentPlacement(station.middlePos(), station.positions(), true, station.openTunnelSide()));
                }
            }
            Road.LOGGER.info("【同XY局部候选保留新高程及明确坡度资格】 [ROAD-PROFILE-VERTICAL] stations={} wholeSteps={} result=profile_candidate",
                    result.size(), ProfileCandidateScope.permitsWholeSteps(candidate));
            return result.equals(original) ? original : List.copyOf(result);
        }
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
        var profile = Profile.fromRoad(road);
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
        var initial = Profile.fromRoad(road);
        if (clashAtNewFootprint(List.of(), initial, road.width()) == null) return road;
        Road.LOGGER.info("【后处理路幅冲突交回局部规划】 [ROAD-PROFILE-FOOTPRINT] phase=postprocessing owners={}->{} stations={}",
                road.ownerA2dKey(), road.ownerB2dKey(), road.roadSegmentList().size());
        Function<List<RoadSegmentPlacement>, Profile> decorated = candidate -> {
            if (candidate == road.roadSegmentList()) return initial;
            if (!keepsConstructionMetadata(road, candidate)) {
                throw new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.NO_FEASIBLE_PROFILE, -1, -1, 0, 0));
            }
            var profile = profiles.apply(candidate);
            return new Profile(profile.segments(), retainConstructionMetadata(profile.spans(), road.spans()),
                    profile.heights(), profile.pavementMode());
        };
        if (ProfileCandidateScope.supportsLegacy(profiles)) decorated = ProfileCandidateScope.recoverable(decorated);
        var result = solve(road.roadSegmentList(), road.width(), decorated,
                (candidate, conflict, accept) -> {}, search, null, failureOutput);
        return withProfile(road, result);
    }

    static Profile checkedProfile(Profile profile, int width) {
        // 首稿同样可能是紧折返，不能只验改线新增的列，让施工再互相挖掉两条路腿的路底。
        var clash = clashAtNewFootprint(List.of(), profile, width);
        if (clash == null) return profile;
        Road.LOGGER.info("【定稿完整路幅争用净空，交回规划比选】 [ROAD-PROFILE-FOOTPRINT] pos={} stations={}/{} profileY={}/{} centers={}/{} pavementConflict={}",
                clash.column(), clash.earlier(), clash.later(), profile.heights().get(clash.earlier()),
                profile.heights().get(clash.later()), profile.segments().get(clash.earlier()).middlePos(),
                profile.segments().get(clash.later()).middlePos(), clash.pavementConflict());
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
            // 重新求坡没有候选时，已经能施工且几何有效的修复稿仍可交付。
            if (buildable.test(repaired)
                    && net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator.validateFinalRoad(repaired).valid()) {
                return repaired;
            }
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
        return new Profile(current.segments(), classifyDry.apply(current), current.heights(), current.pavementMode());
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
        // 薄剖面没有材料列表，真实铺面模式仍须进入终验，不能因“空材料”漏掉共列净空争用。
        return RoadDataValidator.findFootprintClash(data, before, heightChanged, candidate.pavementMode());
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
