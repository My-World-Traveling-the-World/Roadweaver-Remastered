/* 文件职责：修复结果的接受判据 —— 结构 / 湖 / 河三种，口径各不同。 */
package net.shiroha233.roadweaver.planning.terrain;
import net.shiroha233.roadweaver.planning.terrain.AccurateGradeRepairPlanner.HeightLookup;
import net.shiroha233.roadweaver.planning.terrain.AccurateGradeRepairPlanner.LakeLookup;
import net.shiroha233.roadweaver.planning.terrain.AccurateGradeRepairPlanner.Violation;

import net.minecraft.core.BlockPos;
import java.util.List;

// 仍留在其它同包类里的常量、代价函数与工具（包内可见）。

import static net.shiroha233.roadweaver.pathlogic.structures.ObstacleJudge.planningRoadRadius;

/**
 * 修复结果的接受判据。
 *
 * <h2>为什么判据要独立成类</h2>
 * <p>「找到了一条新走线」和「这条新走线可以用」是两件事。判据抽出来之后
 * 可以**各自加单测**：喂一条已知形态的路径，断言它该过还是该拒。</p>
 *
 * <h2>三种接受判据</h2>
 * <ul>
 *   <li>{@code isStructureRepairAccepted} —— 结构修复后：冲突真的消失了吗、
 *       绕的长度在允许范围内吗；</li>
 *   <li>{@code isLakeRepairAccepted} —— 湖修复后：还切不切湖、贴不贴岸；</li>
 *   <li>{@code isAccepted} —— 通用入口，按上面的组合判。</li>
 * </ul>
 *
 */
final class RepairAcceptance {
    /** 水域绕行的最少预留长度，也是现有各接纳入口中最大的额外长度（格）。 */
    static final int WATER_DETOUR_EXTRA_BLOCKS = 200;

    /** 接纳层与搜索剪枝共用的长度换算，原走廊已绕远时仍以其实际长度为基准。 */
    static double lengthLimit(double originalLength, int extraBlocks) {
        return Math.max(originalLength + extraBlocks,
                originalLength * AccurateGradeRepairPlanner.MAX_ROUTE_LENGTH_MULTIPLIER);
    }

    static boolean isAccepted(List<BlockPos> original, List<BlockPos> candidate) {
        if (candidate == null || candidate.size() < 2 || AccurateGradeRepairPlanner.findFirstViolation(candidate) != null) return false;
        return withinDetourLength(original, candidate);
    }

    /** 纵断面候选先约束长度；实采地形坡度不能替代经挖填后的正式道路坡度。 */
    static boolean withinDetourLength(List<BlockPos> original, List<BlockPos> candidate) {
        if (candidate == null || candidate.size() < 2) return false;
        double originalLength = AccurateGradeRepairPlanner.routeLength(original);
        return AccurateGradeRepairPlanner.routeLength(candidate) <= lengthLimit(originalLength, 32);
    }

    static boolean isStructureRepairAccepted(List<BlockPos> original, List<BlockPos> candidate) {
        return isStructureRepairAccepted(original, candidate, AccurateGradeRepairPlanner.STRUCTURE_AHEAD_CLEARANCE_BLOCKS);
    }

    static boolean isStructureRepairAccepted(List<BlockPos> original, List<BlockPos> candidate,
                                                      int structureClearance) {
        if (candidate == null || candidate.size() < 2
                || AccurateGradeRepairPlanner.findFirstViolation(candidate) != null
                || ConflictDetector.findFirstStructureConflict(candidate, structureClearance) != null) return false;
        // 建筑修复必须改变走廊，接受原样路径会把已知碰撞误记为修复成功。

        if (ConflictDetector.sameFullPath(original, candidate)) return false;
        double originalLength = AccurateGradeRepairPlanner.routeLength(original);
        return AccurateGradeRepairPlanner.routeLength(candidate) <= lengthLimit(originalLength, 64);
    }

    static boolean isLakeRepairAccepted(List<BlockPos> original,
                                                 List<BlockPos> candidate,
                                                 int roadWidth,
                                                 LakeLookup lakes,
                                                 HeightLookup terrain,
                                                 LakeLookup lakeClearance) {
        // 按原短路判断顺序记录首个拒绝原因，便于定位失败阶段。

        if (candidate == null || candidate.size() < 2) {
            AccurateGradeRepairPlanner.LOGGER.debug("【湖泊修复候选为空或过短，拒绝该候选】 " + "RoadWeaver lake repair candidate rejected: reason={} originalNodes={} candidateNodes={}",
                    candidate == null ? "null_candidate" : "path_too_short",
                    original == null ? -1 : original.size(),
                    candidate == null ? -1 : candidate.size());
            return false;
        }
        Violation grade = AccurateGradeRepairPlanner.findFirstViolation(candidate);
        if (grade != null) {
            AccurateGradeRepairPlanner.LOGGER.debug("【湖泊修复候选纵坡超限，拒绝该候选】 " + "RoadWeaver lake repair candidate rejected: reason=grade edge={}..{} rise={} length={} nodes={}",
                    grade.start(), grade.end(), grade.rise(), AccurateGradeRepairPlanner.format(grade.length()), candidate.size());
            return false;
        }
        Violation structure = ConflictDetector.findFirstStructureConflict(candidate,
                // 碰撞范围取实际路体宽度；额外十格前置净空曾误拒擦边可通走廊。

                planningRoadRadius());
        if (structure != null) {
            BlockPos from = candidate.get(Math.max(0, structure.start()));
            BlockPos to = candidate.get(Math.max(0, Math.min(candidate.size() - 1, structure.end())));
            AccurateGradeRepairPlanner.LOGGER.debug("【湖泊修复候选与建筑冲突，拒绝该候选】 " + "RoadWeaver lake repair candidate rejected: reason=structure_conflict edge={}..{} pos={} nodes={}",
                    structure.start(), structure.end(), from != null ? from : to, candidate.size());
            return false;
        }
        Violation lake = ConflictDetector.findFirstLakeConstraintConflict(candidate, roadWidth, lakes, terrain);
        if (lake != null) {
            AccurateGradeRepairPlanner.LOGGER.debug("【湖泊修复候选仍与湖泊冲突，拒绝该候选】 " + "RoadWeaver lake repair candidate rejected: reason=lake_conflict edge={}..{} nodes={}",
                    lake.start(), lake.end(), candidate.size());
            return false;
        }
        Violation mask = ConflictDetector.findFirstMaskConflict(candidate, lakeClearance);
        if (mask != null) {
            AccurateGradeRepairPlanner.LOGGER.debug("【湖泊修复候选侵入湖泊净距掩码，拒绝该候选】 " + "RoadWeaver lake repair candidate rejected: reason=lake_clearance_mask edge={}..{} nodes={}",
                    mask.start(), mask.end(), candidate.size());
            return false;
        }
        double originalLength = AccurateGradeRepairPlanner.routeLength(original);
        double candidateLength = AccurateGradeRepairPlanner.routeLength(candidate);
        double maxLength = lengthLimit(originalLength, WATER_DETOUR_EXTRA_BLOCKS);
        if (candidateLength > maxLength) {
            AccurateGradeRepairPlanner.LOGGER.debug("【湖泊修复候选绕行过长，拒绝该候选】 " + "RoadWeaver lake repair candidate rejected: reason=detour_too_long "
                            + "candidateLength={} maxLength={} originalLength={} nodes={}",
                    AccurateGradeRepairPlanner.format(candidateLength), AccurateGradeRepairPlanner.format(maxLength), AccurateGradeRepairPlanner.format(originalLength), candidate.size());
            return false;
        }
        return true;
    }
}
