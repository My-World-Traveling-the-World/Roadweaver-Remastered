/* 文件职责：隔离单个结构集同一地形上下文内的精确取高和列副本。 */
package net.shiroha233.roadweaver.compat;

import java.util.HashMap;
import java.util.Map;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;

/** 同一起点的结构集可能轮试几十个模板。仅共享该次原生抽签期间、同一地形上下文的精确读数。 */
public final class StructureTerrainReads implements AutoCloseable {
    private static final ThreadLocal<StructureTerrainReads> ACTIVE = new ThreadLocal<>();
    private record Height(int x, int z, Heightmap.Types type) {}
    private record Column(int minY, BlockState[] states) {}
    @FunctionalInterface
    public interface Timing {
        void record(int heightQueries, int heightHits, int columnQueries, int columnHits, int cellBuilds, int cellHits);
    }
    private final Map<Height, Integer> heights = new HashMap<>();
    private final Map<Long, Column> columns = new HashMap<>();
    private final StructureTerrainReads previous;
    private final Object generator, random, level;
    private final Timing timing;
    private StructureNoiseCells cells;
    private int savedStates, heightQueries, heightHits, columnQueries, columnHits;

    /** 单模板与多模板都只读已发布河网，查询范围由本次原生试摆的群系条件携带。 */
    public static <T> java.util.function.Predicate<T> surveyBiomes(java.util.function.Predicate<T> validBiome) {
        return StreamsReflowingCompat.surveyBiomes(validBiome);
    }

    public StructureTerrainReads(Object generator, Object random, Object level, Timing timing) {
        this.generator = generator;
        this.random = random;
        this.level = level;
        this.timing = timing;
        previous = ACTIVE.get();
        ACTIVE.set(this);
    }

    public static StructureTerrainReads current(Object generator, Object random, Object level) {
        var reads = ACTIVE.get();
        return reads != null && reads.generator == generator && reads.random == random && reads.level == level
                ? reads : null;
    }

    public Integer height(int x, int z, Heightmap.Types type) {
        heightQueries++;
        Integer result = heights.get(new Height(x, z, type));
        if (result != null) heightHits++;
        return result;
    }

    public void rememberHeight(int x, int z, Heightmap.Types type, int y) {
        if (heights.size() < 4096) heights.putIfAbsent(new Height(x, z, type), y);
    }

    public NoiseColumn column(int x, int z) {
        columnQueries++;
        Column saved = columns.get(ChunkPos.asLong(x, z));
        if (saved == null) return null;
        columnHits++;
        // NoiseColumn 可写。每次交给模板的数组独立，保留原版裁过的底 Y 和长度。
        return new NoiseColumn(saved.minY, saved.states.clone());
    }

    public void rememberColumn(int x, int z, int minY, BlockState[] states) {
        // 超高世界按每条工作线程实际留存的引用数限内存。超出时照常调用生成器。
        if (states.length == 0 || states.length > 262144 - savedStates) return;
        long key = ChunkPos.asLong(x, z);
        if (columns.containsKey(key)) return;
        columns.put(key, new Column(minY, states.clone()));
        savedStates += states.length;
    }

    /** 只复用原版单元、空混合器和无建筑密度修正的天然列，定制生成路径仍按原调用构造。 */
    public NoiseChunk noiseCell(int size, RandomState state, int originX, int originZ, NoiseSettings bounds,
            DensityFunctions.BeardifierOrMarker beardifier, NoiseGeneratorSettings settings,
            Aquifer.FluidPicker fluids, Blender blender, int columnX, int columnZ) {
        if (size != 1 || state != random || blender != Blender.empty()) return null;
        int width = bounds.getCellWidth();
        if (columnX - originX != Math.floorMod(columnX, width)
                || columnZ - originZ != Math.floorMod(columnZ, width)) return null;
        if (cells == null) {
            // BeardifierMarker 是 DensityFunctions 的受保护嵌套枚举，沿用调用方传来的原版实例。
            if (!(beardifier instanceof Enum<?> marker) || marker.getClass().getNestHost() != DensityFunctions.class)
                return null;
            cells = new StructureNoiseCells(state, bounds, beardifier, settings, fluids);
        }
        if (!cells.matches(beardifier, bounds, settings, fluids)) return null;
        return cells.acquire(originX, originZ, columnX, columnZ);
    }

    @Override public void close() {
        if (previous == null) ACTIVE.remove();
        else ACTIVE.set(previous);
        if (cells != null) cells.close();
        if (timing != null) timing.record(heightQueries, heightHits, columnQueries, columnHits,
                cells == null ? 0 : cells.builds(), cells == null ? 0 : cells.hits());
    }
}
