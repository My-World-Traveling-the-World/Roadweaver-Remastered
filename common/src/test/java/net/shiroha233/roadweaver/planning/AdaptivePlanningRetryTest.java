/* 文件职责：核对多轮规划对缺稿连接的重试和已完成草稿的保留，以及部分成功路径的走廊准备。 */
package net.shiroha233.roadweaver.planning;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.planning.terrain.RoadTerrainPlanningPort;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AdaptivePlanningRetryTest {
    private static final StructureConnection FIRST = new StructureConnection(BlockPos.ZERO, BlockPos.ZERO.east(16));
    private static final StructureConnection SECOND = new StructureConnection(BlockPos.ZERO.north(16), BlockPos.ZERO.north(32));
    private static final List<StructureConnection> CONNECTIONS = List.of(FIRST, SECOND);

    @Test
    void wideningRetriesOnlyTheConnectionWhosePathIsMissing() {
        var state = new AdaptivePlanningSession.AdaptivePlanState(2048, 512);
        state.absorb(AdaptivePlanningSession.AdaptiveRound.of(CONNECTIONS, Map.of(FIRST, path(FIRST)), 512));
        assertFalse(state.complete());
        state.expand();
        assertEquals(List.of(SECOND), state.connectionsNeedingPaths(CONNECTIONS));
        state.absorb(AdaptivePlanningSession.AdaptiveRound.of(List.of(SECOND), Map.of(SECOND, path(SECOND)), state.margin()));
        assertTrue(state.complete());
        assertEquals(CONNECTIONS, state.plannedConnections());
        assertTrue(state.connectionsNeedingPaths(CONNECTIONS).isEmpty());
    }

    @Test
    void outOfBoundsPathReturnsToTheNextRoundWhileTheOtherStaysAccepted() {
        var state = new AdaptivePlanningSession.AdaptivePlanState(2048, 512);
        state.absorb(AdaptivePlanningSession.AdaptiveRound.of(CONNECTIONS,
                Map.of(FIRST, path(FIRST), SECOND, path(SECOND)), 512));
        state.rewind(PlannedPathKey.of(FIRST));
        state.expand();
        assertEquals(List.of(FIRST), state.connectionsNeedingPaths(CONNECTIONS));
        assertEquals(List.of(SECOND), state.plannedConnections());
    }

    @Test
    void partialNonStartupPathsStillEnterTheirActualCorridorPreparation() throws Exception {
        var enabled = ConfigService.get().structurePrediction().structureAvoidanceEnabled();
        var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        var level = (CorridorProbeLevel) ((sun.misc.Unsafe) field.get(null)).allocateInstance(CorridorProbeLevel.class);
        level.reached = new CancellationException("已到达走廊快照准备的实际世界入口");
        var terrain = new RoadTerrainPlanningPort.Result(ConfigService.get().planning().terrainSamplingMode(),
                Map.of(FIRST, path(FIRST)));
        var planned = new AdaptivePlanningSession.TerrainPlannedRegionResult(
                new AdaptivePlanningSession.PlannedRegionResult(CONNECTIONS), terrain);
        try {
            ConfigService.get().structurePrediction().setStructureAvoidanceEnabled(true);
            var session = new AdaptivePlanningSession(level, ThreadPoolManager.currentEpoch(),
                    new int[]{0, 0, 16, 16}, ThreadPoolManager.TaskRole.COORDINATOR, true, List.of());
            assertSame(level.reached, assertThrows(CancellationException.class, () -> session.prepareCorridor(planned)));
        } finally {
            ConfigService.get().structurePrediction().setStructureAvoidanceEnabled(enabled);
        }
    }

    private static List<BlockPos> path(StructureConnection connection) {
        return List.of(connection.from(), connection.to());
    }

    /** 到达实际快照入口后停止，避免离线回归启动服务器或生成区块。 */
    private static final class CorridorProbeLevel extends ServerLevel {
        CancellationException reached;

        private CorridorProbeLevel() {
            super(null, null, null, null, null, null, null, false, 0, List.of(), false, null);
        }

        @Override public ResourceKey<Level> dimension() { return Level.OVERWORLD; }
        @Override public MinecraftServer getServer() { throw reached; }
    }
}
