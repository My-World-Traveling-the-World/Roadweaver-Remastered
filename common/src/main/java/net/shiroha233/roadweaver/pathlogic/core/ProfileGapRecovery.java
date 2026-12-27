/* 文件职责：整路求坡及绕行无解后，按实际失败窗口保留可施工分段和原工程跨度。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;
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
import net.shiroha233.roadweaver.pathlogic.profile.ProfileGapProjection;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.util.TaskFailures;

/** 仅消费本次正式求解冻结的地形和硬界；切断冲突处后，两侧重新独立求坡。 */
final class ProfileGapRecovery {
    private ProfileGapRecovery() {}

    static RoadProfileRecovery.Profile solve(List<RoadSegmentPlacement> segments, int width, PavementMode mode,
            Supplier<RoadProfileRecovery.Profile> solve) {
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
            var result = retain(segments, width, mode, source);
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
            var result = RoadProfileRecovery.retainFootprintGaps(candidate, mode);
            if (hasPublishableSection(result)) {
                ProfileCandidateScope.restoreGrades(saved.grades());
                return result;
            }
        }
        return RoadProfileRecovery.retainFootprintGaps(original, mode);
    }

    static RoadProfileRecovery.Profile retain(List<RoadSegmentPlacement> segments, int width, PavementMode mode,
            ProfileCandidateScope.FailedProfile source) {
        var input = source.snapshot();
        int[] terrain = input.terrain();
        int size = terrain.length;
        int[] preferred = input.projection() == null ? terrain.clone() : input.projection().preferredY();
        if (preferred.length != size) preferred = terrain.clone();
        var constraints = new ProfileDpSource.Constraints(input.pin(), input.mustBeCovered(), input.minCover(),
                input.deckFloor(), input.pinnedStations(), input.gradeWindow(), input.ceilingY());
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
        var spans = new ArrayList<>(source.spans());
        var centers = segments.stream().map(RoadSegmentPlacement::middlePos).toList();
        var indices = RoadSpanStationIndex.firstMatch(centers);
        boolean[] gaps = new boolean[size];
        for (var span : spans) {
            if (span.type() != SpanType.PROTECTED_GAP) continue;
            Integer first = indices.find(span.start()), last = indices.find(span.end());
            if (first != null && last != null) Arrays.fill(gaps, Math.min(first, last), Math.max(first, last) + 1, true);
        }
        var partition = ProfileGapProjection.project(preferred, lower, upper, input.step(), input.perTwo(),
                input.gradeWindow(), gaps);
        int[] heights = partition.heights();
        for (int i = 0; i < size; i++) {
            if (partition.gaps()[i] && !gaps[i]) spans.add(new RoadSpan(centers.get(i), centers.get(i),
                    SpanType.PROTECTED_GAP, "profile-conflict"));
        }
        var profile = new RoadProfileRecovery.Profile(segments, spans, Arrays.stream(heights).boxed().toList(), mode);
        var result = RoadProfileRecovery.retainFootprintGaps(profile.geometry(width), mode);
        return hasPublishableSection(result) ? new RoadProfileRecovery.Profile(
                result.roadSegmentList(), result.spans(), result.targetY(), mode) : null;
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
