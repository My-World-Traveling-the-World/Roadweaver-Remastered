/* 文件职责：把存档列高裁成以纵断面冲突为中心的圆窗，交给正式的局部寻路入口。 */
package net.shiroha233.roadweaver.planning.terrain;

import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.planning.RouteProfileTendency;

/** 窗内直接使用逐列值。步长只控制寻路网格，不将导出的真实高度吸附到相邻列。 */
public record SavedRepairWindow(PathTerrainField terrain, BlockPos center, int radius, boolean lockedHeight)
        implements PathTerrainField {
    @Override public int step() { return terrain.step(); }
    @Override public int seaLevel() { return terrain.seaLevel(); }
    @Override public int height(int x, int z) { return contains(x, z) ? terrain.height(x, z) : seaLevel(); }
    @Override public int oceanFloor(int x, int z) { return contains(x, z) ? terrain.oceanFloor(x, z) : seaLevel(); }
    @Override public boolean isColumnWater(int x, int z) { return contains(x, z) && terrain.isColumnWater(x, z); }
    @Override public boolean isNearWater(int x, int z, int distance) { return terrain.isNearWater(x, z, distance); }
    @Override public Holder<Biome> biome(int x, int z) { return contains(x, z) ? terrain.biome(x, z) : null; }
    @Override public boolean hasAccurateSample(int x, int z) { return contains(x, z); }

    @Override
    public boolean contains(int x, int z) {
        return terrain.contains(x, z) && Math.hypot(center.getX() - x, center.getZ() - z) <= radius;
    }

    /** 局修以原路作为快照所有者，切片端点使用既有路面标高。 */
    public List<BlockPos> search(StructureConnection owner, StructureConnection slice) {
        var config = new PathfindingCostConfig().withPathGridStep(step());
        if (step() == 1 && lockedHeight) config = config.forPinnedGradeRetry();
        try {
            return RawPathSearch.find(null, slice, config, null, this, 0, owner);
        } finally {
            RouteProfileTendency.clear(slice);
        }
    }
}
