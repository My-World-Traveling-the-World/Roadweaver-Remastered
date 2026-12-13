/* 文件职责：用实际采样入口复核邻水和群系的逐路缓存上限。 */
package net.shiroha233.roadweaver.pathfinding.sampling;

import java.util.List;
import java.util.Map;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class TerrainSamplingCacheTest {
    private static final int CAPACITY = 1 << 18;

    @Test
    void distinctDistancesAndPositionsInsideTheSameCellKeepTheirOwnAnswers() throws Exception {
        var cache = new TerrainSamplingCache();
        var water = waterCells(cache);
        water.put(AccurateHeightSample.key(0, 0), false);
        water.put(AccurateHeightSample.key(1, 0), true);
        assertFalse(cache.isNearWaterLike(null, 1, 1, 1));
        assertTrue(cache.isNearWaterLike(null, 1, 1, 3));
        assertTrue(cache.isNearWaterLike(null, 3, 1, 1));
        assertFalse(cache.isNearWaterLike(null, 3, 1, -1));
        // 拿走底层样本后重复切换距离，任何漏命中都会访问空世界。
        water.clear();
        assertFalse(cache.isNearWaterLike(null, 3, 1, 0));
        assertTrue(cache.isNearWaterLike(null, 1, 1, 3));
        assertFalse(cache.isNearWaterLike(null, 1, 1, 1));
        cache.clear();
        waterCells(cache).put(AccurateHeightSample.key(0, 0), true);
        assertTrue(cache.isNearWaterLike(null, 1, 1, 1));
    }

    @Test
    void allDistancesShareOneCapacityAndTheNextWriteReleasesOldAnswers() throws Exception {
        var cache = new TerrainSamplingCache();
        var water = waterCells(cache);
        // 每个距离的首列都落在 x=0，让底层样本数量远小于邻水缓存。
        for (int i = 0; i < CAPACITY; i++) {
            int distance = 1 + (i & 255);
            int z = i >> 8;
            water.put(AccurateHeightSample.key(0, z >> 2), true);
            assertTrue(cache.isNearWaterLike(null, -distance, z, distance));
        }
        water.replaceAll((key, wet) -> false);
        assertTrue(cache.isNearWaterLike(null, -1, 0, 1));
        water.put(AccurateHeightSample.key(0, 256), true);
        assertTrue(cache.isNearWaterLike(null, -2, 1024, 2));
        // 第一个距离也应失效，且新插入的结果仍在缓存中。
        water.remove(AccurateHeightSample.key(0, 256));
        assertTrue(cache.isNearWaterLike(null, -2, 1024, 2));
        for (int z : new int[]{0, -1}) water.put(AccurateHeightSample.key(-1, z), false);
        water.put(AccurateHeightSample.key(0, -1), false);
        assertFalse(cache.isNearWaterLike(null, -1, 0, 1));
    }

    @SuppressWarnings("unchecked")
    private static Map<Long, Boolean> waterCells(TerrainSamplingCache cache) throws Exception {
        var field = TerrainSamplingCache.class.getDeclaredField("waterCache");
        field.setAccessible(true);
        return (Map<Long, Boolean>) field.get(cache);
    }

    @Test
    void biomeEntriesAreBoundedByFourBlockCells() throws Exception {
        var cache = new TerrainSamplingCache();
        var level = allocate(TestLevel.class);
        level.chunks = allocate(TestChunks.class);
        level.chunks.generator = allocate(TestGenerator.class);
        level.chunks.state = allocate(ChunkGeneratorStructureState.class);
        var random = ChunkGeneratorStructureState.class.getDeclaredField("randomState");
        random.setAccessible(true);
        random.set(level.chunks.state, allocate(RandomState.class));
        var original = Holder.direct(allocate(Biome.class));
        var updated = Holder.direct(allocate(Biome.class));
        level.chunks.generator.source = new FixedBiomeSource(original);
        for (int i = 0; i < CAPACITY; i++) cache.getBiome(level, i * 4, -1);
        level.chunks.generator.source = new FixedBiomeSource(updated);
        assertSame(original, cache.getBiome(level, 3, -4));
        assertSame(updated, cache.getBiome(level, CAPACITY * 4, -1));
        assertSame(updated, cache.getBiome(level, 0, -1));
    }

    // 只装配群系查询需要的对象，测试期间无需生成区块或加载世界。
    private static <T> T allocate(Class<T> type) throws Exception {
        var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return type.cast(((sun.misc.Unsafe) field.get(null)).allocateInstance(type));
    }

    private static final class TestLevel extends ServerLevel {
        TestChunks chunks;
        private TestLevel() { super(null, null, null, null, null, null, null, false, 0, List.of(), false, null); }
        @Override public ServerChunkCache getChunkSource() { return chunks; }
    }

    private static final class TestChunks extends ServerChunkCache {
        TestGenerator generator;
        ChunkGeneratorStructureState state;
        private TestChunks() { super(null, null, null, null, null, null, 0, 0, false, null, null, null); }
        @Override public ChunkGenerator getGenerator() { return generator; }
        @Override public ChunkGeneratorStructureState getGeneratorState() { return state; }
    }

    private static final class TestGenerator extends FlatLevelSource {
        BiomeSource source;
        private TestGenerator() { super(null); }
        @Override public BiomeSource getBiomeSource() { return source; }
    }
}
