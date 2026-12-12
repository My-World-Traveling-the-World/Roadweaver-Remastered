/* 文件职责：验证地形录制、并发追加与真实样本重放。 */
package net.shiroha233.roadweaver.pathlogic.profile;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.shiroha233.roadweaver.pathlogic.grade.RoadGradePlanner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 录制用例写入独立临时目录。真实样本齐备时，额外比较旧流水线子集与动态规划的土方量。
 */
final class ProfileTerrainReplayTest {

    private static final String PROFILE_AB = "roadweaver.profileAb";
    private String previousMode;

    @BeforeEach
    void 启用录制() {
        previousMode = System.setProperty(PROFILE_AB, "on");
        ProfileTerrainRecorder.resetForTest();
    }

    @AfterEach
    void 恢复录制环境() {
        if (previousMode == null) System.clearProperty(PROFILE_AB);
        else System.setProperty(PROFILE_AB, previousMode);
        ProfileTerrainRecorder.resetForTest();
    }

    /** 录制文件位置（相对模块根，测试工作目录是 common）。 */
    private static final Path SAMPLES =
            Paths.get("src", "test", "resources", "profile", "terrain-samples.tsv");

    /** 旧流水线里跑得动的纯 pass 子集（与离线研究同一口径，便于横向比较）。 */
    private static int[] legacyPipeline(int[] terrain, boolean[] crossing) {
        int[] footprint = terrain.clone();
        int[] smoothed = RoadGradePlanner.stabilizeSurfaceProfile(
                terrain.clone(), terrain, footprint, crossing, true, 2);
        int[] constrained = RoadGradePlanner.constrainProfile(smoothed, terrain, crossing);
        int[] tunnelled = RoadGradePlanner.applyProactiveTunnelProfile(
                constrained, terrain, crossing, true, 2, new boolean[terrain.length]);
        return RoadGradePlanner.removeSingleStationSpikes(tunnelled, new boolean[terrain.length]);
    }

    @Test
    void 有真实录制就重放对比() throws IOException {
        List<ProfileTerrainRecorder.Sample> samples = ProfileTerrainRecorder.readAll(SAMPLES);
        Assumptions.assumeTrue(!samples.isEmpty(),
                "还没有真实地形录制（跑一次 -Droadweaver.profileAb=on，把 logs/roadweaver-terrain-ab.tsv "
                        + "放到 " + SAMPLES + "）—— 跳过");

        int feasible = 0;
        int dpWins = 0;
        int legacyWins = 0;
        int ties = 0;
        long legacyCut = 0;
        long dpCut = 0;
        StringBuilder rows = new StringBuilder();

        for (ProfileTerrainRecorder.Sample s : samples) {
            int[] terrain = s.terrain();
            boolean[] crossing = s.crossing();
            int[] legacy = legacyPipeline(terrain, crossing);
            Optional<int[]> dp = ProfileDpSource.solve(terrain, crossing, 24, 12, 1);
            ProfileMetrics a = ProfileMetrics.of(legacy, terrain, crossing);
            legacyCut += a.cut() + a.fill();
            if (dp.isEmpty()) {
                rows.append(String.format("  %-26s | 旧 %-30s | DP 不可行%n", s.tag(), a.line()));
                continue;
            }
            feasible++;
            ProfileMetrics b = ProfileMetrics.of(dp.get(), terrain, crossing);
            dpCut += b.cut() + b.fill();
            int aw = a.betterCount(b);
            int bw = b.betterCount(a);
            if (bw > aw) dpWins++;
            else if (aw > bw) legacyWins++;
            else ties++;
            rows.append(String.format("  %-26s | 旧 %-30s | DP %-30s | %s%n",
                    s.tag(), a.line(), b.line(), bw > aw ? "DP胜" : aw > bw ? "旧胜" : "平"));
        }

        System.out.println("[PROFILE-REPLAY] 真实地形重放：样本=" + samples.size() + rows);
        System.out.println("[PROFILE-REPLAY] 汇总：DP可行=" + feasible + " DP胜=" + dpWins
                + " 旧胜=" + legacyWins + " 平=" + ties
                + " 土方合计 旧=" + legacyCut + " DP=" + dpCut);

        assertTrue(feasible > 0, "重放里至少要有一条 DP 可行的样本才有意义");
        assertTrue(dpCut <= legacyCut,
                "在真实地形上 DP 的土方合计不应高于旧 pass：" + dpCut + " vs " + legacyCut);
    }

    @Test
    void 录制格式可以原样往返(@TempDir Path tmp) throws IOException {
        Path f = tmp.resolve("samples.tsv");
        int[] terrain = {64, 65, 66, 70, 70, 62};
        boolean[] crossing = {false, false, false, true, true, false};
        ProfileTerrainRecorder.recordTo(f, "(0,0)->(6,0)", terrain, crossing);

        List<ProfileTerrainRecorder.Sample> back = ProfileTerrainRecorder.readAll(f);
        assertEquals(1, back.size(), "case=one-line");
        ProfileTerrainRecorder.Sample s = back.get(0);
        assertEquals("(0,0)->(6,0)", s.tag(), "case=tag");
        assertEquals(6, s.terrain().length, "case=length");
        assertEquals(70, s.terrain()[3], "case=terrain-value");
        assertTrue(s.crossing()[4], "case=crossing-true");
        assertFalse(s.crossing()[0], "case=crossing-false");

        Files.writeString(f, "broken-line-without-tabs\n", StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.APPEND);
        assertEquals(1, ProfileTerrainRecorder.readAll(f).size(), "case=bad-line-skipped");
    }

    @Test
    void 多线程争用最后一个名额只追加一条完整样本(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("parallel.tsv");
        int limit = ProfileTerrainRecorder.MAX_RECORDS;
        for (int i = 0; i < limit - 1; i++) {
            ProfileTerrainRecorder.recordTo(file, "预填", new int[]{64}, null);
        }

        int workers = 8;
        var start = new CyclicBarrier(workers);
        try (var pool = Executors.newFixedThreadPool(workers)) {
            List<Future<Void>> writes = new ArrayList<>();
            for (int i = 0; i < workers; i++) {
                int height = 65 + i;
                writes.add(pool.submit(() -> {
                    int[] terrain = new int[ProfileTerrainRecorder.MAX_STATIONS + 1];
                    Arrays.fill(terrain, height);
                    start.await(10, TimeUnit.SECONDS);
                    ProfileTerrainRecorder.recordTo(file, Integer.toString(height), terrain, null);
                    return null;
                }));
            }
            for (var write : writes) write.get(10, TimeUnit.SECONDS);
        }

        assertEquals(limit, Files.readAllLines(file).size());
        assertEquals(limit, ProfileTerrainRecorder.recordedCount());
        var samples = ProfileTerrainRecorder.readAll(file);
        assertEquals(limit, samples.size());
        var last = samples.getLast();
        int expected = Integer.parseInt(last.tag());
        int[] heights = last.terrain();
        assertEquals(ProfileTerrainRecorder.MAX_STATIONS, heights.length);
        assertTrue(Arrays.stream(heights).allMatch(height -> height == expected));
    }

    @Test
    void 中断保留标记且后续任务仍可录制(@TempDir Path tmp) throws IOException {
        Path file = tmp.resolve("interrupted.tsv");
        Thread.currentThread().interrupt();
        try {
            assertThrows(CancellationException.class,
                    () -> ProfileTerrainRecorder.recordTo(file, "取消", new int[]{64}, null));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        ProfileTerrainRecorder.recordTo(file, "后续", new int[]{65}, null);
        assertEquals(1, ProfileTerrainRecorder.recordedCount());
        assertEquals(List.of("后续\t65\t0"), Files.readAllLines(file));
    }

    @Test
    void 准备路径时取消或发生致命错误会原样传播(@TempDir Path tmp) {
        for (Throwable failure : List.of(new CancellationException(), new LinkageError())) {
            Path broken = (Path) Proxy.newProxyInstance(Path.class.getClassLoader(),
                    new Class<?>[]{Path.class}, (proxy, method, arguments) -> {
                        throw failure;
                    });
            assertSame(failure, assertThrows(failure.getClass(),
                    () -> ProfileTerrainRecorder.recordTo(broken, "失败", new int[]{64}, null)));
        }
        ProfileTerrainRecorder.recordTo(tmp.resolve("next.tsv"), "后续", new int[]{65}, null);
        assertEquals(1, ProfileTerrainRecorder.recordedCount());
    }

    @Test
    void 写入目录失败后停录且不占名额(@TempDir Path tmp) {
        ProfileTerrainRecorder.recordTo(tmp, "目录", new int[]{64}, null);
        Path file = tmp.resolve("disabled.tsv");
        ProfileTerrainRecorder.recordTo(file, "停录", new int[]{65}, null);
        assertEquals(0, ProfileTerrainRecorder.recordedCount());
        assertFalse(Files.exists(file));
    }

    @Test
    void 关闭时一条都不写(@TempDir Path tmp) {
        System.clearProperty(PROFILE_AB);
        Path f = tmp.resolve("off.tsv");
        ProfileTerrainRecorder.recordTo(f, "x", new int[]{64, 64}, new boolean[2]);
        assertFalse(Files.exists(f), "case=disabled-writes-nothing");
        assertEquals(0, ProfileTerrainRecorder.recordedCount(), "case=no-count");
    }
}
