/* 文件职责：缓存一段隧道中属于本道路版本的计划灯位。 */
package net.shiroha233.roadweaver.pathlogic.tunnel;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.SpanType;

import static net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder.isInSpan;
import static net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder.plannedSection;
import static net.shiroha233.roadweaver.pathlogic.tunnel.RoadTunnelBuilder.LANTERN_INTERVAL;
import static net.shiroha233.roadweaver.pathlogic.tunnel.RoadTunnelBuilder.clearHeight;

/** 当前道路版本内的洞内灯位缓存，由跨度锁协调跨区块准备。 */
final class SpanState {
    final Object lock = new Object();
    Set<Long> plannedLanterns = Set.of();
    private boolean lanternsPrepared;

    void prepareLanterns(RoadData road, List<BlockPos> centers, int[] profile, Span span) {
        prepareLanterns(road, centers, profile, span, clearHeight());
    }

    void prepareLanterns(RoadData road, List<BlockPos> centers, int[] profile, Span span, int clearHeight) {
        if (lanternsPrepared) return;
        if (road == null || centers == null || profile == null || span == null
                || road.roadSegmentList().size() != centers.size()) return;
        var planned = new HashSet<Long>();
        for (int index = span.start(); index <= span.end(); index++) {
            // 与落块器共用全路站序，跨度裁切后不重新起算挂灯间隔。
            if (index % LANTERN_INTERVAL != 0
                    || isInSpan(road.spans(), centers, index, SpanType.TUNNEL_JUNCTION)) continue;
            PlannedSection section = plannedSection(road.roadSegmentList().get(index), index, centers, profile, span.start());
            if (section != null && section.lantern() != null) {
                planned.add(section.lantern().above(clearHeight).asLong());
            }
        }
        // 整段计算成功后发布，采样或几何失败不留下半份已准备状态。
        plannedLanterns = Set.copyOf(planned);
        lanternsPrepared = true;
    }
}
