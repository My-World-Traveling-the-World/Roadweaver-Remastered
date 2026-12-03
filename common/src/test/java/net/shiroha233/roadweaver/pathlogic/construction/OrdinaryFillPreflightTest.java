package net.shiroha233.roadweaver.pathlogic.construction;

import java.util.List;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class OrdinaryFillPreflightTest {
    private static final BlockPos CENTER = new BlockPos(-584, 100, -2031);
    private static final BlockPos LOW_EDGE = CENTER.west(2);
    private static final List<BlockPos> COLUMNS = List.of(LOW_EDGE, CENTER, CENTER.east());

    @Test
    void capturesTheTenBlockSideFillEvenWhenTheCenterIsFlat() {
        // 实地失败站的侧列落差为十格，中心平坦不应令它跳过修复。
        var failure = OrdinaryFillPreflight.deepestConflict(CENTER, COLUMNS, new int[]{100, 100, 100},
                column -> column.equals(LOW_EDGE) ? 90 : 100);
        assertNotNull(failure);
        assertEquals(LOW_EDGE, failure.pavingColumn());
        assertEquals(10, failure.depth());
    }

    @Test
    void preservesBuildableSideFillAndDoesNotInterpretAnUnknownColumnAsACliff() {
        // 中心本身需要三格填方时施工允许八格侧填，恰好超出一格才拒绝。
        int[] heights = {100, 100, 100};
        assertNull(OrdinaryFillPreflight.deepestConflict(CENTER, COLUMNS, heights,
                column -> column.equals(LOW_EDGE) ? 92 : 97));
        var failure = OrdinaryFillPreflight.deepestConflict(CENTER, COLUMNS, heights,
                column -> column.equals(LOW_EDGE) ? 91 : 97);
        assertNotNull(failure);
        assertEquals(8, failure.limit());
        assertEquals(9, failure.depth());
        assertNull(OrdinaryFillPreflight.deepestConflict(CENTER, COLUMNS, heights,
                column -> column.equals(LOW_EDGE) ? Integer.MAX_VALUE : 97));
    }

    @Test
    void aSideFillLimitLowersOnlyTheNecessaryApproachAndKeepsThePins() {
        // 填方缺两格时，隔站限坡只应影响冲突站前后，远处合格的路面必须保留。
        int[] planned = {100, 100, 100, 100, 100, 100, 100, 100, 100};
        int[] caps = planned.clone();
        caps[4] = 98;
        boolean[] fixed = {true, false, false, false, false, false, false, false, true};
        assertArrayEquals(new int[]{100, 100, 99, 99, 98, 99, 99, 100, 100},
                OrdinaryFillPreflight.lowerNearConflicts(planned, caps, fixed, 1, 1));
        fixed[2] = true;
        assertNull(OrdinaryFillPreflight.lowerNearConflicts(planned, caps, fixed, 1, 1));
    }
}
