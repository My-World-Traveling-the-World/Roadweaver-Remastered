/* 文件职责：只读解码存档区块高度图、流体及群系，导出共享寻路回放使用的地形CSV与来源摘要。 */
package net.shiroha233.roadweaver.tuning;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/** 参数依次为区域文件、输出CSV、起点X、起点Z、宽度和深度，输入存档全程只读。 */
public final class SavedTerrainExport {
    private SavedTerrainExport() {}

    /** 建造范围取自完整区块的方块节，最高地表列和额外光照节都不能用作世界上界。 */
    record BuildRange(int minY, int maxYExclusive) {
        static final BuildRange DEFAULT = new BuildRange(-64, 320);

        BuildRange {
            if (minY >= maxYExclusive) throw new IllegalArgumentException("存档建造高度范围为空");
        }

        static BuildRange read(Path csv, String digest) throws IOException {
            Path source = Path.of(csv + ".source.json");
            // 手写地形和早期导出没有建造范围，沿用原回放的主世界高度。
            if (Files.notExists(source)) return DEFAULT;
            var metadata = com.google.gson.JsonParser.parseString(Files.readString(source)).getAsJsonObject();
            if (!metadata.has("buildRange")) return DEFAULT;
            if (!metadata.has("csvSha256") || !digest.equals(metadata.get("csvSha256").getAsString())) {
                throw new IOException("地形 CSV 与建造高度来源不匹配 " + csv);
            }
            return new com.google.gson.Gson().fromJson(metadata.getAsJsonObject("buildRange"), BuildRange.class);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 6) throw new IllegalArgumentException("需要区域文件、CSV、起点X/Z及宽度/深度六个参数");
        Path region = Path.of(args[0]), output = Path.of(args[1]);
        int minX = Integer.parseInt(args[2]), minZ = Integer.parseInt(args[3]);
        int width = Integer.parseInt(args[4]), depth = Integer.parseInt(args[5]);
        String[] coordinates = region.getFileName().toString().split("\\.");
        int regionX = Integer.parseInt(coordinates[1]), regionZ = Integer.parseInt(coordinates[2]);
        if (width <= 0 || depth <= 0 || minX >> 9 != regionX || minZ >> 9 != regionZ
                || (minX + width - 1) >> 9 != regionX || (minZ + depth - 1) >> 9 != regionZ) {
            throw new IllegalArgumentException("导出范围必须完整落在指定区域内");
        }
        byte[] bytes = Files.readAllBytes(region);
        Map<Long, Chunk> chunks = new HashMap<>();
        BuildRange buildRange = null;
        int minHeight = Integer.MAX_VALUE, maxHeight = Integer.MIN_VALUE, waterColumns = 0;
        try (var writer = Files.newBufferedWriter(output)) {
            writer.write("x,z,surfaceY,groundY,isWater,waterDepth,biome\n");
            for (int z = minZ; z < minZ + depth; z++) {
                for (int x = minX; x < minX + width; x++) {
                    long key = ((long)(x >> 4) << 32) ^ ((z >> 4) & 0xffffffffL);
                    Chunk chunk = chunks.get(key);
                    if (chunk == null) {
                        chunk = readChunk(bytes, x >> 4, z >> 4);
                        if (buildRange != null && !buildRange.equals(chunk.range())) {
                            throw new IOException("存档区块的建造高度范围不一致 " + (x >> 4) + "," + (z >> 4));
                        }
                        buildRange = chunk.range();
                        chunks.put(key, chunk);
                    }
                    int column = (x & 15) + (z & 15) * 16;
                    int surface = chunk.height("WORLD_SURFACE", column);
                    boolean water = chunk.water(x, surface, z);
                    int ground = chunk.height(water ? "OCEAN_FLOOR" : "MOTION_BLOCKING_NO_LEAVES", column);
                    int waterDepth = water ? Math.max(0, surface - ground) : 0;
                    writer.write(x + "," + z + "," + surface + "," + ground + "," + water + "," + waterDepth
                            + "," + chunk.biome(x, ground, z) + "\n");
                    minHeight = Math.min(minHeight, ground);
                    maxHeight = Math.max(maxHeight, ground + waterDepth);
                    if (water) waterColumns++;
                }
            }
        }
        var source = Map.of("region", region.getFileName().toString(), "regionSha256", sha256(bytes),
                "csvSha256", sha256(Files.readAllBytes(output)), "bounds", new int[]{minX, minZ, width, depth},
                "chunks", chunks.size(), "waterColumns", waterColumns, "heightRange", new int[]{minHeight, maxHeight},
                "buildRange", buildRange, "model", "saved-heightmaps-with-existing-structures");
        Files.writeString(Path.of(output + ".source.json"),
                new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(source) + "\n");
        System.out.println("[SAVED-TERRAIN] " + new com.google.gson.Gson().toJson(source));
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    public static CompoundTag readRoot(byte[] region, int chunkX, int chunkZ) throws IOException {
        var buffer = ByteBuffer.wrap(region);
        int entry = buffer.getInt(((chunkX & 31) + (chunkZ & 31) * 32) * 4);
        if (entry == 0) throw new IOException("范围内区块尚未保存 " + chunkX + "," + chunkZ);
        int offset = (entry >>> 8) * 4096;
        int length = buffer.getInt(offset);
        var compressed = new ByteArrayInputStream(region, offset + 5, length - 1);
        var decoded = switch (region[offset + 4] & 0xff) {
            case 1 -> new GZIPInputStream(compressed);
            case 2 -> new InflaterInputStream(compressed);
            case 3 -> compressed;
            default -> throw new IOException("区域压缩方式不支持 " + (region[offset + 4] & 0xff));
        };
        try (var input = new DataInputStream(decoded)) { return NbtIo.read(input); }
    }

    public static Chunk readChunk(byte[] region, int chunkX, int chunkZ) throws IOException {
        var root = readRoot(region, chunkX, chunkZ);
        if (!"minecraft:full".equals(root.getString("Status"))) {
            throw new IOException("区块尚未完成地形生成 " + chunkX + "," + chunkZ);
        }
        return decodeChunk(root);
    }

    static Chunk decodeChunk(CompoundTag root) {
        Map<Integer, CompoundTag> sections = new HashMap<>();
        for (var tag : root.getList("sections", 10)) {
            var section = (CompoundTag)tag;
            if (!section.contains("block_states")) continue;
            sections.put((int)section.getByte("Y"), section);
        }
        int minY = root.getInt("yPos") * 16;
        int maxY = (sections.keySet().stream().mapToInt(Integer::intValue).max().orElseThrow() + 1) * 16;
        int bits = 32 - Integer.numberOfLeadingZeros(maxY - minY);
        return new Chunk(root.getCompound("Heightmaps"), sections, new BuildRange(minY, maxY), bits);
    }

    /** 高度图及调色板采用不跨long边界的打包格式，位宽随存档高度和调色板变化。 */
    static int unpack(long[] packed, int bits, int index) {
        int perLong = 64 / bits;
        return (int)(packed[index / perLong] >>> ((index % perLong) * bits) & ((1L << bits) - 1));
    }

    public record Chunk(CompoundTag heights, Map<Integer, CompoundTag> sections, BuildRange range, int bits) {
        public int height(String type, int column) throws IOException {
            long[] packed = heights.getLongArray(type);
            if (packed.length == 0) throw new IOException("存档缺少高度图 " + type);
            return range.minY() + unpack(packed, bits, column) - 1;
        }

        public CompoundTag blockState(int x, int y, int z) {
            var states = sections.get(y >> 4).getCompound("block_states");
            var palette = states.getList("palette", 10);
            int index = (x & 15) + (z & 15) * 16 + (y & 15) * 256;
            int paletteIndex = palette.size() == 1 ? 0 : unpack(states.getLongArray("data"),
                    Math.max(4, 32 - Integer.numberOfLeadingZeros(palette.size() - 1)), index);
            return palette.getCompound(paletteIndex);
        }

        public boolean water(int x, int y, int z) {
            var state = blockState(x, y, z);
            return switch (state.getString("Name")) {
                case "minecraft:water", "minecraft:bubble_column", "minecraft:kelp", "minecraft:kelp_plant",
                        "minecraft:seagrass", "minecraft:tall_seagrass" -> true;
                default -> "true".equals(state.getCompound("Properties").getString("waterlogged"));
            };
        }

        String biome(int x, int y, int z) {
            var biomes = sections.get(y >> 4).getCompound("biomes");
            var palette = biomes.getList("palette", 8);
            int index = ((x & 15) >> 2) + ((z & 15) >> 2) * 4 + ((y & 15) >> 2) * 16;
            int paletteIndex = palette.size() == 1 ? 0 : unpack(biomes.getLongArray("data"),
                    Math.max(1, 32 - Integer.numberOfLeadingZeros(palette.size() - 1)), index);
            return palette.getString(paletteIndex);
        }
    }
}
