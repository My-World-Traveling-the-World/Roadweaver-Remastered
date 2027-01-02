/* 文件职责：道路完整数据（宽度、类型、材料、分段、跨度、目标高度）。 */
package net.shiroha233.roadweaver.core.model;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.HashMap;
import java.util.Arrays;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.shiroha233.roadweaver.core.constants.RoadConstants;

/**
 * 道路完整数据（宽度、类型、材料、分段、跨度、目标高度）
 */
public record RoadData(
        int width,
        int roadType,
        List<BlockState> materials,
        List<BlockState> slabMaterials,
        List<RoadSegmentPlacement> roadSegmentList,
        List<RoadSpan> spans,
        List<Integer> targetY,
        long ownerA2dKey,
        long ownerB2dKey
) {
    public static final long NO_OWNER_2D = Long.MIN_VALUE;

    /** 目标高度是施工契约；外层列表和分站/跨度坐标均冻结，局部改线须创建一致的新道路。 */
    public RoadData {
        materials = List.copyOf(materials == null ? List.of() : materials);
        slabMaterials = List.copyOf(slabMaterials == null ? List.of() : slabMaterials);
        roadSegmentList = List.copyOf(roadSegmentList == null ? List.of() : roadSegmentList);
        spans = List.copyOf(spans == null ? List.of() : spans);
        targetY = List.copyOf(targetY == null ? List.of() : targetY);
    }

    public static final Codec<RoadData> CODEC = RecordCodecBuilder.create(instance ->
            instance.group(
                    Codec.INT.fieldOf("width").forGetter(RoadData::width),
                    Codec.INT.fieldOf("road_type").forGetter(RoadData::roadType),
                    BlockState.CODEC.listOf().fieldOf("materials").forGetter(RoadData::materials),
                    BlockState.CODEC.listOf().optionalFieldOf("slab_materials", new ArrayList<>()).forGetter(RoadData::slabMaterials),
                    RoadSegmentPlacement.CODEC.listOf().fieldOf("placements").forGetter(RoadData::roadSegmentList),
                    RoadSpan.CODEC.listOf().optionalFieldOf("spans", new ArrayList<>()).forGetter(RoadData::spans),
                    Codec.INT.listOf().optionalFieldOf("target_y", new ArrayList<>()).forGetter(RoadData::targetY),
                    Codec.LONG.optionalFieldOf("owner_a_2d", NO_OWNER_2D).forGetter(RoadData::ownerA2dKey),
                    Codec.LONG.optionalFieldOf("owner_b_2d", NO_OWNER_2D).forGetter(RoadData::ownerB2dKey)
            ).apply(instance, RoadData::new)
    );

    public boolean hasOwnerPair() {
        return ownerA2dKey != NO_OWNER_2D && ownerB2dKey != NO_OWNER_2D;
    }

    public boolean containsOwner(long owner2dKey) {
        return hasOwnerPair() && (ownerA2dKey == owner2dKey || ownerB2dKey == owner2dKey);
    }

    /** 比较持久连接的二维所有者，站点裁切和实际施工高度不改变连接身份。 */
    public boolean hasSameOwnerPair(RoadData other) {
        return other != null && hasOwnerPair() && other.hasOwnerPair()
                && containsOwner(other.ownerA2dKey) && containsOwner(other.ownerB2dKey);
    }

    public long sharedOwnerWith(RoadData other) {
        if (other == null || !hasOwnerPair() || !other.hasOwnerPair()) return NO_OWNER_2D;
        if (other.containsOwner(ownerA2dKey)) return ownerA2dKey;
        if (other.containsOwner(ownerB2dKey)) return ownerB2dKey;
        return NO_OWNER_2D;
    }

    public boolean hasProtectedGap() {
        return spans.stream().anyMatch(span -> span != null && span.type() == SpanType.PROTECTED_GAP);
    }

    /** 按施工站序归并已交付的缺口；同一原因重叠的站只计一次。 */
    public Map<String, BitSet> protectedStationsByReason() {
        var indices = RoadSpanStationIndex.constructionMatch(
                roadSegmentList.stream().map(RoadSegmentPlacement::middlePos).toList());
        var hits = new LinkedHashMap<String, BitSet>();
        for (var span : spans) {
            if (span.type() != SpanType.PROTECTED_GAP) continue;
            var from = indices.find(span.start());
            var to = indices.find(span.end());
            if (from == null || to == null) continue;
            var reason = span.reason().isBlank() ? "unspecified" : span.reason();
            hits.computeIfAbsent(reason, ignored -> new BitSet()).set(Math.min(from, to), Math.max(from, to) + 1);
        }
        return hits;
    }

    /** 取端点试接所需的保留段。只能裁掉指定原因的单个末端缺口，重叠工程和其他保护跨度必须保留。 */
    public RoadData withoutTerminalGap(boolean start, String reason, int maxStations) {
        if (!hasProtectedGap() || targetY.size() != roadSegmentList.size()) return this;
        int size = roadSegmentList.size();
        var centers = roadSegmentList.stream().map(RoadSegmentPlacement::middlePos).toList();
        var indices = RoadSpanStationIndex.constructionMatch(centers);
        for (var gap : spans) {
            if (gap.type() != SpanType.PROTECTED_GAP || !reason.equals(gap.reason())) continue;
            var a = indices.find(gap.start());
            var b = indices.find(gap.end());
            if (a == null || b == null) continue;
            if (start ? Math.min(a, b) != 0 : Math.max(a, b) != size - 1) continue;
            int from = start ? Math.max(a, b) + 1 : 0;
            int to = start ? size : Math.min(a, b);
            if (to - from < RoadConstants.MIN_ROAD_STATIONS || size - (to - from) > maxStations) return this;
            var remaining = new ArrayList<>(spans);
            remaining.remove(gap);
            for (var span : remaining) {
                var first = indices.find(span.start());
                var last = indices.find(span.end());
                if (first == null || last == null || Math.min(first, last) < from || Math.max(first, last) >= to) return this;
            }
            return new RoadData(width, roadType, materials, slabMaterials, roadSegmentList.subList(from, to),
                    remaining, targetY.subList(from, to), ownerA2dKey, ownerB2dKey);
        }
        return this;
    }

    public boolean hasNetworkReuse() {
        return spans.stream().anyMatch(span -> span.type() == SpanType.NETWORK_REUSE);
    }

    /** 重建剖面保留原站的施工标记，并按原站身份重绑上下层跨度。 */
    public RoadData withRebuiltProfile(List<RoadSegmentPlacement> placements, List<Integer> heights) {
        var rebuilt = new ArrayList<>(placements);
        var originalCenters = roadSegmentList.stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] originalHeights = new int[roadSegmentList.size()];
        for (int i = 0; i < originalHeights.length; i++) {
            // 旧分片允许省略 target_y，重建仍以原中心标高寻找同层的站。
            originalHeights[i] = i < targetY.size() ? targetY.get(i) : originalCenters.get(i).getY();
        }
        var originalIndex = RoadSpanStationIndex.firstMatch(originalCenters);
        var byColumn = new HashMap<Long, List<Integer>>();
        for (int i = 0; i < roadSegmentList.size(); i++) {
            byColumn.computeIfAbsent(CoordKeys.blockXz(originalCenters.get(i)), ignored -> new ArrayList<>()).add(i);
        }
        int[] remapped = new int[originalCenters.size()];
        Arrays.fill(remapped, -1);
        for (int i = 0; i < rebuilt.size(); i++) {
            var center = rebuilt.get(i).middlePos();
            var matches = byColumn.get(CoordKeys.blockXz(center));
            if (matches == null) continue;
            // 同列上下层都可能经过，按定稿高度找原站，不能把高层标记和跨度套到低层。
            int nearest = matches.getFirst();
            for (int candidate : matches) {
                if (Math.abs((long) originalHeights[candidate] - heights.get(i))
                        < Math.abs((long) originalHeights[nearest] - heights.get(i))) nearest = candidate;
            }
            remapped[nearest] = i;
            var base = roadSegmentList.get(nearest);
            var segment = rebuilt.get(i);
            rebuilt.set(i, new RoadSegmentPlacement(center, segment.positions(), base.steepGrade(), base.openTunnelSide()));
        }
        // 原站都在也可能在中间插入绕行。只有沿原线补站才能延续该路腿的断面和施工跨度。
        boolean[] retainedLeg = new boolean[remapped.length];
        for (int old = 0; old + 1 < remapped.length; old++) {
            int from = remapped[old], to = remapped[old + 1];
            if (from < 0 || to <= from || !followsOriginalLeg(rebuilt, from, to)) continue;
            retainedLeg[old] = true;
            var before = roadSegmentList.get(old);
            var after = roadSegmentList.get(old + 1);
            for (int i = from + 1; i < to; i++) {
                var segment = rebuilt.get(i);
                rebuilt.set(i, new RoadSegmentPlacement(segment.middlePos(), segment.positions(),
                        before.steepGrade() && after.steepGrade(),
                        before.openTunnelSide() == after.openTunnelSide() ? before.openTunnelSide() : 0));
            }
        }
        var remappedSpans = new ArrayList<RoadSpan>();
        for (var span : spans) {
            if (span == null || span.start() == null || span.end() == null) continue;
            var start = originalIndex.find(span.start());
            var end = originalIndex.find(span.end());
            if (start == null || end == null) continue;
            // 绕行可能只替换跨度的一部分。按原站序保留余段，不把保护缺口或借道延伸到新走廊。
            int step = start <= end ? 1 : -1;
            BlockPos first = null;
            for (int i = start; ; i += step) {
                if (remapped[i] >= 0 && first == null) first = rebuilt.get(remapped[i]).middlePos();
                if (first != null && (i == end || !retainedLeg[Math.min(i, i + step)])) {
                    remappedSpans.add(span.retainedBetween(first, rebuilt.get(remapped[i]).middlePos()));
                    first = null;
                }
                if (i == end) break;
            }
        }
        return new RoadData(width, roadType, materials, slabMaterials, rebuilt, remappedSpans, heights,
                ownerA2dKey, ownerB2dKey);
    }

    /** 与站距加密使用相同的平面取整方式，允许重建时单独调坡。 */
    private static boolean followsOriginalLeg(List<RoadSegmentPlacement> stations, int from, int to) {
        int parts = to - from;
        if (parts == 1) return true;
        var start = stations.get(from).middlePos();
        var end = stations.get(to).middlePos();
        int dx = end.getX() - start.getX(), dz = end.getZ() - start.getZ();
        if (parts > Math.max(Math.abs(dx), Math.abs(dz))) return false;
        for (int part = 1; part < parts; part++) {
            var point = stations.get(from + part).middlePos();
            if (point.getX() != start.getX() + Math.round((float) dx * part / parts)
                    || point.getZ() != start.getZ() + Math.round((float) dz * part / parts)) return false;
        }
        return true;
    }

}
