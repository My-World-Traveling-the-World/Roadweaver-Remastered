/* 文件职责：局部重搜首稿的缺坡段或补采瓦片附近的路段，沿用窗口外的站位和施工模式。 */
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
        return searchWindow(level, edge, config, cache, draft, terrain, road, window, tiles, margin,
                StreamsReflowingCompat.openSession(level));
    }

    /** 四向已比完且没有缺片时，先使用现有瓦片加密冲突段。无法重现同一缺坡的首稿交回整路入口。 */
    static RawPathSearch.Draft tryGradeSplice(ServerLevel level, StructureConnection edge, PathfindingCostConfig config,
            TerrainSamplingCache cache, RawPathSearch.Draft draft, CoarseTerrainRegion terrain, int margin) {
        if (!(draft.path() instanceof PlannedRoute road) || road.size() < 4) return draft;
        for (var point : road) {
            if (!terrain.contains(point.getX(), point.getZ())) return draft;
        }
        var rivers = StreamsReflowingCompat.openSession(level);
        var sketch = CoarseTerrainProfilePlanner.applyHeightAwareModes(road, terrain, config, rivers).sketch();
        if (rivers.isFailed() || sketch.gradeDeficit() != draft.deficit()) return draft;
        var window = Window.grade(road, sketch, margin);
        if (window == null) return draft;
        return searchWindow(level, edge, config, cache, draft, terrain, road, window, List.of(), margin, rivers);
    }

    private static RawPathSearch.Draft searchWindow(ServerLevel level, StructureConnection edge,
            PathfindingCostConfig config, TerrainSamplingCache cache, RawPathSearch.Draft draft,
            CoarseTerrainRegion terrain, PlannedRoute road, Window window, List<CoarseTerrainTileKey> tiles,
            int margin, StreamsReflowingCompat.SamplingSession rivers) {
        long started = System.nanoTime();
        var from = road.get(window.first());
        var to = road.get(window.last());
        boolean gradeRetry = tiles.isEmpty();
        var bounds = gradeRetry ? Bounds.around(List.of(from, to), margin, terrain.step())
                : Bounds.around(road.subList(window.first(), window.last() + 1), margin, terrain.step());
        var clipped = terrain.slice(bounds.minX(), bounds.minZ(), bounds.maxX(), bounds.maxZ());
        try (var ignored = StructureAvoidanceService.activatePlanningSnapshot(level, edge, 0)) {
            int step = gradeRetry ? config.effectivePathGridStep() : terrain.step();
            var local = config.forCoarseRetry(terrain.step(), step, margin);
            var ban = local.corridorBan();
            if (ban == null) ban = CorridorBan.NONE;
            var fromVillage = ObstacleJudge.activeVillageApproachBox(edge, true);
            var toVillage = ObstacleJudge.activeVillageApproachBox(edge, false);
            if (fromVillage != null) ban = ban.withVillageBox(fromVillage);
            if (toVillage != null) ban = ban.withVillageBox(toVillage);
            local.setCorridorBan(ban);
            var section = new StructureConnection(from, to, edge.status());
            // 原村口的准确标高必须参与接坡，不能搜完以后才把粗地面抬回村口。湿口沿用原水深。
            var field = gradeRetry ? window.lockEnds(road, clipped) : clipped;
            var missing = clipped.new MissingTiles(1);
            var replacement = RouteProfileTendency.evaluate(section, () ->
                    RawPathSearch.measure(() -> gradeRetry
                            ? RawPathSearch.previewSplice(level, section, local, cache, field, rivers)
                            : RawPathSearch.find(level, section, local, cache, field, 0, edge), missing)).result();
            TaskFailures.throwIfInterrupted();
            var result = gradeRetry && (missing.size() > 0 || touchesBoundary(replacement.path(), clipped, step))
                    ? rejected(draft, "frontier")
                    : merge(draft, road, replacement, window, terrain, local, rivers);
            if (gradeRetry && result != draft && rivers.planningEvidence() == null) return rejected(draft, "water_unknown");
            LOGGER.info("【粗稿局部补搜】 [ROAD-COARSE-FRONTIER] from={} to={} stations={}..{}/{} tiles={} "
                            + "gridStep={} searchPadding={} initialDeficit={} expandedDeficit={} accepted={} elapsedMs={}",
                    edge.from(), edge.to(), window.first(), window.last(), road.size(), tiles, step, margin,
                    draft.deficit(), result.deficit(), result != draft, (System.nanoTime() - started) / 1_000_000L);
            return result;
        } catch (RuntimeException failure) {
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            LOGGER.warn("【局部重搜失败，保留首稿】 from={} to={}", edge.from(), edge.to(), failure);
            return draft;
        } finally {
            clipped.dispose();
        }
    }

    /** 留出一个网格及完整路幅，避免把贴着裁剪边或空瓦片的局部候选当成收敛结果。 */
    static boolean touchesBoundary(List<BlockPos> path, PathTerrainField terrain, int step) {
        if (path == null || path.size() < 2) return true;
        int guard = Math.max(1, step) + ObstacleJudge.planningRoadRadius();
        for (var point : path) {
            for (int dx = -guard; dx <= guard; dx += guard) {
                for (int dz = -guard; dz <= guard; dz += guard) {
                    if (!terrain.contains(point.getX() + dx, point.getZ() + dz)) return true;
                }
            }
        }
        return false;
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
                || RawPathSearch.hasCoarseStructureConflict(path)) {
            return rejected(draft, "collision");
        }
        var alternatives = new ArrayList<>(PlannedRoute.alternativesOf(road));
        alternatives.addFirst(road);
        return new RawPathSearch.Draft(new PlannedRoute(path, modes).withAlternatives(alternatives), deficit);
    }

    private static RawPathSearch.Draft rejected(RawPathSearch.Draft draft, String reason) {
        LOGGER.info("【局部草稿保留原线路】 [ROAD-COARSE-FRONTIER] reason={}", reason);
        return draft;
    }

    private static void append(List<BlockPos> path, List<PlannedRoute.Mode> modes, PlannedRoute road, int first, int end) {
        for (int i = first; i < end; i++) {
            path.add(road.get(i));
            modes.add(road.modeAt(i));
        }
    }

    record Window(int first, int last) {
        PathTerrainField lockEnds(PlannedRoute road, PathTerrainField terrain) {
            var from = first == 0 && road.modeAt(first) == PlannedRoute.Mode.ROAD ? road.get(first) : null;
            var to = last == road.size() - 1 && road.modeAt(last) == PlannedRoute.Mode.ROAD ? road.get(last) : null;
            return from == null && to == null ? terrain : new ConfirmedLandingTerrain(terrain, from, to);
        }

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
            return withRoadEnds(path, first, last);
        }

        static Window grade(PlannedRoute path, CoarseRouteSketch sketch, int margin) {
            int first = sketch.firstWorst(), last = sketch.lastWorst();
            if (first < 0 || last < first) return null;
            // 端点不能只修最后一个陡格，须包含限制它的低点。两侧各留出补足高差的最短行程。
            if (sketch.climb() != null && sketch.climb().missingHeight() == sketch.gradeDeficit()) {
                first = Math.min(first, sketch.climb().limiting());
                last = Math.max(last, sketch.climb().limiting());
            }
            double run = sketch.gradeDeficit() / CoarseHeightAwarePlanner.maxGradeFraction();
            for (double rest = run; first > 0 && rest > 0; first--) {
                rest -= CoarseRouteSketch.gradeDistance(path.get(first - 1), path.get(first), false);
            }
            for (double rest = run; last + 1 < path.size() && rest > 0; last++) {
                rest -= CoarseRouteSketch.gradeDistance(path.get(last), path.get(last + 1), false);
            }
            var window = withRoadEnds(path, first, last);
            if (window == null) return null;
            double length = 0;
            for (int i = window.first() + 1; i <= window.last(); i++) {
                length += CoarseRouteSketch.gradeDistance(path.get(i - 1), path.get(i), true);
                if (length > margin) return null;
            }
            return window;
        }

        private static Window withRoadEnds(PlannedRoute path, int first, int last) {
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
