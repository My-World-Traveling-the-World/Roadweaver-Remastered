/* 文件职责：计划小节装配 —— 把隧道切成 chunk 能独立处理的小节并算横向偏移。 */
package net.shiroha233.roadweaver.pathlogic.tunnel;
import net.shiroha233.roadweaver.core.model.CoordKeys;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.RandomAccess;
import java.util.concurrent.ConcurrentHashMap;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.WorldGenLevel;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.RoadSpanStationIndex;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadHeightInterpolator;
import net.shiroha233.roadweaver.util.WeakIdentityCache;

/** 将隧道站点剖面转成挖空、衬墙、洞口和灯位计划。 */
public final class PlannedSectionBuilder {
    /** 施工中心线随建造帧冻结，端点反查只做一次，普通调用仍按传入的实时站序查找。 */
    public static List<BlockPos> constructionCenters(List<BlockPos> centers, List<RoadSpan> spans) {
        var frozen = List.copyOf(centers);
        for (var span : spans) {
            if (span.type() == SpanType.TUNNEL || span.type() == SpanType.TUNNEL_JUNCTION) {
                return new IndexedCenters(frozen, spans);
            }
        }
        return frozen;
    }

    private static final class IndexedCenters extends AbstractList<BlockPos> implements RandomAccess {
        private final List<BlockPos> centers;
        private final Map<RoadSpan, Span> ranges = new HashMap<>();

        IndexedCenters(List<BlockPos> centers, List<RoadSpan> spans) {
            this.centers = centers;
            // 同列等距和重复坐标都沿用最早站，未命中列才按旧档容差找邻站。
            var index = RoadSpanStationIndex.constructionMatch(centers);
            for (var span : spans) {
                if (span.type() != SpanType.TUNNEL && span.type() != SpanType.TUNNEL_JUNCTION) continue;
                ranges.put(span, range(resolve(index, span.start()), resolve(index, span.end())));
            }
        }

        private int resolve(RoadSpanStationIndex index, BlockPos target) {
            Integer station = index.findFirstOnTie(target);
            return station != null ? station : PlannedSectionBuilder.indexOf(centers, target);
        }

        @Override public BlockPos get(int index) { return centers.get(index); }
        @Override public int size() { return centers.size(); }
    }

    public static boolean columnAvailableWithoutLoading(WorldGenLevel world, BlockPos position) {
        if (!(world instanceof ServerLevel level) || position == null) return true;
        return level.getChunkSource().getChunkNow(position.getX() >> 4, position.getZ() >> 4) != null;
    }

    public static PlannedSection plannedSection(RoadSegmentPlacement segment, int index,
                                         List<BlockPos> centers, int[] profile, int spanStart) {
        if (segment == null || segment.positions() == null || segment.positions().isEmpty()) return null;
        int[] heights = RoadHeightInterpolator.batchInterpolate(segment.positions(), index, centers, profile);
        if (heights.length != segment.positions().size()) return null;
        List<BlockPos> road = new ArrayList<>();
        for (int i = 0; i < heights.length; i++) road.add(new BlockPos(segment.positions().get(i).getX(), heights[i], segment.positions().get(i).getZ()));
        Map<Long, BlockPos> shell = unique(road);
        Map<Long, BlockPos> walls = new LinkedHashMap<>();
        if (!TunnelShellGeometry.expand(segment, index, centers, road,
                (source, position, wall) -> add(wall ? walls : shell, position))) return null;
        // 先固定洞内列，再沿用原有顺序并入衬墙，避免每个断面重新索引洞内列。
        List<BlockPos> interior = List.copyOf(shell.values());
        shell.putAll(walls);
        return new PlannedSection(List.copyOf(road), interior, List.copyOf(walls.values()),
                List.copyOf(shell.values()), road.get(road.size() / 2));
    }

    /**
     * 这一站所在的 TUNNEL span 站区间（闭区间 {@code [first, last]}）；
     * 不是隧道站返回 {@code null}。给 [TUNNEL-CLEAR] 台账按段记账用 —— 只读查询，不改任何判定。
     */
    public static int[] tunnelScope(RoadData road, List<BlockPos> centers, int segmentIndex) {
        if (road == null || centers == null || centers.isEmpty()) return null;
        Span span = findSpan(road.spans(), centers, segmentIndex);
        if (span == null) return null;
        return new int[] { Math.min(span.start(), span.end()), Math.max(span.start(), span.end()) };
    }

    public static Span findSpan(List<RoadSpan> spans, List<BlockPos> centers, int index) {
        if (spans == null) return null;
        for (RoadSpan candidate : spans) {
            Span span = tunnelRange(centers, candidate);
            if (span != null && index >= span.start() && index <= span.end()) return span;
        }
        return null;
    }

    /** 发布与施工按同一规则绑定跨度，保持末次改线后的站序一致。 */
    static Span tunnelRange(List<BlockPos> centers, RoadSpan item) {
        if (item == null || item.type() != SpanType.TUNNEL) return null;
        return range(centers, item);
    }

    private static Span range(List<BlockPos> centers, RoadSpan item) {
        // 旧档中有些端点超出容差。连同未匹配结果一起复用，避免逐站重查。
        if (centers instanceof IndexedCenters indexed && indexed.ranges.containsKey(item)) {
            return indexed.ranges.get(item);
        }
        return range(indexOf(centers, item.start()), indexOf(centers, item.end()));
    }

    private static Span range(int a, int b) {
        return a < 0 || b < 0 ? null : new Span(Math.min(a, b), Math.max(a, b));
    }

    static boolean hasTunnel(RoadData road) {
        // 平地道路在发布时跳过洞身视图的分配。
        return road.spans().stream().anyMatch(span -> span.type() == SpanType.TUNNEL);
    }

    /** 施工和湿挂壁修复共用隧道路口角色，普通接点只负责锁高程。 */
    static boolean isTunnelJunction(List<RoadSpan> spans, List<BlockPos> centers, int index) {
        return isInSpan(spans, centers, index, SpanType.TUNNEL_JUNCTION);
    }

    public static boolean isInSpan(List<RoadSpan> spans, List<BlockPos> centers, int index, SpanType type) {
        if (spans == null || type == null) return false;
        for (RoadSpan candidate : spans) {
            if (candidate == null || candidate.type() != type) continue;
            var span = range(centers, candidate);
            if (span != null && index >= span.start() && index <= span.end()) return true;
        }
        return false;
    }

    /** 先按三维及同列站定位；旧洞口允许在施工容差内匹配邻站，超出时记录并跳过该跨度。 */
    public static int indexOf(List<BlockPos> centers, BlockPos target) {
        if (target == null || centers == null || centers.isEmpty()) return -1;
        int matched = RoadSpanStationIndex.firstCoordinateMatch(centers, target);
        if (matched >= 0) return matched;
        int best = -1;
        int bestDist = Integer.MAX_VALUE;
        for (int i = 0; i < centers.size(); i++) {
            BlockPos c = centers.get(i);
            if (c == null) continue;
            int d = Math.max(Math.abs(c.getX() - target.getX()), Math.abs(c.getZ() - target.getZ()));
            if (d < bestDist) {
                bestDist = d;
                best = i;
            }
        }
        if (best >= 0 && bestDist <= RoadTunnelBuilder.STATION_XZ_FALLBACK_TOLERANCE) {
            if (RoadTunnelBuilder.STATION_FALLBACK_HITS.incrementAndGet() <= 8) {
                RoadTunnelBuilder.LOGGER.info("【隧道跨度端点已匹配最近站点】 " + "RoadWeaver tunnel span endpoint matched by nearest station: target={} nearest={} dxz={}",
                        target, centers.get(best), bestDist);
            }
            return best;
        }
        if (RoadTunnelBuilder.STATION_FALLBACK_MISSES.incrementAndGet() <= 8) {
            RoadTunnelBuilder.LOGGER.warn("【隧道跨度端点无法匹配，本跨度将整体跳过】 " + "RoadWeaver tunnel span endpoint unmatchable: target={} nearestDxz={} centers={} "
                    + "-> this tunnel span will be skipped entirely",
                    target, best < 0 ? -1 : bestDist, centers.size());
        }
        return -1;
    }

    public static long xzKey(BlockPos pos) {
        return pos == null ? Long.MIN_VALUE : CoordKeys.blockXz(pos);
    }

    public static Map<Long, BlockPos> unique(Iterable<BlockPos> positions) {
        Map<Long, BlockPos> result = new LinkedHashMap<>();
        for (BlockPos pos : positions) add(result, pos);
        return result;
    }

    public static void add(Map<Long, BlockPos> positions, BlockPos pos) {
        positions.putIfAbsent(pos.asLong(), pos);
    }

    public static SpanState spanState(net.minecraft.server.level.ServerLevel level, RoadData road,
            Span span, List<BlockPos> centers) {
        return spanState(level, road, span, RoadTunnelBuilder.clearHeight());
    }

    static SpanState spanState(net.minecraft.server.level.ServerLevel level, RoadData road,
            Span span, int clearHeight) {
        WeakIdentityCache<RoadData, ConcurrentHashMap<SpanKey, SpanState>> roads;
        synchronized (RoadTunnelBuilder.SPAN_STATES) {
            roads = RoadTunnelBuilder.SPAN_STATES.computeIfAbsent(level, ignored -> new WeakIdentityCache<>(128));
        }
        ConcurrentHashMap<SpanKey, SpanState> states;
        synchronized (roads) {
            states = roads.get(road);
            if (states == null) {
                states = new ConcurrentHashMap<>();
                roads.put(road, states);
            }
        }
        // 高程或占地变化会产生新的不可变道路；净空变化也须重新准备洞内灯位。
        return states.computeIfAbsent(new SpanKey(span.start(), span.end(), clearHeight), ignored -> new SpanState());
    }
}
