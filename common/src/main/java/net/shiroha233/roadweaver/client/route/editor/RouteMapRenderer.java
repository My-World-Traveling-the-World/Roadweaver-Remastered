/* 文件职责：绘制地图手绘路线、可拖动控制点和编辑工具条。 */
package net.shiroha233.roadweaver.client.route.editor;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.shiroha233.roadweaver.client.map.MapView;
import net.shiroha233.roadweaver.client.map.render.RenderUtils;
import net.shiroha233.roadweaver.client.map.ui.Rect;
import net.shiroha233.roadweaver.route.PlayerRoute;
import net.shiroha233.roadweaver.route.RouteKind;
import net.shiroha233.roadweaver.route.RoutePoint;
import net.shiroha233.roadweaver.route.RouteSmoother;

/** 控制点的屏幕位置同时用于绘制和拖动命中，曲线插值点只参与绘制。 */
public final class RouteMapRenderer {

    /** 端点句柄边长（像素）。 */
    private static final int ENDPOINT_HANDLE = 7;
    /** 中间点句柄边长（像素）。 */
    private static final int MIDPOINT_HANDLE = 5;
    /** 选中框的额外留白。 */
    private static final int SELECT_PAD = 3;
    /** 曲线绘制精度：每个控制点区间插几个点。 */
    private static final int CURVE_STEPS = 6;

    private static final int COLOR_HANDLE_FILL = 0xFFF0F0F0;
    private static final int COLOR_HANDLE_BORDER = 0xFF202020;
    private static final int COLOR_SELECTED = 0xFFFF3B30;
    private static final int COLOR_HEIGHT_LABEL = 0xFFFFEE88;
    private static final int COLOR_INDEX_LABEL = 0xFFFFFFFF;
    private static final int COLOR_CONNECT_HINT = 0x8099AABB;
    private static final int DASH_LEN = 5;
    private static final int DASH_GAP = 4;

    private RouteMapRenderer() {
    }

    /** 每个控制点按顺序返回一对屏幕坐标，保留视口外的点以维持编辑索引。 */
    public static List<Integer> render(RenderUtils canvas, RouteEditorState state, MapView view,
                                       boolean showHeights, int mouseX, int mouseY) {
        List<Integer> screenXY = new ArrayList<>();
        PlayerRoute route = state.route();
        if (route == null || route.isEmpty()) {
            return screenXY;
        }

        List<RoutePoint> pts = route.points();

        int n = pts.size();
        int[] sx = new int[n];
        int[] sy = new int[n];
        for (int i = 0; i < n; i++) {
            BlockPos p = pts.get(i).pos();
            sx[i] = canvas.screenX(view, p.getX());
            sy[i] = canvas.screenY(view, p.getZ());
            screenXY.add(sx[i]);
            screenXY.add(sy[i]);
        }
        drawSegments(canvas, pts, sx, sy, state.currentKind(), mouseX, mouseY);
        drawHandles(canvas, sx, sy, state.selectedPointIndex());
        drawLabels(canvas, pts, sx, sy, state.selectedPointIndex(), showHeights);
        drawFailedChunkMarkers(canvas, state, view);
        return screenXY;
    }

    private static void drawSegments(RenderUtils canvas, List<RoutePoint> pts, int[] sx, int[] sy,
                                     RouteKind currentKind, int mouseX, int mouseY) {
        int n = pts.size();
        // 先画虚线骨架和鼠标预览，再叠加按类型上色的曲线与切换标记。
        for (int i = 0; i + 1 < n; i++) {
            canvas.drawDashedLine(sx[i], sy[i], sx[i + 1], sy[i + 1],
                    COLOR_CONNECT_HINT, DASH_LEN, DASH_GAP);
        }
        if (canvas.bounds().contains(mouseX, mouseY)) {
            int anchorX = sx[n - 1];
            int anchorY = sy[n - 1];
            int previewColor = 0xFF000000 | currentKind.editorColor();
            canvas.drawDashedLine(anchorX, anchorY, mouseX, mouseY,
                    previewColor, DASH_LEN + 1, DASH_GAP);
        }
        for (int i = 0; i + 1 < n; i++) {
            drawSmoothSegment(canvas, sx, sy, i, pts.get(i).kind().editorColor());
        }
        for (int i = 1; i < n; i++) {
            if (pts.get(i - 1).kind() != pts.get(i).kind()) {
                canvas.fillTriangle(
                        sx[i], sy[i] - 9,
                        sx[i] - 4, sy[i] - 15,
                        sx[i] + 4, sy[i] - 15,
                        0xFFFFFFFF);
            }
        }
    }

    private static void drawHandles(RenderUtils canvas, int[] sx, int[] sy, int selectedIndex) {
        int n = sx.length;
        for (int i = 0; i < n; i++) {
            boolean endpoint = (i == 0 || i == n - 1);
            boolean selected = (i == selectedIndex);
            int size = endpoint ? ENDPOINT_HANDLE : MIDPOINT_HANDLE;
            int half = size / 2;

            if (selected) {
                canvas.drawPoint(sx[i], sy[i], size + SELECT_PAD * 2,
                        COLOR_SELECTED);
            }
            canvas.drawPoint(sx[i], sy[i], size,
                    COLOR_HANDLE_FILL);
            if (endpoint) {
                canvas.drawLine(sx[i] - half, sy[i] - half, sx[i] + half, sy[i] - half,
                        COLOR_HANDLE_BORDER);
                canvas.drawLine(sx[i] - half, sy[i] + half, sx[i] + half, sy[i] + half,
                        COLOR_HANDLE_BORDER);
            }
        }
    }

    private static void drawLabels(RenderUtils canvas, List<RoutePoint> pts, int[] sx, int[] sy,
                                   int selectedIndex, boolean showHeights) {
        int n = pts.size();
        var font = net.minecraft.client.Minecraft.getInstance().font;
        for (int i = 0; i < n; i++) {
            String idx = Integer.toString(i + 1);
            drawClampedLabel(canvas, font, idx, sx[i] - 6 - font.width(idx), sy[i] + 6,
                    COLOR_INDEX_LABEL);
        }
        if (!showHeights) return;
        for (int i = 0; i < n; i++) {
            String label = Integer.toString(pts.get(i).pos().getY());
            drawClampedLabel(canvas, font, label, sx[i] + 8, sy[i] - 4,
                    COLOR_HEIGHT_LABEL);
        }
        if (selectedIndex >= 0 && selectedIndex < n) {
            int si = selectedIndex;
            Integer terrain = sampleTerrainY(pts.get(si).pos());
            if (terrain != null) {
                int diff = pts.get(si).pos().getY() - terrain;
                String txt = (diff >= 0 ? "+" : "") + diff;
                int color = diff > 0 ? 0xFFFFAA33
                        : (diff < 0 ? 0xFF66CCFF : 0xFFAAAAAA);
                drawClampedLabel(canvas, font, txt, sx[si] + 8, sy[si] + 10,
                        color);
            }
        }
    }

    /** 只从单人存档已加载的区块读取高度，取不到时省略高度差。 */
    private static Integer sampleTerrainY(BlockPos pos) {
        try {
            var mc = net.minecraft.client.Minecraft.getInstance();
            var server = mc.getSingleplayerServer();
            if (server == null) {
                return null;
            }
            var level = server.overworld();
            if (level == null || !level.hasChunkAt(pos)) {
                return null;
            }
            return level.getHeight(
                    net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,
                    pos.getX(), pos.getZ());
        } catch (RuntimeException | LinkageError e) {
            return null;
        }
    }

    /** 标记当前路线预加载失败的区块，轮廓至少占两个像素。 */
    private static void drawFailedChunkMarkers(RenderUtils canvas, RouteEditorState state, MapView view) {
        var g = canvas.graphics();
        var bounds = canvas.bounds();
        try {
            var mc = net.minecraft.client.Minecraft.getInstance();
            var server = mc.getSingleplayerServer();
            if (server == null) {
                return;
            }
            var level = server.overworld();
            if (level == null) {
                return;
            }
            var route = state.route();
            if (route == null || route.id() == null) {
                return;
            }
            var status = net.shiroha233.roadweaver.route.RoutePreloadStatus
                    .snapshot(level, route.id());
            if (status.failedChunks().isEmpty()) {
                return;
            }
            for (var cp : status.failedChunks()) {
                int bx0 = cp.getMinBlockX();
                int bz0 = cp.getMinBlockZ();
                int bx1 = cp.getMaxBlockX();
                int bz1 = cp.getMaxBlockZ();
                int x0 = canvas.screenX(view, bx0);
                int z0 = canvas.screenY(view, bz0);
                int x1 = canvas.screenX(view, bx1);
                int z1 = canvas.screenY(view, bz1);
                if (x1 < bounds.x() || x0 > bounds.right() || z1 < bounds.y() || z0 > bounds.bottom()) {
                    continue;   // 不在视野内
                }
                g.renderOutline(x0, z0, Math.max(2, x1 - x0), Math.max(2, z1 - z0), 0xCCFF4444);
                g.fill(x0, z0, x1, z0 + 1, 0xCCFF4444);
                g.fill(x0, z1 - 1, x1, z1, 0xCCFF4444);
            }
        } catch (RuntimeException | LinkageError ignored) {
            // 世界切换期间可能已失去预加载状态。
        }
    }

    private static void drawClampedLabel(RenderUtils canvas, Font font, String text, int x, int y, int color) {
        var bounds = canvas.bounds();
        int pad = 2;
        int clampedX = Math.max(bounds.x() + pad, Math.min(bounds.right() - pad - font.width(text), x));
        int clampedY = Math.max(bounds.y() + pad, Math.min(bounds.bottom() - pad - font.lineHeight, y));
        canvas.graphics().drawString(font, text, clampedX, clampedY, color, true);
    }

    /** 首尾段以端点本身补齐四点插值所需的相邻控制点。 */
    private static void drawSmoothSegment(RenderUtils canvas, int[] sx, int[] sy, int i, int color) {
        int before = Math.max(0, i - 1);
        int after = Math.min(i + 2, sx.length - 1);
        int prevX = sx[i];
        int prevY = sy[i];
        for (int s = 1; s <= CURVE_STEPS; s++) {
            float t = (float) s / CURVE_STEPS;
            double cx = RouteSmoother.catmullRom(sx[before], sx[i], sx[i + 1], sx[after], t);
            double cy = RouteSmoother.catmullRom(sy[before], sy[i], sy[i + 1], sy[after], t);
            int ix = (int) Math.round(cx);
            int iy = (int) Math.round(cy);
            canvas.drawLine(prevX, prevY, ix, iy, color);
            prevX = ix;
            prevY = iy;
        }
    }

    /** 按画面从左到右排列。施工按钮后留出较宽的分组间距。 */
    public enum Tool {
        BUILD, NEW, DELETE, REOPEN, HUD, RETRY;

        public Rect bounds(int x, int y, int width, int height) {
            int first = x + RouteKind.values().length * (width + 4) + 12;
            int offset = this == BUILD ? 0 : ordinal() * (width + 22) + 8;
            return new Rect(first + offset, y, width + 18, height);
        }
    }

    /** 类型色块在左，施工与路线管理按钮按点击命中使用的矩形绘制。 */
    public static void renderToolbar(GuiGraphics g, RouteEditorState state,
                                     int x, int y, int width, int height) {
        RouteKind[] kinds = RouteKind.values();
        var font = net.minecraft.client.Minecraft.getInstance().font;
        for (int i = 0; i < kinds.length; i++) {
            RouteKind kind = kinds[i];
            int bx = x + i * (width + 4);
            g.fill(bx, y, bx + width, y + height, 0xE0202020);
            g.fill(bx + 2, y + 2, bx + width - 2, y + height - 2, 0xFF000000 | kind.editorColor());
            if (kind == state.currentKind()) {
                g.renderOutline(bx - 1, y - 1, width + 2, height + 2, 0xFFFFFFFF);
            }
            String label = switch (kind) {
                case ROAD -> "路";
                case BRIDGE -> "桥";
                case TUNNEL -> "隧道";
            };
            g.drawString(font, label, bx + 3, y + height + 3, 0xFFCCCCCC, true);
        }
        Rect build = Tool.BUILD.bounds(x, y, width, height);
        int bx = build.x();
        g.fill(bx, y, build.right(), build.bottom(), 0xE0244024);
        g.renderOutline(bx - 1, y - 1, width + 20, height + 2, 0xFF66FF88);
        g.drawString(font, RouteText.get("roadweaver.route.btn.build", "▶ 施工"),
                bx + 3, y + 6, 0xFF66FF88, true);
        boolean editable = state.isEditable();
        drawToolButton(g, font, Tool.NEW.bounds(x, y, width, height), "＋ 新建",
                "roadweaver.route.btn.new", 0xFF99CCFF, true);
        drawToolButton(g, font, Tool.DELETE.bounds(x, y, width, height), "✕ 删除",
                "roadweaver.route.btn.delete", 0xFFFF8888,
                state.route() != null);
        drawToolButton(g, font, Tool.REOPEN.bounds(x, y, width, height), "↺ 重新编辑",
                "roadweaver.route.btn.reopen", 0xFFFFEE88, !editable);
        boolean hudOn = isHudEnabled();
        drawToolButton(g, font, Tool.HUD.bounds(x, y, width, height),
                hudOn ? "HUD 开" : "HUD 关",
                hudOn ? "roadweaver.route.btn.hud_on" : "roadweaver.route.btn.hud_off",
                hudOn ? 0xFF66FF88 : 0xFF888888, true);
        if (retryButtonVisible()) {
            drawToolButton(g, font, Tool.RETRY.bounds(x, y, width, height), "⟳ 重试铺设",
                    "roadweaver.route.btn.retry_preload", 0xFFFFAA33, true);
        }
        var feedback = RouteEditorSession.get().submitFeedback();
        if (feedback != null) {
            int result = feedback.result();
            String msg;
            int color;
            if (feedback.pending()) {
                msg = RouteText.get("roadweaver.route.btn.submit_pending", "正在提交施工请求…");
                color = 0xFF99CCFF;
            } else if (feedback.unsupported()) {
                msg = RouteText.get("roadweaver.route.btn.submit_unsupported",
                        "施工失败：需单人游戏");
                color = 0xFFFF6666;
            } else if (result < 0) {
                msg = RouteText.get("roadweaver.route.btn.submit_failed", "施工提交失败，请重试");
                color = 0xFFFF6666;
            } else if (result == 0) {
                msg = RouteText.get("roadweaver.route.btn.submit_none",
                        "未新增施工分段，请检查控制点或重复提交");
                color = 0xFFFFAA33;
            } else {
                msg = RouteText.get("roadweaver.route.btn.submit_ok",
                        "已提交 %d 段，RoadWeaver 排队生成中", result);
                color = 0xFF66FF88;
            }
            g.drawString(font, msg, bx, y - 12, color, true);
        }
    }

    private static void drawToolButton(GuiGraphics g, Font font, Rect bounds,
                                       String fallback, String key, int color, boolean enabled) {
        int x = bounds.x();
        int y = bounds.y();
        g.fill(x, y, bounds.right(), bounds.bottom(), enabled ? 0xE0202030 : 0x80000000);
        g.renderOutline(x - 1, y - 1, bounds.width() + 2, bounds.height() + 2,
                enabled ? color : 0xFF555555);
        g.drawString(font, RouteText.get(key, fallback), x + 3, y + 6,
                enabled ? color : 0xFF777777, true);
    }

    /** 失败或中止的预加载可重试，绘制与点击使用同一条件。 */
    public static boolean retryButtonVisible() {
        try {
            var mc = net.minecraft.client.Minecraft.getInstance();
            var server = mc.getSingleplayerServer();
            if (server == null) {
                return false;
            }
            var level = server.overworld();
            if (level == null) {
                return false;
            }
            return !net.shiroha233.roadweaver.route.RoutePreloadStatus
                    .retryable(level).isEmpty();
        } catch (RuntimeException | LinkageError e) {
            return false;
        }
    }

    /** 顶部状态提示（画了几个点、当前类型、撤销深度）。 */
    public static void renderStatus(GuiGraphics g, RouteEditorState state, int x, int y) {
        var font = net.minecraft.client.Minecraft.getInstance().font;
        PlayerRoute route = state.route();
        int points = route == null ? 0 : route.pointCount();
        String text = "手绘路线：" + points + " 点 / "
                + (route == null ? 0 : route.segmentCount()) + " 段"
                + "　当前：" + switch (state.currentKind()) {
                    case ROAD -> "路";
                    case BRIDGE -> "桥";
                    case TUNNEL -> "隧道";
                }
                + "　可撤销：" + state.undoDepth();
        g.drawString(font, Component.literal(text), x, y, 0xFFE0E0E0, true);
        // ★ Ctrl 提示：不按时地图是正常地图（可拖动/缩放），按了才是编辑
        g.drawString(font, Component.literal(
                        "按住 Ctrl + 左键 = 放点/选中点 ｜ Ctrl + 滚轮 = 调高度 ｜ 不按 Ctrl 可正常拖动与缩放地图"),
                x, y + 12, 0xFF99CCFF, true);
    }

    /** 高度输入框。 */
    public static void renderHeightInput(GuiGraphics g, RouteEditorState state,
                                         int centerX, int centerY) {
        if (!state.isHeightInputOpen()) {
            return;
        }
        var font = net.minecraft.client.Minecraft.getInstance().font;
        int w = 110;
        int h = 20;
        int x = centerX - w / 2;
        int y = centerY - h / 2;
        g.fill(x - 2, y - 2, x + w + 2, y + h + 2, 0xF0101010);
        g.renderOutline(x - 2, y - 2, w + 4, h + 4, 0xFFFFFFFF);
        g.drawString(font, "高度 Y=", x + 3, y + 6, 0xFFCCCCCC, false);
        g.drawString(font, state.heightInputText() + "_", x + 50, y + 6, 0xFFFFEE88, false);
    }

    /** 世界内的编辑面板随玩家设置显示。 */
    public static void renderWorldHud(GuiGraphics g, int screenWidth, int screenHeight) {
        if (isHudEnabled()) {
            RouteWorldHud.render(g, RouteEditorSession.get());
        }
    }

    /** 开关保存到客户端配置，供地图工具条与世界内快捷键共用。 */
    public static boolean isHudEnabled() {
        var cfg = net.shiroha233.roadweaver.config.ConfigService.get();
        if (cfg == null) {
            return true;   // 配置不可用时按默认（显示）
        }
        try {
            return cfg.client().routeEditorHudEnabled();
        } catch (RuntimeException | LinkageError e) {
            return true;
        }
    }

    public static void setHudEnabled(boolean value) {
        var cfg = net.shiroha233.roadweaver.config.ConfigService.get();
        if (cfg == null) {
            return;
        }
        try {
            cfg.client().setRouteEditorHudEnabled(value);
            // 持久化到磁盘（ConfigService 已有统一的 save 路径）
            net.shiroha233.roadweaver.config.ConfigService.save();
        } catch (RuntimeException | LinkageError e) {
            // 保存失败不影响本次会话的显示效果
        }
    }

    /** 切换 HUD 显示，返回切换后的状态。 */
    public static boolean toggleHud() {
        boolean next = !isHudEnabled();
        setHudEnabled(next);
        return next;
    }

}
