/* 文件职责：只复用本区块已完成且两路施工占地一致的桥段。 */
package net.shiroha233.roadweaver.pathlogic.bridge;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.core.model.RoadData;
import java.util.function.IntUnaryOperator;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class SharedBridgeConstruction {
    private record Ends(BlockPos from, BlockPos to) {}
    private record Deck(RoadData road, int first, int last, BitSet builtStations) {}
    private final Map<Ends, List<Deck>> completed = new HashMap<>();

    /** 有序桥头决定模板及长桥弯向。施工中途扩张的桥和浮标模式由调用方排除。 */
    public BitSet covered(RoadData road, List<int[]> ranges, ConstructionSpanMasks.Masks spans,
            int localCount, IntUnaryOperator localStation) {
        var covered = new BitSet();
        visit(road, ranges, spans, null, (ends, deck) -> {
            for (var owner : completed.getOrDefault(ends, List.of())) {
                if (sameDeck(owner, deck, localCount, localStation)) {
                    covered.set(deck.first(), deck.last() + 1);
                    break;
                }
            }
        });
        return covered;
    }

    /** 只有整个片段施工成功，后续道路才可跳过重叠的桥身。 */
    public void recordCompleted(RoadData road, List<int[]> ranges,
            ConstructionSpanMasks.Masks spans, BitSet builtStations) {
        if (builtStations.isEmpty()) return;
        visit(road, ranges, spans, builtStations, (ends, deck) ->
                completed.computeIfAbsent(ends, ignored -> new ArrayList<>()).add(deck));
    }

    private static void visit(RoadData road, List<int[]> ranges, ConstructionSpanMasks.Masks spans, BitSet built,
            java.util.function.BiConsumer<Ends, Deck> visitor) {
        var stations = road.roadSegmentList();
        for (var range : ranges) {
            int first = range[0], last = range[1];
            boolean independent = true;
            for (int i = first; i <= last; i++) {
                // 不把被保护掩码或其他复用跳过的站作为已落地的桥。
                if (spans.networkReuseAt(i) || spans.protectedGapAt(i)) {
                    independent = false;
                    break;
                }
            }
            if (independent) visitor.accept(new Ends(stations.get(first).middlePos(), stations.get(last).middlePos()),
                    new Deck(road, first, last, built));
        }
    }

    private static boolean sameDeck(Deck owner, Deck visitor, int localCount, IntUnaryOperator localStation) {
        var a = owner.road();
        var b = visitor.road();
        // 站序影响支撑和灯的相位，桥头两侧各两站会影响模板窗口和程序桥栏杆。
        if (owner.first() != visitor.first() || owner.last() != visitor.last()
                || a.width() != b.width() || a.roadType() != b.roadType()
                || !a.materials().equals(b.materials())) return false;
        int first = owner.first(), last = owner.last();
        int lo = Math.max(0, first - 2);
        int hi = Math.min(a.roadSegmentList().size(), last + 3);
        if (hi != Math.min(b.roadSegmentList().size(), last + 3)
                || !a.roadSegmentList().subList(lo, hi).equals(b.roadSegmentList().subList(lo, hi))
                || !a.targetY().subList(lo, hi).equals(b.targetY().subList(lo, hi))) return false;
        // 模板外扩会分派站点到邻块。只有主人也实际收到这些站点，才允许跳过。
        for (int i = 0; i < localCount; i++) {
            int station = localStation.applyAsInt(i);
            if (station >= first && station <= last && !owner.builtStations().get(station)) return false;
        }
        return true;
    }
}
