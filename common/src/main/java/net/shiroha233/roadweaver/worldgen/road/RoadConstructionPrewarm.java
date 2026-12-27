/* 文件职责：在后台准备近期区块施工计划及安全类初始化，取消与世界会话一起收口。 */
package net.shiroha233.roadweaver.worldgen.road;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import net.minecraft.world.level.ChunkPos;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionStationWork;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import net.shiroha233.roadweaver.pathlogic.structures.WorldgenAvoidance;
import net.shiroha233.roadweaver.pathlogic.tunnel.RoadTunnelBuilder;
import net.shiroha233.roadweaver.util.RoadFlowDiagnostics;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.util.TaskFailures;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 每个计划会话独享有界待办，预备结果仍由原计划缓存核验版本。 */
final class RoadConstructionPrewarm {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    static final int MAX_PENDING = 8;
    private final Map<ChunkPos, CompletableFuture<Void>> pending = new HashMap<>();
    private final Object classesLock = new Object();
    private final Function<Supplier<Void>, CompletableFuture<Void>> submit;
    private volatile boolean closed;
    private boolean classesReady;

    RoadConstructionPrewarm() {
        this(action -> ThreadPoolManager.supplyAsync(ThreadPoolManager.TaskRole.POSTPROCESS, action));
    }

    RoadConstructionPrewarm(Function<Supplier<Void>, CompletableFuture<Void>> submit) {
        this.submit = submit;
    }

    synchronized boolean pending(ChunkPos chunk) { return pending.containsKey(chunk); }

    /** 整网键来自无序集合。只挑出生点附近的少量计划，远处仍随区块加载准备。 */
    static List<Long> nearest(Collection<Long> keys, ChunkPos spawn) {
        var order = Comparator.comparingLong((Long key) -> {
            long dx = (long) ChunkPos.getX(key) - spawn.x;
            long dz = (long) ChunkPos.getZ(key) - spawn.z;
            return dx * dx + dz * dz;
        }).thenComparingLong(Long::longValue);
        var best = new PriorityQueue<Long>(MAX_PENDING, order.reversed());
        for (Long key : keys) {
            if (best.size() == MAX_PENDING && order.compare(key, best.element()) >= 0) continue;
            if (best.contains(key)) continue;
            if (best.size() == MAX_PENDING) best.remove();
            best.add(key);
        }
        var result = new ArrayList<>(best);
        result.sort(order);
        return result;
    }

    /** 空区块键只用于开局类初始化，其余请求按区块去重，前台不等待后台任务。 */
    void request(ChunkPos chunk, BooleanSupplier current, Runnable action) {
        boolean trace = RoadFlowDiagnostics.enabled();
        long requestedAt = trace ? System.nanoTime() : 0L;
        String scope = chunk == null ? "construction-classes" : chunk.x + "," + chunk.z;
        var ticket = new CompletableFuture<Void>();
        synchronized (this) {
            if (closed || pending.containsKey(chunk) || pending.size() >= MAX_PENDING) {
                if (trace) {
                    String reason = closed ? "session_closed"
                            : pending.containsKey(chunk) ? "already_pending" : "capacity_reached";
                    RoadFlowDiagnostics.log("construction.prewarm.request", scope,
                            "result=not_queued reason=" + reason + " pending=" + pending.size());
                }
                return;
            }
            pending.put(chunk, ticket);
        }
        if (trace) {
            RoadFlowDiagnostics.log("construction.prewarm.request", scope,
                    "result=queued pending=" + pending.size());
        }
        try {
            var job = submit.apply(() -> {
                if (ticket.isCancelled() || !current.getAsBoolean()) {
                    if (trace) {
                        RoadFlowDiagnostics.log("construction.prewarm.run", scope,
                                "result=skipped reason=" + (ticket.isCancelled() ? "cancelled" : "stale_session")
                                        + " queue_wait_us=" + (System.nanoTime() - requestedAt) / 1_000L);
                    }
                    return null;
                }
                long startedAt = System.nanoTime();
                try {
                    TaskFailures.throwIfInterrupted();
                    action.run();
                    if (trace) {
                        RoadFlowDiagnostics.log("construction.prewarm.run", scope,
                                "result=completed queue_wait_us=" + (startedAt - requestedAt) / 1_000L
                                        + " work_us=" + (System.nanoTime() - startedAt) / 1_000L);
                    }
                    return null;
                } catch (RuntimeException | Error failure) {
                    if (trace) {
                        RoadFlowDiagnostics.log("construction.prewarm.run", scope,
                                "result=failed type=" + failure.getClass().getSimpleName()
                                        + " queue_wait_us=" + (startedAt - requestedAt) / 1_000L
                                        + " work_us=" + (System.nanoTime() - startedAt) / 1_000L);
                    }
                    throw failure;
                }
            });
            ticket.whenComplete((value, failure) -> {
                if (ticket.isCancelled()) job.cancel(true);
            });
            job.whenComplete((value, failure) -> {
                synchronized (this) { pending.remove(chunk, ticket); }
                if (failure == null) ticket.complete(null);
                else {
                    ticket.completeExceptionally(failure);
                    if (trace) {
                        RoadFlowDiagnostics.log("construction.prewarm.complete", scope,
                                "result=failed type=" + failure.getClass().getSimpleName()
                                        + " total_us=" + (System.nanoTime() - requestedAt) / 1_000L);
                    }
                    if (!job.isCancelled()) LOGGER.debug("【施工预备未完成，保留后续重试】 chunk={}", chunk, failure);
                }
            });
        } catch (RuntimeException | Error failure) {
            synchronized (this) { pending.remove(chunk, ticket); }
            ticket.completeExceptionally(failure);
            if (trace) {
                RoadFlowDiagnostics.log("construction.prewarm.request", scope,
                        "result=submit_failed type=" + failure.getClass().getSimpleName()
                                + " total_us=" + (System.nanoTime() - requestedAt) / 1_000L);
            }
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            LOGGER.debug("【施工预备暂未入队，保留后续重试】 chunk={}", chunk, failure);
        }
    }

    /** 这些施工类仅初始化日志、常量、票类型和空缓存，不执行采样或世界访问。 */
    void prepareClasses() {
        // 类加载可触发 Fabric 类型转换，不能占用前台查询待办的短锁。
        synchronized (classesLock) {
            if (classesReady || closed) return;
            var roots = List.of(RoadChunkConstruction.class, RoadSliceConstruction.class, PathFeature.LoadedReplay.class,
                    RoadConstructionSafety.class, RoadTunnelBuilder.class,
                    StructureAvoidanceService.class, WorldgenAvoidance.class);
            var visited = new HashSet<Class<?>>();
            for (var root : roots) resolve(root, visited);
            for (var type : ConstructionStationWork.prewarmTypes()) resolve(type, visited);
            classesReady = true;
        }
    }

    static void resolve(Class<?> type, java.util.Set<Class<?>> visited) {
        TaskFailures.throwIfInterrupted();
        if (!visited.add(type)) return;
        // 反射读取签名不会执行静态初始化，首站仍会承担票类型与缓存类的首次转换。
        try { Class.forName(type.getName(), true, type.getClassLoader()); }
        catch (ClassNotFoundException failure) { throw new IllegalStateException("已解析的施工类型无法初始化", failure); }
        type.getDeclaredMethods();
        type.getDeclaredConstructors();
        for (var nested : type.getDeclaredClasses()) resolve(nested, visited);
    }

    void close() {
        List<CompletableFuture<Void>> stopping;
        synchronized (this) {
            closed = true;
            stopping = List.copyOf(pending.values());
            pending.clear();
        }
        stopping.forEach(job -> job.cancel(true));
    }
}
