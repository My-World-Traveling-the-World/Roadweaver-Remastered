/* 文件职责：铺路前让旧路灯和路牌退出新路幅，保留未确认归属的方块实体。 */
package net.shiroha233.roadweaver.pathlogic.construction;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.HangingSignBlockEntity;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Half;
import net.shiroha233.roadweaver.compat.GreatWallRoadGuard;
import net.shiroha233.roadweaver.decoration.system.DecorationPlanner;
import net.shiroha233.roadweaver.decoration.text.SignTextService;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.core.model.RoadData;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

public final class RoadsideClearance {
    private RoadsideClearance() {}

    /** 跨幅预检可以识别邻块完整旧灯，实际清退仍由灯所在区块执行。 */
    public static boolean removableLampDetector(WorldGenLevel world, BlockPos position, RoadData road) {
        var state = world.getBlockState(position);
        if (!state.is(Blocks.DAYLIGHT_DETECTOR) || !state.getValue(BlockStateProperties.INVERTED)) return false;
        var parts = lamp(world, new ChunkPos(position), position);
        return !parts.isEmpty() && parts.stream().noneMatch(part -> protectedPart(world, road, part));
    }

    /** 补建遍历现有实体，生成区只扫描本次路幅，均在路基取高和铺路预检前清退整件装饰。 */
    public static void clear(WorldGenLevel world, ConstructionStationWork.Inputs inputs, int[] profile) {
        Collection<BlockPos> positions;
        try {
            positions = candidates(world, inputs, profile);
        } catch (RuntimeException failure) {
            ConstructionStationWork.handleDecorationFailure(inputs, "旧装饰扫描", failure);
            return;
        }
        for (BlockPos pos : positions) {
            List<BlockPos> parts;
            try {
                parts = decorationParts(world, inputs.currentChunk(), pos);
                if (parts.isEmpty() || !intersects(inputs, profile, parts)) continue;
                if (parts.stream().anyMatch(part -> protectedPart(world, inputs.data(), part))) continue;
            } catch (RuntimeException failure) {
                // 归属或保护状态不明时只保留这一件，铺路仍走正常的逐列预检。
                ConstructionStationWork.handleDecorationFailure(inputs, "旧装饰识别 pos=" + pos, failure);
                continue;
            }
            for (BlockPos part : parts) {
                world.setBlock(part, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS | Block.UPDATE_SUPPRESS_DROPS);
            }
        }
    }

    private static List<BlockPos> decorationParts(WorldGenLevel world, ChunkPos bounds, BlockPos pos) {
        var state = world.getBlockState(pos);
        if (state.is(Blocks.DAYLIGHT_DETECTOR) && state.getValue(BlockStateProperties.INVERTED)) {
            return lamp(world, bounds, pos);
        }
        if (state.is(BlockTags.ALL_HANGING_SIGNS)
                && world.getBlockEntity(pos) instanceof HangingSignBlockEntity sign
                && SignTextService.isRoadSign(world.getLevel(), sign)) {
            return signPost(world, bounds, pos);
        }
        return List.of();
    }

    /** 世界生成区域的读写已经由施工切片约束，不通过ServerChunkCache申请区块。 */
    private static Collection<BlockPos> candidates(WorldGenLevel world,
            ConstructionStationWork.Inputs inputs, int[] profile) {
        var bounds = inputs.currentChunk();
        if (world instanceof ServerLevel level) {
            var chunk = level.getChunkSource().getChunkNow(bounds.x, bounds.z);
            return chunk == null ? List.of() : List.copyOf(chunk.getBlockEntitiesPos());
        }
        var found = new java.util.LinkedHashSet<BlockPos>();
        var visited = new java.util.HashSet<BlockPos>();
        for (int n = 0; n < inputs.slice().segmentCount(); n++) {
            int i = inputs.slice().segmentIndexAt(n);
            if (inputs.spanMasks().networkReuseAt(i) || inputs.spanMasks().protectedGapAt(i)
                    || inputs.skipSegments() != null && inputs.skipSegments()[i]) continue;
            for (var column : inputs.segments().get(i).positions()) {
                if (!ConstructionChunkBounds.contains(bounds, column)) continue;
                for (int y = Math.max(world.getMinBuildHeight(), profile[i] - 1);
                        y < Math.min(world.getMaxBuildHeight(), profile[i]
                                + RoadConstructionSafety.MAX_OPEN_CROSS_SECTION_CUT_DEPTH); y++) {
                    var pos = column.atY(y);
                    if (!visited.add(pos)) continue;
                    var state = world.getBlockState(pos);
                    if (state.is(Blocks.DAYLIGHT_DETECTOR) || state.is(BlockTags.ALL_HANGING_SIGNS)) found.add(pos);
                }
            }
        }
        return found;
    }

    private static List<BlockPos> lamp(WorldGenLevel world, ChunkPos chunk, BlockPos detector) {
        var base = detector.below(6);
        if (!DecorationPlanner.existingLamp(world, base)
                || !world.getBlockState(base.above(2)).is(world.getBlockState(base.above(3)).getBlock())) {
            return List.of();
        }
        var parts = new ArrayList<BlockPos>(11);
        for (var side : Direction.Plane.HORIZONTAL) {
            var shade = detector.below().relative(side);
            if (!ConstructionChunkBounds.contains(chunk, shade)) continue;
            var state = world.getBlockState(shade);
            if (state.is(BlockTags.WOODEN_TRAPDOORS)
                    && state.getValue(BlockStateProperties.HORIZONTAL_FACING) == side
                    && state.getValue(BlockStateProperties.HALF) == Half.TOP) parts.add(shade);
        }
        // 单独的红石装置或缺失全部灯罩的柱子没有足够的归属证据。
        if (parts.isEmpty()) return List.of();
        for (int dy = 0; dy <= 6; dy++) parts.add(detector.below(dy));
        return parts;
    }

    private static List<BlockPos> signPost(WorldGenLevel world, ChunkPos chunk, BlockPos sign) {
        var beam = sign.above();
        var fence = world.getBlockState(beam);
        if (!fence.is(BlockTags.FENCES)) return List.of();
        for (var side : Direction.Plane.HORIZONTAL) {
            var head = beam.relative(side);
            if (!ConstructionChunkBounds.contains(chunk, head)) continue;
            if (world.getBlockState(head).is(fence.getBlock())
                    && world.getBlockState(head.below()).is(fence.getBlock())
                    && world.getBlockState(head.below(2)).is(fence.getBlock())
                    && world.getBlockState(head.below(3)).is(fence.getBlock())) {
                return List.of(sign, beam, head, head.below(), head.below(2), head.below(3));
            }
        }
        return List.of();
    }

    private static boolean intersects(ConstructionStationWork.Inputs inputs, int[] profile, List<BlockPos> parts) {
        var masks = inputs.spanMasks();
        for (int n = 0; n < inputs.slice().segmentCount(); n++) {
            int i = inputs.slice().segmentIndexAt(n);
            if (masks.networkReuseAt(i) || masks.protectedGapAt(i)
                    || inputs.skipSegments() != null && inputs.skipSegments()[i]) continue;
            int y = profile[i];
            int height = masks.tunnelAt(i) ? inputs.cfg().tunnelClearHeight()
                    : inputs.isBridge()[i] ? inputs.cfg().roadClearHeight()
                    : RoadConstructionSafety.MAX_OPEN_CROSS_SECTION_CUT_DEPTH;
            for (var part : parts) {
                if (part.getY() < y - 1 || part.getY() >= y + height) continue;
                for (var column : inputs.segments().get(i).positions()) {
                    if (column.getX() == part.getX() && column.getZ() == part.getZ()) return true;
                }
            }
        }
        return false;
    }

    private static boolean protectedPart(WorldGenLevel world, RoadData road, BlockPos pos) {
        var state = world.getBlockState(pos);
        return !state.getFluidState().isEmpty() || state.is(BlockTags.FEATURES_CANNOT_REPLACE)
                || GreatWallRoadGuard.blocksFor(GreatWallRoadGuard.Ch.CUT, pos.getX(), pos.getY(), pos.getZ())
                || RoadConstructionSafety.isProtectedPreparedLocation(world, pos, road);
    }
}
