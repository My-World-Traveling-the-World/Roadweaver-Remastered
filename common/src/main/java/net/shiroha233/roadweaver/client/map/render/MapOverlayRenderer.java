/* 文件职责：绘制地图上的手动连线预览、玩家朝向和头像。 */
package net.shiroha233.roadweaver.client.map.render;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.PlayerFaceRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.shiroha233.roadweaver.client.map.MapInputHandler;
import net.shiroha233.roadweaver.client.map.MapLayoutMetrics;
import net.shiroha233.roadweaver.client.map.MapState;
import net.shiroha233.roadweaver.client.map.MapTheme;
import net.shiroha233.roadweaver.client.map.MapView;
import net.shiroha233.roadweaver.client.map.ui.Rect;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshot;

public final class MapOverlayRenderer {
    private MapOverlayRenderer() {}

    public static void renderManualModePreview(RenderUtils canvas, MapSnapshot snapshot, MapView view,
                                               MapInputHandler inputHandler, MapState state,
                                               int mouseX, int mouseY, int thickness) {
        BlockPos selected = state.getSelectedA();
        if (selected == null || !view.isInViewWorld(selected.getX(), selected.getZ())) return;

        int startX = canvas.screenX(view, selected);
        int startY = canvas.screenY(view, selected);
        boolean deleting = state.isDeleteConnectionMode();
        int selectedSize = MapLayoutMetrics.pointSize(thickness) * 2 + 4;
        StructureIconRenderer.renderOutline(canvas, startX, startY, selectedSize,
                deleting ? MapTheme.COLOR_FAILED : MapTheme.COLOR_SELECTED);

        // 鼠标离开地图时保留起点框，进入结构的选取范围时把预览线吸附到结构中心。
        if (!inputHandler.insideMap(mouseX, mouseY)) return;
        int endX = mouseX;
        int endY = mouseY;
        BlockPos hover = inputHandler.findNearestStructure(snapshot, mouseX, mouseY);
        if (hover != null && view.isInViewWorld(hover.getX(), hover.getZ())) {
            endX = canvas.screenX(view, hover);
            endY = canvas.screenY(view, hover);
        }
        int color = deleting ? MapTheme.COLOR_FAILED : MapTheme.COLOR_PREVIEW_LINE;
        canvas.drawThickDashedLine(startX, startY, endX, endY, color, thickness, MapTheme.DASH_LENGTH, MapTheme.DASH_GAP);
    }

    public static void renderPlayer(RenderUtils canvas, Minecraft mc, MapInputHandler inputHandler, MapView view) {
        if (mc == null || mc.player == null) return;
        int x = view.screenX(mc.player.getX(), mc.player.getZ(), canvas.bounds().x(), 0, canvas.bounds().width());
        int y = view.screenY(mc.player.getX(), mc.player.getY(), mc.player.getZ(), canvas.bounds().y(), 0, canvas.bounds().height());
        if (!inputHandler.insideMap(x, y)) return;

        ResourceLocation skin = mc.player.getSkin().texture();
        if (skin == null) return;
        drawDirection(canvas, view, x, y, mc.player.getYRot());
        drawPlayerAvatar(canvas, skin, x, y);
    }

    /** 朝向零度指向屏幕下方。先沿四个方向偏移一像素描边，再覆盖箭头主体。 */
    private static void drawDirection(RenderUtils canvas, MapView view, int x, int y, float yaw) {
        double radians = Math.toRadians(yaw);
        double wx = -Math.sin(radians);
        double wz = Math.cos(radians);
        double dx = view.projection().u(wx, wz);
        double dy = view.projection().v(wx, 0, wz);
        double length = Math.hypot(dx, dy);
        dx /= length;
        dy /= length;
        int tipX = (int) Math.round(x + dx * MapTheme.PLAYER_DIRECTION_TIP_LEN);
        int tipY = (int) Math.round(y + dy * MapTheme.PLAYER_DIRECTION_TIP_LEN);
        double baseX = x + dx * MapTheme.PLAYER_DIRECTION_BASE_OFFSET;
        double baseY = y + dy * MapTheme.PLAYER_DIRECTION_BASE_OFFSET;
        double offsetX = -dy * MapTheme.PLAYER_DIRECTION_HALF_WIDTH;
        double offsetY = dx * MapTheme.PLAYER_DIRECTION_HALF_WIDTH;
        int ax = (int) Math.round(baseX + offsetX);
        int ay = (int) Math.round(baseY + offsetY);
        int bx = (int) Math.round(baseX - offsetX);
        int by = (int) Math.round(baseY - offsetY);
        int outline = MapTheme.COLOR_PLAYER_DIRECTION_OUTLINE;
        canvas.fillTriangle(tipX - 1, tipY, ax - 1, ay, bx - 1, by, outline);
        canvas.fillTriangle(tipX + 1, tipY, ax + 1, ay, bx + 1, by, outline);
        canvas.fillTriangle(tipX, tipY - 1, ax, ay - 1, bx, by - 1, outline);
        canvas.fillTriangle(tipX, tipY + 1, ax, ay + 1, bx, by + 1, outline);
        canvas.fillTriangle(tipX, tipY, ax, ay, bx, by, MapTheme.COLOR_PLAYER_DIRECTION);
    }

    private static void drawPlayerAvatar(RenderUtils canvas, ResourceLocation skin, int x, int y) {
        int size = MapTheme.PLAYER_AVATAR_SIZE;
        int left = x - size / 2;
        int top = y - size / 2;
        Rect bounds = canvas.bounds();
        if (left > bounds.right() || left + size < bounds.x()
                || top > bounds.bottom() || top + size < bounds.y()) return;

        GuiGraphics g = canvas.graphics();
        g.fill(left - 2, top - 2, left + size + 2, top + size + 2, MapTheme.COLOR_PLAYER_AVATAR_FRAME);
        g.fill(left - 1, top - 1, left + size + 1, top + size + 1, 0x66FFFFFF);
        PlayerFaceRenderer.draw(g, skin, left, top, size);
    }
}
