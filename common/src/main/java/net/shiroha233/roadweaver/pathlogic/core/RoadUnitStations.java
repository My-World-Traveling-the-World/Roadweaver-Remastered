/* 文件职责：在正式求坡前补齐单位施工站，保留原站身份和已约定的施工语义。 */
package net.shiroha233.roadweaver.pathlogic.core;
import net.shiroha233.roadweaver.core.model.CoordKeys;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;

final class RoadUnitStations {
    private RoadUnitStations() {}

    record Preparation(RoadData before, RoadData road) {}

    static List<RoadSegmentPlacement> normalize(List<RoadSegmentPlacement> source, int width) {
        return normalizeStations(source, width).segments();
    }

    static RoadData normalize(RoadData source) {
        return prepare(source).road();
    }

    static Preparation prepare(RoadData source) {
        var normalized = normalizeStations(source.roadSegmentList(), source.width());
        if (normalized.segments() == source.roadSegmentList()) {
            var canonical = canonicalize(source.roadSegmentList(), source.spans(), source.targetY());
            if (canonical.segments() == source.roadSegmentList()) return new Preparation(source, source);
            var road = copy(source, canonical.segments(), canonical.spans(), source.targetY());
            return new Preparation(road, road);
        }
        var heights = new ArrayList<Integer>(normalized.segments().size());
        for (int i = 0; i < source.roadSegmentList().size(); i++) {
            int height = source.targetY().get(i);
            heights.add(height);
            if (i + 1 == source.roadSegmentList().size()) break;
            int parts = normalized.originalIndices()[i + 1] - normalized.originalIndices()[i];
            int next = source.targetY().get(i + 1);
            for (int part = 1; part < parts; part++) {
                heights.add((int) Math.round(height + ((long) next - height) * part / (double) parts));
            }
        }
        if (ambiguousColumns(normalized.segments()).isEmpty()) {
            return new Preparation(source, copy(source, normalized.segments(), source.spans(), heights));
        }
        // 先在旧站序解析端点，再按显式插站映射重绑；新增站不能抢走旧跨度的三维端点。
        int[][] spanIndices = spanIndices(source.roadSegmentList(), source.spans(), source.targetY());
        var canonical = canonicalize(normalized.segments(), source.spans(), heights,
                remap(spanIndices, normalized.originalIndices()));
        var road = copy(source, canonical.segments(), canonical.spans(), heights);
        if (canonical.segments() == normalized.segments()) return new Preparation(source, road);
        var originals = new ArrayList<RoadSegmentPlacement>(source.roadSegmentList().size());
        for (int index : normalized.originalIndices()) originals.add(canonical.segments().get(index));
        // 恢复作用域必须以同一组规范后原站为基线，才能继续锁住真锚及保护区间。
        return new Preparation(copy(source, List.copyOf(originals), canonical.spans(), source.targetY()), road);
    }

    static RoadProfileRecovery.Profile canonicalize(RoadProfileRecovery.Profile profile) {
        var canonical = canonicalize(profile.segments(), profile.spans(), profile.heights());
        return canonical.segments() == profile.segments() ? profile
                : new RoadProfileRecovery.Profile(canonical.segments(), canonical.spans(), profile.heights(), profile.pavementMode());
    }

    private record Canonical(List<RoadSegmentPlacement> segments, List<RoadSpan> spans) {}

    private static Canonical canonicalize(List<RoadSegmentPlacement> segments,
            List<RoadSpan> spans, List<Integer> heights) {
        if (ambiguousColumns(segments).isEmpty()) return new Canonical(segments, spans);
        return canonicalize(segments, spans, heights, spanIndices(segments, spans, heights));
    }

    private static Canonical canonicalize(List<RoadSegmentPlacement> segments,
            List<RoadSpan> spans, List<Integer> heights, int[][] indices) {
        Set<Long> columns = ambiguousColumns(segments);
        if (columns.isEmpty()) return new Canonical(segments, spans);
        if (heights.size() != segments.size()) throw new IllegalArgumentException("跨度路层规范化缺少完整定稿高程");
        var result = new ArrayList<>(segments);
        var layersByHint = new HashMap<BlockPos, Integer>();
        var splitLayers = new HashSet<BlockPos>();
        boolean changed = false;
        for (int i = 0; i < segments.size(); i++) {
            var station = segments.get(i);
            if (!columns.contains(CoordKeys.blockXz(station.middlePos()))) continue;
            Integer previous = layersByHint.putIfAbsent(station.middlePos(), heights.get(i));
            if (previous != null && !previous.equals(heights.get(i))) splitLayers.add(station.middlePos());
            var center = station.middlePos().atY(heights.get(i));
            if (!center.equals(station.middlePos())) {
                result.set(i, new RoadSegmentPlacement(center, station.positions(), station.steepGrade(), station.openTunnelSide()));
                changed = true;
            }
        }
        var actualCounts = new HashMap<BlockPos, Integer>();
        for (var station : result) actualCounts.merge(station.middlePos(), 1, Integer::sum);
        var rebound = new ArrayList<RoadSpan>(spans.size());
        for (int i = 0; i < spans.size(); i++) {
            var span = spans.get(i);
            var start = result.get(indices[i][0]).middlePos();
            var end = result.get(indices[i][1]).middlePos();
            // 单点路口锚标记同层共享位置。同提示坐标分属不同定稿路层时仍不能选代表站。
            // 物理跨度及跨站锚必须唯一，内部同层重合继续交给完整路幅恢复。
            if (pointJunction(span)) {
                if (splitLayers.contains(span.start())) {
                    throw ambiguous(span.start(), indices[i][0], otherFirst(indices[i][0], indices[i][1], actualCounts, result));
                }
            } else {
                if (actualCounts.get(start) > 1) {
                    throw ambiguous(start, indices[i][0], otherFirst(indices[i][0], indices[i][1], actualCounts, result));
                }
                if (actualCounts.get(end) > 1) {
                    throw ambiguous(end, indices[i][1], otherFirst(indices[i][1], indices[i][0], actualCounts, result));
                }
            }
            changed |= !start.equals(span.start()) || !end.equals(span.end());
            rebound.add(start.equals(span.start()) && end.equals(span.end()) ? span
                    : new RoadSpan(start, end, span.type(), span.reason()));
        }
        if (!changed) return new Canonical(segments, spans);
        ProfileCandidateScope.rebindGradePermissions(segments, result);
        return new Canonical(List.copyOf(result), List.copyOf(rebound));
    }

    private static int otherFirst(int station, int partner, Map<BlockPos, Integer> counts,
            List<RoadSegmentPlacement> segments) {
        var center = segments.get(station).middlePos();
        if (counts.getOrDefault(center, 0) < 2) return -1;
        for (int i = 0; i < segments.size(); i++) {
            if (i != station && segments.get(i).middlePos().equals(center)) return i;
        }
        return partner >= 0 && partner != station ? partner : -1;
    }

    private static Set<Long> ambiguousColumns(List<RoadSegmentPlacement> segments) {
        var seen = new HashSet<BlockPos>();
        var columns = new HashSet<Long>();
        for (var station : segments) if (!seen.add(station.middlePos())) columns.add(CoordKeys.blockXz(station.middlePos()));
        return columns;
    }

    private static int[][] spanIndices(List<RoadSegmentPlacement> segments,
            List<RoadSpan> spans, List<Integer> heights) {
        var identities = new IdentityHashMap<BlockPos, Integer>();
        var exact = new HashMap<BlockPos, List<Integer>>();
        var columns = new HashMap<Long, List<Integer>>();
        for (int i = 0; i < segments.size(); i++) {
            var center = segments.get(i).middlePos();
            identities.merge(center, i, (previous, next) -> -1);
            exact.computeIfAbsent(center, ignored -> new ArrayList<>()).add(i);
            columns.computeIfAbsent(CoordKeys.blockXz(center), ignored -> new ArrayList<>()).add(i);
        }
        int[][] result = new int[spans.size()][2];
        for (int i = 0; i < spans.size(); i++) {
            var span = spans.get(i);
            var shared = pointJunction(span) ? exact.get(span.start()) : null;
            if (shared != null) {
                // NBT 重开后对象身份已丢失，同层条件由规范化后的完整站序统一复核。
                result[i][0] = result[i][1] = shared.getFirst();
            } else {
                result[i][0] = stationIndex(span.start(), identities, exact, columns, heights);
                result[i][1] = stationIndex(span.end(), identities, exact, columns, heights);
            }
        }
        return result;
    }

    private static boolean pointJunction(RoadSpan span) {
        return span.type() == SpanType.JUNCTION_ANCHOR && span.start().equals(span.end());
    }

    private static int stationIndex(BlockPos endpoint, IdentityHashMap<BlockPos, Integer> identities,
            Map<BlockPos, List<Integer>> exact, Map<Long, List<Integer>> columns, List<Integer> heights) {
        // 首轮提取的端点仍持有原站坐标引用，仅在规范化前用它消解同提示高度的不同路腿。
        Integer identity = identities.get(endpoint);
        if (identity != null) {
            if (identity < 0) throw ambiguous(endpoint, -1);
            return identity;
        }
        var matches = exact.get(endpoint);
        if (matches == null) matches = columns.get(CoordKeys.blockXz(endpoint));
        if (matches != null && matches.size() > 1) {
            var finalHeightMatches = matches.stream()
                    .filter(index -> index < heights.size() && heights.get(index) == endpoint.getY()).toList();
            if (finalHeightMatches.size() == 1) return finalHeightMatches.getFirst();
        }
        if (matches == null || matches.size() != 1) {
            throw ambiguous(endpoint, -1);
        }
        return matches.getFirst();
    }

    private static int[][] remap(int[][] indices, int[] originalIndices) {
        int[][] result = new int[indices.length][2];
        for (int i = 0; i < indices.length; i++) {
            result[i][0] = originalIndices[indices[i][0]];
            result[i][1] = originalIndices[indices[i][1]];
        }
        return result;
    }

    private static RoadData copy(RoadData source, List<RoadSegmentPlacement> segments,
            List<RoadSpan> spans, List<Integer> heights) {
        return new RoadData(source.width(), source.roadType(), source.materials(), source.slabMaterials(),
                segments, spans, heights, source.ownerA2dKey(), source.ownerB2dKey());
    }

    private static ProfileConflict.Rejected ambiguous(BlockPos center, int station) {
        return ambiguous(center, station, -1);
    }

    private static ProfileConflict.Rejected ambiguous(BlockPos center, int station, int limitingStation) {
        Road.LOGGER.warn("【单位施工站路层无法用存档坐标唯一表示，拒绝候选】 [ROAD-PROFILE-UNIT] result=ambiguous_span station={} pos={}",
                station, center);
        return new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.NO_FEASIBLE_PROFILE,
                station, limitingStation, center.getY(), center.getY(), center));
    }

    private record Normalized(List<RoadSegmentPlacement> segments, int[] originalIndices) {}

    private static Normalized normalizeStations(List<RoadSegmentPlacement> source, int width) {
        int[] originalIndices = new int[source.size()];
        boolean sparse = false;
        for (int i = 1; i < source.size(); i++) {
            BlockPos previous = source.get(i - 1).middlePos(), current = source.get(i).middlePos();
            int distance = Math.max(Math.abs(current.getX() - previous.getX()), Math.abs(current.getZ() - previous.getZ()));
            originalIndices[i] = originalIndices[i - 1] + Math.max(1, distance);
            sparse |= distance > 1;
        }
        if (!sparse) return new Normalized(source, originalIndices);
        var centers = source.stream().map(RoadSegmentPlacement::middlePos).toList();
        var dense = PathPostProcessor.densifyStationGaps(centers, 1);
        var rasterized = PathPostProcessor.rasterizeStations(dense, width);
        if (rasterized == null || rasterized.size() != dense.size()) {
            throw new IllegalArgumentException("单位施工站与横断面数量不一致");
        }
        var result = new ArrayList<>(rasterized);
        for (int i = 0; i < source.size(); i++) {
            var station = source.get(i);
            result.set(originalIndices[i], station);
            if (i + 1 == source.size()) break;
            var next = source.get(i + 1);
            // 只在同一条已授权路腿内延续标记，不能因加站扩大整格许可或把开敞侧翻到另一边。
            boolean steep = station.steepGrade() && next.steepGrade();
            int openSide = station.openTunnelSide() == next.openTunnelSide() ? station.openTunnelSide() : 0;
            for (int index = originalIndices[i] + 1; index < originalIndices[i + 1]; index++) {
                var added = result.get(index);
                result.set(index, new RoadSegmentPlacement(added.middlePos(), added.positions(), steep, openSide));
            }
        }
        // 新站的Y仅是沿线提示；正式TargetTerrainInputs会精采新增中心与路幅，不能当成地形证据。
        return new Normalized(List.copyOf(result), originalIndices);
    }
}
