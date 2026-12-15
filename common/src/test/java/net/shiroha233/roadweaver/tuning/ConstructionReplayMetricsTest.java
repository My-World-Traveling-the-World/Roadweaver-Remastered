/* 文件职责：用独立体素集合核查回放的路肩、去重、水体分层及持久道路输入。 */
package net.shiroha233.roadweaver.tuning;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.world.level.block.Blocks;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.construction.RoadConstructionVolumePlanner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.DataOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ConstructionReplayMetricsTest {
    @TempDir Path directory;

    @Test
    void roadWidthExposesAnObstacleAwayFromTheCenterline() {
        var centers = List.of(new BlockPos(0, 64, 0), new BlockPos(10, 64, 0));
        var wall = new ConstructionReplayMetrics.Obstacle(5, 64, 2, 5, 66, 2);
        var context = flat(64, 64);
        var narrow = ConstructionReplayMetrics.measure(SharedRouteObjectiveReplay.rawRoad(centers, 1), context, List.of(wall));
        var wide = ConstructionReplayMetrics.measure(SharedRouteObjectiveReplay.rawRoad(centers, 5), context, List.of(wall, wall));
        assertTrue(narrow.complete() && wide.complete());
        assertEquals(0, narrow.obstacleBlocks());
        assertEquals(3, wide.obstacleBlocks(), "路肩障碍和重复障碍须按三维实际交集计数");
        assertTrue(wide.columns() > narrow.columns());
    }

    @Test
    void volumeUnionMatchesIndependentBlockEnumeration() {
        var stations = List.of(new RoadSegmentPlacement(new BlockPos(-1, 64, -1), List.of(new BlockPos(-1, 0, -1))),
                new RoadSegmentPlacement(new BlockPos(0, 64, -1), List.of(new BlockPos(-1, 0, -1))));
        var road = new RoadData(1, 0, List.of(Blocks.STONE.defaultBlockState()), List.of(),
                stations, List.of(), List.of(64, 64), 1, 2);
        var context = flat(60, 64);
        var expected = new HashSet<BlockPos>();
        var caps = new HashSet<BlockPos>();
        assertTrue(RoadConstructionVolumePlanner.visit(road, context, volume -> {
            var target = volume.kind() == RoadConstructionVolumePlanner.Kind.ROAD_FALLING_CAP ? caps : expected;
            for (int y = volume.minY(); y <= volume.maxY(); y++) target.add(new BlockPos(volume.x(), y, volume.z()));
            return true;
        }));
        var actual = ConstructionReplayMetrics.measure(road, context, List.of());
        assertEquals(1, actual.columns(), "负坐标共列不能重计");
        assertEquals(expected.size(), actual.blocks());
        assertEquals(caps.size(), actual.fallingCapScanBlocks());
        assertEquals(expected.stream().filter(p -> p.getY() < 60).count(), actual.solidBlocks());
        assertEquals(2, actual.waterBlocks(), "体积从两层路基开始，河床上方未触及的水层不计入");
        assertEquals(expected.stream().filter(p -> p.getY() >= 64).count(), actual.airBlocks());
        assertEquals(actual.blocks(), actual.solidBlocks() + actual.waterBlocks() + actual.airBlocks());
    }

    @Test
    void persistedReplayPreservesFinalHeightAndProtectedGap() throws Exception {
        var raw = SharedRouteObjectiveReplay.rawRoad(List.of(new BlockPos(0, 64, 0), new BlockPos(1, 64, 0)), 3);
        var road = new RoadData(raw.width(), raw.roadType(), raw.materials(), raw.slabMaterials(), raw.roadSegmentList(),
                List.of(new RoadSpan(raw.roadSegmentList().getFirst().middlePos(), raw.roadSegmentList().getLast().middlePos(),
                        SpanType.PROTECTED_GAP)), List.of(70, 72), 1, 2);
        Path file = write(road);
        var decoded = SharedRouteObjectiveReplay.readRoad(file);
        assertEquals(road, decoded);
        assertEquals(List.of(70, 72), decoded.targetY());
        var result = ConstructionReplayMetrics.measure(decoded, flat(64, 64), List.of());
        assertTrue(result.complete());
        assertEquals(0, result.columns(), "保护缺口应继续使用正式施工枚举的角色判断");
    }

    @Test
    void persistedProfileChangesTheActualVolumeHeight() throws Exception {
        var raw = SharedRouteObjectiveReplay.rawRoad(List.of(new BlockPos(0, 64, 0), new BlockPos(1, 64, 0)), 1);
        var raised = new RoadData(raw.width(), raw.roadType(), raw.materials(), raw.slabMaterials(),
                raw.roadSegmentList(), List.of(), List.of(80, 80), 1, 2);
        var obstacle = new ConstructionReplayMetrics.Obstacle(0, 80, 0, 0, 80, 0);
        var context = flat(64, 64);
        var before = ConstructionReplayMetrics.measure(raw, context, List.of(obstacle));
        var after = ConstructionReplayMetrics.measure(SharedRouteObjectiveReplay.readRoad(write(raised)), context, List.of(obstacle));
        assertTrue(after.blocks() > before.blocks());
        assertEquals(0, before.ordinaryCut());
        assertEquals(0, before.ordinaryFill());
        assertEquals(16L * after.columns(), after.ordinaryFill());
        assertEquals(before.ordinaryAirClearance(), after.ordinaryAirClearance());
        assertEquals(0, before.obstacleBlocks(), "额外落块检查带不能冒充必需施工体积");
        assertEquals(1, after.obstacleBlocks());
    }

    @Test
    void persistedCommandUsesMatchingTerrainConfigAndObstacleFiles() throws Exception {
        var road = SharedRouteObjectiveReplay.rawRoad(List.of(new BlockPos(0, 64, 0), new BlockPos(2, 64, 0)), 5);
        Path file = write(road);
        Path terrain = directory.resolve("full-terrain.csv");
        var rows = new java.util.ArrayList<String>();
        for (int x = -3; x <= 5; x++) {
            for (int z = -3; z <= 3; z++) rows.add(x + "," + z + ",64,64,0,0,plains");
        }
        Files.write(terrain, rows);
        Path obstacles = directory.resolve("obstacles.txt");
        Files.writeString(obstacles, "0 66 2 0 66 2\n");
        Path configuration = directory.resolve("roadweaver.json");
        var config = new ModConfig();
        config.roadAppearance().setRoadClearHeight(2);
        Files.writeString(configuration, new com.google.gson.Gson().toJson(config));
        var previousOutput = System.out;
        var bytes = new java.io.ByteArrayOutputStream();
        try (var output = new java.io.PrintStream(bytes, true, java.nio.charset.StandardCharsets.UTF_8)) {
            System.setOut(output);
            SharedRouteObjectiveReplay.main(new String[]{"--road-file", file.toString(),
                    "--terrain-file", terrain.toString(), "--obstacle-file", obstacles.toString(),
                    "--config-file", configuration.toString()});
        } finally {
            System.setOut(previousOutput);
        }
        String report = bytes.toString(java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(report.contains("stage=persisted-profile width=5 stations=3 volumesComplete=true"), report);
        assertTrue(report.contains("obstacleBlocks=0"), report);
        assertTrue(report.contains("clearHeight=2"), report);
    }

    @Test
    void persistedReplayRejectsTerrainMissingRoadShoulders() throws Exception {
        var road = SharedRouteObjectiveReplay.rawRoad(List.of(new BlockPos(0, 64, 0), new BlockPos(2, 64, 0)), 5);
        Path file = write(road);
        Path terrain = directory.resolve("terrain.csv");
        var rows = new java.util.ArrayList<String>();
        for (int x = -1; x <= 3; x++) {
            for (int z = -1; z <= 1; z++) rows.add(x + "," + z + ",64,64,0,0,plains");
        }
        Files.write(terrain, rows);
        var failure = assertThrows(IllegalArgumentException.class, () -> SharedRouteObjectiveReplay.main(
                new String[]{"--road-file", file.toString(), "--terrain-file", terrain.toString()}));
        assertTrue(failure.getMessage().contains("地形文件缺少路幅或梯度样本"));
    }

    @Test
    void invalidRoadCannotProduceACompleteVolumeReport() {
        var result = ConstructionReplayMetrics.measure(new RoadData(3, 0, List.of(), List.of(), List.of(),
                List.of(), List.of(), 1, 2), flat(64, 64), List.of());
        assertFalse(result.complete());
        assertEquals(0, result.blocks());
    }

    private Path write(RoadData road) throws Exception {
        Path file = directory.resolve("road.nbt");
        var root = new CompoundTag();
        root.put("road", RoadData.CODEC.encodeStart(NbtOps.INSTANCE, road).getOrThrow());
        try (var output = new DataOutputStream(Files.newOutputStream(file))) {
            NbtIo.write(root, output);
        }
        return file;
    }

    private static RoadConstructionVolumePlanner.Context flat(int floor, int surface) {
        return new RoadConstructionVolumePlanner.Context(new ModConfig(), (x, z) -> surface,
                (x, z) -> floor, (x, z) -> floor < surface, null);
    }
}
