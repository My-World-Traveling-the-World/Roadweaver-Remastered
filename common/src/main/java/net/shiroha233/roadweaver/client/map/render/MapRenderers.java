/* 文件职责：绘制地图网格、结构和道路，按缩放档位缓存道路折线。 */
package net.shiroha233.roadweaver.client.map.render;

import java.util.ArrayList;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Consumer;
import net.minecraft.world.phys.Vec3;
import net.shiroha233.roadweaver.map.snapshot.MapRoadSurface;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshotPatch.RoadPolylinePatch;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.gui.Font;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.client.map.MapTheme;
import net.shiroha233.roadweaver.client.map.MapView;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshot;

public final class MapRenderers {
    private MapRenderers() {}

    public interface SegmentInView { boolean test(int x1, int z1, int x2, int z2); }

    public static void renderGrid(RenderUtils canvas, Font font, MapView view) {
        GridRenderer.render(canvas, font, view);
    }

    public static void renderStructures(RenderUtils canvas, Font font, MapView view, MapSnapshot snapshot,
                                        int pointSize) {
        int size = Math.max(MapTheme.STRUCTURE_MARKER_SIZE, pointSize) + 2;
        for (BlockPos point : snapshot.structures()) {
            if (!view.isInViewWorld(point.getX(), point.getZ())) continue;
            int x = canvas.screenX(view, point);
            int y = canvas.screenY(view, point);
            StructureIconRenderer.render(canvas, font, snapshot.structureName(point), x, y, size);
        }
    }

    /** 连接线的两个端点都可能在屏幕外，先按整段的世界坐标范围判断可见性。 */
    public static void renderConnections(RenderUtils canvas, MapView view, List<StructureConnection> connections,
                                         int thickness) {
        for (StructureConnection connection : connections) {
            BlockPos from = connection.from();
            BlockPos to = connection.to();
            if (!view.segmentInViewWorld(from.getX(), from.getZ(), to.getX(), to.getZ())) continue;
            int x1 = canvas.screenX(view, from);
            int y1 = canvas.screenY(view, from);
            int x2 = canvas.screenX(view, to);
            int y2 = canvas.screenY(view, to);
            switch (connection.status()) {
                case PLANNED -> canvas.drawThickLine(x1, y1, x2, y2, MapTheme.COLOR_PLANNED, thickness);
                case GENERATING -> canvas.drawThickDashedLine(x1, y1, x2, y2, MapTheme.COLOR_GENERATING,
                        thickness, MapTheme.DASH_LENGTH, MapTheme.DASH_GAP);
                case COMPLETED -> canvas.drawThickLine(x1, y1, x2, y2, MapTheme.COLOR_COMPLETED, thickness);
                case PROTECTED_GAP -> canvas.drawThickDashedLine(x1, y1, x2, y2, MapTheme.COLOR_FAILED,
                        thickness, 6, 4);
                case FAILED -> canvas.drawThickLine(x1, y1, x2, y2, MapTheme.COLOR_FAILED, thickness);
            }
        }
    }

    public static void renderRoadPolylines(RenderUtils canvas, MapView view, RoadPolylineCache cache,
                                           List<List<BlockPos>> polylines, int thickness) {
        // 以横向约 16 像素为抽样间距，远景时步长最多为 160 格。
        float scale = (float) view.pxPerBlockX(canvas.bounds().width());
        int step = Math.max(1, Math.round(16 / Math.max(0.1f, scale)));
        cache.forEachVisible3d(polylines, step, view::segmentInViewWorld, (x1, y1, z1, x2, y2, z2) -> {
            double offset = view.projection().oblique() ? 0.5 : 0;
            int sx1 = view.screenX(x1 + offset, z1 + offset, canvas.bounds().x(), 0, canvas.bounds().width());
            int sy1 = view.screenY(x1 + offset, y1, z1 + offset, canvas.bounds().y(), 0, canvas.bounds().height());
            int sx2 = view.screenX(x2 + offset, z2 + offset, canvas.bounds().x(), 0, canvas.bounds().width());
            int sy2 = view.screenY(x2 + offset, y2, z2 + offset, canvas.bounds().y(), 0, canvas.bounds().height());
            canvas.drawThickLine(sx1, sy1, sx2, sy2, MapTheme.COLOR_COMPLETED, thickness);
        });
    }

    @FunctionalInterface
    public interface RoadLineConsumer {
        void draw(int x1, int z1, int x2, int z2);
    }

    @FunctionalInterface
    public interface RoadLine3dConsumer {
        void draw(int x1, int y1, int z1, int x2, int y2, int z2);
    }

    /** 端点以计划脚面高度缓存，线型边界在相邻站中点拆开，单站桥隧也有可见线段。 */
    public record RoadLine(Vec3 from, Vec3 to, MapRoadSurface.Kind kind) {}

    /** 平移不重采样，缩放最多缓存两档；高度和线型转折两侧都保留。 */
    public static final class RoadPolylineCache {
        private Object source;
        private final Map<Integer, List<RoadLine>> lod = new LinkedHashMap<>(4, 0.75F, true);

        public void forEachVisible(List<List<BlockPos>> lines, int step, SegmentInView inView, RoadLineConsumer draw) {
            forEachVisible3d(lines, step, inView, (x1, y1, z1, x2, y2, z2) -> draw.draw(x1, z1, x2, z2));
        }

        public void forEachVisible3d(List<List<BlockPos>> lines, int step, SegmentInView inView, RoadLine3dConsumer draw) {
            visit(lines, step, inView, Function.identity(), (line, i) -> MapRoadSurface.ROAD, line ->
                    draw.draw((int) line.from.x, (int) line.from.y, (int) line.from.z,
                            (int) line.to.x, (int) line.to.y, (int) line.to.z));
        }

        public void forEachSurface(List<RoadPolylinePatch> roads, int step, SegmentInView inView, Consumer<RoadLine> draw) {
            visit(roads, step, inView, RoadPolylinePatch::points, RoadPolylinePatch::surface, draw);
        }

        private <T> void visit(List<T> lines, int step, SegmentInView inView,
                Function<T, List<BlockPos>> points, BiFunction<T, Integer, MapRoadSurface> surface,
                Consumer<RoadLine> draw) {
            if (source != lines) { source = lines; lod.clear(); }
            var segments = lod.get(step);
            if (segments == null) {
                segments = compile(lines, step, points, surface);
                if (lod.size() >= 2) lod.remove(lod.keySet().iterator().next());
                lod.put(step, segments);
            }
            for (var line : segments) {
                if (inView.test((int) line.from.x, (int) line.from.z, (int) line.to.x, (int) line.to.z)) draw.accept(line);
            }
        }

        private static <T> List<RoadLine> compile(List<T> lines, int step, Function<T, List<BlockPos>> points,
                BiFunction<T, Integer, MapRoadSurface> surface) {
            var result = new ArrayList<RoadLine>();
            for (T line : lines) {
                var pl = points.apply(line);
                if (pl == null || pl.size() < 2) continue;
                int keep = 0;
                for (int i = 1; i < pl.size(); i++) {
                    var a = pl.get(keep);
                    var b = pl.get(i);
                    var sa = surface.apply(line, keep);
                    var sb = surface.apply(line, i);
                    boolean sameHeight = a.getY() == b.getY() && sa.halfOffset() == sb.halfOffset();
                    boolean sameNext = i + 1 < pl.size() && surface.apply(line, i + 1) == sb
                            && pl.get(i + 1).getY() == b.getY();
                    if (i + 1 < pl.size() && sameHeight && sa == sb && sameNext
                            && Math.abs((long) b.getX() - a.getX()) + Math.abs((long) b.getZ() - a.getZ()) < step) continue;
                    Vec3 from = point(a, sa), to = point(b, sb);
                    if (sa.kind() == sb.kind()) result.add(new RoadLine(from, to, sa.kind()));
                    else {
                        Vec3 middle = from.lerp(to, 0.5);
                        result.add(new RoadLine(from, middle, sa.kind()));
                        result.add(new RoadLine(middle, to, sb.kind()));
                    }
                    keep = i;
                }
            }
            return List.copyOf(result);
        }

        private static Vec3 point(BlockPos point, MapRoadSurface surface) {
            return new Vec3(point.getX(), point.getY() + surface.offset(), point.getZ());
        }
    }
}
