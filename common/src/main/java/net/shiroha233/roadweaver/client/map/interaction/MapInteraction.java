/* 文件职责：复用地图点击命中规则，为同一悬停目标绘制描边与提示。 */
package net.shiroha233.roadweaver.client.map.interaction;

import net.minecraft.client.gui.Font;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.shiroha233.roadweaver.client.map.MapInputHandler;
import net.shiroha233.roadweaver.client.map.MapView;
import net.shiroha233.roadweaver.client.map.data.ClientMapNotes;
import net.shiroha233.roadweaver.client.map.render.RenderUtils;
import net.shiroha233.roadweaver.client.map.render.StructureIconRenderer;
import net.shiroha233.roadweaver.client.map.ui.Rect;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshot;

public final class MapInteraction {
    private MapInteraction() {}

    /** 仅在地图内查找可见结构。空白处和边界外仍可显示鼠标指向的世界坐标。 */
    public static BlockPos hoveredStructure(MapInputHandler input, MapSnapshot visible, double mouseX, double mouseY) {
        return input.insideMap(mouseX, mouseY) ? input.findNearestStructure(visible, mouseX, mouseY) : null;
    }

    public static void renderHoverHighlight(RenderUtils canvas, MapView view, BlockPos target) {
        if (target == null) return;
        int x = canvas.screenX(view, target);
        int y = canvas.screenY(view, target);
        StructureIconRenderer.renderOutline(canvas, x, y, 14, 0xFFFFD54F);
    }

    public static void renderHoverTooltip(RenderUtils canvas, Font font, MapSnapshot snapshot, MapView view,
                                          BlockPos target, int mouseX, int mouseY) {
        Component label;
        if (target == null) {
            Rect bounds = canvas.bounds();
            var point = view.worldAt(mouseX, mouseY, view.referenceY(), bounds.x(), bounds.y(), 0,
                    bounds.width(), bounds.height());
            label = Component.translatable("gui.roadweaver.map.coord", (int) Math.floor(point.x), (int) Math.floor(point.z));
            if (view.projection().oblique()) label = Component.literal("≈ ").append(label);
        } else {
            String alias = ClientMapNotes.getAlias(target);
            String name = alias != null ? alias : snapshot.structureName(target);
            Component coords = Component.translatable("gui.roadweaver.map.coord", target.getX(), target.getZ());
            label = name == null ? coords : Component.literal(name).append(" ").append(coords);
        }
        canvas.graphics().renderTooltip(font, label, mouseX, mouseY);
    }
}
