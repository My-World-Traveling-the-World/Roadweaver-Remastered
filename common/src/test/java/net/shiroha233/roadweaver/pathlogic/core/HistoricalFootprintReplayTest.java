/* 文件职责：按历史日志指纹复现主世界整幅争用，区分同线调坡与需要另找走廊的端点。 */
package net.shiroha233.roadweaver.pathlogic.core;

import com.google.common.hash.Hashing;
import com.google.gson.Gson;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.zip.GZIPInputStream;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.constants.GradeCap;
import net.shiroha233.roadweaver.core.model.CoordKeys;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileFailureSnapshot;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileGradeWindow;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileSlopeLimits;
import net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder;
import net.shiroha233.roadweaver.pathlogic.tunnel.RoadTunnelBuilder;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 旧版同名路线可能走不同站序。每条路分别核对版本、铺面和清空区间。 */
final class HistoricalFootprintReplayTest {
    private record Sample(String name, int version, String footprint, String roadSha256,
                          String profile, String profileSha256, int[][] columns) {}

    private record Witness(int stations, int earlier, int later, int highY, int reachableY, int limiter) {}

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
             var stream = new GZIPInputStream(Objects.requireNonNull(getClass().getResourceAsStream(
                     "/construction/footprint-history-295-312.json.gz")));
             var reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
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
