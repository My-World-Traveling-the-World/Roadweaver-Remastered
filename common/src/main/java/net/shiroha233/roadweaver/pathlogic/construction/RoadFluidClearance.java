/* 文件职责：查验已存在的有害流体，防止清出净空后流体重新灌进路面。 */
package net.shiroha233.roadweaver.pathlogic.construction;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.BlockGetter;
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
        return new StationProbe(world).scan(surface, clearHeight);
    }

    /** 新出现的露天水须交回规划，施工保留原定稿并准确记录拒建。桥下低于铺面基底的水仍可保留。 */
    public static BlockPos firstSurfaceWater(WorldGenLevel world, BlockPos surface, int clearHeight) {
        return firstHazard(new StationProbe(world, true), surface, clearHeight);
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

    /** 同一站写入前共用最近的已加载块。先记水，查完整个净空仍优先处理岩浆等危险流体。 */
    static final class StationProbe implements HazardColumn {
        private final WorldGenLevel world;
        private final boolean waterOnly;
        private int chunkX;
        private int chunkZ;
        private BlockGetter loaded;
        private BlockPos water;

        StationProbe(WorldGenLevel world) {
            this(world, false);
        }

        private StationProbe(WorldGenLevel world, boolean waterOnly) {
            this.world = world;
            this.waterOnly = waterOnly;
        }

        BlockPos scan(BlockPos surface, int clearHeight) {
            water = null;
            return RoadFluidClearance.firstHazard(this, surface, clearHeight);
        }

        BlockPos water() {
            return water;
        }

        @Override public BlockPos firstHazard(BlockPos.MutableBlockPos pos, int low, int high) {
            int cx = pos.getX() >> 4, cz = pos.getZ() >> 4;
            if (loaded == null || cx != chunkX || cz != chunkZ) {
                chunkX = cx;
                chunkZ = cz;
                loaded = world instanceof ServerLevel level ? level.getChunkSource().getChunkNow(cx, cz)
                        : world.hasChunk(cx, cz) ? world : null;
                if (loaded == null) return null;
            }
            for (int y = low; y <= high; y++) {
                var fluid = loaded.getFluidState(pos.setY(y));
                if (fluid.isEmpty()) continue;
                if (fluid.is(FluidTags.WATER)) {
                    if (waterOnly) return pos.immutable();
                    if (water == null) water = pos.immutable();
                } else if (!waterOnly) return pos.immutable();
            }
            return null;
        }
    }

    static boolean isHazard(FluidState fluid) {
        return !fluid.isEmpty() && !fluid.is(FluidTags.WATER);
    }
}
