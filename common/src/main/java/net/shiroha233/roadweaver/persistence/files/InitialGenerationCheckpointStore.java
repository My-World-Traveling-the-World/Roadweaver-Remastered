/* 文件职责：持久记录开局阶段与内存进度，供恢复入口定位阶段并核对真实道路存储。 */
package net.shiroha233.roadweaver.persistence.files;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.util.FileStorageIO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;

/** 持久化开局阶段与进度，缓存可读快照。暂时读失败时保留原文件，并在重试期限后重新读取。 */
public final class InitialGenerationCheckpointStore {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final String FILE_NAME = "checkpoint.txt";
    private static final String ACTIVE = "state=ACTIVE";
    private static final String COMPLETED = "state=COMPLETED";
    private static final String AREA = "initialArea=";
    // 后台续建期间出生点和配置都可能变化。即使首次写盘失败，后续批次也沿用开局快照。
    private static final Map<ServerLevel, InitialArea> SESSION_AREAS = Collections.synchronizedMap(new WeakHashMap<>());
    /** 当前写入版本。schema=1 为旧版（仅两态），schema=2 起带 phase/done/total。 */
    private static final int SCHEMA_CURRENT = 2;

    private InitialGenerationCheckpointStore() {}

    /** 与初始规划使用相同的区块坐标，忽略出生点在同一区块内的移动。 */
    public record InitialArea(int centerChunkX, int centerChunkZ, int radiusChunks) {
        public int minChunkX() { return centerChunkX - radiusChunks; }
        public int minChunkZ() { return centerChunkZ - radiusChunks; }
        public int maxChunkX() { return centerChunkX + radiusChunks; }
        public int maxChunkZ() { return centerChunkZ + radiusChunks; }

        static InitialArea at(BlockPos spawn, int radiusChunks) {
            return new InitialArea(spawn.getX() >> 4, spawn.getZ() >> 4, Math.max(1, radiusChunks));
        }

        static InitialArea parse(String value) {
            String[] parts = value.split(",", -1);
            if (parts.length != 3) return null;
            try {
                int x = Integer.parseInt(parts[0]);
                int z = Integer.parseInt(parts[1]);
                int radius = Integer.parseInt(parts[2]);
                if (radius < 1 || radius > RoadConstants.INITIAL_PLAN_MAX_RADIUS_CHUNKS) return null;
                // 区块中心必须能换算回合法的方块坐标。
                if (x < (Integer.MIN_VALUE >> 4) || x > (Integer.MAX_VALUE >> 4)
                        || z < (Integer.MIN_VALUE >> 4) || z > (Integer.MAX_VALUE >> 4)) return null;
                return new InitialArea(x, z, radius);
            } catch (NumberFormatException malformed) {
                return null;
            }
        }
    }

    /**
     * 断点信息。{@code phaseName} 为 {@code InitialGenerationStage} 的枚举名，
     * 缺失（旧 schema 或字段损坏）时为 {@code null}。
     *
     * @param phaseName 最后进入的阶段名（可能为 null）
     * @param done      该阶段内已完成的连接数（未知为 0）
     * @param total     该阶段内的连接总数（未知为 0）
     */
    public record ResumePoint(String phaseName, int done, int total) {
        /** 存在非空阶段名时返回true；旧schema或阶段缺失时返回false，由调用方从头检查。 */
        public boolean hasPhase() {
            return phaseName != null && !phaseName.isBlank();
        }
    }

    /** 暂时读失败时保持原文件，调用方稍后重试开局判断。 */
    public static boolean isAvailable(ServerLevel level) {
        return isOverworld(level) && cachedState(level).readable;
    }

    public static boolean isActive(ServerLevel level) {
        if (!isOverworld(level)) return false;
        return cachedState(level).active;
    }

    public static void begin(ServerLevel level) {
        if (!isOverworld(level)) return;
        begin(level, ConfigService.routeSettings().planning().initialPlanRadiusChunks());
    }

    public static void begin(ServerLevel level, int radiusChunks) {
        if (!isOverworld(level)) return;
        InitialArea area = InitialArea.at(level.getSharedSpawnPos(), radiusChunks);
        SESSION_AREAS.put(level, area);
        // 同一区域在下一次进度写入前仍可再次中断，保留已落盘的阶段与计数。
        if (cachedState(level).matchesInitialArea(level.getSharedSpawnPos(), radiusChunks)) return;
        write(level, lines(ACTIVE, null, 0, 0, area));
    }

    /** 覆写断点前核对原范围。旧 ACTIVE 缺少范围时重新复核拓扑。 */
    public static boolean matchesInitialArea(ServerLevel level, int radiusChunks) {
        return isOverworld(level) && cachedState(level).matchesInitialArea(level.getSharedSpawnPos(), radiusChunks);
    }

    /** 收尾和日后单区认领共用原范围。只有旧完成档及无断点的历史存档沿用当前设置。 */
    public static InitialArea initialArea(ServerLevel level) {
        if (!isOverworld(level)) return null;
        InitialArea area = SESSION_AREAS.get(level);
        if (area != null) return area;
        State state = cachedState(level);
        if (state.legacyArea) {
            return InitialArea.at(level.getSharedSpawnPos(), ConfigService.get().planning().initialPlanRadiusChunks());
        }
        return state.active || state.completed ? state.area : null;
    }

    /** 原子更新阶段与计数，仅记录本次内存进展；实际道路由批次正式提交，恢复时需分别核对。 */
    public static void recordProgress(ServerLevel level, String phaseName, int done, int total) {
        if (!isOverworld(level)) return;
        write(level, lines(ACTIVE, phaseName, done, total, initialArea(level)));
    }

    public static boolean hasCompleted(ServerLevel level) {
        if (!isOverworld(level)) return false;
        return cachedState(level).completed;
    }

    public static void markCompleted(ServerLevel level) {
        if (!isOverworld(level)) return;
        write(level, lines(COMPLETED, null, 0, 0, initialArea(level)));
    }

    /**
     * 读取断点。文件不存在、不可读或缺少 state 行时返回 {@link Optional#empty()}，
     * 由调用方决定回退行为。
     */
    public static Optional<ResumePoint> readResumePoint(ServerLevel level) {
        if (!isOverworld(level)) return Optional.empty();
        return cachedState(level).resumePoint;
    }

    /**
     * 纯解析逻辑（便于单元测试，不依赖 ServerLevel）。可识别：
     * <ul>
     *   <li>{@code schema=2} 的新格式：带 {@code phase/done/total}；</li>
     *   <li>{@code schema=1} 的旧格式：只有 {@code state/updatedAtSeconds}，
     *       此时 {@link ResumePoint#hasPhase()} 为 false，调用方回退到「从头开始」，
     *       与本版之前的行为完全一致（向后兼容的关键）。</li>
     * </ul>
     */
    static Optional<ResumePoint> parseResumePoint(List<String> lines) {
        if (lines == null || lines.isEmpty()) return Optional.empty();
        String phase = null;
        int done = 0;
        int total = 0;
        for (String line : lines) {
            if (line == null) continue;
            String trimmed = line.trim();
            if (trimmed.startsWith("phase=")) {
                String value = trimmed.substring("phase=".length()).trim();
                phase = value.isEmpty() ? null : value;
            } else if (trimmed.startsWith("done=")) {
                done = parseNonNegative(trimmed.substring("done=".length()));
            } else if (trimmed.startsWith("total=")) {
                total = parseNonNegative(trimmed.substring("total=".length()));
            }
        }
        return Optional.of(new ResumePoint(phase, done, total));
    }

    public static void clear(ServerLevel level) {
        if (!isOverworld(level)) return;
        try {
            Files.deleteIfExists(path(level));
        } catch (IOException failure) {
            LOGGER.warn("清理开局道路预热检查点失败: {}", path(level), failure);
        } finally {
            // 无论删除成功与否都失效缓存：即使删除失败，下一次读也应重新取磁盘真值。
            SESSION_AREAS.remove(level);
            invalidate(level);
        }
    }

    // 写入口统一失效快照。失败快照仅缓存五秒，重读成功后恢复真实完成状态。
    /** 一个 level 的检查点快照（包私有：供离线测试直接断言）。 */
    static final class State {
        final long retryAfterNanos;
        final boolean readable;
        final boolean active;
        final boolean completed;
        final Optional<ResumePoint> resumePoint;
        final InitialArea area;
        final boolean legacyArea;

        State(boolean readable, long now) {
            this(false, false, Optional.empty(), readable, now, null);
        }

        State(boolean active, boolean completed, Optional<ResumePoint> resumePoint,
              boolean readable, long now, String areaValue) {
            this.readable = readable;
            this.retryAfterNanos = now + 5_000_000_000L;
            this.active = active;
            this.completed = completed;
            this.resumePoint = resumePoint;
            this.area = areaValue == null ? null : InitialArea.parse(areaValue);
            // 损坏的范围不能按旧档回退，否则改过出生点后会把新区域误报为已规划。
            this.legacyArea = readable && !active && areaValue == null && (completed || resumePoint.isEmpty());
        }

        boolean matchesInitialArea(BlockPos spawn, int radiusChunks) {
            return active && !completed && area != null && area.equals(InitialArea.at(spawn, radiusChunks));
        }
    }

    /**
     * 按 level 缓存的检查点状态。
     *
     * <p>用 {@code WeakHashMap} 与工程既有风格一致（level 回收后分区自动消失），
     * 避免跨维度/跨存档串味 —— 虽然本类只对主世界生效，但存档切换会换 level 实例。</p>
     *
     * <p>键类型是 {@code Object} 而非 {@code ServerLevel}：生产路径传
     * {@code ServerLevel}（弱引用语义照旧），离线测试传一个普通对象即可
     * 完整覆盖缓存行为 —— 否则测试必须构造真实 {@code ServerLevel}，
     * 而那是做不到的（会让 T2-1 退化成源码文本断言）。</p>
     */
    private static final Map<Object, State> CACHE = Collections.synchronizedMap(new WeakHashMap<>());

    /** 缓存命中/未命中计数（诊断用，便于真机确认读盘已归零）。 */
    private static final java.util.concurrent.atomic.AtomicLong HITS =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong MISSES =
            new java.util.concurrent.atomic.AtomicLong();

    /** 读取（必要时加载）该 level 的检查点状态。 */
    private static State cachedState(ServerLevel level) {
        return cachedState(level, path(level));
    }

    /**
     * 缓存核心（测试可直接调用）。
     *
     * @param key  缓存键；生产传 {@link ServerLevel}，测试可传任意对象
     * @param path 检查点文件路径
     */
    static State cachedState(Object key, Path path) {
        return cachedState(key, path, System.nanoTime());
    }

    static State cachedState(Object key, Path path, long now) {
        State cached = CACHE.get(key);
        if (cached != null && (cached.readable || now - cached.retryAfterNanos < 0)) {
            HITS.incrementAndGet();
            return cached;
        }
        State loaded = load(path, now);
        CACHE.put(key, loaded);
        long misses = MISSES.incrementAndGet();
        // 只在前几次未命中时打日志，避免刷屏；命中数由诊断 API 查询。
        if (misses <= 4 || misses % 1000L == 0L) {
            LOGGER.info("RoadWeaver checkpoint 状态已缓存（第 {} 次实际读盘）：active={} completed={}",
                    misses, loaded.active, loaded.completed);
        }
        return loaded;
    }

    /** 真正的磁盘读取（测试可调用）。 */
    static State load(Path path) {
        return load(path, System.nanoTime());
    }

    private static State load(Path path, long now) {
        if (Files.notExists(path)) {
            return new State(true, now);
        }
        List<String> lines;
        try {
            lines = Files.readAllLines(path, StandardCharsets.UTF_8);
        } catch (java.nio.charset.CharacterCodingException malformed) {
            net.shiroha233.roadweaver.util.FileStorageIO.quarantineCorrupt(path, LOGGER, "开局检查点含损坏的 UTF-8 字节");
            return new State(Files.notExists(path), now);
        } catch (IOException failure) {
            LOGGER.warn("读取开局道路预热检查点失败: {}", path, failure);
            return new State(false, now);
        }
        boolean active = lines.stream().anyMatch(ACTIVE::equals);
        boolean completed = lines.stream().anyMatch(COMPLETED::equals);
        String area = lines.stream().filter(line -> line.startsWith(AREA))
                .map(line -> line.substring(AREA.length())).findFirst().orElse(null);
        return new State(active, completed, parseResumePoint(lines), true, now, area);
    }

    /** 写入口统一调用：丢弃缓存，使下一次读重新取磁盘真值。 */
    private static void invalidate(ServerLevel level) {
        if (level == null) return;
        CACHE.remove(level);
    }

    /** 仅供测试：按任意键失效缓存。 */
    static void invalidateForTest(Object key) {
        if (key != null) CACHE.remove(key);
    }

    /** 缓存统计（诊断 / 测试用）。 */
    public static String cacheStats() {
        return "checkpointCache hits=" + HITS.get() + " misses(实际读盘)=" + MISSES.get()
                + " cachedLevels=" + CACHE.size();
    }

    /** 仅供测试：清空缓存与计数。 */
    static void resetCacheForTest() {
        CACHE.clear();
        HITS.set(0L);
        MISSES.set(0L);
    }

    /** 仅供测试：当前实际读盘次数。 */
    static long diskReadCountForTest() {
        return MISSES.get();
    }

    /** 仅供测试：当前缓存命中次数。 */
    static long cacheHitCountForTest() {
        return HITS.get();
    }

    private static int parseNonNegative(String raw) {
        try {
            int parsed = Integer.parseInt(raw.trim());
            return Math.max(0, parsed);
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static List<String> lines(String state, String phaseName, int done, int total, InitialArea area) {
        List<String> out = new ArrayList<>(7);
        out.add("schema=" + SCHEMA_CURRENT);
        out.add(state);
        out.add(AREA + (area == null ? "" : area.centerChunkX + "," + area.centerChunkZ + "," + area.radiusChunks));
        if (phaseName != null && !phaseName.isBlank()) {
            out.add("phase=" + phaseName.trim().toUpperCase(Locale.ROOT));
        }
        if (done > 0 || total > 0) {
            out.add("done=" + Math.max(0, done));
            out.add("total=" + Math.max(0, total));
        }
        out.add("updatedAtSeconds=" + (System.currentTimeMillis() / 1000L));
        return out;
    }

    private static void write(ServerLevel level, List<String> lines) {
        try {
            FileStorageIO.writeStringAtomic(path(level), String.join("\n", lines) + "\n");
        } catch (IOException failure) {
            // 检查点故障记录告警，保留开局继续启动的机会。
            LOGGER.warn("写入开局道路预热检查点失败: {}", path(level), failure);
        } finally {
            // 所有写入口（begin / recordProgress / markCompleted）都经此处，
            //   因此在这里统一失效缓存即可覆盖全部写入路径 —— 不会出现
            //   「已写入但缓存仍是旧值」的不一致。写在 finally 里是刻意的：
            //   即使写失败也要失效，让下一次读重新取磁盘真值。
            invalidate(level);
        }
    }

    private static Path path(ServerLevel level) {
        return FileStoragePathResolver.categoryRoot(level, "initial-generation").resolve(FILE_NAME);
    }

    private static boolean isOverworld(ServerLevel level) {
        return level != null && Level.OVERWORLD.equals(level.dimension());
    }
}
