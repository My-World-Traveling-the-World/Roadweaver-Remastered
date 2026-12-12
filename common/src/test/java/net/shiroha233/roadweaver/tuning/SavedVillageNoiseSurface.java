/* 文件职责：从同种子、同村庄布局的历史副本读取噪声阶段地表，按列核对重复来源。 */
package net.shiroha233.roadweaver.tuning;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

/** 每次只处理一座村庄，完整区块与未生成完的区块使用各自存档的高度范围。 */
final class SavedVillageNoiseSurface {
    private final Map<Long, List<SavedTerrainExport.Chunk>> sources = new HashMap<>();

    static long seed(Path level) throws IOException {
        var settings = NbtIo.readCompressed(level, NbtAccounter.unlimitedHeap()).getCompound("Data")
                .getCompound("WorldGenSettings");
        if (!settings.contains("seed", 4)) throw new IOException("存档缺少世界种子 " + level);
        return settings.getLong("seed");
    }

    private static boolean samePieces(ListTag expected, ListTag actual) {
        if (expected.size() != actual.size()) return false;
        for (int i = 0; i < expected.size(); i++) {
            var a = expected.getCompound(i);
            var b = actual.getCompound(i);
            for (String field : List.of("PosX", "PosY", "PosZ", "rotation")) {
                if (!java.util.Objects.equals(a.get(field), b.get(field))) return false;
            }
            var first = a.getCompound("pool_element");
            var second = b.getCompound("pool_element");
            if (!first.getString("location").equals(second.getString("location"))
                    || !first.getString("projection").equals(second.getString("projection"))) return false;
        }
        return true;
    }

    /** 仅读取模板覆盖到的区块，区块缺失时留空，避免把未生成区块的空高度当成地面。 */
    void load(Path archive, String copy, String village, ChunkPos start, ListTag pieces, Map<String, String> digests)
            throws Exception {
        var directory = archive.resolve(copy).resolve("world/region");
        var regions = new HashMap<String, byte[]>();
        var root = root(directory, regions, start.x, start.z);
        if (root == null) return;
        var other = root.getCompound("structures").getCompound("starts").getCompound(village);
        if (!samePieces(pieces, other.getList("Children", 10))) return;
        var visited = new java.util.HashSet<Long>();
        for (int i = 0; i < pieces.size(); i++) {
            var piece = pieces.getCompound(i);
            if (!"terrain_matching".equals(piece.getCompound("pool_element").getString("projection"))) continue;
            var box = BoundingBox.CODEC.parse(NbtOps.INSTANCE, piece.get("BB")).getOrThrow();
            for (int x = box.minX() >> 4; x <= box.maxX() >> 4; x++) {
                for (int z = box.minZ() >> 4; z <= box.maxZ() >> 4; z++) {
                    long key = ChunkPos.asLong(x, z);
                    if (!visited.add(key)) continue;
                    var tag = root(directory, regions, x, z);
                    if (tag == null || !"minecraft:noise".equals(tag.getString("Status"))) continue;
                    if (tag.getCompound("Heightmaps").getLongArray("WORLD_SURFACE_WG").length == 0) continue;
                    sources.computeIfAbsent(key, ignored -> new ArrayList<>()).add(SavedTerrainExport.decodeChunk(tag));
                }
            }
        }
        for (var region : regions.entrySet()) {
            String name = copy + "/" + region.getKey();
            digests.put(name, SavedVillageTemplateReplay.sha256(region.getValue()));
        }
    }

    private static CompoundTag root(Path directory, Map<String, byte[]> regions, int x, int z) throws IOException {
        String file = "r." + (x >> 5) + "." + (z >> 5) + ".mca";
        byte[] data = regions.get(file);
        if (data == null) {
            if (!Files.exists(directory.resolve(file))) return null;
            data = Files.readAllBytes(directory.resolve(file));
            regions.put(file, data);
        }
        int offset = ((x & 31) + (z & 31) * 32) * 4;
        if (ByteBuffer.wrap(data).getInt(offset) == 0) return null;
        return SavedTerrainExport.readRoot(data, x, z);
    }

    /** 原版重力处理器把模板局部高度加到顶块高度。重复样本高度不同的列不能用于配对。 */
    BlockPos landing(BlockPos position, int localY) throws IOException {
        var chunks = sources.get(ChunkPos.asLong(position));
        if (chunks == null) return null;
        int column = (position.getX() & 15) + (position.getZ() & 15) * 16;
        int y = chunks.getFirst().height("WORLD_SURFACE_WG", column);
        if (y < chunks.getFirst().range().minY()) return null;
        for (int i = 1; i < chunks.size(); i++) {
            if (chunks.get(i).height("WORLD_SURFACE_WG", column) != y) return null;
        }
        return position.atY(y + localY);
    }
}
