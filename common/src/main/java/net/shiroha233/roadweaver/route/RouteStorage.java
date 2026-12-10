/* 文件职责：手绘路线的落盘存储。 */
package net.shiroha233.roadweaver.route;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.mojang.serialization.Codec;
import com.mojang.serialization.JsonOps;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.persistence.files.FileStoragePathResolver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 按世界和维度保存手绘路线，文件位于routes分类目录的routes.json。
 * 写入先取得不可变快照，再通过单一队列保存、备份和原子替换。
 * 读取先等待此前提交的写入，解析不完整时保留已读路线并禁止覆盖原文件。
 */
public final class RouteStorage {

    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver/route-storage");

    private static final String CATEGORY = "routes";
    private static final String FILE_NAME = "routes.json";
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private RouteStorage() {
    }

    private static Path fileFor(ServerLevel level) {
        return FileStoragePathResolver.categoryRoot(level, CATEGORY).resolve(FILE_NAME);
    }

    // ───────────────────────── 读 ─────────────────────────

    /**
     * 读取该维度全部路线。顶层JSON损坏时隔离原文件，读取失败或列表不完整时禁止覆盖。
     * 单条解析失败可保留其余可读路线，重新完整载入后恢复写入。
     */
    public static Map<UUID, PlayerRoute> loadAll(ServerLevel level) {
        if (level == null) {
            return Map.of();
        }
        Path path = fileFor(level);
        var access = writeLock(level);
        // 写线程只持有文件快照；读前排空此前提交，重进存档不会读到旧版本。
        flushQueuedWrites();
        synchronized (access) {
            return loadFromFile(path, access);
        }
    }

    static final class FileAccess {
        boolean readFailed;
    }

    static Map<UUID, PlayerRoute> loadFromFile(Path path, FileAccess access) {
        Map<UUID, PlayerRoute> out = new LinkedHashMap<>();
        String text;
        try {
            text = Files.readString(path, StandardCharsets.UTF_8);
        } catch (java.nio.charset.CharacterCodingException malformed) {
            access.readFailed = !quarantineCorrupt(path);
            return out;
        } catch (java.nio.file.NoSuchFileException absent) {
            // 首次新建可写；已读失败的文件须看到完整内容才能解除只读。
            return out;
        } catch (IOException e) {
            access.readFailed = true;
            LOGGER.warn("读取手绘路线失败，重新载入成功前暂停覆盖此存档的路线: {}", path, e);
            return out;
        }
        // 顶层解析单独 catch：只有「整个文件坏了」才需要隔离
        JsonElement root;
        try {
            root = JsonParser.parseString(text);
        } catch (RuntimeException e) {
            LOGGER.error("手绘路线文件损坏，已隔离原文件以避免被空表覆盖: {}", path, e);
            access.readFailed = !quarantineCorrupt(path);
            return out;
        }
        try {
            access.readFailed = false;
            List<PlayerRoute> routes = decodeList(root, access);
            for (PlayerRoute r : routes) {
                if (r != null && r.id() != null) {
                    out.put(r.id(), r);
                }
            }
        } catch (RuntimeException e) {
            access.readFailed = true;
            LOGGER.warn("无法完整读取手绘路线列表，暂停覆盖原文件: {}", path, e);
        }
        return out;
    }

    /** 隔离损坏的路线文件，失败时保留原件并由调用方维持只读状态。 */
    private static boolean quarantineCorrupt(Path path) {
        try {
            Path quarantine = path.resolveSibling(path.getFileName()
                    + ".corrupt-" + System.currentTimeMillis());
            Files.move(path, quarantine,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            LOGGER.error("已把损坏的手绘路线文件保留为 {}（原文件内容未丢失，可人工抢救）",
                    quarantine);
            return true;
        } catch (IOException e) {
            LOGGER.warn("隔离损坏的手绘路线文件失败（将保持原样）: {}", path, e);
            return false;
        }
    }

    /** 单条存档路线的控制点上限，限制后续平滑与施工展开规模。 */
    private static final int MAX_POINTS_PER_ROUTE = 4096;

    private static List<PlayerRoute> decodeList(JsonElement root, FileAccess access) {
        // 期望格式：{"routes":[...]}；也兼容「直接就是数组」
        JsonElement array = root;
        if (root != null && root.isJsonObject() && root.getAsJsonObject().has("routes")) {
            array = root.getAsJsonObject().get("routes");
        }
        if (array == null || !array.isJsonArray()) {
            throw new IllegalArgumentException("手绘路线缺少 routes 数组");
        }
        List<PlayerRoute> result = new ArrayList<>();
        Codec<PlayerRoute> codec = PlayerRoute.CODEC;
        for (JsonElement e : array.getAsJsonArray()) {
            codec.parse(JsonOps.INSTANCE, e)
                    .resultOrPartial(err -> {
                        access.readFailed = true;
                        LOGGER.warn("手绘路线解析不完整，保留原存档: {}", err);
                    })
                    .ifPresent(r -> {
                        // 超大路线视为未完整读取，保留原文件供后续处理。
                        if (r != null && r.pointCount() > MAX_POINTS_PER_ROUTE) {
                            access.readFailed = true;
                            LOGGER.warn("跳过一条点数异常巨大的路线 id={} points={}（上限 {}）",
                                    r.id(), r.pointCount(), MAX_POINTS_PER_ROUTE);
                            return;
                        }
                        result.add(r);
                    });
        }
        return result;
    }

    // ───────────────────────── 写 ─────────────────────────

    /** 提交完整路线快照并等待真实写盘结果，客户端编辑使用异步保存入口。 */
    public static boolean saveAll(ServerLevel level, Map<UUID, PlayerRoute> routes) {
        if (level == null || routes == null) {
            return false;
        }
        Path path = fileFor(level);
        // 后台写入只持有本次快照，后续编辑另行提交。
        java.util.List<PlayerRoute> snapshot;
        try {
            snapshot = java.util.List.copyOf(routes.values());
        } catch (RuntimeException e) {
            LOGGER.warn("读取路线快照失败，跳过本次保存", e);
            return false;
        }

        return enqueueSnapshot(path, snapshot, writeLock(level)).join();
    }

    /** 单一文件写队列在空闲后释放线程，任务只持有文件路径和不可变路线副本。 */
    private static final java.util.concurrent.ExecutorService WRITER = new java.util.concurrent.ThreadPoolExecutor(
            0, 1, 10L, java.util.concurrent.TimeUnit.SECONDS, new java.util.concurrent.LinkedBlockingQueue<>(),
            task -> {
                var thread = new Thread(task, "RW-RouteWriter");
                thread.setDaemon(true);
                return thread;
            });

    /** 同一会话按提交顺序写入，返回值只代表该份快照的真实持久化结果。 */
    public static java.util.concurrent.CompletableFuture<Boolean> saveAllAsync(
            ServerLevel level, Map<UUID, PlayerRoute> routes) {
        if (level == null || routes == null) return java.util.concurrent.CompletableFuture.completedFuture(false);
        try {
            return enqueueSnapshot(fileFor(level), List.copyOf(routes.values()), writeLock(level));
        } catch (RuntimeException failure) {
            net.shiroha233.roadweaver.util.TaskFailures.rethrowIfCancelledOrFatal(failure);
            return java.util.concurrent.CompletableFuture.failedFuture(failure);
        }
    }

    /** 同一路径跨世界重进仍按提交顺序保存，前一次失败不阻断后续重试。 */
    static java.util.concurrent.CompletableFuture<Boolean> enqueueSnapshot(
            Path path, List<PlayerRoute> snapshot, FileAccess access) {
        return java.util.concurrent.CompletableFuture.supplyAsync(() -> saveSnapshot(path, snapshot, access), WRITER);
    }

    /** 离开世界和停服时等待此前提交的路线快照全部写完。 */
    public static void flushQueuedWrites() {
        java.util.concurrent.CompletableFuture.runAsync(() -> {}, WRITER).join();
    }

    private static boolean saveSnapshot(Path path, List<PlayerRoute> snapshot, FileAccess access) {
        // 文件队列串行写入，维度锁同时隔离读取和只读状态更新。
        synchronized (access) {
            if (access.readFailed) return false;
            try {
                Files.createDirectories(path.getParent());

                var arr = new com.google.gson.JsonArray();
                Codec<PlayerRoute> codec = PlayerRoute.CODEC;
                for (PlayerRoute r : snapshot) {
                    // 全量替换只有在每条都成功编码后才安全，跳过一条会永久丢失它。
                    arr.add(codec.encodeStart(JsonOps.INSTANCE, r).getOrThrow(IllegalArgumentException::new));
                }
                var root = new com.google.gson.JsonObject();
                root.add("routes", arr);
                root.addProperty("version", 1);

                // 替换前备份旧文件，保持备份与新快照的版本次序。
                backupPrevious(path);
                writeAtomic(path, GSON.toJson(root));
                return true;
            } catch (IOException | RuntimeException e) {
                net.shiroha233.roadweaver.util.TaskFailures.rethrowIfCancelledOrFatal(e);
                LOGGER.error("保存手绘路线失败: {}", path, e);
                return false;
            }
        }
    }

    /** 按世界保存读写互斥和只读降级状态，弱键避免会话结束后保留世界。 */
    private static final Map<ServerLevel, FileAccess> WRITE_LOCKS =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    private static FileAccess writeLock(ServerLevel level) {
        return WRITE_LOCKS.computeIfAbsent(level, k -> new FileAccess());
    }

    /** 原子替换前备份上一版文件，备份失败记录日志后继续本次保存。 */
    private static void backupPrevious(Path path) {
        try {
            if (!Files.exists(path)) {
                return;
            }
            Path backup = path.resolveSibling(path.getFileName() + ".bak");
            Files.copy(path, backup,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException e) {
            LOGGER.warn("备份上一版手绘路线失败（不影响本次保存）: {}", path, e);
        }
    }

    /**
     * 原子写入：先写同目录下的 .tmp，再 move 覆盖目标。
     *
     * <p>直接往目标文件写的话，写到一半崩溃会留下半个 JSON —— 那样**所有路线全丢**。
     * 用临时文件 + 原子 rename 可以保证「要么是旧的完整内容、要么是新的完整内容」。</p>
     *
     * <p>tmp 名字带唯一后缀（调用方已用 per-level 锁串行，这里是双重保险：
     * 万一将来有人在锁外调用，也不会两个线程写同一个文件）。</p>
     */
    private static void writeAtomic(Path target, String content) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName() + "."
                + Long.toHexString(System.nanoTime()) + ".tmp");
        try {
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, target,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                // 某些文件系统不支持原子 move，退回普通覆盖（仍是先写 tmp 再覆盖）
                Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            // move 成功后 tmp 已不存在；失败时清掉，避免目录里堆垃圾
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // 清理失败不影响主流程
            }
        }
    }
}
