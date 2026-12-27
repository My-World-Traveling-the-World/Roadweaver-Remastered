/* 文件职责：完整纵坡无解后隔离冲突站，分别投影剩余路段的原始硬约束。 */
package net.shiroha233.roadweaver.pathlogic.profile;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import net.shiroha233.roadweaver.core.constants.GradeCap;
import net.shiroha233.roadweaver.util.TaskFailures;

/** 只在正常修坡和绕行结束后使用；每次切分至少移除一站，不再发起地形搜索。 */
public final class ProfileGapProjection {
    public record Result(int[] heights, boolean[] gaps) {}
    private record Range(int first, int end) {}

    private ProfileGapProjection() {}

    public static Result project(int[] preferred, int[] lower, int[] upper, int step, int perTwo,
            ProfileGradeWindow window, boolean[] existingGaps) {
        return project(preferred, lower, upper, step, perTwo, window, existingGaps, null, null);
    }

    public static Result project(int[] preferred, int[] lower, int[] upper, int step, int perTwo,
            ProfileGradeWindow window, boolean[] existingGaps, boolean[] wholeStepPairs, int[] localCutFloor) {
        int[] heights = preferred.clone();
        boolean[] gaps = existingGaps.clone();
        var pending = new ArrayDeque<Range>();
        for (int first = 0; first < heights.length;) {
            if (gaps[first]) { first++; continue; }
            int end = first + 1;
            while (end < heights.length && !gaps[end]) end++;
            pending.add(new Range(first, end));
            first = end;
        }
        while (!pending.isEmpty()) {
            TaskFailures.throwIfInterrupted();
            var range = pending.removeFirst();
            int first = range.first(), end = range.end();
            int[] floor = Arrays.copyOfRange(lower, first, end), roof = Arrays.copyOfRange(upper, first, end);
            // 局部整格许可绑定原来连续的三站，不能跨过已切断的站或平移到下一段。
            var pairs = wholeStepPairs == null || end - first < 3 ? null
                    : Arrays.copyOfRange(wholeStepPairs, first, end - 2);
            var slopes = new ProfileSlopeLimits(end - first, step, perTwo, pairs, slice(window, first, end));
            // 与整路求解相同，只在当前可通行段的最高合规包络低于原明挖窗口时，补到所需切深。
            int[] reachable = null;
            if (localCutFloor != null) {
                reachable = slopes.upperEnvelope(roof);
                for (int i = 0; i < floor.length; i++) {
                    if (reachable[i] < floor[i] && reachable[i] >= localCutFloor[first + i]) floor[i] = reachable[i];
                }
            }
            var profile = slopes.project(Arrays.copyOfRange(preferred, first, end), floor, roof);
            if (profile.isPresent()) {
                int[] feasible = profile.get();
                if (pairs != null) feasible = slopes.smoothApproach(feasible, floor, roof, pairs,
                        GradeCap.riseStations(GradeCap.current()));
                System.arraycopy(feasible, 0, heights, first, end - first);
                continue;
            }
            if (reachable == null) reachable = slopes.upperEnvelope(roof);
            int station = 0;
            while (station + 1 < floor.length && floor[station] <= reachable[station]) station++;
            int limiter = slopes.limitingStation(station, roof, reachable[station]);
            int gap = first + splitStation(preferred, first, end, station, limiter);
            gaps[gap] = true;
            if (first < gap) pending.addFirst(new Range(first, gap));
            if (gap + 1 < end) pending.addFirst(new Range(gap + 1, end));
        }
        return new Result(heights, gaps);
    }

    /** 优先隔离冲突区间的实际陡变，能够选择内部站时保留两端落脚点。 */
    private static int splitStation(int[] preferred, int offset, int end, int station, int limiter) {
        int first = Math.min(station, limiter), last = Math.max(station, limiter);
        int selected = (first + last) / 2;
        long largest = 1;
        for (int i = first + 1; i <= last; i++) {
            long rise = Math.abs((long) preferred[offset + i] - preferred[offset + i - 1]);
            if (rise > largest) { largest = rise; selected = i; }
        }
        if (station != limiter && end - offset > 2) selected = Math.clamp(selected, 1, end - offset - 2);
        return selected;
    }

    /** 缺口切断跨段约束，只保留完全落在本段内的原长坡边。 */
    private static ProfileGradeWindow slice(ProfileGradeWindow window, int first, int end) {
        if (window == null) return null;
        int[] originalEnds = window.endStations(), originalRises = window.maxRises();
        int[] ends = new int[end - first], rises = new int[end - first];
        Arrays.fill(ends, -1);
        for (int i = first; i < end; i++) {
            if (originalEnds[i] > i && originalEnds[i] < end) {
                ends[i - first] = originalEnds[i] - first;
                rises[i - first] = originalRises[i];
            }
        }
        return new ProfileGradeWindow(ends, rises, sliceEdges(window.extraEdges(), first, end),
                sliceEdges(window.crossingEdges(), first, end));
    }

    private static List<ProfileGradeWindow.Edge> sliceEdges(List<ProfileGradeWindow.Edge> edges, int first, int end) {
        return edges.stream().filter(edge -> edge.start() >= first && edge.end() < end)
                .map(edge -> new ProfileGradeWindow.Edge(edge.start() - first, edge.end() - first, edge.rise())).toList();
    }
}
