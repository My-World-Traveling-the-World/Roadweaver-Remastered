/* 文件职责：在世界中绘制手绘草稿的中心线、控制框、引线和编号。 */
package net.shiroha233.roadweaver.client.route.editor;

import com.mojang.blaze3d.vertex.PoseStack;
import java.util.Arrays;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;
import net.shiroha233.roadweaver.client.route.editor.RouteLines.Color;
import net.shiroha233.roadweaver.route.PlayerRoute;
import net.shiroha233.roadweaver.route.RouteKind;
import net.shiroha233.roadweaver.route.RoutePoint;
import net.shiroha233.roadweaver.route.RouteSmoother;
import org.joml.Matrix4f;
import org.slf4j.LoggerFactory;

public final class RouteWorldRenderer {
    private static final int CURVE_STEPS = 8;
    private static final int MAX_LABELS = 20;
    private static final float ENDPOINT_HALF = 0.22F;
    private static final float MIDPOINT_HALF = 0.15F;
    private static final float SELECT_GROW = 0.12F;
    private static final float MAX_DROP_LINE = 24.0F;
    private static final int SEA_LEVEL = 62;

    private static final Color HANDLE = new Color(0.95F, 0.95F, 0.95F, 1.0F);
    private static final Color SELECTED = new Color(1.0F, 0.23F, 0.19F, 1.0F);
    private static final Color DROP = new Color(0.6F, 0.6F, 0.6F, 0.7F);
    private static final Color LABEL = new Color(1.0F, 1.0F, 1.0F, 0.95F);
    private static final Color ROAD = Color.of(RouteKind.ROAD, 1.0F);
    private static final Color BRIDGE = Color.of(RouteKind.BRIDGE, 1.0F);
    private static final Color TUNNEL = Color.of(RouteKind.TUNNEL, 1.0F);

    /** 每条草稿共用一组控制框和直连线配色，两个渲染层使用相同的透明度。 */
    private record Tint(Color handle, Color connector) {
        Tint(float r, float g, float b) {
            this(new Color(r, g, b, 1.0F), new Color(r * 0.55F, g * 0.55F, b * 0.55F, 0.55F));
        }
    }

    private static final Tint[] ROUTE_PALETTE = {
            new Tint(0.35F, 0.85F, 1.00F),
            new Tint(1.00F, 0.45F, 0.85F),
            new Tint(1.00F, 0.90F, 0.35F),
            new Tint(0.55F, 0.70F, 1.00F),
            new Tint(1.00F, 0.65F, 0.35F),
            new Tint(0.60F, 1.00F, 0.55F),
    };

    private RouteWorldRenderer() {}

    /** 先提交地下穿透层，再提交常规深度层。当前编辑路线只在常规层显示编号和选中框。 */
    public static void render(PoseStack poseStack, MultiBufferSource consumers, Vec3 cameraPos) {
        RouteEditorSession session = RouteEditorSession.get();
        if (!session.isActive()) return;
        List<PlayerRoute> pending = session.pendingRoutes();
        if (pending.isEmpty() || poseStack == null || consumers == null || cameraPos == null) return;

        poseStack.pushPose();
        try {
            poseStack.translate(-cameraPos.x, -cameraPos.y, -cameraPos.z);
            Matrix4f matrix = poseStack.last().pose();
            PlayerRoute current = session.current();
            try {
                RouteLines through = new RouteLines(consumers.getBuffer(RouteRenderTypes.seenThroughLines()), matrix);
                renderLayer(through, pending, current, cameraPos, true);
            } catch (RuntimeException | LinkageError e) {
                LoggerFactory.getLogger("roadweaver/route-editor").warn("手绘路线穿透层渲染失败，已跳过", e);
            }
            RouteLines lines = new RouteLines(consumers.getBuffer(RenderType.lines()), matrix);
            renderLayer(lines, pending, current, cameraPos, false);
        } finally {
            poseStack.popPose();
        }
    }

    /** 地下判定只筛选直连线和曲线。两层都绘制全部控制框与引线。 */
    private static void renderLayer(RouteLines lines, List<PlayerRoute> pending, PlayerRoute current,
                                    Vec3 cameraPos, boolean through) {
        for (int i = 0; i < pending.size(); i++) {
            PlayerRoute route = pending.get(i);
            Tint tint = ROUTE_PALETTE[i % ROUTE_PALETTE.length];
            boolean editing = !through && route == current;
            int selected = editing ? RouteWorldEditor.selectedIndex() : -1;
            List<RoutePoint> points = route.points();
            drawConnectors(lines, points, tint.connector, through);
            drawCurves(lines, points, through);
            drawHandles(lines, points, editing ? HANDLE : tint.handle, selected);
            if (editing) renderPointLabels(lines, points, cameraPos);
        }
    }

    /** 只有两端都严格低于已知地表时才重复提交到穿透层。 */
    private static boolean isUnderground(BlockPos a, BlockPos b) {
        Integer ha = surfaceY(a);
        Integer hb = surfaceY(b);
        return ha != null && hb != null && a.getY() < ha && b.getY() < hb;
    }

    /** 只读取单机主世界已加载区块的高度，无法读取时由常规层绘制。 */
    private static Integer surfaceY(BlockPos pos) {
        if (pos == null) return null;
        try {
            var server = Minecraft.getInstance().getSingleplayerServer();
            if (server == null) return null;
            var level = server.overworld();
            if (level == null || !level.hasChunkAt(pos)) return null;
            return level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, pos.getX(), pos.getZ());
        } catch (RuntimeException | LinkageError e) {
            return null;
        }
    }

    private static void drawConnectors(RouteLines lines, List<RoutePoint> points, Color color, boolean through) {
        for (int i = 0; i + 1 < points.size(); i++) {
            BlockPos a = points.get(i).pos();
            BlockPos b = points.get(i + 1).pos();
            if (through && !isUnderground(a, b)) continue;
            lines.line(a.getX() + 0.5, a.getY() + 0.5, a.getZ() + 0.5,
                    b.getX() + 0.5, b.getY() + 0.5, b.getZ() + 0.5, color);
        }
    }

    /** 每个控制点区间按起点类型着色，曲线两端重复端点作为插值邻点。 */
    private static void drawCurves(RouteLines lines, List<RoutePoint> points, boolean through) {
        for (int i = 0; i + 1 < points.size(); i++) {
            BlockPos a = points.get(i).pos();
            BlockPos b = points.get(i + 1).pos();
            if (through && !isUnderground(a, b)) continue;
            BlockPos prev = i > 0 ? points.get(i - 1).pos() : a;
            BlockPos next = i + 2 < points.size() ? points.get(i + 2).pos() : b;
            Color color = switch (points.get(i).kind()) {
                case null -> ROAD;
                case ROAD -> ROAD;
                case BRIDGE -> BRIDGE;
                case TUNNEL -> TUNNEL;
            };
            double x = a.getX() + 0.5, y = a.getY() + 0.5, z = a.getZ() + 0.5;
            for (int s = 1; s <= CURVE_STEPS; s++) {
                float t = (float) s / CURVE_STEPS;
                double cx = RouteSmoother.catmullRom(prev.getX(), a.getX(), b.getX(), next.getX(), t) + 0.5;
                double cy = RouteSmoother.catmullRom(prev.getY(), a.getY(), b.getY(), next.getY(), t) + 0.5;
                double cz = RouteSmoother.catmullRom(prev.getZ(), a.getZ(), b.getZ(), next.getZ(), t) + 0.5;
                lines.line(x, y, z, cx, cy, cz, color);
                x = cx;
                y = cy;
                z = cz;
            }
        }
    }

    private static void drawHandles(RouteLines lines, List<RoutePoint> points, Color handle, int selected) {
        for (int i = 0; i < points.size(); i++) {
            BlockPos point = points.get(i).pos();
            double x = point.getX() + 0.5, y = point.getY() + 0.5, z = point.getZ() + 0.5;
            // 引线以固定海平面估算悬空高度，最长 24 格。
            float drop = Math.min(MAX_DROP_LINE, Math.max(0, point.getY() - SEA_LEVEL));
            if (drop > 0.5F) lines.line(x, y, z, x, y - drop, z, DROP);
            boolean endpoint = i == 0 || i == points.size() - 1;
            float half = (endpoint ? ENDPOINT_HALF : MIDPOINT_HALF) + (i == selected ? SELECT_GROW : 0F);
            lines.box(x, y, z, half, i == selected ? SELECTED : handle);
        }
    }

    private static void renderPointLabels(RouteLines lines, List<RoutePoint> points, Vec3 cameraPos) {
        for (int index : labelOrder(points, cameraPos)) {
            BlockPos point = points.get(index).pos();
            double x = point.getX() + 0.5;
            double y = point.getY() + 0.5 + ENDPOINT_HALF + 0.35;
            double z = point.getZ() + 0.5;
            drawNumber(lines, x, y, z, index + 1);
        }
    }

    /** 按三维距离选最近的 20 个点，等距时保留较早的点，绘制时恢复原路线顺序。 */
    private static int[] labelOrder(List<RoutePoint> points, Vec3 cameraPos) {
        int count = Math.min(MAX_LABELS, points.size());
        int[] indices = new int[count];
        if (points.size() <= MAX_LABELS) {
            for (int i = 0; i < count; i++) indices[i] = i;
            return indices;
        }
        double[] distances = new double[count];
        for (int i = 0; i < points.size(); i++) {
            BlockPos point = points.get(i).pos();
            double dx = point.getX() + 0.5 - cameraPos.x;
            double dy = point.getY() + 0.5 - cameraPos.y;
            double dz = point.getZ() + 0.5 - cameraPos.z;
            double distance = dx * dx + dy * dy + dz * dz;
            if (i >= count && distance >= distances[count - 1]) continue;
            int slot = Math.min(i, count - 1);
            while (slot > 0 && distances[slot - 1] > distance) {
                indices[slot] = indices[slot - 1];
                distances[slot] = distances[slot - 1];
                slot--;
            }
            indices[slot] = i;
            distances[slot] = distance;
        }
        Arrays.sort(indices);
        return indices;
    }

    /** 十进制低位先入数组，绘制时从高位开始。数字固定在世界坐标的 XY 平面。 */
    private static void drawNumber(RouteLines lines, double x, double y, double z, int value) {
        int[] digits = new int[5];
        int count = 0;
        do {
            digits[count++] = value % 10;
            value /= 10;
        } while (value > 0 && count < digits.length);
        double width = 0.18;
        double height = 0.30;
        double gap = 0.06;
        double startX = x - (count * (width + gap)) / 2.0;
        for (int i = 0; i < count; i++) {
            double digitX = startX + i * (width + gap);
            drawDigit(lines, digitX, y, z, digits[count - 1 - i], width, height);
        }
    }

    /**
     * 七段数字的线段位置。按上、中、下、左上、左下、右上、右下的顺序提交。
     * <pre>
     *    aaa
     *   f   b
     *    ggg
     *   e   c
     *    ddd
     * </pre>
     */
    private static void drawDigit(RouteLines lines, double x, double y, double z, int digit,
                                  double width, double height) {
        String segments = switch (digit) {
            case 0 -> "abcdef";
            case 1 -> "bc";
            case 2 -> "abdeg";
            case 3 -> "abcdg";
            case 4 -> "bcfg";
            case 5 -> "acdfg";
            case 6 -> "acdefg";
            case 7 -> "abc";
            case 8 -> "abcdefg";
            case 9 -> "abcdfg";
            default -> "";
        };
        double left = x - width / 2.0;
        double right = x + width / 2.0;
        double top = y + height / 2.0;
        double bottom = y - height / 2.0;
        if (segments.indexOf('a') >= 0) lines.line(left, top, z, right, top, z, LABEL);
        if (segments.indexOf('g') >= 0) lines.line(left, y, z, right, y, z, LABEL);
        if (segments.indexOf('d') >= 0) lines.line(left, bottom, z, right, bottom, z, LABEL);
        if (segments.indexOf('f') >= 0) lines.line(left, y, z, left, top, z, LABEL);
        if (segments.indexOf('e') >= 0) lines.line(left, bottom, z, left, y, z, LABEL);
        if (segments.indexOf('b') >= 0) lines.line(right, y, z, right, top, z, LABEL);
        if (segments.indexOf('c') >= 0) lines.line(right, bottom, z, right, y, z, LABEL);
    }

    public static void onEnterEditMode() {
        RouteWorldEditor.reset();
    }

    public static void onExitEditMode() {
        RouteWorldEditor.reset();
    }

    public static boolean isEditing() {
        return RouteEditorSession.get().isActive();
    }

    public static Vec3 cameraPos() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.gameRenderer == null) return null;
        return mc.gameRenderer.getMainCamera().getPosition();
    }
}
