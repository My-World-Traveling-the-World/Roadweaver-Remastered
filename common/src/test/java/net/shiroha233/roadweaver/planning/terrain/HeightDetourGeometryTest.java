/* 文件职责：用实机坏站和可施工的对照验证局部绕行合并。 */
package net.shiroha233.roadweaver.planning.terrain;

import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class HeightDetourGeometryTest {
    @Test
    void shardedHairpinCannotLoseItsSectionDirection() {
        // 复现固定路线实测的 375..378 站，第二次经过的路面比第一次低两格。
        var path = List.of(new BlockPos(1670, 88, -2678), new BlockPos(1668, 87, -2676),
                new BlockPos(1670, 86, -2678), new BlockPos(1668, 85, -2676));
        assertFalse(AccurateGradeRepairPlanner.hasBuildableHeightDetour(path, 5));
        assertEquals("reversed-section", HeightDetourGeometry.conflict(path, 5).reason());
    }

    @Test
    void newDetourCannotBlockAnExistingRoadLegOutsideTheWindow() {
        var upper = new BlockPos(2, 66, 0);
        var start = new BlockPos(2, 64, 2);
        var end = new BlockPos(1, 64, -1);
        var path = List.of(upper, upper.east(), upper.east().south(2), start,
                new BlockPos(0, 64, 1), end, end.west());
        var lower = List.of(start, new BlockPos(2, 64, 0), end);
        assertTrue(AccurateGradeRepairPlanner.hasBuildableHeightDetour(lower, 5),
                "只看窗内找不到未改上层");
        assertNull(HeightDetourGeometry.splice(path, 3, 5, lower, 5),
                "上层楼板会占用下层净空");
        assertEquals(path, HeightDetourGeometry.splice(path, 3, 5, path.subList(3, 6), 5),
                "分开两条路腿后仍保有原入口与出口");
    }

    @Test
    void crossesAtTheSameGradeOrWithEnoughVerticalRoom() {
        var loop = List.of(new BlockPos(1, 64, 0), new BlockPos(0, 64, 0),
                new BlockPos(-1, 64, 0), new BlockPos(0, 64, 1));
        var atGrade = new java.util.ArrayList<>(loop);
        atGrade.add(new BlockPos(0, 64, 0));
        atGrade.add(new BlockPos(0, 64, -1));
        assertTrue(AccurateGradeRepairPlanner.hasBuildableHeightDetour(atGrade, 5));

        // 环路以一格台阶累积爬升，进入交叉时留六格给下方路面。
        var elevated = List.of(new BlockPos(-1, 64, 0), new BlockPos(0, 64, 0),
                new BlockPos(1, 65, 0), new BlockPos(2, 66, 0), new BlockPos(3, 67, 1),
                new BlockPos(2, 68, 2), new BlockPos(1, 69, 2), new BlockPos(0, 70, 1),
                new BlockPos(0, 70, 0), new BlockPos(0, 70, -1));
        assertTrue(AccurateGradeRepairPlanner.hasBuildableHeightDetour(elevated, 5));
    }
}
