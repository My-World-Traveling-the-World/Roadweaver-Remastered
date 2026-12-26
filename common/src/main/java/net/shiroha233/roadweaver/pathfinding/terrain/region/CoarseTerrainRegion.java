/* 文件职责：粗地形区域的聚合视图。 */
package net.shiroha233.roadweaver.pathfinding.terrain.region;

import net.minecraft.world.level.biome.Biome;
import net.minecraft.core.Holder;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * 区域级粗采样结果。
 */
public final class CoarseTerrainRegion implements PathTerrainField {

    private final CoarseRegionBounds bounds;
    private final int seaLevel;
    private Map<CoarseTerrainTileKey, CoarseTerrainTile> tiles;
    private TileIndex index;
    private final int tileSizeChunks;
    private final int verticalSampleStep;

    public CoarseTerrainRegion(CoarseRegionBounds bounds,
                               int seaLevel,
                               Map<CoarseTerrainTileKey, CoarseTerrainTile> tiles) {
        this(bounds, seaLevel, tiles, 1);
    }

    CoarseTerrainRegion(CoarseRegionBounds bounds, int seaLevel,
                        Map<CoarseTerrainTileKey, CoarseTerrainTile> tiles, int verticalSampleStep) {
        if (bounds == null || tiles == null || tiles.isEmpty()) {
            throw new IllegalArgumentException("coarse region tiles must not be empty");
        }
        this.bounds = bounds;
        this.seaLevel = seaLevel;
        this.tiles = Map.copyOf(tiles);
        this.tileSizeChunks = resolveTileSizeChunks(this.tiles);
        this.verticalSampleStep = verticalSampleStep;
        this.index = TileIndex.create(bounds, tileSizeChunks, this.tiles);
    }

    public CoarseRegionBounds bounds() {
        return bounds;
    }

    /** 切片与原视图共享不可变瓦片，仅收窄本次搜索可用的坐标。 */
    public CoarseTerrainRegion slice(int minX, int minZ, int maxX, int maxZ) {
        var clipped = CoarseRegionBounds.aligned(bounds.dimensionId(), Math.max(bounds.minX(), minX),
                Math.max(bounds.minZ(), minZ), Math.min(bounds.maxX(), maxX), Math.min(bounds.maxZ(), maxZ), step());
        return new CoarseTerrainRegion(clipped, seaLevel, tiles, verticalSampleStep);
    }

    /** 每条路只保留优先队列首先碰到的几个缺地瓦片。 */
    public final class MissingTiles {
        private final int limit;
        private final LinkedHashSet<CoarseTerrainTileKey> keys = new LinkedHashSet<>();

        public MissingTiles(int limit) {
            this.limit = limit;
        }

        public void note(int x, int z) {
            if (keys.size() >= limit || tiles == null) return;
            var key = CoarseTerrainTileKey.forBlock(bounds.dimensionId(), x, z, bounds.step(), tileSizeChunks);
            // 同一片可能碰到几十个边界格。首轮已在内存的瓦片也无需重新采样。
            if (!tiles.containsKey(key)) keys.add(key);
        }

        /** 按搜索首次触及的顺序冻结缺片，交接草稿只保留键，释放首轮地形视图。 */
        public List<CoarseTerrainTileKey> keys() { return List.copyOf(keys); }

        /** 换村口时独立记录本候选触及的缺片，避免前一候选占满额度。 */
        public MissingTiles forCandidate() { return new MissingTiles(limit); }

        public int size() { return keys.size(); }

        /** 只统计本次申请且确实出现在补采视图中的瓦片。 */
        public int resolvedIn(CoarseTerrainRegion expanded) {
            int count = 0;
            for (var key : keys) if (expanded.tiles.containsKey(key)) count++;
            return count;
        }

        CoarseTerrainRegion join(Map<CoarseTerrainTileKey, CoarseTerrainTile> extra) {
            var combined = new HashMap<>(tiles);
            combined.putAll(extra);
            int minX = bounds.minX(), minZ = bounds.minZ(), maxX = bounds.maxX(), maxZ = bounds.maxZ();
            for (var key : extra.keySet()) {
                minX = Math.min(minX, key.minBlockX());
                minZ = Math.min(minZ, key.minBlockZ());
                maxX = Math.max(maxX, key.maxBlockXExclusive() - 1);
                maxZ = Math.max(maxZ, key.maxBlockZExclusive() - 1);
            }
            // 使用全新的视图和原有瓦片引用，不能扩大并行中其它连接的首轮视图。
            return new CoarseTerrainRegion(CoarseRegionBounds.aligned(bounds.dimensionId(), minX, minZ, maxX, maxZ,
                    bounds.step()), seaLevel, combined, verticalSampleStep);
        }
    }

    /** BAND 还会读格点之间的高度；用实际粗瓦片身份而非网格大小判断等价。 */
    public SolveTerrain solveTerrain() {
        if (tiles == null) return null;
        Map<CoarseTerrainTileKey, Long> revisions = new HashMap<>();
        tiles.forEach((key, tile) -> revisions.put(key, tile.solveId()));
        return new SolveTerrain(bounds, seaLevel, Map.copyOf(revisions));
    }

    public record SolveTerrain(CoarseRegionBounds bounds, int seaLevel, Map<CoarseTerrainTileKey, Long> tileRevisions) {}

    @Override
    public int seaLevel() {
        return seaLevel;
    }

    @Override
    public int height(int x, int z) {
        CoarseTerrainTile tile = tileAt(x, z);
        return tile != null ? tile.height(x, z) : seaLevel;
    }

    @Override
    public int oceanFloor(int x, int z) {
        CoarseTerrainTile tile = tileAt(x, z);
        return tile != null ? tile.oceanFloor(x, z) : seaLevel;
    }

    @Override
    public boolean isColumnWater(int x, int z) {
        CoarseTerrainTile tile = tileAt(x, z);
        return tile != null && tile.isColumnWater(x, z);
    }

    @Override
    public boolean isRoutingWater(int x, int z) {
        CoarseTerrainTile tile = tileAt(x, z);
        return tile != null && tile.isRoutingWater(x, z);
    }

    @Override
    public boolean isNearWater(int x, int z, int neighborDistance) {
        CoarseTerrainTile tile = tileAt(x, z);
        if (tile == null) return false;
        if (tile.isNearWater(x, z)) return true;
        int steps = Math.max(1, ceilDiv(Math.max(0, neighborDistance), bounds.step()));
        for (int dz = -steps; dz <= steps; dz++) {
            for (int dx = -steps; dx <= steps; dx++) {
                if (dx == 0 && dz == 0) continue;
                int wx = x + dx * bounds.step();
                int wz = z + dz * bounds.step();
                if (isColumnWater(wx, wz)) return true;
            }
        }
        return false;
    }

    @Override
    public Holder<Biome> biome(int x, int z) {
        return null;
    }

    @Override
    public boolean contains(int x, int z) {
        // 稀疏视图的空白不可参与寻路，否则缺瓦片会返回海平面而形成虚假捷径。
        return tileAt(x, z) != null;
    }

    @Override
    public int step() {
        return bounds.step();
    }

    @Override
    public int verticalSampleStep() {
        return verticalSampleStep;
    }

    /**
     * 释放内部大数组与瓦片引用，协助 GC 回收。调用后此对象不可再用。
     */
    @Override
    public void dispose() {
        index = null;
        tiles = null;
    }

    @Override
    public boolean isWaterBiome(int x, int z) {
        CoarseTerrainTile tile = tileAt(x, z);
        return tile != null && tile.isWaterBiome(x, z);
    }

    @Override
    public SampleBundle sampleBundle(int x, int z) {
        CoarseTerrainTile tile = tileAt(x, z);
        return tile != null ? tile.sampleBundle(x, z) : new SampleBundle(seaLevel, seaLevel, false, false, 0);
    }

    private CoarseTerrainTile tileAt(int x, int z) {
        if (!bounds.contains(x, z)) return null;
        TileIndex local = index;
        if (local != null) return local.at(x, z);
        var sparse = tiles;
        if (sparse == null) return null;
        return sparse.get(CoarseTerrainTileKey.forBlock(bounds.dimensionId(), x, z, bounds.step(), tileSizeChunks));
    }

    /** 热点查询直接按瓦片行列取引用。空槽表示缺片，补采后由新区域独立建表。 */
    private record TileIndex(int minX, int minZ, int span, int width, CoarseTerrainTile[] slots) {
        static TileIndex create(CoarseRegionBounds bounds, int sizeChunks,
                                Map<CoarseTerrainTileKey, CoarseTerrainTile> tiles) {
            var first = CoarseTerrainTileKey.forBlock(bounds.dimensionId(), bounds.minX(), bounds.minZ(),
                    bounds.step(), sizeChunks);
            int span = first.tileSizeBlocks();
            int width = Math.floorDiv(bounds.maxX(), span) - first.tileX() + 1;
            int depth = Math.floorDiv(bounds.maxZ(), span) - first.tileZ() + 1;
            // 限制每个并发视图的额外引用数，狭长走廊或跨远区的稀疏视图继续查原表。
            long count = (long) width * depth;
            if (count > 8192 || count > Math.max(64, tiles.size() * 4L)) return null;
            var slots = new CoarseTerrainTile[(int) count];
            tiles.forEach((key, tile) -> {
                int x = key.tileX() - first.tileX();
                int z = key.tileZ() - first.tileZ();
                if (x < 0 || x >= width || z < 0 || z >= depth) return;
                if (key.step() == first.step() && key.schemaVersion() == first.schemaVersion()
                        && key.dimensionId().equals(first.dimensionId())) slots[z * width + x] = tile;
            });
            return new TileIndex(first.tileX(), first.tileZ(), span, width, slots);
        }

        CoarseTerrainTile at(int x, int z) {
            return slots[(Math.floorDiv(z, span) - minZ) * width + Math.floorDiv(x, span) - minX];
        }
    }

    private static int resolveTileSizeChunks(Map<CoarseTerrainTileKey, CoarseTerrainTile> tiles) {
        int resolved = 0;
        for (CoarseTerrainTileKey key : tiles.keySet()) {
            if (resolved == 0) {
                resolved = key.tileSizeChunks();
            } else if (resolved != key.tileSizeChunks()) {
                throw new IllegalArgumentException("coarse region tiles use mixed tile sizes");
            }
        }
        if (resolved <= 0) {
            throw new IllegalArgumentException("coarse region tile size must be positive");
        }
        return resolved;
    }

    private static int ceilDiv(int value, int divisor) {
        return Math.floorDiv(value + divisor - 1, divisor);
    }
}
