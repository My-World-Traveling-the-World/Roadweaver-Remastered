package net.shiroha233.roadweaver.client.map;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.client.map.data.MapSnapshotStore;
import net.shiroha233.roadweaver.client.map.render.MapRenderers;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshot;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshotPatch;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 核对斜视相机、原高度平面拖动及真实三维坐标的缓存传递。 */
class MapObliqueProjectionTest {
    @Test void projectionRoundTripsNegativeCoordinatesAndHalfHeightsInEveryFacing() {
        for (int facing = 0; facing < 4; facing++) {
            for (double angle : new double[]{50, 60}) {
                var projection = camera(facing, angle);
                for (double y : new double[]{-63.5, 64, 159.5, 2047}) {
                    var point = projection.atHeight(projection.u(-31.5, 103.5),
                            projection.v(-31.5, y, 103.5), y);
                    assertEquals(-31.5, point.x, 1e-9);
                    assertEquals(y, point.y, 1e-9);
                    assertEquals(103.5, point.z, 1e-9);
                }
            }
        }
    }

    @Test void elevationSeparatesStackedRoadsByTheSameAmountAsTheTerrainCamera() {
        var projection = camera(0, 50);
        assertEquals(64 * Math.cos(Math.toRadians(50)),
                projection.v(0, 0, 0) - projection.v(0, 64, 0), 1e-9);
        assertNotEquals(projection.v(2, 40, 3), projection.v(2, 90, 3));
    }

    @Test void structureAtTheViewportEdgeUsesItsDrawnCenterInEveryFacing() {
        var point = new BlockPos(-12, 64, -12);
        var snapshot = new MapSnapshot(List.of(point), List.of(), List.of(), List.of());
        for (int facing = 0; facing < 4; facing++) {
            var view = view();
            view.configure(camera(facing, 50), MapTerrainBackground.NONE, -64, 320, 0);
            view.zoomAtScreen(400, 300, 0.125, 800, 600, MapTheme.GRID_TARGET_PX);
            // 横向可见范围为 100 格，中心在边界内 0.25 格，方块角点在边界外。
            boolean horizontalX = facing % 2 == 0;
            view.centerOn(horizontalX ? 38.25 : -11.5, 64, horizontalX ? -11.5 : 38.25, 800, 600);
            int x = view.toScreenX(point, 0, 0, 800);
            int y = view.toScreenY(point, 0, 0, 600);
            assertEquals(facing < 2 ? 2 : 798, x);
            assertEquals(300, y);
            var input = new MapInputHandler(new MapState(), view, null);
            input.updateLayout(0, 0, 800, 600, 0);
            assertEquals(point, input.findNearestStructure(snapshot, x, y));
        }
    }

    @Test void nearestStructureUsesFractionalMouseCoordinatesAndAnInclusiveEightPixelRadius() {
        var view = view();
        view.configure(camera(0, 50), MapTerrainBackground.NONE, -64, 320, 0);
        view.centerOn(0.5, 64, 0.5, 800, 600);
        var input = new MapInputHandler(new MapState(), view, null);
        input.updateLayout(0, 0, 800, 600, 0);
        var left = new BlockPos(0, 64, 0);
        var right = left.east();
        var snapshot = new MapSnapshot(List.of(left, right), List.of(), List.of(), List.of());
        assertEquals(right, input.findNearestStructure(snapshot, 400.75, 300));
        assertEquals(left, input.findNearestStructure(snapshot, 392, 300));
        assertNull(input.findNearestStructure(snapshot, 391.25, 300));
    }

    @Test void fixedHeightDragReturnsToTheDrawnPointWithoutTerrainParallax() {
        var view = view();
        view.configure(camera(1, 50), MapTerrainBackground.NONE, -64, 320, 0);
        view.centerOn(-31.5, 140, 80.5, 800, 600);
        int x = view.screenX(-31.5, 80.5, 0, 0, 800);
        int y = view.screenY(-31.5, 140, 80.5, 0, 0, 600);
        var point = view.worldAt(x, y, 140, 0, 0, 0, 800, 600);
        assertEquals(-31.5, point.x, 1e-9);
        assertEquals(80.5, point.z, 1e-9);
        var wronglyGrounded = view.worldAt(x, y, 110, 0, 0, 0, 800, 600);
        assertTrue(Math.abs(wronglyGrounded.x - point.x) > 20);
    }

    @Test void changingFacingKeepsTheWorldAnchorAtTheCenter() {
        var view = view();
        view.configure(camera(0, 50), MapTerrainBackground.NONE, -64, 320, 0);
        view.centerOn(-20, 100, 30, 800, 600);
        for (int facing = 1; facing < 4; facing++) {
            view.configure(camera(facing, 50), MapTerrainBackground.NONE, -64, 320, 0);
            var center = view.projection().atHeight(view.centerU(), view.centerV(), 100);
            assertEquals(-20, center.x, 1e-9);
            assertEquals(30, center.z, 1e-9);
        }
    }

    @Test void zoomAndPanUseTheMapPlaneRatherThanTheWorldBounds() {
        var view = view();
        view.configure(camera(3, 50), MapTerrainBackground.NONE, -64, 320, 0);
        view.centerOn(20, 130, -30, 800, 600);
        double u = view.mapU(120, 800), v = view.mapV(230, 600);
        view.zoomAtScreen(120, 230, 0.8, 800, 600, MapTheme.GRID_TARGET_PX);
        assertEquals(u, view.mapU(120, 800), 1e-9);
        assertEquals(v, view.mapV(230, 600), 1e-9);
        int oldX = view.screenX(20, -30, 0, 0, 800);
        int oldY = view.screenY(20, 130, -30, 0, 0, 600);
        view.panByScreenDelta(17, -23, 800, 600);
        assertEquals(oldX + 17, view.screenX(20, -30, 0, 0, 800));
        assertEquals(oldY - 23, view.screenY(20, 130, -30, 0, 0, 600));
    }

    @Test void heightAndImmutablePolylineCoordinatesSurviveClientStorage() {
        var store = new MapSnapshotStore();
        var bridge = new MapSnapshotPatch.RoadPolylinePatch(1,
                List.of(new BlockPos(0, 90, 0), new BlockPos(20, 92, 0)));
        var tunnel = new MapSnapshotPatch.RoadPolylinePatch(2,
                List.of(new BlockPos(0, 40, 0), new BlockPos(20, 42, 0)));
        store.apply(new MapSnapshotPatch(List.of(), Map.of(), List.of(), List.of(bridge, tunnel), List.of()));
        assertSame(bridge, store.snapshot().roadPatches().getFirst());
        assertEquals(90, store.snapshot().roadPolylines().getFirst().getFirst().getY());
        assertEquals(40, store.snapshot().roadPolylines().getLast().getFirst().getY());
        var lines = new ArrayList<Integer>();
        new MapRenderers.RoadPolylineCache().forEachVisible3d(store.snapshot().roadPolylines(), 50,
                (x1, z1, x2, z2) -> true, (x1, y1, z1, x2, y2, z2) -> {
                    lines.add(y1);
                    lines.add(y2);
                });
        assertEquals(List.of(90, 92, 40, 42), lines);
    }

    @Test void requestBoundsCoverTheVisibleHeightRangeInAllDirections() {
        for (int facing = 0; facing < 4; facing++) {
            var view = view();
            view.configure(camera(facing, 50), MapTerrainBackground.NONE, -64, 320, 0);
            view.centerOn(0, 100, 0, 800, 600);
            var rect = MapViewportController.currentRequestRect(view);
            for (double x : new double[]{0, 800}) for (double z : new double[]{0, 600}) {
                for (double y : new double[]{-64, 320}) {
                    var point = view.worldAt(x, z, y, 0, 0, 0, 800, 600);
                    assertTrue(point.x >= rect.minX() && point.x <= rect.maxX());
                    assertTrue(point.z >= rect.minZ() && point.z <= rect.maxZ());
                }
            }
        }
    }

    private static MapView view() {
        var view = new MapView();
        view.resetFromSnapshot(new MapSnapshot(List.of(new BlockPos(-400, 0, -300), new BlockPos(400, 0, 300)),
                List.of(), List.of(), List.of()));
        return view;
    }

    private static MapProjection camera(int facing, double degrees) {
        return new MapProjection(facing, Math.sin(Math.toRadians(degrees)), Math.cos(Math.toRadians(degrees)));
    }
}
