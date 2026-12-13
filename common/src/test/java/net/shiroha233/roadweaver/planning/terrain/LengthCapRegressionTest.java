/* 文件职责：验证修复后的绕行线只按实际通行条件接纳。 */
package net.shiroha233.roadweaver.planning.terrain;

import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class LengthCapRegressionTest {
    private static final List<BlockPos> ORIGINAL = List.of(new BlockPos(0, 64, 0), new BlockPos(20, 64, 0));

    @Test
    void passableDetoursRemainAvailableDespiteTheirLength() {
        var around = detour(110);
        assertTrue(RepairAcceptance.isAccepted(around));
        assertTrue(RepairAcceptance.isStructureRepairAccepted(ORIGINAL, around, 0));
        assertTrue(RepairAcceptance.isLakeRepairAccepted(around, 3,
                (x, z) -> false, (x, z) -> 64, (x, z) -> false));
        assertTrue(ConflictDetector.isRiverRepairAccepted(around, 3, (x, z) -> false));
        assertFalse(RepairAcceptance.isStructureRepairAccepted(ORIGINAL, ORIGINAL, 0));
        assertFalse(RepairAcceptance.isLakeRepairAccepted(around, 3,
                (x, z) -> false, (x, z) -> 64, (x, z) -> z == 110));
        assertFalse(ConflictDetector.isRiverRepairAccepted(around, 3, (x, z) -> z == 110));
    }

    @Test
    void finalRepairGatesStillRejectOverGradeCandidates() {
        var overGrade = List.of(ORIGINAL.getFirst(), new BlockPos(1, 76, 0), ORIGINAL.getLast());
        assertFalse(RepairAcceptance.isAccepted(overGrade));
        assertFalse(RepairAcceptance.isStructureRepairAccepted(ORIGINAL, overGrade, 0));
        assertFalse(RepairAcceptance.isLakeRepairAccepted(overGrade, 1,
                (x, z) -> false, (x, z) -> 64, (x, z) -> false));
        assertFalse(ConflictDetector.isRiverRepairAccepted(overGrade, 1, (x, z) -> false));
    }

    private static List<BlockPos> detour(int z) {
        return List.of(ORIGINAL.getFirst(), new BlockPos(10, 64, z), ORIGINAL.getLast());
    }
}
