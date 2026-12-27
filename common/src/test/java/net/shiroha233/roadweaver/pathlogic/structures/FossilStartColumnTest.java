/* 文件职责：逐格穷举化石支撑高度，防止仅检查海平面或两端导致漏保护。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class FossilStartColumnTest {
    @Test
    void coversEveryPossibleSupportHeightOncePerBiomeCell() {
        for (int sea : new int[]{-65, -3, 0, 63, 64}) {
            for (int top = sea - 2; top <= sea + 80; top++) {
                Set<Integer> expected = new HashSet<>();
                for (int y = top - 1; y > sea; y--) expected.add(Math.floorDiv(y, 4));
                Set<Integer> checked = new HashSet<>();
                assertFalse(FossilStartColumn.anyAllowed(sea, top, y -> {
                    assertTrue(checked.add(y));
                    return false;
                }));
                assertEquals(expected, checked);
            }
        }
    }

    @Test
    void onlyAllowedBandMayBeInsideTallWorld() {
        assertTrue(FossilStartColumn.anyAllowed(63, 2046, y -> y == 201));
        assertFalse(FossilStartColumn.anyAllowed(63, 64, y -> true));
        assertTrue(FossilStartColumn.anyAllowed(63, 65, y -> y == 16));
    }
}
