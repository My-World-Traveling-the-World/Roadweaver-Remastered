/* 文件职责：只读解码存档区块高度图、流体及群系，导出共享寻路回放使用的地形CSV与来源摘要。 */
package net.shiroha233.roadweaver.tuning;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/** 参数依次为区域文件、输出CSV、起点X、起点Z、宽度和深度，可追加 --allow-initialize-light 读取光照初始化阶段的地形。 */
public final class SavedTerrainExport {
    private SavedTerrainExport() {}

    private record ChunkSource(int chunkX, int chunkZ, String status) {}

    /** 建造范围取自存档的方块节，最高地表列和额外光照节都不能用作世界上界。 */
    record BuildRange(int minY, int maxYExclusive) {
        static final BuildRange DEFAULT = new BuildRange(-64, 320);

        BuildRange {
            if (minY >= maxYExclusive) throw new IllegalArgumentException("存档建造高度范围为空");
        }

        static BuildRange read(Path csv, String digest) throws IOException {
            Path source = Path.of(csv + ".source.json");
            // 手写地形可以没有来源文件。旧导出仅在列高与默认主世界兼容时沿用默认值。
            if (Files.notExists(source)) return DEFAULT;
            var metadata = com.google.gson.JsonParser.parseString(Files.readString(source)).getAsJsonObject();
            String expected = metadata.has("csvSha256") ? metadata.get("csvSha256").getAsString() : null;
            if ((expected != null || metadata.has("buildRange")) && !digest.equalsIgnoreCase(expected)) {
                throw new IOException("地形 CSV 与建造高度来源不匹配 " + csv);
            }
            var range = metadata.has("buildRange")
                    ? new com.google.gson.Gson().fromJson(metadata.getAsJsonObject("buildRange"), BuildRange.class)
                    : DEFAULT;
            if (metadata.has("heightRange")) {
                var heights = metadata.getAsJsonArray("heightRange");
                if (heights.get(0).getAsInt() < range.minY || heights.get(1).getAsInt() >= range.maxYExclusive) {
                    throw new IOException("列高 " + heights + " 超出 " + range + "，请从原存档重新导出含 buildRange 的地形 " + csv);
                }
            }
            return range;
        }
    }

    public static void main(String[] args) throws Exception {
        boolean allowInitializeLight = args.length == 7 && "--allow-initialize-light".equals(args[6]);
        if (args.length != 6 && !allowInitializeLight) {
            throw new IllegalArgumentException("需要区域文件、CSV、起点X/Z和宽度/深度，可追加 --allow-initialize-light");
        }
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
        int firstX = minX >> 4, firstZ = minZ >> 4;
        int columns = ((minX + width - 1) >> 4) - firstX + 1;
        int rows = ((minZ + depth - 1) >> 4) - firstZ + 1;
        var chunks = new Chunk[rows][columns];
        var earlyChunks = new ArrayList<ChunkSource>();
        BuildRange buildRange = null;
        // 先核对整片来源，再打开输出文件，避免遇到未完成区块时截断旧样本。
        for (int row = 0; row < rows; row++) {
            for (int column = 0; column < columns; column++) {
                int cx = firstX + column, cz = firstZ + row;
                var root = readRoot(bytes, cx, cz);
                var chunk = decodeForExport(root, cx, cz, allowInitializeLight);
                if (buildRange != null && !buildRange.equals(chunk.range())) {
                    throw new IOException("存档区块的建造高度范围不一致 " + cx + "," + cz);
                }
                buildRange = chunk.range();
                chunks[row][column] = chunk;
                String status = root.getString("Status");
                if (!"minecraft:full".equals(status)) earlyChunks.add(new ChunkSource(cx, cz, status));
            }
        }
        int minHeight = Integer.MAX_VALUE, maxHeight = Integer.MIN_VALUE, waterColumns = 0;
        try (var writer = Files.newBufferedWriter(output)) {
            writer.write("x,z,surfaceY,groundY,isWater,waterDepth,biome\n");
            for (int z = minZ; z < minZ + depth; z++) {
                for (int x = minX; x < minX + width; x++) {
                    Chunk chunk = chunks[(z >> 4) - firstZ][(x >> 4) - firstX];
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
                "chunks", rows * columns, "earlyChunks", earlyChunks,
                "waterColumns", waterColumns, "heightRange", new int[]{minHeight, maxHeight},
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
        return decodeForExport(readRoot(region, chunkX, chunkZ), chunkX, chunkZ, false);
    }

    private static Chunk decodeForExport(CompoundTag root, int chunkX, int chunkZ, boolean allowInitializeLight)
            throws IOException {
        String status = root.getString("Status");
        boolean full = "minecraft:full".equals(status);
        if (!full && !(allowInitializeLight && "minecraft:initialize_light".equals(status))) {
            throw new IOException("区块尚未完成地形生成 " + chunkX + "," + chunkZ + " " + status);
        }
        if (!root.contains("xPos", Tag.TAG_INT) || !root.contains("zPos", Tag.TAG_INT)
                || !root.contains("yPos", Tag.TAG_INT) || root.getInt("xPos") != chunkX || root.getInt("zPos") != chunkZ) {
            throw new IOException("区块坐标缺失或与区域索引不符 " + chunkX + "," + chunkZ);
        }
        var chunk = decodeChunk(root);
        if (full) return chunk;
        // 光照初始化时仅使用存档已经写出的三张高度图，不能拿生成中间态的高度图替代。
        int words = Math.ceilDiv(256, 64 / chunk.bits());
        for (var type : List.of("WORLD_SURFACE", "OCEAN_FLOOR", "MOTION_BLOCKING_NO_LEAVES")) {
            long[] packed = chunk.heights().getLongArray(type);
            if (packed.length != words) throw new IOException("存档高度图不完整 " + type + " " + chunkX + "," + chunkZ);
            for (int column = 0; column < 256; column++) {
                int y = chunk.height(type, column);
                if (!chunk.sections().containsKey(y >> 4)) {
                    throw new IOException("存档高度图指向缺失的方块节 " + type + " " + chunkX + "," + chunkZ);
                }
            }
        }
        return chunk;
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
