/* 文件职责：复核续建批次对已有粗稿和建筑快照的复用。 */
package net.shiroha233.roadweaver.generation;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.TerrainSamplingMode;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathlogic.structures.BenchmarkPlanningScope;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import net.shiroha233.roadweaver.planning.RouteRefinementOps;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class DeferredRoutePreparationTest {
    @Test void directSearchSkipsDraftLookupAndReadySnapshotsNeedNoServerWork(@TempDir Path root) throws Exception {
        RoadCommitReplayTest.inTemporaryWorld(root, level -> {
            var edge = new StructureConnection(new BlockPos(0, 64, 0), new BlockPos(80, 64, 0));
            var road = new RoadData(3, 1, List.of(), List.of(), List.of(), List.of(), List.of(),
                    PlanningUtils.pos2dKey(edge.from()), PlanningUtils.pos2dKey(edge.to()));
            var settings = ConfigService.routeSettings().snapshot();
            settings.structurePrediction().setStructureAvoidanceEnabled(true);
            try (var snapshot = BenchmarkPlanningScope.bindWithoutStructures(level, road)) {
                for (var mode : TerrainSamplingMode.values()) {
                    settings.planning().setTerrainSamplingMode(mode);
                    var probes = new AtomicInteger();
                    try (var scope = ConfigService.useRouteSettings(settings)) {
                        var ready = RouteRefinementOps.prepareDeferredRoutes(level, List.of(edge), () -> {
                            probes.incrementAndGet();
                            return true;
                        });
                        assertTrue(ready.isDone());
                        ready.join();
                    }
                    assertEquals(mode == TerrainSamplingMode.LEGACY_DIRECT ? 0 : 1, probes.get(), mode.name());
                }
            }
        });
    }
}
