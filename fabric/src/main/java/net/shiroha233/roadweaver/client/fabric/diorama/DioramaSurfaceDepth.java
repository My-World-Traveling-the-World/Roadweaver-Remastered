/* 文件职责：按上一帧道路的实际像素范围读取 Diorama 表面深度。 */
package net.shiroha233.roadweaver.client.fabric.diorama;

import dev.diorama.Projection;
import dev.diorama.bake.SurfaceArea;
import dev.diorama.bake.TileKey;
import dev.diorama.render.MapLevel;
import java.util.HashMap;
import java.util.Map;

/** 查询合并到瓦片，底图在线程池处理表面；本屏幕只保留前后两帧的范围及只读引用。 */
final class DioramaSurfaceDepth {
    private final Map<Long, Bounds> requested = new HashMap<>();
    private final Map<Long, SurfaceArea> ready = new HashMap<>();

    void beginFrame(MapLevel map) {
        beginFrame((x0, y0, x1, y1) -> map.surfaces(TileKey.SURFACE, x0, y0, x1, y1));
    }

    @FunctionalInterface
    interface SurfaceReader { SurfaceArea read(int x0, int y0, int x1, int y1); }

    void beginFrame(SurfaceReader reader) {
        ready.clear();
        for (var entry : requested.entrySet()) {
            Bounds b = entry.getValue();
            ready.put(entry.getKey(), reader.read(b.minX, b.minY, b.maxX + 1, b.maxY + 1));
        }
        requested.clear();
    }

    double near(double u, double v) {
        int x = (int) Math.floor(u * Projection.PIXELS_PER_UNIT);
        int y = (int) Math.floor(v * Projection.PIXELS_PER_UNIT);
        long key = key(x, y);
        Bounds bounds = requested.get(key);
        if (bounds == null) requested.put(key, new Bounds(x, y));
        else bounds.include(x, y);
        SurfaceArea area = ready.get(key);
        return area == null ? Double.NaN : area.near(x, y);
    }

    void reset() {
        requested.clear();
        ready.clear();
    }

    private static long key(int x, int y) {
        int tx = Math.floorDiv(x, Projection.TILE_PIXELS), ty = Math.floorDiv(y, Projection.TILE_PIXELS);
        return (long) tx << 32 | ty & 0xFFFFFFFFL;
    }

    private static final class Bounds {
        private int minX, minY, maxX, maxY;
        Bounds(int x, int y) { minX = maxX = x; minY = maxY = y; }
        void include(int x, int y) {
            minX = Math.min(minX, x); minY = Math.min(minY, y);
            maxX = Math.max(maxX, x); maxY = Math.max(maxY, y);
        }
    }
}
