/* 文件职责：隔离单个结构集同一地形上下文内的精确取高和列副本。 */
package net.shiroha233.roadweaver.compat;

import java.util.HashMap;
import java.util.Map;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;

/** 同一起点的结构集可能轮试几十个模板。仅共享该次原生抽签期间、同一地形上下文的精确读数。 */
public final class StructureTerrainReads implements AutoCloseable {
    private static final ThreadLocal<StructureTerrainReads> ACTIVE = new ThreadLocal<>();
    private record Height(int x, int z, Heightmap.Types type) {}
    private record Column(int minY, BlockState[] states) {}
    private final Map<Height, Integer> heights = new HashMap<>();
    private final Map<Long, Column> columns = new HashMap<>();
    private final StructureTerrainReads previous;
    private final Object generator, random, level;
    private final java.util.function.BiConsumer<Integer, Integer> timing;
    private int savedStates, heightHits, columnHits;

    /** 单模板与多模板都只读已发布河网，查询范围由本次原生试摆的群系条件携带。 */
    public static <T> java.util.function.Predicate<T> surveyBiomes(java.util.function.Predicate<T> validBiome) {
        return StreamsReflowingCompat.surveyBiomes(validBiome);
    }

    public StructureTerrainReads(Object generator, Object random, Object level, java.util.function.BiConsumer<Integer, Integer> timing) {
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
        Integer result = heights.get(new Height(x, z, type));
        if (result != null) heightHits++;
        return result;
    }

    public void rememberHeight(int x, int z, Heightmap.Types type, int y) {
        if (heights.size() < 4096) heights.putIfAbsent(new Height(x, z, type), y);
    }

    public NoiseColumn column(int x, int z) {
        Column saved = columns.get(((long) x << 32) | (z & 0xffffffffL));
        if (saved == null) return null;
        columnHits++;
        // NoiseColumn 可写。每次交给模板的数组独立，保留原版裁过的底 Y 和长度。
        return new NoiseColumn(saved.minY, saved.states.clone());
    }

    public void rememberColumn(int x, int z, int minY, BlockState[] states) {
        // 超高世界按每条工作线程实际留存的引用数限内存。超出时照常调用生成器。
        if (states.length == 0 || states.length > 262144 - savedStates) return;
        long key = ((long) x << 32) | (z & 0xffffffffL);
        if (columns.containsKey(key)) return;
        columns.put(key, new Column(minY, states.clone()));
        savedStates += states.length;
    }

    @Override public void close() {
        if (previous == null) ACTIVE.remove();
        else ACTIVE.set(previous);
        if (timing != null) timing.accept(heightHits, columnHits);
    }
}
