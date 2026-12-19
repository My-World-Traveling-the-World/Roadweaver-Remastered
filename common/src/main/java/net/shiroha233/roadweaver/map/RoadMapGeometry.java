/* 文件职责：地图与叠加层使用的只读几何视图。 */
package net.shiroha233.roadweaver.map;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;

import java.util.ArrayList;
import java.util.List;
import net.shiroha233.roadweaver.map.snapshot.MapRoadSurface;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshotPatch.RoadPolylinePatch;
import net.shiroha233.roadweaver.util.WeakIdentityCache;

/** 向地图提供只读物理路线视图，避免显示逻辑与施工另算一套。 */
public final class RoadMapGeometry {
    private static final WeakIdentityCache<RoadData, List<RoadPolylinePatch>> SURFACES = new WeakIdentityCache<>(64);

    private RoadMapGeometry() {
    }

    /** 两种地图通过同一入口读取施工掩码，缺口与复用跨度按相同规则断开。 */
    static ConstructionSpanMasks.Masks constructionMasks(RoadData road) {
        return ConstructionSpanMasks.of(road, 0);
    }

    /** 旧平面叠加调用仍读取整格定稿剖面。 */
    public static List<List<BlockPos>> visiblePolylines(RoadData road) {
        return visibleRuns(road).stream().map(run -> run.stream().map(i -> surfacePoint(road, i)).toList()).toList();
    }

    /** 地图快照与局部更新共用半格铺面；弱缓存不延长冻结道路的生命周期。 */
    public static List<RoadPolylinePatch> visiblePatches(RoadData road, long key) {
        if (road == null) return List.of();
        List<RoadPolylinePatch> cached = SURFACES.get(road);
        if (cached == null) {
            var runs = visibleRuns(road);
            if (runs.isEmpty()) return List.of();
            var geometry = new RoadMapSurfaceGeometry(road);
            var result = new ArrayList<RoadPolylinePatch>();
            for (var run : runs) {
                var points = new ArrayList<BlockPos>(run.size());
                var surfaces = new ArrayList<MapRoadSurface>(run.size());
                for (int station : run) {
                    var point = geometry.point(station);
                    points.add(point.position());
                    surfaces.add(point.surface());
                }
                result.add(new RoadPolylinePatch(0, points, surfaces));
            }
            cached = List.copyOf(result);
            SURFACES.put(road, cached);
        }
        var result = new ArrayList<RoadPolylinePatch>(cached.size());
        for (int i = 0; i < cached.size(); i++) {
            var run = cached.get(i);
            result.add(new RoadPolylinePatch(RoadPolylinePatch.partKey(key, i), run.points(), run.surfaces()));
        }
        return List.copyOf(result);
    }

    /** 缺口与借道的相邻边都断开，不能在导出线型时重新接上。 */
    private static List<List<Integer>> visibleRuns(RoadData road) {
        if (road == null || road.roadSegmentList().size() < 2) return List.of();
        var segments = road.roadSegmentList();
        var masks = constructionMasks(road);
        var result = new ArrayList<List<Integer>>();
        var run = new ArrayList<Integer>();
        for (int i = 0; i < segments.size(); i++) {
            var segment = segments.get(i);
            if (segment == null || segment.middlePos() == null || masks.networkReuseAt(i) || masks.protectedGapAt(i)) {
                if (run.size() >= 2) result.add(List.copyOf(run));
                run.clear();
            } else run.add(i);
        }
        if (run.size() >= 2) result.add(List.copyOf(run));
        return List.copyOf(result);
    }

    private static BlockPos surfacePoint(RoadData road, int station) {
        BlockPos pos = road.roadSegmentList().get(station).middlePos();
        int y = station < road.targetY().size() ? road.targetY().get(station) : pos.getY();
        return new BlockPos(pos.getX(), y, pos.getZ());
    }
}
