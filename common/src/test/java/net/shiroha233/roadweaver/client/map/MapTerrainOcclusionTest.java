/* 文件职责：验证深度遮挡、未知地形降级与长线裁剪的有界工作量。 */
package net.shiroha233.roadweaver.client.map;

import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.client.gui.GuiGraphics;
import net.shiroha233.roadweaver.client.map.render.MapLineVisibility;
import net.shiroha233.roadweaver.client.map.ui.Rect;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MapTerrainOcclusionTest {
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
