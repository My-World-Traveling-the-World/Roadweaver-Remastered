/* 文件职责：按实际水平站距冻结长坡窗口，桥跨与涵洞本体保留各自的接坡规则。 */
package net.shiroha233.roadweaver.pathlogic.profile;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.constants.GradeCap;

/** 按真实里程约束采样站高差，单位施工站的双向括点同时覆盖固定窗的边内峰谷。 */
public record ProfileGradeWindow(int[] endStations, int[] maxRises, List<Edge> extraEdges) {
    /** 附加约束按站号递增存储，高差为双向允许值。 */
    public record Edge(int start, int end, int rise) {}

    /** 旧快照和冻结参照保留已记录的两组数组，不推测当时未记录的几何。 */
    public ProfileGradeWindow(int[] endStations, int[] maxRises) {
        this(endStations, maxRises, List.of());
    }

    public ProfileGradeWindow {
        if (endStations.length != maxRises.length) throw new IllegalArgumentException("长坡窗口站数必须一致");
        endStations = endStations.clone();
        maxRises = maxRises.clone();
        for (int i = 0; i < endStations.length; i++) {
            int end = endStations[i];
            if (end != -1 && (end <= i || end >= endStations.length || maxRises[i] < 0)) {
                throw new IllegalArgumentException("长坡窗口必须连接后站且高差非负");
            }
        }
        // 旧 JSON 没有附加边字段，重开时仍按原先保存的窗口重放。
        extraEdges = extraEdges == null ? List.of() : List.copyOf(extraEdges);
        for (var edge : extraEdges) {
            if (edge.start() < 0 || edge.end() <= edge.start() || edge.end() >= endStations.length
                    || edge.rise() < 0) {
                throw new IllegalArgumentException("附加长坡窗口必须连接有效后站且高差非负");
            }
        }
    }

    @Override public int[] endStations() { return endStations.clone(); }
    @Override public int[] maxRises() { return maxRises.clone(); }

    /** 不跨越水工跨度施加地表长坡限制，避免把桥面下界变成路面下压目标。 */
    public static ProfileGradeWindow from(List<BlockPos> centers, boolean[] crossing, int[] deckFloor,
                                          GradeCap.Mode mode) {
        int n = centers.size();
        double[] distance = new double[n];
        for (int i = 0; i < n; i++) {
            if (i > 0) {
                BlockPos previous = centers.get(i - 1), current = centers.get(i);
                distance[i] = distance[i - 1] + Math.hypot((double) current.getX() - previous.getX(),
                        (double) current.getZ() - previous.getZ());
            }
        }
        return fromDistances(distance, crossing, deckFloor, mode);
    }

    /**
     * 按递增累计里程冻结约束。单位施工站通过双向括点约束连续窗口。
     * 超过档位窗长的稀疏边按两采样端距离折算，补齐施工站后再约束边内窗口。
     */
    public static ProfileGradeWindow fromDistances(double[] distance, boolean[] crossing, int[] deckFloor,
                                                   GradeCap.Mode mode) {
        int n = distance.length;
        int[] excluded = new int[n + 1];
        for (int i = 0; i < n; i++) {
            boolean structure = crossing != null && crossing[i]
                    || deckFloor != null && deckFloor[i] != Integer.MIN_VALUE;
            excluded[i + 1] = excluded[i] + (structure ? 1 : 0);
        }
        int[] ends = new int[n], rises = new int[n];
        Arrays.fill(ends, -1);
        double run = GradeCap.riseStations(mode) * GradeCap.stationSpacing(mode);
        int end = 0;
        for (int start = 0; start < n; start++) {
            end = Math.max(end, start + 1);
            while (end < n && distance[end] - distance[start] + 1e-9 < run) end++;
            if (end == n || excluded[end + 1] != excluded[start]) continue;
            ends[start] = end;
            rises[start] = GradeCap.maxRise(distance[end] - distance[start], mode);
        }
        var extra = new LinkedHashSet<Edge>();
        for (int start = 0; start < n; start++) {
            end = ends[start];
            if (end > start + 1 && distance[end] - distance[start] > run + 1e-9
                    && distance[end] - distance[end - 1] <= run + 1e-9) {
                addExtra(extra, ends, start, end - 1, GradeCap.riseBlocks(mode));
            }
        }
        // 固定窗的另一端也可能落在边内，反向括点覆盖非均匀站距与回落后的峰顶。
        int start = 0;
        for (end = 1; end < n; end++) {
            while (start + 1 < end && distance[end] - distance[start + 1] + 1e-9 >= run) start++;
            double length = distance[end] - distance[start];
            if (length + 1e-9 < run || excluded[end + 1] != excluded[start]) continue;
            addExtra(extra, ends, start, end, GradeCap.maxRise(length, mode));
            if (start + 1 < end && length > run + 1e-9
                    && distance[start + 1] - distance[start] <= run + 1e-9) {
                addExtra(extra, ends, start + 1, end, GradeCap.riseBlocks(mode));
            }
        }
        return new ProfileGradeWindow(ends, rises, List.copyOf(extra));
    }

    private static void addExtra(LinkedHashSet<Edge> extra, int[] ends, int start, int end, int rise) {
        if (ends[start] != end) extra.add(new Edge(start, end, rise));
    }
}
