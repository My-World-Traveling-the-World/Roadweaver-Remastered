/* 文件职责：侧移只交付有界几何草案，固定端、元数据和定稿层高不能被改写。 */
package net.shiroha233.roadweaver.pathlogic.core;

import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.stream.IntStream;
import java.util.zip.GZIPInputStream;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadHeightInterpolator;
import net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder;
import net.shiroha233.roadweaver.pathlogic.tunnel.RoadTunnelBuilder;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator.FootprintClash;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 真实快照提供旧走廊与洞壳，新占地的地形、保护和覆土仍需后续重新采样验收。 */
class ProfileLateralDetourTest {
    @BeforeAll static void bootstrap() { SharedConstants.tryDetectVersion(); Bootstrap.bootStrap(); }

    @Test void candidatesAreDeterministicBoundedAndKeepFinalHeightReferences() {
        var before = example(List.of());
        var clash = clash();
        var result = ProfileLateralDetour.candidates(before, 5, clash);
        assertEquals(4, result.size());
        assertEquals(result, ProfileLateralDetour.candidates(before, 5, clash));
        for (var candidate : result) {
            assertEquals(before.segments().size(), candidate.size());
            assertEquals(before.segments().getFirst().middlePos().atY(before.heights().getFirst()), candidate.getFirst());
            assertEquals(before.segments().getLast().middlePos().atY(before.heights().getLast()), candidate.getLast());
            for (int i = 0; i < candidate.size(); i++) {
                assertEquals(before.heights().get(i).intValue(), candidate.get(i).getY());
                var old = before.segments().get(i).middlePos();
                assertTrue(Math.hypot((long) old.getX() - candidate.get(i).getX(),
                        (long) old.getZ() - candidate.get(i).getZ()) <= 10.0);
            }
            assertNotEquals(before.segments().get(10).middlePos().getY(), candidate.get(10).getY(),
                    "中心仍带旧地形Y时必须保留定稿层高");
        }
    }

    @Test void fixedMetadataStopsItsLegAndTruncatesTheOtherApproach() {
        for (var type : List.of(SpanType.PROTECTED_GAP, SpanType.NETWORK_REUSE, SpanType.JUNCTION_ANCHOR)) {
            var original = example(List.of());
            var span = new RoadSpan(original.segments().get(8).middlePos(), original.segments().get(12).middlePos(), type);
            var approachAnchor = new RoadSpan(original.segments().get(64).middlePos(),
                    original.segments().get(66).middlePos(), type);
            var before = example(List.of(span, approachAnchor));
            var result = ProfileLateralDetour.candidates(before, 5, clash());
            assertFalse(result.isEmpty(), type.toString());
            for (var candidate : result) for (int i = 8; i <= 12; i++)
                assertEquals(before.segments().get(i).middlePos().atY(before.heights().get(i)), candidate.get(i), type.toString());
            for (var candidate : result) for (int i = 64; i <= 66; i++)
                assertEquals(before.segments().get(i).middlePos().atY(before.heights().get(i)), candidate.get(i), type.toString());
            var both = new ArrayList<>(before.spans());
            both.add(new RoadSpan(original.segments().get(71).middlePos(), original.segments().get(75).middlePos(), type));
            assertTrue(ProfileLateralDetour.candidates(example(both), 5, clash()).isEmpty(), type.toString());
        }
    }

    @Test void unresolvedFixedMetadataAndInvalidWitnessesYieldNoCandidates() {
        var before = example(List.of(new RoadSpan(new BlockPos(900, 3, 900), new BlockPos(901, 3, 900),
                SpanType.NETWORK_REUSE)));
        assertTrue(ProfileLateralDetour.candidates(before, 5, clash()).isEmpty());
        before = example(List.of());
        assertTrue(ProfileLateralDetour.candidates(before, 5, new FootprintClash(BlockPos.ZERO, -1, 50)).isEmpty());
        assertTrue(ProfileLateralDetour.candidates(before, 5, new FootprintClash(BlockPos.ZERO, 10, 10)).isEmpty());
    }

    @Test void bothHardEndpointsRemainFixedEvenWhenTheirFullWidthsOverlap() {
        var before = example(List.of());
        int last = before.segments().size() - 1;
        var firstColumns = before.segments().getFirst().positions().stream().map(column -> column.atY(0)).toList();
        var shared = before.segments().getLast().positions().stream().map(column -> column.atY(0))
                .filter(firstColumns::contains).findFirst().orElseThrow();
        assertNotEquals(before.segments().getFirst().middlePos().getY(), before.heights().getFirst());
        assertTrue(ProfileLateralDetour.candidates(before, 5, new FootprintClash(shared, 0, last)).isEmpty(),
                "首末重叠也须保留定稿硬端并交回后续规划");
    }

    @Test void tunnelJunctionUsesTheExistingMovablePhysicalSpanRule() {
        var before = example(List.of());
        var spans = List.of(new RoadSpan(before.segments().getFirst().middlePos(),
                before.segments().getLast().middlePos(), SpanType.TUNNEL_JUNCTION));
        assertFalse(ProfileLateralDetour.candidates(example(spans), 5, clash()).isEmpty());
    }

    @Test void enclosingAcceptedPlatformsKeepBothConflictLegsFixed() {
        var before = example(List.of());
        RoadProfileRecovery.solveRetainingPlatform(before, 8, 12, 244, 7, 13, line -> before, first -> {
            RoadProfileRecovery.solveRetainingPlatform(first, 71, 75, 251, 70, 76, line -> first, second -> {
                assertTrue(ProfileLateralDetour.candidates(second, 5, clash()).isEmpty());
                return second;
            });
            return first;
        });
        assertFalse(ProfileLateralDetour.candidates(before, 5, clash()).isEmpty(), "离开作用域后临时平台锁必须撤销");
    }

    @Test void oneAcceptedCorePermitsTheOtherLegWithoutMovingAnyRetainedStation() {
        var before = example(List.of());
        RoadProfileRecovery.solveRetainingPlatform(before, 8, 12, 244, 7, 13, line -> before, first -> {
            RoadProfileRecovery.solveRetainingPlatform(first, 64, 66, 251, 63, 67, line -> first, second -> {
                var candidates = ProfileLateralDetour.candidates(second, 5, clash());
                assertEquals(2, candidates.size(), "剩余可移动路腿仍应生成两侧候选");
                for (var candidate : candidates) {
                    for (int i : new int[] {0, 8, 9, 10, 11, 12, 64, 65, 66, candidate.size() - 1})
                        assertEquals(before.segments().get(i).middlePos().atY(before.heights().get(i)), candidate.get(i));
                    assertNotEquals(before.segments().get(clash().later()).middlePos().atY(before.heights().get(clash().later())),
                            candidate.get(clash().later()), "候选须实际移动未锁定的冲突路腿");
                    for (int i = 0; i < candidate.size(); i++)
                        assertEquals(before.heights().get(i).intValue(), candidate.get(i).getY());
                }
                return second;
            });
            return first;
        });
    }

    @Test void realE18CandidateMovesAnActualShellAwayFromItsConflictColumn() throws Exception {
        RoadData road = e18();
        var before = RoadProfileRecovery.Profile.fromRoad(road);
        assertNotNull(RoadDataValidator.findFootprintClash(road, List.of(), ignored -> false), "真实E18输入须保留共列冲突");
        var witness = separatedTunnelWitness(before, road.width());
        var originalCenters = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] originalHeights = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        var earlierColumns = shellColumns(road.roadSegmentList(), originalCenters, originalHeights, witness.earlier());
        var laterColumns = shellColumns(road.roadSegmentList(), originalCenters, originalHeights, witness.later());
        assertTrue(earlierColumns.contains(witness.column().atY(0)) && laterColumns.contains(witness.column().atY(0)));
        var result = ProfileLateralDetour.candidates(before, road.width(), witness);
        assertFalse(result.isEmpty());
        boolean movedColumn = false;
        boolean separatedShells = false;
        for (var candidate : result) {
            var sections = PathPostProcessor.rasterizeStations(candidate, road.width());
            int[] heights = candidate.stream().mapToInt(BlockPos::getY).toArray();
            var firstShell = shellColumns(sections, candidate, heights, witness.earlier());
            var secondShell = shellColumns(sections, candidate, heights, witness.later());
            separatedShells |= firstShell.stream().noneMatch(secondShell::contains);
            for (int station : new int[] {witness.earlier(), witness.later()}) {
                if (candidate.get(station).equals(road.roadSegmentList().get(station).middlePos().atY(road.targetY().get(station))))
                    continue;
                var shell = PlannedSectionBuilder.plannedSection(sections.get(station), station, candidate, heights, station);
                assertNotNull(shell);
                movedColumn |= shell.shell().stream().noneMatch(column -> column.getX() == witness.column().getX()
                        && column.getZ() == witness.column().getZ());
            }
            assertEquals(road.roadSegmentList().getFirst().middlePos().atY(road.targetY().getFirst()), candidate.getFirst());
            assertEquals(road.roadSegmentList().getLast().middlePos().atY(road.targetY().getLast()), candidate.getLast());
            for (int i = 0; i < candidate.size(); i++) assertEquals(road.targetY().get(i).intValue(), candidate.get(i).getY());
        }
        assertTrue(movedColumn, "至少一条真实侧移须改变原冲突列，整路可施工性仍交正式入口验收");
        assertTrue(separatedShells, "至少一条候选的两侧完整洞壳须在XZ上分离，新增占地仍需地形与保护采样");
    }

    private static Set<BlockPos> shellColumns(List<RoadSegmentPlacement> stations, List<BlockPos> centers,
            int[] heights, int station) {
        var section = PlannedSectionBuilder.plannedSection(stations.get(station), station, centers, heights, station);
        assertNotNull(section);
        var columns = new HashSet<BlockPos>();
        for (var column : section.shell()) columns.add(column.atY(0));
        assertFalse(columns.isEmpty());
        return columns;
    }

    private static FootprintClash separatedTunnelWitness(RoadProfileRecovery.Profile before, int width) {
        var centers = before.segments().stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] heights = before.heights().stream().mapToInt(Integer::intValue).toArray();
        boolean[] tunnel = RoadSpanProfileOps.excavationMask(centers, before.spans());
        var visits = new HashMap<BlockPos, List<Integer>>();
        for (int i = 0; i < centers.size(); i++) {
            if (!tunnel[i]) continue;
            var section = PlannedSectionBuilder.plannedSection(before.segments().get(i), i, centers, heights, i);
            if (section == null) continue;
            for (var column : section.shell()) {
                var earlier = visits.computeIfAbsent(column.atY(0), ignored -> new ArrayList<>());
                for (int previous : earlier) {
                    int firstY = RoadHeightInterpolator.getInterpolatedYNear(column.getX(), column.getZ(),
                            centers, heights, previous, 2);
                    int secondY = RoadHeightInterpolator.getInterpolatedYNear(column.getX(), column.getZ(),
                            centers, heights, i, 2);
                    if (i - previous <= 2 * width || Math.abs(secondY - firstY) < 2
                            || Math.abs(secondY - firstY) >= RoadTunnelBuilder.roofOffset() + 4) continue;
                    return new FootprintClash(column, previous, i);
                }
                earlier.add(i);
            }
        }
        throw new AssertionError("E18未找到可侧移的真实两腿洞壳重叠");
    }

    private static RoadProfileRecovery.Profile example(List<RoadSpan> spans) {
        var points = new ArrayList<BlockPos>();
        for (int z = -20; z <= 20; z++) points.add(new BlockPos(0, 13, z));
        for (int x = 1; x <= 3; x++) points.add(new BlockPos(x, 13, 20));
        for (int z = 19; z >= -20; z--) points.add(new BlockPos(3, 13, z));
        var segments = PathPostProcessor.rasterizeStations(points, 5);
        var heights = IntStream.range(0, points.size()).mapToObj(i -> i < 44 ? 244 : 251).toList();
        return new RoadProfileRecovery.Profile(segments, spans, heights);
    }

    private static FootprintClash clash() { return new FootprintClash(new BlockPos(1, 244, -10), 10, 73); }

    private static RoadData e18() throws Exception {
        try (var stream = new GZIPInputStream(Objects.requireNonNull(ProfileLateralDetourTest.class.getResourceAsStream(
                "/construction/complete-corridors-307.json.gz")));
                var reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
            for (var value : JsonParser.parseReader(reader).getAsJsonObject().getAsJsonArray("cases")) {
                var item = value.getAsJsonObject();
                if (item.get("name").getAsString().equals("E18"))
                    return RoadData.CODEC.parse(JsonOps.INSTANCE, item.get("road")).getOrThrow();
            }
        }
        throw new AssertionError("缺少真实E18完整走廊");
    }
}
