/* 文件职责：从存档实块读取绕行断面的侧填限制，交给正常的规划修坡流程。 */
package net.shiroha233.roadweaver.pathlogic.pathcalc;

import java.util.function.Function;
import net.minecraft.world.level.WorldGenLevel;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.construction.OrdinaryFillPreflight;
import net.shiroha233.roadweaver.pathlogic.construction.RoadConstructionVolumePlanner;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;

public final class SavedDetourProfile {
    private SavedDetourProfile() {}

    public static RoadData fit(RoadData base, RoadData detour, WorldGenLevel world) {
        var fixed = PathFinalizeOps.detourFixedStations(base, detour);
        Function<RoadData, RoadPathCalculator.ConstructionContinuity> inspect =
                road -> inspectShoulders(road, world, fixed);
        var initial = inspect.apply(detour);
        if (!initial.unsafeSideFill()) return detour;
        return RoadPathCalculator.repairSideFillProfile(detour, initial, fixed, inspect);
    }

    /** 原档已有施工痕迹，只为本次可调整的路幅求侧填上界。挖填和净空随后逐站实铺验证。 */
    private static RoadPathCalculator.ConstructionContinuity inspectShoulders(
            RoadData road, WorldGenLevel world, boolean[] fixed) {
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        var masks = ConstructionSpanMasks.of(road, 4);
        int[] profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        int[] caps = null;
        for (int i = 0; i < profile.length; i++) {
            if (fixed[i]) continue;
            var segment = road.roadSegmentList().get(i);
            var columns = segment.positions();
            int[] heights = RoadConstructionVolumePlanner.ordinaryRoadHeights(centers, profile, masks, segment, i);
            int[] terrain = RoadConstructionSafety.sampleRoadbed(world, columns, heights);
            var conflict = OrdinaryFillPreflight.deepestConflict(segment.middlePos(), columns, heights,
                    column -> terrain[columns.indexOf(column)]);
            if (conflict == null) continue;
            if (caps == null) caps = profile.clone();
            caps[i] -= conflict.depth() - conflict.limit();
        }
        return new RoadPathCalculator.ConstructionContinuity(caps != null, caps, -1, 0, 0, 0, -1, 0, null, null);
    }
}
