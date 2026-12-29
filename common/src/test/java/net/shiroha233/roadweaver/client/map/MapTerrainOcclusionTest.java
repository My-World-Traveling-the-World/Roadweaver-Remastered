/* 文件职责：验证深度遮挡、未知地形降级与长线裁剪的有界工作量。 */
package net.shiroha233.roadweaver.client.map;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.client.map.render.MapLineVisibility;
import net.shiroha233.roadweaver.client.map.render.MapRenderers;
import net.shiroha233.roadweaver.client.map.render.MapRoadLineRenderer;
import net.shiroha233.roadweaver.client.map.render.RenderUtils;
import net.shiroha233.roadweaver.client.map.ui.Rect;
import net.shiroha233.roadweaver.map.snapshot.MapRoadSurface;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshot;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshotPatch.RoadPolylinePatch;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MapTerrainOcclusionTest {
    @Test void clippedBridgeTransitionSamplesBothSidesOfTheHalfBlockBoundary() {
        var view = new MapView();
        view.resetFromSnapshot(new MapSnapshot(List.of(new BlockPos(-50, 64, -30), new BlockPos(50, 64, 30)),
                List.of(), List.of(), List.of()));
        var samples = new ArrayList<Double>();
        var terrain = new MapTerrainBackground() {
            public boolean render(GuiGraphics graphics, MapView view, int width, int height) { return true; }
            public boolean hasSurfaceDepth() { return true; }
            public double surfaceDepth(double u, double v) {
                samples.add(u);
                return -1_000_000; // 全遮挡，直接核对绘制入口传给底图的逐像素查询。
            }
        };
        view.configure(new MapProjection(0, 0.8, 0.6), terrain, -64, 320, 0);
        view.centerOn(50.75, 64, 0.5, 800, 600);
        var road = new RoadPolylinePatch(1, List.of(new BlockPos(0, 64, 0), new BlockPos(1, 64, 0)),
                List.of(MapRoadSurface.ROAD, MapRoadSurface.BRIDGE));
        MapRoadLineRenderer.render(new RenderUtils(null, new Rect(0, 0, 800, 600)), view,
                new MapRenderers.RoadPolylineCache(), List.of(road), 1);
        assertEquals(List.of(0.8125, 0.9375, 1.0625, 1.1875, 1.3125, 1.4375), samples);
    }

    @Test void everyFacingDistinguishesGroundBridgeAndBuriedRoadOnTheSameCameraRay() {
        for (int facing = 0; facing < 4; facing++) {
            var projection = new MapProjection(facing, Math.sin(Math.toRadians(50)), Math.cos(Math.toRadians(50)));
            double u = projection.u(10.5, -20.5), v = projection.v(10.5, 70, -20.5);
            double near = projection.depth(10.5, 70, -20.5);
            var view = new MapView();
            view.configure(projection, background(near), -64, 6000, 0);
            for (double y : new double[]{69.75, 70, 71.5, 100}) {
                var point = projection.atHeight(u, v, y);
                assertFalse(view.terrainOccludes(point.x, point.y, point.z));
            }
            var buried = projection.atHeight(u, v, 65.5);
            assertTrue(view.terrainOccludes(buried.x, buried.y, buried.z));
            view.configure(projection, MapTerrainBackground.NONE, -64, 6000, 0);
            assertFalse(view.terrainOccludes(buried.x, buried.y, buried.z));
        }
    }

    @Test void terrainInTheMiddleSplitsTheRoadWithoutErasingTheVisibleEnds() {
        var intervals = new ArrayList<double[]>();
        MapLineVisibility.forEachVisible(new MapLineVisibility.Line(0, 50, 100, 50), new Rect(0, 0, 100, 100),
                t -> t < 0.3 || t > 0.7, (start, end) -> intervals.add(new double[]{start, end}));
        assertEquals(2, intervals.size());
        assertArrayEquals(new double[]{0, 0.3}, intervals.getFirst(), 1e-9);
        assertArrayEquals(new double[]{0.7, 1}, intervals.getLast(), 1e-9);
    }

    @Test void clippingBoundsWorkForNegativeAndOffscreenMillionBlockRoutes() {
        var samples = new AtomicInteger();
        var intervals = new ArrayList<double[]>();
        var line = new MapLineVisibility.Line(-1_000_000, 50, 1_000_000, 50);
        MapLineVisibility.forEachVisible(line, new Rect(0, 0, 100, 100), t -> {
            samples.incrementAndGet(); return true;
        }, (start, end) -> intervals.add(new double[]{start, end}));
        assertTrue(samples.get() <= 101);
        assertEquals(1, intervals.size());
        assertEquals(0, line.x(intervals.getFirst()[0]));
        assertEquals(100, line.x(intervals.getFirst()[1]));
        samples.set(0);
        MapLineVisibility.forEachVisible(new MapLineVisibility.Line(-100, -1, 100, -1), new Rect(0, 0, 100, 100),
                t -> { samples.incrementAndGet(); return true; }, (start, end) -> fail());
        assertEquals(0, samples.get());
    }

    @Test void backgroundsWithoutDepthSubmitTheClippedLineOnce() {
        var intervals = new ArrayList<double[]>();
        MapLineVisibility.forEachVisible(new MapLineVisibility.Line(-10, 50, 110, 50), new Rect(0, 0, 100, 100),
                null, (start, end) -> intervals.add(new double[]{start, end}));
        assertEquals(1, intervals.size());
        assertArrayEquals(new double[]{1.0 / 12, 11.0 / 12}, intervals.getFirst(), 1e-9);
    }

    private static MapTerrainBackground background(double near) {
        return new MapTerrainBackground() {
            public boolean render(GuiGraphics graphics, MapView view, int width, int height) { return true; }
            public double surfaceDepth(double u, double v) { return near; }
        };
    }
}
