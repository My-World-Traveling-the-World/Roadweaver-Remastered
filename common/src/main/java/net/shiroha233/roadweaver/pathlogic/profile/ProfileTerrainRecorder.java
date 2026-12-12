/* 文件职责：录制求坡前的站点地形与跨越掩码，供离线重放。 */
package net.shiroha233.roadweaver.pathlogic.profile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

import net.shiroha233.roadweaver.util.TaskFailures;

/**
 * 每行按制表符分隔端点标签、地形高度和掩码，后两列以逗号分隔各站的值。
 * {@code TargetYComputation} 在求解前传入长桥掩码，短跨和涵洞未单独录制。
 * <p>随剖面对照开关启用。进程内所有目标文件共用录制限额与停录标志，
 * 调用线程持同一把锁检查名额、追加整行并在成功后计数。</p>
 */
public final class ProfileTerrainRecorder {

    /** 进程内成功追加的样本数上限。 */
    static final int MAX_RECORDS = 120;
    /** 单条记录的站数上限，超出部分截断。 */
    static final int MAX_STATIONS = 2048;

    /** 默认输出路径（相对游戏根目录）。 */
    private static final Path DEFAULT_OUT =
            Paths.get("logs", "roadweaver-terrain-ab.tsv");

    private static int recorded = 0;
    private static boolean disabled = false;

    private ProfileTerrainRecorder() {
    }

    /** 一个可重放的样本。 */
    public record Sample(String tag, int[] terrain, boolean[] crossing) {
        public Sample {
            terrain = terrain.clone();
            crossing = crossing == null ? new boolean[terrain.length] : crossing.clone();
        }

        @Override
        public int[] terrain() {
            return terrain.clone();
        }

        @Override
        public boolean[] crossing() {
            return crossing.clone();
        }
    }

    /** 读取剖面对照开关，写入失败后的停录状态由录制入口另行检查。 */
    public static boolean enabled() {
        return ProfileAbObserver.enabled();
    }

    /** 向默认文件追加一条样本。 */
    public static void record(String tag, int[] terrainY, boolean[] crossing) {
        recordTo(DEFAULT_OUT, tag, terrainY, crossing);
    }

    /** 未开启对照或缺少地形时直接返回，避免普通求坡任务竞争录制锁。 */
    public static void recordTo(Path file, String tag, int[] terrainY, boolean[] crossing) {
        if (!enabled() || terrainY == null || terrainY.length == 0) return;
        append(file, tag, terrainY, crossing);
    }

    /** 普通写入失败后停录，任务取消、中断和致命错误交给上层处理。 */
    private static synchronized void append(Path file, String tag, int[] terrainY, boolean[] crossing) {
        TaskFailures.throwIfInterrupted();
        if (disabled || recorded >= MAX_RECORDS) return;
        try {
            if (file.getParent() != null) Files.createDirectories(file.getParent());
            int n = Math.min(terrainY.length, MAX_STATIONS);
            StringBuilder sb = new StringBuilder(n * 6);
            sb.append(tag == null ? "?" : tag).append('\t');
            for (int i = 0; i < n; i++) {
                if (i > 0) sb.append(',');
                sb.append(terrainY[i]);
            }
            sb.append('\t');
            for (int i = 0; i < n; i++) {
                if (i > 0) sb.append(',');
                sb.append(crossing != null && i < crossing.length && crossing[i] ? '1' : '0');
            }
            sb.append('\n');
            Files.writeString(file, sb.toString(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            recorded++;
        } catch (IOException | RuntimeException failure) {
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            disabled = true;
        }
    }

    /** 返回进程内已成功追加的样本数。 */
    public static synchronized int recordedCount() {
        return recorded;
    }

    /** 在测试间重置计数和停录标志。 */
    public static synchronized void resetForTest() {
        recorded = 0;
        disabled = false;
    }

    /** 缺列、空地形或数值解析失败时返回空引用。掩码只有字符 1 表示命中。 */
    public static Sample parse(String line) {
        if (line == null || line.isBlank()) return null;
        String[] parts = line.split("\t", -1);
        if (parts.length < 3) return null;
        try {
            int[] terrain = parseInts(parts[1]);
            boolean[] crossing = parseBools(parts[2]);
            if (terrain.length == 0) return null;
            if (crossing.length != terrain.length) {
                // 按地形站数截断多余的掩码项，缺少的项按未命中补齐。
                boolean[] fixed = new boolean[terrain.length];
                System.arraycopy(crossing, 0, fixed, 0, Math.min(crossing.length, terrain.length));
                crossing = fixed;
            }
            return new Sample(parts[0], terrain, crossing);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 非普通文件返回空列表，逐行跳过解析失败的样本，文件读取异常交给调用方。 */
    public static List<Sample> readAll(Path file) throws IOException {
        List<Sample> out = new ArrayList<>();
        if (!Files.isRegularFile(file)) return out;
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            Sample s = parse(line);
            if (s != null) out.add(s);
        }
        return out;
    }

    private static int[] parseInts(String s) {
        if (s.isEmpty()) return new int[0];
        String[] parts = s.split(",");
        int[] out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) out[i] = Integer.parseInt(parts[i].trim());
        return out;
    }

    private static boolean[] parseBools(String s) {
        if (s.isEmpty()) return new boolean[0];
        String[] parts = s.split(",");
        boolean[] out = new boolean[parts.length];
        for (int i = 0; i < parts.length; i++) out[i] = "1".equals(parts[i].trim());
        return out;
    }
}
