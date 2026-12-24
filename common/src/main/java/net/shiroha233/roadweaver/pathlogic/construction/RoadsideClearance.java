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
import java.util.Iterator;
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

    /** 同步生成完整清退，补建入口使用同一游标分列让出。 */
    public static void clear(WorldGenLevel world, ConstructionStationWork.Inputs inputs, int[] profile) {
        var cursor = prepare(world, inputs, profile);
        while (!cursor.advance()) {
            // 清退全部完成后才进入路基预检，保留旧灯整件让路的顺序。
        }
    }

    /** 仅创建状态，不在切片准备阶段扫描整条路幅。 */
    public static Cursor prepare(WorldGenLevel world, ConstructionStationWork.Inputs inputs, int[] profile) {
        return new Cursor(world, inputs, profile);
    }

    /** 每次处理一列或一件装饰，世界生成区也能在扫描空路幅时让出施工预算。 */
    public static final class Cursor {
        private final WorldGenLevel world;
        private final ConstructionStationWork.Inputs inputs;
        private final int[] profile;
        private final java.util.Set<BlockPos> visited = new java.util.HashSet<>();
        private Iterator<BlockPos> entities;
        private int stationOffset;
        private int columnOffset;
        private boolean complete;

        private Cursor(WorldGenLevel world, ConstructionStationWork.Inputs inputs, int[] profile) {
            this.world = world;
            this.inputs = inputs;
            this.profile = profile;
        }

        public boolean advance() {
            if (complete) return true;
            try {
                if (world instanceof ServerLevel level) {
                    if (entities == null) {
                        var bounds = inputs.currentChunk();
                        var chunk = level.getChunkSource().getChunkNow(bounds.x, bounds.z);
                        entities = chunk == null ? List.<BlockPos>of().iterator()
                                : List.copyOf(chunk.getBlockEntitiesPos()).iterator();
                    }
                    if (entities.hasNext()) clearDecoration(world, inputs, profile, entities.next());
                    else complete = true;
                } else {
                    scanColumn();
                }
            } catch (RuntimeException failure) {
                ConstructionStationWork.handleDecorationFailure(inputs, "旧装饰扫描", failure);
                complete = true;
            }
            return complete;
        }

        private void scanColumn() {
            var slice = inputs.slice();
            while (stationOffset < slice.segmentCount()) {
                int i = slice.segmentIndexAt(stationOffset);
                var columns = inputs.segments().get(i).positions();
                if (inputs.spanMasks().networkReuseAt(i) || inputs.spanMasks().protectedGapAt(i)
                        || inputs.skipSegments() != null && inputs.skipSegments()[i] || columnOffset >= columns.size()) {
                    stationOffset++;
                    columnOffset = 0;
                    continue;
                }
                var column = columns.get(columnOffset++);
                if (!ConstructionChunkBounds.contains(inputs.currentChunk(), column)) continue;
                for (int y = Math.max(world.getMinBuildHeight(), profile[i] - 1);
                     y < Math.min(world.getMaxBuildHeight(), profile[i]
                             + RoadConstructionSafety.MAX_OPEN_CROSS_SECTION_CUT_DEPTH); y++) {
                    var pos = column.atY(y);
                    if (!visited.add(pos)) continue;
                    var state = world.getBlockState(pos);
                    if (state.is(Blocks.DAYLIGHT_DETECTOR) || state.is(BlockTags.ALL_HANGING_SIGNS)) {
                        clearDecoration(world, inputs, profile, pos);
                    }
                }
                return;
            }
            complete = true;
        }
    }

    private static void clearDecoration(WorldGenLevel world, ConstructionStationWork.Inputs inputs,
                                        int[] profile, BlockPos pos) {
        try {
            var parts = decorationParts(world, inputs.currentChunk(), pos);
            if (parts.isEmpty() || !intersects(inputs, profile, parts)) return;
            if (parts.stream().anyMatch(part -> protectedPart(world, inputs.data(), part))) return;
            for (BlockPos part : parts) {
                world.setBlock(part, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS | Block.UPDATE_SUPPRESS_DROPS);
            }
        } catch (RuntimeException failure) {
            // 单件识别或清退失败继续处理其余装饰，取消与延期仍由统一异常边界传播。
            ConstructionStationWork.handleDecorationFailure(inputs, "旧装饰清退 pos=" + pos, failure);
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
