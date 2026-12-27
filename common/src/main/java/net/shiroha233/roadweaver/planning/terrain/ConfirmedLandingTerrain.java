/* 文件职责：把已精采确认的村口列交给粗规划，避免岸边的粗网格覆盖入村证据。 */
package net.shiroha233.roadweaver.planning.terrain;

import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;

record ConfirmedLandingTerrain(PathTerrainField delegate, BlockPos entry, BlockPos exit,
                               Map<Long, BlockPos> approach) implements PathTerrainField {
    ConfirmedLandingTerrain(PathTerrainField delegate, BlockPos entry, BlockPos exit) {
        this(delegate, entry, exit, Map.of());
    }

    private BlockPos at(int x, int z) {
        if (covers(entry, x, z)) return entry;
        if (covers(exit, x, z)) return exit;
        return approach.isEmpty() ? null : approach.get(BlockPos.asLong(x, 0, z));
    }

    private static boolean covers(BlockPos pin, int x, int z) {
        return pin != null && pin.getX() == x && pin.getZ() == z;
    }

    /** 密度面可能在相邻两档网格都漏掉同一层高地。以实测村口和底图的偏差决定是否补查引道。 */
    int approachCheckLength(BlockPos station) {
        int x = station.getX(), z = station.getZ();
        if (covers(entry, x, z) || covers(exit, x, z)) {
            int delta = Math.abs(height(x, z) - delegate.height(x, z));
            if (delta <= RoadConstants.MAX_OPEN_CUT_DEPTH) return 0;
            // 村口降坡和接回粗图各留一段爬升里程，防止把假陡坎平移到采样边界。
            return Math.clamp((int) (2 * SearchBudgetPolicy.climbLength(delta)), 64, 256);
        }
        return delegate instanceof ConfirmedLandingTerrain source ? source.approachCheckLength(station) : 0;
    }

    void pinEnds(List<BlockPos> path, int[] profile) {
        // 外层只补采接坡邻列时，整路求坡仍要锁住内层的村口或借道接点。
        if (delegate instanceof ConfirmedLandingTerrain source) source.pinEnds(path, profile);
        // 接坡粗算可以切削沿线高地，但村口是已选定的实体入口，仍须按真实高程评价和交付。
        pin(path.getFirst(), 0, profile);
        pin(path.getLast(), profile.length - 1, profile);
    }

    private void pin(BlockPos station, int index, int[] profile) {
        if (covers(entry, station.getX(), station.getZ())) profile[index] = entry.getY();
        else if (covers(exit, station.getX(), station.getZ())) profile[index] = exit.getY();
    }

    @Override public int seaLevel() { return delegate.seaLevel(); }
    @Override public boolean contains(int x, int z) { return delegate.contains(x, z); }
    @Override public int step() { return delegate.step(); }
    @Override public int verticalSampleStep() { return delegate.verticalSampleStep(); }
    @Override public Holder<Biome> biome(int x, int z) { return delegate.biome(x, z); }
    @Override public boolean hasAccurateSample(int x, int z) {
        return approach.containsKey(BlockPos.asLong(x, 0, z)) || delegate.hasAccurateSample(x, z);
    }
    // 村口是旱地仍可紧邻水岸，邻近水域的避让代价应继续生效。
    @Override public boolean isNearWater(int x, int z, int distance) { return delegate.isNearWater(x, z, distance); }

    @Override public int height(int x, int z) {
        BlockPos confirmed = at(x, z);
        return confirmed == null ? delegate.height(x, z) : confirmed.getY();
    }

    @Override public int oceanFloor(int x, int z) {
        BlockPos confirmed = at(x, z);
        return confirmed == null ? delegate.oceanFloor(x, z) : confirmed.getY();
    }

    // 路由也读群系的水标记，必须让物理列判定和 BAND 的水代价共用这两列证据。
    @Override public boolean isColumnWater(int x, int z) { return at(x, z) == null && delegate.isColumnWater(x, z); }
    @Override public boolean isWaterBiome(int x, int z) { return at(x, z) == null && delegate.isWaterBiome(x, z); }
    @Override public boolean isRoutingWater(int x, int z) { return at(x, z) == null && delegate.isRoutingWater(x, z); }
    @Override public int waterDepth(int x, int z) { return at(x, z) == null ? delegate.waterDepth(x, z) : 0; }

    @Override public BiomeCategory biomeCategory(int x, int z) {
        BiomeCategory category = delegate.biomeCategory(x, z);
        return category == BiomeCategory.WATER && at(x, z) != null ? BiomeCategory.OTHER : category;
    }

    @Override public SampleBundle sampleBundle(int x, int z) {
        BlockPos confirmed = at(x, z);
        return confirmed == null ? delegate.sampleBundle(x, z)
                : new SampleBundle(confirmed.getY(), confirmed.getY(), false, false, 0);
    }
}
