/* 文件职责：用地形和实物模板验证局修路幅、施工坡限及嵌套配置作用域。 */
package net.shiroha233.roadweaver.planning.terrain;

import java.util.List;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.pathlogic.structures.FootprintStructureFixture;
import org.junit.jupiter.api.Test;

import static net.shiroha233.roadweaver.planning.terrain.HeightDetourGeometryTest.sampledTunnelTerrain;
import static org.junit.jupiter.api.Assertions.*;

final class LocalRepairConstraintsTest {
    @Test
    void widerRepairUsesItsOwnShoulderAndRestoresTheOuterSnapshot() throws Exception {
        var settings = ConfigService.routeSettings().snapshot();
        settings.roadAppearance().setRoadWidth(3);
        var path = List.of(new BlockPos(0, 64, 0), new BlockPos(24, 64, 0));
        var flat = sampledTunnelTerrain((x, z) -> 64);
        var window = new LocalRouteSearch.Window(4, 2, null, null);
        // 建筑位于两个网格点之间，窄路有净空，九格路的路肩会碰到它。
        var building = FootprintStructureFixture.snapshot(new BlockPos(11, 64, 4));
        var justOutside = FootprintStructureFixture.snapshot(new BlockPos(11, 64, 6));
        java.util.function.Supplier<List<BlockPos>> search = () -> new LocalRouteSearch(
                path, flat, new PathfindingCostConfig(), window).findRepairRoute(
                        AccurateGradeRepairPlanner.localRouteConstraints(
                                (from, to) -> to.getZ() != 0 || to.getX() <= from.getX(),
                                false, 0, Integer.MIN_VALUE, false, 0));
        try (var outer = ConfigService.useRouteSettings(settings)) {
            assertNotNull(FootprintStructureFixture.withSnapshot(building, search));
            try (var wider = ConfigService.useRouteWidth(9)) {
                assertEquals(9, ConfigService.captureRouteSettings().roadAppearance().roadWidth());
                assertNull(FootprintStructureFixture.withSnapshot(building, search));
                assertNotNull(FootprintStructureFixture.withSnapshot(justOutside, search),
                        "整幅边界只计一次，紧邻的可行列必须保留");
            }
            assertSame(settings, ConfigService.routeSettings());
            assertEquals(3, settings.roadAppearance().roadWidth());
        }
    }

    @Test
    void localRepairUsesConfiguredRoadWidthAndGradeLimit() {
        var settings = ConfigService.routeSettings().snapshot();
        settings.roadAppearance().setRoadWidth(7);
        settings.roadAppearance().setSlopeLimitEnabled(true);
        settings.roadAppearance().setMaxSlopeStepPerTwoSegments(2);

        try (var scope = ConfigService.useRouteSettings(settings)) {
            var constraints = AccurateGradeRepairPlanner.localRouteConstraints(
                    AccurateGradeRepairPlanner.EdgeObstacle.NONE,
                    false, 12, Integer.MIN_VALUE, false, 3);
            assertEquals(7, constraints.roadWidth());
            assertEquals(2, constraints.profilePerTwo());
            assertEquals(12, constraints.structureClearance());
            var wider = AccurateGradeRepairPlanner.localRouteConstraints(
                    AccurateGradeRepairPlanner.EdgeObstacle.NONE, false, 4, Integer.MIN_VALUE, false, 11);
            assertEquals(11, wider.roadWidth());
            assertEquals(6, wider.structureClearance(), "按实际宽路复核建筑边界");

            settings.roadAppearance().setSlopeLimitEnabled(false);
            var withoutSlopeLimit = AccurateGradeRepairPlanner.localRouteConstraints(
                    AccurateGradeRepairPlanner.EdgeObstacle.NONE, true, 12, 0, false, 3);
            assertEquals(7, withoutSlopeLimit.roadWidth());
            assertEquals(-1, withoutSlopeLimit.profilePerTwo());
        }
    }

    @Test
    void surfaceRepairGradesSmallLedgeWithoutOpeningDeepCutsOrMovingThePortal() throws Exception {
        var path = List.of(new BlockPos(0, 64, 0), new BlockPos(24, 64, 0));
        var settings = ConfigService.routeSettings().snapshot();
        settings.roadAppearance().setSlopeLimitEnabled(true);
        settings.roadAppearance().setMaxSlopeStepPerTwoSegments(1);
        try (var scope = ConfigService.useRouteSettings(settings)) {
            var corridor = AccurateGradeRepairPlanner.localRouteConstraints(
                    (from, to) -> to.getZ() != 0 || to.getX() <= from.getX(),
                    false, 0, Integer.MIN_VALUE, false, 5);
            var window = new LocalRouteSearch.Window(4, 2, null, null);
            var config = new PathfindingCostConfig();
            var ledge = sampledTunnelTerrain((x, z) -> x == 12 ? 68 : 64);
            var graded = new LocalRouteSearch(path, ledge, config, window).findRepairRoute(corridor);
            assertNotNull(graded);
            assertEquals(25, graded.size());
            assertEquals(path.getFirst(), graded.getFirst());
            assertEquals(path.getLast(), graded.getLast());
            for (int i = 2; i < graded.size(); i++) {
                assertTrue(Math.abs(graded.get(i).getY() - graded.get(i - 2).getY()) <= 1);
            }
            var cliff = sampledTunnelTerrain((x, z) -> x == 12 ? 88 : 64);
            assertNull(new LocalRouteSearch(path, cliff, config, window).findRepairRoute(corridor),
                    "地表接坡无法满足明挖硬限时应交给隧道或绕行");
        }
    }
}
