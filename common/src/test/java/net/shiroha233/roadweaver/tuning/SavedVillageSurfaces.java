/* 文件职责：从同种子、同村庄布局的历史副本读取噪声和雕刻阶段地表，按阶段核对重复来源。 */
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
final class SavedVillageSurfaces {
    private final Map<Long, List<SavedTerrainExport.Chunk>> noise = new HashMap<>();
    private final Map<Long, List<SavedTerrainExport.Chunk>> carvers = new HashMap<>();
    private final Map<Long, Map<String, SavedTerrainExport.Chunk>> decorated = new HashMap<>();

    record Sample(BlockPos landing, List<SavedTerrainExport.Chunk> copies) {
        SavedTerrainExport.Chunk chunk() {
            return copies.getFirst();
        }

        /** CTOV 的位置条件精确匹配水方块。高度相同的副本仍可能在水陆上有分歧。 */
        Boolean water(BlockPos pos) {
            Boolean agreed = null;
            for (var copy : copies) {
                var state = copy.blockState(pos.getX(), pos.getY(), pos.getZ());
                boolean water = state.getString("Name").equals("minecraft:water");
                if (agreed != null && agreed != water) return null;
                agreed = water;
            }
            return agreed;
        }
    }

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
            var box = BoundingBox.CODEC.parse(NbtOps.INSTANCE, piece.get("BB")).getOrThrow();
            for (int x = box.minX() >> 4; x <= box.maxX() >> 4; x++) {
                for (int z = box.minZ() >> 4; z <= box.maxZ() >> 4; z++) {
                    long key = ChunkPos.asLong(x, z);
                    if (!visited.add(key)) continue;
                    var tag = root(directory, regions, x, z);
                    if (tag == null) continue;
                    String status = tag.getString("Status");
                    if (status.equals("minecraft:initialize_light") || status.equals("minecraft:full")) {
                        decorated.computeIfAbsent(key, ignored -> new HashMap<>())
                                .put(copy + " " + status, SavedTerrainExport.decodeChunk(tag));
                        continue;
                    }
                    var sources = switch (status) {
                        case "minecraft:noise" -> noise;
                        case "minecraft:carvers" -> carvers;
                        default -> null;
                    };
                    if (sources == null) continue;
                    sources.computeIfAbsent(key, ignored -> new ArrayList<>()).add(SavedTerrainExport.decodeChunk(tag));
                }
            }
        }
        for (var region : regions.entrySet()) {
            String name = copy + "/" + region.getKey();
            digests.put(name, SavedVillageTemplateReplay.sha256(region.getValue()));
        }
    }

    /** 各副本独立生成，保留副本名和区块状态，只列出同坐标出现不同落块的截面。 */
    void compareCopies(BlockPos pos, CompoundTag seen, Map<String, String> context) {
        var copies = decorated.get(ChunkPos.asLong(pos));
        if (copies == null) return;
        copies.forEach((source, chunk) -> {
            var state = chunk.blockState(pos.getX(), pos.getY(), pos.getZ());
            if (!state.equals(seen)) context.put(source, state.toString());
        });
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

    Sample noise(BlockPos pos, int localY) throws IOException {
        return sample(noise.get(ChunkPos.asLong(pos)), "WORLD_SURFACE_WG", pos, localY);
    }

    Sample carvers(BlockPos pos, int localY) throws IOException {
        return sample(carvers.get(ChunkPos.asLong(pos)), "WORLD_SURFACE", pos, localY);
    }

    /** 只在两阶段都无法配对时列出原始顶面，缺少阶段键表示该阶段没有区块副本。 */
    Map<String, List<Integer>> unmatchedHeights(BlockPos pos) throws IOException {
        long key = ChunkPos.asLong(pos);
        var result = new java.util.TreeMap<String, List<Integer>>();
        for (var chunk : noise.getOrDefault(key, List.of())) {
            result.computeIfAbsent("noise", ignored -> new ArrayList<>()).add(height(chunk, "WORLD_SURFACE_WG", pos));
        }
        for (var chunk : carvers.getOrDefault(key, List.of())) {
            result.computeIfAbsent("carvers", ignored -> new ArrayList<>()).add(height(chunk, "WORLD_SURFACE", pos));
        }
        return result;
    }

    /** 原版重力处理器把模板局部高度加到顶块高度。只排除同阶段副本间高度冲突的列。 */
    private static Sample sample(List<SavedTerrainExport.Chunk> chunks, String type, BlockPos pos, int localY)
            throws IOException {
        if (chunks == null) return null;
        int y = height(chunks.getFirst(), type, pos);
        if (y < chunks.getFirst().range().minY()) return null;
        for (int i = 1; i < chunks.size(); i++) {
            if (height(chunks.get(i), type, pos) != y) return null;
        }
        return new Sample(pos.atY(y + localY), chunks);
    }

    /** 部分雕刻阶段的存档尚未保存高度图。按含水地表口径从最高非空区段向下找顶块。 */
    private static int height(SavedTerrainExport.Chunk chunk, String type, BlockPos pos) throws IOException {
        int x = pos.getX(), z = pos.getZ();
        if (chunk.heights().getLongArray(type).length != 0) {
            return chunk.height(type, (x & 15) + (z & 15) * 16);
        }
        int bottom = chunk.range().minY();
        if (!type.equals("WORLD_SURFACE")) return bottom - 1;
        for (int section = (chunk.range().maxYExclusive() >> 4) - 1; section >= bottom >> 4; section--) {
            var data = chunk.sections().get(section);
            if (data == null) continue;
            var palette = data.getCompound("block_states").getList("palette", 10);
            if (palette.size() == 1 && air(palette.getCompound(0))) continue;
            for (int y = section * 16 + 15; y >= section * 16; y--) {
                if (!air(chunk.blockState(x, y, z))) return y;
            }
        }
        return bottom - 1;
    }

    private static boolean air(CompoundTag state) {
        return switch (state.getString("Name")) {
            case "minecraft:air", "minecraft:cave_air", "minecraft:void_air" -> true;
            default -> false;
        };
    }
}
