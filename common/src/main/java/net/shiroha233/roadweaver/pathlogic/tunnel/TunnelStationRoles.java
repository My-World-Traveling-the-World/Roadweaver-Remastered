/* 文件职责：用定稿剖面及原始地形，为终验与施工判定同一隧道断面。 */
package net.shiroha233.roadweaver.pathlogic.tunnel;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.pathlogic.construction.LoadedRoadFluids;
import net.shiroha233.roadweaver.util.WeakIdentityCache;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/** 露天缺覆土的站是明挖，水下缺岩层的站仍需要封水洞身。 */
public final class TunnelStationRoles {
    private TunnelStationRoles() {}

    private static final Map<ServerLevel, WeakIdentityCache<RoadData, Map<Span, SpanPlan>>> ROLES =
            new WeakHashMap<>();
    private static final WeakIdentityCache<RoadData, TunnelBoreFootprint> BORES = new WeakIdentityCache<>(128);

    private record SpanPlan(int first, boolean[] portals) {
        boolean isPortal(int index) { return portals[index - first]; }
    }

    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger("roadweaver");

    @FunctionalInterface
    public interface Ground {
        boolean open(int x, int z, int roofY);
    }

    @FunctionalInterface
    public interface CachedSurface {
        Integer height(int x, int z);
    }

    public static Ground originalGround(ServerLevel level) {
        var source = level.getChunkSource();
        var generator = source.getGenerator();
        var random = source.getGeneratorState().randomState();
        return (x, z, roofY) -> generator.getBaseHeight(x, z,
                Heightmap.Types.WORLD_SURFACE_WG, level, random) <= roofY;
    }

    public static Ground withCachedSurface(CachedSurface surface, Ground fallback) {
        return (x, z, roofY) -> {
            Integer height = surface.height(x, z);
            return height != null ? height <= roofY : fallback.open(x, z, roofY);
        };
    }

    public static void clear() {
        synchronized (ROLES) { ROLES.clear(); }
        BORES.clear();
    }

    static TunnelBoreFootprint bore(RoadData road, int roof) {
        var cached = BORES.get(road);
        if (cached != null && cached.roofOffset() == roof) return cached;
        // 净空是纯几何，按定稿道路和配置高度复用。冷构建在缓存锁外执行，避免其他道路等待长洞计算。
        var footprint = TunnelBoreFootprint.build(road, roof);
        BORES.put(road, footprint);
        return footprint;
    }

    private static Map<Span, SpanPlan> forRoad(ServerLevel level, RoadData road) {
        synchronized (ROLES) {
            var roads = ROLES.computeIfAbsent(level, ignored -> new WeakIdentityCache<>(4096));
            var plans = roads.get(road);
            if (plans == null) {
                plans = new ConcurrentHashMap<>();
                roads.put(road, plans);
            }
            return plans;
        }
    }

    /** 发布前为定稿道路建立角色。重开存档时可从原地形和同一套冻结的道路字段复算。 */
    public static void prepare(ServerLevel level, RoadData road) {
        prepare(level, road, null);
    }

    public static void prepare(ServerLevel level, RoadData road, Ground ground) {
        if (!PlannedSectionBuilder.hasTunnel(road)) return;
        var centers = road.roadSegmentList().stream().map(section -> section.middlePos()).toList();
        var profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        for (var item : road.spans()) {
            var span = PlannedSectionBuilder.tunnelRange(centers, item);
            if (span != null) spanPlan(level, road, centers, profile, span, ground);
        }
    }

    public static boolean isPortal(ServerLevel level, RoadData road, List<BlockPos> centers,
                                   int[] profile, int index, int first, int last) {
        return isPortal(level, road, centers, profile, index, first, last, null);
    }

    public static boolean isPortal(ServerLevel level, RoadData road, List<BlockPos> centers,
                                   int[] profile, int index, int first, int last, Ground ground) {
        return spanPlan(level, road, centers, profile, new Span(first, last), ground).isPortal(index);
    }

    public record PortalFluid(int station, BlockPos position) {}

    public record BoreFluid(int station, BlockPos position) {}

    /** 与施工共用完整洞身断面，涵盖路幅之外会被开挖或铺衬砌的列。 */
    public static BoreFluid findLoadedBoreFluid(RoadData road, LoadedRoadFluids fluids, Predicate<BoreFluid> stop) {
        if (fluids.isEmpty() || !PlannedSectionBuilder.hasTunnel(road)) return null;
        var centers = road.roadSegmentList().stream().map(section -> section.middlePos()).toList();
        var profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        var masks = net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks.of(road, 0);
        for (int station = 0; station < centers.size(); station++) {
            if (!masks.tunnelAt(station) || masks.protectedGapAt(station) || masks.networkReuseAt(station)
                    || !hasHazardChunkNear(fluids, centers.get(station), road.width() + 4)) continue;
            var section = PlannedSectionBuilder.plannedSection(road.roadSegmentList().get(station),
                    station, centers, profile, station);
            if (section == null) continue;
            var position = firstLoadedBoreFluid(fluids, section);
            if (position != null) {
                var hit = new BoreFluid(station, position);
                if (stop.test(hit)) return hit;
            }
        }
        return null;
    }

    private static BlockPos firstLoadedBoreFluid(LoadedRoadFluids fluids, PlannedSection section) {
        for (var column : section.interior()) {
            int from = section.isRoadColumn(column) ? 0 : 1;
            var hit = fluids.firstHazard(column, column.getY() + from,
                    column.getY() + RoadTunnelBuilder.roofOffset());
            if (hit != null) return hit;
        }
        for (var column : section.walls()) {
            var hit = fluids.firstHazard(column, column.getY(), column.getY() + RoadTunnelBuilder.roofOffset());
            if (hit != null) return hit;
        }
        return null;
    }

    public static PortalFluid firstLoadedPortalFluid(ServerLevel level, RoadData road) {
        if (!PlannedSectionBuilder.hasTunnel(road)) return null;
        var columns = road.roadSegmentList().stream().flatMap(segment -> segment.positions().stream()).toList();
        var fluids = LoadedRoadFluids.capture(level, columns, road.targetY(), RoadTunnelBuilder.MAX_PORTAL_CLEAR_HEIGHT, true);
        return firstLoadedPortalFluid(level, road, fluids, null);
    }

    public static PortalFluid firstLoadedPortalFluid(ServerLevel level, RoadData road,
                                                     LoadedRoadFluids fluids, Ground ground) {
        return findLoadedPortalFluid(level, road, fluids, ground, hit -> true);
    }

    /** 可在首个碰撞结束终验，或先收集完所有需要保留的洞口位置。 */
    public static PortalFluid findLoadedPortalFluid(ServerLevel level, RoadData road,
                                                   LoadedRoadFluids fluids, Ground ground, Predicate<PortalFluid> stop) {
        if (fluids.isEmpty() || !PlannedSectionBuilder.hasTunnel(road)) return null;
        var centers = road.roadSegmentList().stream().map(section -> section.middlePos()).toList();
        var profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        var masks = net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks.of(road, 0);
        for (var item : road.spans()) {
            var span = PlannedSectionBuilder.tunnelRange(centers, item);
            if (span == null) continue;
            for (int station = span.start(); station <= span.end(); station++) {
                if (masks.protectedGapAt(station) || masks.networkReuseAt(station)) continue;
                var center = centers.get(station);
                // 用洞口和旁边施工列的最大外扩预筛，避免为未加载地形创建断面。
                int margin = road.width() + 4;
                if (!hasHazardChunkNear(fluids, center, margin)) continue;
                var section = PlannedSectionBuilder.plannedSection(road.roadSegmentList().get(station),
                        station, centers, profile, span.start());
                if (section == null) continue;
                var fluid = PortalSafetyRules.firstLoadedPortalFluid(fluids, section);
                // 只在有流体时复核是否为明挖角色。密封洞顶外的流体不应拒绝洞身。
                if (fluid != null && spanPlan(level, road, centers, profile, span, ground).isPortal(station)) {
                    var hit = new PortalFluid(station, fluid);
                    if (stop.test(hit)) return hit;
                }
            }
        }
        return null;
    }

    private static boolean hasHazardChunkNear(LoadedRoadFluids fluids, BlockPos center, int margin) {
        for (int cz = (center.getZ() - margin) >> 4; cz <= (center.getZ() + margin) >> 4; cz++) {
            for (int cx = (center.getX() - margin) >> 4; cx <= (center.getX() + margin) >> 4; cx++) {
                if (fluids.mayContainHazard(cx, cz)) return true;
            }
        }
        return false;
    }

    /** 定稿复用保护终验已经算出的断面，避免为确认明挖再读取一次原地形。 */
    static boolean isOpenCutOnly(ServerLevel level, RoadData road, List<BlockPos> centers,
                                 int[] profile, Span span, Ground ground) {
        return allOpen(spanPlan(level, road, centers, profile, span, ground).portals());
    }

    static boolean allOpen(boolean[] portals) {
        for (boolean portal : portals) {
            if (!portal) return false;
        }
        return true;
    }

    private static SpanPlan spanPlan(ServerLevel level, RoadData road, List<BlockPos> centers,
                                     int[] profile, Span span, Ground ground) {
        return forRoad(level, road).computeIfAbsent(span, key ->
                planSpan(road, centers, profile, key, ground == null ? originalGround(level) : ground));
    }

    private static SpanPlan planSpan(RoadData road, List<BlockPos> centers, int[] profile, Span span, Ground ground) {
        long startedAt = System.nanoTime();
        boolean[] portals = computePortals(road, centers, profile, span, ground);
        int sealed = 0;
        for (boolean portal : portals) if (!portal) sealed++;
        LOGGER.info("【隧道断面已定稿】 road={}->{} span={}..{} start={} end={} portals={} sealed={} elapsedMs={}",
                road.ownerA2dKey(), road.ownerB2dKey(), span.start(), span.end(),
                centers.get(span.start()), centers.get(span.end()), portals.length - sealed, sealed,
                (System.nanoTime() - startedAt) / 1_000_000L);
        return new SpanPlan(span.start(), portals);
    }

    static boolean[] computePortals(RoadData road, List<BlockPos> centers,
                                    int[] profile, Span span, Ground ground) {
        var sections = road.roadSegmentList();
        boolean[] portals = new boolean[span.end() - span.start() + 1];
        portals[0] = portals[portals.length - 1] = true;
        for (int i = span.start() + 1; i < span.end(); i++) {
            var section = PlannedSectionBuilder.plannedSection(sections.get(i), i, centers, profile, span.start());
            // 有完整覆土的内部站保留洞顶，洞口长度不能只按两端坡度外推到洞身里面。
            portals[i - span.start()] = section == null
                    || sections.get(i).openTunnelSide() == 0 && isPortal(section, ground);
        }
        return portals;
    }

    public static boolean isPortal(PlannedSection section, Ground ground) {
        int roof = RoadTunnelBuilder.roofOffset();
        for (BlockPos column : section.road()) {
            if (ground.open(column.getX(), column.getZ(), column.getY() + roof)) return true;
        }
        return false;
    }
}
