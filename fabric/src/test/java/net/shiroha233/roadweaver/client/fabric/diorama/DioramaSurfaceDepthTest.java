/* 文件职责：在真实 Diorama 表面类型上验证负瓦片、请求合并和会话清理。 */
package net.shiroha233.roadweaver.client.fabric.diorama;

import dev.diorama.bake.SurfaceArea;
import dev.diorama.bake.TileSurface;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DioramaSurfaceDepthTest {
    @Test void requestsMergeByTileAndReadTheNativeNegativeCoordinateSurface() {
        var depth = new DioramaSurfaceDepth();
        assertTrue(Double.isNaN(depth.near(-0.25, -0.25)));
        depth.near(-0.5, -0.5);
        depth.near(0.25, 0.25);
        var areas = new ArrayList<List<Integer>>();
        depth.beginFrame((x0, y0, x1, y1) -> {
            areas.add(List.of(x0, y0, x1, y1));
            var tile = new TileSurface(1, 510, 510, 2, 2, new float[4],
                    new float[]{-70, -71, -72, -73}, new boolean[4], new byte[4], new int[4], new int[4], new float[4]);
            return new SurfaceArea(Math.floorDiv(x0, 512), Math.floorDiv(y0, 512), 1, 1, new TileSurface[]{tile});
        });
        assertEquals(2, areas.size());
        assertTrue(areas.contains(List.of(-2, -2, 0, 0)));
        assertTrue(areas.contains(List.of(1, 1, 2, 2)));
        assertEquals(-73, depth.near(-0.25, -0.25));
        assertEquals(-70, depth.near(-0.5, -0.5));
        assertTrue(Double.isNaN(depth.near(-1, -1)));
        depth.reset();
        depth.beginFrame((x0, y0, x1, y1) -> { fail("清理后不得沿用旧会话的范围"); return null; });
        assertTrue(Double.isNaN(depth.near(-0.25, -0.25)));
    }
}
