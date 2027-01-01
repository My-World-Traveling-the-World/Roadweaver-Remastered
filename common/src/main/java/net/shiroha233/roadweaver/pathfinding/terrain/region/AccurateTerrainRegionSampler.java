/* 文件职责：批量构建规划区域的精确量化地形场，不依赖粗地形瓦片。 */
package net.shiroha233.roadweaver.pathfinding.terrain.region;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BiomeTags;
import net.minecraft.world.level.biome.Biome;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightGrid;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightGridRequest;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateSamplingProgress;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateSamplingStats;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.SurfaceWaterClassifier;
import net.shiroha233.roadweaver.runtime.progress.InitialGenerationStage;
import net.shiroha233.roadweaver.runtime.progress.SamplingTelemetry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 区域级精确地形场构建器。
 */
public final class AccurateTerrainRegionSampler {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");

    private AccurateTerrainRegionSampler() {}

    public static AccurateTerrainRegion sample(ServerLevel level, TerrainSamplingCache cache,
            int minBlockX, int minBlockZ, int maxBlockX, int maxBlockZ, int step) {
        var bounds = alignedBounds(minBlockX, minBlockZ, maxBlockX, maxBlockZ, step);
        return sampleInternal(level, cache, bounds, false, AccurateSamplingProgress.NONE, true);
    }

    public static AccurateTerrainRegion sampleAccelerated(ServerLevel level, TerrainSamplingCache cache,
            int minBlockX, int minBlockZ, int maxBlockX, int maxBlockZ, int step) {
        var bounds = alignedBounds(minBlockX, minBlockZ, maxBlockX, maxBlockZ, step);
        return sampleInternal(level, cache, bounds, true, AccurateSamplingProgress.NONE, true);
    }

    /** 兼容按矩形坐标传入采样窗口的调用方。 */
    public static AccurateTerrainRegion sampleAcceleratedMasked(ServerLevel level, TerrainSamplingCache cache,
            int minBlockX, int minBlockZ, int maxBlockX, int maxBlockZ, int step,
            BlockPos center, int radius, BlockPos routeStart, BlockPos routeGoal) {
        var bounds = alignedBounds(minBlockX, minBlockZ, maxBlockX, maxBlockZ, step);
        return sampleAcceleratedMasked(level, cache, bounds, center, radius, routeStart, routeGoal);
    }

    /** 局部采样限定在冲突圆窗内，避免修一栋建筑扫描整条路。 */
    public static AccurateTerrainRegion sampleAcceleratedMasked(ServerLevel level, TerrainSamplingCache cache,
            AccurateRegionBounds bounds, BlockPos center, int radius, BlockPos routeStart, BlockPos routeGoal) {
        checkRequest(level, cache, bounds);
        int safeRadius = Math.max(1, radius);
        var positions = maskedPositions(bounds, center, safeRadius, routeStart, routeGoal);
        var sampled = cache.getAccurateSampler(level).samplePositions(positions);
        var region = buildMaskedRegion(bounds, center, safeRadius, routeStart, routeGoal, sampled,
                level.getSeaLevel(), (x, z) -> cache.getBiome(level, x, z));
        LOGGER.info("【圆形局部精确采样完成】 RoadWeaver circular local exact sampling: center=({}, {}) radius={} step={} sampledColumns={} gridColumns={}",
                center.getX(), center.getZ(), safeRadius, bounds.step(), sampled.size(), bounds.sampleCount());
        return region;
    }

    @FunctionalInterface
    interface BiomeLookup {
        Holder<Biome> at(int x, int z);
    }

    /** 网格后的两个槽位按起终点固定分配，两个接点靠近同一格时也能保留各自的列。 */
    static AccurateTerrainRegion buildMaskedRegion(AccurateRegionBounds bounds, BlockPos center, int radius,
            BlockPos routeStart, BlockPos routeGoal, Map<Long, AccurateHeightSample> sampled,
            int seaLevel, BiomeLookup biomes) {
        int gridSize = Math.toIntExact(bounds.sampleCount());
        var columns = new RegionColumns(seaLevel, biomes, gridSize + 2);
        for (int index = 0; index < gridSize; index++) {
            int x = bounds.blockXAt(index % bounds.width());
            int z = bounds.blockZAt(index / bounds.width());
            var sample = sampled.get(AccurateHeightSample.key(x, z));
            if (sample == null) {
                // 圆外列保留海平面占位，跳过群系查询。可用范围由地形场的 contains 决定。
                columns.heights[index] = (short) columns.seaLevel;
                columns.oceanFloors[index] = (short) columns.seaLevel;
                continue;
            }
            columns.set(index, x, z, sample.worldSurfaceWg(), sample.oceanFloorWg(), sample.motionBlockingNoLeaves());
        }
        columns.setEndpoint(gridSize, routeStart, sampled);
        columns.setEndpoint(gridSize + 1, routeGoal, sampled);
        return columns.region(bounds, center, radius, routeStart, routeGoal);
    }

    /** 预取与正式采样共用同一列顺序，接点另外保留原坐标。 */
    public static ArrayList<BlockPos> maskedPositions(AccurateRegionBounds bounds, BlockPos center,
            int radius, BlockPos routeStart, BlockPos routeGoal) {
        ArrayList<BlockPos> positions = new ArrayList<>();
        forEachMaskedColumn(bounds, center, radius, (x, z) -> positions.add(new BlockPos(x, 0, z)));
        // 拼接端点可能落在圆外或网格之间，仍按原坐标补采，供后续精确查询复用。
        if (routeStart != null) positions.add(new BlockPos(routeStart.getX(), 0, routeStart.getZ()));
        if (routeGoal != null) positions.add(new BlockPos(routeGoal.getX(), 0, routeGoal.getZ()));
        return positions;
    }

    @FunctionalInterface
    public interface ColumnVisitor {
        void accept(int x, int z);
    }

    /** 按世界网格行序访问圆内列，便于跨窗预取先去重再构造坐标。 */
    public static void forEachMaskedColumn(AccurateRegionBounds bounds, BlockPos center,
            int radius, ColumnVisitor visitor) {
        long radiusSquared = (long) radius * radius;
        for (int row = 0; row < bounds.height(); row++) {
            if (Thread.currentThread().isInterrupted()) {
                throw new java.util.concurrent.CancellationException("local sampling interrupted");
            }
            int z = bounds.blockZAt(row);
            long dz = (long) z - center.getZ();
            for (int column = 0; column < bounds.width(); column++) {
                int x = bounds.blockXAt(column);
                long dx = (long) x - center.getX();
                if (dx * dx + dz * dz <= radiusSquared) visitor.accept(x, z);
            }
        }
    }

    /** 地图进度只交给请求方，避免覆盖开局规划的精采计数。 */
    public static AccurateTerrainRegion sampleForMap(ServerLevel level, TerrainSamplingCache cache,
            int minBlockX, int minBlockZ, int maxBlockX, int maxBlockZ, int step,
            boolean acceleratedOnly, AccurateSamplingProgress progress) {
        var bounds = alignedBounds(minBlockX, minBlockZ, maxBlockX, maxBlockZ, step);
        return sampleInternal(level, cache, bounds, acceleratedOnly, progress, false);
    }

    public static Optional<AccurateTerrainRegion> restoreStored(ServerLevel level, TerrainSamplingCache cache,
            int minBlockX, int minBlockZ, int maxBlockX, int maxBlockZ, int step) {
        var bounds = alignedBounds(minBlockX, minBlockZ, maxBlockX, maxBlockZ, step);
        checkRequest(level, cache, bounds);
        return cache.getAccurateSampler(level)
                .loadStoredGrid(gridRequest(bounds))
                .map(grid -> buildRegion(level, cache, bounds, grid));
    }

    private static AccurateTerrainRegion sampleInternal(ServerLevel level, TerrainSamplingCache cache,
            AccurateRegionBounds bounds, boolean acceleratedOnly, AccurateSamplingProgress progress,
            boolean publishInitialGenerationProgress) {
        checkRequest(level, cache, bounds);
        long sampleCount = bounds.sampleCount();

        if (publishInitialGenerationProgress) {
            SamplingTelemetry.enterStage(InitialGenerationStage.EXACT_SAMPLING,
                    "sampling_accurate_region");
            SamplingTelemetry.setExactSamplingPlan(sampleCount, "sampling_accurate_region");
        }

        AccurateHeightGridRequest gridRequest = gridRequest(bounds);

        AccurateHeightSampler sampler = cache.getAccurateSampler(level);
        AccurateSamplingProgress progressSink = progress == null ? AccurateSamplingProgress.NONE : progress;
        if (publishInitialGenerationProgress) {
            SamplingTelemetry.setBackend(sampler.backendName(), sampler.deviceName(), "");
            progressSink = batch -> SamplingTelemetry.recordExactSampleBatch(
                    batch.batchColumns(), batch.batchNanos() / 1_000_000L, sampler.backendName(), sampler.deviceName());
        }
        AccurateSamplingStats.BackendSnapshot statsBefore = AccurateSamplingStats.backendSnapshot();
        long heightSamplingStartedAt = System.nanoTime();
        AccurateHeightGrid sampledHeights = acceleratedOnly
                ? sampler.sampleAcceleratedGrid(gridRequest, progressSink)
                : sampler.sampleGrid(gridRequest, progressSink);
        long heightSamplingNanos = System.nanoTime() - heightSamplingStartedAt;
        AccurateSamplingStats.BackendSnapshot statsAfter = AccurateSamplingStats.backendSnapshot();
        long metadataStartedAt = System.nanoTime();
        AccurateTerrainRegion region = buildRegion(level, cache, bounds, sampledHeights);
        long metadataNanos = System.nanoTime() - metadataStartedAt;

        if (publishInitialGenerationProgress) {
            SamplingTelemetry.completeExactSampling();
        }
        LOGGER.info("精确量化地形区域已完成 dimension={} samples={} step={} backend={} columnsPerSec={} "
                        + "heightMs={} kernelMs={} latticeMs={} preliminaryMs={} aquiferMs={} scanMs={} queueMs={} "
                        + "hybridGpuRequests={} hybridGpuColumns={} hybridCpuDivertedRequests={} "
                        + "hybridCpuDivertedColumns={} metadataMs={}",
                level.dimension().location(), sampleCount, bounds.step(), sampler.backendName(),
                Math.round(sampleCount * 1_000_000_000.0 / Math.max(1L, heightSamplingNanos)),
                heightSamplingNanos / 1_000_000L,
                deltaMillis(statsAfter.gpuKernelNanos(), statsBefore.gpuKernelNanos()),
                deltaMillis(statsAfter.gpuLatticeKernelNanos(), statsBefore.gpuLatticeKernelNanos()),
                deltaMillis(statsAfter.gpuPreliminaryKernelNanos(), statsBefore.gpuPreliminaryKernelNanos()),
                deltaMillis(statsAfter.gpuAquiferKernelNanos(), statsBefore.gpuAquiferKernelNanos()),
                deltaMillis(statsAfter.gpuHeightKernelNanos(), statsBefore.gpuHeightKernelNanos()),
                deltaMillis(statsAfter.gpuQueueWaitNanos(), statsBefore.gpuQueueWaitNanos()),
                statsAfter.hybridGpuRequests() - statsBefore.hybridGpuRequests(),
                statsAfter.hybridGpuColumns() - statsBefore.hybridGpuColumns(),
                statsAfter.hybridCpuDivertedRequests() - statsBefore.hybridCpuDivertedRequests(),
                statsAfter.hybridCpuDivertedColumns() - statsBefore.hybridCpuDivertedColumns(),
                metadataNanos / 1_000_000L);
        return region;
    }

    private static AccurateHeightGridRequest gridRequest(AccurateRegionBounds bounds) {
        return new AccurateHeightGridRequest(bounds.minX(), bounds.minZ(), bounds.width(), bounds.height(), bounds.step());
    }

    public static AccurateRegionBounds alignedBounds(int minBlockX, int minBlockZ, int maxBlockX, int maxBlockZ, int step) {
        return AccurateRegionBounds.aligned(minBlockX, minBlockZ, maxBlockX, maxBlockZ,
                Math.max(RoadConstants.PATH_GRID_STEP_MIN, step));
    }

    private static void checkRequest(ServerLevel level, TerrainSamplingCache cache, AccurateRegionBounds bounds) {
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(cache, "cache");
        long sampleCount = bounds.sampleCount();
        if (sampleCount > RoadConstants.ACCURATE_REGION_MAX_SAMPLES) {
            throw new AccurateRegionLimitExceededException(
                    sampleCount, RoadConstants.ACCURATE_REGION_MAX_SAMPLES);
        }
    }

    private static AccurateTerrainRegion buildRegion(ServerLevel level, TerrainSamplingCache cache,
            AccurateRegionBounds bounds, AccurateHeightGrid grid) {
        var request = grid.request();
        var columns = new RegionColumns(level.getSeaLevel(), (x, z) -> cache.getBiome(level, x, z), request.sampleCount());
        for (int index = 0; index < columns.heights.length; index++) {
            columns.set(index, request.blockX(index), request.blockZ(index),
                    grid.worldSurface()[index], grid.oceanFloor()[index], grid.motionBlocking()[index]);
        }
        return columns.region(bounds, null, 0, null, null);
    }

    /** 整区、存档与局部圆窗共用一套列判定，每个网格只分配一组结果数组。 */
    private static final class RegionColumns {
        private final BiomeLookup biomeLookup;
        private final int seaLevel;
        private final short[] heights;
        private final short[] oceanFloors;
        private final byte[] flags;
        private final Holder<Biome>[] biomes;

        @SuppressWarnings("unchecked")
        RegionColumns(int seaLevel, BiomeLookup biomeLookup, int size) {
            this.biomeLookup = biomeLookup;
            this.seaLevel = seaLevel;
            heights = new short[size];
            oceanFloors = new short[size];
            flags = new byte[size];
            biomes = (Holder<Biome>[]) new Holder<?>[size];
        }

        void setEndpoint(int index, BlockPos endpoint, Map<Long, AccurateHeightSample> sampled) {
            if (endpoint == null) return;
            int x = endpoint.getX(), z = endpoint.getZ();
            var column = sampled.get(AccurateHeightSample.key(x, z));
            if (column == null) throw new IllegalStateException("拼接端点缺少精确采样 " + endpoint);
            set(index, x, z, column.worldSurfaceWg(), column.oceanFloorWg(), column.motionBlockingNoLeaves());
        }

        void set(int index, int blockX, int blockZ, int worldSurface, int oceanFloor, int motionBlocking) {
            int height = motionBlocking > seaLevel + 2 ? motionBlocking : worldSurface;
            Holder<Biome> biome = biomeLookup.at(blockX, blockZ);
            boolean waterBiome = biome.is(BiomeTags.IS_RIVER)
                    || biome.is(BiomeTags.IS_OCEAN)
                    || biome.is(BiomeTags.IS_DEEP_OCEAN);
            boolean columnWater = SurfaceWaterClassifier.isWaterColumn(
                    worldSurface, oceanFloor, waterBiome, seaLevel);
            heights[index] = (short) height;
            oceanFloors[index] = (short) oceanFloor;
            flags[index] = AccurateTerrainRegion.flags(columnWater, waterBiome);
            biomes[index] = biome;
        }

        AccurateTerrainRegion region(AccurateRegionBounds bounds, BlockPos center, int radius,
                BlockPos routeStart, BlockPos routeGoal) {
            return new AccurateTerrainRegion(bounds, seaLevel, heights, oceanFloors, flags, biomes,
                    center, radius, routeStart, routeGoal);
        }
    }

    private static long deltaMillis(long after, long before) {
        return Math.max(0L, after - before) / 1_000_000L;
    }
}
