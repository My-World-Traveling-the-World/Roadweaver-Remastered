/* 文件职责：从正式水域收尾入口验证多站留缺和不同流体恢复的衔接。 */
package net.shiroha233.roadweaver.tuning;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.LongSupplier;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.RoadGenerationConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.core.Road;
import net.shiroha233.roadweaver.pathlogic.structures.BenchmarkPlanningScope;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadWaterValidator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.persistence.RoadConstructionLedger;
import net.shiroha233.roadweaver.runtime.ConnectionRecoveryBudget;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class WaterRecoveryFinalizerTest {
    @TempDir Path directory;

    @BeforeAll static void bootstrap() { SharedConstants.tryDetectVersion(); Bootstrap.bootStrap(); }

    @Test void fiveSeparatePondsKeepAllOtherStations() throws Exception {
        verify(Set.of(28, 48, 68, 88, 108), -1);
    }

    @Test void fiveContinuousWetStationsKeepAllOtherStations() throws Exception {
        verify(Set.of(60, 61, 62, 63, 64), -1);
    }

    @Test void expiredSearchBudgetStillPreservesDryBanksInOnePass() throws Exception {
        var constructor = ConnectionRecoveryBudget.Ledger.class.getDeclaredConstructor(long.class, LongSupplier.class);
        constructor.setAccessible(true);
        var ledger = constructor.newInstance(0L, (LongSupplier) () -> 1L);
        var edge = new StructureConnection(new BlockPos(8, 64, 16), new BlockPos(135, 64, 16));
        try (var budget = ledger.open(edge)) {
            assertFalse(ConnectionRecoveryBudget.hasTime());
            var result = verify(Set.of(48, 49, 68, 69), -1);
            assertEquals(2, fluidGaps(result.road()).size());
            assertTrue(result.queries() <= 200);
        }
    }

    @Test void waterThenLavaKeepBothLocalRecoveryResults() throws Exception { verify(Set.of(28), 108); }

    @Test void lavaThenWaterKeepBothLocalRecoveryResults() throws Exception { verify(Set.of(108), 28); }

    @Test void manyPondsUseABoundedNumberOfFullWidthFluidSnapshots() throws Exception {
        var ponds = IntStream.rangeClosed(28, 108).filter(x -> (x & 1) == 0)
                .boxed().collect(Collectors.toSet());
        var observation = verify(ponds, -1);
        System.out.println("WATER-BATCH ponds=" + ponds.size() + " loadedChunkQueries=" + observation.queries());
        assertTrue(observation.queries() <= 200,
                "水站数量不应使正式流体快照重复扫描整路，queries=" + observation.queries());
        assertEquals(ponds.size(), fluidGaps(observation.road()).size());
    }

    @Test void aLongContinuousPondBuildsOneGapRange() throws Exception {
        var ponds = IntStream.rangeClosed(48, 88).boxed().collect(Collectors.toSet());
        var observation = verify(ponds, -1);
        var gaps = fluidGaps(observation.road());
        assertEquals(1, gaps.size(), "连续涉水站应共享一个范围，避免后续跨度掩码反复扫描");
        assertEquals(new BlockPos(48, 64, 16), gaps.getFirst().start());
        assertEquals(new BlockPos(88, 64, 16), gaps.getFirst().end());
        assertTrue(observation.queries() <= 200);
        System.out.println("WATER-BATCH continuousStations=" + ponds.size()
                + " ranges=" + gaps.size() + " loadedChunkQueries=" + observation.queries());
    }

    @Test void sampledWideWaterCanUseABridgeBeforeResortingToGaps() throws Exception {
        var ponds = IntStream.rangeClosed(48, 88).boxed().collect(Collectors.toSet());
        var result = finish(ponds, -1, 14, true);
        var candidate = result.road();
        assertTrue(fluidGaps(candidate).isEmpty());
        assertTrue(candidate.spans().stream().anyMatch(span -> span.type() == SpanType.BRIDGE));
        for (int x : ponds) assertTrue(candidate.targetY().get(x - 8) >= 68);
        assertEquals(64, candidate.targetY().getFirst());
        assertEquals(64, candidate.targetY().getLast());
    }

    @Test void backgroundConstructionWriteDoesNotPauseUnrelatedWorldLedgerCallers() throws Exception {
        try (var access = access(Set.of(), 14)) {
            assertTrue(RoadConstructionLedger.isAvailable(access.level));
            assertTrue(RoadConstructionLedger.flushBackfill(access.level));
        }
    }

    @Test void waterOnlyOnTheOuterShoulderStillRetainsItsStation() throws Exception {
        verify(Set.of(60), -1, 18);
        var crossing = finish(Set.of(60), -1, 18, true).road();
        assertTrue(fluidGaps(crossing).isEmpty());
        assertTrue(crossing.spans().stream().anyMatch(span -> span.type() == SpanType.ROAD_CROSSING));
        assertTrue(crossing.targetY().get(60 - 8) >= 68);
    }

    @Test void waterBeforeLavaOnTheSameStationKeepsTheHazardRecoveryStage() throws Exception {
        verify(Set.of(60), 60);
        var protectedRoad = finish(Set.of(60), 60, 14, true).road();
        assertTrue(ConstructionSpanMasks.of(protectedRoad, 0).protectedGapAt(60 - 8));
    }

    @Test void formalBatchRejectsAnAllWetRoadAndAnAlreadyFullyGappedRoad() throws Exception {
        var ponds = IntStream.range(8, 136).boxed().collect(Collectors.toSet());
        try (var access = access(ponds, 14)) {
            var road = road();
            var streams = StreamsReflowingCompat.openSession(null);
            assertNull(FinalRoadWaterValidator.retainProtectedGaps(access.level, road, access.cache, streams));
            var fullGap = new RoadSpan(road.roadSegmentList().getFirst().middlePos(),
                    road.roadSegmentList().getLast().middlePos(), SpanType.PROTECTED_GAP, "fluid");
            var gapped = new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                    road.roadSegmentList(), List.of(fullGap), road.targetY(), road.ownerA2dKey(), road.ownerB2dKey());
            assertNull(FinalRoadWaterValidator.retainProtectedGaps(access.level, gapped, access.cache, streams));
        }
    }

    @Test void formalBatchKeepsTheSameColumnOnADryUpperLayer() throws Exception {
        try (var access = access(Set.of(32), 14)) {
            var low = new BlockPos(32, 64, 16);
            var centers = new ArrayList<BlockPos>();
            for (int i = 0; i <= 24; i++) centers.add(low.east(i).above(i / 2));
            var high = low.above(12);
            centers.add(high.east(24).north());
            for (int i = 23; i >= 0; i--) centers.add(high.east(i).north());
            centers.add(high);
            var placements = centers.stream().map(point -> new RoadSegmentPlacement(point, List.of(point))).toList();
            var road = new RoadData(1, 0, List.of(), List.of(), placements, List.of(),
                    centers.stream().map(BlockPos::getY).toList(), 1, 2);
            var streams = StreamsReflowingCompat.openSession(null);
            var result = FinalRoadWaterValidator.retainProtectedGaps(access.level, road, access.cache, streams);
            assertNotNull(result);
            assertTrue(FinalRoadWaterValidator.validate(access.level, result, access.cache, streams).safe());
            var masks = ConstructionSpanMasks.of(result, 0);
            assertTrue(masks.protectedGapAt(0));
            assertFalse(masks.protectedGapAt(centers.size() - 1), "下层缺口不能隐去同 XZ 的上层干路");
            assertEquals(road.targetY(), result.targetY());
        }
    }

    @Test void formalBatchPropagatesCancellationWithoutReadingTheWorld() throws Exception {
        try (var access = access(Set.of(60), 14)) {
            var road = road();
            int before = access.loadedChunkQueries();
            Thread.currentThread().interrupt();
            try {
                assertThrows(CancellationException.class, () -> FinalRoadWaterValidator.retainProtectedGaps(
                        access.level, road, access.cache, StreamsReflowingCompat.openSession(null)));
                assertTrue(Thread.currentThread().isInterrupted());
                assertEquals(before, access.loadedChunkQueries());
            } finally {
                Thread.interrupted();
            }
        }
    }

    private static List<RoadSpan> fluidGaps(RoadData road) {
        return road.spans().stream().filter(span -> span.type() == SpanType.PROTECTED_GAP
                && "fluid".equals(span.reason())).toList();
    }

    private SavedTerrainAccess access(Set<Integer> ponds, int wetStartZ) throws Exception {
        var csv = directory.resolve("columns.csv");
        try (var writer = Files.newBufferedWriter(csv)) {
            for (int z = 0; z < 48; z++) for (int x = 0; x < 160; x++) {
                boolean wet = ponds.contains(x) && z >= wetStartZ && z <= 18;
                writer.write(x + "," + z + "," + (wet ? 66 : 64) + "," + (wet ? 60 : 64)
                        + "," + wet + "," + (wet ? 6 : 0) + ",plains\n");
            }
        }
        return new SavedTerrainAccess(RealTerrain.load(csv.toString()),
                SavedTerrainExport.BuildRange.DEFAULT, false, directory);
    }

    private static RoadData road() {
        var segments = new ArrayList<RoadSegmentPlacement>();
        for (int x = 8; x < 136; x++) {
            var center = new BlockPos(x, 64, 16);
            var columns = new ArrayList<BlockPos>();
            for (int z = 14; z <= 18; z++) columns.add(new BlockPos(x, 64, z));
            segments.add(new RoadSegmentPlacement(center, columns));
        }
        var firstGap = segments.get(8).middlePos();
        return new RoadData(5, 0, List.of(), List.of(), segments,
                List.of(new RoadSpan(firstGap, firstGap, SpanType.PROTECTED_GAP, "profile-conflict")),
                Collections.nCopies(128, 64), 1, 2);
    }

    private record Observation(RoadData road, int queries) {}

    private Observation verify(Set<Integer> ponds, int lavaX) throws Exception {
        return verify(ponds, lavaX, 14);
    }

    private Observation verify(Set<Integer> ponds, int lavaX, int wetStartZ) throws Exception {
        // 关闭架桥验证最后的留缺路径。相同宽水面在开启架桥时应优先贯通。
        var result = finish(ponds, lavaX, wetStartZ, false);
        assertEquals(road().targetY(), result.road().targetY());
        var masks = ConstructionSpanMasks.of(result.road(), 0);
        for (int x : ponds) assertTrue(masks.protectedGapAt(x - 8), "涉水站 " + x);
        if (lavaX >= 0) assertTrue(masks.protectedGapAt(lavaX - 8), "岩浆站");
        return result;
    }

    private Observation finish(Set<Integer> ponds, int lavaX, int wetStartZ, boolean bridges) throws Exception {
        try (var access = access(ponds, wetStartZ);
             var planning = BenchmarkPlanningScope.openWithoutStructures()) {
            var base = road();
            var spans = new ArrayList<>(base.spans());
            if (lavaX >= 0) {
                // 已有缺口阻止为这处流体改写接坡，核对最后留缺恢复仍能继续处理其余水站。
                var fixed = new BlockPos(lavaX - 1, 64, 16);
                spans.add(new RoadSpan(fixed, fixed, SpanType.PROTECTED_GAP, "profile-conflict"));
                var blocks = new LinkedHashMap<BlockPos, net.minecraft.world.level.block.state.BlockState>();
                blocks.put(new BlockPos(lavaX, 64, 16), Blocks.LAVA.defaultBlockState());
                access.loadBlocks(blocks);
            }
            var segments = base.roadSegmentList();
            var road = new RoadData(5, 0, List.of(), List.of(), segments, spans,
                    Collections.nCopies(128, 64), 1, 2);
            var connection = new StructureConnection(segments.getFirst().middlePos(), segments.getLast().middlePos());
            var settings = ConfigService.get().snapshot();
            settings.roadAppearance().setRoadWidth(5);
            settings.bridge().setEnabled(bridges);
            settings.bridge().setDeckClearance(2);
            try (var scope = ConfigService.useRouteSettings(settings)) {
                var streams = StreamsReflowingCompat.openSession(null);
                var owner = new Road(access.level, connection, null, RoadGenerationConfig.from(settings));
                var finish = Class.forName("net.shiroha233.roadweaver.pathlogic.core.RoadWaterFinalizer")
                        .getDeclaredMethod("finish", Road.class, RoadData.class, TerrainSamplingCache.class,
                                PathTerrainField.class, StreamsReflowingCompat.SamplingSession.class,
                                boolean.class, UnaryOperator.class);
                finish.setAccessible(true);
                int before = access.loadedChunkQueries();
                var result = (RoadData) finish.invoke(null, owner, road, access.cache, null,
                        streams, true, UnaryOperator.identity());
                int queries = access.loadedChunkQueries() - before;
                assertNotNull(result, "局部水域冲突不得丢弃其余可用路段");
                assertTrue(FinalRoadWaterValidator.validate(access.level, result, access.cache, streams).safe());
                assertTrue(RoadDataValidator.validateForPublication(result).valid());
                assertEquals(road.roadSegmentList(), result.roadSegmentList());
                assertTrue(result.spans().containsAll(road.spans()), "原有缺口及其拒因保留");
                var masks = ConstructionSpanMasks.of(result, 0);
                assertFalse(masks.protectedGapAt(0));
                assertFalse(masks.protectedGapAt(127));
                return new Observation(result, queries);
            }
        }
    }
}
