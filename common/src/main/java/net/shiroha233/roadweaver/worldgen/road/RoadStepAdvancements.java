/* 文件职责：根据主世界玩家脚下已完工的真实铺面授予道路进度。 */
package net.shiroha233.roadweaver.worldgen.road;

import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.WorldGenLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver;
import net.shiroha233.roadweaver.persistence.RoadConstructionLedger;

public final class RoadStepAdvancements {
    private static final ResourceLocation FIRST = ResourceLocation.fromNamespaceAndPath("roadweaver", "road_first_step_1");
    private static final ResourceLocation PAVED = ResourceLocation.fromNamespaceAndPath("roadweaver", "road_first_step_2");

    private RoadStepAdvancements() {}

    public static void tick(ServerLevel overworld) {
        if (overworld.players().isEmpty()) return;
        var manager = overworld.getServer().getAdvancements();
        var first = manager.get(FIRST);
        var paved = manager.get(PAVED);
        for (var player : overworld.players()) {
            if (!player.onGround() || player.isSpectator() || player.isPassenger()) continue;
            boolean needsFirst = pending(player, first);
            boolean needsPaved = pending(player, paved);
            if (!needsFirst && !needsPaved) continue;
            var foot = player.getOnPos();
            var chunk = new ChunkPos(foot);
            if (!RoadConstructionLedger.hasCompletedRoad(overworld, chunk)
                    || !RoadConstructionLedger.isAvailable(overworld)) continue;
            var plan = RoadWorldgenPlanCache.get(overworld, chunk, ConfigService.get());
            for (var slice : plan.slices()) {
                boolean artificial = slice.road().roadType() == 0;
                if (!needsFirst && !artificial) continue;
                if (!RoadConstructionLedger.isComplete(overworld, chunk, slice.fingerprint())
                        || !matches(overworld, slice, foot)) continue;
                if (needsFirst) player.getAdvancements().award(first, "entered_road");
                if (artificial && needsPaved) player.getAdvancements().award(paved, "entered_road");
                if (artificial || !needsPaved) break;
                needsFirst = false;
            }
        }
    }

    private static boolean pending(ServerPlayer player, AdvancementHolder goal) {
        return goal != null && !player.getAdvancements().getOrStartProgress(goal).isDone();
    }

    /** 先按切片筛列，再沿用施工的半砖、隧道及群系选材规则，排除桥下、借道与保护缺口。 */
    static boolean matches(WorldGenLevel level, RoadChunkSlice slice, BlockPos foot) {
        var road = slice.road();
        if (road.targetY().size() != road.roadSegmentList().size()) return false;
        for (int i = 0; i < slice.segmentCount(); i++) {
            int station = slice.segmentIndexAt(i);
            var segment = road.roadSegmentList().get(station);
            if (segment.positions().stream().noneMatch(p -> p.getX() == foot.getX() && p.getZ() == foot.getZ())) continue;
            var masks = ConstructionSpanMasks.of(road, 0);
            if (masks.protectedGapAt(station) || masks.networkReuseAt(station)
                    || masks.preserveGradeAt(station) && !masks.directCrossingAt(station)) continue;
            var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
            int[] profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
            var cells = masks.tunnelAt(station)
                    ? SegmentPaver.plannedTunnelPavement(road, station, centers, profile, masks)
                    : SegmentPaver.plannedOrdinaryPavement(road, station, centers, profile, masks);
            for (var cell : cells) {
                if (foot.equals(cell.position())
                        && SegmentPaver.matchesPavementCell(level, road, cell, level.getBlockState(foot))) return true;
            }
        }
        return false;
    }
}
