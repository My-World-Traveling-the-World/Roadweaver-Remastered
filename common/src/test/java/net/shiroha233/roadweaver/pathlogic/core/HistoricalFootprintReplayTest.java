/* 文件职责：按历史日志指纹复现主世界整幅争用，区分同线调坡与需要另找走廊的端点。 */
package net.shiroha233.roadweaver.pathlogic.core;

import com.google.common.hash.Hashing;
import com.google.gson.Gson;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.zip.GZIPInputStream;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.config.sub.RoadGenerationConfig;
import net.shiroha233.roadweaver.core.constants.GradeCap;
import net.shiroha233.roadweaver.core.model.CoordKeys;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathfinding.SampledTunnelReplay;
import net.shiroha233.roadweaver.pathfinding.impl.CorridorBan;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.pathlogic.grade.SurfaceGradeLimits;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileFailureSnapshot;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileGradeWindow;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileSlopeLimits;
import net.shiroha233.roadweaver.pathlogic.structures.FootprintStructureFixture;
import net.shiroha233.roadweaver.pathlogic.structures.ObstacleJudge;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder;
import net.shiroha233.roadweaver.pathlogic.tunnel.RoadTunnelBuilder;
import net.shiroha233.roadweaver.pathlogic.validation.HistoricalConstructionReplay;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.planning.terrain.MountainDetourCandidateFilter;
import net.shiroha233.roadweaver.planning.terrain.PinnedMountainDetour;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 旧版同名路线可能走不同站序。每条路分别核对版本、铺面和清空区间。 */
final class HistoricalFootprintReplayTest {
    private record Sample(String name, int version, String footprint, String roadSha256,
                          String profile, String profileSha256, int[][] columns) {}

    private record Witness(int stations, int earlier, int later, int highY, int reachableY, int limiter) {}

    @Test void shortSteepWallClimbsByWideSwitchbacksInBothDirections() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        int width = 5;
        var config = new ModConfig();
        config.roadAppearance().setRoadWidth(width);
        try (var scope = ConfigService.useRouteSettings(config)) {
            var samples = new HashMap<Long, AccurateHeightSample>();
            for (int x = -12; x <= 52; x++) {
                int y = 100 + Math.clamp(3 * x / 2, 0, 60);
                for (int z = -110; z <= 110; z++) {
                    samples.put(CoordKeys.blockXz(x, z), new AccurateHeightSample(y, y, y));
                }
            }
            var terrain = new PinnedMountainDetour.Terrain(96, width, ignored -> samples,
                    AccurateHeightSample::motionBlockingNoLeaves, SurfaceGradeLimits.capture());
            var straight = java.util.stream.IntStream.rangeClosed(0, 40)
                    .mapToObj(x -> new BlockPos(x, 100 + x * 3 / 2, 0)).toList();
            for (boolean reverse : new boolean[]{false, true}) {
                var initial = PathPostProcessor.rasterizeStations(reverse ? straight.reversed() : straight, width);
                var solved = RoadProfileRecovery.solve(initial, width, true, segments -> solve(segments, null, samples),
                        (line, conflict, accept) -> {}, (line, station, conflict, accept) -> {
                            assertTrue(PinnedMountainDetour.search(line, conflict, terrain,
                                    c -> ProfileCandidateScope.testMountainDetour(c.path(), accept)));
                        }, null, (profile, conflict) -> {});
                var centers = solved.segments().stream().map(RoadSegmentPlacement::middlePos).toList();
                assertTrue(centers.stream().anyMatch(p -> p.getZ() < -width));
                assertTrue(centers.stream().anyMatch(p -> p.getZ() > width));
                var road = new RoadData(width, 0, List.of(), List.of(), initial, List.of(),
                        initial.stream().map(p -> p.middlePos().getY()).toList(), 1, 2);
                verifyDetour("双向陡壁", road, solved, samples, width, false);
            }
        }
    }

    @Test void highMountainDetourRebuildsBothDirectionsFromMeasuredTerrain() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        int checked = 0;
        try (var originals = fixture("footprint-history-295-312")) {
            for (var snapshot : new Gson().fromJson(originals, Sample[].class)) {
                if (snapshot.version() != 312) continue;
                var raw = JsonParser.parseString(snapshot.footprint()).getAsJsonObject().get("road");
                var road = RoadData.CODEC.parse(JsonOps.INSTANCE, raw).getOrThrow();
                var samples = new HashMap<Long, AccurateHeightSample>();
                for (var c : snapshot.columns()) addSample(samples, c);
                if (snapshot.name().equals("1056")) readColumns(samples, "1056-mountain-columns");
                readColumns(samples, snapshot.name() + "-detour-columns");
                for (int width : new int[]{3, 5, 7}) {
                    var config = new ModConfig();
                    config.roadAppearance().setRoadWidth(width);
                    try (var scope = ConfigService.useRouteSettings(config)) {
                        for (boolean reverse : new boolean[]{false, true}) {
                            replay(snapshot.name(), road, samples, width, reverse);
                            checked++;
                        }
                    }
                }
            }
        }
        assertEquals(18, checked);
    }

    private static void readColumns(Map<Long, AccurateHeightSample> samples, String name) throws IOException {
        try (var file = fixture(name)) {
            for (var row : new Gson().fromJson(file, int[][].class)) addSample(samples, row);
        }
    }

    private static void addSample(Map<Long, AccurateHeightSample> samples, int[] c) {
        var sample = new AccurateHeightSample(c[2], c[3], c[4]);
        var previous = samples.put(AccurateHeightSample.key(c[0], c[1]), sample);
        if (previous != null) assertEquals(previous, sample);
    }

    /** 首次求坡必须真的遇到跨站锁高，再由生产恢复会话重建全幅站序。 */
    private static void replay(String name, RoadData road, Map<Long, AccurateHeightSample> samples,
                               int width, boolean reverse) throws IOException {
        var base = width == road.width() ? road.roadSegmentList() : PathPostProcessor.rasterizeStations(
                road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList(), width);
        var initial = reverse ? base.reversed() : base;
        int radius = ConfigService.routeSettings().planning().heightAnomalyDetourMaxBlocks();
        var terrain = new PinnedMountainDetour.Terrain(radius, width, positions -> {
            // 落选走廊也必须有列，防止用缺样跳过本应先比较的候选。
            for (var p : positions) assertTrue(samples.containsKey(CoordKeys.blockXz(p)), p::toString);
            return samples;
        }, AccurateHeightSample::motionBlockingNoLeaves, SurfaceGradeLimits.capture());
        var snapshot = name.equals("1056") ? FootprintStructureFixture.mountainVillage() : null;
        var box = switch (name) {
            case "1056" -> FootprintStructureFixture.withSnapshot(snapshot, () -> ObstacleJudge.activeVillageApproachBox(
                    FootprintStructureFixture.mountainConnection(), base.getLast().middlePos(), reverse));
            case "E17" -> new BoundingBox(1215, 303, 1769, 1351, 381, 1850);
            case "E18" -> new BoundingBox(2089, 266, -1399, 2190, 316, -1282);
            default -> throw new AssertionError(name);
        };
        assertNotNull(box);
        var ban = CorridorBan.villageBoxes(box, null);
        var routeConfig = new PathfindingCostConfig();
        var villageConfig = new PathfindingCostConfig();
        villageConfig.setCorridorBan(ban);
        var collisions = new ArrayList<Integer>();
        var solved = RoadProfileRecovery.solve(initial, width, true,
                segments -> solve(segments, segments == initial ? road.spans() : null, samples),
                (line, conflict, accept) -> {}, (line, station, conflict, accept) -> {
                    assertEquals(ProfileConflict.Reason.LOCKED_HEIGHT, conflict.reason());
                    assertTrue(PinnedMountainDetour.search(line, conflict, terrain, proposal -> {
                        if (!MountainDetourCandidateFilter.allowsRoute(routeConfig, proposal.path())) return false;
                        var changed = proposal.changed();
                        var sections = PathPostProcessor.rasterizeStations(proposal.path(), width)
                                .subList(proposal.first(), proposal.last() + 1);
                        java.util.function.Supplier<Boolean> check = () -> MountainDetourCandidateFilter.allowsFootprintChange(
                                villageConfig, sections, pos -> snapshot != null
                                        && (StructureAvoidanceService.shouldAvoidPlanning(pos, 0)
                                                || ObstacleJudge.blocksVillageCluster(pos, 0)),
                                (previous, pos) -> false);
                        boolean allowed = snapshot == null ? check.get() : FootprintStructureFixture.withSnapshot(snapshot, check);
                        if (!allowed && ban.intersectsPath(changed)) {
                            if (snapshot != null) {
                                // 旧折返只看地形可以接坡。用实物证明村口禁行带挡住的确实是冲突线。
                                ProfileCandidateScope.testMountainDetour(proposal.path(), path -> {
                                    var old = ProfileCandidateGeometry.rebuildLocalCandidate(line, initial, path, width);
                                    var blocked = asRoad(road, solve(old, null, samples), width);
                                    assertFalse(HistoricalConstructionReplay.safe(snapshot, blocked, samples));
                                    collisions.add(old.size());
                                    return false;
                                });
                            }
                            return false;
                        }
                        if (!allowed) return false;
                        return ProfileCandidateScope.testMountainDetour(proposal.path(), accept);
                    }), name);
                }, null, (profile, conflict) -> {});
        assertNotSame(initial, solved.segments());
        var result = verifyDetour(name, road, solved, samples, width, reverse);
        var water = HistoricalConstructionReplay.water(result, samples);
        assertTrue(water.safe(), water::toString);
        if (snapshot != null) {
            assertTrue(collisions.contains(1616));
            assertTrue(HistoricalConstructionReplay.safe(snapshot, result, samples));
            try (var file = fixture("1056-existing-road")) {
                var oldPavement = new HashSet<Long>();
                for (var pos : new Gson().fromJson(file, int[][].class)) oldPavement.add(CoordKeys.blockXz(pos[0], pos[1]));
                assertEquals(180, oldPavement.size());
                assertTrue(HistoricalConstructionReplay.avoidsRoad(result, samples, oldPavement));
            }
        }
    }

    private static RoadProfileRecovery.Profile solve(List<RoadSegmentPlacement> segments,
            List<RoadSpan> initial, Map<Long, AccurateHeightSample> samples) {
        var centers = segments.stream().map(RoadSegmentPlacement::middlePos).toList();
        int n = centers.size();
        var cfg = RoadGenerationConfig.from(ConfigService.routeSettings());
        var spans = initial == null ? SampledTunnelReplay.crossings(segments, samples, cfg.bridgeMinWaterDepth()) : initial;
        var crossing = TargetYComputation.crossings(centers, spans);
        var inputs = TargetTerrainInputs.sample(segments, centers, cfg.averagingRadius(), positions -> samples,
                AccurateHeightSample::motionBlockingNoLeaves, p -> fail("缺少中心列 " + p));
        var terrain = inputs.terrainY();
        var locks = new LegacyTargetProfile.BoundaryLocks(true, true, true, false, false, null, null,
                terrain[0], terrain[n - 1]);
        var locked = locks.pinnedMask(n);
        int[] water = new int[n];
        Arrays.fill(water, Integer.MIN_VALUE);
        for (int i = 0; i < n; i++) {
            if (crossing.all()[i]) water[i] = SampledTunnelReplay.waterSurface(segments.get(i), samples);
        }
        var floors = ShortCrossingFloors.calculate(crossing.ranges(), terrain, crossing.bridges(),
                i -> water[i]);
        var excavation = RoadSpanProfileOps.excavationMask(centers, spans);
        var request = new TargetYComputation.Request(null, segments, spans, null, null, cfg, null, null, cfg.bridgeMinWaterDepth());
        var solver = new TargetProfileSolver.Request(null, centers, inputs.base(), terrain, crossing.bridges(), excavation,
                locked, terrain[0], terrain[n - 1], cfg, SurfaceGradeLimits.capture(), null, crossing.all());
        var prepared = new TargetYComputation.PreparedProfile(solver, crossing.ranges(), locks, floors, water, samples);
        var options = new TargetYComputation.Options(null, null, false, preview -> RoadSpanProfileOps.excavationMask(
                centers, SampledTunnelReplay.refine(spans, segments, preview, samples)));
        var stations = new LegacyTargetProfile.Stations(centers, terrain, crossing.all(), excavation, locked, crossing.ranges());
        var preferred = LegacyTargetProfile.apply(inputs.base().clone(), stations, spans, cfg, locks, null,
                new LegacyTargetProfile.WorldPasses() {
                    @Override public void crossing(int[] profile) {
                        RoadSpanProfileOps.applyCrossingProfiles(centers, profile, crossing.ranges(), cfg, i -> water[i], floors);
                    }
                    // 三份样本只有陆地和内河，海底转换需要世界信息。
                    @Override public int[] undersea(int[] profile) { return profile; }
                });
        int[] ceilings = new int[n];
        Arrays.fill(ceilings, Integer.MAX_VALUE);
        int[] y = TargetYComputation.closeLegacyProfile(request, options, prepared, preferred, ceilings, inputs.base(), null);
        var heights = Arrays.stream(y).boxed().toList();
        var selected = SampledTunnelReplay.refine(spans, segments, heights, samples);
        return new RoadProfileRecovery.Profile(segments, selected, heights);
    }

    private static InputStreamReader fixture(String name) throws IOException {
        return new InputStreamReader(new GZIPInputStream(Objects.requireNonNull(
                HistoricalFootprintReplayTest.class.getResourceAsStream("/construction/" + name + ".json.gz"))),
                StandardCharsets.UTF_8);
    }

    /** 高程只从原始精采列和两个锁高端点取得。洞段由整幅选址器重建。 */
    private static RoadData verifyDetour(String name, RoadData road, RoadProfileRecovery.Profile profile,
            Map<Long, AccurateHeightSample> samples, int width, boolean reverse) {
        var segments = profile.segments();
        var centers = segments.stream().map(RoadSegmentPlacement::middlePos).toList();
        assertNull(ProfileCandidateScope.mountainReference(centers));
        int n = centers.size();
        var terrain = centers.stream().mapToInt(p -> samples.get(CoordKeys.blockXz(p)).motionBlockingNoLeaves()).toArray();
        var spans = profile.spans();
        var heights = profile.heights();
        var y = heights.stream().mapToInt(Integer::intValue).toArray();
        assertEquals(reverse ? road.targetY().getLast() : road.targetY().getFirst(), y[0]);
        assertEquals(reverse ? road.targetY().getFirst() : road.targetY().getLast(), y[n - 1]);
        var crossing = TargetYComputation.crossings(centers, spans);
        var window = ProfileGradeWindow.from(centers, crossing.all(), null, GradeCap.Mode.LOOSE);
        assertArrayEquals(y, new ProfileSlopeLimits(n, 1, 1, null, window).upperEnvelope(y));
        var tunnels = RoadSpanProfileOps.excavationMask(centers, spans);
        int variation = 0, deep = 0, fill = 0;
        for (int i = 0; i < n; i++) {
            if (i > 0) variation += Math.abs(y[i] - y[i - 1]);
            var section = PlannedSectionBuilder.plannedSection(segments.get(i), i, centers, y, i);
            int cut = terrain[i] - y[i];
            if (tunnels[i]) {
                for (var pos : section.shell()) assertNotNull(samples.get(CoordKeys.blockXz(pos)), pos::toString);
            }
            for (var pos : section.road()) {
                int diff = samples.get(CoordKeys.blockXz(pos)).motionBlockingNoLeaves() - pos.getY();
                cut = Math.max(cut, diff);
                fill = Math.max(fill, -diff);
            }
            if (cut > 10) {
                assertTrue(tunnels[i], "深切方未选洞 " + i);
                deep++;
            }
        }
        assertTrue(deep > 0);
        assertTrue(fill <= 5);
        int limit = switch (name) {
            case "E17" -> 262;
            case "E18" -> width == 7 ? 256 : 258;
            case "1056", "双向陡壁" -> Math.abs(y[0] - y[n - 1]);
            default -> throw new AssertionError(name);
        };
        assertTrue(variation <= limit, name + " 累计起伏 " + variation);
        if (name.equals("E18")) {
            assertEquals(1, crossing.ranges().size());
            var bridge = crossing.ranges().getFirst();
            assertEquals(SpanType.BRIDGE, bridge.type());
            for (int i = bridge.start(); i <= bridge.end(); i++) {
                assertEquals(width == 7 ? 1870 : 1873, centers.get(i).getX());
                var wetColumns = PlannedSectionBuilder.plannedSection(segments.get(i), i, centers, y, i).road().stream()
                        .filter(pos -> {
                            var sample = samples.get(CoordKeys.blockXz(pos));
                            return sample.worldSurfaceWg() > sample.oceanFloorWg();
                        }).toList();
                int minimumDeck = wetColumns.isEmpty() ? 64 : 65;
                assertTrue(y[i] >= minimumDeck && y[i] <= 66,
                        name + " width=" + width + " reverse=" + reverse + " bridgeStation=" + i
                                + " y=" + y[i] + " center=" + centers.get(i) + " wetColumns=" + wetColumns);
            }
        } else {
            assertTrue(crossing.ranges().isEmpty());
        }
        var result = asRoad(road, profile, width);
        var check = RoadDataValidator.validateForPublication(result);
        assertTrue(check.valid(), check::toString);
        return result;
    }

    private static RoadData asRoad(RoadData road, RoadProfileRecovery.Profile profile, int width) {
        return new RoadData(width, road.roadType(), road.materials(), road.slabMaterials(), profile.segments(),
                profile.spans(), profile.heights(), road.ownerA2dKey(), road.ownerB2dKey());
    }

    @Test void recordedPavementReallyEntersAnotherStationsClearance() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var expected = new HashMap<>(Map.of(
                "E17-312", new Witness(1601, 49, 52, 309, 271, 383),
                "E18-312", new Witness(1101, 459, 463, 258, 163, 534),
                "1056-312", new Witness(1134, 1026, 1031, 235, 186, 818),
                "E17-300", new Witness(1610, 49, 52, 0, 0, -1),
                "1056-295", new Witness(1080, 997, 1001, 0, 0, -1)));
        var settings = new ModConfig();
        settings.roadAppearance().setRoadClearHeight(4);
        settings.roadAppearance().setTunnelClearHeight(5);
        try (var scope = ConfigService.useRouteSettings(settings);
             var reader = fixture("footprint-history-295-312")) {
            for (var sample : new Gson().fromJson(reader, Sample[].class)) {
                String key = sample.name() + "-" + sample.version();
                var witness = expected.remove(key);
                assertNotNull(witness, key);
                assertEquals(sample.roadSha256(), digest(sample.footprint()), key);
                var snapshot = JsonParser.parseString(sample.footprint()).getAsJsonObject();
                assertEquals("minecraft:overworld", snapshot.get("dimension").getAsString());
                assertEquals(RoadTunnelBuilder.roofOffset(), snapshot.get("roofOffset").getAsInt());
                var road = RoadData.CODEC.parse(JsonOps.INSTANCE, snapshot.get("road")).getOrThrow();
                assertEquals(witness.stations(), road.roadSegmentList().size(), key);
                assertTrue(RoadDataValidator.validateFinalRoad(road).valid(), key);
                var clash = RoadDataValidator.findFootprintClash(road, List.of(), i -> false);
                assertNotNull(clash, key);
                assertEquals(witness.earlier(), clash.earlier(), key);
                assertEquals(witness.later(), clash.later(), key);
                var collision = clash.pavementConflict();
                assertNotNull(collision, key);
                assertEquals(CoordKeys.blockXz(clash.column()), CoordKeys.blockXz(collision.pavement()), key);
                int pavement = collision.pavement().getY();
                assertTrue(pavement >= collision.clearanceMinY() && pavement <= collision.clearanceMaxY(), key);
                assertEquals("full-width-clearance-conflict", RoadDataValidator.validateForPublication(road).reason(), key);
                if (sample.version() == 312) {
                    assertEquals(sample.profileSha256(), digest(sample.profile()), key);
                    var input = new Gson().fromJson(sample.profile(), ProfileFailureSnapshot.class);
                    assertEquals(snapshot.get("connection").getAsString(), input.connection());
                    checkTerrain(road, input, sample.columns());
                    checkEndpoint(road, input, witness);
                }
            }
        }
        assertTrue(expected.isEmpty(), () -> "缺少历史快照 " + expected.keySet());
    }

    /** 精采缓存的列按 X、Z、地表、洋底、去叶阻挡高度保存。核对铺面和洞壳时禁止借用附近列。 */
    private static void checkTerrain(RoadData road, ProfileFailureSnapshot input, int[][] columns) {
        var samples = new HashMap<Long, AccurateHeightSample>();
        for (int[] row : columns) {
            var sample = new AccurateHeightSample(row[2], row[3], row[4]);
            assertEquals(sample.worldSurfaceWg(), sample.motionBlockingNoLeaves());
            assertNull(samples.put(AccurateHeightSample.key(row[0], row[1]), sample));
        }
        var segments = road.roadSegmentList();
        var centers = segments.stream().map(RoadSegmentPlacement::middlePos).toList();
        var terrain = TargetTerrainInputs.sample(segments, centers, 0, positions -> {
            for (var pos : positions) assertNotNull(samples.get(CoordKeys.blockXz(pos)), pos::toString);
            return samples;
        }, AccurateHeightSample::motionBlockingNoLeaves, pos -> fail("缺少中心列 " + pos));
        assertArrayEquals(input.terrain(), terrain.terrainY());
        var tunnel = RoadSpanProfileOps.excavationMask(centers, road.spans());
        int[] heights = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        for (int i = 0; i < centers.size(); i++) {
            if (!tunnel[i]) continue;
            var section = PlannedSectionBuilder.plannedSection(segments.get(i), i, centers, heights, i);
            assertNotNull(section);
            for (var pos : section.shell()) assertNotNull(samples.get(CoordKeys.blockXz(pos)), pos::toString);
        }
    }

    /** 同站序首份求坡快照只提供地形。跨越不限填方、普通站允许填满八格，算出原走廊能接到的最高位置。 */
    private static void checkEndpoint(RoadData road, ProfileFailureSnapshot input, Witness witness) {
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        assertArrayEquals(input.stationXZ(), centers.stream().mapToLong(CoordKeys::blockXz).toArray());
        var crossing = input.crossing();
        for (var span : road.spans()) {
            if (span.type() == SpanType.TUNNEL) continue;
            assertTrue(span.type() == SpanType.BRIDGE || span.type() == SpanType.ROAD_CROSSING);
            int first = centers.indexOf(span.start()), last = centers.indexOf(span.end());
            Arrays.fill(crossing, Math.min(first, last), Math.max(first, last) + 1, true);
        }
        var window = ProfileGradeWindow.from(centers, crossing, input.deckFloor(), GradeCap.Mode.LOOSE);
        var pairs = TargetYComputation.plannedWholeStepPairs(road.roadSegmentList());
        var slopes = new ProfileSlopeLimits(centers.size(), 1, 1, pairs, window);
        int[] upper = input.terrain();
        for (int i = 0; i < upper.length; i++) {
            upper[i] = crossing[i] ? Integer.MAX_VALUE : upper[i] + RoadConstructionSafety.MAX_LOCAL_CENTER_GRADE_DEPTH;
        }
        int last = upper.length - 1;
        upper[0] = road.targetY().getFirst();
        upper[last] = road.targetY().getLast();
        int high = upper[0] > upper[last] ? 0 : last;
        int reachableY = slopes.upperEnvelope(upper)[high];
        assertEquals(witness.highY(), upper[high]);
        assertEquals(witness.reachableY(), reachableY);
        assertEquals(witness.limiter(), slopes.limitingStation(high, upper, reachableY));
        assertTrue(reachableY < upper[high], "固定几何下只调洞身高度仍无法接回高端");
    }

    private static String digest(String json) {
        return Hashing.sha256().hashString(json, StandardCharsets.UTF_8).toString();
    }
}
