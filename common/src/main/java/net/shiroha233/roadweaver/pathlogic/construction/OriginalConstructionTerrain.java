/* 文件职责：为分块施工恢复不会被先铺道路改写的原始中心高程。 */
package net.shiroha233.roadweaver.pathlogic.construction;

import java.util.HashMap;
import java.util.Map;
import java.util.function.IntBinaryOperator;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.Heightmap;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;

/** 只读取本路请求的中心列，缓存随一次施工调用释放，不读取施工后的区块高度图。 */
public final class OriginalConstructionTerrain {
    private OriginalConstructionTerrain() {}

    public static IntBinaryOperator source(ServerLevel level) {
        var accurate = AccurateHeightSampler.create(level);
        return memoized((x, z) -> heightAt(level, accurate, x, z));
    }

    /** 桥面只需用已存精采排除明显高于天然水面的列。缺列由桥梁判水回查原始噪声柱。 */
    public static java.util.function.LongToIntFunction cachedSurface(ServerLevel level) {
        var accurate = AccurateHeightSampler.create(level);
        var surfaces = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();
        return key -> surfaces.computeIfAbsent(key, column -> {
            var sample = accurate.cachedWorldSurfaceWg((int) (column >> 32), (int) column);
            return sample == null ? Integer.MAX_VALUE : sample;
        });
    }

    /** 单站只查一次，无需为一个中心列分配整路缓存。 */
    public static int heightAt(ServerLevel level, int x, int z) {
        return heightAt(level, AccurateHeightSampler.create(level), x, z);
    }

    private static int heightAt(ServerLevel level, AccurateHeightSampler accurate, int x, int z) {
        var sample = accurate.cachedSample(x, z);
        if (sample != null) return sample.motionBlockingNoLeaves();
        // 缺列只查生成器，不请求区块，也不读取已被邻站改写的高度图。
        var chunks = level.getChunkSource();
        return chunks.getGenerator().getBaseHeight(x, z, Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,
                level, chunks.getGeneratorState().randomState());
    }

    static IntBinaryOperator memoized(IntBinaryOperator original) {
        Map<Long, Integer> heights = new HashMap<>();
        return (x, z) -> heights.computeIfAbsent(BlockPos.asLong(x, 0, z),
                ignored -> original.applyAsInt(x, z));
    }
}
