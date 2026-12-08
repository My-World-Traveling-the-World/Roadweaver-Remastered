/* 文件职责：计划小节装配 —— 把隧道切成 chunk 能独立处理的小节并算横向偏移。 */
package net.shiroha233.roadweaver.pathlogic.tunnel;
import net.shiroha233.roadweaver.core.model.CoordKeys;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.WorldGenLevel;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadHeightInterpolator;
import net.shiroha233.roadweaver.util.WeakIdentityCache;

/** 将隧道站点剖面转成挖空、衬墙、洞口和灯位计划。 */
public final class PlannedSectionBuilder {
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
        BlockPos before = centers.get(Math.max(0, index - 1));
        BlockPos after = centers.get(Math.min(centers.size() - 1, index + 1));
        int dx = after.getX() - before.getX();
        int dz = after.getZ() - before.getZ();
        int nx = -Integer.signum(dz);
        int nz = Integer.signum(dx);
        if (nx == 0 && nz == 0) return null;
        // 横向整格步进须与投影槽一致；斜路沿两轴同步步进，使每步对应一个投影单位，避免衬墙埋进岩脊而缩窄洞宽。

        boolean diagonal = dx != 0 && dz != 0;
        int min = Integer.MAX_VALUE, max = Integer.MIN_VALUE;
        for (BlockPos pos : road) {
            int p = pos.getX() * nx + pos.getZ() * nz;
            min = Math.min(min, p); max = Math.max(max, p);
        }
        Map<Long, BlockPos> interior = unique(road);
        Map<Long, BlockPos> walls = new LinkedHashMap<>();
        for (BlockPos pos : road) {
            int p = pos.getX() * nx + pos.getZ() * nz;
            if (p == min) lateral(interior, segment.openTunnelSide() == -1 ? null : walls, pos, -1, nx, nz, diagonal);
            if (p == max) lateral(interior, segment.openTunnelSide() == 1 ? null : walls, pos, 1, nx, nz, diagonal);
        }
        Map<Long, BlockPos> shell = unique(interior.values());
        shell.putAll(walls);
        return new PlannedSection(List.copyOf(road), List.copyOf(interior.values()), List.copyOf(walls.values()),
                List.copyOf(shell.values()), road.get(road.size() / 2));
    }

    /** 斜向截面法线须映射到两轴相邻列，避免单格步进跨掉侧壁。 */
    public static void lateral(Map<Long, BlockPos> interior, Map<Long, BlockPos> walls,
                                BlockPos pos, int sign, int nx, int nz, boolean diagonal) {
        if (diagonal) {
            add(interior, pos.offset(sign * RoadTunnelBuilder.SIDE_CLEARANCE * nx, 0, 0));
            add(interior, pos.offset(0, 0, sign * RoadTunnelBuilder.SIDE_CLEARANCE * nz));
            if (walls != null) {
                add(walls, pos.offset(sign * RoadTunnelBuilder.WALL_OFFSET * nx, 0, 0));
                add(walls, pos.offset(0, 0, sign * RoadTunnelBuilder.WALL_OFFSET * nz));
            }
            return;
        }
        add(interior, pos.offset(sign * RoadTunnelBuilder.SIDE_CLEARANCE * nx, 0, sign * RoadTunnelBuilder.SIDE_CLEARANCE * nz));
        if (walls != null) add(walls, pos.offset(sign * RoadTunnelBuilder.WALL_OFFSET * nx, 0, sign * RoadTunnelBuilder.WALL_OFFSET * nz));
    }

    /**
     * 0.9.065：这一站所在的 TUNNEL span 站区间（闭区间 {@code [first, last]}）；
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
        int a = indexOf(centers, item.start());
        int b = indexOf(centers, item.end());
        return a < 0 || b < 0 ? null : new Span(Math.min(a, b), Math.max(a, b));
    }

    static boolean hasTunnel(RoadData road) {
        // 平地道路在发布时跳过洞身视图的分配。
        return road.spans().stream().anyMatch(span -> span.type() == SpanType.TUNNEL);
    }

    public static boolean isInSpan(List<RoadSpan> spans, List<BlockPos> centers, int index, SpanType type) {
        if (spans == null || type == null) return false;
        for (RoadSpan candidate : spans) {
            if (candidate == null || candidate.type() != type) continue;
            int start = indexOf(centers, candidate.start());
            int end = indexOf(centers, candidate.end());
            if (start < 0 || end < 0) continue;
            if (index >= Math.min(start, end) && index <= Math.max(start, end)) return true;
        }
        return false;
    }

    /**
     * 站索引反查：优先精确三维坐标，原定位规则用于漂移端点。
     *
     * <p>为什么必须有兜底：`RoadSpan` 只存 BlockPos 不存站索引，而站序列会被
     * `ExistingRoadJunctionService.mergeRoads` / `Road.rebuild` 重建过，
     * 重建后同一逻辑位置的坐标可能漂 1~2 格。原来精确匹配 == 找不到 ==
     * `findSpan` 返回 null == <b>整段隧道一格都不挖</b>，而且全程静默。
     * 这与 0.9.036 修「桥共享丢整座桥」是同一个病根，这里用同一套兜底思路：
     * 允许 ≤{@value #STATION_XZ_FALLBACK_TOLERANCE} 格的漂移，超过就放弃（宁可丢不可错配）。</p>
     */
    public static int indexOf(List<BlockPos> centers, BlockPos target) {
        if (target == null || centers == null || centers.isEmpty()) return -1;
        long targetKey = xzKey(target);
        int sameColumn = -1;
        for (int i = 0; i < centers.size(); i++) {
            var center = centers.get(i);
            if (target.equals(center)) return i;
            // 继续查同列的另一层，避免上层洞口错绑到较早经过的下层。
            if (sameColumn < 0 && xzKey(center) == targetKey) sameColumn = i;
        }
        if (sameColumn >= 0) return sameColumn;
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
        return states.computeIfAbsent(new SpanKey(span.start(), span.end(), RoadTunnelBuilder.clearHeight()), ignored -> new SpanState());
    }
}
