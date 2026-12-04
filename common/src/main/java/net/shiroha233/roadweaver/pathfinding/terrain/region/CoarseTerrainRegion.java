/* 文件职责：粗地形区域的聚合视图。 */
package net.shiroha233.roadweaver.pathfinding.terrain.region;

import net.minecraft.world.level.biome.Biome;
import net.minecraft.core.Holder;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathfinding.terrain.SurfaceWaterClassifier;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * 区域级粗采样结果。
 */
public final class CoarseTerrainRegion implements PathTerrainField {
    private static final byte FLAG_COLUMN_WATER = 1;
    private static final byte FLAG_WATER_BIOME = 1 << 1;
    private static final byte FLAG_NEAR_WATER = 1 << 2;

    private final CoarseRegionBounds bounds;
    private final int seaLevel;
    private short[] heights;
    private short[] oceanFloors;
    private byte[] flags;
    private int[] terrainArgb;
    private Map<CoarseTerrainTileKey, CoarseTerrainTile> tiles;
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
        this.heights = null;
        this.oceanFloors = null;
        this.flags = null;
        this.terrainArgb = null;
        this.tiles = Map.copyOf(tiles);
        this.tileSizeChunks = resolveTileSizeChunks(this.tiles);
        this.verticalSampleStep = verticalSampleStep;
    }

    public CoarseTerrainRegion(CoarseRegionBounds bounds,
                               int seaLevel,
                               short[] heights,
                               short[] oceanFloors,
                               byte[] flags,
                               int[] terrainArgb) {
        this.bounds = bounds;
        this.seaLevel = seaLevel;
        this.heights = heights;
        this.oceanFloors = oceanFloors;
        this.flags = flags;
        this.terrainArgb = terrainArgb;
        this.tiles = null;
        this.tileSizeChunks = 0;
        this.verticalSampleStep = 1;
        int expected = Math.toIntExact(bounds.sampleCount());
        if (heights.length != expected || oceanFloors.length != expected
                || flags.length != expected || terrainArgb.length != expected) {
            throw new IllegalArgumentException("coarse region arrays do not match bounds");
        }
    }

    public CoarseRegionBounds bounds() {
        return bounds;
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

        List<CoarseTerrainTileKey> keys() { return List.copyOf(keys); }

        public int size() { return keys.size(); }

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

    public int terrainArgbAtIndex(int index) {
        if (tiles == null) return terrainArgb[index];
        int ix = index % bounds.width();
        int iz = index / bounds.width();
        int x = bounds.blockXAt(ix);
        int z = bounds.blockZAt(iz);
        CoarseTerrainTile tile = tileAt(x, z);
        return tile != null ? tile.terrainArgb(x, z) : 0x00000000;
    }

    @Override
    public int seaLevel() {
        return seaLevel;
    }

    @Override
    public int height(int x, int z) {
        if (!contains(x, z)) return seaLevel;
        if (tiles != null) {
            CoarseTerrainTile tile = tileAt(x, z);
            return tile != null ? tile.height(x, z) : seaLevel;
        }
        return heights[bounds.indexOfNearest(x, z)];
    }

    @Override
    public int oceanFloor(int x, int z) {
        if (!contains(x, z)) return seaLevel;
        if (tiles != null) {
            CoarseTerrainTile tile = tileAt(x, z);
            return tile != null ? tile.oceanFloor(x, z) : seaLevel;
        }
        return oceanFloors[bounds.indexOfNearest(x, z)];
    }

    @Override
    public boolean isColumnWater(int x, int z) {
        if (!contains(x, z)) return false;
        if (tiles != null) {
            CoarseTerrainTile tile = tileAt(x, z);
            return tile != null && tile.isColumnWater(x, z);
        }
        return hasFlag(bounds.indexOfNearest(x, z), FLAG_COLUMN_WATER);
    }

    @Override
    public boolean isRoutingWater(int x, int z) {
        if (!contains(x, z)) return false;
        if (tiles != null) {
            CoarseTerrainTile tile = tileAt(x, z);
            // 两类标记来自同一瓦片，不为河海标记再查一遍瓦片表。
            return tile != null && tile.isRoutingWater(x, z);
        }
        return hasFlag(bounds.indexOfNearest(x, z), (byte) (FLAG_COLUMN_WATER | FLAG_WATER_BIOME));
    }

    @Override
    public boolean isNearWater(int x, int z, int neighborDistance) {
        if (!contains(x, z)) return false;
        if (tiles != null) {
            CoarseTerrainTile tile = tileAt(x, z);
            if (tile != null && tile.isNearWater(x, z)) return true;
        } else if (hasFlag(bounds.indexOfNearest(x, z), FLAG_NEAR_WATER)) {
            return true;
        }
        int steps = Math.max(1, ceilDiv(Math.max(0, neighborDistance), bounds.step()));
        for (int dz = -steps; dz <= steps; dz++) {
            for (int dx = -steps; dx <= steps; dx++) {
                if (dx == 0 && dz == 0) continue;
                int wx = x + dx * bounds.step();
                int wz = z + dz * bounds.step();
                if (contains(wx, wz) && isColumnWater(wx, wz)) {
                    return true;
                }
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
        return bounds.contains(x, z) && (tiles == null || tileAt(x, z) != null);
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
        heights = null;
        oceanFloors = null;
        flags = null;
        terrainArgb = null;
        tiles = null;
    }

    @Override
    public boolean isWaterBiome(int x, int z) {
        if (!contains(x, z)) return false;
        if (tiles != null) {
            CoarseTerrainTile tile = tileAt(x, z);
            return tile != null && tile.isWaterBiome(x, z);
        }
        return hasFlag(bounds.indexOfNearest(x, z), FLAG_WATER_BIOME);
    }

    @Override
    public SampleBundle sampleBundle(int x, int z) {
        if (!contains(x, z)) {
            return new SampleBundle(seaLevel, seaLevel, false, false, 0);
        }
        if (tiles != null) {
            CoarseTerrainTile tile = tileAt(x, z);
            return tile != null ? tile.sampleBundle(x, z) : new SampleBundle(seaLevel, seaLevel, false, false, 0);
        }
        int index = bounds.indexOfNearest(x, z);
        int ocean = oceanFloors[index];
        boolean columnWater = hasFlag(index, FLAG_COLUMN_WATER);
        boolean waterBiome = hasFlag(index, FLAG_WATER_BIOME);
        int height = heights[index];
        int depth = SurfaceWaterClassifier.waterDepth(height, ocean, waterBiome, seaLevel, columnWater);
        return new SampleBundle(height, ocean, columnWater, waterBiome, depth);
    }

    static byte flags(boolean columnWater, boolean waterBiome, boolean nearWater) {
        int value = 0;
        if (columnWater) value |= FLAG_COLUMN_WATER;
        if (waterBiome) value |= FLAG_WATER_BIOME;
        if (nearWater) value |= FLAG_NEAR_WATER;
        return (byte) value;
    }

    private CoarseTerrainTile tileAt(int x, int z) {
        if (tiles == null) return null;
        CoarseTerrainTileKey key = CoarseTerrainTileKey.forBlock(
                bounds.dimensionId(), x, z, bounds.step(), tileSizeChunks);
        return tiles.get(key);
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

    private boolean hasFlag(int index, byte flag) {
        return (flags[index] & flag) != 0;
    }

    private static int ceilDiv(int value, int divisor) {
        return Math.floorDiv(value + divisor - 1, divisor);
    }
}
