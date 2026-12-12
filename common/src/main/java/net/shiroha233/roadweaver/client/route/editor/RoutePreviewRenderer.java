/* 文件职责：沿手绘路线的平滑路径绘制道路宽度与桥隧分段预览。 */
package net.shiroha233.roadweaver.client.route.editor;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.List;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import net.shiroha233.roadweaver.client.route.editor.RouteLines.Color;
import net.shiroha233.roadweaver.route.PlayerRoute;
import net.shiroha233.roadweaver.route.RouteKind;
import net.shiroha233.roadweaver.route.RouteKindResolver;
import net.shiroha233.roadweaver.route.RouteSmoother;

/** 预览使用固定半宽和控制点高度，实际路幅与避障结果由施工规划决定。 */
public final class RoutePreviewRenderer {
    private static final float HALF_WIDTH = 2.0F;
    private static final float RIBBON_STEP = 2.5F;
    private static final float MARKER_HEIGHT = 3.0F;
    private static final float ALPHA = 0.75F;
    private static final Color ROAD = Color.of(RouteKind.ROAD, ALPHA);
    private static final Color BRIDGE = Color.of(RouteKind.BRIDGE, ALPHA);
    private static final Color TUNNEL = Color.of(RouteKind.TUNNEL, ALPHA);

    private static boolean enabled = true;
    private static volatile Cached cache;

    private RoutePreviewRenderer() {}

    public static boolean isEnabled() {
        return enabled;
    }

    public static void setEnabled(boolean value) {
        enabled = value;
    }

    public static void toggle() {
        enabled = !enabled;
    }

    public static void render(PoseStack poseStack, MultiBufferSource consumers, Vec3 cameraPos) {
        if (!enabled) return;
        RouteEditorSession session = RouteEditorSession.get();
        if (!session.isActive()) return;
        PlayerRoute route = session.current();
        if (route == null || !route.isDrawable()
                || poseStack == null || consumers == null || cameraPos == null) return;

        Cached cached = cachedFor(route);
        if (cached.path.size() < 2) return;

        VertexConsumer vertices = consumers.getBuffer(RenderType.lines());
        poseStack.pushPose();
        try {
            poseStack.translate(-cameraPos.x, -cameraPos.y, -cameraPos.z);
            RouteLines lines = new RouteLines(vertices, poseStack.last().pose());
            renderRibbon(lines, cached);
            renderSectionMarkers(lines, cached);
        } finally {
            poseStack.popPose();
        }
    }

    private record Cached(PlayerRoute route, List<BlockPos> path, List<RouteKind> kinds) {
        RouteKind kindAt(int index) {
            return index < kinds.size() ? kinds.get(index) : RouteKind.ROAD;
        }
    }

    /** 编辑会替换不可变路线实例，跨帧可按引用复用平滑路径和逐点类型。 */
    private static Cached cachedFor(PlayerRoute route) {
        Cached hit = cache;
        if (hit != null && hit.route == route) return hit;
        List<BlockPos> path = RouteSmoother.smooth(route, null);
        Cached fresh = new Cached(route, path, RouteKindResolver.kindsAlong(route, path));
        cache = fresh;
        return fresh;
    }

    /** 按三维弧长布置横线，段尾余量带到下一段。纯竖直段没有水平法向，跳过。 */
    private static void renderRibbon(RouteLines lines, Cached cached) {
        double acc = 0;
        for (int i = 0; i + 1 < cached.path.size(); i++) {
            BlockPos a = cached.path.get(i);
            BlockPos b = cached.path.get(i + 1);
            Color color = colorOf(cached.kindAt(i));
            double ax = a.getX() + 0.5, ay = a.getY() + 0.5, az = a.getZ() + 0.5;
            double bx = b.getX() + 0.5, by = b.getY() + 0.5, bz = b.getZ() + 0.5;
            double dx = bx - ax, dy = by - ay, dz = bz - az;
            double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (len < 1e-4) continue;
            double nx = -dz / len;
            double nz = dx / len;
            double nh = Math.sqrt(nx * nx + nz * nz);
            if (nh < 1e-4) continue;
            nx /= nh;
            nz /= nh;

            acc += len;
            while (acc >= RIBBON_STEP) {
                acc -= RIBBON_STEP;
                double t = 1.0 - acc / len;
                dashedCrossLine(lines, ax + dx * t, ay + dy * t, az + dz * t, nx, nz, color);
            }
        }
    }

    /** 只画两侧短线，中间留空以免遮住中心线。 */
    private static void dashedCrossLine(RouteLines lines, double x, double y, double z,
                                        double nx, double nz, Color color) {
        float inner = HALF_WIDTH * 0.7F;
        lines.line(x - nx * HALF_WIDTH, y, z - nz * HALF_WIDTH, x - nx * inner, y, z - nz * inner, color);
        lines.line(x + nx * inner, y, z + nz * inner, x + nx * HALF_WIDTH, y, z + nz * HALF_WIDTH, color);
    }

    /** 进入桥或隧道时上下标记，整条路线的终点仍在桥隧上时补一根向上的标记。 */
    private static void renderSectionMarkers(RouteLines lines, Cached cached) {
        RouteKind previous = null;
        for (int i = 0; i + 1 < cached.path.size(); i++) {
            RouteKind kind = cached.kindAt(i);
            if (kind != previous) {
                drawMarker(lines, cached.path.get(i), kind, true);
                previous = kind;
            }
        }
        if (!cached.kinds.isEmpty()) {
            drawMarker(lines, cached.path.getLast(), cached.kinds.getLast(), false);
        }
    }

    private static void drawMarker(RouteLines lines, BlockPos point, RouteKind kind, boolean entering) {
        if (kind != RouteKind.BRIDGE && kind != RouteKind.TUNNEL) return;
        Color color = colorOf(kind);
        double x = point.getX() + 0.5, y = point.getY() + 0.5, z = point.getZ() + 0.5;
        lines.line(x, y, z, x, y + MARKER_HEIGHT, z, color);
        if (entering) lines.line(x, y, z, x, y - MARKER_HEIGHT * 0.5, z, color);
    }

    private static Color colorOf(RouteKind kind) {
        return switch (kind) {
            case ROAD -> ROAD;
            case BRIDGE -> BRIDGE;
            case TUNNEL -> TUNNEL;
        };
    }
}
