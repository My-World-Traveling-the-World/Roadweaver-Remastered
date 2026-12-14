/* 文件职责：用历史精采列和真实结构快照，离线执行落盘前的施工体积校验。 */
package net.shiroha233.roadweaver.pathlogic.validation;

import java.util.Map;
import java.util.Set;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathlogic.construction.RoadConstructionVolumePlanner;
import net.shiroha233.roadweaver.pathlogic.structures.PlanningSnapshot;

public final class HistoricalConstructionReplay {
    private HistoricalConstructionReplay() {}

    public static FinalRoadWaterValidator.ValidationResult water(RoadData road, Map<Long, AccurateHeightSample> samples) {
        var settings = ConfigService.routeSettings();
        return FinalRoadWaterValidator.validate(road, settings.tunnelClearHeight(), settings.bridgeDeckClearance(), (x, z) -> {
            var sample = column(samples, x, z);
            return sample.oceanFloorWg() < sample.worldSurfaceWg()
                    ? FinalRoadWaterValidator.WaterColumn.wet(sample.worldSurfaceWg(), sample.oceanFloorWg())
                    : FinalRoadWaterValidator.WaterColumn.dry();
        });
    }

    private static RoadConstructionVolumePlanner.Context context(Map<Long, AccurateHeightSample> samples) {
        return new RoadConstructionVolumePlanner.Context(ConfigService.captureRouteSettings(),
                (x, z) -> column(samples, x, z).motionBlockingNoLeaves(),
                (x, z) -> column(samples, x, z).oceanFloorWg(),
                null, null, null, (x, z, roofY) -> column(samples, x, z).worldSurfaceWg() <= roofY);
    }

    /** 这条村口绕行应从另一条旧路旁经过，连洞壳也要避开旧铺面所在列。 */
    public static boolean avoidsRoad(RoadData road, Map<Long, AccurateHeightSample> samples, Set<Long> oldPavement) {
        return RoadConstructionVolumePlanner.visit(road, context(samples),
                volume -> !oldPavement.contains(AccurateHeightSample.key(volume.x(), volume.z())));
    }

    /** 陆地回放只接受实际碰撞作为反例，缺少精采列或体积无效都应使测试失败。 */
    public static boolean safe(PlanningSnapshot snapshot, RoadData road, Map<Long, AccurateHeightSample> samples) {
        var result = FinalRoadStructureValidator.validate(snapshot, road, context(samples));
        if (!result.safe() && result.collision() == null) {
            throw new AssertionError("历史路线施工体积无效 " + result.reason());
        }
        return result.safe();
    }

    private static AccurateHeightSample column(Map<Long, AccurateHeightSample> samples, int x, int z) {
        var sample = samples.get(AccurateHeightSample.key(x, z));
        if (sample == null) throw new AssertionError("施工回放缺少精采列 x=" + x + " z=" + z);
        return sample;
    }
}
