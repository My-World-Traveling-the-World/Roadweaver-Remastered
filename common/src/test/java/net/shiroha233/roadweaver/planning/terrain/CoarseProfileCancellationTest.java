/* 文件职责：证明粗采模式预检被取消时保留取消结果，避免交付未完成的候选。 */
package net.shiroha233.roadweaver.planning.terrain;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathfinding.PathResult;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class CoarseProfileCancellationTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void cancelledTerrainReadDoesNotBecomeASuccessfulEmptySketch() {
        var cancelled = new CancellationException("采样取消");
        var terrain = (PathTerrainField) Proxy.newProxyInstance(PathTerrainField.class.getClassLoader(),
                new Class<?>[]{PathTerrainField.class}, (proxy, method, arguments) -> { throw cancelled; });
        var route = List.of(BlockPos.ZERO, new BlockPos(4, 0, 0), new BlockPos(8, 0, 0));
        assertSame(cancelled, assertThrows(CancellationException.class,
                () -> CoarseTerrainProfilePlanner.applyCoarseTerrainModes(route, terrain, new PathfindingCostConfig(), null)));
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void interruptedPlanarMissStopsBeforeTheNextSearch(int interruptOnCall) {
        var calls = new AtomicInteger();
        var connection = new StructureConnection(new BlockPos(0, 64, 0), new BlockPos(16, 64, 0));
        var terrain = new CoarseSurfacePreferenceTest.Field((x, z) -> 64, false);
        try {
            assertThrows(CancellationException.class, () -> RawPathSearch.solve(new RawPathSearch.CandidateSearch(null, connection,
                    new PathfindingCostConfig(), null, terrain, connection.from(), connection.to(), 4,
                    (start, end, width, level, cache, field, config) -> {
                        if (calls.incrementAndGet() == interruptOnCall) Thread.currentThread().interrupt();
                        return PathResult.failure();
                    }, StreamsReflowingCompat.openSession(null))));
            assertEquals(interruptOnCall, calls.get(), "取消后的失败不能继续软障碍或三维搜索");
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void cancelledCandidateRestoresOuterDraftMeasurementAndTerrainProbe() {
        var connection = new StructureConnection(new BlockPos(3, 64, 5), new BlockPos(19, 64, 9));
        var terrain = new CoarseSurfacePreferenceTest.Field((x, z) -> 64, false);
        var route = List.of(connection.from(), connection.to());
        var cancelled = new CancellationException("候选取消");
        var missing = new AtomicInteger();
        RawPathSearch.MissingTerrain probe = (x, z) -> {
            assertEquals(17, x);
            assertEquals(23, z);
            missing.incrementAndGet();
        };
        var outer = RawPathSearch.measure(() -> {
            RawPathSearch.publishDraft(new RawPathSearch.Draft(route, 7.0D));
            assertSame(cancelled, assertThrows(CancellationException.class,
                    () -> RawPathSearch.solve(new RawPathSearch.CandidateSearch(null, connection,
                            new PathfindingCostConfig(), null, terrain, connection.from(), connection.to(), 4,
                            (start, end, width, level, cache, field, config) -> {
                                assertEquals(connection.from(), start);
                                assertEquals(connection.to(), end);
                                assertSame(terrain, field);
                                assertSame(probe, RawPathSearch.missingTerrainProbe());
                                RawPathSearch.missingTerrainProbe().note(17, 23);
                                throw cancelled;
                            }, StreamsReflowingCompat.openSession(null)))));
            assertSame(probe, RawPathSearch.missingTerrainProbe());
            return route;
        }, probe);
        assertEquals(7.0D, outer.deficit(), "候选内部度量退出后应恢复外层已记录的缺口");
        assertEquals(route, outer.path());
        assertEquals(1, missing.get());
        assertNull(RawPathSearch.missingTerrainProbe());
        assertEquals(0.0D, RawPathSearch.measure(() -> route).deficit(), "下一条候选从独立度量开始");
    }
}
