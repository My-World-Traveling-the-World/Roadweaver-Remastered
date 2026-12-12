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
            int x = canvas.screenX(view, point.getX());
            int y = canvas.screenY(view, point.getZ());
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
            int x1 = canvas.screenX(view, from.getX());
            int y1 = canvas.screenY(view, from.getZ());
            int x2 = canvas.screenX(view, to.getX());
            int y2 = canvas.screenY(view, to.getZ());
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
        cache.forEachVisible(polylines, step, view::segmentInViewWorld, (x1, z1, x2, z2) ->
                canvas.drawThickLine(canvas.screenX(view, x1), canvas.screenY(view, z1),
                        canvas.screenX(view, x2), canvas.screenY(view, z2), MapTheme.COLOR_COMPLETED, thickness));
    }

    @FunctionalInterface
    public interface RoadLineConsumer {
        void draw(int x1, int z1, int x2, int z2);
    }

    /** 屏幕会话内按不可变折线列表和实际抽样步长缓存世界坐标；平移每帧仍用当前视口。 */
    public static final class RoadPolylineCache {
        private static final int MAX_LOD_STEPS = 2;
        private List<List<BlockPos>> source;
        private final Map<Integer, int[]> lod = new LinkedHashMap<>(4, 0.75F, true);

        public void forEachVisible(List<List<BlockPos>> polylines, int step, SegmentInView inView,
                                   RoadLineConsumer consumer) {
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
            for (int i = 0; i < segments.length; i += 4) {
                int x1 = segments[i], z1 = segments[i + 1], x2 = segments[i + 2], z2 = segments[i + 3];
                if (inView.test(x1, z1, x2, z2)) consumer.draw(x1, z1, x2, z2);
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
                    if (Math.abs(curr.getX() - keep.getX()) + Math.abs(curr.getZ() - keep.getZ()) < step) continue;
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
            segments.add(from.getZ());
            segments.add(to.getX());
            segments.add(to.getZ());
        }
    }
}
