/* 文件职责：只读存档已有区块，向规划提供未加载处的实际地表与功能方块。 */
package net.shiroha233.roadweaver.pathlogic.construction;

import com.mojang.serialization.Codec;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.LongPredicate;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.status.ChunkStatus;

public final class SavedRoadChunks {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger("roadweaver");
    private SavedRoadChunks() {}

    /** 精采列键与区块键的布局不同，只在此处转换并剔除已有实时区块。 */
    public static Map<Long, Snapshot> readMissingColumns(ServerLevel level, Collection<Long> columns) {
        if (level.getChunkSource().chunkMap == null) return Map.of();
        var source = level.getChunkSource();
        return read(level, missingChunks(columns,
                key -> source.getChunkNow(ChunkPos.getX(key), ChunkPos.getZ(key)) != null));
    }

    /** 同一路幅常有数十列落在一个区块，先归并再按首次出现顺序各查一次。 */
    static Set<Long> missingChunks(Collection<Long> columns, LongPredicate loaded) {
        var keys = new LinkedHashSet<Long>();
        for (long column : columns) {
            int cx = (int) (column >> 32) >> 4, cz = (int) column >> 4;
            keys.add(ChunkPos.asLong(cx, cz));
        }
        keys.removeIf(loaded::test);
        return keys;
    }

    /** 使用服务器的区块存储队列，读取待写缓存和磁盘，不申请加载或生成区块。 */
    public static Map<Long, Snapshot> read(ServerLevel level, Collection<Long> keys) {
        return read(level, keys, ChunkStatus.FULL);
    }

    /** 雕刻结束的已有区块可以提前识别岩体，建筑和功能方块的快照仍须等到完整区块。 */
    static Map<Long, Snapshot> readGround(ServerLevel level, Collection<Long> keys) {
        return read(level, keys, ChunkStatus.CARVERS);
    }

    private static Map<Long, Snapshot> read(ServerLevel level, Collection<Long> keys, ChunkStatus minimum) {
        // CSV离线世界只提供地形端口，没有区块存储，继续使用调用方的原始精采。
        if (level.getChunkSource().chunkMap == null) return Map.of();
        var pending = new LinkedHashMap<Long, CompletableFuture<Optional<CompoundTag>>>();
        var storage = level.getChunkSource().chunkMap;
        for (long key : keys) pending.computeIfAbsent(key, k -> storage.read(new ChunkPos(k)));
        var result = new HashMap<Long, Snapshot>();
        for (var entry : pending.entrySet()) {
            var tag = entry.getValue().join();
            if (tag.isPresent() && supportsRead(tag.get(), minimum)) {
                result.put(entry.getKey(), new Snapshot(tag.get(), level.getMinBuildHeight(), level.getHeight()));
            }
        }
        if (!result.isEmpty()) LOGGER.info("【规划已读取存档现状，未加载区块】 [ROAD-SAVED-CHUNKS] requested={} minimum={} found={}",
                pending.size(), minimum, result.size());
        return result;
    }

    static boolean supportsRead(CompoundTag tag, ChunkStatus minimum) {
        var status = ChunkStatus.byName(tag.getString("Status"));
        return status != null && status.isOrAfter(minimum);
    }

    /** 本次读取独占解码缓存，不能把施工前的区块长期留给后续改稿。 */
    public static final class Snapshot {
        private static final Codec<PalettedContainer<BlockState>> STATES = PalettedContainer.codecRW(
                Block.BLOCK_STATE_REGISTRY, BlockState.CODEC, PalettedContainer.Strategy.SECTION_STATES,
                Blocks.AIR.defaultBlockState());
        private final CompoundTag tag;
        private final int minY;
        private final int bits;
        private SimpleBitStorage heights;
        private final Map<Integer, PalettedContainer<BlockState>> sections = new HashMap<>();

        public Snapshot(CompoundTag tag, int minY, int height) {
            this.tag = tag;
            this.minY = minY;
            this.bits = Mth.ceillog2(height + 1);
        }

        public net.minecraft.nbt.ListTag blockEntities() { return tag.getList("block_entities", Tag.TAG_COMPOUND); }

        public int ground(int x, int z) {
            // 只查功能方块的调用不会解码高度图。跨站共享只限这份只读快照。
            if (heights == null) {
                var maps = tag.getCompound("Heightmaps");
                String name = maps.contains("MOTION_BLOCKING_NO_LEAVES", Tag.TAG_LONG_ARRAY)
                        ? "MOTION_BLOCKING_NO_LEAVES" : "WORLD_SURFACE";
                if (!maps.contains(name, Tag.TAG_LONG_ARRAY)) return Integer.MIN_VALUE;
                heights = new SimpleBitStorage(bits, 256, maps.getLongArray(name));
            }
            int index = (x & 15) + ((z & 15) << 4);
            int top = minY + heights.get(index) - 1;
            if (!state(x, top, z).getFluidState().isEmpty()) return top + 1;
            for (int y = top; y >= Math.max(minY, top - 128); y--) {
                if (ConstructionGround.isGround(state(x, y, z))) return y + 1;
            }
            return Math.max(minY, top + 1);
        }

        public BlockState state(int x, int y, int z) {
            int sectionY = y >> 4;
            if (!sections.containsKey(sectionY)) {
                PalettedContainer<BlockState> states = null;
                for (var value : tag.getList("sections", Tag.TAG_COMPOUND)) {
                    var section = (CompoundTag) value;
                    if (section.getByte("Y") != sectionY || !section.contains("block_states", Tag.TAG_COMPOUND)) continue;
                    states = STATES.parse(NbtOps.INSTANCE, section.getCompound("block_states")).getOrThrow();
                    break;
                }
                sections.put(sectionY, states);
            }
            var states = sections.get(sectionY);
            return states == null ? Blocks.AIR.defaultBlockState() : states.get(x & 15, y & 15, z & 15);
        }
    }
}
