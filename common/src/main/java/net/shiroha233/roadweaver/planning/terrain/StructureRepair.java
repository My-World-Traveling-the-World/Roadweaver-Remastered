/* 文件职责：按地表、隧道和硬绕行阶段修复建筑冲突，保留已接受路径与未解冲突位置。 */
package net.shiroha233.roadweaver.planning.terrain;
import net.shiroha233.roadweaver.planning.terrain.AccurateGradeRepairPlanner.EdgeObstacle;
import net.shiroha233.roadweaver.planning.terrain.AccurateGradeRepairPlanner.RepairSlice;
import net.shiroha233.roadweaver.planning.terrain.AccurateGradeRepairPlanner.Violation;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import net.shiroha233.roadweaver.pathlogic.structures.ObstacleJudge;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import java.util.ArrayList;
import java.util.List;


/**
 * 在有界切片内依次尝试地表、隧道和硬绕行，候选统一经过坡度、结构净空与长度接纳。
 * <p>每轮仅拼入已接受的切片。后续冲突无法修复时返回当前路径及未解位置，
 * 先前接受的修复继续保留。搜索预算和任务取消由正式局部搜索入口处理。</p>
 */
public final class StructureRepair {
    /** 最终建筑精修允许贴近真实轮廓，路面本体仍不得进入解码建筑列。 */
    public static List<BlockPos> repairStructureIntersectionsAtExactClearance(
            List<BlockPos> accuratePath,
            ServerLevel level,
            AccurateHeightSampler sampler,
            PathfindingCostConfig config,
            StructureConnection connection,
            int localDetourBlocks) {
        return repairStructureIntersectionsAtExactClearanceDetailed(
                accuratePath, level, sampler, config, connection, localDetourBlocks).path();
    }

    /** 精确建筑修复结果保留失败位置与原因，便于有界升级及诊断。 */
    public record ExactStructureRepairOutcome(List<BlockPos> path,
                                              BlockPos lastRejectedCenter,
                                              int lastRejectedIndex,
                                              String lastRejectionReason) {
        public boolean budgetExhausted() {
            return "budget_exhausted".equals(lastRejectionReason);
        }
    }

    /** 返回无法绕行的冲突中心，避免同冲突在每个半径重复无效尝试。 */
    public static ExactStructureRepairOutcome repairStructureIntersectionsAtExactClearanceDetailed(
            List<BlockPos> accuratePath,
            ServerLevel level,
            AccurateHeightSampler sampler,
            PathfindingCostConfig config,
            StructureConnection connection,
            int localDetourBlocks) {
        return repairAtStation(accuratePath, level, sampler, config, connection, localDetourBlocks, -1, null);
    }

    /** 终验给出的站号只对当前剖面有效。局修一次后由终验按新站序重新定位。 */
    public static ExactStructureRepairOutcome repairAtStation(List<BlockPos> accuratePath, ServerLevel level,
            AccurateHeightSampler sampler, PathfindingCostConfig config, StructureConnection connection,
            int localDetourBlocks, int station, BoundingBox componentBox) {
        PathfindingCostConfig exact = config == null ? null : config.withPathGridStep(1);
        if (accuratePath == null || accuratePath.size() < 3 || level == null
                || sampler == null || exact == null || connection == null || station >= accuratePath.size()) {
            return new ExactStructureRepairOutcome(accuratePath, null, -1, null);
        }
        return new RepairSession(accuratePath, level, sampler, exact, connection, localDetourBlocks)
                .repair(station, componentBox);
    }

    /** 一次修复共用输入与当前路径，失败位置直接随结果返回。 */
    private static final class RepairSession {
        private final ServerLevel level;
        private final AccurateHeightSampler sampler;
        private final PathfindingCostConfig config;
        private final StructureConnection connection;
        private final int localDetourBlocks;
        private final int bodyRadius = roadBodyRadius();
        private List<BlockPos> working;

        RepairSession(List<BlockPos> path, ServerLevel level, AccurateHeightSampler sampler,
                PathfindingCostConfig config, StructureConnection connection, int localDetourBlocks) {
            this.working = new ArrayList<>(path);
            this.level = level;
            this.sampler = sampler;
            this.config = config;
            this.connection = connection;
            this.localDetourBlocks = localDetourBlocks;
        }

        ExactStructureRepairOutcome repair(int station, BoundingBox componentBox) {
            int attempts = station >= 0 ? 1 : AccurateGradeRepairPlanner.MAX_STRUCTURE_REPAIRS;
            for (int repaired = 0; repaired < attempts; repaired++) {
                Violation conflict = station >= 0 ? new Violation(station, station, 0, 0.0D) : findConflict(false);
                if (conflict == null) {
                    var endpoint = fixedEndpointOutcome();
                    if (endpoint != null) return endpoint;
                    break;
                }
                if (!SearchBudgetPolicy.hasRecoveryTime()) return exhausted();
                BlockPos localCenter = AccurateGradeRepairPlanner.conflictCenter(working, conflict);
                // 补齐整个搜索圆的结构证据，再合并触及当前路幅的邻近冲突。
                if (localCenter != null && localDetourBlocks > 0) {
                    if (!AccurateGradeRepairPlanner.awaitLocalStructureCircle(
                            level, connection, localCenter, localDetourBlocks)) return exhausted();
                }
                if (station < 0) conflict = findConflict(true);
                if (conflict == null) break;
                int context = Math.max(1, Math.min(AccurateGradeRepairPlanner.STRUCTURE_CONTEXT_BLOCKS, localDetourBlocks));
                RepairWindow window;
                AcceptedRepair accepted;
                try (var ignored = StructureAvoidanceService.activatePlanningSnapshot(level, connection)) {
                    var slices = ConflictDetector.structureRepairSlices(working, conflict, localCenter, context);
                    if (slices.isEmpty()) {
                        return new ExactStructureRepairOutcome(List.copyOf(working), localCenter,
                                conflict.start(), "no_clear_anchors");
                    }
                    window = new RepairWindow(conflict, slices, componentBox);
                    accepted = window.findCandidate();
                }
                if (accepted == null) {
                    window.logFailure();
                    if (!SearchBudgetPolicy.hasRecoveryTime()) return exhausted();
                    BlockPos center = AccurateGradeRepairPlanner.conflictCenter(working, conflict);
                    int index = Math.max(0, Math.min(working.size() - 1, (conflict.start() + conflict.end()) / 2));
                    return new ExactStructureRepairOutcome(List.copyOf(working), center, index,
                            center == null ? null : "unresolved");
                }
                splice(accepted);
                AccurateGradeRepairPlanner.LOGGER.info("【精确建筑局部绕行已接受】 Accepted exact local RoadWeaver structure reroute: detour={} clearance={} "
                                + "tunnelSearch={} conflictEdge={}..{} nodes={} -> {}",
                        localDetourBlocks, bodyRadius, window.tunnelSearchUsed, conflict.start(), conflict.end(),
                        accepted.slice().path().size(), accepted.path().size());
            }
            return new ExactStructureRepairOutcome(List.copyOf(working), null, -1, null);
        }

        /** 后续半径共用同一时限，带回已接纳的切片，剩余占地交给实物保护复核。 */
        private ExactStructureRepairOutcome exhausted() {
            return new ExactStructureRepairOutcome(List.copyOf(working), null, -1, "budget_exhausted");
        }

        /** 固定三维端点的通行体积已被实物占据时，换搜索半径无法改变端点，交回上层保留局部缺口。 */
        private ExactStructureRepairOutcome fixedEndpointOutcome() {
            try (var ignored = StructureAvoidanceService.activatePlanningSnapshot(level, connection)) {
                var snapshot = ObstacleJudge.activeRoutingSnapshot();
                if (snapshot == null) return null;
                for (int index : new int[]{0, working.size() - 1}) {
                    var point = working.get(index);
                    if (!StructureAvoidanceService.shouldAvoidPlanning(point, bodyRadius)) continue;
                    var collision = snapshot.findConstructionCollision(point.getX(), point.getZ(),
                            point.getY(), point.getY() + 2, point.getY());
                    if (collision == null) {
                        return new ExactStructureRepairOutcome(List.copyOf(working), point, index, "endpoint_clearance");
                    }
                    AccurateGradeRepairPlanner.LOGGER.info(
                            "【固定端点实物占用，保留可用稿交回缺口恢复】 [ROAD-LOCAL-ENDPOINT] reason=occupied_fixed_endpoint station={} pos={} owner={}",
                            index, point, collision.owner());
                    return new ExactStructureRepairOutcome(List.copyOf(working), point, index, "occupied_fixed_endpoint");
                }
                return null;
            }
        }

        private Violation findConflict(boolean expandCluster) {
            // 快照已包含清障半径。显式列检查继续传本体半径，不能再把它附加到快照上。
            try (var ignored = StructureAvoidanceService.activatePlanningSnapshot(level, connection)) {
                Violation conflict = ConflictDetector.findInteriorStructureConflict(working, bodyRadius);
                return conflict != null && expandCluster
                        ? ConflictDetector.expandNearbyStructureCluster(working, conflict, bodyRadius, localDetourBlocks)
                        : conflict;
            }
        }

        private void splice(AcceptedRepair accepted) {
            RepairSlice slice = accepted.slice();
            var replaced = new ArrayList<BlockPos>(working.size() - slice.path().size() + accepted.path().size());
            replaced.addAll(working.subList(0, slice.startIndex()));
            replaced.addAll(accepted.path());
            replaced.addAll(working.subList(slice.endIndex() + 1, working.size()));
            working = replaced;
        }

        /** 同一冲突窗口的切片与诊断共享输入，三类候选保持逐片优先顺序。 */
        private final class RepairWindow {
            private final Violation conflict;
            private final List<RepairSlice> slices;
            private final BlockPos center;
            private final BoundingBox box;
            private final String detail;
            private boolean tunnelSearchUsed;

            RepairWindow(Violation conflict, List<RepairSlice> slices, BoundingBox componentBox) {
                this.conflict = conflict;
                this.slices = slices;
                BlockPos first = conflict.start() >= 0 && conflict.start() < working.size()
                        ? working.get(conflict.start()) : null;
                BlockPos last = conflict.end() >= 0 && conflict.end() < working.size()
                        ? working.get(conflict.end()) : first;
                center = first == null || last == null ? first : new BlockPos(
                        (first.getX() + last.getX()) / 2, (first.getY() + last.getY()) / 2,
                        (first.getZ() + last.getZ()) / 2);
                box = componentBox != null ? componentBox : ObstacleJudge.planningCollisionBox(first, bodyRadius);
                detail = ObstacleJudge.describePlanningCollision(first, last);
            }

            AcceptedRepair findCandidate() {
                for (RepairSlice slice : slices) {
                    if (!SearchBudgetPolicy.hasRecoveryTime()) return null;
                    var window = new LocalRouteSearch.Window(Math.max(config.effectivePathGridStep(), localDetourBlocks),
                            2, box, center);
                    // 只共享这个切片的地形输入，各阶段仍建立自己的搜索预算、约束和接纳结果。
                    var search = new LocalRouteSearch(slice.path(), sampler, config, window);
                    // 地表无解仍须尝试可下穿的隧道与盒外硬绕行。
                    for (CandidateStage stage : CandidateStage.values()) {
                        if (!SearchBudgetPolicy.hasRecoveryTime()) return null;
                        if (stage == CandidateStage.HARD_DETOUR && box == null) continue;
                        List<BlockPos> candidate = tryCandidate(slice, stage, search);
                        if (candidate != null) return new AcceptedRepair(slice, candidate);
                    }
                }
                return null;
            }

            private List<BlockPos> tryCandidate(RepairSlice slice, CandidateStage stage, LocalRouteSearch search) {
                boolean tunnel = stage == CandidateStage.TUNNEL;
                tunnelSearchUsed |= tunnel;
                EdgeObstacle obstacle = stage == CandidateStage.HARD_DETOUR
                        ? (from, to) -> AccurateGradeRepairPlanner.pointInsideBox(box, to) : EdgeObstacle.NONE;
                int floor = tunnel ? SearchBudgetPolicy.localDetourTunnelFloor(level, center) : Integer.MIN_VALUE;
                // 输入是已求坡的施工剖面，接回时必须保留三维端点，不能把洞口重新吸到地表网格。
                var constraints = AccurateGradeRepairPlanner.localRouteConstraints(
                        obstacle, tunnel, bodyRadius, floor, tunnel,
                        ConfigService.routeSettings().roadAppearance().roadWidth());
                var candidate = smoothCandidateGrade(search.findRepairRoute(constraints));
                boolean accepted = RepairAcceptance.isStructureRepairAccepted(slice.path(), candidate, bodyRadius);
                logCandidate(slice, stage, candidate, accepted);
                return accepted ? candidate : null;
            }

            private void logCandidate(RepairSlice slice, CandidateStage stage, List<BlockPos> candidate, boolean accepted) {
                AccurateGradeRepairPlanner.LOGGER.info("【建筑局部候选评估结果】 RoadWeaver structure local candidate accepted={} mode={} radius={} roadWidth={} "
                                + "bodyRadius={} conflictEdge={}..{} center={} box={} slice={}..{} nodes={} -> {} reason={} {} connection={}->{}",
                        accepted, stage.mode, localDetourBlocks, ConfigService.routeSettings().roadAppearance().roadWidth(), bodyRadius,
                        conflict.start(), conflict.end(), center, box, slice.startIndex(), slice.endIndex(),
                        slice.path().size(), candidate == null ? 0 : candidate.size(),
                        accepted ? null : describeStructureCandidateFailure(slice.path(), candidate, bodyRadius),
                        SearchBudgetPolicy.consumeLocalSearchDiag(), connection.from(), connection.to());
            }

            void logFailure() {
                AccurateGradeRepairPlanner.LOGGER.warn("【精确建筑修复未找到可用绕行】 RoadWeaver exact structure repair could not reroute conflict edge={}..{} windowNodes={} "
                                + "slices={} rerouteStep=2 clearance={} tunnelSearch={} {}",
                        conflict.start(), conflict.end(), slices.getFirst().path().size(), slices.size(),
                        bodyRadius, tunnelSearchUsed, detail);
            }
        }
    }

    /** 顺序对应同一切片的地表、隧道和盒外硬绕行尝试。 */
    private enum CandidateStage {
        SURFACE("surface"), TUNNEL("tunnel"), HARD_DETOUR("hard-detour");

        final String mode;

        CandidateStage(String mode) { this.mode = mode; }
    }

    private record AcceptedRepair(RepairSlice slice, List<BlockPos> path) {}

    public static String describeStructureCandidateFailure(List<BlockPos> original,
                                                            List<BlockPos> candidate,
                                                            int structureClearance) {
        if (candidate == null) return "no_path";
        if (candidate.size() < 2) return "path_too_short";
        if (ConflictDetector.sameFullPath(original, candidate)) return "unchanged_path";
        Violation grade = AccurateGradeRepairPlanner.findFirstViolation(candidate);
        if (grade != null) {
            return "grade edge=" + grade.start() + ".." + grade.end()
                    + " rise=" + grade.rise() + " length=" + AccurateGradeRepairPlanner.format(grade.length());
        }
        Violation structure = ConflictDetector.findFirstStructureConflict(candidate, structureClearance);
        if (structure != null) {
            BlockPos from = candidate.get(Math.max(0, structure.start()));
            BlockPos to = candidate.get(Math.max(0, Math.min(candidate.size() - 1, structure.end())));
            return "structure edge=" + structure.start() + ".." + structure.end() + " "
                    + ObstacleJudge.describePlanningCollision(from, to);
        }
        return "rejected_by_acceptance_policy";
    }

    /** 对局部高度窗口做连续平滑，保留可用端点。 */
    public static List<BlockPos> forceSmoothHeightWindow(List<BlockPos> original) {
        if (original == null || original.size() < 3) return null;
        int size = original.size();
        double[] distances = new double[size];
        for (int i = 1; i < size; i++) {
            BlockPos previous = original.get(i - 1);
            BlockPos current = original.get(i);
            if (previous == null || current == null) return null;
            distances[i] = distances[i - 1] + AccurateGradeRepairPlanner.horizontalDistance(previous, current);
        }
        double total = distances[size - 1];
        if (total <= 0.001D) return null;

        int startY = original.get(0).getY();
        int endY = original.get(size - 1).getY();
        int[] heights = new int[size];
        heights[0] = startY;
        heights[size - 1] = endY;
        for (int i = 1; i < size - 1; i++) {
            double ratio = distances[i] / total;
            heights[i] = (int) Math.round(startY + (endY - startY) * ratio);
        }

        // 双向投影插值剖面到一格坡限，在可行时保持两端高度并让修正局部收敛。

        for (int pass = 0; pass < 4; pass++) {
            for (int i = 1; i < size - 1; i++) {
                int limit = Math.max(0, (int) Math.floor(
                        AccurateGradeRepairPlanner.horizontalDistance(original.get(i - 1), original.get(i))));
                heights[i] = clamp(heights[i], heights[i - 1] - limit, heights[i - 1] + limit);
            }
            for (int i = size - 2; i >= 1; i--) {
                int limit = Math.max(0, (int) Math.floor(
                        AccurateGradeRepairPlanner.horizontalDistance(original.get(i), original.get(i + 1))));
                heights[i] = clamp(heights[i], heights[i + 1] - limit, heights[i + 1] + limit);
            }
        }

        List<BlockPos> result = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            BlockPos source = original.get(i);
            result.add(new BlockPos(source.getX(), heights[i], source.getZ()));
        }
        return result;
    }

    public static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    /** 保留候选两端高度，存在逐边坡度违反时尝试平滑，通过坡限后交回完整候选接纳。 */
    public static List<BlockPos> smoothCandidateGrade(List<BlockPos> candidate) {
        if (candidate == null || candidate.size() < 3) return candidate;
        if (AccurateGradeRepairPlanner.findFirstViolation(candidate) == null) return candidate;
        List<BlockPos> smoothed = forceSmoothHeightWindow(candidate);
        if (smoothed == null || smoothed.size() != candidate.size()) return candidate;
        return AccurateGradeRepairPlanner.findFirstViolation(smoothed) == null ? smoothed : candidate;
    }

    public static int roadBodyRadius() {
        int width = Math.max(1, ConfigService.routeSettings().roadAppearance().roadWidth());
        // 碰撞半径取半路宽向上整，覆盖偶数宽度的远侧路缘，地形搜索窗口独立配置。
        return Math.max(0, (int) Math.ceil(width / 2.0D));
    }
}
