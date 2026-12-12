/* 文件职责：按同一组站点比较两种纵断面的高差、挖填量和台阶数。 */
package net.shiroha233.roadweaver.pathlogic.profile;

import java.util.Arrays;

/**
 * 五项指标均基于站点高程。坡度百分比为绝对高差除以水平距离再乘 100，
 * 仅当站距均为一格时，才可直接将相邻高差的分位值乘 100。
 * 挖填量按站点与对应地形的高度差累加，忽略路宽和列间距离。
 * 比较胜负时合并挖方与填方，共比较四项。
 */
public record ProfileMetrics(
        /** 全部相邻站绝对高差的 95 分位值（格/站）。 */
        double p95Grade,
        /** 单站最大落差（格）。 */
        int maxStep,
        /** 挖方总格数。 */
        long cut,
        /** 填方总格数。 */
        long fill,
        /** 高差超过一格的相邻站对数，仅排除两端均命中跨越掩码的站对。 */
        int steps) {

    /** 跨越掩码只影响台阶数。缺少地形数据时跳过相应站点的挖填统计。 */
    public static ProfileMetrics of(int[] profile, int[] terrain, boolean[] crossing) {
        int n = profile.length;
        if (n == 0) return new ProfileMetrics(0, 0, 0, 0, 0);
        int[] deltas = new int[Math.max(0, n - 1)];
        int maxStep = 0;
        int steps = 0;
        for (int i = 1; i < n; i++) {
            int d = Math.abs(profile[i] - profile[i - 1]);
            deltas[i - 1] = d;
            maxStep = Math.max(maxStep, d);
            boolean inCrossing = crossing != null && crossing[i] && crossing[i - 1];
            if (d > 1 && !inCrossing) steps++;
        }
        Arrays.sort(deltas);
        double p95 = deltas.length == 0 ? 0
                : deltas[Math.min(deltas.length - 1, (int) Math.floor(deltas.length * 0.95))];
        long cut = 0;
        long fill = 0;
        if (terrain != null) {
            for (int i = 0; i < n && i < terrain.length; i++) {
                int d = profile[i] - terrain[i];
                if (d > 0) fill += d;
                else if (d < 0) cut += -d;
            }
        }
        return new ProfileMetrics(p95, maxStep, cut, fill, steps);
    }

    /** 输出一行剖面指标供日志记录。 */
    public String line() {
        return "p95=" + String.format("%.2f", p95Grade)
                + " maxStep=" + maxStep
                + " cut=" + cut
                + " fill=" + fill
                + " steps=" + steps;
    }

    /**
     * 按 {@link #versus} 的口径返回胜出项数，取值为零至四。
     */
    public int betterCount(ProfileMetrics other) {
        int win = 0;
        if (p95Grade < other.p95Grade) win++;
        if (maxStep < other.maxStep) win++;
        if (cut + fill < other.cut + other.fill) win++;
        if (steps < other.steps) win++;
        return win;
    }

    /**
     * 分位高差、最大高差、挖填总量和台阶数各自取小者胜，持平项跳过。
     */
    public String versus(ProfileMetrics other) {
        int win = 0;
        int lose = 0;
        if (p95Grade < other.p95Grade) win++; else if (p95Grade > other.p95Grade) lose++;
        if (maxStep < other.maxStep) win++; else if (maxStep > other.maxStep) lose++;
        if (cut + fill < other.cut + other.fill) win++; else if (cut + fill > other.cut + other.fill) lose++;
        if (steps < other.steps) win++; else if (steps > other.steps) lose++;
        return "win=" + win + " lose=" + lose;
    }
}
