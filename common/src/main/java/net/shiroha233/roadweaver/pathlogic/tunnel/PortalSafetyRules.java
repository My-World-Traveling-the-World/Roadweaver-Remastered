/* 文件职责：洞口安全规则 —— 什么时候必须开口、什么时候可以封洞。 */
package net.shiroha233.roadweaver.pathlogic.tunnel;

import net.minecraft.world.level.block.Blocks;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.tags.FluidTags;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.decoration.system.AboveColumnClearer;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.pathlogic.construction.LoadedRoadFluids;

import static net.shiroha233.roadweaver.pathlogic.tunnel.RoadTunnelBuilder.*;
import static net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder.*;

/**
 * 洞口安全规则。
 *
 * <h2>核心矛盾</h2>
 * <p>隧道两端必须能走进去（要有洞口），但**洞口开在哪里是有代价的**：
 * 开在山体侧面会破坏山形，开在水下会灌水。所以规则分两半：
 * 「必须开」（{@code requiresOpenPortal}）与「能不能开」
 * （{@code portalSafe} / {@code junctionSafe} / {@code roadbedSafe}）。</p>
 *
 * <h2>★ 封洞（sealBore）是兜底，不是常态</h2>
 * <p>万一段落的洞口位置怎么都算不安全，宁可把这一段封成实心隧道
 * （玩家走不过去但地形完整），也不许在山体上开一个大洞。
 * 这条和「修不动就原样退回」是同一族纪律：**宁可少做，不许做坏**。</p>
 *
 * <h2>★ 水面以上也算水</h2>
 * <p>{@code isWaterAboveRoof} —— 洞顶上方有水，即使洞身本身是干的,
 * 挖穿洞顶也会灌进来。只判洞身高度会漏掉这一类。</p>
 *
 */
final class PortalSafetyRules {
    static boolean requiresOpenPortal(WorldGenLevel world, PlannedSection section) {
        if (world == null || section == null) return false;
        try {
            for (BlockPos column : section.road()) {
                int rock = TunnelReadTiming.rock(world, column.getX(), column.getZ());
                if (rock > column.getY() + roofOffset()) continue;
                if (isWaterAboveRoof(world, column)) continue;
                return true;
            }
        } catch (RuntimeException unavailableWorldgenColumn) {
            return false;
        }
        return false;
    }

    /** 统计密封洞内实际移除的水格，不能将探测量当作处理量。 */
    static final AtomicLong DRIED_BORE_CELLS = new AtomicLong();
    /** 统计壳层水格被衬砌实际替换的数量，便于区分排水与封水。 */
    static final AtomicLong SEALED_SHELL_CELLS = new AtomicLong();

    /** 清除洞内液体并封住有泄漏风险的边界，返回实际清理统计。 */
    static int[] sealBore(WorldGenLevel world, TunnelPlan plan) {
        return sealBore(world, plan, null);
    }

    static int[] sealBore(WorldGenLevel world, TunnelPlan plan, net.minecraft.world.level.ChunkPos currentChunk) {
        if (world == null || plan == null || plan.interior().isEmpty()) return new int[]{0, 0};
        // 集中世界边界，使离线夹具能验证封水的真实写入顺序和保护判断。
        int[] counts = TunnelBoreSealer.seal(plan, roofOffset(), new TunnelBoreSealer.Port() {
            @Override public BlockState block(BlockPos position) {
                return TunnelReadTiming.block(world, position);
            }
            @Override public int terrain(BlockPos column) {
                return TunnelReadTiming.terrain(world, column.getX(), column.getZ());
            }
            @Override public boolean protectedVolume(BlockPos position, BlockState state, int terrain) {
                return RoadConstructionSafety.isProtectedTunnelVolume(world, position, plan.road(), state, terrain);
            }
            @Override public boolean wallOwned(BlockPos position) {
                return isWallOwned(position);
            }
            @Override public void write(BlockPos position, BlockState state) {
                world.setBlock(position, state, 3);
            }
            @Override public boolean owns(BlockPos position) {
                return net.shiroha233.roadweaver.pathlogic.construction.ConstructionChunkBounds.contains(currentChunk, position);
            }
        });
        int dried = counts[0];
        int sealed = counts[1];
        if (dried > 0 || sealed > 0) {
            long total = DRIED_BORE_CELLS.addAndGet(dried) + SEALED_SHELL_CELLS.addAndGet(sealed);
            if (plan.scenic() || total <= 64 || total % 512 == 0) {
                BlockPos sample = plan.interior().get(plan.interior().size() / 2);
                LOGGER.info("【密封隧道排水与壳体处理结果】 [ROAD-TUNNEL-SEAL] "
                                + "RoadWeaver tunnel sealed bore dried={} shell={} at {},{} y={} total={} scenic={}",
                        dried, sealed, sample.getX(), sample.getZ(), sample.getY(), total, plan.scenic());
            }
        }
        return new int[]{dried, sealed};
    }

    static boolean isWaterCell(WorldGenLevel world, BlockPos pos) {
        return TunnelReadTiming.block(world, pos).getFluidState().is(FluidTags.WATER);
    }

    /** 隧道直接落块统一经过长城否决，不在写入时重新查询规划链。 */
    static boolean isWallOwned(BlockPos pos) {
        return pos != null && net.shiroha233.roadweaver.compat.GreatWallRoadGuard.blocksFor(
                net.shiroha233.roadweaver.compat.GreatWallRoadGuard.Ch.SURFACE,
                pos.getX(), pos.getY(), pos.getZ());
    }

    /** 按当前可读取列判断洞顶上方是否有敞水。 */
    static boolean isWaterAboveRoof(WorldGenLevel world, BlockPos column) {
        int from = column.getY() + roofOffset() + 1;
        // 向上扫描足以抵达深洞上方海面，并以世界建造高度为界。
        int to = Math.min(world.getMaxBuildHeight() - 1,
                Math.max(world.getSeaLevel() + 2, from + 128));
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos(column.getX(), from, column.getZ());
        for (int y = from; y <= to; y++) {
            cursor.setY(y);
            if (TunnelReadTiming.block(world, cursor).getFluidState().is(FluidTags.WATER)) return true;
        }
        return false;
    }

    static boolean shouldOpenPortalTransition(String reason, List<BlockPos> centers, int[] profile,
                                              int spanStart, int spanEnd, int segmentIndex) {
        return "insufficient-overburden".equals(reason)
                && hasNearbyPortalSection(centers, profile, spanStart, spanEnd, segmentIndex);
    }

    static boolean shouldOpenPortalTransition(String reason, List<BlockPos> centers, int[] profile,
                                                      Span span, int segmentIndex) {
        return span != null && shouldOpenPortalTransition(
                reason, centers, profile, span.start(), span.end(), segmentIndex);
    }

    /**
     * 仅真实硬结构保护可阻断洞体，几何与加载失败交由重试或失败链处理。
     */
    static boolean isContinuityOnlyFailure(String reason) {
        if (reason == null) return false;
        return reason.equals("insufficient-overburden")
                || reason.equals("insufficient-wall-overburden")
                || reason.startsWith("unavailable-")
                || reason.startsWith("invalid-");
    }

    static boolean hasNearbyPortalSection(List<BlockPos> centers, int[] profile,
                                                  int spanStart, int spanEnd, int segmentIndex) {
        if (centers == null || profile == null || centers.size() != profile.length
                || segmentIndex < spanStart || segmentIndex > spanEnd) return false;
        int from = Math.max(spanStart, segmentIndex - PORTAL_TRANSITION_SEGMENTS);
        int to = Math.min(spanEnd, segmentIndex + PORTAL_TRANSITION_SEGMENTS);
        for (int index = from; index <= to; index++) {
            if (isPortalSection(centers, profile, index)) return true;
        }
        return false;
    }

    static SafetyCheck portalSafe(WorldGenLevel world, RoadData road, PlannedSection section, SpanState state) {
        try {
            SafetyCheck roadbed = roadbedSafe(world, road, section);
            if (!roadbed.safe()) return roadbed;
            for (BlockPos column : section.interior()) {
                if (!columnAvailableWithoutLoading(world, column)) {
                    return SafetyCheck.failure("unavailable-loaded-portal-column", column);
                }
                int terrain = TunnelReadTiming.terrain(world, column.getX(), column.getZ());
                int clearTo = portalClearHeight(terrain, column.getY());
                if (column.getY() < world.getMinBuildHeight()
                        || column.getY() + clearTo >= world.getMaxBuildHeight()) {
                    return SafetyCheck.failure("invalid-portal-height", column);
                }
                int fromDy = section.isRoadColumn(column) ? 0 : 1;
                for (int dy = fromDy; dy <= clearTo; dy++) {
                    BlockPos volume = column.above(dy);
                    var fluid = TunnelReadTiming.block(world, volume).getFluidState();
                    if (!fluid.isEmpty() && !fluid.is(FluidTags.WATER)) {
                        return SafetyCheck.failure("fluid-in-portal", volume);
                    }
                }
                BlockPos clearanceStart = section.isRoadColumn(column) ? column : column.above();
                int clearanceHeight = section.isRoadColumn(column) ? clearTo + 1 : clearTo;
                AboveColumnClearer.ClearanceCheck clearance = AboveColumnClearer.checkAboveColumnExact(
                        world, clearanceStart, road, clearanceHeight, true,
                        pos -> isOwnTunnelLantern(world, pos, road, state)
                                || isOwnLegacyPortalWall(world, pos, road, section));
                if (!clearance.ready()) return SafetyCheck.failure(clearance.reason(), clearance.position());
            }
            return SafetyCheck.success();
        } catch (RuntimeException unavailableWorldgenColumn) {
            return SafetyCheck.failure("unavailable-portal-column", section.lantern());
        }
    }

    /** 读取明挖断面实际会触碰的已加载列；洞顶之外的流体不属于本次清障。 */
    static BlockPos firstLoadedPortalFluid(LoadedRoadFluids snapshot, PlannedSection section) {
        for (var column : section.interior()) {
            int x = column.getX(), z = column.getZ(), roadY = column.getY();
            int terrainY = snapshot.ground(x, z);
            if (terrainY == Integer.MIN_VALUE) continue;
            int top = roadY + portalClearHeight(terrainY, roadY);
            int first = roadY + (section.isRoadColumn(column) ? 0 : 1);
            var fluid = snapshot.firstHazard(column, first, top);
            if (fluid != null) return fluid;
        }
        return null;
    }

    static SafetyCheck junctionSafe(WorldGenLevel world, RoadData road, PlannedSection section,
                                            SpanState state, boolean externalJunction) {
        try {
            SafetyCheck roadbed = roadbedSafe(world, road, section);
            if (!roadbed.safe()) return roadbed;
            for (BlockPos column : section.interior()) {
                if (!columnAvailableWithoutLoading(world, column)) {
                    return SafetyCheck.failure("unavailable-loaded-junction-column", column);
                }
                if (column.getY() < world.getMinBuildHeight()
                        || column.getY() + roofOffset() >= world.getMaxBuildHeight()) {
                    return SafetyCheck.failure("invalid-junction-height", column);
                }
                int fromDy = section.isRoadColumn(column) ? 0 : 1;
                for (int dy = fromDy; dy <= clearHeight(); dy++) {
                    BlockPos volume = column.above(dy);
                    if (!TunnelReadTiming.block(world, volume).getFluidState().isEmpty()
                            && !TunnelReadTiming.block(world, volume).getFluidState().is(FluidTags.WATER)) {
                        return SafetyCheck.failure("fluid-in-junction", volume);
                    }
                }
                BlockPos clearanceStart = section.isRoadColumn(column) ? column : column.above();
                int clearanceHeight = section.isRoadColumn(column) ? clearHeight() + 1 : clearHeight();
                AboveColumnClearer.ClearanceCheck clearance = AboveColumnClearer.checkAboveColumnExact(
                        world, clearanceStart, road, clearanceHeight, true,
                        pos -> isOwnTunnelLantern(world, pos, road, state)
                                || (externalJunction
                                && RoadConstructionSafety.isClearableExternalJunctionStructureBlock(
                                world, pos, road)));
                if (!clearance.ready()) return SafetyCheck.failure(clearance.reason(), clearance.position());
            }
            return SafetyCheck.success();
        } catch (RuntimeException unavailableWorldgenColumn) {
            return SafetyCheck.failure("unavailable-junction-column", section.lantern());
        }
    }

    static SafetyCheck roadbedSafe(WorldGenLevel world, RoadData road, PlannedSection section) {
        for (BlockPos roadColumn : section.road()) {
            BlockPos roadbed = roadColumn.below();
            if (!columnAvailableWithoutLoading(world, roadbed)) {
                return SafetyCheck.failure("unavailable-loaded-roadbed", roadbed);
            }
            int terrain = TunnelReadTiming.terrain(world, roadbed.getX(), roadbed.getZ());
            if (RoadConstructionSafety.isProtectedTunnelVolume(world, roadbed, road,
                    TunnelReadTiming.block(world, roadbed), terrain)) {
                return SafetyCheck.failure("protected-roadbed", roadbed);
            }
        }
        return SafetyCheck.success();
    }

    static boolean isProtectedTunnelBlock(WorldGenLevel world, RoadData road, BlockPos position,
            BlockState block, SpanState state, int columnTerrainY) {
        if (RoadConstructionSafety.isProtectedTunnelVolume(world, position, road, block, columnTerrainY)) {
            return !isOwnedTunnelLantern(block, position, state.plannedLanterns);
        }
        return false;
    }

    static boolean isOwnTunnelLantern(WorldGenLevel world, BlockPos position, RoadData road, SpanState state) {
        return position != null && isOwnedTunnelLantern(
                        TunnelReadTiming.block(world, position), position, state.plannedLanterns)
                && !RoadConstructionSafety.isProtectedPreparedLocation(world, position, road);
    }

    static boolean isOwnLegacyPortalWall(WorldGenLevel world, BlockPos position,
                                                  RoadData road, PlannedSection section) {
        if (world == null || position == null || section == null
                || !TunnelReadTiming.block(world, position).is(Blocks.STONE_BRICKS)
                || RoadConstructionSafety.isProtectedPreparedLocation(world, position, road)) return false;
        for (BlockPos wall : section.walls()) {
            if (wall == null || wall.getX() != position.getX() || wall.getZ() != position.getZ()) continue;
            int dy = position.getY() - wall.getY();
            if (dy >= 0 && dy <= 3) return true;
        }
        return false;
    }

    static void clearLegacyPortalWalls(WorldGenLevel world, TunnelPlan plan) {
        clearLegacyPortalWalls(world, plan, null);
    }

    static void clearLegacyPortalWalls(WorldGenLevel world, TunnelPlan plan, net.minecraft.world.level.ChunkPos currentChunk) {
        var bore = TunnelBoreFootprint.of(plan.road());
        int retained = 0;
        for (BlockPos wall : plan.walls()) {
            if (!net.shiroha233.roadweaver.pathlogic.construction.ConstructionChunkBounds.contains(currentChunk, wall)) continue;
            for (int dy = 0; dy <= 3; dy++) {
                BlockPos position = wall.above(dy);
                BlockState state = TunnelReadTiming.block(world, position);
                if (!state.is(Blocks.STONE_BRICKS)
                        || RoadConstructionSafety.isProtectedPreparedLocation(world, position, plan.road())) continue;
                // 弯道的旧侧墙列可落在邻站路底上，材质相同也不能清掉定稿三维通行体积。
                if (bore.contains(position)) {
                    retained++;
                    continue;
                }
                // 这里只认「石砖」就删 —— 长城的墙带正是 stone_bricks，所以必须否决长城列，
                // 否则任何贴着墙的隧道洞口都会在墙上开一条竖缝。
                if (net.shiroha233.roadweaver.compat.GreatWallRoadGuard.blocksFor(
                        net.shiroha233.roadweaver.compat.GreatWallRoadGuard.Ch.CUT,
                        position.getX(), position.getY(), position.getZ())) continue;
                world.setBlock(position, Blocks.AIR.defaultBlockState(), 3);
            }
        }
        if (retained > 0) LOGGER.info("【洞口清旧墙已避让定稿路底与通行体积】 road={}->{} retained={}",
                plan.road().ownerA2dKey(), plan.road().ownerB2dKey(), retained);
    }

    static boolean isOwnedTunnelLantern(BlockState block, BlockPos position, Set<Long> plannedLanterns) {
        return block != null && position != null && plannedLanterns != null
                && block.is(Blocks.LANTERN) && plannedLanterns.contains(position.asLong());
    }
}
