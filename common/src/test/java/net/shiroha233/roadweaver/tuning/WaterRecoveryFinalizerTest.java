/* 文件职责：从正式水域收尾入口验证多站留缺和不同流体恢复的衔接。 */
package net.shiroha233.roadweaver.tuning;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;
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

    @Test void waterThenLavaKeepBothLocalRecoveryResults() throws Exception { verify(Set.of(28), 108); }

    @Test void lavaThenWaterKeepBothLocalRecoveryResults() throws Exception { verify(Set.of(108), 28); }

    private void verify(Set<Integer> ponds, int lavaX) throws Exception {
        var csv = directory.resolve("columns.csv");
        try (var writer = Files.newBufferedWriter(csv)) {
            for (int z = 0; z < 48; z++) for (int x = 0; x < 160; x++) {
                boolean wet = ponds.contains(x) && z >= 14 && z <= 18;
                writer.write(x + "," + z + "," + (wet ? 66 : 64) + "," + (wet ? 60 : 64)
                        + "," + wet + "," + (wet ? 6 : 0) + ",plains\n");
            }
        }
        try (var access = new SavedTerrainAccess(RealTerrain.load(csv.toString()),
                SavedTerrainExport.BuildRange.DEFAULT, false, directory);
             var planning = BenchmarkPlanningScope.openWithoutStructures()) {
            var segments = new ArrayList<RoadSegmentPlacement>();
            for (int x = 8; x < 136; x++) {
                var center = new BlockPos(x, 64, 16);
                var columns = new ArrayList<BlockPos>();
                for (int z = 14; z <= 18; z++) columns.add(new BlockPos(x, 64, z));
                segments.add(new RoadSegmentPlacement(center, columns));
            }
            var spans = new ArrayList<RoadSpan>();
            var firstGap = segments.get(8).middlePos();
            spans.add(new RoadSpan(firstGap, firstGap, SpanType.PROTECTED_GAP, "profile-conflict"));
            if (lavaX >= 0) {
                // 已有缺口阻止为这处流体改写接坡，核对最后留缺恢复仍能继续处理其余水站。
                var fixed = new BlockPos(lavaX - 1, 64, 16);
                spans.add(new RoadSpan(fixed, fixed, SpanType.PROTECTED_GAP, "profile-conflict"));
                var blocks = new LinkedHashMap<BlockPos, net.minecraft.world.level.block.state.BlockState>();
                blocks.put(new BlockPos(lavaX, 64, 16), Blocks.LAVA.defaultBlockState());
                access.loadBlocks(blocks);
            }
            var road = new RoadData(5, 0, List.of(), List.of(), segments, spans,
                    Collections.nCopies(128, 64), 1, 2);
            var connection = new StructureConnection(segments.getFirst().middlePos(), segments.getLast().middlePos());
            var settings = ConfigService.get().snapshot();
            settings.roadAppearance().setRoadWidth(5);
            try (var scope = ConfigService.useRouteSettings(settings)) {
                var streams = StreamsReflowingCompat.openSession(null);
                var owner = new Road(access.level, connection, null, RoadGenerationConfig.from(settings));
                var finish = Class.forName("net.shiroha233.roadweaver.pathlogic.core.RoadWaterFinalizer")
                        .getDeclaredMethod("finish", Road.class, RoadData.class, TerrainSamplingCache.class,
                                PathTerrainField.class, StreamsReflowingCompat.SamplingSession.class,
                                boolean.class, UnaryOperator.class);
                finish.setAccessible(true);
                var result = (RoadData) finish.invoke(null, owner, road, access.cache, null,
                        streams, true, UnaryOperator.identity());
                assertNotNull(result, "局部水域冲突不得丢弃其余可用路段");
                assertTrue(FinalRoadWaterValidator.validate(access.level, result, access.cache, streams).safe());
                assertTrue(RoadDataValidator.validateForPublication(result).valid());
                assertEquals(road.targetY(), result.targetY());
                assertEquals(road.roadSegmentList(), result.roadSegmentList());
                assertTrue(result.spans().containsAll(road.spans()), "原有缺口及其拒因保留");
                var masks = ConstructionSpanMasks.of(result, 0);
                for (int x : ponds) assertTrue(masks.protectedGapAt(x - 8), "涉水站 " + x);
                if (lavaX >= 0) assertTrue(masks.protectedGapAt(lavaX - 8), "岩浆站");
                assertFalse(masks.protectedGapAt(0));
                assertFalse(masks.protectedGapAt(127));
            }
        }
    }
}
