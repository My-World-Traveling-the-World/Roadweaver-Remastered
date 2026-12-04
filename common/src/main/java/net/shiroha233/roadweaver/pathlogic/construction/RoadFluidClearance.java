/* 文件职责：查验已存在的有害流体，防止清出净空后流体重新灌进路面。 */
package net.shiroha233.roadweaver.pathlogic.construction;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.WorldGenLevel;

public final class RoadFluidClearance {
    public static final String REFUSAL = "non_water_fluid_in_clearance";
    private static final Direction[] SIDES = {
            Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST
    };

    private RoadFluidClearance() {}

    /** 查脚下铺面、净空和可直接流入的相邻格，水由对应的桥涵和封水逻辑处理。 */
    public static BlockPos firstHazard(WorldGenLevel world, BlockPos surface, int clearHeight) {
        var cursor = surface.mutable();
        int top = surface.getY() + clearHeight;
        var hazard = scanColumn(world, cursor, surface.getY() - 1, top);
        if (hazard != null) return hazard;
        for (var side : SIDES) {
            cursor.set(surface.getX() + side.getStepX(), surface.getY(), surface.getZ() + side.getStepZ());
            hazard = scanColumn(world, cursor, surface.getY(), top - 1);
            if (hazard != null) return hazard;
        }
        return null;
    }

    private static BlockPos scanColumn(WorldGenLevel world, BlockPos.MutableBlockPos pos, int low, int high) {
        int cx = pos.getX() >> 4, cz = pos.getZ() >> 4;
        // 用已取得的区块读方块，后台定稿不会为流体探测触发区块加载。
        if (world instanceof ServerLevel level) {
            var chunk = level.getChunkSource().getChunkNow(cx, cz);
            if (chunk == null) return null;
            for (int y = low; y <= high; y++) {
                var fluid = chunk.getFluidState(pos.setY(y));
                if (!fluid.isEmpty() && !fluid.is(FluidTags.WATER)) return pos.immutable();
            }
        } else if (world.hasChunk(cx, cz)) {
            for (int y = low; y <= high; y++) {
                var fluid = world.getFluidState(pos.setY(y));
                if (!fluid.isEmpty() && !fluid.is(FluidTags.WATER)) return pos.immutable();
            }
        }
        return null;
    }
}
