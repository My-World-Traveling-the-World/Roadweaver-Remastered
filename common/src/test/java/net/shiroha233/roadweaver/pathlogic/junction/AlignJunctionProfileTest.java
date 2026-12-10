/* 文件职责：验证路口接坡的固定高度、相邻与隔站坡限及不可行候选回退。 */
package net.shiroha233.roadweaver.pathlogic.junction;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AlignJunctionProfileTest {
    @Test
    void junctionAtEitherEndKeepsTheRequestedHeightAndContinuousGrade() {
        var source = List.of(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
        for (int junction : List.of(0, source.size() - 1)) {
            var result = ExistingRoadJunctionService.alignJunctionProfile(source, junction, 8, null);
            assertNotNull(result);
            assertEquals(8, result.get(junction));
            assertGrade(result);
        }
        assertEquals(0, source.getFirst());
    }

    @Test
    void interiorJunctionConstrainsBothApproaches() {
        var result = ExistingRoadJunctionService.alignJunctionProfile(
                List.of(0, 0, 0, 0, 0, 0, 0), 3, 8, null);
        assertNotNull(result);
        assertEquals(8, result.get(3));
        assertGrade(result);
    }

    @Test
    void feasibleAlignmentKeepsTheExistingTunnelAndOppositeEndpoint() {
        var source = List.of(64, 64, 64, 64, 64, 64, 64);
        var fixed = new boolean[]{false, false, false, false, true, true, true};
        var result = ExistingRoadJunctionService.alignJunctionProfile(source, 0, 66, fixed);
        assertNotNull(result);
        assertEquals(66, result.getFirst());
        assertEquals(source.subList(4, 7), result.subList(4, 7));
        assertGrade(result);
    }

    @Test
    void fixedHeightConflictReturnsNoJoinCandidate() {
        var source = List.of(64, 64, 64, 64, 64);
        assertNull(ExistingRoadJunctionService.alignJunctionProfile(source, 0, 68,
                new boolean[]{false, false, true, true, true}));
        assertNull(ExistingRoadJunctionService.alignJunctionProfile(source, 0, 65,
                new boolean[]{true, false, false, false, false}));
        assertEquals(List.of(64, 64, 64, 64, 64), source);
    }

    @Test
    void emptyAndInvalidJunctionInputsKeepTheirExistingContract() {
        assertEquals(List.of(), ExistingRoadJunctionService.alignJunctionProfile(null, 0, 10, null));
        assertEquals(List.of(), ExistingRoadJunctionService.alignJunctionProfile(List.of(), 0, 10, null));
        var source = List.of(1, 2, 3);
        assertEquals(source, ExistingRoadJunctionService.alignJunctionProfile(source, -1, 10, null));
        assertEquals(source, ExistingRoadJunctionService.alignJunctionProfile(source, 3, 10, null));
    }

    private static void assertGrade(List<Integer> profile) {
        for (int i = 1; i < profile.size(); i++) {
            assertTrue(Math.abs(profile.get(i) - profile.get(i - 1)) <= 1);
            if (i >= 2) assertTrue(Math.abs(profile.get(i) - profile.get(i - 2)) <= 1);
        }
    }
}
