/* 文件职责：按已保存跨度懒建隧道本站施工列，统一索引、区块触达与封水玻璃的潜在占地。 */
package net.shiroha233.roadweaver.pathlogic.tunnel;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import java.util.BitSet;
import java.util.List;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.ChunkPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.util.WeakIdentityCache;

/** 只读持久化几何，不查询世界、覆土或现场洞口角色。 */
public final class TunnelConstructionFootprint {
    // 只缓存冻结几何，值持有站列而不持有道路，允许弱键随施工计划回收。
    private static final WeakIdentityCache<RoadData, TunnelConstructionFootprint> CACHE = new WeakIdentityCache<>(128);
    private final List<RoadSegmentPlacement> stations;
    private final List<BlockPos> centers;
    private final int[] heights;
    private final BitSet tunnel;
    private final BitSet skipped;

    private TunnelConstructionFootprint(RoadData road) {
        stations = road.roadSegmentList();
        centers = stations.stream().map(RoadSegmentPlacement::middlePos).toList();
        // 旧档缺少定高时仍可索引XZ；占位高度只供断面水平投影，不能作为施工定高交付。
        heights = road.targetY().size() == stations.size()
                ? road.targetY().stream().mapToInt(Integer::intValue).toArray() : new int[stations.size()];
        tunnel = new BitSet(stations.size());
        skipped = new BitSet(stations.size());
        for (var span : road.spans()) {
            var type = span.type();
            if (type != SpanType.TUNNEL && type != SpanType.TUNNEL_JUNCTION
                    && type != SpanType.NETWORK_REUSE && type != SpanType.PROTECTED_GAP) continue;
            int first = PlannedSectionBuilder.indexOf(centers, span.start());
            int last = PlannedSectionBuilder.indexOf(centers, span.end());
            if (first < 0 || last < 0) continue;
            var mask = type == SpanType.NETWORK_REUSE || type == SpanType.PROTECTED_GAP ? skipped : tunnel;
            mask.set(Math.min(first, last), Math.max(first, last) + 1);
        }
        tunnel.andNot(skipped);
    }

    public static TunnelConstructionFootprint of(RoadData road) {
        var cached = CACHE.get(road);
        if (cached != null) return cached;
        // 冷计算放锁外，不让长隧道的跨度定位阻塞其他道路的热读取。
        var footprint = new TunnelConstructionFootprint(road);
        CACHE.put(road, footprint);
        return footprint;
    }

    public boolean stationTouchesChunk(int station, ChunkPos chunk) {
        return stationTouchesChunk(station, chunk, false);
    }

    /** 编译器已确认的跨道路洞内路口也复用同一断面，显式缺口和借道归属仍优先。 */
    public boolean stationTouchesChunk(int station, ChunkPos chunk, boolean forceTunnelJunction) {
        var section = section(station, forceTunnelJunction);
        if (section == null) return false;
        for (var column : constructionColumns(section)) {
            if ((column.getX() >> 4) == chunk.x && (column.getZ() >> 4) == chunk.z) return true;
        }
        return false;
    }

    public PlannedSection section(int station, boolean forceTunnelJunction) {
        if (station < 0 || station >= stations.size() || skipped.get(station)
                || !forceTunnelJunction && !tunnel.get(station)) return null;
        // 断面只在本站确实进入索引或区块筛选时构造，避免每个邻块先算整条路的全部洞壳。
        return PlannedSectionBuilder.plannedSection(stations.get(station), station, centers, heights, station);
    }

    /** 现场是否有水尚未确定，索引须先覆盖封水和观景玻璃可能落块的列。 */
    public static List<BlockPos> constructionColumns(PlannedSection section) {
        if (section == null) return List.of();
        var columns = new Long2ObjectLinkedOpenHashMap<BlockPos>();
        visitRawColumns(section, column -> columns.putIfAbsent(PlannedSectionBuilder.xzKey(column), column));
        return List.copyOf(columns.values());
    }

    /** 按壳层、内侧邻列、外墙的顺序枚举，允许重复。整路预取可直接复用自己的去重表。 */
    public static void visitRawColumns(PlannedSection section, Consumer<BlockPos> visitor) {
        section.shell().forEach(visitor);
        for (var interior : section.interior()) {
            for (var direction : Direction.Plane.HORIZONTAL) {
                visitor.accept(interior.relative(direction));
            }
        }
        for (var wall : section.walls()) {
            var nearest = RoadTunnelBuilder.nearestInterior(wall, section.interior());
            if (nearest == null) continue;
            int dx = Integer.compare(wall.getX() - nearest.getX(), 0);
            int dz = Integer.compare(wall.getZ() - nearest.getZ(), 0);
            if (dx == 0 && dz == 0) dx = 1;
            for (int outward = 0; outward <= RoadTunnelBuilder.DOME_RADIUS; outward++) {
                visitor.accept(wall.offset(dx * outward, 0, dz * outward));
            }
        }
    }

    public void visitStationColumns(int station, boolean forceTunnelJunction, Consumer<BlockPos> visitor) {
        constructionColumns(section(station, forceTunnelJunction)).forEach(visitor);
    }

    public void visitColumns(Consumer<BlockPos> visitor) {
        for (int station = tunnel.nextSetBit(0); station >= 0; station = tunnel.nextSetBit(station + 1)) {
            visitStationColumns(station, false, visitor);
        }
    }

    /** 区块占地位图按 XZ 自行去重，直接交付原始列。仅在路内存在洞身或洞内路口时建立索引。 */
    public static void visitIndexedConstructionColumns(RoadData road, Consumer<BlockPos> visitor) {
        if (road.spans().stream().noneMatch(
                span -> span.type() == SpanType.TUNNEL || span.type() == SpanType.TUNNEL_JUNCTION)) return;
        var footprint = of(road);
        var tunnel = footprint.tunnel;
        for (int station = tunnel.nextSetBit(0); station >= 0; station = tunnel.nextSetBit(station + 1)) {
            var section = footprint.section(station, false);
            if (section != null) visitRawColumns(section, visitor);
        }
    }
}
