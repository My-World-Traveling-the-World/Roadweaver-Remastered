/* 文件职责：按当前地图的屏幕边界绘制线段、控制点与三角形。 */
package net.shiroha233.roadweaver.client.map.render;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.core.BlockPos;
import com.mojang.math.Axis;
import net.shiroha233.roadweaver.client.map.MapView;
import net.shiroha233.roadweaver.client.map.ui.Rect;

/** 同一绘制区域共用画布。坐标判断包含右边和下边，实际填充的末端坐标则为开区间。 */
public record RenderUtils(GuiGraphics graphics, Rect bounds) {
    public int screenX(MapView view, int blockX) {
        return view.toScreenX(blockX, bounds.x(), 0, bounds.width());
    }

    public int screenY(MapView view, int blockZ) {
        return view.toScreenY(blockZ, bounds.y(), 0, bounds.height());
    }

    /** 方块图标对齐块中心，旧俯视图保留原整数像素定位。 */
    public int screenX(MapView view, BlockPos point) {
        return view.toScreenX(point, bounds.x(), 0, bounds.width());
    }

    public int screenY(MapView view, BlockPos point) {
        return view.toScreenY(point, bounds.y(), 0, bounds.height());
    }

    public void drawLine(int x1, int y1, int x2, int y2, int color) {
        stroke(x1, y1, x2, y2, color, 0, 0);
    }

    public void drawDashedLine(int x1, int y1, int x2, int y2, int color, int dash, int gap) {
        stroke(x1, y1, x2, y2, color, Math.max(1, dash), Math.max(1, gap));
    }

    void drawThickLine(int x1, int y1, int x2, int y2, int color, int thickness) {
        drawThickDashedLine(x1, y1, x2, y2, color, thickness, 0, 0);
    }

    void drawThickDashedLine(int x1, int y1, int x2, int y2, int color, int thickness, int dash, int gap) {
        stroke(x1, y1, x2, y2, color, Math.max(1, thickness), dash, gap);
    }

    private void stroke(int x1, int y1, int x2, int y2, int color, int dash, int gap) {
        stroke(x1, y1, x2, y2, color, 1, dash, gap);
    }

    /** 每条实线提交一个旋转矩形，虚线按段提交，裁剪由本帧地图视口统一处理。 */
    private void stroke(int x1, int y1, int x2, int y2, int color, int thickness, int dash, int gap) {
        stroke(x1, y1, x2, y2, color, thickness, dash, gap, 0);
    }

    /** 裁剪或地形遮挡不会把隧道虚线重新从实段开始。 */
    void drawPhasedDashedLine(int x1, int y1, int x2, int y2, int color, int thickness, double phase) {
        stroke(x1, y1, x2, y2, color, thickness, 6, 4, phase);
    }

    private void stroke(int x1, int y1, int x2, int y2, int color, int thickness, int dash, int gap, double phase) {
        double length = Math.hypot((double) x2 - x1, (double) y2 - y1);
        if (length == 0) {
            drawPoint(x1, y1, thickness, color);
            return;
        }
        var pose = graphics.pose();
        pose.pushPose();
        try {
            pose.translate(x1, y1, 0);
            pose.mulPose(Axis.ZP.rotation((float) Math.atan2((double) y2 - y1, (double) x2 - x1)));
            int half = thickness / 2;
            int end = (int) Math.ceil(length);
            if (dash <= 0) {
                graphics.fill(0, -half, end, thickness - half, color);
            } else {
                int period = Math.max(1, dash) + Math.max(1, gap);
                for (int start = -(int) (phase % period); start < end; start += period) {
                    int left = Math.max(0, start), right = Math.min(end, start + dash);
                    if (left < right) graphics.fill(left, -half, right, thickness - half, color);
                }
            }
        } finally {
            pose.popPose();
        }
    }

    /** 以点心判断是否可见，控制点超出边界的部分由地图的裁剪区处理。 */
    public void drawPoint(int x, int y, int size, int color) {
        if (!bounds.contains(x, y)) return;
        int half = Math.max(0, size / 2);
        graphics.fill(x - half, y - half, x - half + size, y - half + size, color);
    }

    public void fillTriangle(int x1, int y1, int x2, int y2, int x3, int y3, int color) {
        // 按高度从上到下排序，共用顶点的扫描行由下半段绘制。
        if (y2 < y1) {
            int tx = x1, ty = y1;
            x1 = x2; y1 = y2;
            x2 = tx; y2 = ty;
        }
        if (y3 < y1) {
            int tx = x1, ty = y1;
            x1 = x3; y1 = y3;
            x3 = tx; y3 = ty;
        }
        if (y3 < y2) {
            int tx = x2, ty = y2;
            x2 = x3; y2 = y3;
            x3 = tx; y3 = ty;
        }
        if (y1 == y3) return;
        float slope12 = y2 != y1 ? (x2 - x1) / (float) (y2 - y1) : 0f;
        float slope13 = (x3 - x1) / (float) (y3 - y1);
        float slope23 = y3 != y2 ? (x3 - x2) / (float) (y3 - y2) : 0f;
        fillRows(y1, y2 - 1, x1, slope12, x1, slope13, color);
        // 在分界行重新按长边斜率定位，避免把上半段的浮点累加误差带到下半段。
        fillRows(y2, y3, x2, slope23, x1 + slope13 * (y2 - y1), slope13, color);
    }

    private void fillRows(int firstY, int lastY, float xA, float slopeA, float xB, float slopeB, int color) {
        for (int y = firstY; y <= lastY; y++) {
            if (y >= bounds.y() && y <= bounds.bottom()) {
                int left = Math.max(bounds.x(), Math.round(Math.min(xA, xB)));
                int right = Math.min(bounds.right(), Math.round(Math.max(xA, xB)));
                if (left <= right) graphics.fill(left, y, right + 1, y + 1, color);
            }
            xA += slopeA;
            xB += slopeB;
        }
    }
}
