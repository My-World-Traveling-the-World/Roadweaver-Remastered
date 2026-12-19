package net.shiroha233.roadweaver.client.fabric.diorama;

import dev.diorama.Facing;
import dev.diorama.Projection;
import net.shiroha233.roadweaver.client.map.MapProjection;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 用真实 Diorama 版本验证公共相机与道路投影在四向及负坐标下保持一致。 */
class DioramaProjectionTest {
    @Test void roadProjectionMatchesTheInstalledCamera() {
        Facing previous = Projection.facing();
        try {
            for (Facing facing : Facing.values()) {
                Projection.setFacing(facing);
                var camera = new MapProjection(facing.turns, Projection.sin(), Projection.cos());
                for (double x : new double[]{-30_000, -0.5, 0.5, 1024}) {
                    for (double y : new double[]{-63.5, 64, 159.5, 2047}) {
                        double z = -x + 0.5;
                        assertEquals(Projection.u(x, z), camera.u(x, z), 1e-9);
                        assertEquals(Projection.v(x, y, z), camera.v(x, y, z), 1e-9);
                    }
                }
            }
        } finally {
            Projection.setFacing(previous);
        }
    }

    @Test void unsupportedOrMissingDioramaKeepsRoadMapIndependent() {
        assertTrue(DioramaBackgroundCompat.supports("0.11.0+1.21-1.21.1"));
        assertTrue(DioramaBackgroundCompat.supports("0.11.12+1.21.1"));
        assertFalse(DioramaBackgroundCompat.supports("0.11.0+1.21.4"));
        assertFalse(DioramaBackgroundCompat.supports("0.12.0+1.21-1.21.1"));
        assertFalse(DioramaBackgroundCompat.supports(null));
    }
}
