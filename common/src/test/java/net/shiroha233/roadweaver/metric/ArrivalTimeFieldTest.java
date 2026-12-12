/* 文件职责：验证到达时间场的传播、吸附与同代价路径回溯。 */
package net.shiroha233.roadweaver.metric;

import java.util.List;
import java.util.Comparator;
import java.util.PriorityQueue;
import java.util.Random;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 生产回溯遵守最短边代价。单位弧长下降率单独保留历史算例。 */
class ArrivalTimeFieldTest {

    @Test
    void 平地等价斜路正反向逐站一致且旋转后始终贴近直线() {
        for (int step : new int[]{1, 8}) {
            var solver = new FastMarchingSolver(FinslerMetric.of(flatSquare(step), ObstacleField.NONE));
            var field = solver.solve(0, 0);
            // 63:25 接近八方向误差最大的 22.5°，64:32 每隔一站会出现恰好半格的平局。
            for (int[] delta : new int[][]{{63, 25}, {64, 32}, {64, 1}}) {
                int tx = delta[0] * step;
                int tz = delta[1] * step;
                double expected = (delta[0] - delta[1] + Math.sqrt(2) * delta[1]) * step;
                for (int rotation = 0; rotation < 4; rotation++) {
                    var forward = field.pathTo(tx, tz);
                    var backward = solver.solve(tx, tz, 0, 0).pathTo(0, 0).reversed();
                    assertEquals(delta[0] + 1, forward.size());
                    assertEquals(forward.size(), backward.size());
                    assertEquals(expected, field.at(tx, tz), 1e-9);
                    double length = 0;
                    for (int i = 0; i < forward.size(); i++) {
                        int[] point = forward.get(i);
                        double offset = Math.abs(point[0] * tz - point[1] * tx) / Math.hypot(tx, tz);
                        assertTrue(offset <= step * 0.5, "横向偏离 " + offset);
                        assertArrayEquals(point, backward.get(i), "正反向第 " + i + " 站");
                        if (i > 0) {
                            int[] prev = forward.get(i - 1);
                            length += Math.hypot(point[0] - prev[0], point[1] - prev[1]);
                        }
                    }
                    assertEquals(expected, length, 1e-9);
                    int oldX = tx;
                    tx = -tz;
                    tz = oldX;
                }
            }
        }
    }

    @Test
    void 均匀斜坡分散斜步且保留方向代价() {
        var plane = new TerrainField() {
            @Override public int height(int x, int z) { return 64 + Math.floorDiv(x - z, 8); }
            @Override public double[] gradient(int x, int z) { return new double[]{0.125, -0.125}; }
            @Override public int minX() { return 0; }
            @Override public int minZ() { return 0; }
            @Override public int maxX() { return 504; }
            @Override public int maxZ() { return 200; }
            @Override public int step() { return 8; }
        };
        var metric = FinslerMetric.of(plane, ObstacleField.NONE);
        var field = new FastMarchingSolver(metric).solve(0, 0, 504, 200);
        // 斜步沿等高线，只有轴向的 38 步带坡罚。
        assertEquals(8 * (38 * (1 + 0.125 * 0.125) + 25 * Math.sqrt(2)), field.at(504, 200), 1e-9);
        var path = field.pathTo(504, 200);
        assertEquals(64, path.size());
        double cost = 0;
        for (int i = 1; i < path.size(); i++) {
            var prev = path.get(i - 1);
            var point = path.get(i);
            assertEquals(8 * i, point[0]);
            assertEquals(200.0 * i / 63, point[1], 4);
            cost += metric.edgeCost(prev[0], prev[1], point[0], point[1]);
        }
        assertEquals(field.at(504, 200), cost, 1e-9);
    }

    @Test
    void 多入口回溯由最短代价确定实际接点() {
        var solver = new FastMarchingSolver(FinslerMetric.of(flatSquare(1), ObstacleField.NONE));
        int[][] starts = {{0, 0}, {0, 1}};
        var field = solver.solveBetweenConnectors(starts, new int[][]{{63, 25}});
        var path = field.pathTo(63, 25);
        assertEquals(64, path.size());
        assertArrayEquals(starts[1], path.getFirst());
        assertEquals(39 + 24 * Math.sqrt(2), field.at(63, 25), 1e-9);
    }

    @Test
    void 贴线偏好不能盖过微小代价差或禁行边() {
        // 到 (3,1) 的最近前驱 (2,1) 贴线，但增加的代价低于回溯容差，仍须选 (2,0)。
        var penalized = new FinslerMetric(flatSquare(1), ObstacleField.NONE, 1, 0,
                (x, z) -> x == 2 && z == 1 ? 1 + 1e-11 : 1, null);
        var blocked = new FinslerMetric(flatSquare(1), ObstacleField.NONE, 1, 0, null,
                (x, z, nextX, nextZ) -> x == 2 && z == 1 && nextX == 3 && nextZ == 1);
        for (var metric : List.of(penalized, blocked)) {
            var path = new FastMarchingSolver(metric).solve(0, 0, 3, 1).pathTo(3, 1);
            assertEquals(4, path.size());
            assertArrayEquals(new int[]{2, 0}, path.get(2));
        }
    }

    private static TerrainField flatSquare(int step) {
        return new TerrainField() {
            @Override public int height(int x, int z) { return 64; }
            @Override public int minX() { return -64 * step; }
            @Override public int maxX() { return 64 * step; }
            @Override public int minZ() { return -64 * step; }
            @Override public int maxZ() { return 64 * step; }
            @Override public int step() { return step; }
        };
    }

    @Test
    void 原始数组堆与旧队列逐项同序包括同权和扩容() {
        record Entry(double time, int index) {}
        var legacy = new PriorityQueue<Entry>(Comparator.comparingDouble(Entry::time));
        var frontier = new FastMarchingSolver.Frontier();
        var random = new Random(323761);
        // 同权密集，交错重复格号和出入队。只比较排序后的权重会漏掉早停差异。
        for (int i = 0; i < 5000; i++) {
            double time = random.nextInt(32);
            int index = i % 313;
            legacy.add(new Entry(time, index));
            frontier.offer(time, index);
            if (i % 3 == 0) assertEquals(legacy.remove().index(), frontier.poll(), "交错出队 " + i);
        }
        while (!legacy.isEmpty()) assertEquals(legacy.remove().index(), frontier.poll());
        assertTrue(frontier.isEmpty());
    }

    @Test
    void 多源复用不能让前一个早停留下的队列进入下一次() {
        var metric = FinslerMetric.of(step8(-32, -32), ObstacleField.NONE);
        var reused = new FastMarchingSolver(metric);
        assertTrue(reused.solve(-24, -24, -16, -24).reachable(-16, -24));
        // 首次早停的西邻点还在堆中；第二次把它设成远处终点，漏清理会提前结束。
        var expected = new FastMarchingSolver(metric).solve(24, 24, -32, -24);
        var actual = reused.solve(24, 24, -32, -24);
        assertTrue(expected.reachable(-32, -24));
        assertTrue(actual.reachable(-32, -24), "不能把遗留的终点条目当作已到达");
        for (int z = -32; z <= 32; z += 8) {
            for (int x = -32; x <= 32; x += 8) assertEquals(expected.at(x, z), actual.at(x, z));
        }
    }

    @Test
    void 非对齐目标只影响选格而不会平移回溯路径() {
        // 非零负坐标原点暴露用绝对坐标取整的错误；正反方向各对拍同一个真实采样格。
        var solver = new FastMarchingSolver(FinslerMetric.of(step8(-31, -29), ObstacleField.NONE));
        var forward = solver.solve(-24, -20, 3, -10);
        var reverse = solver.solve(3, -10, -24, -20);
        assertSameTrace(forward.pathTo(1, -13), forward.pathTo(3, -10), -23, -21, 1, -13);
        assertSameTrace(reverse.pathTo(-23, -21), reverse.pathTo(-24, -20), 1, -13, -23, -21);
    }

    @Test
    void 对齐目标的回溯点序保持原样() {
        // 水平路径没有同权方向的歧义，精确点序能抓到漏掉首格、末格或跳格。
        var solver = new FastMarchingSolver(FinslerMetric.of(step8(0, 0), ObstacleField.NONE));
        var path = solver.solve(8, 8, 32, 8).pathTo(32, 8);
        assertEquals(4, path.size());
        for (int i = 0; i < 4; i++) assertArrayEquals(new int[]{8 + 8 * i, 8}, path.get(i));
    }

    @Test
    void 真实源点自由但吸附格被挡时不得传播() {
        var terrain = step8(0, 0);
        ObstacleField blocked = new ObstacleField() {
            @Override public double potential(int x, int z) { return 0; }
            @Override public boolean impassable(int x, int z) { return x == 8 && z == 8; }
        };
        var metric = FinslerMetric.of(terrain, blocked);
        assertTrue(metric.isPassable(7, 7), "前提：只有吸附格被禁");
        assertTrue(new FastMarchingSolver(metric).solve(0, 0).reachable(24, 16),
                "正控：同一区域从合法源格能够传播到目标");
        var field = new FastMarchingSolver(metric).solve(7, 7);
        assertFalse(field.reachable(8, 8), "T=0 不能注进硬禁格");
        assertFalse(field.reachable(24, 16), "禁止从硬禁格向外传播");
    }

    private static TerrainField step8(int minX, int minZ) {
        return new TerrainField() {
            @Override public int height(int x, int z) { return 64; }
            @Override public int minX() { return minX; }
            @Override public int maxX() { return minX + 64; }
            @Override public int minZ() { return minZ; }
            @Override public int maxZ() { return minZ + 64; }
            @Override public int step() { return 8; }
        };
    }

    private static void assertSameTrace(List<int[]> aligned, List<int[]> query,
                                        int sx, int sz, int tx, int tz) {
        assertTrue(aligned.size() >= 4, "两点相隔多个采样格，禁止空列对拍");
        assertEquals(aligned.size(), query.size());
        assertArrayEquals(new int[]{sx, sz}, query.getFirst());
        assertArrayEquals(new int[]{tx, tz}, query.getLast());
        for (int i = 0; i < query.size(); i++) assertArrayEquals(aligned.get(i), query.get(i));
    }

    private static final double STEP = 8.0;      // 推导中的 h（采样步长）

    /**
     * 复刻审计里那个 φ=10° 的反例：原始 T 更小的是对角，但下降率更大的是轴向。
     */
    @Test
    void 对角原始T更小时必须仍然选轴向() {
        double current = 100.0;
        double[] times = new double[8];
        for (int dir = 0; dir < 8; dir++) {
            times[dir] = Double.POSITIVE_INFINITY;
        }
        // 轴向 +x（dir 0）：ΔT = 0.985h
        times[0] = current - 0.985 * STEP;
        // 对角（dir 4）：ΔT = 1.159h —— 原始 T 更小！
        times[4] = current - 1.159 * STEP;

        assertTrue(times[4] < times[0], "前提：对角方向的原始 T 确实更小");

        int dir = ArrivalTimeField.bestDescentDirection(current, times);

        assertEquals(0, dir,
                "必须选轴向（下降率 0.985 对 1.414 分之 1.159 = 0.820）；"
                        + "选 4 就是原来那个 41.4% 的对角偏爱");
    }

    @Test
    void 对角确实更陡时才选对角() {
        double current = 100.0;
        double[] times = new double[8];
        for (int dir = 0; dir < 8; dir++) {
            times[dir] = Double.POSITIVE_INFINITY;
        }
        times[0] = current - 0.5 * STEP;              // 轴向很缓
        times[4] = current - 1.4 * STEP;              // 对角很陡（1.4/1.414 ≈ 0.99）

        assertEquals(4, ArrivalTimeField.bestDescentDirection(current, times),
                "对角下降率更大时必须选对角，不能一律压成轴向");
    }

    @Test
    void 没有任何下降时返回负一() {
        double current = 5.0;
        double[] times = new double[8];
        for (int dir = 0; dir < 8; dir++) {
            times[dir] = current;                      // 平台
        }
        assertEquals(-1, ArrivalTimeField.bestDescentDirection(current, times),
                "平台必须返回 -1（停止），不能原地打转");
    }

    @Test
    void 不可达邻居不参与比选() {
        double current = 5.0;
        double[] times = new double[8];
        for (int dir = 0; dir < 8; dir++) {
            times[dir] = Double.POSITIVE_INFINITY;
        }
        times[2] = current - 1.0 * STEP;              // 只有 +z 下降

        assertEquals(2, ArrivalTimeField.bestDescentDirection(current, times),
                "只有唯一下降方向时必须选它");
    }

    /**
     * 平地直路的回溯必须完全沿轴向、不许有 z 抖动。
     */
    @Test
    void 平地直路回溯不带对角抖动() {
        TerrainField flat = new TerrainField() {
            @Override public int height(int x, int z) { return 0; }
            @Override public int minX() { return 0; }
            @Override public int maxX() { return 40; }
            @Override public int minZ() { return 0; }
            @Override public int maxZ() { return 40; }
        };
        FinslerMetric metric = FinslerMetric.of(flat, ObstacleField.NONE);
        ArrivalTimeField field = new FastMarchingSolver(metric).solve(2, 20);

        List<int[]> path = field.pathTo(37, 20);

        assertTrue(path.size() >= 2, "应回溯出至少两点");
        for (int[] p : path) {
            assertEquals(20, p[1],
                    "平地上源点与终点同一 z，路径必须完全水平；实际点 (" + p[0] + "," + p[1] + ")");
        }
        int[] first = path.get(0);
        int[] last = path.get(path.size() - 1);
        assertEquals(2, first[0], "路径起点必须是源点 x");
        assertEquals(37, last[0], "路径终点必须是目标 x");
    }
}
