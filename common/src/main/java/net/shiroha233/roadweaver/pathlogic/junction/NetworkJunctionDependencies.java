/* 文件职责：按最终施工几何核对主次路依赖，失配时恢复独立原路。 */
package net.shiroha233.roadweaver.pathlogic.junction;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;

public final class NetworkJunctionDependencies {
    private NetworkJunctionDependencies() {}

    public record Dependency(RoadData original, RoadData donor) {}

    /** 每条失配依赖只恢复一次，主路失败或恢复后继续检查依赖它的后路。 */
    public static void restoreIndependentRoads(List<RoadData> roads, List<Dependency> dependencies,
            Function<RoadData, RoadData> restore, Function<RoadData, RoadData> savedDonor) {
        var pending = new ArrayList<>(dependencies);
        boolean changed;
        do {
            changed = false;
            var iterator = pending.iterator();
            while (iterator.hasNext()) {
                var dependency = iterator.next();
                RoadData branch = find(roads, dependency.original());
                if (branch == null || branch == dependency.original()) { iterator.remove(); continue; }
                RoadData donor = find(roads, dependency.donor());
                if (donor == null) donor = savedDonor.apply(dependency.donor());
                if (supports(donor, branch)) continue;
                RoadData original = restore.apply(dependency.original());
                int index = roads.indexOf(branch);
                if (original == null) roads.remove(index);
                else roads.set(index, original);
                iterator.remove();
                changed = true;
            }
        } while (changed);
    }

    private static RoadData find(List<RoadData> roads, RoadData identity) {
        for (RoadData road : roads) {
            if (road.hasSameOwnerPair(identity)) return road;
        }
        return null;
    }

    /** 逐站核对借道中段，另确认各路口窗口实际接触主路，允许接坡外侧独立施工。 */
    public static boolean supports(RoadData donor, RoadData branch) {
        var mask = ConstructionSpanMasks.of(branch, 0);
        Map<Long, Set<Integer>> surface = null;
        boolean inJunction = false;
        boolean junctionMatched = false;
        for (int i = 0; i <= mask.size(); i++) {
            boolean junction = i < mask.size() && mask.junctionAt(i);
            boolean reused = i < mask.size() && mask.networkReuseAt(i) && !mask.protectedGapAt(i);
            if (!junction) {
                if (inJunction && !junctionMatched) return false;
                inJunction = false;
                junctionMatched = false;
            }
            if (!junction && !reused) continue;
            if (donor == null) return false;
            if (surface == null) surface = surface(donor);
            var station = branch.roadSegmentList().get(i);
            int height = i < branch.targetY().size() ? branch.targetY().get(i) : station.middlePos().getY();
            boolean matched = matches(surface, station.middlePos(), height);
            for (BlockPos point : station.positions()) matched |= matches(surface, point, height);
            // 次路在共用中段跳过施工，每站都须有主路路面。接坡锚点窗口保留一次实际接触即可。
            if (reused && !matched) return false;
            if (junction) {
                inJunction = true;
                junctionMatched |= matched;
            }
        }
        return true;
    }

    private static Map<Long, Set<Integer>> surface(RoadData donor) {
        var columns = new HashMap<Long, Set<Integer>>();
        var mask = ConstructionSpanMasks.of(donor, 0);
        for (int i = 0; i < donor.roadSegmentList().size(); i++) {
            if (mask.protectedGapAt(i)) continue;
            var station = donor.roadSegmentList().get(i);
            int height = i < donor.targetY().size() ? donor.targetY().get(i) : station.middlePos().getY();
            columns.computeIfAbsent(key(station.middlePos()), ignored -> new HashSet<>()).add(height);
            for (BlockPos point : station.positions()) {
                columns.computeIfAbsent(key(point), ignored -> new HashSet<>()).add(height);
            }
        }
        return columns;
    }

    private static boolean matches(Map<Long, Set<Integer>> surface, BlockPos point, int height) {
        var heights = surface.get(key(point));
        return heights != null && (heights.contains(height) || heights.contains(height - 1) || heights.contains(height + 1));
    }

    private static long key(BlockPos point) {
        return ((long) point.getX() << 32) | (point.getZ() & 0xffffffffL);
    }
}
