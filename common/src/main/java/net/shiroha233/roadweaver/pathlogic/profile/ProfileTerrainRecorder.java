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

/**
 * 每行按制表符分隔端点标签、地形高度和掩码，后两列以逗号分隔各站的值。
 * {@code TargetYComputation} 在求解前传入长桥掩码，短跨和涵洞未单独录制。
 * <p>随剖面对照开关启用，调用线程同步追加文件。所有目标文件共用静态计数和停录标志。
 * 计数检查、追加和递增之间没有同步，并发录制可能丢计数、超出限额或打乱记录顺序。</p>
 */
public final class ProfileTerrainRecorder {

    /** 进程内开始跳过录制的计数阈值。 */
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

    /** 向指定文件追加样本。开关检查在捕获范围外，建目录、编码和写盘阶段捕获所有可抛出对象并停录。 */
    public static void recordTo(Path file, String tag, int[] terrainY, boolean[] crossing) {
        if (!enabled() || disabled) return;
        if (terrainY == null || terrainY.length == 0) return;
        if (recorded >= MAX_RECORDS) return;
        try {
            if (file.getParent() != null) Files.createDirectories(file.getParent());
            StringBuilder sb = new StringBuilder(terrainY.length * 4);
            sb.append(tag == null ? "?" : tag).append('\t');
            int n = Math.min(terrainY.length, MAX_STATIONS);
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
        } catch (Throwable t) {
            // 停录标志与计数一起由测试重置入口清除。
            disabled = true;
        }
    }

    /** 返回当前可见的录制计数，并发时仅供诊断。 */
    public static int recordedCount() {
        return recorded;
    }

    /** 重置计数（测试用）。 */
    public static void resetForTest() {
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
