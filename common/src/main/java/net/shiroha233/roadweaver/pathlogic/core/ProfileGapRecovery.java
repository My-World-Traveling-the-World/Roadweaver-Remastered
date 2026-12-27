/* 文件职责：整路求坡及绕行无解后，按实际失败窗口保留可施工分段和原工程跨度。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.RoadSpanStationIndex;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver.PavementMode;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileDpSource;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileFailureSnapshot;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileGapProjection;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileSlopeLimits;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.util.RoadInputUnavailableException;
import net.shiroha233.roadweaver.util.RoadPlanningTimeoutException;
import net.shiroha233.roadweaver.util.TaskFailures;

/** 仅消费本次正式求解冻结的地形和硬界；切断冲突处后，两侧重新独立求坡。 */
final class ProfileGapRecovery {
    private ProfileGapRecovery() {}

    static RoadProfileRecovery.Profile solve(List<RoadSegmentPlacement> segments, int width, PavementMode mode,
            Supplier<RoadProfileRecovery.Profile> solve) {
        return solve(segments, width, mode, solve, false, null);
    }

    static RoadProfileRecovery.Profile solve(List<RoadSegmentPlacement> segments, int width, PavementMode mode,
            Supplier<RoadProfileRecovery.Profile> solve, boolean allowSteepApproach,
            BiFunction<List<RoadSpan>, List<Integer>, List<RoadSpan>> tunnels) {
        ProfileCandidateScope.beginProfile(segments);
        try {
            return solve.get();
        } catch (ProfileConflict.Rejected failure) {
            TaskFailures.throwIfInterrupted();
            var usable = ProfileCandidateScope.usableProfile();
            if (usable != null) {
                var road = retainAfterRepairs(usable.geometry(width), mode);
                if (hasPublishableSection(road)) {
                    Road.LOGGER.warn("【局修无解保留已定高路段】 [ROAD-PROFILE-GAP] source=footprint stations={} conflict={}",
                            road.targetY().size(), failure.conflict());
                    return new RoadProfileRecovery.Profile(road.roadSegmentList(), road.spans(), road.targetY(), mode);
                }
            }
            var centers = segments.stream().map(RoadSegmentPlacement::middlePos).toList();
            var source = ProfileCandidateScope.failedProfile(centers);
            if (source == null) throw failure;
            var result = retain(segments, width, mode, source, allowSteepApproach, tunnels);
            if (result == null) throw failure;
            Road.LOGGER.warn("【局修无解保留独立路段】 [ROAD-PROFILE-GAP] source=profile_partition stations={} gaps={} conflict={}",
                    segments.size(), result.spans().stream().filter(span -> span.type() == SpanType.PROTECTED_GAP).count(),
                    failure.conflict());
            return result;
        }
    }

    /** 后续弯道失败时沿用已验收的原走廊调坡，只隔离剩余争用，不再开启新的求解轮次。 */
    static RoadData retainAfterRepairs(RoadData original, PavementMode mode) {
        var saved = ProfileCandidateScope.verifiedPlatform();
        if (saved != null && ProfileCandidateGeometry.sameGeometry(original.roadSegmentList(), saved.profile().segments())) {
            var candidate = RoadProfileRecovery.withProfile(original, saved.profile());
            // 平台在首个未解争用之前已通过全幅核验，不能为减少停铺数回头拆掉已通过的路腿。
            var clash = RoadDataValidator.findFootprintClash(candidate, List.of(), i -> false, mode);
            var eligible = new BitSet();
            if (clash != null) eligible.set(clash.later(), candidate.targetY().size());
            var result = clash == null ? candidate : RoadProfileRecovery.retainFootprintGaps(candidate, mode, eligible);
            if (hasPublishableSection(result)) {
                ProfileCandidateScope.restoreGrades(saved.grades());
                return result;
            }
        }
        return RoadProfileRecovery.retainFootprintGaps(original, mode);
    }

    static RoadProfileRecovery.Profile retain(List<RoadSegmentPlacement> segments, int width, PavementMode mode,
            ProfileCandidateScope.FailedProfile source, boolean allowSteepApproach,
            BiFunction<List<RoadSpan>, List<Integer>, List<RoadSpan>> tunnels) {
        var input = source.snapshot();
        int[] terrain = input.terrain();
        int size = terrain.length;
        int[] preferred = input.projection() == null ? terrain.clone() : input.projection().preferredY();
        if (preferred.length != size) preferred = terrain.clone();
        var constraints = input.constraints();
        var bounds = ProfileDpSource.prepareBounds(terrain, input.crossing(),
                Math.min(input.cut(), RoadConstructionSafety.MAX_LOCAL_CENTER_CUT_DEPTH), input.fill(),
                input.step(), input.perTwo(), constraints);
        int[] lower = bounds.lo(), upper = bounds.hi();
        for (int i = 0; i < size; i++) {
            if (!bounds.pinned(i)) continue;
            lower[i] = Math.max(lower[i], bounds.pin()[i]);
            upper[i] = Math.min(upper[i], bounds.pin()[i]);
            preferred[i] = bounds.pin()[i];
        }
        List<RoadSpan> spans = new ArrayList<>(source.spans());
        var centers = segments.stream().map(RoadSegmentPlacement::middlePos).toList();
        var indices = RoadSpanStationIndex.firstMatch(centers);
        boolean[] gaps = new boolean[size];
        for (var span : spans) {
            if (span.type() != SpanType.PROTECTED_GAP) continue;
            Integer first = indices.find(span.start()), last = indices.find(span.end());
            if (first != null && last != null) Arrays.fill(gaps, Math.min(first, last), Math.max(first, last) + 1, true);
        }
        var gradeCrossing = input.projection() == null ? null : input.projection().gradeCrossing();
        if (gradeCrossing == null || gradeCrossing.length == 0) gradeCrossing = input.crossing();
        var pairs = input.projection() == null ? null : input.projection().wholeStepPairs();
        if (pairs != null && pairs.length == 0) pairs = null;
        if (allowSteepApproach && input.step() == 1 && input.perTwo() == 1 && size >= 3) {
            // 一端桥面与锁高同站冲突时，首个失败见证可能遮住另一端真正的高山接坡。
            for (int entry : new int[]{0, size - 1}) {
                if (!constraints.pinned(entry) || gaps[entry] || lower[entry] > upper[entry]) continue;
                var slopes = new ProfileSlopeLimits(size, input.step(), input.perTwo(), pairs, input.gradeWindow());
                int reachable = slopes.upperEnvelope(upper)[entry];
                if (reachable >= lower[entry]) continue;
                int limiter = slopes.limitingStation(entry, upper, reachable);
                var conflict = new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT, entry, limiter, lower[entry], reachable);
                // 长接坡可能只因累计长坡窗差几格，按高山入口的绝对缺口筛选会把它切成断崖。
                // 仅在最后分段前，允许两站一升就能接到限制站的长坡沿原走廊重投影。
                if (!TargetProfileRepair.mountainEndpoint(conflict, size)
                        && !TargetProfileRepair.longApproach(conflict, upper)) continue;
                if (pairs == null) pairs = new boolean[size - 2];
                TargetProfileRepair.permitApproach(pairs, Math.min(entry, limiter), Math.max(entry, limiter),
                        gradeCrossing, constraints);
                preferred = TargetProfileRepair.approachPreference(centers, entry, limiter, bounds.pin()[entry],
                        terrain, input.fill(), preferred);
            }
        }
        // 固定入口在选洞之前就可能被拒。先按原坡限、填方、桥面和锁高求参考线，
        // 只有整幅断面确认的洞身才能使用深挖下界。
        var projection = new Projection(input, centers, upper, gaps, pairs);
        var partition = tunnels == null ? null : projection.tunnelPartition(preferred, lower.clone(), gradeCrossing, spans, tunnels);
        if (partition == null) partition = projection.project(preferred, lower);
        int[] heights = partition.heights();
        for (int i = 0; i < size; i++) {
            if (partition.gaps()[i] && !gaps[i]) spans.add(new RoadSpan(centers.get(i), centers.get(i),
                    SpanType.PROTECTED_GAP, "profile-conflict"));
        }
        var targetY = Arrays.stream(heights).boxed().toList();
        if (pairs != null) {
            for (int i = 0; i < pairs.length; i++) {
                if (partition.gaps()[i] || partition.gaps()[i + 1] || partition.gaps()[i + 2]) pairs[i] = false;
            }
            segments = ProfileCandidateGeometry.markSteepStations(segments, targetY, true, pairs);
        }
        var profile = new RoadProfileRecovery.Profile(segments, spans, targetY, mode);
        var turns = new BitSet();
        var result = RoadProfileRecovery.retainFootprintGaps(profile.geometry(width), mode, null, turns);
        if (!hasPublishableSection(result)) return null;
        if (!turns.isEmpty() && tunnels != null) {
            result = projection.easeTurns(result, profile, turns, partition, lower, gradeCrossing, source.spans(), tunnels);
        }
        ProfileCandidateScope.rememberGradePermissions(centers, pairs);
        return new RoadProfileRecovery.Profile(result.roadSegmentList(), result.spans(), result.targetY(), mode);
    }

    private record Projection(ProfileFailureSnapshot input, List<BlockPos> centers, int[] upper, boolean[] gaps,
                              boolean[] pairs) {
        ProfileGapProjection.Result project(int[] preferred, int[] lower) {
            return ProfileGapProjection.project(preferred, lower, upper, input.step(), input.perTwo(),
                    input.gradeWindow(), gaps, pairs, null);
        }

        /** 共列的内外弯可能只差一两格。一次联合投影把台阶移到弯外，仍按原站序复核洞壳和路面。 */
        RoadData easeTurns(RoadData retained, RoadProfileRecovery.Profile profile, BitSet turns,
                ProfileGapProjection.Result partition, int[] lower, boolean[] gradeCrossing, List<RoadSpan> initial,
                BiFunction<List<RoadSpan>, List<Integer>, List<RoadSpan>> tunnels) {
            int[] current = partition.heights();
            var preferred = current.clone();
            for (int first = turns.nextSetBit(0); first >= 0;) {
                int end = turns.nextClearBit(first);
                int low = Integer.MAX_VALUE;
                for (int i = first; i < end; i++) {
                    if (!partition.gaps()[i]) low = Math.min(low, current[i]);
                }
                for (int i = first; i < end; i++) {
                    if (!partition.gaps()[i] && current[i] > low) preferred[i] = low + 1;
                }
                first = turns.nextSetBit(end);
            }
            if (Arrays.equals(current, preferred)) return retained;
            var excavation = RoadSpanProfileOps.excavationMask(centers, profile.spans());
            var pinned = input.pinnedStations();
            var crossing = input.crossing();
            var deck = input.deckFloor();
            int bottom = Arrays.stream(current).min().orElseThrow();
            for (int i = 0; i < current.length; i++) {
                // 原高度作上界，保护、锁高与桥涵一律不动。只有已选洞段可在复核后继续降高。
                if (pinned[i] || crossing[i] || gradeCrossing[i] || deck[i] != Integer.MIN_VALUE) lower[i] = current[i];
                else lower[i] = excavation[i] ? bottom : Math.min(current[i], lower[i]);
            }
            var trial = ProfileGapProjection.project(preferred, lower, current, input.step(), input.perTwo(),
                    input.gradeWindow(), partition.gaps(), pairs, null);
            if (!Arrays.equals(trial.gaps(), partition.gaps()) || Arrays.equals(current, trial.heights())) return retained;
            var target = Arrays.stream(trial.heights()).boxed().toList();
            List<RoadSpan> verified;
            try {
                verified = tunnels.apply(initial, target);
            } catch (RoadInputUnavailableException unavailable) {
                TaskFailures.rethrowIfCancelledOrFatal(unavailable);
                return retained;
            }
            // 改高后洞口可能移动。用新断面完整重验；退洞不能把深挖站变成明挖，也不能撤销原保护。
            var approved = RoadSpanProfileOps.excavationMask(centers, verified);
            var terrain = input.terrain();
            var covered = input.mustBeCovered();
            for (int i = 0; i < current.length; i++) {
                if (!excavation[i] || approved[i] || partition.gaps()[i]) continue;
                if (covered[i] || terrain[i] - trial.heights()[i] > RoadConstructionSafety.MAX_LOCAL_CENTER_CUT_DEPTH) {
                    return retained;
                }
            }
            var spans = new ArrayList<>(verified);
            for (var span : profile.spans()) {
                if (span.type() == SpanType.PROTECTED_GAP && !spans.contains(span)) spans.add(span);
            }
            var segments = profile.segments();
            if (pairs != null) segments = ProfileCandidateGeometry.markSteepStations(segments, target, true, pairs);
            var candidate = new RoadProfileRecovery.Profile(segments, spans, target, profile.pavementMode());
            var repaired = RoadProfileRecovery.retainFootprintGaps(candidate.geometry(retained.width()), profile.pavementMode());
            if (repaired == null || repaired.spans().size() - spans.size() >= retained.spans().size() - profile.spans().size()
                    || !hasPublishableSection(repaired)) {
                return retained;
            }
            return repaired;
        }

        ProfileGapProjection.Result tunnelPartition(int[] preferred, int[] lower, boolean[] gradeCrossing,
                List<RoadSpan> spans, BiFunction<List<RoadSpan>, List<Integer>, List<RoadSpan>> tunnels) {
            var pinned = input.pinnedStations();
            var crossing = input.crossing();
            var deck = input.deckFloor();
            var floor = lower.clone();
            int bottom = Arrays.stream(lower).min().orElseThrow();
            for (int i = 0; i < floor.length; i++) {
                if (pinned[i] || lower[i] >= upper[i] || crossing[i] || gradeCrossing[i]
                        || deck[i] != Integer.MIN_VALUE) continue;
                floor[i] = bottom;
            }
            var trial = project(preferred, floor);
            var heights = trial.heights();
            boolean needsTunnel = false;
            for (int i = 0; i < heights.length; i++) {
                if (!trial.gaps()[i] && heights[i] < lower[i]) needsTunnel = true;
            }
            if (!needsTunnel) return trial;
            List<RoadSpan> physical;
            try {
                physical = tunnels.apply(List.copyOf(spans), Arrays.stream(heights).boxed().toList());
            } catch (RoadPlanningTimeoutException expired) {
                TaskFailures.throwIfInterrupted();
                // 补验未完成时仅使用原施工窗口，不能把试算的深挖标高直接交给施工。
                return null;
            }
            var approved = RoadSpanProfileOps.excavationMask(centers, physical);
            int[] localCutFloor = lower.clone();
            int[] terrain = input.terrain();
            boolean projectAgain = false;
            for (int i = 0; i < heights.length; i++) {
                if (trial.gaps()[i]) continue;
                if (approved[i] && heights[i] < lower[i]) {
                    // 只在本次已核实的标高使用这段隧道，余下路基按原施工窗口重排。
                    lower[i] = upper[i] = heights[i];
                } else if (heights[i] < lower[i]) {
                    projectAgain = true;
                    if (input.cut() > 0) localCutFloor[i] = terrain[i] - RoadConstructionSafety.MAX_LOCAL_CENTER_CUT_DEPTH;
                }
            }
            spans.clear();
            spans.addAll(physical);
            return projectAgain ? ProfileGapProjection.project(heights, lower, upper, input.step(), input.perTwo(),
                    input.gradeWindow(), trial.gaps(), pairs, localCutFloor) : trial;
        }
    }

    private static boolean hasPublishableSection(RoadData result) {
        if (result == null || !RoadDataValidator.validateForPublication(result).valid()) return false;
        var masks = ConstructionSpanMasks.of(result, 0);
        for (int i = 0; i < result.targetY().size(); i++) {
            if (!masks.protectedGapAt(i)) return true;
        }
        return false;
    }

}
