/* 文件职责：道路完整数据（宽度、类型、材料、分段、跨度、目标高度）。 */
package net.shiroha233.roadweaver.core.model;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import java.util.Arrays;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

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
        var remapped = new BlockPos[originalCenters.size()];
        int[] origins = new int[rebuilt.size()];
        Arrays.fill(origins, -1);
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
            origins[i] = nearest;
            remapped[nearest] = center;
            var base = roadSegmentList.get(nearest);
            var segment = rebuilt.get(i);
            rebuilt.set(i, new RoadSegmentPlacement(center, segment.positions(), base.steepGrade(), base.openTunnelSide()));
        }
        // 加密产生的新站只继承相邻同一条原路腿的共同标记，改线的新占地须重新定稿断面。
        for (int first = 0; first < origins.length; first++) {
            if (origins[first] >= 0) continue;
            int end = first;
            while (end + 1 < origins.length && origins[end + 1] < 0) end++;
            if (first > 0 && end + 1 < origins.length && origins[end + 1] == origins[first - 1] + 1) {
                var before = roadSegmentList.get(origins[first - 1]);
                var after = roadSegmentList.get(origins[end + 1]);
                for (int i = first; i <= end; i++) {
                    var segment = rebuilt.get(i);
                    rebuilt.set(i, new RoadSegmentPlacement(segment.middlePos(), segment.positions(),
                            before.steepGrade() && after.steepGrade(),
                            before.openTunnelSide() == after.openTunnelSide() ? before.openTunnelSide() : 0));
                }
            }
            first = end;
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
                if (remapped[i] != null && first == null) first = remapped[i];
                if (first != null && (i == end || remapped[i + step] == null)) {
                    remappedSpans.add(span.retainedBetween(first, remapped[i]));
                    first = null;
                }
                if (i == end) break;
            }
        }
        return new RoadData(width, roadType, materials, slabMaterials, rebuilt, remappedSpans, heights,
                ownerA2dKey, ownerB2dKey);
    }

}
