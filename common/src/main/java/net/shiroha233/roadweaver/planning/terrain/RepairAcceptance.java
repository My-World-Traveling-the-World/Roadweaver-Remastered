/* 文件职责：核对局部修复后的坡度、建筑和水域冲突，保留可通行的绕行线。 */
package net.shiroha233.roadweaver.planning.terrain;
import net.shiroha233.roadweaver.planning.terrain.AccurateGradeRepairPlanner.HeightLookup;
import net.shiroha233.roadweaver.planning.terrain.AccurateGradeRepairPlanner.LakeLookup;
import net.shiroha233.roadweaver.planning.terrain.AccurateGradeRepairPlanner.Violation;

import net.minecraft.core.BlockPos;
import java.util.List;

import static net.shiroha233.roadweaver.pathlogic.structures.ObstacleJudge.planningRoadRadius;

final class RepairAcceptance {
    static boolean isAccepted(List<BlockPos> candidate) {
        return candidate != null && candidate.size() >= 2
                && AccurateGradeRepairPlanner.findFirstViolation(candidate) == null;
    }

    static boolean isStructureRepairAccepted(List<BlockPos> original, List<BlockPos> candidate) {
        return isStructureRepairAccepted(original, candidate, AccurateGradeRepairPlanner.STRUCTURE_AHEAD_CLEARANCE_BLOCKS);
    }

    static boolean isStructureRepairAccepted(List<BlockPos> original, List<BlockPos> candidate,
                                                      int structureClearance) {
        return isAccepted(candidate) && !ConflictDetector.sameFullPath(original, candidate)
                && ConflictDetector.findFirstStructureConflict(candidate, structureClearance) == null;
    }

    static boolean isLakeRepairAccepted(List<BlockPos> candidate, int roadWidth, LakeLookup lakes,
                                        HeightLookup terrain, LakeLookup lakeClearance) {
        if (candidate == null || candidate.size() < 2) {
            AccurateGradeRepairPlanner.LOGGER.debug("【湖泊修复候选为空或过短，拒绝该候选】 " + "RoadWeaver lake repair candidate rejected: reason={} candidateNodes={}",
                    candidate == null ? "null_candidate" : "path_too_short",
                    candidate == null ? -1 : candidate.size());
            return false;
        }
        Violation grade = AccurateGradeRepairPlanner.findFirstViolation(candidate);
        if (grade != null) {
            AccurateGradeRepairPlanner.LOGGER.debug("【湖泊修复候选纵坡超限，拒绝该候选】 " + "RoadWeaver lake repair candidate rejected: reason=grade edge={}..{} rise={} length={} nodes={}",
                    grade.start(), grade.end(), grade.rise(), AccurateGradeRepairPlanner.format(grade.length()), candidate.size());
            return false;
        }
        Violation structure = ConflictDetector.findFirstStructureConflict(candidate, planningRoadRadius());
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
        return true;
    }
}
