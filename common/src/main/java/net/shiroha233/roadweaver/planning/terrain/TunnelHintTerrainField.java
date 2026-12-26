/* 文件职责：粗搜复查时只替换有覆土提示的列，让原有水文与采样边界继续生效。 */
package net.shiroha233.roadweaver.planning.terrain;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;

final class TunnelHintTerrainField implements PathTerrainField {
    private final PathTerrainField delegate;
    private final Long2IntOpenHashMap hints = new Long2IntOpenHashMap();
    private final int step;

    TunnelHintTerrainField(PathTerrainField delegate,
                                   List<BlockPos> original,
                                   List<BlockPos> hinted,
                                   int step) {
        this.delegate = delegate;
        hints.defaultReturnValue(Integer.MIN_VALUE);
        this.step = Math.max(1, step);
        for (int i = 0; i < original.size(); i++) {
            BlockPos source = original.get(i);
            BlockPos target = hinted.get(i);
            if (target.getY() + 2 < source.getY()) {
                hints.put(key(source.getX(), source.getZ()), target.getY());
            }
        }
    }

    boolean hasHints() { return !hints.isEmpty(); }

    @Override public int seaLevel() { return delegate.seaLevel(); }

    @Override public int height(int x, int z) {
        int exact = hints.get(key(x, z));
        return exact != Integer.MIN_VALUE ? exact : delegate.height(x, z);
    }

    @Override public int oceanFloor(int x, int z) { return delegate.oceanFloor(x, z); }
    @Override public boolean isColumnWater(int x, int z) { return delegate.isColumnWater(x, z); }
    @Override public boolean isNearWater(int x, int z, int distance) { return delegate.isNearWater(x, z, distance); }
    @Override public Holder<Biome> biome(int x, int z) { return delegate.biome(x, z); }
    @Override public boolean contains(int x, int z) { return delegate.contains(x, z); }
    @Override public int step() { return step; }
    @Override public boolean hasAccurateSample(int x, int z) { return delegate.hasAccurateSample(x, z); }
    @Override public boolean isWaterBiome(int x, int z) { return delegate.isWaterBiome(x, z); }
    // 覆土提示只改高度，不绕开地形既有的合并水标记读取。
    @Override public boolean isRoutingWater(int x, int z) { return delegate.isRoutingWater(x, z); }

    @Override public SampleBundle sampleBundle(int x, int z) {
        SampleBundle base = delegate.sampleBundle(x, z);
        int plannedHeight = hints.get(key(x, z));
        return plannedHeight == Integer.MIN_VALUE ? base : new SampleBundle(plannedHeight,
                base.oceanFloor(), base.columnWater(), base.waterBiome(), base.waterDepth());
    }

    @Override public void dispose() { }

    private static long key(int x, int z) {
        return ((long) x << 32) ^ (z & 0xffffffffL);
    }
}
