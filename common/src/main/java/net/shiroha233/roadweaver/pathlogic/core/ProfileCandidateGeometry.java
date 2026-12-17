/* 文件职责：重建局部改线的站序与横断面，保留窗口外原站并管理明确的整格坡标记。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps;

final class ProfileCandidateGeometry {
    private ProfileCandidateGeometry() {}

    static List<RoadSegmentPlacement> rebuildLocalCandidate(List<BlockPos> source,
            List<RoadSegmentPlacement> original, List<BlockPos> candidate, int width) {
        if (source.size() == original.size() && ProfileCandidateScope.sameColumns(source, candidate)) {
            if (source.equals(candidate) && !ProfileCandidateScope.permitsWholeSteps(candidate)) return original;
            var result = new ArrayList<RoadSegmentPlacement>(original.size());
            for (int i = 0; i < original.size(); i++) {
                var previous = original.get(i);
                result.add(source.get(i).equals(candidate.get(i)) ? previous
                        : new RoadSegmentPlacement(candidate.get(i), previous.positions(), previous.steepGrade(),
                                previous.openTunnelSide()));
            }
            if (ProfileCandidateScope.permitsWholeSteps(candidate)) {
                var marked = markSteepStations(result, candidate.stream().map(BlockPos::getY).toList(), true, null);
                for (int i = 0; i < result.size(); i++) if (marked.get(i).steepGrade() && !result.get(i).steepGrade()) {
                    var station = result.get(i);
                    result.set(i, new RoadSegmentPlacement(station.middlePos(), station.positions(), true, station.openTunnelSide()));
                }
            }
            Road.LOGGER.info("【同XY局部候选保留新高程及明确坡度资格】 [ROAD-PROFILE-VERTICAL] stations={} wholeSteps={} result=profile_candidate",
                    result.size(), ProfileCandidateScope.permitsWholeSteps(candidate));
            ProfileCandidateScope.rebindGradePermissions(original, result);
            return result.equals(original) ? original : List.copyOf(result);
        }
        // 局部重路由的接坡要按一格施工站密化，才能让普通半格坡在正式DP中看到真实站距。
        // 外侧旧路可能仍是两格稀疏站，整条路线一律密化会丢掉原站对象、整格许可和横断面标记。
        List<BlockPos> candidateForRaster = densifyChangedWindow(source, candidate, width);
        var rebuilt = PathMetricsOps.rasterizeLocalRepair(candidateForRaster, width);
        // 新接坡的单位站先按候选实际高程标出整格许可，随后才复用窗口外旧站对象。
        // 这样旧路腿的标记不会扩散到改线段，普通交错半格也不会被误标。
        if (!rebuilt.isEmpty()) {
            rebuilt = markSteepStations(rebuilt,
                    rebuilt.stream().map(station -> station.middlePos().getY()).toList(), true, null);
        }
        if (rebuilt.isEmpty() || source.size() != original.size()) return rebuilt;
        int prefix = 0;
        while (prefix < Math.min(source.size(), rebuilt.size())
                && source.get(prefix).equals(rebuilt.get(prefix).middlePos())) prefix++;
        if (prefix == source.size() && prefix == rebuilt.size()) return original;
        int suffix = 0;
        while (suffix < Math.min(source.size() - prefix, rebuilt.size() - prefix)
                && source.get(source.size() - suffix - 1).equals(rebuilt.get(rebuilt.size() - suffix - 1).middlePos())) suffix++;
        // 落列器按相邻线段及前后两站分配横断面，连接缝各留三站重建，其余复用原站点。
        // 原站点还持有原地形Y、已裁横断面、整格及开敞侧标记，不能被整路重栅格抹掉。
        int head = Math.max(0, prefix - 3), tail = Math.max(0, suffix - 3);
        var result = new ArrayList<>(rebuilt);
        for (int i = 0; i < head; i++) result.set(i, original.get(i));
        for (int i = 0; i < tail; i++) result.set(result.size() - i - 1, original.get(original.size() - i - 1));
        Road.LOGGER.info("【局部改线复用窗口外原站点】 [ROAD-PROFILE-REUSE] original={} candidate={} retainedHead={} retainedTail={}",
                original.size(), result.size(), head, tail);
        return result;
    }

    static List<BlockPos> densifyChangedWindow(List<BlockPos> source, List<BlockPos> candidate, int width) {
        if (source == null || candidate == null || source.size() < 2 || candidate.size() < 2) return candidate;
        var denseSource = PathMetricsOps.rasterizeLocalRepair(source, width, 1).stream()
                .map(RoadSegmentPlacement::middlePos).toList();
        var denseCandidate = PathMetricsOps.rasterizeLocalRepair(candidate, width, 1).stream()
                .map(RoadSegmentPlacement::middlePos).toList();
        if (denseSource.isEmpty() || denseCandidate.isEmpty()) return candidate;
        // 输入可能是同一条折线的稀疏控制点，也可能已经逐站展开；比较单位折线才能正确识别旧路腿。
        int prefix = 0;
        while (prefix < Math.min(denseSource.size(), denseCandidate.size())
                && sameColumn(denseSource.get(prefix), denseCandidate.get(prefix))) prefix++;
        int suffix = 0;
        while (suffix < Math.min(denseSource.size() - prefix, denseCandidate.size() - prefix)
                && sameColumn(denseSource.get(denseSource.size() - suffix - 1),
                        denseCandidate.get(denseCandidate.size() - suffix - 1))) suffix++;
        if (prefix == denseSource.size() && prefix == denseCandidate.size()) return source;
        int[] distances = new int[source.size()];
        for (int i = 1; i < distances.length; i++) {
            var previous = source.get(i - 1);
            var current = source.get(i);
            distances[i] = distances[i - 1] + Math.max(1, Math.max(Math.abs(current.getX() - previous.getX()),
                    Math.abs(current.getZ() - previous.getZ())));
        }
        int head = 0;
        while (head < source.size() && distances[head] < prefix) head++;
        int tail = source.size();
        while (tail > head && distances[distances.length - 1] - distances[tail - 1] < suffix) tail--;
        int from = Math.max(0, head - 3), to = Math.min(source.size(), tail + 3);
        int denseFrom = distances[from];
        int denseTo = to == source.size() ? denseCandidate.size()
                : denseCandidate.size() - 1 - (distances[distances.length - 1] - distances[to]);
        var result = new ArrayList<BlockPos>(source.size() + denseCandidate.size());
        result.addAll(source.subList(0, from));
        result.addAll(denseCandidate.subList(denseFrom, denseTo));
        result.addAll(source.subList(to, source.size()));
        Road.LOGGER.info("【局部改线只密化新接坡窗口】 [ROAD-PROFILE-DENSIFY] originalStations={} candidateStations={} window={}..{} denseStations={}",
                source.size(), candidate.size(), from, to, denseTo - denseFrom);
        return List.copyOf(result);
    }

    static List<RoadSegmentPlacement> markSteepStations(List<RoadSegmentPlacement> segments, List<Integer> heights) {
        return markSteepStations(segments, heights, false, null);
    }

    /** 搜索草稿的整格标记必须取得本次规划许可，普通求解通过也不能把未许可标记交给施工。 */
    static List<RoadSegmentPlacement> clearSteepStations(List<RoadSegmentPlacement> segments) {
        if (segments.stream().noneMatch(RoadSegmentPlacement::steepGrade)) return segments;
        return segments.stream().map(station -> station.steepGrade()
                ? new RoadSegmentPlacement(station.middlePos(), station.positions(), false, station.openTunnelSide())
                : station).toList();
    }

    static List<RoadSegmentPlacement> markSteepStations(List<RoadSegmentPlacement> segments,
            List<Integer> heights, boolean unitStationsOnly, boolean[] permittedPairs) {
        var marked = new boolean[segments.size()];
        for (int i = 2; i < marked.length; i++) {
            if (permittedPairs != null && !permittedPairs[i - 2]) continue;
            // 新窗口的两格旧外站只是每两格升一格，不能把接缝的稀疏采样误当作整格坡。
            // 旧终验入口仍沿用原标记规则，避免已有两格站的真实许可被这里重释。
            if (unitStationsOnly && (!adjacentColumns(segments.get(i - 2).middlePos(), segments.get(i - 1).middlePos())
                    || !adjacentColumns(segments.get(i - 1).middlePos(), segments.get(i).middlePos()))) continue;
            long delta = (long) heights.get(i) - heights.get(i - 1);
            if (Math.abs(delta) == 1 && delta == (long) heights.get(i - 1) - heights.get(i - 2)) {
                marked[i - 2] = marked[i - 1] = marked[i] = true;
            }
        }
        var result = new ArrayList<>(segments);
        for (int i = 0; i < result.size(); i++) {
            var station = segments.get(i);
            if (station.steepGrade() != marked[i]) {
                result.set(i, new RoadSegmentPlacement(station.middlePos(), station.positions(), marked[i],
                        station.openTunnelSide()));
            }
        }
        return result.equals(segments) ? segments : List.copyOf(result);
    }

    static boolean adjacentColumns(BlockPos first, BlockPos second) {
        return Math.max(Math.abs(first.getX() - second.getX()), Math.abs(first.getZ() - second.getZ())) == 1;
    }

    static boolean sameGeometry(List<RoadSegmentPlacement> a, List<RoadSegmentPlacement> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            if (!sameColumn(a.get(i).middlePos(), b.get(i).middlePos())) return false;
        }
        return true;
    }

    static boolean sameColumn(BlockPos a, BlockPos b) {
        return a.getX() == b.getX() && a.getZ() == b.getZ();
    }
}
