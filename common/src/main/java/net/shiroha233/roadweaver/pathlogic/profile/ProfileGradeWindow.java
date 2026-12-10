/* 文件职责：按实际水平站距冻结长坡窗口，桥跨与涵洞本体保留各自的接坡规则。 */
package net.shiroha233.roadweaver.pathlogic.profile;

import java.util.Arrays;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.constants.GradeCap;

/** 每站连接首个达到档位跑长的后站，整数台阶仍由相邻与隔站坡限约束。 */
public record ProfileGradeWindow(int[] endStations, int[] maxRises) {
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
    }

    @Override public int[] endStations() { return endStations.clone(); }
    @Override public int[] maxRises() { return maxRises.clone(); }

    /** 不跨越水工跨度施加地表长坡限制，避免把桥面下界变成路面下压目标。 */
    public static ProfileGradeWindow from(List<BlockPos> centers, boolean[] crossing, int[] deckFloor,
                                          GradeCap.Mode mode) {
        int n = centers.size();
        double[] distance = new double[n];
        int[] excluded = new int[n + 1];
        for (int i = 0; i < n; i++) {
            if (i > 0) {
                BlockPos previous = centers.get(i - 1), current = centers.get(i);
                distance[i] = distance[i - 1] + Math.hypot((double) current.getX() - previous.getX(),
                        (double) current.getZ() - previous.getZ());
            }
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
        return new ProfileGradeWindow(ends, rises);
    }
}
