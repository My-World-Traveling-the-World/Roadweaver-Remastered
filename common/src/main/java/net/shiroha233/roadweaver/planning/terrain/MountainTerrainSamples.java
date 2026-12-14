/* 文件职责：在一次山路折返搜索内复用候选之间相同的精采列。 */
package net.shiroha233.roadweaver.planning.terrain;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Map;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;

final class MountainTerrainSamples {
    private final Function<Collection<BlockPos>, Map<Long, AccurateHeightSample>> source;
    private final Long2ObjectOpenHashMap<AccurateHeightSample> cached = new Long2ObjectOpenHashMap<>();

    MountainTerrainSamples(Function<Collection<BlockPos>, Map<Long, AccurateHeightSample>> source) {
        this.source = source;
    }

    /** 只保存本轮实际返回的值，缺列仍留给后续请求重新采样。 */
    Map<Long, AccurateHeightSample> sample(Collection<BlockPos> positions) {
        var requested = new LongOpenHashSet();
        var missing = new ArrayList<BlockPos>();
        for (var pos : positions) {
            long key = AccurateHeightSample.key(pos.getX(), pos.getZ());
            if (!cached.containsKey(key) && requested.add(key)) missing.add(pos);
        }
        if (!missing.isEmpty()) {
            var sampled = source.apply(missing);
            for (var pos : missing) {
                long key = AccurateHeightSample.key(pos.getX(), pos.getZ());
                var column = sampled.get(key);
                if (column != null) cached.put(key, column);
            }
        }
        var result = new Long2ObjectOpenHashMap<AccurateHeightSample>();
        for (var pos : positions) {
            long key = AccurateHeightSample.key(pos.getX(), pos.getZ());
            var column = cached.get(key);
            if (column != null) result.put(key, column);
        }
        return result;
    }
}
