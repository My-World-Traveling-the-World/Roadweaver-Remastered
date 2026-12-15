/* 文件职责：用施工横断面规则找出普通路幅超限侧列。 */
package net.shiroha233.roadweaver.pathlogic.construction;

import java.util.List;
import java.util.function.ToIntFunction;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileFeasibility;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileSlopeLimits;

/** 用已知旱地的实际铺面列检查侧坡，缺值和水列交给各自的终验。 */
public final class OrdinaryFillPreflight {
    private OrdinaryFillPreflight() {}

    public record Conflict(BlockPos pavingColumn, int terrainY, int depth, int limit, int reliefLift) {}

    /** 以上次可走剖面为上界，只向两侧传播降坡必须的改动。固定入口和物理跨度不能随坡下沉。 */
    public static int[] lowerNearConflicts(int[] plannedY, int[] sideCaps, boolean[] fixed, int step, int perTwo) {
        return lowerNearConflicts(plannedY, sideCaps, fixed, step, perTwo, null);
    }

    public static int[] lowerNearConflicts(int[] plannedY, int[] sideCaps, boolean[] fixed, int step, int perTwo,
                                            ProfileSlopeLimits slopes) {
        int[] caps = plannedY.clone();
        for (int i = 0; i < caps.length; i++) caps[i] = Math.min(caps[i], sideCaps[i]);
        if (slopes != null) {
            var gentle = preserveFixed(slopes.upperEnvelope(caps), plannedY, fixed);
            if (gentle != null) return gentle;
        }
        return preserveFixed(ProfileFeasibility.upperEnvelope(caps, step, perTwo), plannedY, fixed);
    }

    /** 负高程使用同一坡度包络，得到满足局部抬升的最低剖面。 */
    public static int[] raiseNearConflict(int[] plannedY, int station, int lift, boolean[] fixed, int step, int perTwo,
                                          ProfileSlopeLimits slopes) {
        int[] negated = new int[plannedY.length];
        for (int i = 0; i < negated.length; i++) negated[i] = -plannedY[i];
        int[] caps = negated.clone();
        caps[station] -= lift;
        int[] profile = lowerNearConflicts(negated, caps, fixed, step, perTwo, slopes);
        if (profile == null) return null;
        for (int i = 0; i < profile.length; i++) profile[i] = -profile[i];
        return profile;
    }

    private static int[] preserveFixed(int[] profile, int[] plannedY, boolean[] fixed) {
        for (int i = 0; i < profile.length; i++) if (fixed[i] && profile[i] != plannedY[i]) return null;
        return profile;
    }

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
        BlockPos deepestColumn = null;
        int deepestTerrain = 0, deepestDepth = limit;
        for (int i = 0; i < columns.size(); i++) {
            if (i == center) continue;
            BlockPos column = columns.get(i);
            int terrain = dryTerrainY.applyAsInt(column);
            if (terrain == Integer.MAX_VALUE) continue;
            int depth = heights[i] - terrain;
            if (depth > deepestDepth) {
                deepestColumn = column.atY(heights[i]);
                deepestTerrain = terrain;
                deepestDepth = depth;
            }
        }
        if (deepestColumn == null) return null;
        // 当中心刚跨入允许短填方的范围，施工才允许较深的侧填。先排除升高后仍超限的断面，
        // 其余由调用方重验完整路幅，因为邻站和对角列不一定与本站同步抬升。
        int centerFill = RoadConstructionSafety.MAX_FILL_DEPTH + 1;
        int lift = centerY + centerFill - targetY;
        if (lift <= 0 || deepestDepth + lift > RoadConstructionSafety.crossSectionFillLimit(0, centerFill)) lift = 0;
        return new Conflict(deepestColumn, deepestTerrain, deepestDepth, limit, lift);
    }
}
