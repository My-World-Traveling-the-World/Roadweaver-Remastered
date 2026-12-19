/* 文件职责：先裁剪屏幕线段，再按像素合并可见区间，控制遮挡检查的工作量。 */
package net.shiroha233.roadweaver.client.map.render;

import java.util.function.DoublePredicate;
import net.shiroha233.roadweaver.client.map.ui.Rect;

/** 区间参数仍相对原线段，裁剪、虚线相位和世界插值因而保持一致。 */
public final class MapLineVisibility {
    private MapLineVisibility() {}
    public record Line(int x1, int y1, int x2, int y2) {
        public int x(double t) { return (int) Math.round(x1 + ((double) x2 - x1) * t); }
        public int y(double t) { return (int) Math.round(y1 + ((double) y2 - y1) * t); }
        public double length() { return Math.hypot((double) x2 - x1, (double) y2 - y1); }
    }
    @FunctionalInterface
    public interface IntervalConsumer { void accept(double start, double end); }

    /** 无深度谓词时仅做裁剪，以一次提交绘制完整可见线段。 */
    public static void forEachVisible(Line line, Rect bounds, DoublePredicate visible, IntervalConsumer draw) {
        double dx = (double) line.x2 - line.x1, dy = (double) line.y2 - line.y1;
        double start = 0, end = 1;
        double[] p = {-dx, dx, -dy, dy};
        double[] q = {(double) line.x1 - bounds.x(), (double) bounds.right() - line.x1,
                (double) line.y1 - bounds.y(), (double) bounds.bottom() - line.y1};
        for (int i = 0; i < 4; i++) {
            if (p[i] == 0) { if (q[i] < 0) return; }
            else if (p[i] < 0) start = Math.max(start, q[i] / p[i]);
            else end = Math.min(end, q[i] / p[i]);
        }
        if (start > end) return;
        if (visible == null) { draw.accept(start, end); return; }
        int steps = Math.max(1, (int) Math.ceil(line.length() * (end - start)));
        double run = Double.NaN;
        for (int i = 0; i < steps; i++) {
            double a = start + (end - start) * i / steps;
            double b = start + (end - start) * (i + 1) / steps;
            if (visible.test((a + b) * 0.5)) {
                if (Double.isNaN(run)) run = a;
            } else if (!Double.isNaN(run)) {
                draw.accept(run, a);
                run = Double.NaN;
            }
        }
        if (!Double.isNaN(run)) draw.accept(run, end);
    }
}
