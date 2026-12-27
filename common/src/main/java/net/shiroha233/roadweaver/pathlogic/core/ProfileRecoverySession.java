/* 文件职责：在共享额度内协调端点、平台、旧走廊和局部改线候选的恢复次序。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.core.RoadProfileRecovery.Profile;
import net.shiroha233.roadweaver.pathlogic.core.RoadProfileRecovery.Search;
import net.shiroha233.roadweaver.pathlogic.core.RoadProfileRecovery.LandingSearch;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.planning.terrain.ProfileSurfaceRepair;
import net.shiroha233.roadweaver.util.TaskFailures;

/** 同一恢复会话复用求坡、搜索和失败回调，递归只交接新候选及剩余轮次。 */
final class ProfileRecoverySession {
    private final int width;
    private final Function<List<RoadSegmentPlacement>, Profile> profiles;
    private final LandingSearch landing;
    private final Search search;
    private final BiConsumer<Profile, ProfileConflict> failureOutput;
    private final ProfileFootprintHeightRepair.Budget heightBudget;

    ProfileRecoverySession(int width, Function<List<RoadSegmentPlacement>, Profile> profiles,
            LandingSearch landing, Search search, BiConsumer<Profile, ProfileConflict> failureOutput,
            ProfileFootprintHeightRepair.Budget heightBudget) {
        this.width = width;
        this.profiles = profiles;
        this.landing = landing;
        this.search = search;
        this.failureOutput = failureOutput;
        this.heightBudget = heightBudget;
    }

    Profile solve(List<RoadSegmentPlacement> segments, int repairsRemaining,
            Function<List<RoadSegmentPlacement>, Profile> steepApproach, boolean deferInitialFootprint) {
        TaskFailures.throwIfInterrupted();
        Profile initial;
        try {
            initial = profiles.apply(segments);
        } catch (ProfileConflict.Rejected failure) {
            TaskFailures.throwIfInterrupted();
            var witness = failure.conflict();
            if (steepApproach != null && TargetProfileRepair.minorGradeConflict(witness, segments.size())
                    && ProfileCandidateScope.canUseMinorGradeException() && ProfileCandidateScope.hasRecoveryTime()) {
                try {
                    var relaxed = ProfileCandidateScope.gradeTrial(() -> {
                        var candidate = steepApproach.apply(segments);
                        return candidate == null || deferInitialFootprint ? candidate
                                : recoverFootprint(candidate.segments(), repairsRemaining, candidate, steepApproach);
                    }, java.util.Objects::nonNull);
                    if (relaxed != null) return relaxed;
                } catch (ProfileConflict.Rejected rejected) {
                    Road.LOGGER.debug("【短坡例外仍不可施工，继续原冲突恢复】 {}", rejected.conflict());
                }
            }
            if (deferInitialFootprint && witness.reason() == ProfileConflict.Reason.NO_FEASIBLE_PROFILE
                    && witness.station() >= 0 && witness.limitingStation() >= 0) {
                var collapsed = AutomaticRouteLoops.collapseReturns(segments, width);
                if (collapsed != segments) {
                    Road.LOGGER.info("【自动路在单位站序折叠同层短回环并重新求坡】 站数={}→{}", segments.size(), collapsed.size());
                    try {
                        return profiles.apply(collapsed);
                    } catch (ProfileConflict.Rejected rejected) {
                        // 折叠后的站号只对试算路线有效，外层拼接仍须定位原路的冲突。
                        TaskFailures.throwIfInterrupted();
                        Road.LOGGER.debug("【短回环折叠后仍无法接坡，按原站序恢复】 {}", rejected.conflict());
                    }
                }
                // 跨度端点在同层重复，折叠失败时以两站中点为窗口中心。仅有站号的约束失败仍交给外层。
                if (witness.repairCenter() != null && witness.station() != witness.limitingStation()
                        && RoadProfileRecovery.repairStation(witness, segments.size()) >= 0
                        && ProfileCandidateGeometry.sameColumn(segments.get(witness.station()).middlePos(),
                                segments.get(witness.limitingStation()).middlePos())) {
                    return new RecoveryAttempt(segments, repairsRemaining, null, steepApproach, failure, null).run();
                }
            }
            // 保留原始冲突坐标供外层局部拼接。短接坡在这里扩大采样会越过已精采的走廊。
            if (deferInitialFootprint && !(steepApproach != null && TargetProfileRepair.mountainEndpoint(witness, segments.size()))
                    && !ProfileSurfaceRepair.needsMountainDetour(
                    segments.stream().map(RoadSegmentPlacement::middlePos).toList(), failure.conflict())) {
                // 同站锁高与桥面冲突时，外层绕行仍会落回同一圆头。先尝试岸边接入，跨站短坡仍交给原有拼接。
                var conflict = failure.conflict();
                if (conflict.station() == conflict.limitingStation()) {
                    var landingResult = tryLanding(segments, conflict);
                    if (landingResult != null) return landingResult;
                }
                throw failure;
            }
            // NO_FEASIBLE_PROFILE 若带有第二冲突站，表示同层自交端点可交给局修窗口绕开。
            return new RecoveryAttempt(segments, repairsRemaining, null, steepApproach, failure, null).run();
        }
        return deferInitialFootprint ? initial : recoverFootprint(segments, repairsRemaining, initial, steepApproach);
    }

    /** 同一剖面的平台、侧移和失败回传共享本次整幅扫描的首个冲突。改线或改高后重新验整路。 */
    private Profile recoverFootprint(List<RoadSegmentPlacement> segments, int repairsRemaining, Profile profile,
            Function<List<RoadSegmentPlacement>, Profile> steepApproach) {
        var clash = RoadProfileRecovery.clashAtNewFootprint(List.of(), profile, width);
        if (clash == null) return profile;
        var failure = RoadProfileRecovery.footprintRejection(profile, clash);
        return new RecoveryAttempt(segments, repairsRemaining, profile, steepApproach, failure, clash).run();
    }

    private Profile tryLanding(List<RoadSegmentPlacement> segments, ProfileConflict conflict) {
        if (!ProfileCandidateScope.hasRecoveryTime()) return null;
        return RoadProfileRecovery.tryLandings(segments,
                candidate -> RoadProfileRecovery.checkedProfile(profiles.apply(candidate), width),
                landing, conflict, profile -> true);
    }

    /** 单次拒绝后的阶段状态集中在这里，递归恢复仍由外层会话复用共享依赖。 */
    private final class RecoveryAttempt {
        private final List<RoadSegmentPlacement> segments;
        private final int repairsRemaining;
        private final Profile before;
        private final Function<List<RoadSegmentPlacement>, Profile> steepApproach;
        private final ProfileConflict.Rejected failure;
        private final ProfileConflict conflict;
        private Profile accepted;
        private String candidateVerdict = "not_evaluated";
        private boolean savedCandidateFailure;
        private final RoadDataValidator.FootprintClash footprintClash;
        private List<List<BlockPos>> lateralCandidates = List.of();
        private List<BlockPos> line;
        private List<BlockPos> searchLine;
        private int station;
        private record EndpointProposal(List<BlockPos> path, ProfileConflict conflict) { }
        private EndpointProposal endpointProposal;
        private EndpointProposal searchedEndpointProposal;

        private RecoveryAttempt(List<RoadSegmentPlacement> segments, int repairsRemaining, Profile before,
                Function<List<RoadSegmentPlacement>, Profile> steepApproach, ProfileConflict.Rejected failure,
                RoadDataValidator.FootprintClash footprintClash) {
            this.segments = segments;
            this.repairsRemaining = repairsRemaining;
            this.before = before;
            this.steepApproach = steepApproach;
            this.failure = failure;
            this.conflict = failure.conflict();
            this.footprintClash = footprintClash;
        }

        private Profile run() {
            if (!ProfileCandidateScope.hasRecoveryTime()) {
                Road.LOGGER.info("【本条道路局修总预算耗尽，停止新增候选】 [ROAD-PROFILE-STOP] reason=route_deadline stations={} remainingRepairs={} pos={}",
                        segments.size(), repairsRemaining, conflict.repairCenter());
                RoadProfileRecovery.recordFootprintFailure(failureOutput, before, conflict);
                throw failure;
            }
            if (before != null && repairsRemaining == 0) {
                Road.LOGGER.info("【整条路的多处路幅修复已达轮次上限】 [ROAD-PROFILE-FOOTPRINT] result=repair_limit pos={}",
                        conflict.repairCenter());
                RoadProfileRecovery.recordFootprintFailure(failureOutput, before, conflict);
                throw failure;
            }
            // 大高差先用当前精采走廊联合求坡和选洞，避免几何重搜耗尽整条路的恢复时间。
            boolean earlyApproach = steepApproach != null && TargetProfileRepair.mountainEndpoint(conflict, segments.size());
            if (earlyApproach) {
                var recovered = trySteepApproach();
                if (recovered != null) return recovered;
            }
            var landingResult = tryLanding(segments, conflict);
            if (landingResult != null) return landingResult;
            lateralCandidates = ProfileLateralDetour.candidates(before, width, footprintClash);
            var heightRepair = tryHeightRepairs();
            if (heightRepair != null) return heightRepair;
            line = segments.stream().map(RoadSegmentPlacement::middlePos).toList();
            station = RoadProfileRecovery.repairStation(conflict, line.size());
            if (station < 0) {
                RoadProfileRecovery.recordFootprintFailure(failureOutput, before, conflict);
                throw failure;
            }
            Road.LOGGER.info("【规划冲突进入局部改线】 source={} 拒绝站={} 限制站={} 修复中心={} 见证高度={}/{} 类型={}",
                    before == null ? "profile_constraint" : "physical_footprint",
                    line.get(conflict.station()), line.get(conflict.limitingStation()), line.get(station),
                    conflict.requiredMinY(), conflict.reachableMaxY(), conflict.reason());
            searchLine = recoveryLine();
            tryEndpointDetour();
            if (accepted != null) return accepted;
            tryLateralCandidates();
            if (accepted == null) search.tryAround(searchLine, station, conflict, this::acceptCandidate);
            if (accepted == null) tryEndpointDetour();
            if (accepted != null) return accepted;
            if (!earlyApproach && steepApproach != null && conflict.reason() == ProfileConflict.Reason.LOCKED_HEIGHT
                    && (conflict.station() == 0 || conflict.station() == line.size() - 1)) {
                var recovered = trySteepApproach();
                if (recovered != null) return recovered;
            }
            // 留下能在原粗线路上重定位的坐标，下一轮只精采确知失败的局部。
            RoadProfileRecovery.recordFootprintFailure(failureOutput, before, conflict);
            throw new ProfileConflict.Rejected(conflict.atRepairCenter(line.get(station)));
        }

        private Profile trySteepApproach() {
            if (!ProfileCandidateScope.hasRecoveryTime()) return null;
            return ProfileCandidateScope.gradeTrial(() -> {
                Profile steep;
                try {
                    steep = steepApproach.apply(segments);
                } catch (ProfileConflict.Rejected rejected) {
                    Road.LOGGER.debug("【高山整格接坡未通过】 [ROAD-STEEP-APPROACH] result=rejected conflict={}", rejected.conflict());
                    return null;
                }
                if (steep == null) return null;
                // 整格许可只解决纵断面，宽路幅仍须走原平台与改线恢复，不能被旧普通坡失败吞掉。
                // 复用同一额度并关闭重复整格回落；随后失败要保留当前全幅见证，不能退回最初锁高原因。
                Road.LOGGER.info("【高山整格剖面已定高，继续完整路幅恢复】 [ROAD-STEEP-APPROACH] result=profile_ready action=full_width_recovery stations={} remainingRepairs={} budget=shared",
                        steep.segments().size(), repairsRemaining);
                return recoverFootprint(steep.segments(), repairsRemaining, steep, null);
            }, java.util.Objects::nonNull);
        }

        /** 已定稿的洞内接缝沿用路面高。首稿求坡失败时，只有锁高见证能覆盖草稿端点。 */
        private List<BlockPos> recoveryLine() {
            if (before != null) {
                return java.util.stream.IntStream.range(0, line.size())
                        .mapToObj(i -> line.get(i).atY(before.heights().get(i))).toList();
            }
            int end = conflict.station();
            if (conflict.reason() != ProfileConflict.Reason.LOCKED_HEIGHT || !conflict.hasGradeDeficit()
                    || end != 0 && end != line.size() - 1) return line;
            var pinned = new ArrayList<>(line);
            pinned.set(end, line.get(end).atY(conflict.requiredMinY()));
            return List.copyOf(pinned);
        }

        private Profile tryHeightRepairs() {
            return heightBudget.preservingGeometryTrials(lateralCandidates, () -> {
                if (before != null && ProfileCandidateScope.takeLegacy(
                        segments.stream().map(RoadSegmentPlacement::middlePos).toList()) && heightBudget.take()) {
                    try {
                        var complete = RoadProfileRecovery.solveCorridorCandidate(before, new ArrayList<>(segments), this::solveTracked, null);
                        if (!complete.heights().equals(before.heights())) {
                            Road.LOGGER.info("【完整旧式走廊剖面已定高，继续整路施工验收】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_legacy result=profile_ready stations={} budget=shared",
                                    complete.segments().size());
                            return continueFootprintRepairs(complete);
                        }
                        Road.LOGGER.info("【完整旧式走廊未交出不同剖面】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_legacy result=unchanged_profile");
                    } catch (RuntimeException rejected) {
                        TaskFailures.rethrowIfCancelledOrFatal(rejected);
                        Road.LOGGER.info("【完整旧式走廊未通过整路验收，继续其它方案】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_legacy result=rejected cause={}",
                                rejected.toString());
                    }
                }
                return before == null ? null : ProfileFootprintHeightRepair.tryCandidates(before, width,
                    conflict, this::solveTracked, this::continueFootprintRepairs, heightBudget, true);
            });
        }

        /** 小窗口可能暴露远端坡长不足，保留该候选与它自己的见证站序，继续联立改线。 */
        private Profile solveTracked(List<RoadSegmentPlacement> candidate) {
            try {
                return profiles.apply(candidate);
            } catch (ProfileConflict.Rejected rejected) {
                var blocked = rejected.conflict();
                int end = blocked.station(), limiter = blocked.limitingStation();
                if (before != null && blocked.hasGradeDeficit()
                        && (end == 0 || end == candidate.size() - 1)
                        && limiter >= 0 && limiter < candidate.size()) {
                    int originalEnd = end == 0 ? 0 : segments.size() - 1;
                    if (ProfileCandidateGeometry.sameColumn(segments.get(originalEnd).middlePos(),
                            candidate.get(end).middlePos())
                            && (endpointProposal == null || (long) blocked.requiredMinY() - blocked.reachableMaxY()
                            > (long) endpointProposal.conflict().requiredMinY() - endpointProposal.conflict().reachableMaxY())) {
                        var retained = new java.util.IdentityHashMap<RoadSegmentPlacement, Integer>();
                        for (int i = 0; i < segments.size(); i++) retained.put(segments.get(i), before.heights().get(i));
                        var proposed = new ArrayList<BlockPos>(candidate.size());
                        for (var station : candidate) {
                            // 窗口外原站仍用已定稿高程，新增站保留本次走线的高度提案。
                            proposed.add(station.middlePos().atY(retained.getOrDefault(station, station.middlePos().getY())));
                        }
                        endpointProposal = new EndpointProposal(List.copyOf(proposed),
                                blocked.atRepairCenter(proposed.get(limiter)));
                    }
                }
                throw rejected;
            }
        }

        /** 沿用原搜索额度与终验，把真实端点拒因交给已有盘山接坡入口。 */
        private void tryEndpointDetour() {
            if (endpointProposal == null || endpointProposal == searchedEndpointProposal) return;
            var proposal = endpointProposal;
            var expanded = proposal.conflict();
            searchedEndpointProposal = proposal;
            Road.LOGGER.info("【局部净空修复暴露远端坡长不足，扩大盘山接坡】 [ROAD-PROFILE-ENDPOINT] originalStations={}/{} endpoint={} limiter={} requiredY={} reachableY={}",
                    conflict.station(), conflict.limitingStation(), expanded.station(), expanded.limitingStation(),
                    expanded.requiredMinY(), expanded.reachableMaxY());
            search.tryAround(proposal.path(), RoadProfileRecovery.repairStation(expanded, proposal.path().size()),
                    expanded, this::acceptCandidate);
        }

        private boolean acceptCandidate(List<BlockPos> candidate) {
            return ProfileCandidateScope.gradeTrial(() -> evaluateCandidate(candidate), Boolean.TRUE::equals);
        }

        private boolean evaluateCandidate(List<BlockPos> candidate) {
            if (!ProfileCandidateScope.hasRecoveryTime()) {
                candidateVerdict = "route_deadline";
                return false;
            }
            candidateVerdict = "endpoint_changed";
            // 两端接入位置固定；沿用正式栅格化规则，让坡度 DP 按实际施工站距重新求解。
            if (!ProfileCandidateGeometry.sameColumn(line.getFirst(), candidate.getFirst()) || !ProfileCandidateGeometry.sameColumn(line.getLast(), candidate.getLast())) return false;
            var rebuilt = ProfileCandidateGeometry.rebuildLocalCandidate(searchLine, segments, candidate, width);
            candidateVerdict = "empty_geometry";
            if (rebuilt.isEmpty()) return false;
            // 同列同高也可能取得新的局部整格资格，这份候选仍须进入正式求解。
            boolean sameGeometry = ProfileCandidateGeometry.sameGeometry(segments, rebuilt);
            boolean vertical = sameGeometry && !rebuilt.equals(segments)
                    && ProfileCandidateScope.sameColumns(candidate, searchLine);
            candidateVerdict = "unchanged_geometry";
            if (sameGeometry && !vertical) return false;
            candidateVerdict = "vertical_duplicate_or_budget";
            if (vertical && (!ProfileCandidateScope.takeVertical(candidate) || !heightBudget.take())) return false;
            try {
                // 侧移后的平台与后续整路恢复必须继承新站序的锁高，不能先退回旧几何作用域。
                Profile result;
                if (vertical && before == null) {
                    var centers = rebuilt.stream().map(RoadSegmentPlacement::middlePos).toList();
                    result = ProfileCandidateScope.vertical(centers,
                            candidate.stream().mapToInt(BlockPos::getY).toArray(),
                            () -> finishCandidate(solveTracked(rebuilt)));
                } else {
                    result = vertical ? RoadProfileRecovery.solveCorridorCandidate(before, rebuilt, this::solveTracked,
                            candidate.stream().mapToInt(BlockPos::getY).toArray(), this::finishCandidate)
                            : RoadProfileRecovery.solveRetainingExterior(segments, before, rebuilt, this::solveTracked, this::finishCandidate);
                }
                // 一侧山腰的临空段可能超过桥长上限，趁折返搜索还在继续，给另一侧留一次机会。
                if (result != null && ProfileCandidateScope.isMountainDetour(candidate)
                        && !RoadDataValidator.validateBridgeLimit(result.geometry(width)).valid()) {
                    candidateVerdict = "bridge_over_length_limit";
                    return false;
                }
                accepted = result;
                return result != null;
            } catch (ProfileConflict.Rejected nextConflict) {
                Road.LOGGER.info("【地表绕行仍未通过纵断面】 原因={}", nextConflict.conflict());
                candidateVerdict = "profile_rejected_" + nextConflict.conflict().reason();
                return false;
            }
        }

        private void tryLateralCandidates() {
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
                            () -> acceptCandidate(candidate));
                    Road.LOGGER.info("【完整路幅横向分离候选复核结果】 [ROAD-PROFILE-LATERAL] stations={}/{} window={}..{} shift={} from={} to={} candidateStations={} result={} elapsedMs={} budget=shared",
                            footprintClash.earlier(), footprintClash.later(), changedFirst, changedLast, maxShift,
                            changedFirst < 0 ? null : searchLine.get(changedFirst),
                            changedFirst < 0 ? null : candidate.get(changedFirst), candidate.size(),
                            candidateVerdict, (System.nanoTime() - started) / 1_000_000L);
                    if (ready) break;
                }
            }
        }

        /** 新候选先验新增占地，再以同一锁高作用域继续修复剩余完整路幅。 */
        private Profile finishCandidate(Profile result) {
            var clash = before == null ? RoadProfileRecovery.clashAtNewFootprint(List.of(), result, width)
                    : RoadProfileRecovery.localFootprintClash(before, result, width, conflict.repairCenter());
            if (clash != null) {
                var localConflict = new ProfileConflict(ProfileConflict.Reason.SLOPE_WINDOW,
                        clash.later(), clash.earlier(), result.heights().get(clash.later()),
                        result.heights().get(clash.earlier()), clash.column());
                // 首稿没有可用高度时，改线就是第一份可比较的剖面，独立弯道可以保留平台继续修。
                // 若已有定高原稿，局部改线必须同时消掉它在其他位置新增的争用。
                Road.LOGGER.info("【局部改线已定高，复用平台额度修复完整路幅】 [ROAD-PROFILE-FOOTPRINT] result=local_profile_ready action=fixed_corridor pos={} stations={}/{} budget=shared",
                        clash.column(), clash.earlier(), clash.later());
                var repaired = ProfileFootprintHeightRepair.tryCandidates(result, width, localConflict,
                        profiles, next -> {
                            if (before != null) {
                                var remaining = RoadProfileRecovery.localFootprintClash(before, next, width, conflict.repairCenter());
                                if (remaining != null) throw new ProfileConflict.Rejected(new ProfileConflict(
                                        ProfileConflict.Reason.SLOPE_WINDOW, remaining.later(), remaining.earlier(),
                                        next.heights().get(remaining.later()), next.heights().get(remaining.earlier()), remaining.column()));
                            }
                            return continueFootprintRepairs(next);
                        }, heightBudget, before == null);
                if (repaired != null) {
                    candidateVerdict = "accepted_after_footprint_repair";
                    return repaired;
                }
                Road.LOGGER.info("【局部改线仍有路幅冲突或引入新的冲突】 [ROAD-PROFILE-FOOTPRINT] result=local_rejected pos={} stations={}/{} profileY={}/{}",
                        clash.column(), clash.earlier(), clash.later(), result.heights().get(clash.earlier()),
                        result.heights().get(clash.later()));
                if (!savedCandidateFailure) {
                    savedCandidateFailure = true;
                    RoadProfileRecovery.recordFootprintFailure(failureOutput, result, localConflict);
                }
                candidateVerdict = "full_width_rejected";
                return null;
            }
            // 首稿未定高时，上方检查已经覆盖整条候选。其余情况只验过新增占地，还要检查全路。
            var complete = before == null ? result : continueFootprintRepairs(result);
            candidateVerdict = "accepted";
            return complete;
        }

        private Profile continueFootprintRepairs(Profile next) {
            // 保留当前候选和锁高作用域，下一轮不能重新整路求解而丢掉已有约束。
            return recoverFootprint(next.segments(), repairsRemaining - 1, next, steepApproach);
        }
    }

}
