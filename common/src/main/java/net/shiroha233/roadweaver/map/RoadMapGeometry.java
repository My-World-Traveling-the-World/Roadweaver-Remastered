/* 文件职责：地图与叠加层使用的只读几何视图。 */
package net.shiroha233.roadweaver.map;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;

import java.util.ArrayList;
import java.util.List;

/** 向地图提供只读物理路线视图，避免显示逻辑与施工另算一套。 */
public final class RoadMapGeometry {
    private RoadMapGeometry() {
    }

    /** 两种地图通过同一入口读取施工掩码，缺口与复用跨度按相同规则断开。 */
    static ConstructionSpanMasks.Masks constructionMasks(RoadData road) {
        return ConstructionSpanMasks.of(road, 0);
    }

    /** 将实体道路分为独立折线，保护缺口和捐赠路占地都由施工掩码判定。 */
    public static List<List<BlockPos>> visiblePolylines(RoadData road) {
        if (road == null || road.roadSegmentList().size() < 2) return List.of();
        List<RoadSegmentPlacement> segments = road.roadSegmentList();
        // 与斜视图和落块共用端点匹配口径，重排站点后的缺口也必须在地图上断开。
        var masks = road.spans().isEmpty() ? null : constructionMasks(road);
        ArrayList<List<BlockPos>> result = new ArrayList<>();
        ArrayList<BlockPos> run = new ArrayList<>(segments.size());
        for (int i = 1; i < segments.size(); i++) {
            RoadSegmentPlacement first = segments.get(i - 1);
            RoadSegmentPlacement second = segments.get(i);
            if (first == null || second == null
                    || first.middlePos() == null || second.middlePos() == null) {
                appendRun(result, run);
                continue;
            }
            if (masks != null && (masks.networkReuseAt(i - 1) || masks.networkReuseAt(i)
                    || masks.protectedGapAt(i - 1) || masks.protectedGapAt(i))) {
                appendRun(result, run);
                continue;
            }
            BlockPos a = surfacePoint(road, i - 1);
            BlockPos b = surfacePoint(road, i);
            if (run.isEmpty()) run.add(a);
            else if (!run.get(run.size() - 1).equals(a)) {
                appendRun(result, run);
                run.add(a);
            }
            run.add(b);
        }
        appendRun(result, run);
        return List.copyOf(result);
    }

    private static void appendRun(List<List<BlockPos>> result, List<BlockPos> run) {
        if (run.size() >= 2) result.add(List.copyOf(run));
        run.clear();
    }

    private static BlockPos surfacePoint(RoadData road, int station) {
        BlockPos pos = road.roadSegmentList().get(station).middlePos();
        int y = station < road.targetY().size() ? road.targetY().get(station) : pos.getY();
        return new BlockPos(pos.getX(), y, pos.getZ());
    }
}
