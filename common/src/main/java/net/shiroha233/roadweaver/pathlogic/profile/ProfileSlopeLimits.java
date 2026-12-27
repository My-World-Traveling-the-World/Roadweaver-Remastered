/* 文件职责：联合传播相邻、隔站和长坡约束，求可行高程并追溯真实限制站。 */
package net.shiroha233.roadweaver.pathlogic.profile;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.PriorityQueue;
import net.shiroha233.roadweaver.util.TaskFailures;

/** 差分约束构成无向带权图，长坡边也参与上下界传播，允许合法填方接回固定端点。 */
public final class ProfileSlopeLimits {
    private record Edge(int station, int rise) {}
    private record Visit(int station, int height) {}
    private final List<List<Edge>> neighbors;
    private final List<ProfileGradeWindow.Edge> crossingEdges;

    public ProfileSlopeLimits(int size, int step, int perTwo, boolean[] wholeStepPairs,
                              ProfileGradeWindow gradeWindow) {
        this(uniformAdjacent(size, step, perTwo), perTwo, wholeStepPairs, gradeWindow);
    }

    /** 稀疏候选的相邻高差随真实边长变化，下标零不对应任何边。 */
    public ProfileSlopeLimits(int[] adjacentRises, ProfileGradeWindow gradeWindow) {
        this(adjacentRises, -1, null, gradeWindow);
    }

    private ProfileSlopeLimits(int[] adjacentRises, int perTwo, boolean[] wholeStepPairs,
                               ProfileGradeWindow gradeWindow) {
        int size = adjacentRises.length;
        neighbors = new ArrayList<>(size);
        for (int i = 0; i < size; i++) neighbors.add(new ArrayList<>());
        for (int i = 0; i < size; i++) {
            if (i > 0) {
                if (adjacentRises[i] < 0) throw new IllegalArgumentException("单站坡限不能为负");
                connect(i - 1, i, adjacentRises[i]);
            }
            if (i >= 2 && perTwo >= 0) {
                int rise = wholeStepPairs != null && wholeStepPairs[i - 2] ? 2 : perTwo;
                connect(i - 2, i, rise);
            }
        }
        if (gradeWindow == null) {
            crossingEdges = List.of();
            return;
        }
        crossingEdges = wholeStepPairs == null ? gradeWindow.crossingEdges() : gradeWindow.crossingEdges().stream()
                .filter(edge -> !intersectsWholeStepPermission(edge.start(), edge.end(), wholeStepPairs)).toList();
        int[] ends = gradeWindow.endStations(), rises = gradeWindow.maxRises();
        if (ends.length != size) throw new IllegalArgumentException("长坡窗口与剖面站数必须一致");
        for (int i = 0; i < size; i++) {
            int end = ends[i];
            // 已明确许可的局部整格接坡沿用原单站与隔站上限，窗口外普通长坡仍受约束。
            if (end >= 0 && !intersectsWholeStepPermission(i, end, wholeStepPairs)) {
                connect(i, end, rises[i]);
            }
        }
        for (var edge : gradeWindow.extraEdges()) {
            if (!intersectsWholeStepPermission(edge.start(), edge.end(), wholeStepPairs)) {
                connect(edge.start(), edge.end(), edge.rise());
            }
        }
    }

    /** 在单独的图中补上桥头长坡，原图仍用于判定硬约束是否有解和定位拒绝原因。 */
    private ProfileSlopeLimits(ProfileSlopeLimits required) {
        crossingEdges = List.of();
        neighbors = new ArrayList<>(required.neighbors.size());
        for (var edges : required.neighbors) neighbors.add(new ArrayList<>(edges));
        for (var edge : required.crossingEdges) connect(edge.start(), edge.end(), edge.rise());
    }

    /** 桥头长坡只用于选洞试算与偏好优化，求硬约束时仍允许短接坡。 */
    public ProfileSlopeLimits withCrossingApproaches() {
        return crossingEdges.isEmpty() ? this : new ProfileSlopeLimits(this);
    }

    private static int[] uniformAdjacent(int size, int step, int perTwo) {
        if (step < 0) throw new IllegalArgumentException("单站坡限不能为负");
        int[] adjacent = new int[size];
        Arrays.fill(adjacent, perTwo < 0 ? step : Math.min(step, perTwo));
        return adjacent;
    }

    private static boolean intersectsWholeStepPermission(int start, int end, boolean[] wholeStepPairs) {
        if (wholeStepPairs == null) return false;
        for (int pair = Math.max(0, start - 1); pair < end && pair < wholeStepPairs.length; pair++) {
            if (wholeStepPairs[pair]) return true;
        }
        return false;
    }

    private void connect(int from, int to, int rise) {
        neighbors.get(from).add(new Edge(to, rise));
        neighbors.get(to).add(new Edge(from, rise));
    }

    /** 平台内高程一致，只需检查跨出平台的相邻、隔站和长坡边。 */
    public boolean allowsPlateau(int[] profile, int start, int end, int height) {
        for (int i = start; i < end; i++) {
            for (var edge : neighbors.get(i)) {
                int other = edge.station();
                if (other >= start && other < end) continue;
                if (Math.abs((long) height - profile[other]) > edge.rise()) return false;
            }
        }
        return true;
    }

    /** 各站上界作为多源初值；不能用两趟线性夹逼近似带长坡边的最短路。 */
    public int[] upperEnvelope(int[] upper) {
        TaskFailures.throwIfInterrupted();
        int[] result = upper.clone();
        var queue = new PriorityQueue<Visit>(Comparator.comparingInt(Visit::height)
                .thenComparingInt(Visit::station));
        // 初始时只有能压低邻站的上界需要入队。其余站若被压低，会由下面的松弛重新入队。
        // 已经满足坡限的长平路由此只需扫一次边，反查限制站时也只会从实际起点出发。
        for (int i = 0; i < result.length; i++) {
            if ((i & 255) == 0) TaskFailures.throwIfInterrupted();
            if (result[i] == Integer.MAX_VALUE) continue;
            for (var edge : neighbors.get(i)) {
                if ((long) result[i] + edge.rise() >= result[edge.station()]) continue;
                queue.add(new Visit(i, result[i]));
                break;
            }
        }
        while (!queue.isEmpty()) {
            TaskFailures.throwIfInterrupted();
            var current = queue.remove();
            if (current.height() != result[current.station()]) continue;
            for (var edge : neighbors.get(current.station())) {
                int candidate = (int) Math.min(Integer.MAX_VALUE, (long) current.height() + edge.rise());
                if (candidate >= result[edge.station()]) continue;
                result[edge.station()] = candidate;
                queue.add(new Visit(edge.station(), candidate));
            }
        }
        return result;
    }

    /** 共同求解硬界与坡限，投影增加累计起伏时再消除仍可下切或上填的峰谷。 */
    public Optional<int[]> project(int[] preferred, int[] lower, int[] upper) {
        var feasible = ProfileFeasibility.project(preferred, lower, upper, this::upperEnvelope);
        if (feasible.isEmpty()) return feasible;
        int[] profile = feasible.get();
        for (var edge : crossingEdges) {
            if (Math.abs((long) profile[edge.start()] - profile[edge.end()]) <= edge.rise()) continue;
            var gentle = withCrossingApproaches();
            var candidate = ProfileFeasibility.project(profile, lower, upper, gentle::upperEnvelope);
            if (candidate.isPresent() && ProfileFeasibility.variation(candidate.get()) <= ProfileFeasibility.variation(profile)) {
                return candidate;
            }
            break;
        }
        return feasible;
    }

    /** 仅在获准接坡的连续干地内均摊起伏。区间外、桥面和锁高站固定为已求出的可行值。 */
    public int[] smoothApproach(int[] profile, int[] lower, int[] upper, boolean[] permitted, int radius) {
        int[] preferred = profile.clone(), floor = profile.clone(), roof = profile.clone();
        for (int i = 1; i + 1 < profile.length; i++) {
            if (!permitted[i - 1] || lower[i] == upper[i]) continue;
            floor[i] = lower[i];
            roof[i] = upper[i];
            long sum = profile[i];
            int count = 1;
            for (int direction = -1; direction <= 1; direction += 2) {
                for (int j = i + direction; Math.abs(j - i) <= radius; j += direction) {
                    sum += profile[j];
                    count++;
                    if (j == 0 || j == profile.length - 1 || !permitted[j - 1] || lower[j] == upper[j]) break;
                }
            }
            preferred[i] = (int) Math.round((double) sum / count);
        }
        if (Arrays.equals(preferred, profile)) return profile;
        var next = project(preferred, floor, roof).orElse(profile);
        long oldVariation = ProfileFeasibility.variation(profile), newVariation = ProfileFeasibility.variation(next);
        if (newVariation > oldVariation) return profile;
        int extraSteep = 0;
        for (int i = 2; i < profile.length; i++) {
            if (Math.abs(next[i] - next[i - 2]) > 1) extraSteep++;
            if (Math.abs(profile[i] - profile[i - 2]) > 1) extraSteep--;
        }
        return extraSteep < 0 || extraSteep == 0 && newVariation < oldVariation ? next : profile;
    }

    /** 失败时沿同一约束图反查上界来源，局部改线据此扩大到真正矛盾的区间。 */
    public int limitingStation(int station, int[] upper, int reachableMax) {
        if (upper[station] == reachableMax) return station;
        int[] seeds = new int[upper.length];
        Arrays.fill(seeds, Integer.MAX_VALUE);
        seeds[station] = 0;
        int[] distance = upperEnvelope(seeds);
        for (int i = 0; i < upper.length; i++) {
            if ((long) upper[i] + distance[i] == reachableMax) return i;
        }
        throw new IllegalStateException("坡限传播结果缺少对应上界来源");
    }
}
