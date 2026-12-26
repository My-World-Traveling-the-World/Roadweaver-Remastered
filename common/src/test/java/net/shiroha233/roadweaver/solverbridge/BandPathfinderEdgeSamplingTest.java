/* 文件职责：钉住 BandPathfinder 的边级障碍采样几何 —— 8 格长的边不会被建筑「从缝里钻过去」。 */
package net.shiroha233.roadweaver.solverbridge;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验证八格宽网格边的禁行探点、单次查询与命中早退，覆盖完全夹在格点之间的建筑。
 */
class BandPathfinderEdgeSamplingTest {

    /** 记录查询顺序并返回指定范围内的禁行命中。 */
    private static final class RecordingProbe implements BandPathfinder.EdgeProbe {
        final StringBuilder sampled = new StringBuilder();
        /** 硬障碍占据的 x 区间 [hardFrom, hardTo]（含两端）；默认空区间。 */
        int hardFrom = Integer.MAX_VALUE;
        int hardTo = Integer.MIN_VALUE;

        @Override
        public boolean hit(int x, int y, int z) {
            sampled.append("H(").append(x).append(",").append(y).append(",").append(z).append(") ");
            return x >= hardFrom && x <= hardTo;
        }
    }

    @Test
    void 采样点落在边的四分之一二分之一四分之三处() {
        RecordingProbe probe = new RecordingProbe();
        // 从 (0,64,0) 到 (8,64,0)：step=8 的 +x 边
        assertFalse(BandPathfinder.sampleEdge(0, 64, 0, 8, 64, 0, probe));
        assertEquals("H(2,64,0) H(4,64,0) H(6,64,0) ", probe.sampled.toString());
    }

    /**
     * 宽度 2 的建筑无论落在 8 格长边的哪个位置都必须被发现。
     *
     * <p>采样点是 2/4/6（+ 两端格点 0 和 8，它们由格点采样负责）。
     * 宽度 2 的区间起点 a ∈ 1..6：a=1→含 2、a=2→含 2、a=3→含 4、
     * a=4→含 4、a=5→含 6、a=6→含 6，逐一穷举覆盖，不留缺口。</p>
     */
    @Test
    void 夹在两格点之间的两格宽建筑在任何位置都必须被发现() {
        for (int a = 1; a <= 6; a++) {
            RecordingProbe probe = new RecordingProbe();
            probe.hardFrom = a;
            probe.hardTo = a + 1;                // 宽度 2：[a, a+1]
            boolean hits = BandPathfinder.sampleEdge(0, 64, 0, 8, 64, 0, probe);

            assertTrue(hits,
                    "宽度 2 的建筑 [" + a + "," + (a + 1) + "] 必须被发现，但采样点 "
                            + probe.sampled + " 全部落空");
        }
    }

    @Test
    void 硬命中后立即返回不再继续采样() {
        RecordingProbe probe = new RecordingProbe();
        probe.hardFrom = 2;                      // 1/4 处即硬命中
        probe.hardTo = 2;
        assertTrue(BandPathfinder.sampleEdge(0, 64, 0, 8, 64, 0, probe));
        assertEquals("H(2,64,0) ", probe.sampled.toString());
    }

    @Test
    void 反向斜边按地形高差只查三次禁行() {
        RecordingProbe probe = new RecordingProbe();
        assertFalse(BandPathfinder.sampleEdge(8, 72, 8, 0, 64, 0, probe));
        assertEquals("H(6,70,6) H(4,68,4) H(2,66,2) ", probe.sampled.toString());
    }

    @Test
    void 沿z方向的边采样同样覆盖中间点() {
        RecordingProbe probe = new RecordingProbe();
        assertFalse(BandPathfinder.sampleEdge(0, 64, 0, 0, 64, 8, probe));
        assertEquals("H(0,64,2) H(0,64,4) H(0,64,6) ", probe.sampled.toString());
    }
}
