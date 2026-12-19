/* 文件职责：绘制地图网格、结构和道路，按缩放档位缓存道路折线。 */
package net.shiroha233.roadweaver.client.map.render;

import it.unimi.dsi.fastutil.ints.IntArrayList;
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

    /** 屏幕会话内按不可变折线列表和实际抽样步长缓存世界坐标；平移每帧仍用当前视口。 */
    public static final class RoadPolylineCache {
        private static final int MAX_LOD_STEPS = 2;
        private List<List<BlockPos>> source;
        private final Map<Integer, int[]> lod = new LinkedHashMap<>(4, 0.75F, true);

        public void forEachVisible(List<List<BlockPos>> polylines, int step, SegmentInView inView,
                                   RoadLineConsumer consumer) {
            forEachVisible3d(polylines, step, inView,
                    (x1, y1, z1, x2, y2, z2) -> consumer.draw(x1, z1, x2, z2));
        }

        public void forEachVisible3d(List<List<BlockPos>> polylines, int step, SegmentInView inView,
                                     RoadLine3dConsumer consumer) {
            if (source != polylines) {
                // 删路、切维度、更新快照和过滤列表都可能复用同一缩放档位。
                source = polylines;
                lod.clear();
            }
            int[] segments = lod.get(step);
            if (segments == null) {
                segments = compile(polylines, step);
                if (lod.size() >= MAX_LOD_STEPS) lod.remove(lod.keySet().iterator().next());
                lod.put(step, segments);
            }
            for (int i = 0; i < segments.length; i += 6) {
                if (inView.test(segments[i], segments[i + 2], segments[i + 3], segments[i + 5])) {
                    consumer.draw(segments[i], segments[i + 1], segments[i + 2],
                            segments[i + 3], segments[i + 4], segments[i + 5]);
                }
            }
        }

        private static int[] compile(List<List<BlockPos>> polylines, int step) {
            // 每档只存整数端点，按道路和站点的原顺序抽样，末段不足步长也要保留。
            IntArrayList segments = new IntArrayList();
            for (List<BlockPos> pl : polylines) {
                if (pl == null || pl.size() < 2) continue;
                BlockPos keep = pl.getFirst();
                for (int i = 1; i < pl.size(); i++) {
                    BlockPos curr = pl.get(i);
                    if (Math.abs(curr.getX() - keep.getX()) + Math.abs(curr.getZ() - keep.getZ()) < step
                            && curr.getY() == keep.getY()) continue;
                    append(segments, keep, curr);
                    keep = curr;
                }
                BlockPos tail = pl.getLast();
                if (tail != keep) append(segments, keep, tail);
            }
            return segments.toIntArray();
        }

        private static void append(IntArrayList segments, BlockPos from, BlockPos to) {
            segments.add(from.getX());
            segments.add(from.getY());
            segments.add(from.getZ());
            segments.add(to.getX());
            segments.add(to.getY());
            segments.add(to.getZ());
        }
    }
}
