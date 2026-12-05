/* 文件职责：查验已存在的有害流体，防止清出净空后流体重新灌进路面。 */
package net.shiroha233.roadweaver.pathlogic.construction;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.material.FluidState;

public final class RoadFluidClearance {
    public static final String REFUSAL = "non_water_fluid_in_clearance";
    public static final String WATER_REFUSAL = "unplanned_surface_water";
    private static final Direction[] SIDES = {
            Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST
    };

    private RoadFluidClearance() {}

    /** 查脚下铺面、净空和可直接流入的相邻格，水由对应的桥涵和封水逻辑处理。 */
    public static BlockPos firstHazard(WorldGenLevel world, BlockPos surface, int clearHeight) {
        return firstHazard((pos, low, high) -> scanColumn(world, pos, low, high, false), surface, clearHeight);
    }

    /** 新出现的露天水须交回规划，施工保留原定稿并准确记录拒建。桥下低于铺面基底的水仍可保留。 */
    public static BlockPos firstSurfaceWater(WorldGenLevel world, BlockPos surface, int clearHeight) {
        return firstHazard((pos, low, high) -> scanColumn(world, pos, low, high, true), surface, clearHeight);
    }

    public static BlockPos firstHazard(LoadedRoadFluids snapshot, BlockPos surface, int clearHeight) {
        return firstHazard(snapshot::firstHazard, surface, clearHeight);
    }

    @FunctionalInterface
    private interface HazardColumn {
        BlockPos firstHazard(BlockPos.MutableBlockPos pos, int low, int high);
    }

    private static BlockPos firstHazard(HazardColumn scan, BlockPos surface, int clearHeight) {
        var cursor = surface.mutable();
        int top = surface.getY() + clearHeight;
        var hazard = scan.firstHazard(cursor, surface.getY() - 1, top);
        if (hazard != null) return hazard;
        for (var side : SIDES) {
            cursor.set(surface.getX() + side.getStepX(), surface.getY(), surface.getZ() + side.getStepZ());
            hazard = scan.firstHazard(cursor, surface.getY(), top - 1);
            if (hazard != null) return hazard;
        }
        return null;
    }

    private static BlockPos scanColumn(WorldGenLevel world, BlockPos.MutableBlockPos pos, int low, int high, boolean water) {
        int cx = pos.getX() >> 4, cz = pos.getZ() >> 4;
        // 用已取得的区块读方块，后台定稿不会为流体探测触发区块加载。
        if (world instanceof ServerLevel level) {
            var chunk = level.getChunkSource().getChunkNow(cx, cz);
            if (chunk == null) return null;
            for (int y = low; y <= high; y++) {
                var fluid = chunk.getFluidState(pos.setY(y));
                if (water ? fluid.is(FluidTags.WATER) : isHazard(fluid)) return pos.immutable();
            }
        } else if (world.hasChunk(cx, cz)) {
            for (int y = low; y <= high; y++) {
                var fluid = world.getFluidState(pos.setY(y));
                if (water ? fluid.is(FluidTags.WATER) : isHazard(fluid)) return pos.immutable();
            }
        }
        return null;
    }

    static boolean isHazard(FluidState fluid) {
        return !fluid.isEmpty() && !fluid.is(FluidTags.WATER);
    }
}
