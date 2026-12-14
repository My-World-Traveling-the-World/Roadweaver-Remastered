/* 文件职责：用有界并行校验道路派生分片，分开不一致、解析损坏和临时读失败。 */
package net.shiroha233.roadweaver.persistence.chunk;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** 验证只读磁盘；统计戳不能证明内容相等，任何修复必须等完整聚合根和验证结果就绪。 */
final class RoadShardVerifier {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private final Path root;
    RoadShardVerifier(Path root) { this.root = root; }

    record Result(boolean readFailure, int checked, int mismatches, int malformed,
                  int ioFailures, List<Path> unexpected, List<Path> corrupt, List<Long> rebuild) {
        boolean matches() {
            return !readFailure && mismatches == 0 && malformed == 0 && unexpected.isEmpty();
        }
    }

    Result verify(RoadSnapshot snapshot) {
        return verify(snapshot.chunkReferences());
    }

    Result verify(Map<Long, long[]> expected) {
        if (Thread.currentThread().isInterrupted()) return new Result(true, 0, 0, 0, 1, List.of(), List.of(), List.of());
        Path directory = root.resolve("chunks");
        List<Path> files;
        try (var stream = Files.list(directory)) {
            // 不按isRegularFile静默滤掉读不到的路径；合法分片名若变成目录也必须报告IO失败。
            files = stream.filter(p -> RoadChunkKey.parseFileName(p.getFileName().toString()) != null).toList();
        } catch (NoSuchFileException absent) {
            return new Result(false, 0, expected.size(), 0, 0, List.of(), List.of(), List.copyOf(expected.keySet()));
        } catch (IOException | DirectoryIteratorException failure) {
            LOGGER.warn("【道路分片目录读取失败，禁止修复和道路写入】 directory={}", directory, failure);
            return new Result(true, 0, 0, 0, 1, List.of(), List.of(), List.of());
        }
        Set<Long> seen = ConcurrentHashMap.newKeySet();
        // 每个标准文件只验证一次，缺失键与文件键互斥。修复只遍历一次，无需再建坐标哈希表。
        var rebuild = new ConcurrentLinkedQueue<Long>();
        var unexpected = new ConcurrentLinkedQueue<Path>();
        var corrupt = new ConcurrentLinkedQueue<Path>();
        var cursor = new AtomicInteger();
        var checked = new AtomicInteger();
        var mismatches = new AtomicInteger();
        var malformed = new AtomicInteger();
        var ioFailures = new AtomicInteger();
        int workers = Math.min(files.size(), Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors()-1)));
        long start = System.nanoTime();
        if (workers > 0) {
            // 每个worker循环认领文件；仅保留至多8个任务/Future，不按数万分片创建同量级任务图。
            var pool = Executors.newFixedThreadPool(workers, task -> {
                var thread = new Thread(task, "RW-ShardVerify"); thread.setDaemon(true); return thread;
            });
            boolean interrupted = false;
            try {
                var tasks = new ArrayList<Callable<Void>>(workers);
                for (int worker=0;worker<workers;worker++) tasks.add(() -> {
                    int index;
                    while (!Thread.currentThread().isInterrupted() && (index=cursor.getAndIncrement())<files.size()) {
                        Path file = files.get(index);
                        String name = file.getFileName().toString();
                        RoadChunkKey key = RoadChunkKey.parseFileName(name);
                        long packed = key.packed();
                        long[] references = expected.get(packed);
                        // 同坐标别名会被清理，只有标准文件能证明该区块已有分片。
                        boolean canonical = references != null && name.equals(key.fileName());
                        if (canonical) seen.add(packed);
                        else unexpected.add(file);
                        try {
                            if (!RoadShardDocumentReader.matches(file, key, references)) {
                                if (canonical) rebuild.add(packed);
                                if (mismatches.incrementAndGet() <= 8) {
                                    LOGGER.warn("【道路分片字段或有序引用不一致】 file={} expectedReferences={}",
                                            file, references == null ? 0 : references.length);
                                }
                            }
                        } catch (com.google.gson.stream.MalformedJsonException | java.io.EOFException
                                 | IllegalStateException | NumberFormatException failure) {
                            if (canonical) rebuild.add(packed);
                            corrupt.add(file);
                            if (malformed.incrementAndGet() <= 8) LOGGER.warn("【道路分片解析损坏，完整验证后才隔离修复】 file={}", file, failure);
                        } catch (IOException failure) {
                            if (ioFailures.incrementAndGet() <= 8) LOGGER.warn("【道路分片读取失败，不按损坏隔离】 file={}", file, failure);
                        }
                        checked.incrementAndGet();
                    }
                    return null;
                });
                for (var future:pool.invokeAll(tasks)) {
                    try { future.get(); }
                    catch (ExecutionException failure) {
                        ioFailures.incrementAndGet();
                        LOGGER.warn("【道路分片验证任务异常，禁止写入并等待重开恢复】",failure.getCause());
                    }
                }
            } catch (InterruptedException failure) {
                interrupted=true;ioFailures.incrementAndGet();
            } finally {
                pool.shutdownNow();
                // 工作者只读；最多等5秒释放文件句柄，超时/取消一律只读降级，不能因存储阻塞无限等停服。
                long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
                boolean terminated=pool.isTerminated();
                while (!terminated && System.nanoTime()<deadline) {
                    try { terminated=pool.awaitTermination(Math.max(1,deadline-System.nanoTime()),TimeUnit.NANOSECONDS); }
                    catch (InterruptedException failure) { interrupted=true;ioFailures.incrementAndGet(); }
                }
                if (!terminated) ioFailures.incrementAndGet();
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
        int missing = 0;
        for (long key : expected.keySet()) {
            if (!seen.contains(key)) {
                rebuild.add(key);
                missing++;
            }
        }
        int bad=mismatches.get()+missing;
        boolean readFailure=ioFailures.get()>0 || checked.get()!=files.size();
        var result = new Result(readFailure, checked.get(), bad, malformed.get(), ioFailures.get(),
                List.copyOf(unexpected), List.copyOf(corrupt), List.copyOf(rebuild));
        LOGGER.info("【道路分片内容验证完成】 [SHARD-VERIFY] files={} checked={} mismatches={} malformed={} ioFailures={} workers={} elapsedMs={} matches={}",
                files.size(),checked.get(),bad,malformed.get(),ioFailures.get(),workers,(System.nanoTime()-start)/1_000_000L,result.matches());
        return result;
    }

    // 字段名与schema保持原样；只从RoadChunkStore迁出伴随类型供现有写入器使用。
    static final class ChunkDocument {
        String schema;
        int version;
        long generation;
        int chunkX;
        int chunkZ;
        List<Long> roads = new ArrayList<>();
    }
}
