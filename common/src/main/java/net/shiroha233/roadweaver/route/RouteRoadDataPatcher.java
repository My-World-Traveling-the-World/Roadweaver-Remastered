/* 文件职责：把玩家手绘的路线叠加到管线算出的 RoadData 上 —— 只改走向/高度/桥隧，不动几何。
 *
 * 玩家控制权刻意限定为「中心线走向 + 高度 + 这段是路/桥/隧道」；
 * 宽度、曲线细化、避让结构属于引擎职责，不该让玩家手画。
 */
package net.shiroha233.roadweaver.route;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 按手绘类型和高程修订施工定稿。
 * 桥隧站锁定玩家高程，普通站取玩家与管线高程较低值后接坡。
 * 跨度保留保护缺口、路口与借道元数据，局部回退同时恢复管线高程和完整相交跨度。
 */
public final class RouteRoadDataPatcher {

    private static final Logger LOGGER = LoggerFactory.getLogger(RouteRoadDataPatcher.class);

    private RouteRoadDataPatcher() {
    }

    /**
     * 用玩家意图修补 RoadData。
     *
     * @param road    施工管线产出的道路数据
     * @param route   玩家原始路线
     * @param centers 施工分段中心（= {@code road.roadSegmentList()} 的 middlePos 列表）
     * @return 修补后的新实例；无法修补时返回原对象
     */
    public static RoadData patch(RoadData road, PlayerRoute route, List<BlockPos> centers) {
        if (road == null || route == null || route.isEmpty()) {
            return road;
        }
        List<RoadSegmentPlacement> placements = road.roadSegmentList();
        if (placements == null || placements.isEmpty()) {
            return road;
        }

        // 缺少同长度的中心列表时，从施工站恢复中心。
        List<BlockPos> actualCenters = centers;
        if (actualCenters == null || actualCenters.size() != placements.size()) {
            actualCenters = new ArrayList<>(placements.size());
            for (RoadSegmentPlacement p : placements) {
                actualCenters.add(p.middlePos());
            }
        }

        // 平滑时保留玩家高度；普通路段稍后与管线高程取较低值。
        List<BlockPos> smoothed = RouteSmoother.smooth(route, null);
        if (smoothed.isEmpty()) {
            smoothed = actualCenters;
        }

        // 每个施工中心对应一项类型和目标高程。
        List<RouteSegmentMapper.MappedSegment> mapped =
                RouteSegmentMapper.map(actualCenters, smoothed, route);
        if (mapped.size() != actualCenters.size()) {
            LOGGER.warn("【手绘路径与映射站数不一致，保留当前规划结果；玩家意图未应用】 " + "RoadWeaver player-route patch skipped: center/mapped size mismatch "
                            + "centers={} mapped={} route={} points={} "
                            + "(keeping pipeline result; player intent NOT applied)",
                    actualCenters.size(), mapped.size(), route.id(), route.pointCount());
            return road;
        }

        // ── ③ 覆盖 targetY ──
        List<Integer> originalY = road.targetY();
        List<Integer> patchedY = new ArrayList<>(actualCenters.size());
        for (int i = 0; i < actualCenters.size(); i++) {
            RouteSegmentMapper.MappedSegment m = mapped.get(i);
            if (m.heightFromPlayer()) {
                // 桥/隧道：玩家高度说了算（悬空/入地都是玩家本意）
                patchedY.add(m.targetY());
            } else {
                // 低于地面的手绘路允许下挖，高于地面的普通路仍贴地。
                int terrainY = targetAt(originalY, i, actualCenters.get(i).getY());
                patchedY.add(Math.min(m.targetY(), terrainY));
            }
        }

        // 桥隧每站均为固定锚点，普通站在现有高程范围内接坡。
        // 固定锚点无解时保留输入，由后续校验定位并局部恢复管线结果。
        boolean[] anchor = new boolean[actualCenters.size()];
        for (int i = 0; i < anchor.length && i < mapped.size(); i++) {
            anchor[i] = mapped.get(i).heightFromPlayer();
        }
        List<Integer> convergedY = convergeHeightProfile(patchedY, actualCenters.size(), anchor);

        // ── ⑤ 重建 spans：桥/隧道按玩家类型；路不产生 span ──
        List<RoadSpan> patchedSpans = buildPlayerSpans(actualCenters, mapped, road);

        return new RoadData(
                road.width(),
                road.roadType(),
                road.materials(),
                road.slabMaterials(),
                road.roadSegmentList(),
                patchedSpans,
                convergedY,
                road.ownerA2dKey(),
                road.ownerB2dKey()
        );
    }

    /** 固定玩家桥隧高程，普通路段在原始高程范围内接坡。无解时保留锚点供调用方局部回退。 */
    private static List<Integer> convergeHeightProfile(List<Integer> profile, int n, boolean[] anchor) {
        if (n <= 1 || profile.stream().anyMatch(java.util.Objects::isNull)) return new ArrayList<>(profile);
        int[] preferred = profile.stream().mapToInt(Integer::intValue).toArray();
        int minimum = java.util.Arrays.stream(preferred).min().orElse(0);
        int maximum = java.util.Arrays.stream(preferred).max().orElse(0);
        int[] lower = new int[preferred.length], upper = new int[preferred.length];
        java.util.Arrays.fill(lower, minimum);
        java.util.Arrays.fill(upper, maximum);
        for (int i = 0; i < preferred.length; i++) {
            if (anchor != null && i < anchor.length && anchor[i]) lower[i] = upper[i] = preferred[i];
        }
        return net.shiroha233.roadweaver.pathlogic.profile.ProfileFeasibility.project(
                preferred, lower, upper, MAX_STEP, -1)
                .map(values -> java.util.Arrays.stream(values).boxed().toList())
                .orElseGet(() -> new ArrayList<>(profile));
    }

    /** 每站允许的最大高度变化（与 {@code RoadDataValidator.MAX_HEIGHT_STEP} 一致）。 */
    private static final int MAX_STEP = 1;

    /**
     * 恢复失败站附近的管线结果，并扩展到两份定稿中所有相交跨度的完整闭包。
     * 窗口内同时替换高程与跨度，避免只恢复半座桥或保留已失效的手绘洞身。
     * 数据长度不一致或失败站无效时返回null，由调用方恢复整条管线结果。
     */
    public static RoadData revertRangeToPipeline(RoadData patched, RoadData pipeline, int index) {
        if (patched == null || pipeline == null) {
            return null;
        }
        List<Integer> patchedY = patched.targetY();
        List<Integer> pipelineY = pipeline.targetY();
        if (patchedY == null || pipelineY == null || patchedY.isEmpty()) {
            return null;
        }
        // 管线结果与 patch 结果必须同长，否则下标对不上（不同批次的数据）
        if (patchedY.size() != pipelineY.size()) {
            return null;
        }
        if (index < 0 || index >= patchedY.size()) {
            return null;
        }

        List<Integer> merged = new ArrayList<>(patchedY);
        int from = Math.max(0, index - REVERT_HALF_WINDOW);
        int to = Math.min(merged.size() - 1, index + REVERT_HALF_WINDOW);
        var centers = patched.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        var indices = net.shiroha233.roadweaver.core.model.RoadSpanStationIndex.firstMatch(centers);
        // 恢复窗口必须包含两份数据中与它相交的完整跨度，避免只还原半座桥或半条洞身。
        List<RoadSpan> affected = new ArrayList<>(patched.spans());
        affected.addAll(pipeline.spans());
        boolean expanded;
        do {
            expanded = false;
            for (RoadSpan span : affected) {
                Integer first = indices.find(span.start()), last = indices.find(span.end());
                if (first == null || last == null) continue;
                int low = Math.min(first, last), high = Math.max(first, last);
                if (high < from || low > to) continue;
                if (low < from || high > to) {
                    from = Math.min(from, low);
                    to = Math.max(to, high);
                    expanded = true;
                }
            }
        } while (expanded);
        for (int i = from; i <= to; i++) merged.set(i, pipelineY.get(i));
        List<RoadSpan> spans = new ArrayList<>();
        for (RoadSpan span : patched.spans()) {
            Integer first = indices.find(span.start()), last = indices.find(span.end());
            if (first == null || last == null || Math.max(first, last) < from || Math.min(first, last) > to) {
                spans.add(span);
            }
        }
        for (RoadSpan span : pipeline.spans()) {
            Integer first = indices.find(span.start()), last = indices.find(span.end());
            if (first != null && last != null && Math.max(first, last) >= from && Math.min(first, last) <= to
                    && !spans.contains(span)) spans.add(span);
        }
        return new RoadData(
                patched.width(),
                patched.roadType(),
                patched.materials(),
                patched.slabMaterials(),
                patched.roadSegmentList(),
                spans,
                merged,
                patched.ownerA2dKey(),
                patched.ownerB2dKey()
        );
    }

    /** 按段回退时向失败站点两侧扩展的站数。 */
    private static final int REVERT_HALF_WINDOW = 3;

    /** 安全取 targetY（长度不足时用 fallback）。 */
    private static int targetAt(List<Integer> list, int index, int fallback) {
        if (list == null || index < 0 || index >= list.size()) {
            return fallback;
        }
        Integer v = list.get(index);
        return v == null ? fallback : v;
    }

    /**
     * 生成玩家桥隧跨度，管线物理跨度仅裁去被覆盖的站，其他元数据全部保留。
     * 单站桥转为短跨路面，单站隧道仍输出洞身，以便施工掩码开启开挖。
     */
    private static List<RoadSpan> buildPlayerSpans(List<BlockPos> centers,
                                                   List<RouteSegmentMapper.MappedSegment> mapped,
                                                   RoadData road) {
        List<RoadSpan> out = new ArrayList<>();

        List<int[]> ranges = new ArrayList<>();
        int i = 0;
        while (i < mapped.size()) {
            RouteKind kind = mapped.get(i).kind();
            int start = i;
            while (i + 1 < mapped.size() && mapped.get(i + 1).kind() == kind) {
                i++;
            }
            int end = i;

            SpanType type = switch (kind) {
                case BRIDGE -> SpanType.BRIDGE;
                case TUNNEL -> SpanType.TUNNEL;
                case ROAD -> null;      // 路不产生玩家 span
            };
            if (start == end && type == SpanType.BRIDGE) type = SpanType.ROAD_CROSSING;
            if (type != null) {
                out.add(new RoadSpan(centers.get(start), centers.get(end), type));
                ranges.add(new int[]{start, end});
            }
            i++;
        }

        // 玩家只覆盖桥隧类型。保护缺口、路口和既有路网的复用证据必须完整传给施工。
        Map<BlockPos, Integer> indexOf = new HashMap<>();
        for (int k = 0; k < centers.size(); k++) indexOf.putIfAbsent(centers.get(k), k);
        for (RoadSpan span : road.spans()) {
            if (span.type() != SpanType.BRIDGE && span.type() != SpanType.TUNNEL) {
                out.add(span);
                continue;
            }
            appendUncovered(out, span, centers, indexOf, ranges);
        }
        return out;
    }

    private static void appendUncovered(List<RoadSpan> out, RoadSpan span, List<BlockPos> centers,
                                        Map<BlockPos, Integer> indexOf, List<int[]> ranges) {
        Integer a = indexOf.get(span.start()), b = indexOf.get(span.end());
        if (a == null || b == null || ranges.isEmpty()) {
            out.add(span);
            return;
        }
        // 按站序取闭区间差集。边缘相交只能改动相交站，其余部分保持原有方向。
        int first = Math.min(a, b), last = Math.max(a, b), cursor = first;
        for (int[] range : ranges) {
            if (range[1] < cursor) continue;
            if (range[0] > last) break;
            if (cursor < range[0]) addSlice(out, centers, cursor, range[0] - 1, span.type(), a > b);
            cursor = Math.max(cursor, range[1] + 1);
            if (cursor > last) return;
        }
        if (cursor == first) out.add(span);
        else addSlice(out, centers, cursor, last, span.type(), a > b);
    }

    private static void addSlice(List<RoadSpan> out, List<BlockPos> centers, int first, int last,
                                 SpanType type, boolean reverse) {
        if (first == last && type == SpanType.BRIDGE) type = SpanType.ROAD_CROSSING;
        out.add(new RoadSpan(centers.get(reverse ? last : first), centers.get(reverse ? first : last), type));
    }
}
