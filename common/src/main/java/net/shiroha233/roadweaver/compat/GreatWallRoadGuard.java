/* 文件职责：道路侧访问长城只读守卫的唯一入口。 */
package net.shiroha233.roadweaver.compat;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 道路侧访问长城只读守卫的唯一入口。
 *
 * <p>通过编译期只读API查询长城占地，未安装时由 {@link WallRoadAdapter} 的可用性检测跳过。
 * 模板粗筛和精确写块查询遇到普通故障时均保留保护，避免在未知占地上施工。
 */
public final class GreatWallRoadGuard {
    private static final Logger LOGGER = LoggerFactory.getLogger("RoadWeaver/GreatWallRoadGuard");

    /** 哪条写块通道在问，用于分通道计数与日志。 */
    public enum Ch {
        SURFACE, CLEAR, BRIDGE, BUOY, DECO, DENSITY,
        /** 路肩削坡、横断面开山和隧道清障的挖方通道。 */
        CUT
    }

    private static final Map<Ch, AtomicLong> SKIPS = new ConcurrentHashMap<>();
    private static final Set<Long> CONTACT_CELLS = ConcurrentHashMap.newKeySet();
    private static volatile boolean blockedLogged;
    private static volatile boolean failureLogged;

    private GreatWallRoadGuard() {
    }

    // ---------------- 内部 ----------------

    private static boolean active() {
        return WallRoadAdapter.present();
    }

    private static void note(Ch ch) {
        long n = SKIPS.computeIfAbsent(ch, unused -> new AtomicLong()).incrementAndGet();
        if (n % 500L == 0L) {
            LOGGER.info("【长城保护拦截了施工请求】 " + "ROAD_GUARD_SKIP channel={} count={}", ch, n);
        }
    }

    private static void recordContact(int x, int y, int z) {
        long cell = (((long) (x >> 3)) << 32) ^ ((z >> 3) & 0xFFFFFFFFL);
        if (!CONTACT_CELLS.add(cell)) return;
        if (CONTACT_CELLS.size() <= 40) {
            LOGGER.info("【道路接触长城的位置】 " + "ROAD_WALL_CONTACT #{} at {} {} {}", CONTACT_CELLS.size(), x, y, z);
        }
    }

    private static void firstHit() {
        if (blockedLogged) return;
        blockedLogged = true;
        LOGGER.info("【检测到长城走廊，道路止于墙脚】 " + "Great Wall corridor detected; roads will stop at the wall foot");
    }

    /** 世界会话结束时清除接触与跳过统计，避免下一存档沿用旧诊断。 */
    public static void resetDiagnostics() {
        CONTACT_CELLS.clear();
        SKIPS.clear();
        blockedLogged = false;
        failureLogged = false;
        coarseHits = 0L;
    }

    // ---------------- 对外 ----------------

    /** 这一格是否被长城占用（含 2 格余量）。 */
    public static boolean blocks(int x, int y, int z) {
        if (!active()) return false;
        try {
            boolean stopped = WallRoadAdapter.blocks(x, y, z);
            if (stopped) firstHit();
            return stopped;
        } catch (Throwable failure) {
            return protectOnFailure(failure);
        }
    }

    /** 粗筛也直接决定模板能否放置。查询故障时保留墙体，取消及致命错误交还调用方。 */
    static boolean protectOnFailure(Throwable failure) {
        net.shiroha233.roadweaver.util.TaskFailures.rethrowIfCancelledOrFatal(failure);
        if (!failureLogged) {
            failureLogged = true;
            LOGGER.warn("【长城保护查询失败，本次保留墙体】 {}", failure.toString());
        }
        return true;
    }

    /** 同上，余量自定义（灯柱/路牌这类横向有伸展的道具用 3）。 */
    public static boolean blocksWithin(int x, int y, int z, int radius) {
        if (!active()) return false;
        try {
            boolean stopped = WallRoadAdapter.blocksWithin(x, y, z, radius);
            if (stopped) firstHit();
            return stopped;
        } catch (Throwable failure) {
            return protectOnFailure(failure);
        }
    }

    /** 带通道标记的 blocks（用于计数与交界点上报）。 */
    public static boolean blocksFor(Ch ch, int x, int y, int z) {
        boolean stopped = blocks(x, y, z);
        if (stopped) {
            note(ch);
            if (ch == Ch.SURFACE) recordContact(x, y, z);
        }
        return stopped;
    }

    /** 带通道标记的 blocksWithin。 */
    public static boolean blocksWithinFor(Ch ch, int x, int y, int z, int radius) {
        boolean stopped = blocksWithin(x, y, z, radius);
        if (stopped) note(ch);
        return stopped;
    }

    /** 模板占地按水平列粗筛，命中时累计诊断计数。 */
    public static boolean coarseBlocks(int x, int z) {
        if (!active()) return false;
        try {
            boolean hit = WallRoadAdapter.coarseMayAffect(x, z);
            if (hit) noteCoarseHit();
            return hit;
        } catch (Throwable failure) {
            return protectOnFailure(failure);
        }
    }

    /** 只作命中量级诊断，并发更新允许少计。 */
    private static long coarseHits;

    private static void noteCoarseHit() {
        long n = ++coarseHits;
        if ((n & 0xFFFFFL) == 0L) {
            LOGGER.info("【长城走廊内已抑制道路地形压印】 " + "ROAD_GUARD_COARSE_SKIP hits={} (density channel: road terrain stamping suppressed here)", n);
        }
    }

    /** 长城是否在位（诊断用）。 */
    public static boolean isAvailable() {
        return WallRoadAdapter.present();
    }

}
