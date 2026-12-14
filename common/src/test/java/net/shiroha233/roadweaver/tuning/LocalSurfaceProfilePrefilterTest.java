/* 文件职责：让地表提示高度的局部候选进入正式求坡，核对预筛与最终施工口径。 */
package net.shiroha233.roadweaver.tuning;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.RoadGenerationConfig;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathlogic.core.Road;
import net.shiroha233.roadweaver.pathlogic.core.SavedRoadProfileStages;
import net.shiroha233.roadweaver.pathlogic.grade.UnknownEndpointHeightRegistry;
import net.shiroha233.roadweaver.pathlogic.structures.BenchmarkPlanningScope;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import net.shiroha233.roadweaver.planning.terrain.ProfileSurfaceRepair;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class LocalSurfaceProfilePrefilterTest {
    @TempDir Path directory;

    @ParameterizedTest
    @ValueSource(ints = {2, 4})
    void surfaceLedgeReachesTheFormalRegradingCallback(int drop) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        String previousMode = System.getProperty("roadweaver.profileSolver");
        String previousGrade = System.getProperty(RoadConstants.GRADE_CAP_PROPERTY);
        var prediction = ConfigService.get().structurePrediction();
        boolean previousAvoidance = prediction.structureAvoidanceEnabled();
        System.setProperty("roadweaver.profileSolver", "LEGACY");
        System.setProperty(RoadConstants.GRADE_CAP_PROPERTY, "loose");
        prediction.setStructureAvoidanceEnabled(false);
        try {
            var csv = new StringBuilder("x,z,surfaceY,groundY,isWater,waterDepth,biome\n");
            // 包含第二轮圆域及采样缓存所属整区块，缺列不能充当搜索拒绝证据。
            for (int z = -128; z < 256; z++) {
                for (int x = -128; x < 256; x++) {
                    int height = x < 64 ? 74 : 74 - drop;
                    csv.append(x).append(',').append(z).append(',').append(height).append(',')
                            .append(height).append(",false,0,minecraft:plains\n");
                }
            }
            Path terrainFile = directory.resolve("ledge.csv");
            Files.writeString(terrainFile, csv);
            var terrain = RealTerrain.load(terrainFile.toString());
            var path = new ArrayList<BlockPos>();
            for (int x = 16; x <= 112; x += 2) path.add(new BlockPos(x, x < 64 ? 74 : 74 - drop, 64));
            var connection = new StructureConnection(path.getFirst(), path.getLast());
            var template = road(path);
            var config = RoadGenerationConfig.from(ConfigService.get()).snapshot();
            var acceptedSurfaceCandidates = new AtomicInteger();
            try (var access = new SavedTerrainAccess(terrain);
                 var scope = BenchmarkPlanningScope.openWithoutStructures();
                 var binding = BenchmarkPlanningScope.bindWithoutStructures(access.level, template)) {
                var registry = UnknownEndpointHeightRegistry.forLevel(access.level);
                registry.preplan(template.ownerA2dKey(), path.getFirst().getY());
                registry.preplan(template.ownerB2dKey(), path.getLast().getY());
                var owner = new Road(access.level, connection, null, config);
                var streams = StreamsReflowingCompat.openSession(null);
                var field = new CountedTerrain(terrain);
                // 同一条跨断坎走线已能在挖填预算内求成缓坡，预筛不能先把原地表当作固定高程。
                var reference = SavedRoadProfileStages.initial(owner, template, access.cache, field, streams);
                assertUsable(reference, access, path.getFirst(), path.getLast());
                assertEquals(columns(template), field.columns);
                SavedRoadProfileStages.reconcile(owner, reference, access.cache, field, streams);
                assertEquals(columns(template), field.columns, "同一首稿仅提取一次物理跨度");
                var conflict = new ProfileConflict(ProfileConflict.Reason.SLOPE_WINDOW, 24, 23,
                        74, 74 - drop, path.get(24));
                boolean found = ProfileSurfaceRepair.trySurface(path, 24, conflict, 5, access.level,
                        connection, access.cache, config.pathfinding(), candidate -> {
                            // 本例只接纳地表提示，隧道层候选不能替代地表预筛的回归证据。
                            if (candidate.stream().anyMatch(point -> point.getY()
                                    != terrain.surfaceY(point.getX(), point.getZ()))) return false;
                            var rerouted = road(candidate);
                            assertNotEquals(template.roadSegmentList(), rerouted.roadSegmentList());
                            var repaired = SavedRoadProfileStages.initial(owner, rerouted, access.cache, field, streams);
                            assertUsable(repaired, access, path.getFirst(), path.getLast());
                            int visited = columns(template) + columns(rerouted);
                            assertEquals(visited, field.columns, "局部改线须完整提取一次新路幅");
                            var reconciled = SavedRoadProfileStages.reconcile(owner, repaired, access.cache, field, streams);
                            assertUsable(reconciled, access, path.getFirst(), path.getLast());
                            assertEquals(visited, field.columns, "定稿沿用改线后的物理跨度");
                            var changed = new CountedTerrain(terrain);
                            SavedRoadProfileStages.reconcile(owner, repaired, access.cache, changed, streams);
                            assertEquals(columns(repaired), changed.columns, "更换地形场后须重新采样");
                            acceptedSurfaceCandidates.incrementAndGet();
                            return true;
                        });
                assertTrue(found, "原地表在两格网格中下降" + drop + "格，正式求坡可行时应交付候选");
                assertEquals(1, acceptedSurfaceCandidates.get());
            }
        } finally {
            prediction.setStructureAvoidanceEnabled(previousAvoidance);
            restoreProperty("roadweaver.profileSolver", previousMode);
            restoreProperty(RoadConstants.GRADE_CAP_PROPERTY, previousGrade);
        }
    }

    private static int columns(RoadData road) {
        return road.roadSegmentList().stream().mapToInt(segment -> segment.positions().size()).sum();
    }

    /** 干地夹具逐站统计路幅水柱读取次数，覆盖整路提取和定稿复用两条路径。 */
    private static final class CountedTerrain extends RealTerrainField {
        int columns;

        CountedTerrain(RealTerrain terrain) {
            super(terrain, 1);
        }

        @Override
        public boolean hasAccurateSample(int x, int z) {
            return contains(x, z);
        }

        @Override
        public SampleBundle sampleBundle(int x, int z) {
            columns++;
            return super.sampleBundle(x, z);
        }
    }

    private static RoadData road(List<BlockPos> path) {
        var raw = SharedRouteObjectiveReplay.rawRoad(path, 5);
        return new RoadData(5, 0, List.of(Blocks.STONE.defaultBlockState()), List.of(),
                raw.roadSegmentList(), List.of(), raw.targetY(), PlanningUtils.pos2dKey(path.getFirst()),
                PlanningUtils.pos2dKey(path.getLast()));
    }

    private static void assertUsable(RoadData road, SavedTerrainAccess access, BlockPos start, BlockPos end) {
        assertEquals(start.getY(), road.targetY().getFirst());
        assertEquals(end.getY(), road.targetY().getLast());
        assertTrue(RoadDataValidator.validateForPublication(road).valid());
        assertTrue(RoadPathCalculator.hasBuildableConstructionHeight(road, access.level, access.cache));
        var profile = java.util.stream.IntStream.range(0, road.targetY().size())
                .mapToObj(i -> road.roadSegmentList().get(i).middlePos().atY(road.targetY().get(i))).toList();
        assertTrue(ProfileReplayMetrics.maxWindowGrade(profile) <= 1.0 / 7.0 + 1e-9);
    }

    private static void restoreProperty(String name, String previous) {
        if (previous == null) System.clearProperty(name);
        else System.setProperty(name, previous);
    }
}
