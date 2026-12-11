/* 文件职责：按单次隧道计划执行净空、衬砌、封水和照明，区块限定本次落块归属。 */
package net.shiroha233.roadweaver.pathlogic.tunnel;

import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.shiroha233.roadweaver.compat.GreatWallRoadGuard;
import net.shiroha233.roadweaver.decoration.system.AboveColumnClearer;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionChunkBounds;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;

/** 每次施工独立持有计划、通行体积与计数，按洞内、壳层、灯具顺序落块。 */
final class TunnelSectionConstruction {
    private final WorldGenLevel world;
    private final TunnelPlan plan;
    private final ChunkPos chunk;
    private final TunnelBoreFootprint bore;
    private final boolean enclosed;
    private final BlockPos spanStart;
    private final double spanLength;
    private final BlockState stone = Blocks.STONE_BRICKS.defaultBlockState();
    private int builtColumns;
    private int roofedColumns;
    private int clearedCells;
    private int missedColumns;
    private int lanternsKept;
    private int pavementKept;
    private int driedFloorCells;
    private int minOverburden = Integer.MAX_VALUE;
    private int maxOverburden = Integer.MIN_VALUE;

    TunnelSectionConstruction(WorldGenLevel world, TunnelPlan plan, ChunkPos chunk) {
        this.world = world;
        this.plan = plan;
        this.chunk = chunk;
        bore = TunnelBoreFootprint.of(plan.road(), plan.settings());
        enclosed = plan.scenic() || !plan.portal() && !plan.junction();
        spanStart = plan.interior().getFirst();
        spanLength = ScenicDomeBuilder.scenicSpanLength(plan);
    }

    void apply() {
        for (var interior : plan.interior()) buildInterior(interior);
        buildShell();
        placeLantern();
        logResult();
    }

    private void buildInterior(BlockPos interior) {
        if (!ConstructionChunkBounds.contains(chunk, interior)) return;
        var glass = ScenicDomeBuilder.scenicGlassState(ScenicDomeBuilder.scenicProgress(interior, spanStart, spanLength));
        int terrain = TunnelReadTiming.terrain(world, interior.getX(), interior.getZ());
        // 覆土按岩面计算，海面高度会虚增水下洞体的岩盖厚度。
        int overburden = TunnelReadTiming.rock(world, interior.getX(), interior.getZ()) - interior.getY();
        minOverburden = Math.min(minOverburden, overburden);
        maxOverburden = Math.max(maxOverburden, overburden);
        var floor = TunnelReadTiming.block(world, interior);
        // 扩列底水也须排干，含水半砖保留脚面。
        if (plan.scenic() && floor.getFluidState().is(FluidTags.WATER) && !PortalSafetyRules.isWallOwned(interior)
                && !RoadConstructionSafety.isProtectedTunnelVolumeWithoutStructures(world, interior, terrain)) {
            world.setBlock(interior, floor.hasProperty(BlockStateProperties.WATERLOGGED)
                    ? floor.setValue(BlockStateProperties.WATERLOGGED, false) : Blocks.AIR.defaultBlockState(), 3);
            driedFloorCells++;
        }
        int clearTo = plan.settings().roofOffset();
        if (plan.portal() || plan.junction())
            AboveColumnClearer.stabilizeFallingCap(world, interior, plan.road(), clearTo + 1);
        int clearTop = clearColumn(interior, terrain);
        if (clearTop < clearTo) missedColumns++;
        // 保护块截断清空后，该列同时放弃人工顶板。
        if (enclosed && clearTop == clearTo) {
            var roof = interior.above(clearTo);
            if (!bore.contains(roof) && !RoadConstructionSafety.isProtectedTunnelVolumeWithoutStructures(world, roof, terrain)
                    && !PortalSafetyRules.isWallOwned(roof)) {
                world.setBlock(roof, plan.scenic() ? glass : stone, 3);
                roofedColumns++;
            }
        }
        builtColumns++;
    }

    private int clearColumn(BlockPos interior, int terrain) {
        int clearTop = 0;
        for (int dy = 1; dy <= plan.settings().roofOffset(); dy++) {
            var volume = interior.above(dy);
            // 相邻断面重复清空时保留已经挂好的灯。
            if (TunnelReadTiming.block(world, volume).is(Blocks.LANTERN)) {
                lanternsKept++;
                clearTop = dy;
                continue;
            }
            if (RoadConstructionSafety.isProtectedTunnelVolumeWithoutStructures(world, volume, terrain)) break;
            if (GreatWallRoadGuard.blocksFor(GreatWallRoadGuard.Ch.CUT,
                    volume.getX(), volume.getY(), volume.getZ())) break;
            var pavement = TunnelReadTiming.block(world, volume);
            boolean wetPavement = plan.scenic() && pavement.getFluidState().is(FluidTags.WATER)
                    && pavement.getBlock() instanceof SlabBlock && pavement.hasProperty(BlockStateProperties.WATERLOGGED);
            var dryPavement = wetPavement ? pavement.setValue(BlockStateProperties.WATERLOGGED, false) : pavement;
            // 扩列与相邻路面相交时只保留实际铺面格，继续清理其上净空。
            if (bore.preservesPavement(world, plan.road(), volume, dryPavement)) {
                if (wetPavement) {
                    world.setBlock(volume, dryPavement, 3);
                    driedFloorCells++;
                }
                pavementKept++;
                clearTop = dy;
                continue;
            }
            world.setBlock(volume, Blocks.AIR.defaultBlockState(), 3);
            clearedCells++;
            clearTop = dy;
        }
        return clearTop;
    }

    private void buildShell() {
        if (plan.scenic()) {
            ScenicDomeBuilder.placeScenicDome(world, plan, bore, spanStart, spanLength, chunk);
            if (plan.settings().drySeal()) PortalSafetyRules.sealBore(world, plan, chunk);
        } else if (plan.portal()) {
            PortalSafetyRules.clearLegacyPortalWalls(world, plan, chunk);
        } else if (!plan.junction()) {
            for (var wall : plan.walls()) {
                if (!ConstructionChunkBounds.contains(chunk, wall)) continue;
                int terrain = TunnelReadTiming.terrain(world, wall.getX(), wall.getZ());
                // 半开放段沿定稿铺墙，封闭段的侧墙需有岩盖或上方水体。
                if (!plan.halfOpen() && TunnelReadTiming.rock(world, wall.getX(), wall.getZ())
                        < wall.getY() + plan.settings().roofOffset()
                        && !PortalSafetyRules.isWaterAboveRoof(world, wall, plan.settings().roofOffset())) continue;
                for (int dy = 0; dy <= plan.settings().roofOffset(); dy++) {
                    var volume = wall.above(dy);
                    if (bore.contains(volume) || RoadConstructionSafety.isProtectedTunnelVolume(world, volume, plan.road(),
                            TunnelReadTiming.block(world, volume), terrain) || PortalSafetyRules.isWallOwned(volume)) continue;
                    world.setBlock(volume, stone, 3);
                }
            }
            if (!plan.halfOpen() && plan.settings().drySeal()) PortalSafetyRules.sealBore(world, plan, chunk);
        }
    }

    private void placeLantern() {
        // 观景段即使按覆土归为洞口，也按计划布灯。
        if (enclosed && plan.lantern() != null && plan.placeLantern()
                && ConstructionChunkBounds.contains(chunk, plan.lantern())) {
            var lantern = plan.lantern().above(plan.settings().clearHeight());
            if (!RoadConstructionSafety.isProtectedTunnelVolumeWithoutStructures(world, lantern,
                    RoadTunnelBuilder.terrainHeightAt(world, plan.lantern())) && !PortalSafetyRules.isWallOwned(lantern)) {
                world.setBlock(lantern, Blocks.LANTERN.defaultBlockState().setValue(LanternBlock.HANGING, true), 3);
            }
        }
    }

    private void logResult() {
        var sample = plan.interior().getFirst();
        RoadTunnelBuilder.LOGGER.info("【隧道断面落块、净空、灯笼及相邻铺面保留统计】 "
                        + "RoadWeaver tunnel built role={} columns={} roofed={}/{} overburden={}..{} "
                        + "cleared={} missed={} lanternsKept={} pavementKept={} at {},{} y={} scenic={} enclosed={} driedFloorCells={}",
                plan.halfOpen() ? "HALF_OPEN" : plan.portal() ? "PORTAL" : (plan.junction() ? "JUNCTION" : "SEALED"),
                builtColumns, roofedColumns, plan.interior().size(), minOverburden, maxOverburden,
                clearedCells, missedColumns, lanternsKept, pavementKept,
                sample.getX(), sample.getZ(), sample.getY(), plan.scenic(), enclosed, driedFloorCells);
        if (plan.portal() && !plan.scenic()) {
            long count = RoadTunnelBuilder.PORTAL_SECTIONS.incrementAndGet();
            if (count <= 8 || count % 128 == 0) {
                var center = plan.interior().get(plan.interior().size() / 2);
                RoadTunnelBuilder.LOGGER.info("【隧道洞口断面已敞开】 "
                                + "RoadWeaver opened tunnel portal section at {},{} y={} count={}",
                        center.getX(), center.getZ(), center.getY(), count);
            }
        }
    }
}
