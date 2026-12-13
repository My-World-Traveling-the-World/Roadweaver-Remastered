/* 文件职责：道路吸附和借道几何操作；存量道路的校验及主次路共同提交交给专用协调器。 */
package net.shiroha233.roadweaver.pathlogic.postprocess;
import net.shiroha233.roadweaver.core.model.CoordKeys;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashSet;
import net.shiroha233.roadweaver.util.WeakIdentityCache;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/** 提供道路吸附的几何参数和兼容入口，世界查询与存量提交由路口协调器管理。 */
public final class RoadSnapService {
    private RoadSnapService() {
    }

    static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    static final int SNAP_THRESHOLD = RoadConstants.ROAD_SNAP_THRESHOLD;
    static final int SPLIT_THRESHOLD = RoadConstants.ROAD_SNAP_SPLIT_THRESHOLD;
    static final int MIN_RUN = RoadConstants.ROAD_SNAP_MIN_RUN_LENGTH;
    static final int GRID_SHIFT = RoadConstants.ROAD_SNAP_GRID_SHIFT;
    static final int GRID_CELL_SIZE = 1 << GRID_SHIFT;
    static final int GRID_SEARCH_RADIUS = Math.max(1,
            (Math.max(SNAP_THRESHOLD, SPLIT_THRESHOLD) + GRID_CELL_SIZE - 1) / GRID_CELL_SIZE);
    static final int ENDPOINT_RUN_MAX_OFFSET = 12;
    static final int MAX_TARGET_INDEX_STEP = 4;
    static final int MAX_REPEATED_TARGETS = 2;
    static final int JUNCTION_ANCHOR_SEGMENTS = 10;
    static final int MAX_TUNNEL_JUNCTION_ANCHOR_SEGMENTS = 64;
    /** 隧道路口允许的初始高度偏差有上界，后续接坡仍须校验。 */
    static final int MAX_TUNNEL_JUNCTION_GRADE_DELTA = 8;
    /** 近平行接近允许有限短接后复用，不能只因距离近就吞掉次路。 */
    static final int MAX_APPROACH_CONNECTOR_DISTANCE = SNAP_THRESHOLD;
    /** 足够长且同向的走廊才判复用，避免偶然交叉被当作重复路。 */
    static final int OVERLAP_MERGE_MIN_RUN = 6;
    /**
     * 建筑缺口与接坡可能将一条共用走廊分成多个窗口，每轮严格缩短施工长度并限制扩展次数。
     */
    static final int MAX_REUSE_WINDOWS_PER_PAIR = 8;
    /** 每轮复用至少缩短一格施工长度，避免取整噪声触发无收益的重复扩展。 */
    static final double CONSTRUCTION_LENGTH_MIN_IMPROVEMENT = 1.0D;
    // 合并中段可以带短的真实横向连接，其距离采用现有安全吸附范围。

    static final int OVERLAP_MERGE_MAX_DISTANCE = SNAP_THRESHOLD;
    static final double OVERLAP_MERGE_MIN_DIRECTION_DOT = 0.75D;
    /** 并排走廊航向使用的多点样本数。 */
    static final int PARALLEL_CORRIDOR_HEADING_SAMPLES = 5;
    /** 共享段允许有限离群站，避免单站偏移否定长段；真正交叉仍有大部分站超距。 */
    static final double PARALLEL_CORRIDOR_OUTLIER_FRACTION = 0.1D;
    static final long SNAP_DIST2 = (long) SNAP_THRESHOLD * SNAP_THRESHOLD;
    static final long SPLIT_DIST2 = (long) SPLIT_THRESHOLD * SPLIT_THRESHOLD;
    /** 包围盒只提前排除明显超出最大吸附范围的路对，实际连接仍用精确规则。 */
    static final int SPATIAL_REJECT_MARGIN = SNAP_THRESHOLD * 4;
    public static void snapAroundConnection(ServerLevel level, BlockPos from, BlockPos to) {
        net.shiroha233.roadweaver.pathlogic.junction.StoredRoadJunctionCoordinator.snapAroundConnection(level, from, to);
    }

    public static CompletableFuture<Void> snapAroundConnectionAsync(ServerLevel level, BlockPos from, BlockPos to) {
        return net.shiroha233.roadweaver.pathlogic.junction.StoredRoadJunctionCoordinator.snapAroundConnectionAsync(level, from, to);
    }

    /** 从已降高的洞内接点向外平缓接回，离开洞段即停止。 */
    static void smoothTunnelBoundary(List<Integer> targetY, RoadData road, int boundary, int direction,
            int transitionSegments) {
        if (boundary < 0 || boundary >= targetY.size()) return;
        int previous = boundary;
        for (int distance = 1, index = boundary + direction;
                distance <= Math.max(JUNCTION_ANCHOR_SEGMENTS, transitionSegments)
                        && index >= 0 && index < targetY.size();
                distance++, index += direction) {
            if (!isIndexInSpan(road, index, SpanType.TUNNEL)) break;
            int current = targetY.get(index);
            int previousValue = targetY.get(previous);
            if (current <= previousValue + 1) break;
            targetY.set(index, previousValue + 1);
            previous = index;
        }
    }

    public static boolean preferReuseCandidate(RoadData candidate, RoadData existing) {
        if (candidate == null) return false;
        if (existing == null) return true;
        int candidateReuse = JunctionTrimOps.networkReuseStationCount(candidate);
        int existingReuse = JunctionTrimOps.networkReuseStationCount(existing);
        if (candidateReuse != existingReuse) return candidateReuse > existingReuse;
        return JunctionTrimOps.ordinaryConstructionLength(candidate) < JunctionTrimOps.ordinaryConstructionLength(existing);
    }

    static List<Integer> repairTunnelGradeJoins(RoadData road, List<Integer> targetY) {
        List<Integer> repaired = new ArrayList<>(targetY);
        for (int i = 1; i < repaired.size(); i++) {
            if (!isIndexInSpan(road, i - 1, SpanType.TUNNEL)
                    || !isIndexInSpan(road, i, SpanType.TUNNEL)) continue;
            int delta = repaired.get(i) - repaired.get(i - 1);
            if (Math.abs(delta) > RoadConstants.MAX_HEIGHT_STEP) {
                repaired.set(i, repaired.get(i - 1) + Integer.signum(delta) * RoadConstants.MAX_HEIGHT_STEP);
            }
        }
        return List.copyOf(repaired);
    }

    /** 移除完全等价的跨度，保留其它元数据。 */
    public static RoadData deduplicateExactSpans(RoadData road) {
        if (road == null || road.spans() == null || road.spans().size() < 2
                || road.roadSegmentList() == null || road.roadSegmentList().isEmpty()) return road;
        var indices = roadIndex(road).stations;
        Set<String> seen = new HashSet<>();
        List<RoadSpan> unique = new ArrayList<>(road.spans().size());
        boolean changed = false;
        for (RoadSpan span : road.spans()) {
            if (span == null || span.start() == null || span.end() == null || span.type() == null) {
                unique.add(span);
                continue;
            }
            Integer start = indices.find(span.start());
            Integer end = indices.find(span.end());
            if (start == null || end == null) {
                unique.add(span);
                continue;
            }
            String key = span.type() + ":" + Math.min(start, end) + ":" + Math.max(start, end);
            if (seen.add(key)) {
                unique.add(span);
            } else {
                changed = true;
            }
        }
        if (!changed) return road;
        LOGGER.info("【已删除重复的路口跨度记录】 " + "RoadWeaver removed duplicate junction span records owners={} -> {} removed={}",
                road.ownerA2dKey(), road.ownerB2dKey(), road.spans().size() - unique.size());
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                road.roadSegmentList(), unique, road.targetY(), road.ownerA2dKey(), road.ownerB2dKey());
    }

    /** NETWORK_REUSE已归属主路；删除次路对应物理跨度，避免复制桥面、桥墩或洞体。 */
    public static RoadData enforceNetworkReuseConstructionOwnership(RoadData road) {
        return enforceNetworkReuseConstructionOwnership(road, null);
    }

    public static RoadData enforceNetworkReuseConstructionOwnership(RoadData road, RoadData owner) {
        if (road == null || owner == null || road.spans().isEmpty() || owner.spans().isEmpty()) return road;
        if (road.spans().stream().noneMatch(span -> span.type() == SpanType.NETWORK_REUSE)) return road;
        var index = roadIndex(road);
        var reused = index.spanMask(SpanType.NETWORK_REUSE);
        var primary = roadIndex(owner);
        List<RoadSpan> retained = new ArrayList<>(road.spans().size());
        for (RoadSpan span : road.spans()) {
            // 桥的所有权由完整桥面和桥墩另行核对。隧道、短跨只扣除已由同层主路接手的站。
            if (span.type() != SpanType.TUNNEL && span.type() != SpanType.ROAD_CROSSING) {
                retained.add(span);
                continue;
            }
            Integer start = index.stations.find(span.start());
            Integer end = index.stations.find(span.end());
            if (start == null || end == null) {
                retained.add(span);
                continue;
            }
            int step = start <= end ? 1 : -1;
            var segments = road.roadSegmentList();
            BlockPos first = null;
            for (int i = start; ; i += step) {
                BlockPos center = segments.get(i).middlePos();
                Integer other = reused[i] ? primary.stations.find(center) : null;
                if (other != null && primary.inSpan(other, span.type())
                        && EndpointApproachConnector.targetAt(road, i) == EndpointApproachConnector.targetAt(owner, other)) {
                    if (first != null) retained.add(span.retainedBetween(first, segments.get(i - step).middlePos()));
                    first = null;
                } else if (first == null) {
                    first = center;
                }
                if (i == end) {
                    if (first != null) retained.add(span.retainedBetween(first, center));
                    break;
                }
            }
        }
        if (retained.equals(road.spans())) return road;
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                road.roadSegmentList(), retained, road.targetY(), road.ownerA2dKey(), road.ownerB2dKey());
    }

    /** 安全读取物理跨度标记。 */
    static boolean isSpecial(boolean[] mask, int index) {
        return mask != null && index >= 0 && index < mask.length && mask[index];
    }

    static boolean directionCompatible(List<RoadSegmentPlacement> first, int firstIndex,
                                               List<RoadSegmentPlacement> second, int secondIndex) {
        double[] firstDirection = segmentDirection(first, firstIndex);
        double[] secondDirection = segmentDirection(second, secondIndex);
        if (firstDirection == null || secondDirection == null) return true;
        double dot = Math.abs(firstDirection[0] * secondDirection[0] + firstDirection[1] * secondDirection[1]);
        return dot > 0.3D;
    }

    /** 长短差异大时使用首尾单位方向，不能把逐站对应强套不同长度区间。 */
    static double[] chordDirection(List<RoadSegmentPlacement> segments, int from, int to) {
        if (segments == null || from < 0 || to >= segments.size() || from >= to) return null;
        RoadSegmentPlacement a = segments.get(from);
        RoadSegmentPlacement b = segments.get(to);
        if (a == null || b == null || a.middlePos() == null || b.middlePos() == null) return null;
        double dx = b.middlePos().getX() - a.middlePos().getX();
        double dz = b.middlePos().getZ() - a.middlePos().getZ();
        double length = Math.hypot(dx, dz);
        return length < 1.0D ? null : new double[]{dx / length, dz / length};
    }

    static double[] segmentDirection(List<RoadSegmentPlacement> segments, int index) {
        int previous = Math.max(0, index - 2);
        int next = Math.min(segments.size() - 1, index + 2);
        if (previous == next) return null;
        BlockPos a = segments.get(previous).middlePos();
        BlockPos b = segments.get(next).middlePos();
        double dx = b.getX() - a.getX();
        double dz = b.getZ() - a.getZ();
        double length = Math.hypot(dx, dz);
        if (length < 1.0D) return null;
        return new double[]{dx / length, dz / length};
    }

    static List<int[]> extractRuns(int[] snapTarget, int size) {
        List<int[]> runs = new ArrayList<>();
        int runStart = -1;
        for (int i = 0; i < size; i++) {
            if (snapTarget[i] >= 0) {
                if (runStart < 0) runStart = i;
            } else {
                if (runStart >= 0 && i - runStart >= MIN_RUN) runs.add(new int[]{runStart, i - 1});
                runStart = -1;
            }
        }
        if (runStart >= 0 && size - runStart >= MIN_RUN) runs.add(new int[]{runStart, size - 1});
        return runs;
    }

    static List<int[]> extractJunctionRuns(RoadData primary,
                                                   RoadData secondary,
                                                   int[] targets) {
        List<int[]> runs = new ArrayList<>();
        int runStart = -1;
        int previousTarget = -1;
        for (int i = 0; i < targets.length; i++) {
            boolean close = NetworkReuseMerger.junctionNear(primary, secondary, targets, i)
                    && (previousTarget < 0 || Math.abs(targets[i] - previousTarget) <= MAX_TARGET_INDEX_STEP)
                    && directionCompatible(secondary.roadSegmentList(), i,
                    primary.roadSegmentList(), targets[i]);
            if (close) {
                if (runStart < 0) runStart = i;
                previousTarget = targets[i];
            } else if (runStart >= 0) {
                if (i - runStart >= OVERLAP_MERGE_MIN_RUN) runs.add(new int[]{runStart, i - 1});
                runStart = -1;
                previousTarget = -1;
            }
        }
        if (runStart >= 0 && targets.length - runStart >= OVERLAP_MERGE_MIN_RUN) {
            runs.add(new int[]{runStart, targets.length - 1});
        }
        return runs;
    }

    /** 网格只依赖冻结的中心XZ；弱身份键避免线程池长期持有整条道路。 */
    static final ThreadLocal<WeakIdentityCache<RoadData, SegmentGrid>> GRID_CACHE =
            ThreadLocal.withInitial(() -> new WeakIdentityCache<>(512));

    static SegmentGrid buildGrid(RoadData road, boolean[] excluded) {
        if (excluded != null) return buildGridUncached(road, excluded);
        WeakIdentityCache<RoadData, SegmentGrid> cache = GRID_CACHE.get();
        SegmentGrid cached = cache.get(road);
        if (cached != null) return cached;
        if (cache.size() >= ROAD_INDEX_CACHE_CAP) cache.clear();
        SegmentGrid built = buildGridUncached(road, null);
        cache.put(road, built);
        return built;
    }

    static SegmentGrid buildGridUncached(RoadData road, boolean[] excluded) {
        SegmentGrid grid = new SegmentGrid();
        List<RoadSegmentPlacement> segments = road.roadSegmentList();
        if (segments == null) return grid;
        for (int i = 0; i < segments.size(); i++) {
            if (excluded != null && i < excluded.length && excluded[i]) continue;
            RoadSegmentPlacement segment = segments.get(i);
            if (segment == null || segment.middlePos() == null) continue;
            BlockPos pos = segment.middlePos();
            grid.add(gridKey(pos.getX() >> GRID_SHIFT, pos.getZ() >> GRID_SHIFT), i, pos);
        }
        return grid;
    }

    static boolean[] specialSpanMask(RoadData road) {
        List<RoadSegmentPlacement> segments = road.roadSegmentList();
        boolean[] special = new boolean[segments.size()];
        if (road.spans() == null || road.spans().isEmpty()) return special;
        var indices = roadIndex(road).stations;
        for (RoadSpan span : road.spans()) {
            if (span == null || span.start() == null || span.end() == null) continue;
            if (span.type() != SpanType.BRIDGE
                    && span.type() != SpanType.ROAD_CROSSING
                    && span.type() != SpanType.CULVERT
                    && span.type() != SpanType.JUNCTION_ANCHOR
                    && span.type() != SpanType.TUNNEL_JUNCTION
                    && span.type() != SpanType.NETWORK_REUSE
                    && span.type() != SpanType.PROTECTED_GAP) continue;
            Integer start = indices.find(span.start());
            Integer end = indices.find(span.end());
            if (start == null || end == null) continue;
            for (int i = Math.min(start, end); i <= Math.max(start, end); i++) special[i] = true;
        }
        return special;
    }

    /**
     * 新路口锚点排除物理水跨度；缺口和已有复用可作为共用中段证据，锚点另行检查安全性。
     */
    static boolean[] junctionBlockedSpanMask(RoadData road) {
        if (road == null) return new boolean[0];
        // 涵洞也有必须保留的水道与两岸接坡，不能在共线区间被普通路合并掉。
        var index = roadIndex(road);
        boolean[] bridge = index.spanMask(SpanType.BRIDGE);
        boolean[] crossing = index.spanMask(SpanType.ROAD_CROSSING);
        boolean[] culvert = index.spanMask(SpanType.CULVERT);
        boolean[] blocked = new boolean[bridge.length];
        for (int i = 0; i < blocked.length; i++) blocked[i] = bridge[i] || crossing[i] || culvert[i];
        return blocked;
    }

    static List<RoadSpan> filterSpansByRetainedSegments(List<RoadSpan> spans,
                                                                 List<RoadSegmentPlacement> retainedSegments) {
        if (spans == null || spans.isEmpty()) return List.of();
        Set<Long> retained = new HashSet<>();
        for (RoadSegmentPlacement segment : retainedSegments) {
            if (segment != null && segment.middlePos() != null) retained.add(xzKey(segment.middlePos()));
        }
        List<RoadSpan> result = new ArrayList<>();
        for (RoadSpan span : spans) {
            if (span == null || span.start() == null || span.end() == null) continue;
            if (retained.contains(xzKey(span.start())) && retained.contains(xzKey(span.end()))) result.add(span);
        }
        return result;
    }

    /** 索引读取冻结的中心与跨度；派生值不反向持有道路键，弱键回收后可安全重建。 */
    static final int ROAD_INDEX_CACHE_CAP = 512;
    static final ThreadLocal<WeakIdentityCache<RoadData, RoadIndex>> ROAD_INDEX_CACHE =
            ThreadLocal.withInitial(() -> new WeakIdentityCache<>(512));

    static RoadIndex roadIndex(RoadData road) {
        WeakIdentityCache<RoadData, RoadIndex> cache = ROAD_INDEX_CACHE.get();
        RoadIndex view = cache.get(road);
        if (view == null) {
            if (cache.size() >= ROAD_INDEX_CACHE_CAP) cache.clear();
            view = new RoadIndex(road);
            cache.put(road, view);
        }
        return view;
    }

    static boolean isIndexInSpan(RoadData road, int index, SpanType type) {
        if (road == null || type == null) return false;
        return roadIndex(road).inSpan(index, type);
    }

    static boolean isTunnelJunctionPair(RoadData first, int firstIndex,
                                                 RoadData second, int secondIndex) {
        return (isIndexInSpan(first, firstIndex, SpanType.TUNNEL)
                || isIndexInSpan(first, firstIndex, SpanType.TUNNEL_JUNCTION))
                && (isIndexInSpan(second, secondIndex, SpanType.TUNNEL)
                || isIndexInSpan(second, secondIndex, SpanType.TUNNEL_JUNCTION));
    }

    static boolean isTunnelGradeTransitionPair(RoadData first, int firstIndex,
                                                         RoadData second, int secondIndex) {
        return isTunnelJunctionPair(first, firstIndex, second, secondIndex)
                || isIndexInSpan(first, firstIndex, SpanType.TUNNEL)
                || isIndexInSpan(first, firstIndex, SpanType.TUNNEL_JUNCTION)
                || isIndexInSpan(second, secondIndex, SpanType.TUNNEL)
                || isIndexInSpan(second, secondIndex, SpanType.TUNNEL_JUNCTION);
    }

    static boolean isTunnelAt(RoadData road, int index) {
        return road != null && (isIndexInSpan(road, index, SpanType.TUNNEL)
                || isIndexInSpan(road, index, SpanType.TUNNEL_JUNCTION));
    }

    static boolean isTunnelBoundaryNear(RoadData road, int index) {
        if (!isTunnelAt(road, index) || road.spans() == null) return false;
        var indices = roadIndex(road).stations;
        for (RoadSpan span : road.spans()) {
            if (span == null || span.type() != SpanType.TUNNEL
                    || span.start() == null || span.end() == null) continue;
            Integer start = indices.find(span.start());
            Integer end = indices.find(span.end());
            if (start == null || end == null) continue;
            if (Math.min(Math.abs(index - start), Math.abs(index - end)) <= 2) return true;
        }
        return false;
    }

    /** 坡差所需过渡窗按实际高度扩展且封顶，避免畸形输入造成无限隧道重写。 */
    static int requiredTunnelAnchorSegments(int primaryY, int secondaryY) {
        int delta = Math.abs(primaryY - secondaryY);
        return Math.min(MAX_TUNNEL_JUNCTION_ANCHOR_SEGMENTS,
                Math.max(JUNCTION_ANCHOR_SEGMENTS, delta + 2));
    }

    /** 依据两侧道路的隧道角色取得接坡限制。 */
    static int tunnelGradeLimit(RoadData first, int firstIndex,
                                         RoadData second, int secondIndex) {
        int delta = Math.abs(EndpointApproachConnector.targetAt(first, firstIndex) - EndpointApproachConnector.targetAt(second, secondIndex));
        return Math.min(MAX_TUNNEL_JUNCTION_ANCHOR_SEGMENTS,
                Math.max(MAX_TUNNEL_JUNCTION_GRADE_DELTA, delta));
    }

    static boolean gradeCompatibleAtJunction(RoadData first, int firstIndex,
                                                      RoadData second, int secondIndex,
                                                      int horizontalDistance) {
        int delta = Math.abs(EndpointApproachConnector.targetAt(first, firstIndex) - EndpointApproachConnector.targetAt(second, secondIndex));
        if (isTunnelGradeTransitionPair(first, firstIndex, second, secondIndex)) {
            return delta <= Math.min(MAX_TUNNEL_JUNCTION_ANCHOR_SEGMENTS,
                    Math.max(horizontalDistance, tunnelGradeLimit(first, firstIndex, second, secondIndex)));
        }
        return delta <= horizontalDistance;
    }

    static boolean isSafeJunctionIndex(RoadData road, int index) {
        if (road == null || index < 0 || index >= road.roadSegmentList().size()) return false;
        if (isIndexInSpan(road, index, SpanType.BRIDGE)
                || isIndexInSpan(road, index, SpanType.ROAD_CROSSING)
                || isIndexInSpan(road, index, SpanType.CULVERT)
                || isIndexInSpan(road, index, SpanType.NETWORK_REUSE)
                || isIndexInSpan(road, index, SpanType.PROTECTED_GAP)) return false;
        if (!isIndexInSpan(road, index, SpanType.TUNNEL)) return true;
        if (isIndexInSpan(road, index, SpanType.TUNNEL_JUNCTION)) return true;

        var indices = roadIndex(road).stations;
        for (RoadSpan span : road.spans()) {
            if (span == null || span.type() != SpanType.TUNNEL
                    || span.start() == null || span.end() == null) continue;
            Integer start = indices.find(span.start());
            Integer end = indices.find(span.end());
            if (start != null && end != null && (index == start || index == end)) return true;
        }
        return false;
    }

    static void addSpansForRetainedSegments(List<RoadSpan> target,
                                                    List<RoadSpan> source,
                                                    List<RoadSegmentPlacement> retainedSegments) {
        if (target == null || source == null || source.isEmpty() || retainedSegments == null) return;
        Set<Long> retained = new HashSet<>();
        for (RoadSegmentPlacement segment : retainedSegments) {
            if (segment != null && segment.middlePos() != null) retained.add(xzKey(segment.middlePos()));
        }
        for (RoadSpan span : source) {
            if (span == null || span.start() == null || span.end() == null
                    || !retained.contains(xzKey(span.start())) || !retained.contains(xzKey(span.end()))) continue;
            boolean duplicate = target.stream().anyMatch(existing -> existing != null
                    && existing.type() == span.type()
                    && xzKey(existing.start()) == xzKey(span.start())
                    && xzKey(existing.end()) == xzKey(span.end()));
            if (!duplicate) target.add(span);
        }
    }

    static void addClippedOwnerSpans(List<RoadSpan> target,
                                             RoadData owner,
                                             int ownerFrom,
                                             int ownerTo,
                                             List<RoadSegmentPlacement> retained) {
        if (target == null || owner == null || owner.spans() == null || retained == null) return;
        for (var span : JunctionTrimOps.retainSpans(owner, ownerFrom, ownerTo + 1)) {
            BlockPos start = JunctionConnector.nearestWithin(span.start(), retained, SNAP_THRESHOLD);
            BlockPos end = JunctionConnector.nearestWithin(span.end(), retained, SNAP_THRESHOLD);
            if (start == null || end == null) continue;
            if ((span.type() == SpanType.PROTECTED_GAP || span.type() == SpanType.NETWORK_REUSE)
                    && (!span.start().equals(start) || !span.end().equals(end))) continue;
            var clipped = span.retainedBetween(start, end);
            if (!target.contains(clipped)) target.add(clipped);
        }
    }

    static long posKey(int x, int z) {
        return ((long) x << 32) | (z & 0xffffffffL);
    }

    static long gridKey(int x, int z) {
        return ((long) x << 32) | (z & 0xffffffffL);
    }

    static long dist2XZ(BlockPos first, BlockPos second) {
        long dx = (long) first.getX() - second.getX();
        long dz = (long) first.getZ() - second.getZ();
        return dx * dx + dz * dz;
    }

    record JunctionCandidate(int secondaryIndex, int primaryIndex) {
    }

    record ApproachBoundary(int secondaryIndex, int primaryIndex) {
    }

    record AnchorPlan(List<RoadSegmentPlacement> segments, List<Integer> targetY) {
    }

    static long xzKey(BlockPos pos) {
        return pos == null ? Long.MIN_VALUE : CoordKeys.blockXz(pos);
    }

    /** 包围盒只依赖冻结的站中心；按弱实例缓存减少扫描且不延长道路存活。 */
    static final ThreadLocal<WeakIdentityCache<RoadData, RoadBounds>> BOUNDS_CACHE =
            ThreadLocal.withInitial(() -> new WeakIdentityCache<>(512));

    /** 向捐赠路预筛提供同一中心包围盒，避免另一实现出现边界漂移。 */
    public static RoadBounds roadBounds(RoadData road) {
        if (road == null) return null;
        WeakIdentityCache<RoadData, RoadBounds> cache = BOUNDS_CACHE.get();
        if (cache.containsKey(road)) return cache.get(road);
        if (cache.size() >= ROAD_INDEX_CACHE_CAP) cache.clear();
        RoadBounds computed = RoadBounds.of(road);
        cache.put(road, computed);
        return computed;
    }

    /** 跨度掩码向合流只读共享，调用方不能原地修改数组。 */
    public static boolean[] spanMaskView(RoadData road, SpanType type) {
        if (road == null || type == null) return new boolean[0];
        return roadIndex(road).spanMask(type);
    }

    /** 路界限为站中心轴对齐盒，不等价于完整施工占地。 */
    public record RoadBounds(int minX, int minZ, int maxX, int maxZ) {
        static RoadBounds of(RoadData road) {
            if (road == null || road.roadSegmentList() == null) return null;
            int minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
            int maxX = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
            boolean any = false;
            for (RoadSegmentPlacement segment : road.roadSegmentList()) {
                if (segment == null || segment.middlePos() == null) continue;
                BlockPos position = segment.middlePos();
                minX = Math.min(minX, position.getX());
                maxX = Math.max(maxX, position.getX());
                minZ = Math.min(minZ, position.getZ());
                maxZ = Math.max(maxZ, position.getZ());
                any = true;
            }
            return any ? new RoadBounds(minX, minZ, maxX, maxZ) : null;
        }

        /** 盒间最大范数距离为零仅表示盒相交，不代表真实道路已相交。 */
        public int gap(RoadBounds other) {
            if (other == null) return Integer.MAX_VALUE;
            int dx = Math.max(0, Math.max(minX, other.minX) - Math.min(maxX, other.maxX));
            int dz = Math.max(0, Math.max(minZ, other.minZ) - Math.min(maxZ, other.maxZ));
            return Math.max(dx, dz);
        }
    }
}
