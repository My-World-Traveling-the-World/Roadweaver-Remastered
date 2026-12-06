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
        var chunks = level.getChunkSource();
        var generator = chunks.getGenerator();
        var random = chunks.getGeneratorState().randomState();
        return memoized((x, z) -> {
            // 精采存储按实际存档隔离，重进仍能复用生成前的列；缺列只查生成器，不请求区块。
            var sample = accurate.cachedSample(x, z);
            return sample == null
                    ? generator.getBaseHeight(x, z, Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, level, random)
                    : sample.motionBlockingNoLeaves();
        });
    }

    static IntBinaryOperator memoized(IntBinaryOperator original) {
        Map<Long, Integer> heights = new HashMap<>();
        return (x, z) -> heights.computeIfAbsent(BlockPos.asLong(x, 0, z),
                ignored -> original.applyAsInt(x, z));
    }
}
