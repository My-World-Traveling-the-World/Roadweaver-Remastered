/* 文件职责：按上一帧道路的实际像素范围读取 Diorama 表面深度。 */
package net.shiroha233.roadweaver.client.fabric.diorama;

import dev.diorama.Projection;
import dev.diorama.bake.SurfaceArea;
import dev.diorama.bake.TileKey;
import dev.diorama.render.MapLevel;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

/** 查询合并到瓦片，底图在线程池处理表面；本屏幕只保留前后两帧的范围及只读引用。 */
final class DioramaSurfaceDepth {
    private final Long2ObjectOpenHashMap<Tile> tiles = new Long2ObjectOpenHashMap<>();
    private Tile last;

    void beginFrame(MapLevel map) {
        beginFrame((x0, y0, x1, y1) -> map.surfaces(TileKey.SURFACE, x0, y0, x1, y1));
    }

    @FunctionalInterface
    interface SurfaceReader { SurfaceArea read(int x0, int y0, int x1, int y1); }

    void beginFrame(SurfaceReader reader) {
        last = null;
        var iterator = tiles.values().iterator();
        while (iterator.hasNext()) {
            Tile tile = iterator.next();
            if (!tile.requested) {
                iterator.remove();
                continue;
            }
            tile.area = reader.read(tile.minX, tile.minY, tile.maxX + 1, tile.maxY + 1);
            tile.requested = false;
        }
    }

    double near(double u, double v) {
        int x = (int) Math.floor(u * Projection.PIXELS_PER_UNIT);
        int y = (int) Math.floor(v * Projection.PIXELS_PER_UNIT);
        long key = key(x, y);
        // 同一条道路上相邻像素通常在同一瓦片，只在跨瓦片时查表。
        if (last == null || last.key != key) {
            last = tiles.computeIfAbsent(key, Tile::new);
        }
        last.include(x, y);
        return last.area == null ? Double.NaN : last.area.near(x, y);
    }

    void reset() {
        last = null;
        tiles.clear();
    }

    private static long key(int x, int y) {
        int tx = Math.floorDiv(x, Projection.TILE_PIXELS), ty = Math.floorDiv(y, Projection.TILE_PIXELS);
        return (long) tx << 32 | ty & 0xFFFFFFFFL;
    }

    private static final class Tile {
        private final long key;
        private SurfaceArea area;
        private boolean requested;
        private int minX, minY, maxX, maxY;

        Tile(long key) { this.key = key; }

        void include(int x, int y) {
            if (!requested) {
                minX = maxX = x;
                minY = maxY = y;
                requested = true;
                return;
            }
            minX = Math.min(minX, x); minY = Math.min(minY, y);
            maxX = Math.max(maxX, x); maxY = Math.max(maxY, y);
        }
    }
}
