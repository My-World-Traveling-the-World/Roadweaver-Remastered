/* 文件职责：把已加载的功能传送石纳入规划快照，施工前绕开其真实占地。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import it.unimi.dsi.fastutil.longs.LongSets;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathlogic.construction.SavedRoadChunks;

final class LoadedWaystoneObstacles {
    private LoadedWaystoneObstacles() {}

    /** 后台补读同一走廊内已保存、未加载的传送石，避免只有玩家附近的功能方块能参与规划。 */
    static Set<OwnedStructureBox> captureSaved(ServerLevel level, StructureConnection connection) {
        var line = new LinkedHashSet<Long>();
        PathCorridorBuilder.addChunkLine(line, connection.from().getX() >> 4, connection.from().getZ() >> 4,
                connection.to().getX() >> 4, connection.to().getZ() >> 4);
        var keys = new java.util.ArrayList<Long>();
        for (long key : PathCorridorBuilder.expandPathChunks(line, LongSets.emptySet())) {
            if (level.getChunkSource().getChunkNow(ChunkPos.getX(key), ChunkPos.getZ(key)) == null) keys.add(key);
        }
        var result = new HashSet<OwnedStructureBox>();
        for (var entry : SavedRoadChunks.read(level, keys).entrySet()) {
            var chunk = entry.getValue();
            for (var value : chunk.blockEntities()) {
                var entity = (net.minecraft.nbt.CompoundTag) value;
                if (!entity.getString("id").startsWith("waystones:")) continue;
                var position = new BlockPos(entity.getInt("x"), entity.getInt("y"), entity.getInt("z"));
                var state = chunk.state(position.getX(), position.getY(), position.getZ());
                var blocks = new java.util.HashMap<BlockPos, net.minecraft.world.level.block.state.BlockState>();
                blocks.put(position, state);
                var above = chunk.state(position.getX(), position.getY() + 1, position.getZ());
                if (above.is(state.getBlock())) blocks.put(position.above(), above);
                result.add(new OwnedStructureBox(new StructureOwnerKey(entry.getKey(), entity.getString("id")),
                        new BoundingBox(position.getX(), position.getY(), position.getZ(), position.getX(),
                                position.getY() + blocks.size() - 1, position.getZ()),
                        PieceOccupancy.fromBlocks(blocks)));
            }
        }
        return Set.copyOf(result);
    }

    /** 在提交规划的服务端线程读取现有区块，未加载处继续由结构模板快照预测。 */
    static Set<OwnedStructureBox> capture(ServerLevel level, StructureConnection connection) {
        var line = new LinkedHashSet<Long>();
        PathCorridorBuilder.addChunkLine(line, connection.from().getX() >> 4, connection.from().getZ() >> 4,
                connection.to().getX() >> 4, connection.to().getZ() >> 4);
        var result = new HashSet<OwnedStructureBox>();
        for (long key : PathCorridorBuilder.expandPathChunks(line, LongSets.emptySet())) {
            var chunk = level.getChunkSource().getChunkNow(ChunkPos.getX(key), ChunkPos.getZ(key));
            if (chunk == null) continue;
            for (var position : chunk.getBlockEntities().keySet()) {
                var state = chunk.getBlockState(position);
                var id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
                if (!"waystones".equals(id.getNamespace())) continue;
                var blocks = new java.util.HashMap<BlockPos, net.minecraft.world.level.block.state.BlockState>();
                blocks.put(position.immutable(), state);
                // 两格传送石只有下半部带方块实体，上半部也须进入真实占地。
                var above = chunk.getBlockState(position.above());
                if (above.is(state.getBlock())) blocks.put(position.above(), above);
                int top = position.getY() + blocks.size() - 1;
                result.add(new OwnedStructureBox(new StructureOwnerKey(key, id.toString()),
                        new BoundingBox(position.getX(), position.getY(), position.getZ(),
                                position.getX(), top, position.getZ()), PieceOccupancy.fromBlocks(Map.copyOf(blocks))));
            }
        }
        return Set.copyOf(result);
    }
}
