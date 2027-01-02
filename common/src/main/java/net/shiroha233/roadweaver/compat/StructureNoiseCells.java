/* 文件职责：在同一起点的原生地形查询内复用精确噪声单元的两张插值切片。 */
package net.shiroha233.roadweaver.compat;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;

/** 原版 iterateNoiseColumn 每次只创建一个水平单元，先准备左右切片，再逐层选择 Y 和插值 XZ。
 * 同一格内的下一列可以直接从选择 Y 开始。取高的提前返回、整列写入和方块修正仍由原方法执行。 */
final class StructureNoiseCells implements AutoCloseable {
    private static final int LIMIT = 8;
    private final Long2ObjectLinkedOpenHashMap<Cell> cells = new Long2ObjectLinkedOpenHashMap<>(LIMIT);
    private final RandomState random;
    private final NoiseSettings bounds;
    private final DensityFunctions.BeardifierOrMarker marker;
    private final NoiseGeneratorSettings settings;
    private final Aquifer.FluidPicker fluids;
    // 同一结构常先取顶高，再读该列下方的地基。只留最后一列已逐层验证的连续原始读数。
    private final BlockState[] prefix;
    private final int bottomY;
    private final int topExclusive;
    private int columnX, columnZ;
    private int savedBottom;
    private boolean inUse;
    private int builds;
    private int hits;

    StructureNoiseCells(RandomState random, NoiseSettings bounds, DensityFunctions.BeardifierOrMarker marker,
                        NoiseGeneratorSettings settings, Aquifer.FluidPicker fluids) {
        this.random = random;
        this.bounds = bounds;
        this.marker = marker;
        this.settings = settings;
        this.fluids = fluids;
        int height = bounds.getCellHeight();
        bottomY = Math.floorDiv(bounds.minY(), height) * height;
        prefix = new BlockState[bounds.height() / height * height];
        topExclusive = bottomY + prefix.length;
        savedBottom = topExclusive;
    }

    boolean matches(DensityFunctions.BeardifierOrMarker marker, NoiseSettings bounds,
                    NoiseGeneratorSettings settings, Aquifer.FluidPicker fluids) {
        return this.marker == marker && this.settings == settings && this.fluids == fluids
                && this.bounds.equals(bounds);
    }

    NoiseChunk acquire(int originX, int originZ, int x, int z) {
        // 嵌套查询和异常中断后未归还的单元交回生成器，避免修改外层仍在使用的插值状态。
        if (inUse) return null;
        inUse = true;
        if (x != columnX || z != columnZ) {
            columnX = x;
            columnZ = z;
            savedBottom = topExclusive;
        }
        long key = ChunkPos.asLong(originX, originZ);
        var cell = cells.getAndMoveToLast(key);
        if (cell == null) {
            if (cells.size() == LIMIT) cells.removeFirst().finish();
            cell = new Cell(originX, originZ);
            cells.put(key, cell);
            builds++;
        } else {
            hits++;
        }
        return cell;
    }

    int builds() { return builds; }
    int hits() { return hits; }

    @Override public void close() {
        for (var cell : cells.values()) cell.finish();
        cells.clear();
    }

    /** 仅供 iterateNoiseColumn 的单单元循环借用。首次填充后直到淘汰都保持插值器开启。 */
    private final class Cell extends NoiseChunk {
        private boolean started;
        private boolean ready;
        private int y;

        Cell(int originX, int originZ) {
            super(1, random, originX, originZ, bounds, marker, settings, fluids, Blender.empty());
        }

        @Override public void initializeForFirstCellX() {
            if (started) return;
            super.initializeForFirstCellX();
            started = true;
        }

        @Override public void advanceCellX(int cellX) {
            if (ready) return;
            super.advanceCellX(cellX);
            ready = true;
        }

        @Override public void selectCellYZ(int cellY, int cellZ) {
            // 提前命中的那一层可能只算过上半部。遇到未读部分仍须装入完整单元。
            if (bottomY + cellY * cellHeight() < savedBottom) super.selectCellYZ(cellY, cellZ);
        }

        @Override public void updateForY(int y, double fraction) {
            this.y = y;
            if (y < savedBottom) super.updateForY(y, fraction);
        }

        @Override public void updateForX(int x, double fraction) {
            if (y < savedBottom) super.updateForX(x, fraction);
        }

        @Override public void updateForZ(int z, double fraction) {
            if (y < savedBottom) super.updateForZ(z, fraction);
        }

        @Override protected BlockState getInterpolatedState() {
            // null 表示生成器随后选默认方块，是否命中由已读范围决定。
            if (y >= savedBottom) return prefix[y - bottomY];
            BlockState state = super.getInterpolatedState();
            if (y == savedBottom - 1) {
                prefix[y - bottomY] = state;
                savedBottom = y;
            }
            return state;
        }

        @Override public void stopInterpolation() {
            inUse = false;
        }

        void finish() {
            if (started) super.stopInterpolation();
        }
    }
}
