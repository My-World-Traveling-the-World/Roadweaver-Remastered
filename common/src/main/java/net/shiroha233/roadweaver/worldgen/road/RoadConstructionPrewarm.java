/* 文件职责：在后台准备近期区块施工计划及安全类初始化，取消与世界会话一起收口。 */
package net.shiroha233.roadweaver.worldgen.road;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import net.minecraft.world.level.ChunkPos;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionStationWork;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver;
import net.shiroha233.roadweaver.pathlogic.construction.WorldConstructionStationAccess;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import net.shiroha233.roadweaver.pathlogic.structures.WorldgenAvoidance;
import net.shiroha233.roadweaver.pathlogic.tunnel.RoadTunnelBuilder;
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

    /** 空区块键只用于开局类初始化，其余请求按区块去重，前台不等待后台任务。 */
    void request(ChunkPos chunk, BooleanSupplier current, Runnable action) {
        var ticket = new CompletableFuture<Void>();
        synchronized (this) {
            if (closed || pending.containsKey(chunk) || pending.size() >= MAX_PENDING) return;
            pending.put(chunk, ticket);
        }
        try {
            var job = submit.apply(() -> {
                if (ticket.isCancelled() || !current.getAsBoolean()) return null;
                TaskFailures.throwIfInterrupted();
                action.run();
                return null;
            });
            ticket.whenComplete((value, failure) -> {
                if (ticket.isCancelled()) job.cancel(true);
            });
            job.whenComplete((value, failure) -> {
                synchronized (this) { pending.remove(chunk, ticket); }
                if (failure == null) ticket.complete(null);
                else {
                    ticket.completeExceptionally(failure);
                    if (!job.isCancelled()) LOGGER.debug("【施工预备未完成，保留后续重试】 chunk={}", chunk, failure);
                }
            });
        } catch (RuntimeException | Error failure) {
            synchronized (this) { pending.remove(chunk, ticket); }
            ticket.completeExceptionally(failure);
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
                    ConstructionStationWork.class, WorldConstructionStationAccess.class, SegmentPaver.class,
                    RoadConstructionSafety.class, RoadTunnelBuilder.class,
                    StructureAvoidanceService.class, WorldgenAvoidance.class);
            var visited = new HashSet<Class<?>>();
            for (var root : roots) resolve(root, visited);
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
