/* 文件职责：单个持久化粗采样地形瓦片。 */
package net.shiroha233.roadweaver.pathfinding.terrain.region;

import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathfinding.terrain.SurfaceWaterClassifier;

/**
 * 单个持久化粗采样地形瓦片。
 */
public final class CoarseTerrainTile {
    private static final java.util.concurrent.atomic.AtomicLong NEXT_SOLVE_ID =
            new java.util.concurrent.atomic.AtomicLong();
    // 进程内身份能识别重读或重新采样的瓦片，不改变持久格式，也不延长数组寿命。
    private final long solveId = NEXT_SOLVE_ID.incrementAndGet();
    private static final byte FLAG_COLUMN_WATER = 1;
    private static final byte FLAG_WATER_BIOME = 1 << 1;
    private static final byte FLAG_NEAR_WATER = 1 << 2;
    // 初始密度面常比旱地实际地表低一到两个噪声单元。只给紧邻已知水体的深低地加选线代价。
    private static final int LOW_BANK_DROP = 12;

    private final CoarseTerrainTileKey key;
    private final int seaLevel;
    private final int sampleWidth;
    private final int sampleHeight;
    private final short[] heights;
    private final short[] oceanFloors;
    private final byte[] flags;

    public CoarseTerrainTile(CoarseTerrainTileKey key,
                             int seaLevel,
                             int sampleWidth,
                             int sampleHeight,
                             short[] heights,
                             short[] oceanFloors,
                             byte[] flags) {
        if (key == null) {
            throw new IllegalArgumentException("key must not be null");
        }
        this.key = key;
        this.seaLevel = seaLevel;
        this.sampleWidth = sampleWidth;
        this.sampleHeight = sampleHeight;
        this.heights = heights;
        this.oceanFloors = oceanFloors;
        this.flags = flags;

        int expected = Math.multiplyExact(sampleWidth, sampleHeight);
        if (sampleWidth <= 0 || sampleHeight <= 0
                || heights == null || oceanFloors == null || flags == null
                || heights.length != expected || oceanFloors.length != expected
                || flags.length != expected) {
            throw new IllegalArgumentException("coarse terrain tile arrays do not match dimensions");
        }
    }

    public CoarseTerrainTileKey key() {
        return key;
    }

    long solveId() {
        return solveId;
    }

    public int seaLevel() {
        return seaLevel;
    }

    public int sampleWidth() {
        return sampleWidth;
    }

    public int sampleHeight() {
        return sampleHeight;
    }

    public short[] heights() {
        return heights;
    }

    public short[] oceanFloors() {
        return oceanFloors;
    }

    public byte[] flags() {
        return flags;
    }

    public int height(int x, int z) {
        return surface(indexOfNearest(x, z));
    }

    private int surface(int index) {
        // 旧瓦片两张图都存了密度面。按原有河海湿列标记恢复水面，保留已有的独立高度图。
        return heights[index] == oceanFloors[index] && hasFlag(index, FLAG_COLUMN_WATER)
                && hasFlag(index, FLAG_WATER_BIOME) ? Math.max(heights[index], seaLevel) : heights[index];
    }

    public int oceanFloor(int x, int z) {
        return oceanFloors[indexOfNearest(x, z)];
    }

    public boolean isColumnWater(int x, int z) {
        return hasFlag(indexOfNearest(x, z), FLAG_COLUMN_WATER);
    }

    public boolean isWaterBiome(int x, int z) {
        return hasFlag(indexOfNearest(x, z), FLAG_WATER_BIOME);
    }

    // 岸侧低地只用于平面选线。桥涵、实际水深和施工继续按水列证据判定。
    boolean isRoutingWater(int x, int z) {
        int index = indexOfNearest(x, z);
        return hasFlag(index, (byte) (FLAG_COLUMN_WATER | FLAG_WATER_BIOME))
                || hasFlag(index, FLAG_NEAR_WATER) && heights[index] <= seaLevel - LOW_BANK_DROP;
    }

    public boolean isNearWater(int x, int z) {
        return hasFlag(indexOfNearest(x, z), FLAG_NEAR_WATER);
    }

    public PathTerrainField.SampleBundle sampleBundle(int x, int z) {
        int index = indexOfNearest(x, z);
        int ocean = oceanFloors[index];
        boolean columnWater = hasFlag(index, FLAG_COLUMN_WATER);
        boolean waterBiome = hasFlag(index, FLAG_WATER_BIOME);
        int height = surface(index);
        int depth = SurfaceWaterClassifier.waterDepth(height, ocean, waterBiome, seaLevel, columnWater);
        return new PathTerrainField.SampleBundle(height, ocean, columnWater, waterBiome, depth);
    }

    public boolean contains(int x, int z) {
        return key.containsBlock(x, z);
    }

    public int sampleCount() {
        return heights.length;
    }

    public static byte flags(boolean columnWater, boolean waterBiome, boolean nearWater) {
        int value = 0;
        if (columnWater) value |= FLAG_COLUMN_WATER;
        if (waterBiome) value |= FLAG_WATER_BIOME;
        if (nearWater) value |= FLAG_NEAR_WATER;
        return (byte) value;
    }

    public static byte withNearWater(byte flags) {
        return (byte) (flags | FLAG_NEAR_WATER);
    }

    private boolean hasFlag(int index, byte flag) {
        return (flags[index] & flag) != 0;
    }

    private int indexOfNearest(int x, int z) {
        int ix = clamp(Math.floorDiv(x - key.minBlockX() + key.step() / 2, key.step()), 0, sampleWidth - 1);
        int iz = clamp(Math.floorDiv(z - key.minBlockZ() + key.step() / 2, key.step()), 0, sampleHeight - 1);
        return iz * sampleWidth + ix;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
