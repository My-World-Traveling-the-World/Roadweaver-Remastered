/* 文件职责：通过各类修复的实际接纳入口验证绕行长度边界。 */
package net.shiroha233.roadweaver.planning.terrain;

import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class LengthCapRegressionTest {
    private static final List<BlockPos> ORIGINAL = List.of(new BlockPos(0, 64, 0), new BlockPos(20, 64, 0));

    @Test
    void ordinaryRepairAcceptsAnAvailableDetourAndRejectsOneBeyondItsLimit() {
        assertTrue(RepairAcceptance.isAccepted(ORIGINAL, detour(25)));
        assertFalse(RepairAcceptance.isAccepted(ORIGINAL, detour(30)));
    }

    @Test
    void shortOrdinaryRepairKeepsItsExtraLengthAllowance() {
        var original = List.of(new BlockPos(0, 64, 0), new BlockPos(2, 64, 0));
        assertTrue(RepairAcceptance.isAccepted(original,
                List.of(original.getFirst(), new BlockPos(1, 64, 16), original.getLast())));
        assertFalse(RepairAcceptance.isAccepted(original,
                List.of(original.getFirst(), new BlockPos(1, 64, 18), original.getLast())));
    }

    @Test
    void finalRepairGatesStillRejectOverGradeCandidates() {
        var overGrade = List.of(ORIGINAL.getFirst(), new BlockPos(1, 76, 0), ORIGINAL.getLast());
        assertFalse(RepairAcceptance.isAccepted(ORIGINAL, overGrade));
        assertFalse(RepairAcceptance.isStructureRepairAccepted(ORIGINAL, overGrade, 0));
        assertFalse(RepairAcceptance.isLakeRepairAccepted(ORIGINAL, overGrade, 1,
                (x, z) -> false, (x, z) -> 64, (x, z) -> false));
        assertFalse(ConflictDetector.isRiverRepairAccepted(ORIGINAL, overGrade, 1, (x, z) -> false));
    }

    @Test
    void buildingRepairKeepsItsOwnExtraLengthAllowance() {
        assertTrue(RepairAcceptance.isStructureRepairAccepted(ORIGINAL, detour(40), 0));
        assertFalse(RepairAcceptance.isStructureRepairAccepted(ORIGINAL, detour(42), 0));
    }

    @Test
    void lakeAndRiverRepairShareTheWaterDetourLimit() {
        assertTrue(RepairAcceptance.isLakeRepairAccepted(ORIGINAL, detour(100), 3,
                (x, z) -> false, (x, z) -> 64, (x, z) -> false));
        assertFalse(RepairAcceptance.isLakeRepairAccepted(ORIGINAL, detour(110), 3,
                (x, z) -> false, (x, z) -> 64, (x, z) -> false));
        assertTrue(ConflictDetector.isRiverRepairAccepted(ORIGINAL, detour(100), 3, (x, z) -> false));
        assertFalse(ConflictDetector.isRiverRepairAccepted(ORIGINAL, detour(110), 3, (x, z) -> false));
    }

    private static List<BlockPos> detour(int z) {
        return List.of(ORIGINAL.getFirst(), new BlockPos(10, 64, z), ORIGINAL.getLast());
    }
}
