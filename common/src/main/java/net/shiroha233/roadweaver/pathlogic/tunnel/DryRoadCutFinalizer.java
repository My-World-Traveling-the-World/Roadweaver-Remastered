/* 文件职责：把全段露天且可按普通路施工的自动隧道候选定稿为路堑。 */
package net.shiroha233.roadweaver.pathlogic.tunnel;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadHeightInterpolator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

public final class DryRoadCutFinalizer {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final int UNKNOWN_OR_WET = Integer.MIN_VALUE;

    private DryRoadCutFinalizer() {}

    /** 只复用精采缓存。规划和保护终验尚未证实的地形，不授权改变施工方式。 */
    public static RoadData prefer(ServerLevel level, RoadData road, TerrainSamplingCache cache,
                                  Predicate<RoadData> safe) {
        if (!PlannedSectionBuilder.hasTunnel(road)) return road;
        var sampler = cache.getAccurateSampler(level);
        return prefer(road,
                (centers, profile, span) -> TunnelStationRoles.isOpenCutOnly(level, road, centers, profile, span),
                columns -> {
                    var samples = sampler.cachedSamples(columns);
                    return column -> {
                        var sample = samples.get(AccurateHeightSample.key(column.getX(), column.getZ()));
                        return sample == null || sample.worldSurfaceWg() > sample.oceanFloorWg()
                                ? UNKNOWN_OR_WET : sampler.surfaceHeight(sample);
                    };
                },
                safe);
    }

    @FunctionalInterface
    interface OpenCut {
        boolean test(List<BlockPos> centers, int[] profile, Span span);
    }

    /** 新路堑和旧洞口切填体积不同，整条候选通过水域和保护终验后才可写入。 */
    static RoadData prefer(RoadData road, OpenCut openCut,
                           Function<List<BlockPos>, ToIntFunction<BlockPos>> loadDryTerrain,
                           Predicate<RoadData> safe) {
        var segments = road.roadSegmentList();
        var centers = segments.stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        var junctions = new ArrayList<Span>();
        for (var item : road.spans()) {
            if (item.type() != SpanType.TUNNEL_JUNCTION) continue;
            int a = PlannedSectionBuilder.indexOf(centers, item.start());
            int b = PlannedSectionBuilder.indexOf(centers, item.end());
            if (a >= 0 && b >= 0) junctions.add(new Span(Math.min(a, b), Math.max(a, b)));
        }
        var possible = new HashMap<RoadSpan, Span>();
        var columns = new ArrayList<BlockPos>();
        for (var item : road.spans()) {
            var span = PlannedSectionBuilder.tunnelRange(centers, item);
            if (span != null
                    && junctions.stream().noneMatch(j -> j.start() <= span.end() && j.end() >= span.start())
                    && openCut.test(centers, profile, span)) {
                possible.put(item, span);
                for (int i = span.start(); i <= span.end(); i++) columns.addAll(segments.get(i).positions());
            }
        }
        if (possible.isEmpty()) return road;
        // 仅对露天候选批量查精采缓存，避免长线被逐列未命中拖进多次磁盘读取。
        var dryTerrain = loadDryTerrain.apply(columns);
        var kept = new ArrayList<RoadSpan>(road.spans().size());
        int cuts = 0;
        for (var item : road.spans()) {
            var span = possible.get(item);
            if (span != null && fitsDryRoad(segments, centers, profile, span, dryTerrain)) {
                cuts++;
            } else {
                kept.add(item);
            }
        }
        if (cuts == 0) return road;
        var candidate = new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                segments, kept, road.targetY(), road.ownerA2dKey(), road.ownerB2dKey());
        if (!safe.test(candidate)) {
            LOGGER.info("【明挖方案未通过终验，保留已验收的洞口施工】 road={}->{} spans={}",
                    road.ownerA2dKey(), road.ownerB2dKey(), cuts);
            return road;
        }
        LOGGER.info("【自动隧道无洞身，已按地表路堑定稿】 road={}->{} spans={}",
                road.ownerA2dKey(), road.ownerB2dKey(), cuts);
        return candidate;
    }

    private static boolean fitsDryRoad(List<RoadSegmentPlacement> segments, List<BlockPos> centers,
                                       int[] profile, Span span, ToIntFunction<BlockPos> terrain) {
        for (int index = span.start(); index <= span.end(); index++) {
            var segment = segments.get(index);
            var columns = segment.positions();
            int centerIndex = RoadConstructionSafety.nearestColumnIndex(columns, segment.middlePos());
            if (centerIndex < 0) return false;
            var center = columns.get(centerIndex);
            // 普通铺路取离中心最近的铺装列后压平，不能直接用隧道各列的标高。
            int target = RoadHeightInterpolator.getInterpolatedYNear(center.getX(), center.getZ(),
                    centers, profile, index, 2);
            int centerY = 0, minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;
            for (int i = 0; i < columns.size(); i++) {
                int y = terrain.applyAsInt(columns.get(i));
                if (y == UNKNOWN_OR_WET) return false;
                if (i == centerIndex) centerY = y;
                minY = Math.min(minY, y);
                maxY = Math.max(maxY, y);
            }
            if (!RoadConstructionSafety.openRoadGradeFits(target, centerY, minY, maxY)) return false;
        }
        return true;
    }
}
