/* 文件职责：验证统一后验评分器只接受同输入配对，并输出可复核的新旧差异。 */
package net.shiroha233.roadweaver.tuning;

import com.google.gson.GsonBuilder;
import java.security.MessageDigest;
import java.util.HexFormat;
import com.google.gson.JsonParser;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.DataOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RouteParityReplayTest {
    @TempDir Path directory;

    @Test
    void sameInputPairsProducesDeltaAndSortsByInputHash() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var csv = new StringBuilder("x,z,surfaceY,groundY,isWater,waterDepth,biome\n");
        for (int x = -12; x <= 14; x++) {
            for (int z = -12; z <= 12; z++) csv.append(x).append(',').append(z).append(",64,64,false,0,minecraft:plains\n");
        }
        Path terrain = Files.writeString(directory.resolve("terrain.csv"), csv);
        Path input = Files.writeString(directory.resolve("same.txt"), "0 0 0 64\n0 1 0 64\n0 2 0 64\n");
        String hash = digest(input);
        Path legacyRoad = writeRoad(directory.resolve("legacy.nbt"), 64);
        Path nextRoad = writeRoad(directory.resolve("next.nbt"), 63);
        Path legacySummary = summary(directory.resolve("legacy.json"), hash, input, terrain, legacyRoad, "legacy-column-valid", 5);
        Path nextSummary = summary(directory.resolve("next.json"), hash, input, terrain, nextRoad, "offline-candidate-valid", 5);
        Path second = Files.writeString(directory.resolve("second.txt"), "0 0 0 64\n0 2 0 64\n");
        for (var file : List.of(legacySummary, nextSummary)) {
            var rows = JsonParser.parseString(Files.readString(file)).getAsJsonArray();
            var extra = rows.get(0).getAsJsonObject().deepCopy();
            extra.addProperty("input", second.toString());
            extra.addProperty("inputSha256", digest(second));
            // 两侧摘要均宣称通过，但实际 NBT 末站低一格。
            extra.addProperty("requestedEnd", "2, 65, 0");
            extra.addProperty("endpointValid", true);
            extra.addProperty("gradeCap", "tight");
            rows.add(extra);
            Files.writeString(file, rows.toString());
        }
        Path output = directory.resolve("parity.json");
        RouteParityReplay.main(new String[]{"--legacy-summary", legacySummary.toString(),
                "--next-summary", nextSummary.toString(), "--out", output.toString()});
        var pairs = JsonParser.parseString(Files.readString(output)).getAsJsonObject().getAsJsonArray("pairs");
        assertEquals(2, pairs.size());
        assertTrue(pairs.get(0).getAsJsonObject().get("inputSha256").getAsString()
                .compareTo(pairs.get(1).getAsJsonObject().get("inputSha256").getAsString()) < 0);
        int valid = hash.compareTo(digest(second)) < 0 ? 0 : 1;
        var row = pairs.get(valid).getAsJsonObject();
        assertEquals(hash, row.get("inputSha256").getAsString());
        assertEquals(2.0, row.getAsJsonObject("legacyMetrics").get("length").getAsDouble(), 0.0001);
        assertTrue(row.getAsJsonObject("legacyMetrics").get("windowPeakSevenths").getAsInt() <= 1);
        assertTrue(row.getAsJsonObject("legacyMetrics").get("volumesComplete").getAsBoolean());
        assertTrue(row.get("deltaComparable").getAsBoolean());
        assertEquals(1.0, row.getAsJsonObject("legacyMetrics").get("totalClimb").getAsDouble(), 0.0001);
        assertEquals(1.0, row.getAsJsonObject("nextMetrics").get("totalClimb").getAsDouble(), 0.0001);
        assertNotEquals(0, row.getAsJsonObject("delta").get("solidInVolume").getAsInt());
        var mismatch = pairs.get(1 - valid).getAsJsonObject();
        assertFalse(mismatch.get("deltaComparable").getAsBoolean());
        assertTrue(mismatch.getAsJsonObject("delta").keySet().isEmpty());
        var metrics = mismatch.getAsJsonObject("legacyMetrics");
        assertFalse(metrics.get("endpointValid").getAsBoolean());
        assertEquals("0, -1, 0", metrics.getAsJsonObject("endpointDeltas").get("end").getAsString());
        assertEquals(10, metrics.get("gradeWindowBlocks").getAsInt());
    }

    @Test
    void volumeReportIsMarkedIncompleteWhenTerrainLacksShoulderSamples() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Path terrain = Files.writeString(directory.resolve("narrow.csv"),
                "x,z,surfaceY,groundY,isWater,waterDepth,biome\n"
                        + "0,0,64,64,false,0,minecraft:plains\n"
                        + "1,0,64,64,false,0,minecraft:plains\n"
                        + "2,0,64,64,false,0,minecraft:plains\n");
        Path road = writeRoad(directory.resolve("narrow.nbt"), 64);
        Path input = Files.writeString(directory.resolve("narrow.txt"), "0 0 0 64\n");
        String hash = digest(input);
        Path left = summary(directory.resolve("left.json"), hash, input, terrain, road, "legacy-column-valid", 5);
        Path right = summary(directory.resolve("right.json"), hash, input, terrain, road, "offline-candidate-valid", 5);
        Path output = directory.resolve("narrow-parity.json");
        RouteParityReplay.main(new String[]{"--legacy-summary", left.toString(),
                "--next-summary", right.toString(), "--out", output.toString()});
        var row = JsonParser.parseString(Files.readString(output)).getAsJsonObject()
                .getAsJsonArray("pairs").get(0).getAsJsonObject().getAsJsonObject("legacyMetrics");
        assertFalse(row.get("volumesComplete").getAsBoolean());
    }

    @Test
    void mismatchedTerrainOrWidthFailsInsteadOfPairing() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Path terrain = Files.writeString(directory.resolve("terrain.csv"),
                "x,z,surfaceY,groundY,isWater,waterDepth,biome\n0,0,64,64,false,0,minecraft:plains\n");
        Path road = writeRoad(directory.resolve("road.nbt"), 64);
        Path input = Files.writeString(directory.resolve("same.txt"), "0 0 0 64\n");
        String hash = digest(input);
        Path legacy = summary(directory.resolve("legacy.json"), hash, input, terrain, road, "legacy-column-valid", 5);
        Path next = summary(directory.resolve("next.json"), hash, input, terrain, road, "offline-candidate-valid", 7);
        assertThrows(IllegalStateException.class, () -> RouteParityReplay.main(
                new String[]{"--legacy-summary", legacy.toString(), "--next-summary", next.toString()}));
        summary(next, hash, input, terrain, road, "offline-candidate-valid", 5);
        Files.writeString(Path.of(terrain + ".source.json"), """
                {"csvSha256":"%s","buildRange":{"minY":-64,"maxYExclusive":2048}}
                """.formatted(digest(terrain)));
        var error = assertThrows(IllegalStateException.class, () -> RouteParityReplay.main(
                new String[]{"--legacy-summary", legacy.toString(), "--next-summary", next.toString()}));
        assertTrue(error.getMessage().contains("地形建造范围不符"));
    }

    private static Path writeRoad(Path file, int y) throws Exception {
        var stations = new java.util.ArrayList<RoadSegmentPlacement>();
        for (int x = 0; x < 3; x++) stations.add(new RoadSegmentPlacement(new BlockPos(x, 64, 0),
                List.of(new BlockPos(x, y, 0))));
        var road = new RoadData(1, 0, List.of(Blocks.STONE.defaultBlockState()), List.of(), stations,
                List.of(new RoadSpan(new BlockPos(0, 64, 0), new BlockPos(2, 64, 0), SpanType.TUNNEL)),
                List.of(63, y, 64), 1L, 2L);
        var root = new CompoundTag();
        root.put("road", RoadData.CODEC.encodeStart(NbtOps.INSTANCE, road).getOrThrow());
        try (var stream = new DataOutputStream(Files.newOutputStream(file))) {
            NbtIo.write(root, stream);
        }
        return file;
    }

    private static Path summary(Path file, String hash, Path input, Path terrain, Path road, String result, int width) throws Exception {
        var row = new java.util.LinkedHashMap<String, Object>();
        row.put("inputSha256", hash);
        row.put("input", input.toString());
        row.put("terrainSha256", digest(terrain));
        row.put("terrainFile", terrain.toString());
        row.put("replayWidth", width);
        row.put("requestedStart", "0,63,0");
        row.put("requestedEnd", "2,64,0");
        row.put("gradeCap", "loose");
        row.put("config", new net.shiroha233.roadweaver.config.ModConfig());
        row.put("result", result);
        row.put("roadFile", road.toString());
        row.put("roadSha256", digest(road));
        row.put("buildRange", java.util.Map.of("minY", -64, "maxYExclusive", 320));
        Files.writeString(file, new GsonBuilder().create().toJson(List.of(row)));
        return file;
    }

    private static String digest(Path file) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
    }

}
