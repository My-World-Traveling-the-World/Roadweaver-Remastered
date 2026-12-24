/* 文件职责：同批路线共享传送石区块扫描，按各自走廊取得真实占地。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.longs.LongSets;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.LongFunction;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathlogic.construction.SavedRoadChunks;

final class LoadedWaystoneObstacles {
    private final Map<StructureConnection, LongSet> corridors = new HashMap<>();
    private final Long2ObjectOpenHashMap<Set<OwnedStructureBox>> byChunk = new Long2ObjectOpenHashMap<>();

    private static LongSet corridor(StructureConnection connection) {
        var line = new LinkedHashSet<Long>();
        PathCorridorBuilder.addChunkLine(line, connection.from().getX() >> 4, connection.from().getZ() >> 4,
                connection.to().getX() >> 4, connection.to().getZ() >> 4);
        return PathCorridorBuilder.expandPathChunks(line, LongSets.emptySet());
    }

    /** 只有实时与存档占地均已归并的同一走廊，才能成为后续快照的覆盖凭据。 */
    LongSet coveredChunks(StructureConnection connection) {
        return LongSets.unmodifiable(corridors.get(connection));
    }

    /** 服务端线程先固定实时状态。空集合表示已确认无传送石，只有未加载的区块记为 null。 */
    void capture(StructureConnection connection, LongFunction<Set<OwnedStructureBox>> readLive) {
        capture(connection, corridor(connection), readLive);
    }

    /** 改线按真实新增走廊补查，不能继续把两端弦线当成绕行段的传送石证据。 */
    void capture(StructureConnection connection, Collection<Long> chunks,
            LongFunction<Set<OwnedStructureBox>> readLive) {
        var covered = corridors.computeIfAbsent(connection,
                ignored -> new it.unimi.dsi.fastutil.longs.LongOpenHashSet());
        covered.addAll(chunks);
        for (long key : chunks) {
            if (!byChunk.containsKey(key)) byChunk.put(key, readLive.apply(key));
        }
    }

    /** 同一批在单个预测任务中逐路补读。只保留占地，避免把全网区块数据同时留在内存里。 */
    Set<OwnedStructureBox> resolve(StructureConnection connection,
            Function<Collection<Long>, Map<Long, Set<OwnedStructureBox>>> readSaved) {
        var result = new HashSet<OwnedStructureBox>();
        var missing = new LongArrayList();
        for (long key : corridors.computeIfAbsent(connection, LoadedWaystoneObstacles::corridor)) {
            var boxes = byChunk.get(key);
            if (boxes == null) missing.add(key);
            else result.addAll(boxes);
        }
        if (!missing.isEmpty()) {
            var saved = readSaved.apply(missing);
            for (long key : missing) {
                var boxes = saved.getOrDefault(key, Set.of());
                byChunk.put(key, boxes);
                result.addAll(boxes);
            }
        }
        return Set.copyOf(result);
    }

    static Map<Long, Set<OwnedStructureBox>> fromStorage(ServerLevel level, Collection<Long> keys) {
        var result = new HashMap<Long, Set<OwnedStructureBox>>();
        for (var entry : SavedRoadChunks.read(level, keys).entrySet()) {
            var chunk = entry.getValue();
            for (var value : chunk.blockEntities()) {
                var entity = (net.minecraft.nbt.CompoundTag) value;
                var id = entity.getString("id");
                if (!id.startsWith("waystones:")) continue;
                var position = new BlockPos(entity.getInt("x"), entity.getInt("y"), entity.getInt("z"));
                var state = chunk.state(position.getX(), position.getY(), position.getZ());
                var above = chunk.state(position.getX(), position.getY() + 1, position.getZ());
                result.computeIfAbsent(entry.getKey(), ignored -> new HashSet<>())
                        .add(box(entry.getKey(), id, position, state, above));
            }
        }
        return result;
    }

    static Set<OwnedStructureBox> fromLoadedChunk(ServerLevel level, long key) {
        var chunk = level.getChunkSource().getChunkNow(ChunkPos.getX(key), ChunkPos.getZ(key));
        if (chunk == null) return null;
        var result = new HashSet<OwnedStructureBox>();
        for (var position : chunk.getBlockEntities().keySet()) {
            var state = chunk.getBlockState(position);
            var id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
            if (!"waystones".equals(id.getNamespace())) continue;
            result.add(box(key, id.toString(), position.immutable(), state, chunk.getBlockState(position.above())));
        }
        return Set.copyOf(result);
    }

    /** 两格传送石只有下半部带方块实体，实时区块和存档都要包含同材质的上半部。 */
    private static OwnedStructureBox box(long key, String id, BlockPos position, BlockState state, BlockState above) {
        var blocks = above.is(state.getBlock()) ? Map.of(position, state, position.above(), above)
                : Map.of(position, state);
        return new OwnedStructureBox(new StructureOwnerKey(key, id),
                new BoundingBox(position.getX(), position.getY(), position.getZ(),
                        position.getX(), position.getY() + blocks.size() - 1, position.getZ()),
                PieceOccupancy.fromBlocks(blocks));
    }
}
