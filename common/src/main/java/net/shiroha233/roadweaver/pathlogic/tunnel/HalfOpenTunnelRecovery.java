/* 文件职责：为遇水挂壁断面提出局部闭洞候选，并按候选完整施工足迹复验。 */
package net.shiroha233.roadweaver.pathlogic.tunnel;

import java.util.ArrayList;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.construction.RoadConstructionVolumePlanner;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.util.TaskFailures;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 半开断面遇到真实水体时，只比较同高程的闭洞候选，交回整路验收。 */
public final class HalfOpenTunnelRecovery {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");

    private HalfOpenTunnelRecovery() {}

    public static RoadData recover(ServerLevel level, RoadData road, TerrainSamplingCache cache,
            StreamsReflowingCompat.SamplingSession streams, Predicate<RoadData> accept) {
        if (road.roadSegmentList().stream().noneMatch(station -> station.openTunnelSide() != 0)) return road;
        try {
            var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
            int[] profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
            var columns = new ArrayList<BlockPos>();
            for (int i = 0; i < centers.size(); i++) {
                var station = road.roadSegmentList().get(i);
                if (station.openTunnelSide() == 0) continue;
                var section = PlannedSectionBuilder.plannedSection(station, i, centers, profile, i);
                if (section != null) columns.addAll(section.shell());
            }
            // 只补挂壁断面当前会读取的列，新闭合的侧墙由候选的完整终验负责补采与保护。
            var samples = cache.sampleValidationColumns(level, columns, ignored -> {}).samples();
            var context = RoadConstructionVolumePlanner.Context.forWorld(level,
                    cache.getAccurateSampler(level), streams, samples);
            return recover(road, context, candidate -> {
                // 闭洞新增侧墙及观景外扩列，不能沿用原半开断面的精采授权。
                var complete = cache.sampleValidationColumns(level,
                        RoadConstructionVolumePlanner.terrainSamplePositions(candidate), ignored -> {}).samples();
                var construction = RoadConstructionVolumePlanner.Context.forWorld(level,
                        cache.getAccurateSampler(level), streams, complete);
                return RoadConstructionVolumePlanner.visit(candidate, construction, volume -> true)
                        && accept.test(candidate);
            });
        } catch (RuntimeException failure) {
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            // 缺列或候选复验异常没有改变原稿，由既有绕行、缺口或拒收流程继续处理。
            LOGGER.warn("【湿挂壁闭洞候选未完成，保留原稿】 owners={}->{} failure={}",
                    road.ownerA2dKey(), road.ownerB2dKey(), failure.toString());
            return road;
        }
    }

    /** 已冻结的列输入用于同输入离线复核，accept 必须执行本次候选的完整终验。 */
    public static RoadData recover(RoadData road, RoadConstructionVolumePlanner.Context context,
            Predicate<RoadData> accept) {
        var stations = road.roadSegmentList();
        var masks = ConstructionSpanMasks.of(road, context.config().bridgeRampSegments());
        if (masks.unmatchedCount() != 0 || road.targetY().size() != stations.size()) return road;
        var centers = stations.stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        int roof = TunnelBuildSettings.from(context.config()).roofOffset();
        var revised = new ArrayList<>(stations);
        int closed = 0;
        for (int i = 0; i < stations.size(); i++) {
            var station = stations.get(i);
            if (station.openTunnelSide() == 0 || !masks.tunnelAt(i)
                    || masks.protectedGapAt(i) || masks.networkReuseAt(i)) continue;
            // 普通接点只锁高程。只有实际按隧道路口施工的站不需要闭合挂壁断面。
            if (PlannedSectionBuilder.isTunnelJunction(road.spans(), centers, i)) continue;
            var section = PlannedSectionBuilder.plannedSection(station, i, centers, profile, i);
            if (section == null || !TunnelConstructionVolumes.scenic(section, context.blockAt(), false, roof)) continue;
            revised.set(i, new RoadSegmentPlacement(station.middlePos(), station.positions(), station.steepGrade()));
            closed++;
        }
        if (closed == 0) return road;
        var candidate = new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                revised, road.spans(), road.targetY(), road.ownerA2dKey(), road.ownerB2dKey());
        var geometry = RoadDataValidator.validateForPublication(candidate);
        boolean accepted = geometry.valid() && accept.test(candidate);
        LOGGER.info("【湿挂壁断面比较局部闭洞方案】 [ROAD-WET-HALF-OPEN] owners={}->{} closedStations={} accepted={} geometry={}",
                road.ownerA2dKey(), road.ownerB2dKey(), closed, accepted, geometry.reason());
        return accepted ? candidate : road;
    }
}
