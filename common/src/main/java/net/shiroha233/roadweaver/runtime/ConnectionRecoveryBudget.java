/* 文件职责：同一连接跨候选、局修精度和后台批次共享恢复耗时，排队期间不计时。 */
package net.shiroha233.roadweaver.runtime;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import org.slf4j.LoggerFactory;

/** 每条连接的粗选和精修各结算一次额度，同阶段换口、反向和降步长都沿用余额。 */
public final class ConnectionRecoveryBudget implements AutoCloseable {
    private static final LongSupplier BACKGROUND_CLOCK = RuntimeLoadPolicy::backgroundTimeNanos;

    public static final class Ledger {
        private final ConcurrentHashMap<PlannedPathKey, Account> coarse = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<PlannedPathKey, Account> fine = new ConcurrentHashMap<>();
        private final long limitNanos;
        private final long regenerationReserve;
        private final LongSupplier clock;

        public Ledger() { this(configuredNanos(), BACKGROUND_CLOCK); }

        Ledger(long limitNanos, LongSupplier clock) {
            this.limitNanos = limitNanos;
            this.regenerationReserve = limitNanos / 8;
            this.clock = clock;
        }

        public ConnectionRecoveryBudget open(StructureConnection connection) {
            return open(connection, fine, "fine", 0L);
        }

        /** 首轮留四分之一给收齐原稿后的局修。额度以同一连接的总额为基准，换稿不能重领。 */
        public ConnectionRecoveryBudget openOriginal(StructureConnection connection) {
            return open(connection, fine, "fine stage=original", limitNanos / 4);
        }

        /** 圆窗拼接最多动用预留额的一半，另一半留给重算稿按实际路幅求坡。 */
        public ConnectionRecoveryBudget openLocalWindow(StructureConnection connection) {
            return open(connection, fine, "fine stage=local_window", regenerationReserve);
        }

        public boolean hasLocalWindowTime(StructureConnection connection) {
            var account = fine.get(PlannedPathKey.of(connection));
            long remaining = account == null ? limitNanos : account.remaining.get();
            return remaining > regenerationReserve;
        }

        public ConnectionRecoveryBudget openCoarse(StructureConnection connection) {
            return open(connection, coarse, "coarse", 0L);
        }

        private ConnectionRecoveryBudget open(StructureConnection connection,
                ConcurrentHashMap<PlannedPathKey, Account> balances, String phase, long reserved) {
            if (CURRENT.get() != null) return null;
            var key = PlannedPathKey.of(connection);
            return new ConnectionRecoveryBudget(balances.computeIfAbsent(key, ignored -> new Account(limitNanos)),
                    clock, key + " phase=" + phase, reserved);
        }

        public boolean exhausted(StructureConnection connection) {
            var account = fine.get(PlannedPathKey.of(connection));
            return account != null && account.remaining.get() == 0;
        }
    }

    private static final class Account {
        private final AtomicLong remaining;
        private Account(long limit) { remaining = new AtomicLong(limit); }
    }

    private static final ThreadLocal<ConnectionRecoveryBudget> CURRENT = new ThreadLocal<>();
    private final Account account;
    private final LongSupplier clock;
    private final String connection;
    private final ConnectionRecoveryBudget parent;
    private final long reserved;
    private final long profileReserve;
    private long started;
    private long deadline = Long.MAX_VALUE;
    private volatile boolean closed;

    private ConnectionRecoveryBudget(Account account, LongSupplier clock, String connection, long reserved) {
        this.account = account;
        this.clock = clock;
        this.connection = connection;
        this.parent = CURRENT.get();
        this.reserved = reserved;
        this.profileReserve = reserved + available() / 2;
        CURRENT.set(this);
    }

    /** 普通生成和直接调用也共享同一次调用内的全部粗稿候选。 */
    public static ConnectionRecoveryBudget begin() {
        return CURRENT.get() == null
                ? new ConnectionRecoveryBudget(new Account(configuredNanos()), BACKGROUND_CLOCK, "standalone", 0L) : null;
    }

    /** 稀疏线和施工中心线的前置绕行共用半份余额。正式纵坡只接过实耗后的余额。 */
    public static ConnectionRecoveryBudget geometry() {
        var scope = CURRENT.get();
        if (scope == null || scope.parent != null) return null;
        synchronized (scope) {
            // 换稿或嵌套恢复已经开始计时，继续遵守先前的截止时间。
            if (scope.closed || scope.deadline != Long.MAX_VALUE) return null;
            return new ConnectionRecoveryBudget(scope.account, scope.clock,
                    scope.connection + " part=geometry", scope.profileReserve);
        }
    }

    private long available() {
        return Math.max(0L, account.remaining.get() - reserved);
    }

    private static long configuredNanos() {
        return Math.clamp(ConfigService.routeSettings().planning().gradeRepairWindowBudgetMillis(), 1_000L, 600_000L) * 1_000_000L;
    }

    /** 第一次执行恢复才启动本轮计时，下一波仅取得尚未消耗的余额。 */
    public static long deadlineNanos() {
        var scope = CURRENT.get();
        if (scope == null) return Long.MAX_VALUE;
        long limit = scope.deadline();
        return scope.clock == BACKGROUND_CLOCK ? RuntimeLoadPolicy.wallDeadlineNanos(limit) : limit;
    }

    private synchronized long deadline() {
        if (closed) return clock.getAsLong();
        if (deadline == Long.MAX_VALUE) {
            started = clock.getAsLong();
            deadline = started + available();
        }
        return deadline;
    }

    /** 等待其他连接的粗瓦片时，仅遵守已启动的截止时间，避免等瓦片先扣掉整条路的恢复额度。 */
    public static long tileWaitNanos() {
        var scope = CURRENT.get();
        if (scope == null) return Long.MAX_VALUE;
        synchronized (scope) {
            if (scope.closed || scope.available() == 0L) return 0L;
            return scope.deadline == Long.MAX_VALUE ? Long.MAX_VALUE
                    : Math.max(0L, scope.deadline - scope.clock.getAsLong());
        }
    }

    public static boolean hasTime() {
        return remainingNanos() > 0L;
    }

    /** 当前连接恢复阶段剩余的可运行时间；未进入连接预算时返回无上限。 */
    public static long remainingNanos() {
        var scope = CURRENT.get();
        if (scope == null) return Long.MAX_VALUE;
        if (scope.closed) return 0L;
        return Math.max(0L, scope.deadline() - scope.clock.getAsLong());
    }

    /** 子任务共享父任务的截止时间，只有父作用域结算一次可运行时间，退出时还原工作线程原上下文。 */
    public static <T> Supplier<T> propagate(Supplier<T> work) {
        var captured = CURRENT.get();
        if (captured == null) return work;
        return () -> {
            var previous = CURRENT.get();
            CURRENT.set(captured);
            try {
                if (captured.closed) throw new CancellationException("所属连接恢复任务已结束");
                return work.get();
            } finally {
                if (previous == null) CURRENT.remove();
                else CURRENT.set(previous);
            }
        };
    }

    /** 粗搜池的 Callable 保留受检异常，也继承同一连接的恢复作用域。 */
    public static <T> java.util.concurrent.Callable<T> propagateChecked(java.util.concurrent.Callable<T> work) {
        var captured = CURRENT.get();
        if (captured == null) return work;
        return () -> {
            var previous = CURRENT.get();
            CURRENT.set(captured);
            try {
                if (captured.closed) throw new CancellationException("所属连接恢复任务已结束");
                return work.call();
            } finally {
                if (previous == null) CURRENT.remove();
                else CURRENT.set(previous);
            }
        };
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        if (parent == null) CURRENT.remove();
        else CURRENT.set(parent);
        if (deadline == Long.MAX_VALUE) return;
        long elapsed = Math.max(0L, clock.getAsLong() - started);
        // 截止后的必需验收和收尾仍计入实耗，不能挤占下一阶段尚未启动的恢复时间。
        long spent = Math.min(elapsed, deadline - started);
        long remaining = account.remaining.updateAndGet(balance ->
                balance <= reserved ? balance : Math.max(reserved, balance - spent));
        LoggerFactory.getLogger("roadweaver").info(
                "【连接恢复预算结算】 [ROAD-CONNECTION-BUDGET] connection={} activeMs={} remainingMs={} result={} chargedMs={} reservedMs={}",
                connection, elapsed / 1_000_000L, remaining / 1_000_000L, remaining == 0 ? "exhausted" : "available",
                spent / 1_000_000L, reserved / 1_000_000L);
    }
}
