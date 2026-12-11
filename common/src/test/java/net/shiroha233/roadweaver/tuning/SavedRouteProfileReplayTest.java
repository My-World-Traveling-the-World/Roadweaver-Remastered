/* 文件职责：回放共同端点锁高，并区分稀疏采样、整数站高和半砖铺面的坡度。 */
package net.shiroha233.roadweaver.tuning;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.shiroha233.roadweaver.core.constants.GradeCap;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SavedRouteProfileReplayTest {
    @TempDir Path directory;

    @Test
    void strictEndpointModeUsesPreplannedHeightAfterTheUnboundMedianMovesTheEnd() throws Exception {
        Path terrain = directory.resolve("terrain.csv");
        var csv = new StringBuilder("x,z,surfaceY,groundY,isWater,waterDepth,biome\n");
        for (int z = 0; z <= 32; z++) {
            for (int x = 0; x <= 80; x++) {
                int y = x < 18 ? 74 : x == 56 ? 78 : 79;
                csv.append(x).append(',').append(z).append(',').append(y).append(',').append(y)
                        .append(",false,0,minecraft:plains\n");
            }
        }
        Files.writeString(terrain, csv);
        Path path = directory.resolve("route.txt");
        var text = new StringBuilder();
        for (int x = 8; x <= 56; x += 4) {
            int y = x < 18 ? 74 : x == 56 ? 78 : 79;
            text.append("0 ").append(x).append(" 16 ").append(y).append('\n');
        }
        Files.writeString(path, text);
        Path unbound = directory.resolve("unbound");
        SavedRouteProfileReplay.main(new String[]{terrain.toString(), unbound.toString(), path.toString()});
        assertEquals(79, SharedRouteObjectiveReplay.readRoad(unbound.resolve("route.nbt")).targetY().getLast());

        Path strict = directory.resolve("strict");
        SavedRouteProfileReplay.main(new String[]{terrain.toString(), strict.toString(),
                "--strict-endpoints", "8,74,16", "56,78,16", path.toString()});
        var road = SharedRouteObjectiveReplay.readRoad(strict.resolve("route.nbt"));
        assertEquals(74, road.targetY().getFirst());
        assertEquals(78, road.targetY().getLast(), "同输入对照须真正启用生产共享端点锁高");
        var report = report(strict);
        assertTrue(report.get("endpointValid").getAsBoolean(), report.toString());
        assertEquals("offline-candidate-valid", report.get("result").getAsString(), report.toString());
        assertFalse(report.getAsJsonObject("pavement").get("halfSteps").getAsBoolean(),
                "石头整砖夹具不能把整数台阶解释成已铺半砖");
        assertTrue(report.getAsJsonArray("stages").asList().stream()
                .anyMatch(stage -> stage.getAsJsonObject().get("stage").getAsString().equals("finalized-unit-profile")));
    }

    @Test
    void endpointCompletionRetainsTheOriginalNearGoalPointAndInputs() {
        var original = List.of(new BlockPos(8, 74, 8), new BlockPos(60, 78, 56));
        var endpoints = new SavedRouteProfileReplay.Endpoints(new BlockPos(8, 75, 8), new BlockPos(56, 78, 56));
        var bound = SavedRouteProfileReplay.bindEndpoints(original, endpoints);
        assertEquals(List.of(endpoints.start(), original.getLast(), endpoints.end()), bound);
        assertEquals(74, original.getFirst().getY(), "补接不能覆盖原始搜索数据");
    }

    @Test
    void fixedDistanceGradeDoesNotConfuseAUnitIntegerStepWithTheSparseEdgeGrade() {
        var source = List.of(new BlockPos(0, 74, 0), new BlockPos(10, 75, 0));
        var unit = SharedRouteObjectiveReplay.rawRoad(source, 1);
        var profile = new ArrayList<BlockPos>();
        for (int station = 0; station < unit.targetY().size(); station++) {
            profile.add(unit.roadSegmentList().get(station).middlePos().atY(unit.targetY().get(station)));
        }
        assertEquals(0.1, RouteQualityMetrics.of(source, (x, z) -> false).maxGrade, 1e-9);
        assertEquals(1.0, RouteQualityMetrics.of(profile, (x, z) -> false).maxGrade, 1e-9);
        double window = GradeCap.riseStations(GradeCap.current()) * GradeCap.stationSpacing(GradeCap.current());
        assertEquals(1.0 / window, SavedRouteProfileReplay.maxWindowGrade(profile), 1e-9);
    }

    @Test
    void pavingDiagnosticsFollowConfiguredSlabShapesWithoutMovingIntegerEndpoints() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var centers = List.of(new BlockPos(0, 74, 0), new BlockPos(1, 74, 0),
                new BlockPos(2, 75, 0), new BlockPos(3, 75, 0));
        var segments = centers.stream().map(center -> new RoadSegmentPlacement(center, List.of(center))).toList();
        var blocks = new RoadData(1, 0, List.of(Blocks.STONE.defaultBlockState()), List.of(),
                segments, List.of(), List.of(74, 74, 75, 75), RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
        var slabs = new RoadData(1, 0, blocks.materials(), List.of(Blocks.STONE_SLAB.defaultBlockState()),
                segments, List.of(), blocks.targetY(), RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
        assertEquals(1.0, (double) SavedRouteProfileReplay.pavement(blocks).get("maxCenterStep"), 1e-9);
        assertEquals(0.5, (double) SavedRouteProfileReplay.pavement(slabs).get("maxCenterStep"), 1e-9);
        assertEquals(blocks.targetY(), slabs.targetY(), "半砖落脚是施工形状，整数纵断面不随之改高");
    }

    private static JsonObject report(Path output) throws Exception {
        return JsonParser.parseString(Files.readString(output.resolve("summary.json"))).getAsJsonArray()
                .get(0).getAsJsonObject();
    }
}
