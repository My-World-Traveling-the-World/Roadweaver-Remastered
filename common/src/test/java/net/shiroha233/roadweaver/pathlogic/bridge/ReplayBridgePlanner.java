/* 文件职责：把列高回放的水面和内置模板接入正式桥梁投影。 */
package net.shiroha233.roadweaver.pathlogic.bridge;

import java.io.IOException;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.pathlogic.construction.RoadConstructionVolumePlanner;
import net.shiroha233.roadweaver.structures.registry.BridgeTemplateStructureRegistry.BridgeTemplate;
import net.shiroha233.roadweaver.structures.registry.ReplayBridgeTemplates;

public final class ReplayBridgePlanner implements BridgeSegmentPlannerNew.PlanningAccess,
        RoadConstructionVolumePlanner.TemplateBridgeProvider {
    private final ReplayBridgeTemplates templates;
    private final RoadConstructionVolumePlanner.WatercourseLookup water;

    public ReplayBridgePlanner(RoadConstructionVolumePlanner.WatercourseLookup water) throws IOException {
        templates = new ReplayBridgeTemplates();
        this.water = water;
    }

    @Override public BridgeTemplate template(int seed) { return templates.choose(seed); }
    @Override public boolean isOpenWater(BlockPos pos) { return water.isWatercourse(pos.getX(), pos.getZ()); }

    public static BridgeConstructionWater columnWater(RoadConstructionVolumePlanner.Context context) {
        return (column, deck) -> {
            int x = column.getX(), z = column.getZ();
            int floor = context.foundation().sample(x, z);
            int surface = context.terrain().sample(x, z);
            return floor < surface && surface > deck && floor <= deck + ScenicBridgeShell.SIDE_REACH;
        };
    }

    @Override
    public RoadConstructionVolumePlanner.TemplateBridgePlan plan(RoadConstructionVolumePlanner.BridgeStation station) {
        var plan = BridgeSegmentPlannerNew.plannedBridgeWithAccess(this, station.line(), station.segment(),
                station.middle(), station.previous(), station.deckY(), station.landing());
        return new RoadConstructionVolumePlanner.TemplateBridgePlan(plan.blocks(), plan.centerChunkHandles());
    }
}
