/* 文件职责：道路侧访问长城只读守卫的唯一入口。 */
package net.shiroha233.roadweaver.compat;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import net.shiroha233.roadweaver.util.TaskFailures;
import net.shiroha233.roadweaver.worldgen.road.RoadChunkPlan;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 道路侧访问长城只读守卫的唯一入口。
 *
 * <p>通过编译期只读API查询长城占地，未安装时由 {@link WallRoadAdapter} 的可用性检测跳过。
 * 普通查询故障改用独立范围查询复核，仍未知时交回输入重试，避免制造永久停铺缺口。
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
    private static final Map<String, AtomicLong> QUERY_FAILURES = new ConcurrentHashMap<>();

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
        LOGGER.info("【道路避让长城群系及实体净空】 ROAD_WALL_PROTECTED_VOLUME");
    }

    /** 世界会话结束时清除接触与跳过统计，避免下一存档沿用旧诊断。 */
    public static void resetDiagnostics() {
        CONTACT_CELLS.clear();
        SKIPS.clear();
        blockedLogged = false;
        QUERY_FAILURES.clear();
        coarseHits = 0L;
    }

    // ---------------- 对外 ----------------

    /** 群系范围内整列停铺，其余位置按墙体三维占地及净空查询。 */
    public static boolean blocks(int x, int y, int z) {
        if (!active()) return false;
        try {
            boolean stopped = WallRoadAdapter.biomeExcludesRoad(x, z) || WallRoadAdapter.blocks(x, y, z);
            if (stopped) firstHit();
            return stopped;
        } catch (Throwable failure) {
            return recoverQuery(failure, "point " + x + "," + y + "," + z,
                    () -> WallRoadAdapter.templateOverlaps(x, y, z, x, y, z));
        }
    }

    /** 已发布的长城群系范围不铺路，查询不依赖现场群系或区块加载。 */
    public static boolean biomeExcludesRoad(int x, int z) {
        if (!active()) return false;
        try {
            return WallRoadAdapter.biomeExcludesRoad(x, z);
        } catch (Throwable failure) {
            return recoverQuery(failure, "biome " + x + "," + z,
                    () -> WallRoadAdapter.biomeExcludesRoadBox(x, z, x, z));
        }
    }

    /** 粗选只在搜索框碰到群系时才逐格查询。旧版没有范围接口时直接走原有路幅查询。 */
    public static boolean biomeMayIntersect(int minX, int minZ, int maxX, int maxZ) {
        if (!active()) return false;
        try {
            return WallRoadAdapter.biomeExcludesRoadBox(minX, minZ, maxX, maxZ);
        } catch (NoSuchMethodError olderWall) {
            return true;
        } catch (RuntimeException failure) {
            return coarseOnFailure(failure, "planning_area");
        }
    }

    /** 与施工使用同一群系边界，路幅半径不叠加墙脚保护余量。 */
    public static boolean biomeExcludesRoad(int x, int z, int radius) {
        if (!active()) return false;
        try {
            return WallRoadAdapter.biomeExcludesRoad(x, z, radius);
        } catch (Throwable failure) {
            return recoverQuery(failure, "biome_radius " + x + "," + z, () ->
                    WallRoadAdapter.biomeExcludesRoadBox(x - radius, z - radius, x + radius, z + radius));
        }
    }

    /** 只有整窗已提交且群系索引存在时，未命中才足以撤销旧停铺。展示矩形不能证明群系就绪。 */
    public static boolean canRefreshBiomeGaps() {
        if (!active() || !GreatWallPrewarmCompat.isStartupCommitted()) return false;
        try {
            // 范围查询沿包围树找到首个走廊即停，不加载区块，也不逐列展开范围。
            return WallRoadAdapter.biomeExcludesRoadBox(Integer.MIN_VALUE, Integer.MIN_VALUE,
                    Integer.MAX_VALUE, Integer.MAX_VALUE);
        } catch (NoSuchMethodError olderWall) {
            return false;
        } catch (RuntimeException unavailable) {
            TaskFailures.rethrowIfCancelledOrFatal(unavailable);
            noteQueryFailure("biome_index", "retain_saved", unavailable);
            return false;
        }
    }

    /** 只有独立查询确认的实体才算阻挡，两路都未知时由原施工队列或规划入口重试。 */
    static boolean recoverQuery(Throwable failure, String query, BooleanSupplier fallback) {
        TaskFailures.rethrowIfCancelledOrFatal(failure);
        try {
            boolean stopped = fallback.getAsBoolean();
            noteQueryFailure(query, stopped ? "confirmed_hit" : "confirmed_clear", failure);
            return stopped;
        } catch (Throwable unavailable) {
            TaskFailures.rethrowIfCancelledOrFatal(unavailable);
            noteQueryFailure(query, "unknown_retry", unavailable);
            throw new RoadChunkPlan.Deferred();
        }
    }

    /** 粗筛未知只要求精查，不能直接当作实体或群系命中。 */
    static boolean coarseOnFailure(Throwable failure, String query) {
        TaskFailures.rethrowIfCancelledOrFatal(failure);
        noteQueryFailure(query, "precise_required", failure);
        return true;
    }

    private static void noteQueryFailure(String query, String outcome, Throwable failure) {
        long count = QUERY_FAILURES.computeIfAbsent(outcome, unused -> new AtomicLong()).incrementAndGet();
        if ((count & (count - 1)) == 0)
            LOGGER.warn("【长城查询异常复核】 [ROAD-WALL-QUERY] count={} query={} outcome={} error={}",
                    count, query, outcome, failure.toString());
    }

    /** 同上，余量自定义（灯柱/路牌这类横向有伸展的道具用 3）。 */
    public static boolean blocksWithin(int x, int y, int z, int radius) {
        if (!active()) return false;
        try {
            boolean stopped = WallRoadAdapter.biomeExcludesRoad(x, z, radius)
                    || WallRoadAdapter.blocksWithin(x, y, z, radius);
            if (stopped) firstHit();
            return stopped;
        } catch (Throwable failure) {
            return recoverQuery(failure, "radius " + x + "," + y + "," + z + " r=" + radius, () -> {
                long biomeReach = Math.max(0, radius);
                // 实体范围接口自带两格余量，复核时扣除该余量，保持原调用半径。
                long solidReach = Math.max(0, radius - 2L);
                return WallRoadAdapter.biomeExcludesRoadBox(coordinate(x - biomeReach), coordinate(z - biomeReach),
                        coordinate(x + biomeReach), coordinate(z + biomeReach))
                        || WallRoadAdapter.blocksVolume(coordinate(x - solidReach), y, coordinate(z - solidReach),
                                coordinate(x + solidReach), y, coordinate(z + solidReach));
            });
        }
    }

    private static int coordinate(long value) {
        return (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, value));
    }

    /** 带通道标记的 blocks（用于计数与交界点上报）。 */
    public static boolean blocksFor(Ch ch, int x, int y, int z) {
        boolean stopped;
        try {
            stopped = blocks(x, y, z);
        } catch (RoadChunkPlan.Deferred unavailable) {
            if (ch != Ch.DECO && ch != Ch.BUOY) throw unavailable;
            return true;
        }
        if (stopped) {
            note(ch);
            if (ch == Ch.SURFACE) recordContact(x, y, z);
        }
        return stopped;
    }

    /** 带通道标记的 blocksWithin。 */
    public static boolean blocksWithinFor(Ch ch, int x, int y, int z, int radius) {
        boolean stopped;
        try {
            stopped = blocksWithin(x, y, z, radius);
        } catch (RoadChunkPlan.Deferred unavailable) {
            if (ch != Ch.DECO && ch != Ch.BUOY) throw unavailable;
            return true;
        }
        if (stopped) note(ch);
        return stopped;
    }

    /** 模板占地按水平列粗筛，命中时累计诊断计数。 */
    public static boolean coarseBlocks(int x, int z) {
        if (!active()) return false;
        try {
            boolean hit = WallRoadAdapter.biomeExcludesRoad(x, z) || WallRoadAdapter.coarseMayAffect(x, z);
            if (hit) noteCoarseHit();
            return hit;
        } catch (Throwable failure) {
            return coarseOnFailure(failure, "coarse " + x + "," + z);
        }
    }

    /** 模板只有碰到实际长城群系或三维保护占地时才跳过。 */
    public static boolean templateOverlaps(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        if (!active()) return false;
        try {
            boolean stopped = WallRoadAdapter.templateOverlaps(minX, minY, minZ, maxX, maxY, maxZ);
            if (stopped) firstHit();
            return stopped;
        } catch (Throwable failure) {
            return recoverQuery(failure, "template " + minX + "," + minY + "," + minZ
                            + ".." + maxX + "," + maxY + "," + maxZ,
                    () -> WallRoadAdapter.legacyTemplateOverlaps(minX, minY, minZ, maxX, maxY, maxZ));
        }
    }

    /** 地形压印先粗筛，再核对实际保护列和高程，避免整块或整列误挡。 */
    public static boolean densityBlocks(int x, int y, int z) {
        return coarseBlocks(x, z) && blocksFor(Ch.DENSITY, x, y, z);
    }

    /** 只作命中量级诊断，并发更新允许少计。 */
    private static long coarseHits;

    private static void noteCoarseHit() {
        long n = ++coarseHits;
        if ((n & 0xFFFFFL) == 0L) {
            LOGGER.info("【长城占地粗筛命中，继续按调用方复核】 " + "ROAD_GUARD_COARSE_HIT hits={}", n);
        }
    }

    /** 长城是否在位（诊断用）。 */
    public static boolean isAvailable() {
        return WallRoadAdapter.present();
    }

}
