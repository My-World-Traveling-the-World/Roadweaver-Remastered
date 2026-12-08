/* 文件职责：验证施工修复保留已通过的旧式高程，以及DP重算失败后的可施工候选。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.List;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileSolverMode;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ConstructionRepairFinalizerTest {
    @Test
    void legacyRepairKeepsTheCandidateUntilTheSharedFinalConsistencyStage() {
        var previous = System.getProperty(ProfileSolverMode.PROPERTY);
        try {
            System.clearProperty(ProfileSolverMode.PROPERTY);
            var repaired = road();
            assertSame(repaired, ConstructionRepairFinalizer.resettle(null, true, repaired, null, null, null));
        } finally {
            if (previous == null) System.clearProperty(ProfileSolverMode.PROPERTY);
            else System.setProperty(ProfileSolverMode.PROPERTY, previous);
        }
    }

    @Test
    void rejectedDpResettlementKeepsTheValidBuildableRepair() {
        var repaired = road();
        var result = RoadProfileRecovery.resettleConstructionRepair(repaired,
                ignored -> { throw conflict(); }, (line, conflict, accept) -> {}, candidate -> true);
        assertSame(repaired, result);
    }

    @Test
    void unbuildableRepairStillPropagatesTheRealProfileConflict() {
        assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.resettleConstructionRepair(road(),
                ignored -> { throw conflict(); }, (line, conflict, accept) -> {}, candidate -> false));
    }

    private static ProfileConflict.Rejected conflict() {
        return new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT, 0, 0, 65, 64));
    }

    private static RoadData road() {
        var stations = java.util.stream.IntStream.range(0, 5).mapToObj(x -> {
            var pos = new BlockPos(x, 64, 0);
            return new RoadSegmentPlacement(pos, List.of(pos));
        }).toList();
        return new RoadData(1, 0, List.of(), List.of(),
                stations, List.of(), java.util.Collections.nCopies(stations.size(), 64), 1, 2);
    }
}
