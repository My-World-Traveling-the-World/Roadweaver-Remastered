/* 文件职责：承载隧道分段的路面列、洞身、洞壁、完整断面及灯位。 */
package net.shiroha233.roadweaver.pathlogic.tunnel;

import java.util.List;

import net.minecraft.core.BlockPos;

/**
 * 单站隧道断面的列坐标。每个位置的 X、Z 指定世界列，Y 是该列的施工基准高程。
 * 施工方据此向上展开净空、墙体和灯位，并按所属区块写入方块。
 *
 * @param road 路幅内各列，按目标高程插值
 * @param interior 路幅与两侧净空列，按水平坐标去重
 * @param walls 侧壁列，敞开侧省去相应墙体
 * @param shell 洞身和侧壁按水平坐标合并的断面范围
 * @param lantern 灯位基准列，实际灯位还要上移净空高度，可为空
 */
public record PlannedSection(List<BlockPos> road,
                             List<BlockPos> interior,
                             List<BlockPos> walls,
                             List<BlockPos> shell,
                             BlockPos lantern) {

    /**
     * 按完整三维坐标识别路面列。洞口清障从路面列的基准高度开始，
     * 两侧净空列从上一格开始，保留路肩。
     */
    boolean isRoadColumn(BlockPos column) {
        return column != null && road.contains(column);
    }
}
