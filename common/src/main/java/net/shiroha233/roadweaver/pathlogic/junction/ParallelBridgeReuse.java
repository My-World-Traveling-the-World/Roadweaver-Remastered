/* 文件职责：将两岸相邻且同层的次路桥段接入已有完整桥面。 */
package net.shiroha233.roadweaver.pathlogic.junction;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.RoadSpanStationIndex;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathWidthRasterizer;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;

/** 两路在不同批次先后入库时，共用完整桥面，仅重接次路的两侧桥头。 */
final class ParallelBridgeReuse {
    private ParallelBridgeReuse() {}

    private record Deck(RoadData road, RoadSpan span, int first, int last) {
        BlockPos center(int i) { return road.roadSegmentList().get(i).middlePos(); }
        int height(int i) { return road.targetY().get(i); }
    }

    static RoadData connect(RoadData owner, RoadData branch) {
        if (owner.width() < branch.width() || owner.roadType() != branch.roadType()
                || !hasBridge(owner) || !hasBridge(branch)) return null;
        var available = decks(owner);
        if (available.isEmpty()) return null;
        for (var second : decks(branch)) {
            for (var first : available) {
                boolean reverse = distance(first.center(first.first), second.center(second.last))
                        < distance(first.center(first.first), second.center(second.first));
                int start = reverse ? first.last : first.first;
                int end = reverse ? first.first : first.last;
                if (!parallel(first, second, start, end)) continue;
                RoadData result = join(first, second, start, end);
                if (result != null) return result;
            }
        }
        return null;
    }

    private static boolean hasBridge(RoadData road) {
        return road.targetY().size() == road.roadSegmentList().size()
                && road.spans().stream().anyMatch(span -> span.type() == SpanType.BRIDGE);
    }

    private static List<Deck> decks(RoadData road) {
        var masks = ConstructionSpanMasks.of(road, 0);
        if (masks.unmatchedCount() > 0) return List.of();
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        var index = RoadSpanStationIndex.constructionMatch(centers);
        var result = new ArrayList<Deck>();
        for (var span : road.spans()) {
            if (span.type() != SpanType.BRIDGE) continue;
            var a = index.find(span.start());
            var b = index.find(span.end());
            if (a == null || b == null) continue;
            int first = Math.min(a, b), last = Math.max(a, b);
            if (first == 0 || last + 1 >= centers.size() || last - first < road.width() * 2) continue;
            boolean clean = true;
            for (int i = first; i <= last; i++) {
                if (masks.networkReuseAt(i) || masks.protectedGapAt(i) || masks.junctionAt(i)
                        || masks.tunnelAt(i) || masks.directCrossingAt(i)) {
                    clean = false;
                    break;
                }
            }
            if (clean) result.add(new Deck(road, span, first, last));
        }
        return result;
    }

    private static int distance(BlockPos a, BlockPos b) {
        return Math.max(Math.abs(a.getX() - b.getX()), Math.abs(a.getZ() - b.getZ()));
    }

    private static boolean parallel(Deck owner, Deck branch, int start, int end) {
        int steps = Math.max(Math.abs(end - start), branch.last - branch.first);
        for (int i = 0; i <= steps; i++) {
            int a = start + (int) Math.round((double) i * (end - start) / steps);
            int b = branch.first + (int) Math.round((double) i * (branch.last - branch.first) / steps);
            if (distance(owner.center(a), branch.center(b)) > branch.road.width()
                    || Math.abs(owner.height(a) - branch.height(b)) > 1) return false;
        }
        return true;
    }

    private static RoadData join(Deck owner, Deck branch, int start, int end) {
        RoadData original = branch.road;
        int width = original.width();
        var masks = ConstructionSpanMasks.of(original, 0);
        int from = branch.first - 1, to = branch.last + 1;
        if (masks.fixedGradeAt(from) || masks.fixedGradeAt(to)) return null;
        while (from > 1 && branch.first - from < 2 * width && !masks.fixedGradeAt(from - 1)) from--;
        while (to + 2 < masks.size() && to - branch.last < 2 * width && !masks.fixedGradeAt(to + 1)) to++;
        var placements = new ArrayList<>(original.roadSegmentList().subList(0, from + 1));
        var heights = new ArrayList<>(original.targetY().subList(0, from + 1));
        if (!approach(placements, heights, branch.center(from), branch.height(from),
                owner.center(start), owner.height(start), width)) return null;
        int firstBorrowed = placements.size();
        for (int i = start; ; i += Integer.signum(end - start)) {
            placements.add(owner.road.roadSegmentList().get(i));
            heights.add(owner.height(i));
            if (i == end) break;
        }
        int lastBorrowed = placements.size() - 1;
        if (!approach(placements, heights, owner.center(end), owner.height(end),
                branch.center(to), branch.height(to), width)) return null;
        int after = placements.size();
        placements.addAll(original.roadSegmentList().subList(to, masks.size()));
        heights.addAll(original.targetY().subList(to, masks.size()));
        var spans = new ArrayList<>(original.spans());
        spans.remove(branch.span);
        spans.add(new RoadSpan(owner.center(start), owner.center(end), SpanType.NETWORK_REUSE));
        var result = new RoadData(width, original.roadType(), original.materials(), original.slabMaterials(),
                placements, spans, heights, original.ownerA2dKey(), original.ownerB2dKey());
        if (!RoadDataValidator.isValidFinalRoad(result)) return null;
        var updated = ConstructionSpanMasks.of(result, 0);
        if (updated.unmatchedCount() != 0) return null;
        for (int i = 0; i < updated.size(); i++) {
            int old = i <= from ? i : i >= after ? to + i - after : -1;
            boolean borrowed = old >= 0 ? masks.networkReuseAt(old) : i >= firstBorrowed && i <= lastBorrowed;
            if (updated.networkReuseAt(i) != borrowed
                    || updated.protectedGapAt(i) != (old >= 0 && masks.protectedGapAt(old))) return null;
        }
        // 旧村口可能已借第三条路。只验证新窗口的实体铺面，不要求本桥同时承担远端的旧借道。
        var pavement = new RoadPavementConnectivity();
        pavement.add(result);
        pavement.add(owner.road);
        return pavement.connectsAtHeight(branch.center(from).atY(branch.height(from)),
                branch.center(to).atY(branch.height(to))) ? result : null;
    }

    private static boolean approach(List<RoadSegmentPlacement> placements, List<Integer> heights,
            BlockPos a, int ay, BlockPos b, int by, int width) {
        int steps = distance(a, b);
        if (steps == 0 || Math.abs(by - ay) > Math.ceilDiv(steps, 2)) return false;
        var line = new ArrayList<BlockPos>();
        for (int i = 0; i <= steps; i++) {
            double t = (double) i / steps;
            line.add(new BlockPos(a.getX() + (int) Math.round(t * (b.getX() - a.getX())),
                    ay + (int) Math.round(t * (by - ay)), a.getZ() + (int) Math.round(t * (b.getZ() - a.getZ()))));
        }
        var approach = PathWidthRasterizer.rasterizeStations(line, width);
        for (int i = 1; i < steps; i++) {
            placements.add(approach.get(i));
            heights.add(line.get(i).getY());
        }
        return true;
    }
}
