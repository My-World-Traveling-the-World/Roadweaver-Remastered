/* 文件职责：汇总世界内的手绘状态、施工进度和按键提示并绘制面板。 */
package net.shiroha233.roadweaver.client.route.editor;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.route.PlayerRoute;

/** 先收集本帧可见的行，再按实际行数确定背景高度。 */
final class RouteWorldHud {
    private static final int LINE = 11;
    private static final int PANEL_W = 178;

    private RouteWorldHud() {
    }

    private record Line(String text, int color) {}

    static void render(GuiGraphics g, RouteEditorSession session) {
        var route = session.current();
        List<Line> lines = new ArrayList<>();
        addStatus(lines, session, route);
        addProgress(lines, session, route);
        addControls(lines);

        var font = net.minecraft.client.Minecraft.getInstance().font;
        int x = 8;
        int line = 8;
        int top = line - 3;
        int bottom = line + lines.size() * LINE + 2;
        g.fill(x - 4, top, x - 4 + PANEL_W, bottom, 0xB0101010);
        g.renderOutline(x - 4, top, PANEL_W, bottom - top, 0x60FFFFFF);
        for (Line row : lines) {
            if (!row.text().isEmpty()) {
                g.drawString(font, row.text(), x, line, row.color(), true);
            }
            line += LINE;
        }
    }

    private static void addStatus(List<Line> lines, RouteEditorSession session, PlayerRoute route) {
        String kindLabel = switch (session.currentKind()) {
            case ROAD -> "路";
            case BRIDGE -> "桥";
            case TUNNEL -> "隧道";
        };
        int points = route == null ? 0 : route.pointCount();
        lines.add(new Line(RouteText.get("roadweaver.route.hud.title", "手绘路线编辑"), 0xFFFFEE88));
        lines.add(new Line(RouteText.get("roadweaver.route.hud.points", "点数") + " " + points
                + "   " + RouteText.get("roadweaver.route.hud.kind_label", "类型")
                + " [" + kindLabel + "]", 0xFFCCCCCC));

        int sel = session.selectedPointIndex();
        if (route != null && sel >= 0 && sel < route.pointCount()) {
            BlockPos sp = route.point(sel).pos();
            lines.add(new Line(RouteText.get("roadweaver.route.hud.selected", "选中") + " [" + (sel + 1) + "]", 0xFFFFFFFF));
            lines.add(new Line("  (" + sp.getX() + ", " + sp.getY() + ", " + sp.getZ() + ")", 0xFFFFFFFF));
        } else {
            lines.add(new Line(RouteText.get("roadweaver.route.hud.no_selection", "（未选中点）"), 0xFF888888));
        }

        int pending = session.pendingRoutes().size();
        lines.add(new Line(RouteText.get("roadweaver.route.hud.pending", "未施工") + " " + pending
                + " " + RouteText.get("roadweaver.route.hud.routes_unit", "条"), 0xFFCCCCCC));

        int submits = route == null ? 0 : session.submitCount(route);
        if (submits > 0) {
            lines.add(new Line(RouteText.get("roadweaver.route.hud.submit_count", "本条已提交") + " "
                    + submits + " " + RouteText.get("roadweaver.route.hud.times_unit", "次"), 0xFFFFEE88));
        }

        var lastSub = session.lastSubmitted();
        if (lastSub != null && points == 0) {
            lines.add(new Line(RouteText.get("roadweaver.route.hud.last_submitted", "最近提交")
                    + ": " + lastSub.segments() + " "
                    + RouteText.get("roadweaver.route.hud.segments_unit", "段")
                    + " (" + lastSub.points() + " "
                    + RouteText.get("roadweaver.route.hud.points_unit", "点") + ")", 0xFF66FF88));
        }
    }

    private static void addProgress(List<Line> lines, RouteEditorSession session, PlayerRoute route) {
        var srvLevel = session.serverLevelOrNull();
        var progress = (route == null || srvLevel == null)
                ? net.shiroha233.roadweaver.route.RouteBuildProgress.Snapshot.EMPTY
                : net.shiroha233.roadweaver.route.RouteBuildProgress
                        .cachedSnapshot(srvLevel, route.id());
        if (progress.total() > 0) {
            lines.add(new Line(progress.describe(), progress.isDone() ? 0xFF66FF88
                    : (progress.failed() > 0 ? 0xFFFFAA33 : 0xFFFFEE88)));
        }

        if (session.isSaveFailed()) {
            lines.add(new Line(RouteText.get("roadweaver.route.hud.save_failed",
                    "⚠ 保存失败，正在重试（请检查磁盘空间 / 文件是否被占用）"), 0xFFFF6666));
        }

        if (route != null && srvLevel != null) {
            if (net.shiroha233.roadweaver.route.PlayerRoutePriority.isActive(srvLevel)) {
                int n = net.shiroha233.roadweaver.route.PlayerRoutePriority
                        .activeCount(srvLevel);
                boolean over = net.shiroha233.roadweaver.route.PlayerRoutePriority
                        .isOverHardLimit(srvLevel);
                if (over) {
                    lines.add(new Line(RouteText.get("roadweaver.route.hud.priority_over",
                            "已恢复后台规划（优先时段已结束）"), 0xFFFFAA33));
                } else {
                    lines.add(new Line(RouteText.get("roadweaver.route.hud.priority_active",
                            "优先施工中") + "（" + RouteText.get("roadweaver.route.hud.priority_left",
                            "剩余") + " " + n + " " + RouteText.get("roadweaver.route.hud.segments_unit", "段") + "）", 0xFF66FF88));
                }
            }
            var preload = net.shiroha233.roadweaver.route.RoutePreloadStatus
                    .snapshot(srvLevel, route.id());
            if (preload.total() > 0) {
                String bar = progressBar(preload.ratio(), 14);
                lines.add(new Line(RouteText.get("roadweaver.route.hud.preload", "预加载区块") + " "
                        + preload.processed() + "/" + preload.total() + " " + bar, preload.active() ? 0xFF99CCFF : 0xFF66FF88));
                if (preload.hasUnexplored() && preload.active()) {
                    lines.add(new Line("⚠ " + RouteText.get("roadweaver.route.hud.unexplored",
                            "含未探索区域，正在生成地形，会比较慢"), 0xFFFFAA33));
                }
                if (preload.failed() > 0) {
                    lines.add(new Line(RouteText.get("roadweaver.route.hud.preload_failed", "失败") + " "
                            + preload.failed() + " " + RouteText.get("roadweaver.route.hud.chunks_unit", "区块")
                            + RouteText.get("roadweaver.route.hud.retry_hint", "（已转后台回填，可走过去补）"), 0xFFFF8888));
                }
                if (preload.active()) {
                    lines.add(new Line(indent(keyName(RouteKeys.ABORT_PRELOAD),
                            RouteText.get("roadweaver.route.hud.abort", "中止预加载")), 0xFFFFAA33));
                }
            }
        }
    }

    /** 每帧从当前绑定取键名，支持玩家在设置中改键。 */
    private static void addControls(List<Line> lines) {
        if (!RouteKeys.isInitialized()) {
            lines.add(new Line(RouteText.get("roadweaver.route.hud.keys_missing",
                    "⚠ 当前平台未注册手绘路线按键，世界内编辑不可用"), 0xFFFF8888));
        } else {
            lines.add(new Line("", 0xFF888888));
            lines.add(new Line(RouteText.get("roadweaver.route.hud.controls", "— 操作 —"), 0xFF99CCFF));
            lines.add(new Line(indent(keyName(RouteKeys.EDIT_MODIFIER),
                    RouteText.get("roadweaver.route.hud.help", "按住才能编辑")), 0xFFBBBBBB));
            lines.add(new Line(indent(keyName(RouteKeys.SPEED_BOOST) + "+滚轮",
                    RouteText.get("roadweaver.route.hud.height", "调高")), 0xFFBBBBBB));
            lines.add(new Line(indent(RouteText.get("roadweaver.route.hud.move_keys", "方向键"),
                    RouteText.get("roadweaver.route.hud.move", "挪位")), 0xFFBBBBBB));
            lines.add(new Line(indent(keyName(RouteKeys.CYCLE_KIND),
                    RouteText.get("roadweaver.route.hud.kind", "换类型")), 0xFFBBBBBB));
            lines.add(new Line(indent(keyName(RouteKeys.INSERT_POINT),
                    RouteText.get("roadweaver.route.hud.insert", "插点")), 0xFFBBBBBB));
            lines.add(new Line(indent(keyName(RouteKeys.DELETE_POINT),
                    RouteText.get("roadweaver.route.hud.delete", "删点")), 0xFFBBBBBB));
            lines.add(new Line(indent(keyName(RouteKeys.TOGGLE_PREVIEW),
                    RouteText.get("roadweaver.route.hud.preview_noc", "预览")), 0xFFBBBBBB));
            lines.add(new Line(indent(keyName(RouteKeys.TOGGLE_HUD),
                    RouteText.get("roadweaver.route.hud.hide_hud", "收起本面板")), 0xFF888888));
            lines.add(new Line(indent(keyName(RouteKeys.EDIT_MODIFIER) + "+"
                            + keyName(RouteKeys.ABORT_PRELOAD),
                    RouteText.get("roadweaver.route.hud.abort", "中止预加载")), 0xFF888888));
            lines.add(new Line(indent("J", RouteText.get("roadweaver.route.hud.exit", "退出")), 0xFFBBBBBB));

            boolean previewOn = RoutePreviewRenderer.isEnabled();
            lines.add(new Line(RouteText.get(previewOn
                    ? "roadweaver.route.hud.preview_on" : "roadweaver.route.hud.preview_off",
                    previewOn ? "施工预览：开" : "施工预览：关"), previewOn ? 0xFF66FF88 : 0xFF888888));

            lines.add(new Line(RouteText.get("roadweaver.route.hud.build_at_map", "去地图界面施工"), 0xFF66FF88));
        }
    }

    private static String keyName(net.minecraft.client.KeyMapping mapping) {
        if (mapping == null) {
            return "?";
        }
        try {
            return mapping.getTranslatedKeyMessage().getString();
        } catch (RuntimeException e) {
            return "?";
        }
    }

    private static String progressBar(float ratio, int width) {
        int n = Math.max(0, Math.min(width, Math.round(ratio * width)));
        StringBuilder sb = new StringBuilder(width + 2);
        sb.append('[');
        for (int i = 0; i < width; i++) {
            sb.append(i < n ? '█' : '░');
        }
        sb.append(']');
        return sb.toString();
    }

    /** 短键名补空格到十个字符，长键名完整显示。 */
    private static String indent(String key, String desc) {
        StringBuilder sb = new StringBuilder("  ");
        sb.append(key);
        int pad = 10 - key.length();
        for (int i = 0; i < pad; i++) {
            sb.append(' ');
        }
        sb.append(desc);
        return sb.toString();
    }
}
