/* 文件职责：手绘路线的施工优先级。 */
package net.shiroha233.roadweaver.route;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.server.level.ServerLevel;

/** 按世界记录手绘活动连接、优先计时及告警状态，供调度器判断当前暂停豁免。 */
public final class PlayerRoutePriority {

    private PlayerRoutePriority() {
    }

    /** 各世界的活动连接数，排队和正在生成的连接均计入。 */
    private static final java.util.Map<ServerLevel, AtomicInteger> ACTIVE =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /** 当前世界是否有待完成的手绘连接。 */
    public static boolean isActive(ServerLevel level) {
        if (level == null) {
            return false;
        }
        AtomicInteger n = ACTIVE.get(level);
        return n != null && n.get() > 0;
    }

    /** 返回当前世界的手绘活动连接数。 */
    public static int activeCount(ServerLevel level) {
        if (level == null) {
            return 0;
        }
        AtomicInteger n = ACTIVE.get(level);
        return n == null ? 0 : n.get();
    }

    /** 由RoadTaskExecutor每次调度刷新，活动数归零时移除该世界记录。 */
    public static void setActiveCount(ServerLevel level, int count) {
        if (level == null) {
            return;
        }
        if (count <= 0) {
            ACTIVE.remove(level);
            return;
        }
        ACTIVE.computeIfAbsent(level, k -> new AtomicInteger()).set(count);
    }

    /** 清除该世界的活动计数，完整计时及告警清理使用clearRuntimeFor。 */
    public static void onWorldLeave(ServerLevel level) {
        if (level == null) {
            return;
        }
        ACTIVE.remove(level);
    }

    public static void clearAll() {
        ACTIVE.clear();
        STARTED_AT.clear();
        LAST_LONG_WARN.clear();
        HARD_LIMIT_WARNED.clear();
    }

    /** 优先阶段首次开始的墙钟时间，活动连接归零后由调度器结束本轮计时。 */
    private static final java.util.Map<ServerLevel, Long> STARTED_AT =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /** 首次进入优先阶段时记录时间并输出当前配置时限。 */
    public static void notePriorityStart(ServerLevel level, UUID routeId, int connections) {
        if (level == null) {
            return;
        }
        Long prev = STARTED_AT.putIfAbsent(level, System.currentTimeMillis());
        if (prev == null) {
            org.slf4j.LoggerFactory.getLogger("roadweaver/route-build").info(
                    "手绘路线优先模式开始 route={} connections={} 上限={}分钟（0为不限）",
                    routeId, connections, hardLimitMsFromConfig() / 60_000L);
        }
    }

    /** 结束本轮计时并返回持续毫秒数，未开始时返回负一。 */
    public static long notePriorityEnd(ServerLevel level, UUID routeId) {
        if (level == null) {
            return -1L;
        }
        Long started = STARTED_AT.remove(level);
        if (started == null) {
            return -1L;
        }
        long elapsed = System.currentTimeMillis() - started;
        org.slf4j.LoggerFactory.getLogger("roadweaver/route-build").info(
                "手绘路线优先模式结束：route={} 持续 {} ms", routeId, elapsed);
        return elapsed;
    }

    /** 持续两分钟后可报告长时状态，后续告警间隔至少一分钟。 */
    private static final long LONG_RUN_WARN_MS = 120_000L;
    private static final long LONG_RUN_LOG_INTERVAL_MS = 60_000L;

    private static final java.util.Map<ServerLevel, Long> LAST_LONG_WARN =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /** 按当前配置判断是否超时。零值持续到活动连接结算，超时由调度器恢复普通预算。 */
    public static boolean isOverHardLimit(ServerLevel level) {
        if (level == null) {
            return false;
        }
        Long started = STARTED_AT.get(level);
        if (started == null) {
            return false;
        }
        long limitMs = hardLimitMsFromConfig();
        if (limitMs <= 0) {
            return false;   // 0 = 不限
        }
        return System.currentTimeMillis() - started > limitMs;
    }

    /** 将配置分钟数转换为毫秒，零值表示不限时。 */
    private static long hardLimitMsFromConfig() {
        int minutes = net.shiroha233.roadweaver.config.ConfigService.get().performance().playerRoutePriorityHardLimitMinutes();
        return (long) minutes * 60_000L;
    }

    /** 返回本轮持续毫秒数，尚未进入优先阶段时返回负一。 */
    public static long elapsedMs(ServerLevel level) {
        if (level == null) {
            return -1L;
        }
        Long started = STARTED_AT.get(level);
        return started == null ? -1L : System.currentTimeMillis() - started;
    }

    /** 长时状态达到阈值且通过告警节流时记录，返回本次是否输出。 */
    public static boolean warnIfLongRunning(ServerLevel level, int connections) {
        if (level == null) {
            return false;
        }
        Long started = STARTED_AT.get(level);
        if (started == null) {
            return false;
        }
        long elapsed = System.currentTimeMillis() - started;
        if (elapsed < LONG_RUN_WARN_MS) {
            return false;
        }
        long now = System.currentTimeMillis();
        Long last = LAST_LONG_WARN.get(level);
        if (last != null && now - last < LONG_RUN_LOG_INTERVAL_MS) {
            return false;
        }
        LAST_LONG_WARN.put(level, now);
        org.slf4j.LoggerFactory.getLogger("roadweaver/route-build").warn(
                "手绘路线优先模式已持续 {} ms，剩余 {} 条连接，按当前预算继续推进。",
                elapsed, connections);
        return true;
    }

    /** 清除该世界的活动、计时与两类告警状态。 */
    public static void clearRuntimeFor(ServerLevel level) {
        if (level == null) {
            return;
        }
        ACTIVE.remove(level);
        STARTED_AT.remove(level);
        LAST_LONG_WARN.remove(level);
        HARD_LIMIT_WARNED.remove(level);
    }

    /** 同一世界生命周期的超时告警记录，避免每次调度重复输出。 */
    private static final java.util.Set<ServerLevel> HARD_LIMIT_WARNED =
            java.util.Collections.synchronizedSet(
                    java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>()));

    /** 超时后按实际配置值告警，同一世界生命周期只记录一次。 */
    public static void warnIfOverLimitOnce(ServerLevel level, int connections) {
        if (level == null || !HARD_LIMIT_WARNED.add(level)) {
            return;
        }
        org.slf4j.LoggerFactory.getLogger("roadweaver/route-build").warn(
                "手绘路线优先模式已达配置的 {} 分钟上限，剩余 {} 条连接，恢复普通调度预算。",
                hardLimitMsFromConfig() / 60_000L, connections);
    }
}
