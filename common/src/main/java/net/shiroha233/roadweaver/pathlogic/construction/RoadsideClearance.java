/* 文件职责：铺路前让旧路灯和路牌退出新路幅，保留未确认归属的方块实体。 */
package net.shiroha233.roadweaver.pathlogic.construction;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.HangingSignBlockEntity;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.chunk.LevelChunk;
import net.shiroha233.roadweaver.compat.GreatWallRoadGuard;
import net.shiroha233.roadweaver.decoration.system.DecorationPlanner;
import net.shiroha233.roadweaver.decoration.text.SignTextService;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;

import java.util.ArrayList;
import java.util.List;

public final class RoadsideClearance {
    private RoadsideClearance() {}

    /** 仅补建时遍历已加载区块的方块实体。先确认整件装饰，再拆除，避免高灯柱被当作地面。 */
    public static void clear(WorldGenLevel world, ConstructionStationWork.Inputs inputs, int[] profile) {
        if (!(world instanceof ServerLevel level)) return;
        var bounds = inputs.currentChunk();
        var chunk = level.getChunkSource().getChunkNow(bounds.x, bounds.z);
        if (chunk == null) return;
        for (BlockPos pos : chunk.getBlockEntitiesPos()) {
            var state = chunk.getBlockState(pos);
            List<BlockPos> parts;
            if (state.is(Blocks.DAYLIGHT_DETECTOR) && state.getValue(BlockStateProperties.INVERTED)) {
                parts = lamp(level, chunk, pos);
            } else if (state.is(BlockTags.ALL_HANGING_SIGNS)
                    && chunk.getBlockEntity(pos) instanceof HangingSignBlockEntity sign
                    && SignTextService.isRoadSign(level, sign)) {
                parts = signPost(chunk, pos);
            } else {
                continue;
            }
            if (parts.isEmpty() || !intersects(inputs, profile, parts)) continue;
            if (parts.stream().anyMatch(part -> protectedPart(level, inputs, part))) continue;
            for (BlockPos part : parts) {
                level.setBlock(part, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS | Block.UPDATE_SUPPRESS_DROPS);
            }
        }
    }

    private static List<BlockPos> lamp(ServerLevel level, LevelChunk chunk, BlockPos detector) {
        var base = detector.below(6);
        if (!DecorationPlanner.existingLamp(level, base)
                || !chunk.getBlockState(base.above(2)).is(chunk.getBlockState(base.above(3)).getBlock())) {
            return List.of();
        }
        var parts = new ArrayList<BlockPos>(11);
        for (var side : Direction.Plane.HORIZONTAL) {
            var shade = detector.below().relative(side);
            if (!ConstructionChunkBounds.contains(chunk.getPos(), shade)) continue;
            var state = chunk.getBlockState(shade);
            if (state.is(BlockTags.WOODEN_TRAPDOORS)
                    && state.getValue(BlockStateProperties.HORIZONTAL_FACING) == side
                    && state.getValue(BlockStateProperties.HALF) == Half.TOP) parts.add(shade);
        }
        // 单独的红石装置或缺失全部灯罩的柱子没有足够的归属证据。
        if (parts.isEmpty()) return List.of();
        for (int dy = 0; dy <= 6; dy++) parts.add(detector.below(dy));
        return parts;
    }

    private static List<BlockPos> signPost(LevelChunk chunk, BlockPos sign) {
        var beam = sign.above();
        var fence = chunk.getBlockState(beam);
        if (!fence.is(BlockTags.FENCES)) return List.of();
        for (var side : Direction.Plane.HORIZONTAL) {
            var head = beam.relative(side);
            if (!ConstructionChunkBounds.contains(chunk.getPos(), head)) continue;
            if (chunk.getBlockState(head).is(fence.getBlock())
                    && chunk.getBlockState(head.below()).is(fence.getBlock())
                    && chunk.getBlockState(head.below(2)).is(fence.getBlock())
                    && chunk.getBlockState(head.below(3)).is(fence.getBlock())) {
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

    private static boolean protectedPart(ServerLevel level, ConstructionStationWork.Inputs inputs, BlockPos pos) {
        var state = level.getBlockState(pos);
        return !state.getFluidState().isEmpty() || state.is(BlockTags.FEATURES_CANNOT_REPLACE)
                || GreatWallRoadGuard.blocksFor(GreatWallRoadGuard.Ch.CUT, pos.getX(), pos.getY(), pos.getZ())
                || RoadConstructionSafety.isProtectedPreparedLocation(level, pos, inputs.data());
    }
}
