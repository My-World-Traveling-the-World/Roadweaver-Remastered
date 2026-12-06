/* 文件职责：观景穹顶 —— 风景段的玻璃穹顶生成。 */
package net.shiroha233.roadweaver.pathlogic.tunnel;

import net.minecraft.world.level.block.Blocks;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.tags.FluidTags;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadHeightInterpolator;
import net.shiroha233.roadweaver.decoration.ScenicGlassShell;
import net.shiroha233.roadweaver.decoration.system.AboveColumnClearer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.pathlogic.junction.ExistingRoadJunctionService;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver;
import net.shiroha233.roadweaver.pathlogic.core.Road;

// 仍留在同包其它类里的常量与工具。
import static net.shiroha233.roadweaver.pathlogic.tunnel.RoadTunnelBuilder.*;
import static net.shiroha233.roadweaver.pathlogic.tunnel.PortalSafetyRules.*;
import static net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder.*;

/**
 * 观景穹顶。
 *
 * <h2>它是什么</h2>
 * <p>隧道走到风景好的地方（{@code scenicProgress} 判「走到够长的连续段」），
 * 给这一段加一个玻璃穹顶 —— 玩家在隧道里也能看到外面的景色。</p>
 *
 * <h2>★ 为什么要有「水不封顶」这条</h2>
 * <p>穹顶如果用玻璃封顶，建在水下就会变成「水墙压着玻璃」，观感很怪、
 * 而且玻璃下方会渗水。所以 {@code containsWater} 为真时**不长穹顶**。
 * 这条判据是纯观感的，但它决定了整段要不要走穹顶分支。</p>
 *
 * <p>本类是从 1521 行的 {@code RoadTunnelBuilder} 里<b>纯搬迁</b>出来的，
 * 判据与阈值一字未改（含缩进）。</p>
 */
final class ScenicDomeBuilder {
    private static final Logger LOGGER = LoggerFactory.getLogger("RoadWeaver/ScenicDomeBuilder");
    record SealConflict(BlockPos position, int roadStation) {}

    /** 外扩装饰可收窄，贴洞墙和顶板却必须封水；后者撞定稿接入路时交回拒建。 */
    static SealConflict requiredSealConflict(WorldGenLevel world, TunnelPlan plan, TunnelBoreFootprint bore) {
        if (!plan.scenic()) return null;
        for (var column : plan.interior()) {
            var floor = column.below();
            int floorStation = bore.ordinaryStationAt(floor);
            if (floorStation >= 0 && !bore.containsClearance(floor)
                    && TunnelReadTiming.block(world, floor).getFluidState().is(FluidTags.WATER)
                    && !isWallOwned(floor)
                    && !RoadConstructionSafety.isProtectedExactConstructionBlock(world, floor, plan.road())) {
                return new SealConflict(floor, floorStation);
            }
            var roof = column.above(roofOffset());
            int station = bore.ordinaryStationAt(roof);
            if (station >= 0 && !bore.contains(roof)) return new SealConflict(roof, station);
        }
        int top = DOME_SPRING + DOME_RADIUS;
        for (var wall : plan.walls()) {
            for (int dy = 0; dy <= top; dy++) {
                var volume = wall.above(dy);
                int station = bore.ordinaryStationAt(volume);
                if (station >= 0 && !bore.contains(volume)) return new SealConflict(volume, station);
            }
        }
        if (ConfigService.get().tunnelDrySeal()) {
            // 凹面与纵向端缘也会由逐格封水器补墙，须在铺路和清洞之前拒绝真实的水墙冲突。
            for (var column : plan.interior()) {
                for (int dy = 1; dy <= roofOffset(); dy++) {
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
        if (world == null || positions == null) return false;
        for (BlockPos position : positions) {
            if (position == null) continue;
            // 相邻站已经排干地板也可能仍承受顶板外水压，只检查脚底会把封水段重判成敞开洞口。
            int top = Math.min(world.getMaxBuildHeight() - 1, position.getY() + roofOffset() + 3);
            for (int y = position.getY(); y <= top; y++) {
                if (TunnelReadTiming.block(world, position.atY(y)).getFluidState().is(FluidTags.WATER)) return true;
            }
        }
        return false;
    }

    static boolean hasScenicShell(WorldGenLevel world, PlannedSection section) {
        // 排干后的复建可能已看不到近处水，既有定稿玻璃壳仍须保留，不能重新挖成开放洞口。
        for (var column : section.interior()) {
            if (TunnelReadTiming.block(world, column.above(roofOffset())).getBlock()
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

    /** 观景壳复用共享渐变，输入进度限于0到1，避免桥隧色调跳变。
 *
     * Glass colour for one point along a glazed tunnel, as a round-trip gradient.
     *
     * <p>Delegates to the shared shell so a submerged bridge deck and a bored tunnel use the
     * same palette and the same fade.</p>
     *
     * @param progress 0 at the span start, 1 at its end; clamped
     */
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
                    || bore.containsClearance(floor) || isWallOwned(floor)
                    || RoadConstructionSafety.isProtectedExactConstructionBlock(world, floor, plan.road())) continue;
            world.setBlock(floor, Blocks.STONE_BRICKS.defaultBlockState(), 3);
            sealedFloors++;
            if (firstFloor == null) firstFloor = floor;
        }
        if (sealedFloors > 0) {
            LOGGER.info("【观景洞体扩列底板已封水】 [ROAD-TUNNEL-SEAL] subfloorCells={} first={}", sealedFloors, firstFloor);
        }
        for (BlockPos wall : plan.walls()) {
            BlockPos nearest = nearestInterior(wall, plan.interior());
            if (nearest == null) continue;
            int dx = Integer.compare(wall.getX() - nearest.getX(), 0);
            int dz = Integer.compare(wall.getZ() - nearest.getZ(), 0);
            if (dx == 0 && dz == 0) {
                dx = 1;
            }
            // Colour follows the same longitudinal gradient as the roof, sampled at this
            // wall's own position so the vault fades along with the tube.
            BlockState glass = scenicGlassState(scenicProgress(wall, spanStart, spanLength));
            // A semicircular arch in the cross-section plane, shared with the submerged
            // deck builder so a glazed tunnel and a glazed crossing match.
            //
            // `outward` is the lateral distance from the wall, so the rise comes from the
            // circle `sqrt(r^2 - outward^2)` above the springing line. At outward 0 this
            // gives the crown (`DOME_SPRING + DOME_RADIUS`, matching the old flat peak) and
            // at outward `DOME_RADIUS` the springing line itself. Filling from the road level
            // up to that height keeps the full-height glazed side walls and only reshapes the
            // arch.
            for (int outward = 0; outward <= DOME_RADIUS; outward++) {
                BlockPos column = wall.offset(dx * outward, 0, dz * outward);
                if (!net.shiroha233.roadweaver.pathlogic.construction.ConstructionChunkBounds.contains(currentChunk, column)) continue;
                int top = DOME_SPRING + ScenicGlassShell.archRise(outward);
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
                    if (bore.contains(glassPos) || isWallOwned(glassPos)
                            || RoadConstructionSafety.isProtectedExactConstructionBlock(world, glassPos, plan.road())) {
                        continue;
                    }
                    world.setBlock(glassPos, glass, 3);
                }
            }
        }
        if (optionalShellSkipped > 0) LOGGER.info("【观景外扩侧壳避让定稿道路净空】 [ROAD-SCENIC-CLEARANCE] role=optional roadStation={} first={} skipped={}",
                firstRoadStation, firstSkipped, optionalShellSkipped);
    }
}
