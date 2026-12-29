/* 文件职责：防止连续短站把隧道虚线重置成实线，核对缺口和线型边界重置。 */
package net.shiroha233.roadweaver.client.map.render;

import net.minecraft.world.phys.Vec3;
import net.shiroha233.roadweaver.client.map.MapProjection;
import net.shiroha233.roadweaver.map.snapshot.MapRoadSurface;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MapRoadDashPhaseTest {
    @Test void shortSegmentsAccumulateAndGapsOrKindsRestartThePattern() {
        var phase = new MapRoadLineRenderer.DashPhase();
        for (int i = 0; i < 12; i++) {
            assertEquals(i, phase.advance(line(i, i + 1, MapRoadSurface.Kind.TUNNEL), MapProjection.TOP_DOWN));
        }
        assertEquals(0, phase.advance(line(12, 13, MapRoadSurface.Kind.BRIDGE), MapProjection.TOP_DOWN));
        assertEquals(0, phase.advance(line(15, 16, MapRoadSurface.Kind.BRIDGE), MapProjection.TOP_DOWN));
    }

    @Test void solidSpansSkipDashAccumulationAndBreakReturningTunnels() {
        var phase = new MapRoadLineRenderer.DashPhase();
        phase.advance(line(0, 1, MapRoadSurface.Kind.TUNNEL), MapProjection.TOP_DOWN);
        assertEquals(0, phase.advance(line(1, 2, MapRoadSurface.Kind.ROAD), MapProjection.TOP_DOWN));
        assertEquals(0, phase.advance(line(2, 1, MapRoadSurface.Kind.ROAD), MapProjection.TOP_DOWN));
        assertEquals(0, phase.advance(line(1, 2, MapRoadSurface.Kind.TUNNEL), MapProjection.TOP_DOWN));
        assertEquals(1, phase.advance(line(2, 3, MapRoadSurface.Kind.TUNNEL), MapProjection.TOP_DOWN));
        assertEquals(0, phase.advance(line(5, 6, MapRoadSurface.Kind.TUNNEL), MapProjection.TOP_DOWN));
    }

    private static MapRenderers.RoadLine line(int from, int to, MapRoadSurface.Kind kind) {
        return new MapRenderers.RoadLine(new Vec3(from, 64.5, 0), new Vec3(to, 64.5, 0), kind);
    }
}
