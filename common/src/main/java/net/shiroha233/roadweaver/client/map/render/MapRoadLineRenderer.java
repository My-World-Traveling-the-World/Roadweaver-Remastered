/* 文件职责：绘制贴合原生斜视底图的普通路、桥梁及隧道，并裁掉被地形挡住的线段。 */
package net.shiroha233.roadweaver.client.map.render;

import java.util.List;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import net.shiroha233.roadweaver.client.map.MapTheme;
import net.shiroha233.roadweaver.client.map.MapProjection;
import net.shiroha233.roadweaver.client.map.MapView;
import net.shiroha233.roadweaver.map.snapshot.MapRoadSurface;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshotPatch.RoadPolylinePatch;

public final class MapRoadLineRenderer {
    public static final int BRIDGE_COLOR = 0xFFFFCB66;
    public static final int TUNNEL_COLOR = 0xFFB8B4FF;
    private MapRoadLineRenderer() {}

    public static void render(RenderUtils canvas, MapView view, MapRenderers.RoadPolylineCache cache,
            List<RoadPolylinePatch> roads, int thickness) {
        var bounds = canvas.bounds();
        float scale = (float) view.pxPerBlockX(bounds.width());
        int step = Math.max(1, Math.round(16 / Math.max(0.1f, scale)));
        var phase = new DashPhase();
        double offset = view.projection().oblique() ? 0.5 : 0;
        boolean depth = view.hasSurfaceDepth();
        cache.forEachSurface(roads, step, (x1, z1, x2, z2) -> true, line -> {
            double dashStart = phase.advance(line, view.projection()) * scale;
            Vec3 a = line.from(), b = line.to();
            if (!view.segmentInViewWorld(a.x, a.z, b.x, b.z)) return;
            double ax = a.x + offset, az = a.z + offset;
            double bx = b.x + offset, bz = b.z + offset;
            var screen = new MapLineVisibility.Line(
                    view.screenX(ax, az, bounds.x(), 0, bounds.width()),
                    view.screenY(ax, a.y, az, bounds.y(), 0, bounds.height()),
                    view.screenX(bx, bz, bounds.x(), 0, bounds.width()),
                    view.screenY(bx, b.y, bz, bounds.y(), 0, bounds.height()));
            MapLineVisibility.forEachVisible(screen, bounds, depth ? t -> !view.terrainOccludes(
                    Mth.lerp(t, ax, bx), Mth.lerp(t, a.y, b.y), Mth.lerp(t, az, bz)) : null,
                    (start, end) -> draw(canvas, screen, line.kind(), thickness, start, end, dashStart));
        });
    }

    /** 相邻短站共用虚线相位，否则一格一段会每次落在实部而退化成实线。 */
    static final class DashPhase {
        private Vec3 end;
        private double distance;
        double advance(MapRenderers.RoadLine line, MapProjection projection) {
            if (line.kind() != MapRoadSurface.Kind.TUNNEL) {
                end = null;
                return 0;
            }
            if (!line.from().equals(end)) distance = 0;
            double start = distance;
            distance += Math.hypot(projection.u(line.to().x, line.to().z) - projection.u(line.from().x, line.from().z),
                    projection.v(line.to().x, line.to().y, line.to().z) - projection.v(line.from().x, line.from().y, line.from().z));
            end = line.to();
            return start;
        }
    }

    private static void draw(RenderUtils canvas, MapLineVisibility.Line line, MapRoadSurface.Kind kind,
            int thickness, double start, double end, double dashStart) {
        int x1 = line.x(start), y1 = line.y(start), x2 = line.x(end), y2 = line.y(end);
        if (kind == MapRoadSurface.Kind.BRIDGE) {
            canvas.drawThickLine(x1, y1, x2, y2, 0xFF6A502E, thickness + 2);
            canvas.drawThickLine(x1, y1, x2, y2, BRIDGE_COLOR, thickness);
        } else if (kind == MapRoadSurface.Kind.TUNNEL) {
            canvas.drawPhasedDashedLine(x1, y1, x2, y2, TUNNEL_COLOR, thickness, dashStart + line.length() * start);
        } else canvas.drawThickLine(x1, y1, x2, y2, MapTheme.COLOR_COMPLETED, thickness);
    }
}
