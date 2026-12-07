package net.shiroha233.roadweaver.pathlogic.construction;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 受保护路面与底层的分流优先级回归。
 *
 * <p>两类保护不能合成同一个条件</p>
 * <pre>
 * boolean protectedColumn = isProtectedPreparedBlock(pos) || isProtectedPreparedBlock(pos.below());
 * if (protectedColumn) continue;
 * </pre>
 * <p>路面受保护直接拒建。底层受保护需核验既有铺面与定稿是否一致，
 * 符合时保留原位，其余情况记录真实缺口。</p>
 *
 * <p><b>为什么不能简单「两种都不跳过」</b>：那条路会走
 * {@code SurfacePlacementUtil.placeOnSurface} → {@code RoadBlockPlacer.placeRoadBlock}，
 * 而后者**无条件** {@code setBlock(pos.below(), chosen)}，正好把受保护的那一格覆盖掉
 * （台账警告的「覆盖受保护方块」）。所以「只有路基受保护」必须走保留底层的核验路径
 * {@link SegmentPaver.ColumnAction#PAVE_SURFACE_ONLY}。向 pos 另铺整砖会现场抬高一格，不能补建。</p>
 *
 * <p>本测试钉的是**优先级**：路面格受保护永远优先于路基受保护，两者都受保护时必须跳过。
 * 这一条一旦写反，表现是「受保护方块被路面替换」——静默、不可回滚、但质量指标完全不报警。</p>
 */
final class ProtectedColumnActionTest {

    private static SegmentPaver.ColumnAction classify(boolean surface, boolean roadbed) {
        return SegmentPaver.classifyProtectedColumn(surface, roadbed);
    }

    @Test
    void surfaceProtectionWinsOverRoadbedProtection() {
        // 两者都受保护：必须跳过 —— 跳过的是受保护方块自己那一格。
        assertEquals(SegmentPaver.ColumnAction.SKIP, classify(true, true));
    }

    @Test
    void protectedSurfaceIsAlwaysSkipped() {
        assertEquals(SegmentPaver.ColumnAction.SKIP, classify(true, false));
    }

    @Test
    void protectedRoadbedUsesTheExistingPavementCheck() {
        // 分流后由真实施工循环判断保留定稿或记录缺口。
        assertEquals(SegmentPaver.ColumnAction.PAVE_SURFACE_ONLY, classify(false, true));
    }

    @Test
    void ordinaryColumnKeepsTheFullPlacementPath() {
        assertEquals(SegmentPaver.ColumnAction.PAVE_NORMAL, classify(false, false));
    }

    @Test
    void onlyTheSurfaceOnlyPathAvoidsRewritingTheCellBelow() {
        // 行为契约：只有 PAVE_SURFACE_ONLY 允许绕开 placeOnSurface。
        for (boolean surface : new boolean[]{false, true}) {
            for (boolean roadbed : new boolean[]{false, true}) {
                SegmentPaver.ColumnAction action = classify(surface, roadbed);
                boolean mayUsePlaceOnSurface = action != SegmentPaver.ColumnAction.PAVE_SURFACE_ONLY;
                if (action == SegmentPaver.ColumnAction.SKIP) {
                    // 跳过路径根本不写方块，placeOnSurface 不会被调用；这里只要求它不是那条窄路径。
                    mayUsePlaceOnSurface = true;
                }
                if (!surface && roadbed) {
                    assertEquals(false, mayUsePlaceOnSurface,
                            "只有路基受保护时必须走窄路径，否则 placeOnSurface 会覆盖 pos.below()");
                }
            }
        }
    }
}
