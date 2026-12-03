/* 文件职责：用施工横断面规则找出普通路幅超限侧列。 */
package net.shiroha233.roadweaver.pathlogic.construction;

import java.util.List;
import java.util.function.ToIntFunction;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;

/** 用已知旱地的实际铺面列检查侧坡，缺值和水列交给各自的终验。 */
public final class OrdinaryFillPreflight {
    private OrdinaryFillPreflight() {}

    public record Conflict(BlockPos pavingColumn, int terrainY, int depth, int limit) {}

    public static Conflict deepestConflict(BlockPos station, List<BlockPos> columns, int[] heights,
            ToIntFunction<BlockPos> dryTerrainY) {
        int center = RoadConstructionSafety.nearestColumnIndex(columns, station);
        if (center < 0) return null;
        int centerY = dryTerrainY.applyAsInt(columns.get(center));
        // 不能从未知中心或水列推断普通路基的边坡预算。
        if (centerY == Integer.MAX_VALUE) return null;
        int targetY = heights[center];
        int limit = RoadConstructionSafety.crossSectionFillLimit(
                Math.max(0, centerY - targetY), Math.max(0, targetY - centerY));
        Conflict deepest = null;
        for (int i = 0; i < columns.size(); i++) {
            if (i == center) continue;
            BlockPos column = columns.get(i);
            int terrain = dryTerrainY.applyAsInt(column);
            if (terrain == Integer.MAX_VALUE) continue;
            int depth = heights[i] - terrain;
            if (depth > limit && (deepest == null || depth > deepest.depth())) {
                deepest = new Conflict(column.atY(heights[i]), terrain, depth, limit);
            }
        }
        return deepest;
    }
}
