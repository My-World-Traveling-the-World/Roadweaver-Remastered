/* 文件职责：按原版 NoiseChunk 语义在 CPU 烘焙单个区块的三类高度图。 */
package net.shiroha233.roadweaver.pathfinding.sampling;

import it.unimi.dsi.fastutil.HashCommon;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Predicate;
import net.minecraft.core.QuartPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.RandomState;

/** 共享世界噪声设置，整块与稀疏列请求各自维护插值状态。 */
final class NoiseChunkHeightSampler {
    private static final ZeroBeardifier ZERO_BEARDIFIER = ZeroBeardifier.INSTANCE;
    private static final int SURFACE_SLOTS = 65_536;

    private final RandomState randomState;
    private final NoiseGeneratorSettings generatorSettings;
    private final NoiseSettings noiseSettings;
    private final Aquifer.FluidPicker fluidPicker;
    private final BlockState defaultBlock;
    // 每个世界的采样器固定随机状态、噪声设置和维度上下界。只共享原版含水层查询的完整结果。
    private volatile AtomicReferenceArray<AquiferSurface> aquiferSurfaces = new AtomicReferenceArray<>(SURFACE_SLOTS);

    private record AquiferSurface(long key, int height) {}

    private NoiseChunkHeightSampler(RandomState randomState,
                                    NoiseGeneratorSettings generatorSettings,
                                    NoiseSettings noiseSettings,
                                    Aquifer.FluidPicker fluidPicker) {
        this.randomState = randomState;
        this.generatorSettings = generatorSettings;
        this.noiseSettings = noiseSettings;
        this.fluidPicker = fluidPicker;
        this.defaultBlock = generatorSettings.defaultBlock();
    }

    static NoiseChunkHeightSampler create(ServerLevel level, NoiseBasedChunkGenerator generator, RandomState randomState) {
        NoiseGeneratorSettings settings = generator.generatorSettings().value();
        return create(level, settings, randomState);
    }

    static NoiseChunkHeightSampler create(LevelHeightAccessor level,
                                          NoiseGeneratorSettings settings,
                                          RandomState randomState) {
        NoiseSettings noiseSettings = settings.noiseSettings().clampToHeightAccessor(level);
        return new NoiseChunkHeightSampler(randomState, settings, noiseSettings, createFluidPicker(settings));
    }

    /** 在途扫描持有自己的表引用，结束后不能把旧世界的结果写回新表。 */
    void clear() {
        aquiferSurfaces = null;
    }

    AccurateHeightChunk sampleChunk(int chunkX, int chunkZ) {
        return sampleChunkColumns(chunkX, chunkZ, null);
    }

    AccurateHeightChunk sampleChunkColumns(int chunkX, int chunkZ, int[] requestedColumns) {
        var scan = new ChunkScan(requestedColumns);
        if (scan.unresolvedColumns > 0) scan.interpolate(chunkX << 4, chunkZ << 4);
        return new AccurateHeightChunk(chunkX, chunkZ, scan.worldSurface, scan.oceanFloor, scan.motionBlocking);
    }

    /** 同一区块的三张高度图共用一次自顶向下扫描，逐列按位记录尚缺的通道。 */
    private final class ChunkScan {
        private final int cellWidth = noiseSettings.getCellWidth();
        private final int cellHeight = noiseSettings.getCellHeight();
        private final int cellCountXZ = 16 / cellWidth;
        private final int cellCountY = Mth.floorDiv(noiseSettings.height(), cellHeight);
        private final int cellNoiseMinY = Mth.floorDiv(noiseSettings.minY(), cellHeight);
        private final int airSkipMargin = generatorSettings.seaLevel() - noiseSettings.minY() + 32;
        private final int[] worldSurface = new int[AccurateHeightChunk.COLUMN_COUNT];
        private final int[] oceanFloor = new int[AccurateHeightChunk.COLUMN_COUNT];
        private final int[] motionBlocking = new int[AccurateHeightChunk.COLUMN_COUNT];
        private final byte[] unresolvedMasks = new byte[AccurateHeightChunk.COLUMN_COUNT];
        private final int[] columnsPerCell = new int[cellCountXZ * cellCountXZ];
        private final Predicate<BlockState> worldSurfacePredicate = Heightmap.Types.WORLD_SURFACE_WG.isOpaque();
        private final Predicate<BlockState> oceanFloorPredicate = Heightmap.Types.OCEAN_FLOOR_WG.isOpaque();
        private final Predicate<BlockState> motionPredicate = Heightmap.Types.MOTION_BLOCKING_NO_LEAVES.isOpaque();
        private int unresolvedColumns;

        private ChunkScan(int[] requestedColumns) {
            Arrays.fill(worldSurface, noiseSettings.minY());
            Arrays.fill(oceanFloor, noiseSettings.minY());
            Arrays.fill(motionBlocking, noiseSettings.minY());
            unresolvedColumns = initializeRequestedColumns(
                    requestedColumns, unresolvedMasks, columnsPerCell, cellWidth, cellCountXZ);
        }

        /** 原版插值器按横向切片推进。即使提前采齐所有列或异常退出，也要结束插值。 */
        private void interpolate(int minBlockX, int minBlockZ) {
            // NoiseChunk 每推进一次 X 都会计算整张 Z/Y 切片。稀疏补列只构造覆盖请求单元的最小正方形，
            // 起点仍在原区块内，含水层区块坐标、单元边界和每个采样点的插值分数均保持一致。
            int firstX = cellCountXZ, firstZ = cellCountXZ, lastX = 0, lastZ = 0;
            for (int cell = 0; cell < columnsPerCell.length; cell++) {
                if (columnsPerCell[cell] == 0) continue;
                int x = cell / cellCountXZ;
                int z = cell % cellCountXZ;
                firstX = Math.min(firstX, x);
                firstZ = Math.min(firstZ, z);
                lastX = Math.max(lastX, x);
                lastZ = Math.max(lastZ, z);
            }
            int side = Math.max(lastX - firstX, lastZ - firstZ) + 1;
            firstX = Math.min(firstX, cellCountXZ - side);
            firstZ = Math.min(firstZ, cellCountXZ - side);
            var noise = new AccessibleNoiseChunk(side, randomState, minBlockX + firstX * cellWidth,
                    minBlockZ + firstZ * cellWidth, noiseSettings, ZERO_BEARDIFIER, generatorSettings, fluidPicker,
                    aquiferSurfaces);
            noise.initializeForFirstCellX();
            try {
                for (int cellX = firstX; cellX <= lastX; cellX++) {
                    noise.advanceCellX(cellX - firstX);
                    for (int cellZ = firstZ; cellZ <= lastZ; cellZ++) {
                        int requested = columnsPerCell[cellX * cellCountXZ + cellZ];
                        if (requested == 0) continue;
                        scanCell(noise, minBlockX + cellX * cellWidth, minBlockZ + cellZ * cellWidth,
                                cellZ - firstZ, requested);
                        if (unresolvedColumns == 0) return;
                    }
                    noise.swapSlices();
                }
            } finally {
                noise.stopInterpolation();
            }
        }

        /** 以单元中心估计起扫高度，保持原版 Y、X、Z 的插值次序。 */
        private void scanCell(AccessibleNoiseChunk noise, int baseX, int baseZ, int cellZ, int remaining) {
            int surface = preliminarySurface(baseX + (cellWidth >> 1), baseZ + (cellWidth >> 1));
            int estimate = Mth.floorDiv(surface + airSkipMargin, cellHeight) - cellNoiseMinY;
            int startCellY = Math.max(0, Math.min(estimate, cellCountY - 1));
            for (int cellY = startCellY; cellY >= 0; cellY--) {
                noise.selectCellYZ(cellY, cellZ);
                for (int y = cellHeight - 1; y >= 0; y--) {
                    int blockY = (cellNoiseMinY + cellY) * cellHeight + y;
                    noise.updateForY(blockY, (double) y / cellHeight);
                    for (int x = 0; x < cellWidth; x++) {
                        int blockX = baseX + x;
                        int localX = blockX & 15;
                        noise.updateForX(blockX, (double) x / cellWidth);
                        for (int z = 0; z < cellWidth; z++) {
                            int blockZ = baseZ + z;
                            int index = localX + ((blockZ & 15) << 4);
                            byte mask = unresolvedMasks[index];
                            if (mask == 0) continue;
                            noise.updateForZ(blockZ, (double) z / cellWidth);
                            BlockState state = noise.sampleInterpolatedState();
                            if (state == null) state = defaultBlock;
                            if (state.isAir()) continue;
                            recordHeight(index, mask, state, blockY + 1);
                            // 其它单元仍有缺列时，本单元已采齐的地表以下也无需再逐层插值。
                            if (unresolvedMasks[index] == 0 && --remaining == 0) return;
                        }
                    }
                }
            }
        }

        private void recordHeight(int index, byte mask, BlockState state, int height) {
            byte remaining = mask;
            if ((mask & 0x01) != 0 && worldSurfacePredicate.test(state)) {
                worldSurface[index] = height;
                remaining &= ~0x01;
            }
            if ((mask & 0x02) != 0 && oceanFloorPredicate.test(state)) {
                oceanFloor[index] = height;
                remaining &= ~0x02;
            }
            if ((mask & 0x04) != 0 && motionPredicate.test(state)) {
                motionBlocking[index] = height;
                remaining &= ~0x04;
            }
            if (remaining == mask) return;
            unresolvedMasks[index] = remaining;
            if (remaining == 0) unresolvedColumns--;
        }
    }

    /**
     * 用 initialDensityWithoutJaggedness 二分求某列地表预估（smooth 密度 &gt; 0.390625 的最高 Y）。
     * 从估值上方预留水面与单元内起伏的余量，跳过高空连续的空气层。
     */
    private int preliminarySurface(int blockX, int blockZ) {
        return preliminarySurface(randomState.router().initialDensityWithoutJaggedness(),
                noiseSettings.minY(), noiseSettings.height(), blockX, blockZ);
    }

    // 单独接收密度与高度边界，让负高度算术可直接验证，生产仍使用同一采样入口。
    static int preliminarySurface(DensityFunction density, int minY, int height, int blockX, int blockZ) {
        int qx = Mth.floorDiv(blockX, 4) * 4;
        int qz = Mth.floorDiv(blockZ, 4) * 4;
        int top = minY + height;
        int lo = minY - 1;
        int hi = top;
        while (hi - lo > 1) {
            // 下界可能低于零，先取区间差，避免无符号移位把负和变成巨大的正高度。
            int mid = lo + ((hi - lo) >>> 1);
            double d = density.compute(new DensityFunction.SinglePointContext(qx, mid, qz));
            if (d > 0.390625) {
                lo = mid;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    private static int initializeRequestedColumns(int[] requestedColumns,
                                                  byte[] unresolvedMasks,
                                                  int[] columnsPerCell,
                                                  int cellWidth,
                                                  int cellCountXZ) {
        if (requestedColumns == null) {
            Arrays.fill(unresolvedMasks, (byte) 0x07);
            Arrays.fill(columnsPerCell, cellWidth * cellWidth);
            return unresolvedMasks.length;
        }

        int count = 0;
        for (int column : requestedColumns) {
            if (column < 0 || column >= AccurateHeightChunk.COLUMN_COUNT) {
                throw new IndexOutOfBoundsException("height column index: " + column);
            }
            if (unresolvedMasks[column] != 0) {
                continue;
            }
            unresolvedMasks[column] = 0x07;
            int localX = column & 15;
            int localZ = column >> 4;
            columnsPerCell[(localX / cellWidth) * cellCountXZ + localZ / cellWidth]++;
            count++;
        }
        return count;
    }

    static Aquifer.FluidPicker createFluidPicker(NoiseGeneratorSettings settings) {
        Aquifer.FluidStatus lava = new Aquifer.FluidStatus(-54, Blocks.LAVA.defaultBlockState());
        int seaLevel = settings.seaLevel();
        Aquifer.FluidStatus defaultFluid = new Aquifer.FluidStatus(seaLevel, settings.defaultFluid());
        return (x, y, z) -> y < Math.min(-54, seaLevel) ? lava : defaultFluid;
    }

    private static final class AccessibleNoiseChunk extends NoiseChunk {
        private final AtomicReferenceArray<AquiferSurface> surfaces;

        private AccessibleNoiseChunk(int cellCountXZ,
                                     RandomState randomState,
                                     int minBlockX,
                                     int minBlockZ,
                                     NoiseSettings noiseSettings,
                                     DensityFunctions.BeardifierOrMarker beardifier,
                                     NoiseGeneratorSettings generatorSettings,
                                     Aquifer.FluidPicker fluidPicker,
                                     AtomicReferenceArray<AquiferSurface> surfaces) {
            super(cellCountXZ, randomState, minBlockX, minBlockZ, noiseSettings, beardifier, generatorSettings, fluidPicker, Blender.empty());
            this.surfaces = surfaces;
        }

        /** 含水层要反复探测邻块的四格网点。冲突只会覆盖槽位，命中须核对完整坐标。 */
        @Override public int preliminarySurfaceLevel(int x, int z) {
            if (surfaces == null) return super.preliminarySurfaceLevel(x, z);
            long key = AccurateHeightSample.key(QuartPos.fromBlock(x), QuartPos.fromBlock(z));
            int slot = (int) HashCommon.murmurHash3(key) & (SURFACE_SLOTS - 1);
            var cached = surfaces.get(slot);
            if (cached != null && cached.key() == key) return cached.height();
            // 保留原版从顶向下的探测和未命中值。上面的起扫高度估算不能作为含水层证据。
            int height = super.preliminarySurfaceLevel(x, z);
            surfaces.set(slot, new AquiferSurface(key, height));
            return height;
        }

        private BlockState sampleInterpolatedState() {
            return this.getInterpolatedState();
        }
    }

    private enum ZeroBeardifier implements DensityFunctions.BeardifierOrMarker {
        INSTANCE;

        @Override
        public double compute(DensityFunction.FunctionContext context) {
            return 0.0D;
        }

        @Override
        public void fillArray(double[] values, DensityFunction.ContextProvider contextProvider) {
            Arrays.fill(values, 0.0D);
        }

        @Override
        public double minValue() {
            return 0.0D;
        }

        @Override
        public double maxValue() {
            return 0.0D;
        }
    }
}
