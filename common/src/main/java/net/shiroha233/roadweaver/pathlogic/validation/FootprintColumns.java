/* 文件职责：按整路或局修范围取出实际施工列，保留隧道外墙和异层共列的检查顺序。 */
package net.shiroha233.roadweaver.pathlogic.validation;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.List;
import java.util.function.IntPredicate;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.CoordKeys;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder;
import net.shiroha233.roadweaver.pathlogic.tunnel.TunnelShellGeometry;

/** 整路按站取列。局修先确定发生变化的水平列，沿完整站序检查所有经过这些列的路腿。 */
final class FootprintColumns {
    private final List<RoadSegmentPlacement> stations;
    private final List<BlockPos> centers;
    private final int[] profile;
    private final boolean[] tunnel;
    private final LongOpenHashSet changed;
    private int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
    private int minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;

    FootprintColumns(List<RoadSegmentPlacement> stations, List<BlockPos> centers, int[] profile,
            boolean[] tunnel, List<RoadSegmentPlacement> before, IntPredicate heightChanged) {
        this.stations = stations;
        this.centers = centers;
        this.profile = profile;
        this.tunnel = tunnel;
        if (before.isEmpty()) {
            changed = null;
            return;
        }
        var oldCenters = new LongOpenHashSet(before.size());
        for (var station : before) oldCenters.add(CoordKeys.blockXz(station.middlePos()));
        changed = new LongOpenHashSet();
        for (int i = 0; i < stations.size(); i++) {
            if (!heightChanged.test(i) && oldCenters.contains(CoordKeys.blockXz(centers.get(i)))) continue;
            for (var column : footprint(i)) {
                if (!changed.add(CoordKeys.blockXz(column))) continue;
                minX = Math.min(minX, column.getX());
                maxX = Math.max(maxX, column.getX());
                minZ = Math.min(minZ, column.getZ());
                maxZ = Math.max(maxZ, column.getZ());
            }
        }
    }

    boolean empty() {
        return changed != null && changed.isEmpty();
    }

    boolean includes(long column) {
        return changed == null || changed.contains(column);
    }

    int expectedColumns() {
        return changed == null ? stations.size() : changed.size();
    }

    List<BlockPos> at(int station) {
        if (changed != null && tunnel[station] && !shellCanReachChanges(stations.get(station))) return List.of();
        return footprint(station);
    }

    private List<BlockPos> footprint(int index) {
        var station = stations.get(index);
        if (!tunnel[index]) return station.positions();
        var section = PlannedSectionBuilder.plannedSection(station, index, centers, profile, index);
        return section == null ? station.positions() : section.shell();
    }

    /** 从真实路缘向外扩到最远衬墙。弯道、单侧路肩和被裁过中心的横断面都按实际列判断。 */
    private boolean shellCanReachChanges(RoadSegmentPlacement station) {
        long reach = TunnelShellGeometry.maxSideOffset();
        for (var p : station.positions()) {
            if (p.getX() >= minX - reach && p.getX() <= maxX + reach
                    && p.getZ() >= minZ - reach && p.getZ() <= maxZ + reach) return true;
        }
        return false;
    }
}
