/* 文件职责：证明粗采模式预检被取消时保留取消结果，避免交付未完成的候选。 */
package net.shiroha233.roadweaver.planning.terrain;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.CancellationException;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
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
}
