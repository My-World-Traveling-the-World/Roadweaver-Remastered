/* 文件职责：按地图缩放档位绘制世界坐标网格和比例尺。 */
package net.shiroha233.roadweaver.client.map.render;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;
import net.shiroha233.roadweaver.client.map.MapTheme;
import net.shiroha233.roadweaver.client.map.MapView;
import net.shiroha233.roadweaver.client.map.ui.Rect;

final class GridRenderer {
    private GridRenderer() {}

    static void render(RenderUtils canvas, Font font, MapView view) {
        GuiGraphics g = canvas.graphics();
        Rect bounds = canvas.bounds();
        int step = computeGridStep(bounds, view);
        // 向外取整后再投影，保证跨过世界原点时网格仍与坐标对齐。
        int startX = (int) Math.floor(view.getMinX() / step) * step;
        int endX = (int) Math.ceil(view.getMaxX() / step) * step;
        for (int wx = startX; wx <= endX; wx += step) {
            int sx = canvas.screenX(view, wx);
            if (sx >= bounds.x() && sx <= bounds.right()) {
                g.fill(sx, bounds.y(), sx + 1, bounds.bottom(), MapTheme.COLOR_GRID);
            }
        }

        int startZ = (int) Math.floor(view.getMinZ() / step) * step;
        int endZ = (int) Math.ceil(view.getMaxZ() / step) * step;
        for (int wz = startZ; wz <= endZ; wz += step) {
            int sy = canvas.screenY(view, wz);
            if (sy >= bounds.y() && sy <= bounds.bottom()) {
                g.fill(bounds.x(), sy, bounds.right(), sy + 1, MapTheme.COLOR_GRID);
            }
        }

        Component label = step % 16 == 0
                ? Component.translatable("gui.roadweaver.map.grid.scale.chunks_blocks", step / 16, step)
                : Component.translatable("gui.roadweaver.map.grid.scale.blocks", step);
        int pad = 4;
        int tx = bounds.right() - font.width(label) - pad;
        int ty = bounds.bottom() - font.lineHeight - pad;
        g.drawString(font, label, tx, ty, MapTheme.COLOR_TEXT, false);
    }

    /** 按两轴平均比例估算格距，向上取到最近的二次幂，最大为 512 个区块。 */
    private static int computeGridStep(Rect bounds, MapView view) {
        double ppb = (view.pxPerBlockX(bounds.width()) + view.pxPerBlockZ(bounds.height())) * 0.5;
        int approx = (int) Math.round(MapTheme.GRID_TARGET_PX / Math.max(0.001, ppb));
        int step = 1;
        while (step < approx && step < 8192) step *= 2;
        return step;
    }
}
