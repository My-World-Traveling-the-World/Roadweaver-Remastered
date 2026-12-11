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
        if (gradeWindow == null) return;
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

    /** 各站上界作为多源初值；不能用两趟线性夹逼近似带长坡边的最短路。 */
    public int[] upperEnvelope(int[] upper) {
        TaskFailures.throwIfInterrupted();
        int[] result = upper.clone();
        var queue = new PriorityQueue<Visit>(Comparator.comparingInt(Visit::height)
                .thenComparingInt(Visit::station));
        for (int i = 0; i < result.length; i++) {
            if (result[i] != Integer.MAX_VALUE) queue.add(new Visit(i, result[i]));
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
        return ProfileFeasibility.project(preferred, lower, upper, this::upperEnvelope);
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
