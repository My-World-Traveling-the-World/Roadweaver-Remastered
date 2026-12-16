/* 文件职责：为自动路折叠同层回环，保留原稿供接坡失败时回退。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.PlannedRoute;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathfinding.impl.CorridorBan;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps;
import net.shiroha233.roadweaver.pathlogic.structures.ObstacleJudge;
import net.shiroha233.roadweaver.pathlogic.structures.PlanningSnapshot;
import net.shiroha233.roadweaver.util.TaskFailures;

/** 只连接同高、同轴且路肩相接的普通路段。原稿和备选由道路生成入口持有。 */
final class AutomaticRouteLoops {
    private AutomaticRouteLoops() {}

    /** 平滑和补站后才出现的同层短回环，沿原有三维接点折叠；陡坡和开敞洞口保留原走法。 */
    static List<RoadSegmentPlacement> collapseReturns(List<RoadSegmentPlacement> segments, int width) {
        var kept = new ArrayList<BlockPos>(segments.size());
        var last = new HashMap<BlockPos, Integer>();
        for (var segment : segments) {
            var center = segment.middlePos();
            if (segment.steepGrade() || segment.openTunnelSide() != 0) {
                last.clear();
                kept.add(center);
                continue;
            }
            var index = last.get(center);
            if (index != null && kept.size() - index <= 2 * width + 2) {
                while (kept.size() > index + 1) last.remove(kept.removeLast());
                continue;
            }
            last.put(center, kept.size());
            kept.add(center);
        }
        if (kept.size() == segments.size() || kept.size() < 2) return segments;
        var source = segments.stream().map(RoadSegmentPlacement::middlePos).toList();
        var rebuilt = ProfileCandidateGeometry.rebuildLocalCandidate(source, segments, kept, width);
        return rebuilt.isEmpty() ? segments : rebuilt;
    }

    static List<BlockPos> shorten(List<BlockPos> path, int width, ServerLevel level, CorridorBan ban) {
        if (path.size() < 4) return path;
        var snapshot = ObstacleJudge.activeRoutingSnapshot();
        if (snapshot == null || snapshot == PlanningSnapshot.EMPTY) return path;
        TaskFailures.throwIfInterrupted();
        double chord = PathMetricsOps.horizontalDistance(path.getFirst(), path.getLast());
        // 两侧各计一格路肩，接缝至多跨过两侧路肩能共同覆盖的距离。
        int reach = 2 * (width / 2 + 1);
        double minimumLoop = Math.max(chord, 2.0 * reach);
        double[] distance = new double[path.size()];
        for (int i = 1; i < path.size(); i++) {
            distance[i] = distance[i - 1] + PathMetricsOps.horizontalDistance(path.get(i - 1), path.get(i));
        }
        // 同站出发再折回至少多走两格。只有跨格短接才需要按首尾直线长筛选大回环。
        double excess = distance[path.size() - 1] - chord;
        if (excess < 2.0 - 1e-9) return path;
        boolean checkNeighbors = excess > minimumLoop - reach;

        PlannedRoute draft = path instanceof PlannedRoute planned ? planned : null;
        int[] next = null;
        Map<BlockPos, Integer> lastStation = new HashMap<>();
        for (int i = path.size() - 1; i >= 0; i--) {
            TaskFailures.throwIfInterrupted();
            if (draft != null && draft.modeAt(i) != PlannedRoute.Mode.ROAD) {
                // 桥、洞、涵洞和短跨都是分界，索引只能指向同一段普通路。
                if (!lastStation.isEmpty()) lastStation = new HashMap<>();
                continue;
            }
            BlockPos start = path.get(i);
            Integer repeated = lastStation.putIfAbsent(start, i);
            int end = checkNeighbors ? furthestNeighbor(start, reach, lastStation) : 0;
            if (end <= i + 1 || distance[end] - distance[i] <= minimumLoop) {
                if (repeated == null || repeated <= i + 1) continue;
                end = repeated;
            }
            if (next == null) next = new int[path.size()];
            next[i] = end;
        }
        return next == null ? path : join(path, width, level, ban, draft, next);
    }

    private static List<BlockPos> join(List<BlockPos> path, int width, ServerLevel level, CorridorBan ban,
                                       PlannedRoute draft, int[] next) {
        List<BlockPos> result = new ArrayList<>();
        List<PlannedRoute.Mode> modes = new ArrayList<>();
        for (int i = 0; i < path.size();) {
            TaskFailures.throwIfInterrupted();
            BlockPos start = path.get(i);
            int end = next[i];
            // 同一三维站没有新接缝，保留后一次经过的站及其出边，避免制造零长段。
            if (end > 0 && start.equals(path.get(end))) {
                i = end;
                continue;
            }
            result.add(start);
            if (draft != null) modes.add(draft.modeAt(i));
            i = end > 0 && canJoin(start, path.get(end), width, level, ban) ? end : i + 1;
        }
        if (result.size() == path.size() || result.size() < 2) return path;
        return draft == null ? List.copyOf(result) : new PlannedRoute(result, modes);
    }

    /** 倒序索引保留每个三维坐标最后出现的站号，每站只查路肩范围内的四个轴向。 */
    private static int furthestNeighbor(BlockPos pos, int reach, Map<BlockPos, Integer> lastStation) {
        int end = 0;
        for (int offset = 1; offset <= reach; offset++) {
            end = Math.max(end, lastStation.getOrDefault(pos.east(offset), 0));
            end = Math.max(end, lastStation.getOrDefault(pos.west(offset), 0));
            end = Math.max(end, lastStation.getOrDefault(pos.north(offset), 0));
            end = Math.max(end, lastStation.getOrDefault(pos.south(offset), 0));
        }
        return end;
    }

    /** 接缝全幅检查旱地，中心逐格等高，侧列最多相差一格。全幅仍须经过正式修坡和施工检查。 */
    private static boolean canJoin(BlockPos start, BlockPos end, int width, ServerLevel level, CorridorBan ban) {
        if (ban != null && ban.intersectsSegment(start.getX(), start.getZ(), end.getX(), end.getZ())) return false;
        int dx = Integer.compare(end.getX(), start.getX());
        int dz = Integer.compare(end.getZ(), start.getZ());
        int radius = width / 2;
        List<BlockPos> footprint = new ArrayList<>();
        for (int step = 0; step <= start.distManhattan(end); step++) {
            BlockPos center = start.offset(step * dx, 0, step * dz);
            if (ObstacleJudge.blocksVerifiedBuilding(center, radius)) return false;
            for (int side = -radius; side <= radius; side++) {
                footprint.add(center.offset(-side * dz, 0, side * dx));
            }
        }
        var sampler = AccurateHeightSampler.create(level);
        var samples = sampler.samplePositions(footprint);
        for (BlockPos pos : footprint) {
            var sample = samples.get(AccurateHeightSample.key(pos.getX(), pos.getZ()));
            if (sample == null) return false;
            int delta = Math.abs(sampler.surfaceHeight(sample) - start.getY());
            boolean center = dx == 0 ? pos.getX() == start.getX() : pos.getZ() == start.getZ();
            if (sample.worldSurfaceWg() > sample.oceanFloorWg() || delta > 1 || center && delta != 0) return false;
        }
        return true;
    }
}
