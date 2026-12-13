/* 文件职责：用定稿剖面及原始地形，为终验与施工判定同一隧道断面。 */
package net.shiroha233.roadweaver.pathlogic.tunnel;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.pathlogic.construction.LoadedRoadFluids;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.util.WeakIdentityCache;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntFunction;
import java.util.function.Predicate;

/** 露天缺覆土的站是明挖，水下缺岩层的站仍需要封水洞身。 */
public final class TunnelStationRoles {
    private TunnelStationRoles() {}

    private static final Map<ServerLevel, WeakIdentityCache<RoadData, Map<RoleKey, SpanPlan>>> ROLES =
            new WeakHashMap<>();
    private static final WeakIdentityCache<RoadData, TunnelBoreFootprint> BORES = new WeakIdentityCache<>(128);
    private record RoleKey(Span span, int roofOffset) {}

    private record SpanPlan(RoleKey key, boolean[] portals, boolean[] resolved, Map<Long, Integer> surfaces) {
        synchronized boolean isPortal(ServerLevel level, RoadData road, int index, Ground ground,
                                      IntFunction<PlannedSection> sections) {
            var span = key.span();
            int offset = index - span.start();
            if (!resolved[offset]) {
                long started = System.nanoTime();
                int columnsBefore = surfaces.size();
                Ground selected = ground == null ? originalGround(level, surfaces) : ground;
                portals[offset] = computePortal(road, key, index, selected, sections);
                resolved[offset] = true;
                long elapsed = (System.nanoTime() - started) / 1_000_000L;
                if (elapsed >= 50) LOGGER.info("【隧道单站角色采样耗时】 road={}->{} station={} span={}..{} portal={} elapsedMs={} newOriginalColumns={} cachedOriginalColumns={} roadInstance={}",
                        road.ownerA2dKey(), road.ownerB2dKey(), index, span.start(), span.end(), portals[offset], elapsed,
                        surfaces.size() - columnsBefore, surfaces.size(), System.identityHashCode(road));
            }
            return portals[offset];
        }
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
        return originalGround(level, new ConcurrentHashMap<>());
    }

    private static Ground originalGround(ServerLevel level, Map<Long, Integer> surfaces) {
        var source = level.getChunkSource();
        var generator = source.getGenerator();
        var random = source.getGeneratorState().randomState();
        var accurate = AccurateHeightSampler.create(level);
        return originalGround(accurate::cachedWorldSurfaceWg, (x, z) -> generator.getBaseHeight(x, z,
                Heightmap.Types.WORLD_SURFACE_WG, level, random), surfaces);
    }

    static Ground originalGround(CachedSurface cached, CachedSurface source, Map<Long, Integer> surfaces) {
        return originalGround((x, z) -> {
            // 精采样本按当前存档隔离，重进可从原有样本库恢复，不能每列再扫描高世界的整段噪声。
            Integer height = cached.height(x, z);
            if (height == null) return source.height(x, z);
            if (surfaces.isEmpty()) LOGGER.info("【隧道原始地形首列复用已有精采】 [ROAD-TUNNEL-SAMPLE] source=accurate x={} z={} surfaceY={}",
                    x, z, height);
            return height;
        }, surfaces);
    }

    static Ground originalGround(CachedSurface source, Map<Long, Integer> surfaces) {
        // 相邻横断面反复访问同列，缓存原始高度而非覆土布尔值，顶板改变时仍按各自高程判断。
        return (x, z, roofY) -> surfaces.computeIfAbsent(BlockPos.asLong(x, 0, z),
                ignored -> source.height(x, z)) <= roofY;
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
        return bore(road, roof, ConfigService.routeSettings());
    }

    static TunnelBoreFootprint bore(RoadData road, int roof, net.shiroha233.roadweaver.config.ModConfig config) {
        return bore(road, roof, TunnelBuildSettings.from(config));
    }

    static TunnelBoreFootprint bore(RoadData road, int roof, TunnelBuildSettings settings) {
        var cached = BORES.get(road);
        // 半砖几何也受桥头保高范围影响，热改引道长度后不能沿用旧铺面格。
        if (cached != null && cached.roofOffset() == roof
                && cached.rampSegments() == settings.rampSegments()
                && cached.roadClearHeight() == settings.roadClearHeight()
                && cached.bridgeSettings().equals(settings.bridgeSettings())) return cached;
        // 净空是纯几何，按定稿道路和配置高度复用。冷构建在缓存锁外执行，避免其他道路等待长洞计算。
        var footprint = TunnelBoreFootprint.build(road, roof, settings);
        BORES.put(road, footprint);
        return footprint;
    }

    private static Map<RoleKey, SpanPlan> forRoad(ServerLevel level, RoadData road) {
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
            if (span != null) planSpan(level, road, centers, profile, span, ground);
        }
    }

    public static boolean isPortal(ServerLevel level, RoadData road, List<BlockPos> centers,
                                   int[] profile, int index, int first, int last) {
        return isPortal(level, road, centers, profile, index, first, last, null);
    }

    public static boolean isPortal(ServerLevel level, RoadData road, List<BlockPos> centers,
                                   int[] profile, int index, int first, int last, Ground ground) {
        return spanPlan(level, road, new Span(first, last), RoadTunnelBuilder.roofOffset())
                .isPortal(level, road, index, ground, sections(road, centers, profile, first));
    }

    /** 施工和体积预检复用本站断面，缓存按本次顶板偏移区分热改前后的角色。 */
    public static boolean isPortal(ServerLevel level, RoadData road, PlannedSection section,
            int index, int first, int last, Ground ground, int roof) {
        return spanPlan(level, road, new Span(first, last), roof)
                .isPortal(level, road, index, ground, ignored -> section);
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
                if (fluid != null && isPortal(level, road, section, station, span.start(), span.end(), ground,
                        RoadTunnelBuilder.roofOffset())) {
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
        return allOpen(planSpan(level, road, centers, profile, span, ground).portals());
    }

    static boolean allOpen(boolean[] portals) {
        for (boolean portal : portals) {
            if (!portal) return false;
        }
        return true;
    }

    private static SpanPlan spanPlan(ServerLevel level, RoadData road, Span span, int roof) {
        // 重进档时角色缓存可能尚未建立，施工查询只解析当前站，不能同步重算数百站的原始地形。
        return forRoad(level, road).computeIfAbsent(new RoleKey(span, roof), key -> {
            int count = key.span().end() - key.span().start() + 1;
            return new SpanPlan(key, new boolean[count], new boolean[count], new ConcurrentHashMap<>());
        });
    }

    private static SpanPlan planSpan(ServerLevel level, RoadData road, List<BlockPos> centers,
                                     int[] profile, Span span, Ground ground) {
        long startedAt = System.nanoTime();
        int roof = RoadTunnelBuilder.roofOffset();
        var plan = spanPlan(level, road, span, roof);
        var selectedGround = ground == null ? originalGround(level) : ground;
        var sections = sections(road, centers, profile, span.start());
        // 规划预备仍补齐全段，已解析站复用原结果，保持规划、施工与终验判据一致。
        for (int index = span.start(); index <= span.end(); index++) {
            plan.isPortal(level, road, index, selectedGround, sections);
        }
        int sealed = 0;
        for (boolean portal : plan.portals()) if (!portal) sealed++;
        LOGGER.info("【隧道断面已定稿】 road={}->{} span={}..{} start={} end={} portals={} sealed={} elapsedMs={}",
                road.ownerA2dKey(), road.ownerB2dKey(), span.start(), span.end(),
                centers.get(span.start()), centers.get(span.end()), plan.portals().length - sealed, sealed,
                (System.nanoTime() - startedAt) / 1_000_000L);
        return plan;
    }

    static boolean[] computePortals(RoadData road, List<BlockPos> centers,
                                    int[] profile, Span span, Ground ground) {
        boolean[] portals = new boolean[span.end() - span.start() + 1];
        var key = new RoleKey(span, RoadTunnelBuilder.roofOffset());
        var sections = sections(road, centers, profile, span.start());
        for (int i = span.start(); i <= span.end(); i++) {
            portals[i - span.start()] = computePortal(road, key, i, ground, sections);
        }
        return portals;
    }

    /** 按需生成断面，已缓存的站无需再插值。 */
    private static IntFunction<PlannedSection> sections(RoadData road, List<BlockPos> centers, int[] profile, int first) {
        return index -> PlannedSectionBuilder.plannedSection(road.roadSegmentList().get(index), index, centers, profile, first);
    }

    private static boolean computePortal(RoadData road, RoleKey key, int index, Ground ground,
                                         IntFunction<PlannedSection> sections) {
        var span = key.span();
        if (road.roadSegmentList().get(index).openTunnelSide() != 0) return false;
        var section = sections.apply(index);
        return section != null && isPortal(section, ground, key.roofOffset(),
                index == span.start() || index == span.end());
    }

    public static boolean isPortal(PlannedSection section, Ground ground) {
        return isPortal(section, ground, RoadTunnelBuilder.roofOffset());
    }

    public static boolean isPortal(PlannedSection section, Ground ground, int roof) {
        return isPortal(section, ground, roof, false);
    }

    /** 两端和缺覆土的路肩都可形成洞口，但任一铺面列超过明挖上限时必须保留洞顶。 */
    public static boolean isPortal(PlannedSection section, Ground ground, int roof, boolean endpoint) {
        int limit = RoadConstructionSafety.MAX_LOCAL_CENTER_CUT_DEPTH;
        boolean exposed = endpoint || roof >= limit;
        for (int i = 0; i < section.road().size(); i++) {
            var column = section.road().get(i);
            int x = column.getX(), z = column.getZ(), y = column.getY();
            if (!exposed) {
                exposed = ground.open(x, z, y + roof);
                if (exposed) continue;
                // 最后一列仍有覆土，整站就是洞身，省去该列第二次原始地形查询。
                if (i == section.road().size() - 1) return false;
            }
            if (!ground.open(x, z, y + limit)) return false;
        }
        return exposed && !section.road().isEmpty();
    }
}
