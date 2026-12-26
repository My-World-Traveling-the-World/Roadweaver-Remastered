/* 文件职责：只替换首稿靠近新采样瓦片的路段，沿用窗口外的站位和施工模式。 */
package net.shiroha233.roadweaver.planning.terrain;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.core.model.PlannedRoute;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathfinding.impl.CorridorBan;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainRegion;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainTileKey;
import net.shiroha233.roadweaver.pathlogic.structures.ObstacleJudge;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import net.shiroha233.roadweaver.planning.RouteProfileTendency;
import net.shiroha233.roadweaver.util.TaskFailures;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class CoarseFrontierRetry {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");

    private CoarseFrontierRetry() {}

    static boolean touchesDraft(PlannedRoute draft, List<CoarseTerrainTileKey> tiles, int margin) {
        return Window.near(draft, tiles, margin) != null;
    }

    private static boolean nearTile(BlockPos point, CoarseTerrainTileKey tile, int margin) {
        return point.getX() >= tile.minBlockX() - margin && point.getX() < tile.maxBlockXExclusive() + margin
                && point.getZ() >= tile.minBlockZ() - margin && point.getZ() < tile.maxBlockZExclusive() + margin;
    }

    static RawPathSearch.Draft trySplice(ServerLevel level, StructureConnection edge, PathfindingCostConfig config,
            TerrainSamplingCache cache, RawPathSearch.Draft draft, CoarseTerrainRegion terrain,
            List<CoarseTerrainTileKey> tiles, int margin) {
        if (!(draft.path() instanceof PlannedRoute road) || road.size() < 4) return draft;
        tiles = tiles.stream().filter(tile -> terrain.contains(tile.minBlockX(), tile.minBlockZ())).toList();
        var window = Window.near(road, tiles, margin);
        if (window == null) return draft;
        long started = System.nanoTime();
        var bounds = Bounds.around(road.subList(window.first(), window.last() + 1), margin, terrain.step());
        var clipped = terrain.slice(bounds.minX(), bounds.minZ(), bounds.maxX(), bounds.maxZ());
        try (var ignored = StructureAvoidanceService.activatePlanningSnapshot(level, edge, 0)) {
            int step = terrain.step();
            var local = config.forCoarseRetry(step, step, margin);
            var ban = local.corridorBan();
            if (ban == null) ban = CorridorBan.NONE;
            var fromVillage = ObstacleJudge.activeVillageApproachBox(edge, true);
            var toVillage = ObstacleJudge.activeVillageApproachBox(edge, false);
            if (fromVillage != null) ban = ban.withVillageBox(fromVillage);
            if (toVillage != null) ban = ban.withVillageBox(toVillage);
            local.setCorridorBan(ban);
            var from = road.get(window.first());
            var to = road.get(window.last());
            var section = new StructureConnection(from, to, edge.status());
            var replacement = RouteProfileTendency.evaluate(section, () ->
                    RawPathSearch.measure(() -> RawPathSearch.find(level,
                            section, local, cache, clipped, 0, edge))).result();
            var result = merge(draft, road, replacement, window, terrain, local,
                    StreamsReflowingCompat.openSession(level));
            LOGGER.info("【补片后沿用首稿并局部补搜】 [ROAD-COARSE-FRONTIER] from={} to={} stations={}..{}/{} tiles={} "
                            + "initialDeficit={} expandedDeficit={} accepted={} elapsedMs={}",
                    edge.from(), edge.to(), window.first(), window.last(), road.size(), tiles,
                    draft.deficit(), result.deficit(), result != draft, (System.nanoTime() - started) / 1_000_000L);
            return result;
        } catch (RuntimeException failure) {
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            LOGGER.warn("【补片局部重搜失败，保留首稿】 from={} to={}", edge.from(), edge.to(), failure);
            return draft;
        } finally {
            clipped.dispose();
        }
    }

    static RawPathSearch.Draft merge(RawPathSearch.Draft draft, PlannedRoute road,
            RawPathSearch.Draft replacement, Window window, PathTerrainField terrain, PathfindingCostConfig config,
            StreamsReflowingCompat.SamplingSession rivers) {
        if (!(replacement.path() instanceof PlannedRoute local) || local.size() < 2
                || !local.getFirst().equals(road.get(window.first()))
                || !local.getLast().equals(road.get(window.last()))) return rejected(draft, "endpoints");
        var path = new ArrayList<BlockPos>();
        var modes = new ArrayList<PlannedRoute.Mode>();
        append(path, modes, road, 0, window.first());
        append(path, modes, local, 0, local.size());
        append(path, modes, road, window.last() + 1, road.size());
        if (road.equals(path)) return rejected(draft, "unchanged");
        if (!RawPathSearch.allowedByCorridor(config, path)) return rejected(draft, "corridor");
        var checked = CoarseTerrainProfilePlanner.applyHeightAwareModes(path, terrain, config, rivers);
        double deficit = checked.sketch().gradeDeficit();
        var checkedPath = checked.sketch().plannedRoute(checked.stations());
        if (!(deficit < draft.deficit())) return rejected(draft, "slope");
        if (!checkedPath.equals(path) || !(checkedPath instanceof PlannedRoute confirmed)) {
            return rejected(draft, "profile_changed");
        }
        // 拼接重新计算的跨越边界须与各自草稿相容，避免把整段桥隧拆成普通路。
        for (int i = 0; i < confirmed.size(); i++) {
            if (confirmed.modeAt(i) != modes.get(i)) return rejected(draft, "span_changed");
        }
        int end = window.first() + local.size() - 1;
        if (CoarseClimbSplice.overlapsRetainedRoad(path, window.first(), end,
                ObstacleJudge.planningRoadRadius() * 2, CoarseHeightAwarePlanner.foldClearance())
                || RawPathSearch.hasCoarseStructureConflict(path, config.effectivePathGridStep())) {
            return rejected(draft, "collision");
        }
        var alternatives = new ArrayList<>(PlannedRoute.alternativesOf(road));
        alternatives.addFirst(road);
        return new RawPathSearch.Draft(new PlannedRoute(path, modes).withAlternatives(alternatives), deficit);
    }

    private static RawPathSearch.Draft rejected(RawPathSearch.Draft draft, String reason) {
        LOGGER.info("【补片局部草稿保留原线路】 [ROAD-COARSE-FRONTIER] reason={}", reason);
        return draft;
    }

    private static void append(List<BlockPos> path, List<PlannedRoute.Mode> modes, PlannedRoute road, int first, int end) {
        for (int i = first; i < end; i++) {
            path.add(road.get(i));
            modes.add(road.modeAt(i));
        }
    }

    record Window(int first, int last) {
        static Window near(PlannedRoute path, List<CoarseTerrainTileKey> tiles, int margin) {
            int first = path.size(), last = -1;
            for (int i = 0; i < path.size(); i++) {
                var p = path.get(i);
                for (var tile : tiles) {
                    if (!nearTile(p, tile, margin)) continue;
                    first = Math.min(first, i);
                    last = i;
                    break;
                }
            }
            if (last < 0) return null;
            first = Math.max(0, first - 1);
            last = Math.min(path.size() - 1, last + 1);
            // 跨越接边要留在普通地表站。多片覆盖全线时交回原整路重搜入口。
            while (first > 0 && path.modeAt(first) != PlannedRoute.Mode.ROAD) first--;
            while (last + 1 < path.size() && path.modeAt(last) != PlannedRoute.Mode.ROAD) last++;
            // 原路端点没有待保留的外侧跨度，可以直接用其锁定标高接坡。
            return first == 0 && last == path.size() - 1 ? null : new Window(first, last);
        }
    }
}
