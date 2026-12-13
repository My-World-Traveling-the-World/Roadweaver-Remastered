/* 文件职责：观景穹顶 —— 风景段的玻璃穹顶生成。 */
package net.shiroha233.roadweaver.pathlogic.tunnel;

import net.minecraft.world.level.block.Blocks;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.tags.FluidTags;
import net.shiroha233.roadweaver.decoration.ScenicGlassShell;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;

/**
 * 为已选中的观景断面构建玻璃封护壳，并检测壳体与既有道路的争用。
 * 含水断面启用观景封护，排干后的复建依据既有玻璃壳保留封水角色。
 */
final class ScenicDomeBuilder {
    private static final Logger LOGGER = LoggerFactory.getLogger("RoadWeaver/ScenicDomeBuilder");
    record SealConflict(BlockPos position, int roadStation) {}

    /** 拱冠高于洞顶两格，外扩玻璃也超出承压墙。装饰不能替换下穿方案保留的岩浆。 */
    static boolean preserveFluid(BlockState block) {
        var fluid = block.getFluidState();
        return !fluid.isEmpty() && !block.is(Blocks.WATER) && !fluid.is(FluidTags.WATER);
    }

    /** 外扩装饰可收窄，贴洞墙和顶板却必须封水；后者撞定稿接入路时交回拒建。 */
    static SealConflict requiredSealConflict(WorldGenLevel world, TunnelPlan plan, TunnelBoreFootprint bore) {
        if (!plan.scenic()) return null;
        for (var column : plan.interior()) {
            var floor = column.below();
            int floorStation = bore.ordinaryStationAt(floor);
            if (floorStation >= 0 && !bore.containsClearance(floor)
                    && TunnelReadTiming.block(world, floor).getFluidState().is(FluidTags.WATER)
                    && !PortalSafetyRules.isWallOwned(floor)
                    && !RoadConstructionSafety.isProtectedExactConstructionBlock(world, floor, plan.road())) {
                return new SealConflict(floor, floorStation);
            }
            var roof = column.above(plan.settings().roofOffset());
            int station = bore.ordinaryStationAt(roof);
            if (station >= 0 && !bore.contains(roof)) return new SealConflict(roof, station);
        }
        int top = plan.settings().domeSpring() + RoadTunnelBuilder.DOME_RADIUS;
        for (var wall : plan.walls()) {
            for (int dy = 0; dy <= top; dy++) {
                var volume = wall.above(dy);
                int station = bore.ordinaryStationAt(volume);
                if (station >= 0 && !bore.contains(volume)) return new SealConflict(volume, station);
            }
        }
        if (plan.settings().drySeal()) {
            // 凹面与纵向端缘也会由逐格封水器补墙，须在铺路和清洞之前拒绝真实的水墙冲突。
            for (var column : plan.interior()) {
                for (int dy = 1; dy <= plan.settings().roofOffset(); dy++) {
                    var inside = column.above(dy);
                    for (var side : net.minecraft.core.Direction.Plane.HORIZONTAL) {
                        var shell = inside.relative(side);
                        int station = bore.ordinaryStationAt(shell);
                        if (station >= 0 && !bore.contains(shell)
                                && TunnelReadTiming.block(world, shell).getFluidState().is(FluidTags.WATER)) {
                            return new SealConflict(shell, station);
                        }
                    }
                }
            }
        }
        return null;
    }

    static boolean containsWater(WorldGenLevel world, List<BlockPos> positions) {
        return containsWater(world, positions, RoadTunnelBuilder.roofOffset());
    }

    static boolean containsWater(WorldGenLevel world, List<BlockPos> positions, int roofOffset) {
        if (world == null || positions == null) return false;
        for (BlockPos position : positions) {
            if (position == null) continue;
            // 相邻站已经排干地板也可能仍承受顶板外水压，只检查脚底会把封水段重判成敞开洞口。
            int top = Math.min(world.getMaxBuildHeight() - 1,
                    position.getY() + roofOffset + RoadTunnelBuilder.ROCKS_ABOVE_ROOF);
            for (int y = position.getY(); y <= top; y++) {
                if (TunnelReadTiming.block(world, position.atY(y)).getFluidState().is(FluidTags.WATER)) return true;
            }
        }
        return false;
    }

    static boolean hasScenicShell(WorldGenLevel world, PlannedSection section, int roofOffset) {
        // 排干后的复建可能已看不到近处水，既有定稿玻璃壳仍须保留，不能重新挖成开放洞口。
        for (var column : section.interior()) {
            if (TunnelReadTiming.block(world, column.above(roofOffset)).getBlock()
                    instanceof net.minecraft.world.level.block.StainedGlassBlock) return true;
        }
        for (var column : section.walls()) {
            if (TunnelReadTiming.block(world, column.above()).getBlock()
                    instanceof net.minecraft.world.level.block.StainedGlassBlock) return true;
        }
        return false;
    }

    /** 观景壳按完整洞体长度归一渐变，避免分块断色。 */
    static double scenicSpanLength(TunnelPlan plan) {
        if (plan == null || plan.interior().size() < 2) return 0.0D;
        List<BlockPos> interior = plan.interior();
        double length = 0.0D;
        for (int i = 0; i + 1 < interior.size(); i++) {
            BlockPos a = interior.get(i);
            BlockPos b = interior.get(i + 1);
            length += Math.hypot(b.getX() - a.getX(), b.getZ() - a.getZ());
        }
        return length;
    }

    /** 把当前列投影到中心线进度，避免仅按区块局部坐标决定颜色。 */
    static double scenicProgress(BlockPos column, BlockPos start, double spanLength) {
        if (column == null || start == null || spanLength <= 0.0D) return 0.0D;
        double along = Math.hypot(column.getX() - start.getX(), column.getZ() - start.getZ());
        return along / spanLength;
    }

    /** 观景壳复用共享渐变，输入进度限于0到1，避免桥隧色调跳变。 */
    static BlockState scenicGlassState(double progress) {
        return ScenicGlassShell.glass(progress);
    }

    static void placeScenicDome(WorldGenLevel world, TunnelPlan plan, TunnelBoreFootprint bore,
                                        BlockPos spanStart, double spanLength) {
        placeScenicDome(world, plan, bore, spanStart, spanLength, null);
    }

    static void placeScenicDome(WorldGenLevel world, TunnelPlan plan, TunnelBoreFootprint bore,
            BlockPos spanStart, double spanLength, net.minecraft.world.level.ChunkPos currentChunk) {
        if (world == null || plan == null) return;
        int sealedFloors = 0;
        int optionalShellSkipped = 0;
        BlockPos firstSkipped = null;
        int firstRoadStation = -1;
        BlockPos firstFloor = null;
        for (var column : plan.interior()) {
            if (!net.shiroha233.roadweaver.pathlogic.construction.ConstructionChunkBounds.contains(currentChunk, column)) continue;
            var floor = column.below();
            // 扩列没有经过铺路器。上坡底板下的水源会沿相邻低断面回灌，不能只排空脚面及以上。
            if (!TunnelReadTiming.block(world, floor).getFluidState().is(FluidTags.WATER)
                    || bore.containsClearance(floor) || PortalSafetyRules.isWallOwned(floor)
                    || RoadConstructionSafety.isProtectedExactConstructionBlock(world, floor, plan.road())) continue;
            world.setBlock(floor, Blocks.STONE_BRICKS.defaultBlockState(), 3);
            sealedFloors++;
            if (firstFloor == null) firstFloor = floor;
        }
        if (sealedFloors > 0) {
            LOGGER.info("【观景洞体扩列底板已封水】 [ROAD-TUNNEL-SEAL] subfloorCells={} first={}", sealedFloors, firstFloor);
        }
        for (BlockPos wall : plan.walls()) {
            BlockPos nearest = RoadTunnelBuilder.nearestInterior(wall, plan.interior());
            if (nearest == null) continue;
            int dx = Integer.compare(wall.getX() - nearest.getX(), 0);
            int dz = Integer.compare(wall.getZ() - nearest.getZ(), 0);
            if (dx == 0 && dz == 0) {
                dx = 1;
            }
            // 洞壳颜色按本墙位置采样纵向渐变，使拱顶与管道协调。

            BlockState glass = scenicGlassState(scenicProgress(wall, spanStart, spanLength));
            // 横截面采用半圆拱，与水下路面共用尺寸，使观景洞与观景跨水段衔接。

            //
            // 横向距离从墙线向外计，拱高按圆方程sqrt(r²-outward²)计算，墙线处为拱顶，半径处回到起拱高度。

            for (int outward = 0; outward <= RoadTunnelBuilder.DOME_RADIUS; outward++) {
                BlockPos column = wall.offset(dx * outward, 0, dz * outward);
                if (!net.shiroha233.roadweaver.pathlogic.construction.ConstructionChunkBounds.contains(currentChunk, column)) continue;
                int top = plan.settings().domeSpring() + ScenicGlassShell.archRise(outward);
                for (int dy = 0; dy <= top; dy++) {
                    BlockPos glassPos = column.above(dy);
                    int roadStation = bore.ordinaryStationAt(glassPos);
                    if (outward > 0 && roadStation >= 0) {
                        // 远于承压侧墙的玻璃只属外扩装饰，不能封住同一路的普通接入路幅。
                        optionalShellSkipped++;
                        if (firstSkipped == null) { firstSkipped = glassPos; firstRoadStation = roadStation; }
                        continue;
                    }
                    // 玻璃也是实体，侧窗转弯时同样要让开相邻断面的净空。
                    if (bore.contains(glassPos) || PortalSafetyRules.isWallOwned(glassPos)
                            || RoadConstructionSafety.isProtectedExactConstructionBlock(world, glassPos, plan.road())) {
                        continue;
                    }
                    if (preserveFluid(TunnelReadTiming.block(world, glassPos))) continue;
                    world.setBlock(glassPos, glass, 3);
                }
            }
        }
        if (optionalShellSkipped > 0) LOGGER.info("【观景外扩侧壳避让定稿道路净空】 [ROAD-SCENIC-CLEARANCE] role=optional roadStation={} first={} skipped={}",
                firstRoadStation, firstSkipped, optionalShellSkipped);
    }
}
