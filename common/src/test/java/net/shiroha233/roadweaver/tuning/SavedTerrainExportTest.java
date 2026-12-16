/* 文件职责：用最小区域文件核对只读地形导出的阶段开关、区块坐标、高度图和来源记录。 */
package net.shiroha233.roadweaver.tuning;

import com.google.gson.JsonParser;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.StringTag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SavedTerrainExportTest {
    @TempDir Path directory;

    @Test
    void oldExportNeedsAnExplicitBuildRangeOnlyWhenItsHeightsExceedTheDefault() throws Exception {
        Path csv = directory.resolve("old.csv");
        Path source = directory.resolve("old.csv.source.json");
        Files.writeString(source, """
                {"csvSha256":"abc","heightRange":[63,319]}
                """);
        assertEquals(SavedTerrainExport.BuildRange.DEFAULT, SavedTerrainExport.BuildRange.read(csv, "abc"));
        assertThrows(IOException.class, () -> SavedTerrainExport.BuildRange.read(csv, "changed"));
        for (String bounds : List.of("[63,1626]", "[-65,74]", "[63,320]")) {
            Files.writeString(source, """
                    {"csvSha256":"abc","heightRange":%s}
                    """.formatted(bounds));
            var error = assertThrows(IOException.class, () -> SavedTerrainExport.BuildRange.read(csv, "abc"));
            assertTrue(error.getMessage().contains("buildRange"));
        }
    }

    @Test
    void initializeLightRequiresOptInAndRecordsItsSource() throws Exception {
        Path region = writeRegion(chunk());
        Path csv = directory.resolve("river.csv");
        String[] strict = {region.toString(), csv.toString(), "-2048", "1296", "1", "1"};
        assertThrows(IOException.class, () -> SavedTerrainExport.main(strict));
        assertThrows(IOException.class, () -> SavedTerrainExport.readChunk(Files.readAllBytes(region), -128, 81));
        export(region, csv);
        assertEquals("-2048,1296,1,1,false,0,minecraft:beach", Files.readAllLines(csv).getLast());
        var source = JsonParser.parseString(Files.readString(Path.of(csv + ".source.json"))).getAsJsonObject();
        var early = source.getAsJsonArray("earlyChunks").get(0).getAsJsonObject();
        assertEquals(-128, early.get("chunkX").getAsInt());
        assertEquals(81, early.get("chunkZ").getAsInt());
        assertEquals("minecraft:initialize_light", early.get("status").getAsString());
    }

    @Test
    void optInRejectsEarlierStagesWrongCoordinatesAndTruncatedHeightmapsBeforeWriting() throws Exception {
        Path csv = directory.resolve("river.csv");
        Files.writeString(csv, "旧样本");
        var earlier = chunk();
        earlier.putString("Status", "minecraft:carvers");
        var misplaced = chunk();
        misplaced.putInt("xPos", -127);
        var incomplete = chunk();
        incomplete.getCompound("Heightmaps").putLongArray("OCEAN_FLOOR", new long[]{2});
        for (var invalid : List.of(earlier, misplaced, incomplete)) {
            Path region = writeRegion(invalid);
            assertThrows(IOException.class, () -> export(region, csv));
            assertEquals("旧样本", Files.readString(csv));
        }
    }

    private static void export(Path region, Path csv) throws Exception {
        SavedTerrainExport.main(new String[]{region.toString(), csv.toString(),
                "-2048", "1296", "1", "1", "--allow-initialize-light"});
    }

    private static CompoundTag chunk() {
        var root = new CompoundTag();
        root.putInt("xPos", -128);
        root.putInt("yPos", 0);
        root.putInt("zPos", 81);
        root.putString("Status", "minecraft:initialize_light");
        var section = new CompoundTag();
        section.putByte("Y", (byte) 0);
        var sand = new CompoundTag();
        sand.putString("Name", "minecraft:sand");
        var blocks = new CompoundTag();
        var palette = new ListTag();
        palette.add(sand);
        blocks.put("palette", palette);
        section.put("block_states", blocks);
        var biomes = new CompoundTag();
        var biomePalette = new ListTag();
        biomePalette.add(StringTag.valueOf("minecraft:beach"));
        biomes.put("palette", biomePalette);
        section.put("biomes", biomes);
        var sections = new ListTag();
        sections.add(section);
        root.put("sections", sections);
        // 一个方块节高的世界每列占五位，每个长整数容纳十二列，地表固定为 Y=1。
        long word = 0;
        for (int i = 0; i < 12; i++) word |= 2L << (i * 5);
        long[] packed = new long[22];
        Arrays.fill(packed, word);
        var heights = new CompoundTag();
        for (var type : List.of("WORLD_SURFACE", "OCEAN_FLOOR", "MOTION_BLOCKING_NO_LEAVES")) {
            heights.putLongArray(type, packed);
        }
        root.put("Heightmaps", heights);
        return root;
    }

    private Path writeRegion(CompoundTag root) throws IOException {
        var bytes = new ByteArrayOutputStream();
        NbtIo.write(root, new DataOutputStream(bytes));
        // 区域头占两个扇区，第三扇区只存 (-128,81) 这一份未压缩区块。
        var region = ByteBuffer.allocate(3 * 4096);
        region.putInt((81 & 31) * 32 * 4, (2 << 8) | 1);
        region.position(8192).putInt(bytes.size() + 1).put((byte) 3).put(bytes.toByteArray());
        return Files.write(directory.resolve("r.-4.2.mca"), region.array());
    }
}
