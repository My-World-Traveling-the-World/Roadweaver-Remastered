/* 文件职责：回放共同端点锁高，并区分稀疏采样、整数站高和半砖铺面的坡度。 */
package net.shiroha233.roadweaver.tuning;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.core.model.PlannedRoute;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.planning.RouteRefinementOps;
import net.shiroha233.roadweaver.planning.path.PlannedPathCache;
import net.shiroha233.roadweaver.planning.terrain.TerrainSamplingSessions;
import net.shiroha233.roadweaver.pathfinding.impl.CorridorBan;
import net.shiroha233.roadweaver.core.constants.GradeCap;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeRangeCalculator;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.RoadGenerationConfig;
import net.shiroha233.roadweaver.pathlogic.core.Road;
import net.shiroha233.roadweaver.pathlogic.core.SavedRoadProfileStages;
import net.shiroha233.roadweaver.pathlogic.core.TargetYComputation;
import net.shiroha233.roadweaver.pathlogic.structures.BenchmarkPlanningScope;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.CancellationException;

import static org.junit.jupiter.api.Assertions.*;

class SavedRouteProfileReplayTest {
    @TempDir Path directory;

    /** 两端固定、水平相距 40 格而高差 60 格，山尖四面都没有可直接接坡的路肩。 */
    @Test
    void steepConeKeepsBothPinsAndBuildsActualDecksInBothDirections() throws Exception {
        var terrain = directory.resolve("cone.csv");
        try (var csv = Files.newBufferedWriter(terrain)) {
            csv.write("x,z,surfaceY,groundY,isWater,waterDepth,biome\n");
            for (int z = 352; z <= 672; z++) {
                for (int x = 352; x <= 672; x++) {
                    int y = coneHeight(x, z);
                    csv.write(x + "," + z + "," + y + "," + y + ",false,0,minecraft:plains\n");
                }
            }
        }
        // 两份审查复核时，平面寻路在同一圆锥上给出了这组稀疏列。
        int[] offsets = {0, 2, 3, 2, 2, 2, 2, 2, 2, 1, 0};
        var points = new ArrayList<String>();
        for (int i = 0; i < offsets.length; i++) {
            int x = 512 + 4 * i, z = 512 + offsets[i];
            points.add("0 " + x + " " + z + " " + coneHeight(x, z));
        }
        for (int width : List.of(3, 5, 9)) {
            for (boolean down : List.of(true, false)) {
                var output = directory.resolve("cone-" + width + (down ? "-down" : "-up"));
                var path = Files.write(directory.resolve("cone.txt"), down ? points : points.reversed());
                String summit = "512,160,512", foot = "552,100,512";
                SavedRouteProfileReplay.main(new String[]{terrain.toString(), output.toString(), "--strict-endpoints",
                        down ? summit : foot, down ? foot : summit, "--width", String.valueOf(width), path.toString()});
                var result = report(output);
                assertEquals("offline-candidate-valid", result.get("result").getAsString(), output::toString);
                var road = SharedRouteObjectiveReplay.readRoad(output.resolve("cone.nbt"));
                assertEquals(down ? 160 : 100, road.targetY().getFirst());
                assertEquals(down ? 100 : 160, road.targetY().getLast());
                assertConeDeck(road);
            }
        }
    }

    private static int coneHeight(int x, int z) {
        return 100 + (int) Math.round(Math.max(0, 60 - 1.5 * Math.hypot(x - 512, z - 512)));
    }

    private static void assertConeDeck(RoadData road) {
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        var deck = BridgeRangeCalculator.compute(centers, road.spans());
        assertFalse(deck.mergedRanges().isEmpty());
        assertTrue(road.spans().stream().noneMatch(s -> s.type() == SpanType.TUNNEL || s.type() == SpanType.PROTECTED_GAP));
        int climb = 0;
        for (int i = 0; i < centers.size(); i++) {
            int y = road.targetY().get(i);
            if (i > 0) climb += Math.abs(y - road.targetY().get(i - 1));
            if (i >= 7) assertTrue(Math.abs(y - road.targetY().get(i - 7)) <= 1, "七站坡窗终点 " + i);
            assertFalse(deck.skipSegments()[i]);
            for (var column : road.roadSegmentList().get(i).positions()) {
                int fill = y - coneHeight(column.getX(), column.getZ());
                assertTrue(fill >= -10, "明挖超限 " + column);
                if (fill >= 16) assertTrue(deck.isBridge()[i], "深谷没有实际甲板 " + column);
            }
        }
        assertEquals(60, climb, "绕行提供坡长，不能引入反坡");
    }

    @Test
    void longerContinuousRoutePassesButExtraClimbSteepWindowsAndMissingStationsFail() {
        var bend = new ArrayList<BlockPos>();
        for (int x = 0; x < 18; x++) bend.add(new BlockPos(x, 64, 0));
        for (int z = 1; z <= 6; z++) bend.add(new BlockPos(17, 64, z));
        for (int x = 16; x >= 0; x--) bend.add(new BlockPos(x, 64, 6));
        assertTrue(SavedTerrainWeightReplay.smoothAndContinuous(bend, 0));
        bend.set(5, bend.get(5).above());
        assertFalse(SavedTerrainWeightReplay.smoothAndContinuous(bend, 1));
        bend.set(5, bend.get(5).above());
        assertFalse(SavedTerrainWeightReplay.smoothAndContinuous(bend, 4));
        bend.remove(5);
        assertFalse(SavedTerrainWeightReplay.smoothAndContinuous(bend, 0));
    }

    @Test
    void diagonalAndAxialRoadsRetainADeepWaterColumnThroughFinalPaving() throws Exception {
        var csv = new StringBuilder("x,z,surfaceY,groundY,isWater,waterDepth,biome\n");
        for (int z = 0; z < 64; z++) {
            for (int x = 0; x < 80; x++) {
                boolean wet = x == 36 && z == 24;
                csv.append(x).append(',').append(z).append(wet ? ",64,52,true,12,minecraft:river\n"
                        : ",64,64,false,0,minecraft:plains\n");
            }
        }
        var terrain = Files.writeString(directory.resolve("water.csv"), csv);
        for (boolean diagonal : List.of(true, false)) {
            var output = directory.resolve(diagonal ? "diagonal" : "axial");
            var text = new StringBuilder();
            for (int i = 0; i <= 5; i++) {
                int z = diagonal ? 16 + (int) Math.round(i * 3.2) : 24;
                text.append("0 ").append(16 + i * 8).append(' ').append(z).append(" 64\n");
            }
            var path = Files.writeString(directory.resolve("road.txt"), text);
            SavedRouteProfileReplay.main(new String[]{terrain.toString(), output.toString(), "--strict-endpoints",
                    diagonal ? "16,64,16" : "16,64,24", diagonal ? "56,64,32" : "56,64,24", path.toString()});
            var result = report(output);
            assertEquals("offline-candidate-valid", result.get("result").getAsString());
            var road = SharedRouteObjectiveReplay.readRoad(output.resolve("road.nbt"));
            var masks = net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks.of(road, 0);
            int wetStations = 0;
            for (int i = 0; i < road.roadSegmentList().size(); i++) {
                if (road.roadSegmentList().get(i).positions().stream()
                        .noneMatch(p -> p.getX() == 36 && p.getZ() == 24)) continue;
                assertTrue(masks.directCrossingAt(i), road.spans().toString());
                wetStations++;
            }
            assertTrue(wetStations > 0);
            if (diagonal) assertEquals(1, wetStations);
            assertEquals(0, result.getAsJsonObject("pavement").get("centerColumnsMissing").getAsInt());
        }
    }

    @Test
    void replayRefusesStaleRoadsAndRepairSummariesBeforeLoadingTerrain() throws Exception {
        Path old = Files.writeString(directory.resolve("route.nbt"), "旧路线");
        Path repair = Files.createDirectory(directory.resolve("repair")).resolve("summary.json");
        Files.writeString(repair, "旧局修");
        assertThrows(java.nio.file.FileAlreadyExistsException.class, () ->
                SavedTerrainWeightReplay.main(new String[]{"missing", directory.toString(), "--repair"}));
        assertThrows(java.nio.file.FileAlreadyExistsException.class, () ->
                SavedRouteProfileReplay.main(new String[]{"missing", directory.toString(), "route.txt"}));
        assertEquals("旧路线", Files.readString(old));
        assertEquals("旧局修", Files.readString(repair));
    }

    @Test
    void failedSearchKeepsItsParameterKeyAndFailsTheScan() throws Exception {
        Path csv = Files.writeString(directory.resolve("terrain.csv"),
                "x,z,surfaceY,groundY,isWater,waterDepth,biome\n0,0,64,64,false,0,minecraft:plains\n");
        Path output = directory.resolve("scan");
        var input = new SavedRouteProfileReplay.Input(output.resolve("s8-g1-w36.txt"), true);
        var results = SavedRouteProfileReplay.run(csv, RealTerrain.load(csv.toString()), output,
                null, 5, List.of(input));
        assertEquals(input.file().toString(), report(output).get("input").getAsString());
        assertEquals("search-failed", report(output).get("result").getAsString());
        assertFalse(SavedTerrainWeightReplay.completeScan(results, 1));
        var rejected = java.util.Map.<String, Object>of("input", "a", "result", "profile-rejected");
        assertTrue(SavedTerrainWeightReplay.completeScan(List.of(rejected), 1));
        assertFalse(SavedTerrainWeightReplay.completeScan(List.of(rejected), 2));
        assertFalse(SavedTerrainWeightReplay.completeScan(List.of(rejected, rejected), 2));
    }

    @Test
    void shortExactReturnKeepsOneJunctionAndRespectsHeightAndConstructionModes() throws Exception {
        var joint = new BlockPos(16, 74, 16);
        var path = List.of(joint.west(12), joint, joint.south(2), joint, joint.east(2), joint.east(24));
        try (var access = loopTerrain(false); var ignored = BenchmarkPlanningScope.openWithoutStructures()) {
            var shortened = SavedRoadProfileStages.shorten(path, 5, access.level, null);
            assertEquals(List.of(path.getFirst(), joint, joint.east(2), path.getLast()), shortened);
            var overpass = new ArrayList<>(path);
            overpass.set(3, joint.above(6));
            assertSame(overpass, SavedRoadProfileStages.shorten(overpass, 5, access.level, null));
            for (var mode : PlannedRoute.Mode.values()) {
                var modes = new ArrayList<>(java.util.Collections.nCopies(path.size(), PlannedRoute.Mode.ROAD));
                modes.set(0, PlannedRoute.Mode.BRIDGE);
                modes.set(2, mode);
                modes.set(5, PlannedRoute.Mode.TUNNEL);
                var draft = new PlannedRoute(path, modes);
                var choice = assertInstanceOf(PlannedRoute.class,
                        SavedRoadProfileStages.shorten(draft, 5, access.level, null));
                if (mode == PlannedRoute.Mode.ROAD) {
                    assertEquals(shortened, choice);
                    assertEquals(PlannedRoute.Mode.BRIDGE, choice.modeAt(0));
                    assertEquals(PlannedRoute.Mode.TUNNEL, choice.modeAt(3));
                } else {
                    assertSame(draft, choice);
                }
            }
        }
    }

    @Test
    void automaticLoopUsesTheDrySeamAndKeepsTheOriginalDraftForFallback() throws Exception {
        var path = loopDraft();
        try (var access = loopTerrain(false); var ignored = BenchmarkPlanningScope.openWithoutStructures()) {
            var shortened = SavedRoadProfileStages.shorten(path, 3, access.level, null);
            assertEquals(List.of(path.get(0), path.get(1), path.get(5), path.get(6)), shortened);
            assertEquals(7, path.size());
            var draft = new PlannedRoute(path, List.of(PlannedRoute.Mode.BRIDGE, PlannedRoute.Mode.ROAD,
                    PlannedRoute.Mode.ROAD, PlannedRoute.Mode.ROAD, PlannedRoute.Mode.ROAD,
                    PlannedRoute.Mode.ROAD, PlannedRoute.Mode.TUNNEL));
            var selected = assertInstanceOf(PlannedRoute.class,
                    SavedRoadProfileStages.shorten(draft, 5, access.level, null));
            assertEquals(shortened, selected);
            assertEquals(PlannedRoute.Mode.BRIDGE, selected.modeAt(0));
            assertEquals(PlannedRoute.Mode.TUNNEL, selected.modeAt(3));
            var ban = CorridorBan.villageBoxes(new BoundingBox(18, 0, 16, 18, 100, 16), null);
            assertSame(path, SavedRoadProfileStages.shorten(path, 5, access.level, ban));
            var raised = new ArrayList<>(path);
            raised.set(5, path.get(5).above());
            assertSame(raised, SavedRoadProfileStages.shorten(raised, 5, access.level, null));
            for (var mode : PlannedRoute.Mode.values()) {
                if (mode == PlannedRoute.Mode.ROAD) continue;
                var modes = new ArrayList<>(java.util.Collections.nCopies(path.size(), PlannedRoute.Mode.ROAD));
                modes.set(3, mode);
                var crossing = new PlannedRoute(path, modes);
                assertSame(crossing, SavedRoadProfileStages.shorten(crossing, 5, access.level, null));
            }
        }
    }

    @Test
    void missingRemoteColumnsLeaveTheHealthySpliceAvailable() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var csv = new StringBuilder("x,z,surfaceY,groundY,isWater,waterDepth,biome\n");
        for (int x = 0; x < 256; x++) {
            for (int z = 0; z < 256; z++) csv.append(x).append(',').append(z).append(",64,64,false,0,minecraft:plains\n");
        }
        var terrain = RealTerrain.load(Files.writeString(directory.resolve("local.csv"), csv).toString());
        try (var access = new SavedTerrainAccess(terrain, SavedTerrainExport.BuildRange.DEFAULT, false, directory)) {
            var level = access.level;
            var state = level.getChunkSource().getGeneratorState();
            var sets = state.getClass().getDeclaredField("possibleStructureSets");
            sets.setAccessible(true);
            sets.set(state, List.of());
            var mode = TerrainSamplingSessions.forLevel(level).effectiveMode();
            var cost = ConfigService.routeSettings().pathfindingCost().withPathGridStep(2);
            var paths = new LinkedHashMap<StructureConnection, List<BlockPos>>();
            var conflicts = new LinkedHashMap<PlannedPathKey, ProfileConflict>();
            for (int x : new int[]{128, 512}) {
                var center = new BlockPos(x, 64, 128);
                var edge = new StructureConnection(center.west(122), center.east(122));
                paths.put(edge, java.util.stream.IntStream.rangeClosed(-122, 122).mapToObj(center::east).toList());
                conflicts.put(PlannedPathKey.of(edge), new ProfileConflict(
                        ProfileConflict.Reason.SLOPE_WINDOW, 122, 123, 66, 64, center));
            }
            var tasks = List.copyOf(paths.keySet());
            try {
                PlannedPathCache.register(level, mode, cost, paths);
                access.await(RouteRefinementOps.refineInitialRoutesAsync(level, tasks, 2, 2, conflicts),
                        30, java.util.concurrent.TimeUnit.SECONDS);
                var healthy = PlannedPathCache.find(level, tasks.getFirst(), mode, cost).orElseThrow();
                assertNotEquals(paths.get(tasks.getFirst()), healthy);
                assertEquals(tasks.getFirst().from(), healthy.getFirst());
                assertEquals(tasks.getFirst().to(), healthy.getLast());
                assertTrue(PlannedPathCache.find(level, tasks.getLast(), mode, cost).isEmpty());
            } finally {
                PlannedPathCache.clear(level);
            }
        }
    }

    @Test
    void waterOnOneSideOfTheSeamKeepsTheOriginalDetour() throws Exception {
        try (var access = loopTerrain(true); var ignored = BenchmarkPlanningScope.openWithoutStructures()) {
            var path = loopDraft();
            assertSame(path, SavedRoadProfileStages.shorten(path, 5, access.level, null));
        }
    }

    private static List<BlockPos> loopDraft() {
        return List.of(new BlockPos(8, 74, 16), new BlockPos(16, 74, 16), new BlockPos(16, 74, 40),
                new BlockPos(18, 74, 44), new BlockPos(20, 74, 40), new BlockPos(20, 74, 16),
                new BlockPos(32, 74, 16));
    }

    private SavedTerrainAccess loopTerrain(boolean wetShoulder) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var csv = new StringBuilder("x,z,surfaceY,groundY,isWater,waterDepth,biome\n");
        for (int z = 0; z < 48; z++) {
            for (int x = 0; x < 48; x++) {
                boolean wet = wetShoulder && x == 18 && z == 18;
                csv.append(x).append(',').append(z).append(wet ? ",74,73,true,1" : ",74,74,false,0")
                        .append(",minecraft:plains\n");
            }
        }
        Path file = Files.writeString(directory.resolve("loop.csv"), csv);
        return new SavedTerrainAccess(RealTerrain.load(file.toString()));
    }

    @Test
    void physicalTunnelSelectionKeepsANarrowMountainFromBecomingAnArtificialCutBudgetFailure() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Path terrainFile = directory.resolve("mountain.csv");
        var csv = new StringBuilder("x,z,surfaceY,groundY,isWater,waterDepth,biome\n");
        for (int z = 0; z <= 47; z++) {
            for (int x = 0; x <= 127; x++) {
                int height = x >= 40 && x <= 44 ? 110 : 64;
                csv.append(x).append(',').append(z).append(',').append(height).append(',').append(height)
                        .append(",false,0,minecraft:plains\n");
            }
        }
        Files.writeString(terrainFile, csv);
        Path path = directory.resolve("mountain.txt");
        var text = new StringBuilder();
        for (int x = 8; x <= 104; x += 4) text.append("0 ").append(x).append(" 24 64\n");
        Files.writeString(path, text);

        var raw = SharedRouteObjectiveReplay.rawRoad(SharedRouteObjectiveReplay.readPath(path, 0), 5);
        var terrain = RealTerrain.load(terrainFile.toString());
        try (var access = new SavedTerrainAccess(terrain);
             var ignored = BenchmarkPlanningScope.openWithoutStructures()) {
            var field = new RealTerrainField(terrain, 1);
            var config = RoadGenerationConfig.from(ConfigService.get()).snapshot();
            var streams = StreamsReflowingCompat.openSession(null);
            var refusal = assertThrows(ProfileConflict.Rejected.class,
                    () -> TargetYComputation.computeTargetY(access.level, raw.roadSegmentList(), new ArrayList<>(),
                            access.cache, field, config, streams, null, 2, null, null, null));
            assertEquals(ProfileConflict.Reason.CUT_BUDGET, refusal.conflict().reason(),
                    "省略正式选洞回调会把实际洞身误套进地表挖方预算");
            var owner = new Road(access.level, new StructureConnection(
                    raw.roadSegmentList().getFirst().middlePos(), raw.roadSegmentList().getLast().middlePos()), null, config);
            var heights = SavedRoadProfileStages.physicalProfile(owner, raw, access.cache, field, streams);
            assertEquals(raw.roadSegmentList().size(), heights.size());
            assertTrue(heights.get(34) < 80, "同输入正式选洞应能保留平缓穿山高程");
        }

        var prediction = ConfigService.get().structurePrediction();
        boolean previousAvoidance = prediction.structureAvoidanceEnabled();
        Path output = directory.resolve("mountain-profile");
        prediction.setStructureAvoidanceEnabled(true);
        try {
            SavedRouteProfileReplay.main(new String[]{terrainFile.toString(), output.toString(),
                    "--strict-endpoints", "8,64,24", "104,64,24", path.toString()});
            assertTrue(prediction.structureAvoidanceEnabled(), "成功回放结束恢复调用前已启用的建筑预测");
        } finally {
            prediction.setStructureAvoidanceEnabled(previousAvoidance);
        }
        var report = report(output);
        assertEquals("offline-candidate-valid", report.get("result").getAsString(), report.toString());
        assertTrue(report.get("footprintRecoveryComplete").getAsBoolean());
        var earthwork = report.getAsJsonObject("earthwork");
        assertTrue(earthwork.get("deepStations").getAsInt() > 0, "山脊应有超过明挖上限的站点");
        assertEquals(0, earthwork.get("deepWithoutTunnel").getAsInt(), "深切站应全部落入洞段");
        var road = SharedRouteObjectiveReplay.readRoad(output.resolve("mountain.nbt"));
        assertTrue(road.spans().stream().anyMatch(span -> span.type()
                == net.shiroha233.roadweaver.core.model.SpanType.TUNNEL), "正式首稿须保留实际山体洞段");
    }

    @Test
    void terrainAccessProvidesRandomStateForBiomeLookupInStrictReplay() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Path terrain = Files.writeString(directory.resolve("biome-terrain.csv"),
                "x,z,surfaceY,groundY,isWater,waterDepth,biome\n0,0,64,64,false,0,minecraft:plains\n");
        var real = RealTerrain.load(terrain.toString());
        try (var access = new SavedTerrainAccess(real)) {
            assertNotNull(access.cache.getBiome(access.level, 0, 0));
        }
    }

    @Test
    void incompleteFootprintRecoveryKeepsTheCandidateAndReportsTheColumnAndStage() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var road = SharedRouteObjectiveReplay.rawRoad(List.of(new BlockPos(8, 64, 8),
                new BlockPos(32, 64, 8)), 5);
        var report = new LinkedHashMap<String, Object>();
        var result = SavedRouteProfileReplay.recoverFootprint(road,
                () -> { throw new IllegalArgumentException("存档缺少施工或修坡列 42,19"); }, report);
        assertSame(road, result.road(), "输入不全时保留原候选，不能登记成恢复成功");
        assertFalse(result.complete());
        assertEquals("recovery-input-incomplete", result.failureResult());
        assertEquals("recovery-input-incomplete", report.get("recoveryResult"));
        assertEquals(false, report.get("footprintRecoveryComplete"));
        assertEquals("存档缺少施工或修坡列 42,19", report.get("recoveryInputFailure"));
        assertEquals("production-final-footprint", report.get("recoveryInputStage"));

        var cancelled = new CancellationException("取消当前存档回放");
        assertSame(cancelled, assertThrows(CancellationException.class,
                () -> SavedRouteProfileReplay.recoverFootprint(road, () -> { throw cancelled; }, report)));
    }

    @Test
    void predictionSwitchIsRestoredWhenLoadingTheRawPathThrows() throws Exception {
        Path terrain = directory.resolve("exception-terrain.csv");
        Files.writeString(terrain, "x,z,surfaceY,groundY,isWater,waterDepth,biome\n"
                + "0,0,64,64,false,0,minecraft:plains\n");
        var prediction = ConfigService.get().structurePrediction();
        boolean previousAvoidance = prediction.structureAvoidanceEnabled();
        prediction.setStructureAvoidanceEnabled(true);
        try {
            assertThrows(java.nio.file.NoSuchFileException.class,
                    () -> SavedRouteProfileReplay.main(new String[]{terrain.toString(),
                            directory.resolve("exception-profile").toString(), directory.resolve("missing-path.txt").toString()}));
            assertTrue(prediction.structureAvoidanceEnabled(), "异常出口也必须恢复调用前的建筑预测开关");
        } finally {
            prediction.setStructureAvoidanceEnabled(previousAvoidance);
        }
    }

    @Test
    void wetBridgeBetweenHighBanksKeepsTheApproachesAboveGround() throws Exception {
        // 两岸高出水面十八格。桥内有干坡脚，按普通填方压低坡脚会使锁定的起点无法接坡。
        var csv = new StringBuilder("x,z,surfaceY,groundY,isWater,waterDepth,biome\n");
        var raw = new StringBuilder();
        for (int x = 0; x < 192; x++) {
            int distance = Math.max(0, Math.abs(x - 96) - 24);
            int height = Math.min(83, 65 + distance * 2);
            boolean wet = distance == 0;
            for (int z = 0; z < 32; z++) {
                csv.append(x).append(',').append(z).append(',').append(height).append(',')
                        .append(wet ? 55 : height).append(wet ? ",true,10,minecraft:river\n" : ",false,0,minecraft:plains\n");
            }
            if (x >= 16 && x <= 176 && x % 4 == 0) {
                raw.append("0 ").append(x).append(" 16 ").append(height).append(wet ? " W\n" : "\n");
            }
        }
        Path terrain = Files.writeString(directory.resolve("banks.csv"), csv);
        Path path = Files.writeString(directory.resolve("banks.txt"), raw);
        Path output = directory.resolve("bridge");
        SavedRouteProfileReplay.main(new String[]{terrain.toString(), output.toString(),
                "--strict-endpoints", "16,83,16", "176,83,16", path.toString()});
        var result = report(output);
        assertEquals("offline-candidate-valid", result.get("result").getAsString());
        assertEquals(0, result.getAsJsonObject("earthwork").get("maxDryFill").getAsInt(),
                "桥下的干坡脚由桥身跨越，岸上普通路贴地");
        var road = SharedRouteObjectiveReplay.readRoad(output.resolve("banks.nbt"));
        assertEquals(1, road.spans().size());
        assertEquals(net.shiroha233.roadweaver.core.model.SpanType.BRIDGE, road.spans().getFirst().type());
        assertTrue(road.targetY().stream().allMatch(y -> y >= 80), road.targetY().toString());
    }

    @Test
    void strictHighPlateauUsesTheWorldRangePairedWithTheCsv() throws Exception {
        Path terrain = directory.resolve("high.csv");
        var csv = new StringBuilder("x,z,surfaceY,groundY,isWater,waterDepth,biome\n");
        for (int z = 0; z < 32; z++) {
            for (int x = 0; x < 64; x++) {
                csv.append(x).append(',').append(z).append(",1273,1273,false,0,minecraft:plains\n");
            }
        }
        Files.writeString(terrain, csv);
        var hash = java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(terrain));
        Path source = directory.resolve("high.csv.source.json");
        Files.writeString(source, """
                {"csvSha256":"%s","buildRange":{"minY":-64,"maxYExclusive":2048}}
                """.formatted(java.util.HexFormat.of().formatHex(hash)));
        Path path = directory.resolve("high.txt");
        Files.writeString(path, "0 8 16 1273\n0 32 16 1273\n0 56 16 1273\n");
        Path output = directory.resolve("profile");
        String[] args = {terrain.toString(), output.toString(), "--strict-endpoints",
                "8,1273,16", "56,1273,16", path.toString()};
        SavedRouteProfileReplay.main(args);
        assertEquals("offline-candidate-valid", report(output).get("result").getAsString());
        assertEquals(2048, report(output).getAsJsonObject("buildRange").get("maxYExclusive").getAsInt());
        assertTrue(SharedRouteObjectiveReplay.readRoad(output.resolve("high.nbt"))
                .targetY().stream().allMatch(y -> y == 1273));
        Files.writeString(terrain, csv + "\n");
        args[1] = directory.resolve("changed-input").toString();
        assertThrows(java.io.IOException.class, () -> SavedRouteProfileReplay.main(args));
    }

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
        assertEquals(320, report.getAsJsonObject("buildRange").get("maxYExclusive").getAsInt());
        assertTrue(report.get("endpointValid").getAsBoolean(), report.toString());
        assertEquals("offline-candidate-valid", report.get("result").getAsString(), report.toString());
        assertFalse(report.getAsJsonObject("pavement").get("halfSteps").getAsBoolean(),
                "石头整砖夹具不能把整数台阶解释成已铺半砖");
        assertTrue(report.getAsJsonArray("stages").asList().stream()
                .anyMatch(stage -> stage.getAsJsonObject().get("stage").getAsString().equals("finalized-unit-profile")));
    }

    @Test
    void sparseLongEdgeIsUnitizedAndRegradedBeforeTheStrictEndpointRoadIsSaved() throws Exception {
        String previousCap = System.getProperty(RoadConstants.GRADE_CAP_PROPERTY);
        String previousSolver = System.getProperty("roadweaver.profileSolver");
        System.setProperty(RoadConstants.GRADE_CAP_PROPERTY, "loose");
        System.setProperty("roadweaver.profileSolver", "LEGACY");
        try {
            var original = List.of(new BlockPos(8, 64, 16), new BlockPos(28, 66, 16),
                    new BlockPos(29, 67, 16));
            assertEquals(1.6 / 7.0, ProfileReplayMetrics.maxWindowGrade(original), 1e-9,
                    "二十格长边接一格短边时，反向七格窗口跨越两段插值");

            // 全路幅使用同一份旱地列高，保证实际求高能取得新增施工站的地形。
            java.util.function.IntUnaryOperator terrainHeight = x -> x <= 28
                    ? 64 + (int) Math.round(Math.max(0, x - 8) / 10.0) : 67;
            Path terrain = directory.resolve("sparse-terrain.csv");
            var csv = new StringBuilder("x,z,surfaceY,groundY,isWater,waterDepth,biome\n");
            for (int z = 0; z <= 32; z++) {
                for (int x = 0; x <= 48; x++) {
                    int height = terrainHeight.applyAsInt(x);
                    csv.append(x).append(',').append(z).append(',').append(height).append(',').append(height)
                            .append(",false,0,minecraft:plains\n");
                }
            }
            Files.writeString(terrain, csv);
            Path path = directory.resolve("sparse-route.txt");
            Files.writeString(path, "0 8 16 64\n0 28 16 66\n0 29 16 67\n");
            Path output = directory.resolve("sparse-strict");
            SavedRouteProfileReplay.main(new String[]{terrain.toString(), output.toString(),
                    "--strict-endpoints", "8,64,16", "29,67,16", path.toString()});

            var report = report(output);
            assertEquals("offline-candidate-valid", report.get("result").getAsString(), report.toString());
            assertTrue(report.get("endpointValid").getAsBoolean(), report.toString());
            assertTrue(report.get("constructionHeightValid").getAsBoolean(), report.toString());
            var road = SharedRouteObjectiveReplay.readRoad(output.resolve("sparse-route.nbt"));
            var profile = new ArrayList<BlockPos>();
            for (int station = 0; station < road.targetY().size(); station++) {
                profile.add(road.roadSegmentList().get(station).middlePos().atY(road.targetY().get(station)));
            }
            assertEquals(original.getFirst(), profile.getFirst());
            assertEquals(original.getLast(), profile.getLast());
            assertTrue(profile.size() >= 22, "二十一格原路线须补齐单位施工站");
            for (int station = 1; station < profile.size(); station++) {
                var previous = profile.get(station - 1);
                var current = profile.get(station);
                double run = Math.hypot(current.getX() - previous.getX(), current.getZ() - previous.getZ());
                assertTrue(run > 0 && run <= Math.sqrt(2.0) + 1e-9,
                        "最终存档仍有空站或稀疏边，站号 " + station + "，水平距离 " + run);
            }
            assertTrue(profile.stream().anyMatch(point -> point.getY() != terrainHeight.applyAsInt(point.getX())),
                    "坏窗口须经过真实修高，原始插值地形不能直接成为最终剖面");
            assertTrue(ProfileReplayMetrics.maxWindowGrade(profile) <= 1.0 / 7.0 + 1e-9,
                    "从最终NBT重建的剖面必须满足任意七格窗口，实际 "
                            + ProfileReplayMetrics.maxWindowGrade(profile));
        } finally {
            if (previousCap == null) System.clearProperty(RoadConstants.GRADE_CAP_PROPERTY);
            else System.setProperty(RoadConstants.GRADE_CAP_PROPERTY, previousCap);
            if (previousSolver == null) System.clearProperty("roadweaver.profileSolver");
            else System.setProperty("roadweaver.profileSolver", previousSolver);
        }
    }

    @Test
    void endpointCompletionRetainsTheOriginalNearGoalPointAndInputs() {
        var original = List.of(new BlockPos(8, 74, 8), new BlockPos(60, 78, 56));
        var endpoints = new ProfileReplayMetrics.Endpoints(new BlockPos(8, 75, 8), new BlockPos(56, 78, 56));
        var bound = ProfileReplayMetrics.bindEndpoints(original, endpoints);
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
        assertEquals(1.0 / window, ProfileReplayMetrics.maxWindowGrade(profile), 1e-9);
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
