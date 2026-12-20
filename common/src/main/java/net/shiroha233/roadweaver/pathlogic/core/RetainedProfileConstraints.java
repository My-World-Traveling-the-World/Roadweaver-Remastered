/* 文件职责：局部重算保留原路约束，区分真实锚点、复用剖面和可释放草稿。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.Arrays;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileDpSource;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileSlopeLimits;

final class RetainedProfileConstraints {
    private RetainedProfileConstraints() {}

    static int[] trialMapping(List<BlockPos> enclosing, boolean[] trial,
            List<RoadSegmentPlacement> before, List<BlockPos> nextCenters, int[] previous) {
        if (ProfileCandidateScope.sameColumns(enclosing, nextCenters)) {
            int[] inherited = new int[nextCenters.size()];
            for (int i = 0; i < inherited.length; i++) inherited[i] = i;
            return inherited;
        }
        var oldCenters = before.stream().map(RoadSegmentPlacement::middlePos).toList();
        // 平台只约束仍在原路腿上的站。绕开的站没有对应列，由新路腿重新求坡并验整幅净空。
        if (ProfileCandidateScope.sameColumns(enclosing, oldCenters)) return previous;
        // 连父方案的站序也无法对应时，不能猜测平台归属或把坡度许可传给另一条路。
        if (trial != null) for (boolean fixed : trial) if (fixed) throw rejected(-1, -1);
        int[] inherited = new int[nextCenters.size()];
        Arrays.fill(inherited, -1);
        return inherited;
    }

    static int[] retainedStationMapping(List<RoadSegmentPlacement> original,
            List<RoadSegmentPlacement> candidate, int prefix, int suffix) {
        int[] previous = new int[candidate.size()];
        java.util.Arrays.fill(previous, -1);
        int old = 0;
        for (int i = 0; i < candidate.size() && old < original.size(); i++) {
            if (candidate.get(i) == original.get(old)) previous[i] = old++;
        }
        // 单位站规范化只插入新站。按原对象子序列保留所有旧站，而不只保留首尾两段。
        if (old == original.size()) return previous;
        java.util.Arrays.fill(previous, -1);
        for (int i = 0; i < prefix; i++) previous[i] = i;
        for (int i = 0; i < suffix; i++) previous[candidate.size() - i - 1] = original.size() - i - 1;
        return previous;
    }

    static boolean[] retainedAnchors(RoadProfileRecovery.Profile before) {
        var anchors = new boolean[before.segments().size()];
        anchors[0] = anchors[anchors.length - 1] = true;
        List<BlockPos> centers = null;
        for (var span : before.spans()) {
            // before 尚未全幅终验，洞身和桥跨只是本轮方案，要跟随接坡重排高度。
            // 真正固定的接点、保护元数据在此保留，覆土及桥面下界每轮由正式求解重建。
            if (!RoadCrossingOps.isConstructionRepairMetadata(span)) continue;
            if (centers == null) centers = before.segments().stream().map(RoadSegmentPlacement::middlePos).toList();
            int start = centers.indexOf(span.start()), end = centers.indexOf(span.end());
            if (start < 0 || end < 0) {
                // 元数据未能定位时保守保留全部高程，由原终验决定是否拒绝该候选。
                java.util.Arrays.fill(anchors, true);
                return anchors;
            }
            java.util.Arrays.fill(anchors, Math.min(start, end), Math.max(start, end) + 1, true);
        }
        return anchors;
    }

    static boolean releaseConflictingDraftHeights(boolean[] fixed, int[] previous, boolean[] anchors, boolean[] trial,
            ProfileConflict conflict, int attempt) {
        int station = conflict.station(), limiter = conflict.limitingStation();
        if (conflict.reason() != ProfileConflict.Reason.LOCKED_HEIGHT
                && conflict.reason() != ProfileConflict.Reason.SLOPE_WINDOW
                || station < 0 || station >= fixed.length || limiter < 0 || limiter >= fixed.length) return false;
        int first = Math.min(station, limiter), last = Math.max(station, limiter), released = 0;
        for (int i = first; i <= last; i++) {
            if (!fixed[i] || previous[i] < 0 || anchors[previous[i]] || trial != null && trial[i]) continue;
            fixed[i] = false;
            released++;
        }
        if (released == 0) return false;
        // 只释放失败见证连接的临时草稿高程。原求解入口每轮重新构造真实接点、桥面和覆土约束。
        // 旧路腿的整格许可仍由连续三站原标记提供，高程调整不把许可扩散到新走线。
        Road.LOGGER.info("【接坡限制跨出局部窗口，联动重算相关草稿高度】 [ROAD-PROFILE-EXPAND] attempt={} window={}..{} released={} reason={} requiredY={} reachableY={}",
                attempt, first, last, released, conflict.reason(), conflict.requiredMinY(), conflict.reachableMaxY());
        return true;
    }

    static int releaseIncompatibleDraftHeights(int[] heights, boolean[] fixed, boolean[] soft,
            ProfileDpSource.Constraints nativeConstraints, int step, int perTwo, boolean[] wholeStepPairs) {
        int[] upper = new int[heights.length], inverseLower = new int[heights.length];
        Arrays.fill(upper, Integer.MAX_VALUE);
        Arrays.fill(inverseLower, Integer.MAX_VALUE);
        int hard = 0, nativePins = 0;
        for (int i = 0; i < heights.length; i++) {
            // 原生入口高程优先于同站旧草稿；保留的真实锚点和外层平台也参与接坡约束。
            boolean nativePin = nativeConstraints.pinned(i);
            if (!nativePin && (!fixed[i] || soft[i])) continue;
            if (nativePin) nativePins++;
            int height = nativePin ? nativeConstraints.pin()[i] : heights[i];
            upper[i] = height;
            // ~h 等于 -h-1，完整映射 int 高程域，MIN_VALUE 也不会在求负时溢出。
            inverseLower[i] = ~height;
            hard++;
        }
        if (hard == 0) return 0;
        var slopes = new ProfileSlopeLimits(heights.length, step, perTwo, wholeStepPairs, nativeConstraints.gradeWindow());
        upper = slopes.upperEnvelope(upper);
        inverseLower = slopes.upperEnvelope(inverseLower);
        int released = 0;
        for (int i = 0; i < heights.length; i++) {
            if (!fixed[i] || !soft[i] || heights[i] <= upper[i] && heights[i] >= ~inverseLower[i]) continue;
            // 只释放已经证明不能接回硬锚点的草稿，避免一轮轮沿同坡旧高程前进两站。
            fixed[i] = false;
            released++;
        }
        if (released > 0) Road.LOGGER.info(
                "【沿真实锚点一次释放必然冲突的草稿高度】 [ROAD-PROFILE-ENVELOPE] released={} nativePins={} hardPins={} step={} perTwo={}",
                released, nativePins, hard, step, perTwo);
        return released;
    }

    static void apply(List<RoadSegmentPlacement> original, RoadProfileRecovery.Profile before,
            List<RoadSegmentPlacement> candidate, int[] previous, int[] heights, boolean[] fixed,
            boolean[] wholeStepPairs) {
        int[] indices = new int[original.size()];
        Arrays.fill(indices, -1);
        for (int i = 0; i < previous.length; i++) {
            int old = previous[i];
            if (old >= 0 && candidate.get(i) == original.get(old)) indices[old] = i;
        }
        boolean rerouted = false;
        for (int index : indices) if (index < 0) { rerouted = true; break; }
        if (rerouted && before.spans().stream().noneMatch(RoadCrossingOps::isConstructionRepairMetadata)) return;
        boolean[] protectedEdges = new boolean[Math.max(0, original.size() - 1)];
        var centers = original.stream().map(RoadSegmentPlacement::middlePos).toList();
        for (var span : before.spans()) {
            if (!RoadCrossingOps.isConstructionRepairMetadata(span)) continue;
            int a = centers.indexOf(span.start()), b = centers.indexOf(span.end());
            if (a < 0 || b < 0) throw rejected(-1, -1);
            int first = Math.min(a, b), last = Math.max(a, b);
            if (rerouted) {
                // 交接点、借道和保护段已对应实际占地，普通改线必须原样保留整段。
                for (int i = first; i <= last; i++) {
                    if (indices[i] < 0 || indices[i] != indices[first] + i - first) throw rejected(first, last);
                }
            } else {
                Arrays.fill(protectedEdges, first, last, true);
            }
        }
        if (rerouted) return;
        boolean[] permittedSteps = new boolean[Math.max(0, candidate.size() - 1)];
        int insertedPins = 0;
        for (int old = 0; old < protectedEdges.length; old++) {
            int first = indices[old], last = indices[old + 1], parts = last - first;
            boolean steep = original.get(old).steepGrade() && original.get(old + 1).steepGrade();
            if (parts == 1 && steep) permittedSteps[first] = true;
            if (!protectedEdges[old] && !steep) continue;
            BlockPos from = centers.get(old), to = centers.get(old + 1);
            int distance = Math.max(Math.abs(to.getX() - from.getX()), Math.abs(to.getZ() - from.getZ()));
            if (parts != Math.max(1, distance)) throw rejected(first, last);
            for (int part = 1; part < parts; part++) {
                int station = first + part;
                var center = candidate.get(station).middlePos();
                if (center.getX() != interpolate(from.getX(), to.getX(), part, parts)
                        || center.getZ() != interpolate(from.getZ(), to.getZ(), part, parts)) throw rejected(first, last);
                if (protectedEdges[old]) {
                    // 主路和保护区内的新列沿原实物剖面插值，普通山坡仍由正式求解重新定高。
                    heights[station] = interpolate(before.heights().get(old), before.heights().get(old + 1), part, parts);
                    fixed[station] = true;
                    insertedPins++;
                }
            }
            // 插站没有改变旧路腿。明确许可的山坡也须延续坡限，不能因没有保护元数据而丢失。
            if (steep) Arrays.fill(permittedSteps, first, last, true);
        }
        int addedPairs = 0;
        for (int i = 0; i < wholeStepPairs.length; i++) {
            if (wholeStepPairs[i] || !permittedSteps[i] || !permittedSteps[i + 1]) continue;
            wholeStepPairs[i] = true;
            addedPairs++;
        }
        if (insertedPins > 0 || addedPairs > 0) Road.LOGGER.info(
                "【单位插站保留原主路与保护剖面】 [ROAD-PROFILE-METADATA] insertedPins={} inheritedWholePairs={}",
                insertedPins, addedPairs);
    }

    private static int interpolate(int from, int to, int part, int parts) {
        return (int) Math.round(from + ((long) to - from) * part / (double) parts);
    }

    private static ProfileConflict.Rejected rejected(int first, int last) {
        Road.LOGGER.info("【受保护原路腿的插站形状不一致，拒绝改写共用区间】 [ROAD-PROFILE-METADATA] result=rejected stations={}..{}",
                first, last);
        return new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.NO_FEASIBLE_PROFILE,
                first, last, 0, 0));
    }
}
