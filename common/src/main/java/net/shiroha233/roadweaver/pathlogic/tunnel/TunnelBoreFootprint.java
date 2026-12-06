/* 文件职责：按定稿道路建立洞内体积，避免相邻施工断面用侧墙回填洞身。 */
package net.shiroha233.roadweaver.pathlogic.tunnel;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver;

import java.util.BitSet;
import java.util.ArrayList;

final class TunnelBoreFootprint {
    private static final TunnelBoreFootprint EMPTY = new TunnelBoreFootprint(0, 0);

    private final int roofOffset;
    private final int rampSegments;
    private final Long2ObjectOpenHashMap<IntArrayList> heights = new Long2ObjectOpenHashMap<>();
    private final Long2ObjectOpenHashMap<ArrayList<SegmentPaver.PavementCell>> pavement = new Long2ObjectOpenHashMap<>();

    private TunnelBoreFootprint(int roofOffset, int rampSegments) {
        this.roofOffset = roofOffset;
        this.rampSegments = rampSegments;
    }

    static TunnelBoreFootprint of(RoadData road) {
        // 没有定稿纵断面的旧数据可能按区块采不同的高度，不能把某个区块的临时高度当成整条路的共识。
        if (road == null || road.targetY().size() != road.roadSegmentList().size()) return EMPTY;
        int roof = RoadTunnelBuilder.roofOffset();
        return TunnelStationRoles.bore(road, roof);
    }

    int roofOffset() {
        return roofOffset;
    }

    int rampSegments() { return rampSegments; }

    static TunnelBoreFootprint build(RoadData road, int roof) {
        var footprint = new TunnelBoreFootprint(roof, ConfigService.get().bridgeRampSegments());
        var tunnel = new BitSet();
        var skipped = new BitSet();
        var segments = road.roadSegmentList();
        var centers = segments.stream().map(RoadSegmentPlacement::middlePos).toList();
        for (var span : road.spans()) {
            SpanType type = span.type();
            if (type != SpanType.TUNNEL && type != SpanType.TUNNEL_JUNCTION
                    && type != SpanType.NETWORK_REUSE && type != SpanType.PROTECTED_GAP) continue;
            int first = PlannedSectionBuilder.indexOf(centers, span.start());
            int last = PlannedSectionBuilder.indexOf(centers, span.end());
            if (first < 0 || last < 0) continue;
            var stations = type == SpanType.TUNNEL || type == SpanType.TUNNEL_JUNCTION ? tunnel : skipped;
            stations.set(Math.min(first, last), Math.max(first, last) + 1);
        }
        tunnel.andNot(skipped);
        int[] profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        var masks = ConstructionSpanMasks.of(road, footprint.rampSegments);
        for (int index = tunnel.nextSetBit(0); index >= 0; index = tunnel.nextSetBit(index + 1)) {
            // 断面只依赖相邻中心和定稿高度，与当前区块和施工先后无关。
            var section = PlannedSectionBuilder.plannedSection(segments.get(index), index, centers, profile, index);
            if (section == null) continue;
            for (var cell : SegmentPaver.plannedTunnelPavement(road, index, centers, profile, masks)) {
                long key = cell.position().asLong();
                var candidates = footprint.pavement.computeIfAbsent(key, ignored -> new ArrayList<>(1));
                if (!candidates.contains(cell)) candidates.add(cell);
            }
            for (BlockPos column : section.interior()) {
                var levels = footprint.heights.computeIfAbsent(PlannedSectionBuilder.xzKey(column),
                        ignored -> new IntArrayList(1));
                if (!levels.contains(column.getY())) levels.add(column.getY());
            }
        }
        return footprint;
    }

    /** 只保留当前确实存在的计划铺面，首次开挖的空气和错层路材都不能成为免挖锚。 */
    boolean preservesPavement(WorldGenLevel world, RoadData road, BlockPos position, BlockState state) {
        var candidates = pavement.get(position.asLong());
        if (candidates == null) return false;
        for (var cell : candidates) {
            if (SegmentPaver.matchesPavementCell(world, road, cell, state)) return true;
        }
        return false;
    }

    boolean contains(BlockPos position) {
        return contains(position, -1);
    }

    /** 底板可以封护，但较低断面在同列的通行净空不能被高处底板回填。 */
    boolean containsClearance(BlockPos position) {
        return contains(position, 0);
    }

    private boolean contains(BlockPos position, int minimumRise) {
        var levels = heights.get(PlannedSectionBuilder.xzKey(position));
        if (levels == null) return false;
        // 检查实际的高度区间。同一列可有两层洞，层间岩体不能因共享 XZ 而失去衬砌。
        for (int i = 0; i < levels.size(); i++) {
            int rise = position.getY() - levels.getInt(i);
            if (rise >= minimumRise && rise < roofOffset) return true;
        }
        return false;
    }

}
