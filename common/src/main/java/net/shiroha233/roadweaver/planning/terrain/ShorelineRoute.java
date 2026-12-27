/* 文件职责：只对已选走廊中的长水段试走两岸，用同一批精采列比较原桥和沿岸方案。 */
package net.shiroha233.roadweaver.planning.terrain;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.PlannedRoute;
import net.shiroha233.roadweaver.metric.WaterExposure;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import net.shiroha233.roadweaver.util.TaskFailures;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 走廊复用原瓦片、建筑快照和 BAND。备选与原路同端点，正式求坡失败时仍能交回整条原路。 */
record ShorelineRoute(PathTerrainField terrain, int width, double detourFactor, int narrowWidth) {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final int MIN_SPAN = 96;
    static final int APPROACH = 64;
    private static final int MAX_WINDOW = 1024;
    private static final int MAX_ATTEMPTS = 2;
    private static final int SURVEY_STEP = 4;

    @FunctionalInterface
    interface Search {
        List<BlockPos> route(BlockPos from, BlockPos to, PathTerrainField shore, int grid);
    }

    private record Window(int first, int last, double wet, double length) {}

    List<BlockPos> compare(PlannedRoute original, Search search,
            Function<List<BlockPos>, Map<BlockPos, CoarseVillageLanding.Column>> sample) {
        if (original.size() < 4 || detourFactor <= 0) return original;
        var windows = windows(original);
        if (windows.isEmpty()) return original;
        // 先处理靠后的长跨，前面的下标保持有效。相邻窗口的引道不能重复替换。
        var current = original;
        int limit = original.size();
        for (var window : windows) {
            TaskFailures.throwIfInterrupted();
            if (window.last() >= limit) continue;
            var replacement = tryShore(current, window, search, sample);
            if (replacement != null) {
                current = replacement;
                limit = window.first();
            }
        }
        if (current == original) return original;
        var alternatives = new ArrayList<>(PlannedRoute.alternativesOf(original));
        alternatives.addFirst(original);
        return current.withAlternatives(alternatives);
    }

    /** 忽略粗网格的一两处断点。只有确实命中过水提示的长段才发起另一趟局部搜索。 */
    private List<Window> windows(PlannedRoute path) {
        var windows = new ArrayList<Window>();
        int first = -1, last = -1;
        double wet = 0, gap = 0;
        for (int i = 0; i <= path.size(); i++) {
            boolean end = i == path.size();
            boolean tunnel = !end && path.modeAt(i) == PlannedRoute.Mode.TUNNEL;
            double step = end || i == 0 ? 0 : distance(path.get(i - 1), path.get(i));
            if (!end && !tunnel && (path.modeAt(i) == PlannedRoute.Mode.BRIDGE
                    || terrain.isRoutingWater(path.get(i).getX(), path.get(i).getZ()))) {
                if (first < 0) first = i;
                wet += step;
                last = i;
                gap = 0;
                continue;
            }
            if (first < 0) continue;
            gap += step;
            if (!end && !tunnel && gap <= 16) continue;
            if (wet >= Math.max(MIN_SPAN, narrowWidth)) {
                int from = approach(path, first, -1);
                int to = approach(path, last, 1);
                // 先算含两岸引道的实际路程。无法发起搜索的长跨不占后续窄口的名额。
                if (from < first && to > last && distance(path.get(from), path.get(to)) >= MIN_SPAN / 2) {
                    double length = length(path.subList(from, to + 1));
                    if (length <= MAX_WINDOW) windows.add(new Window(from, to, wet, length));
                }
            }
            first = -1;
            wet = 0;
        }
        if (windows.size() <= 1) return windows;
        return windows.stream().sorted(Comparator.comparingDouble(Window::wet).reversed()).limit(MAX_ATTEMPTS)
                .sorted(Comparator.comparingInt(Window::first).reversed()).toList();
    }

    private static int approach(PlannedRoute path, int index, int direction) {
        double length = 0;
        for (int next = index + direction; next >= 0 && next < path.size() && length < APPROACH; next += direction) {
            if (path.modeAt(next) != PlannedRoute.Mode.ROAD) break;
            length += distance(path.get(index), path.get(next));
            index = next;
        }
        return index;
    }

    private PlannedRoute tryShore(PlannedRoute path, Window window, Search search,
            Function<List<BlockPos>, Map<BlockPos, CoarseVillageLanding.Column>> sample) {
        var before = path.subList(window.first(), window.last() + 1);
        var from = before.getFirst();
        var to = before.getLast();
        double originalLength = window.length();
        long started = System.nanoTime();
        int grid = Math.clamp(terrain.step(), 4, 8);
        // 预留半幅和半个量化格，避免贴岸时粗采中心已上岸、外侧铺面仍浸水。
        int setback = Math.max(grid, width / 2 + (grid + 1) / 2);
        var proposed = search.route(from, to, new ShoreField(terrain, setback), grid);
        if (proposed == null || proposed.size() < 3 || proposed.equals(before)
                || !proposed.getFirst().atY(from.getY()).equals(from)
                || !proposed.getLast().atY(to.getY()).equals(to)
                || length(proposed) > WaterCostModel.landDetourCap(distance(from, to), originalLength, detourFactor)
                || CoarseFrontierRetry.touchesBoundary(proposed, terrain, grid)) return null;

        // 按相同步长补齐两条折线上的长边，避免平面拟合已把中间水列和陡坎省去。
        before = PathPostProcessor.densifyStationGaps(before, SURVEY_STEP);
        proposed = PathPostProcessor.densifyStationGaps(proposed, SURVEY_STEP);
        var probes = new LinkedHashSet<BlockPos>();
        for (var line : List.of(before, proposed)) {
            for (var point : line) probes.addAll(footprint(point));
        }
        TaskFailures.throwIfInterrupted();
        var columns = sample.apply(List.copyOf(probes));
        if (columns.size() != probes.size()) return null;
        var earlier = survey(before, columns);
        var later = survey(proposed, columns);
        if (earlier == null || later == null) return null;
        var selected = later.improves(earlier, narrowWidth) ? splice(path, window, later.line()) : null;
        LOGGER.info("【长跨沿岸复核】 [ROAD-SHORE] from={} to={} samples={} wet={}->{} longest={}->{} "
                        + "crossings={}->{} wide={}->{} length={}->{} rise={}->{} shoulder={}->{} "
                        + "deficit={}->{} accepted={} elapsedMs={}",
                from, to, columns.size(), Math.round(earlier.water().wet()), Math.round(later.water().wet()),
                Math.round(earlier.water().longest()), Math.round(later.water().longest()),
                earlier.water().crossings(), later.water().crossings(),
                earlier.water().wideCrossings(), later.water().wideCrossings(), Math.round(originalLength),
                Math.round(later.water().length()), earlier.rise(), later.rise(), earlier.shoulder(), later.shoulder(),
                earlier.deficit(), later.deficit(), selected != null,
                (System.nanoTime() - started) / 1_000_000L);
        return selected;
    }

    private List<BlockPos> footprint(BlockPos point) {
        int radius = width / 2;
        var center = point.atY(0);
        return radius == 0 ? List.of(center)
                : List.of(center, center.east(radius), center.west(radius), center.north(radius), center.south(radius));
    }

    private record Survey(PlannedRoute line, WaterExposure water, int rise, int shoulder, double deficit) {
        boolean improves(Survey before, int narrowWidth) {
            if (before.water.longest() < Math.max(MIN_SPAN, narrowWidth)
                    || water.longest() + 16 > before.water.longest() || water.wet() + 16 > before.water.wet()
                    || deficit > before.deficit || shoulder > Math.max(4, before.shoulder)) return false;
            // 允许一座长桥改成两座较短的桥，并留一次窄水口余量。限制细碎过水次数。
            if (water.wideCrossings() > before.water.wideCrossings() + 1
                    || water.crossings() > before.water.crossings() + 2) return false;
            return water.length() + water.penalty() + 4 * rise
                    < before.water.length() + before.water.penalty() + 4 * before.rise;
        }
    }

    private Survey survey(List<BlockPos> line, Map<BlockPos, CoarseVillageLanding.Column> samples) {
        int n = line.size();
        int[] ground = new int[n], top = new int[n], depth = new int[n];
        int rise = 0, shoulder = 0;
        var water = new WaterExposure(ConfigService.routeSettings().bridgeMergeGap(), narrowWidth);
        var positions = new ArrayList<BlockPos>(n);
        for (int i = 0; i < n; i++) {
            var point = line.get(i);
            var center = samples.get(point.atY(0));
            int y = ground[i] = center.height();
            positions.add(point.atY(y));
            for (var probe : footprint(point)) {
                var column = samples.get(probe);
                if (column.dry()) {
                    if (center.dry()) shoulder = Math.max(shoulder, Math.abs(column.height() - y));
                } else {
                    if (depth[i] == 0 || column.height() > top[i]) top[i] = column.height();
                    depth[i] = Math.max(depth[i], column.depth());
                }
            }
            if (i > 0) rise += Math.abs(y - ground[i - 1]);
            water.add(i == 0 ? 0 : distance(line.get(i - 1), point), depth[i] > 0);
        }
        if (depth[0] > 0 || depth[n - 1] > 0) return null;
        var sketch = CoarseRouteSketch.build(positions, ground, ground, top, depth,
                CoarseTerrainProfilePlanner.rules(positions, CoarseHeightAwarePlanner.maxGradeFraction(), SURVEY_STEP));
        return new Survey((PlannedRoute) sketch.plannedRoute(positions), water, rise, shoulder, sketch.gradeDeficit());
    }

    private PlannedRoute splice(PlannedRoute path, Window window, PlannedRoute local) {
        if (RawPathSearch.hasCoarseStructureConflict(local)) return null;
        var positions = new ArrayList<BlockPos>();
        var modes = new ArrayList<PlannedRoute.Mode>();
        for (int i = 0; i < path.size(); i++) {
            positions.add(path.get(i));
            modes.add(path.modeAt(i));
            if (i != window.first()) continue;
            for (int j = 1; j < local.size() - 1; j++) {
                positions.add(local.get(j));
                modes.add(local.modeAt(j));
            }
            i = window.last() - 1;
        }
        int last = window.first() + local.size() - 1;
        if (CoarseClimbSplice.overlapsRetainedRoad(positions, window.first(), last, width,
                CoarseHeightAwarePlanner.foldClearance())) return null;
        return new PlannedRoute(positions, modes);
    }

    private static double length(List<BlockPos> line) {
        double sum = 0;
        for (int i = 1; i < line.size(); i++) sum += distance(line.get(i - 1), line.get(i));
        return sum;
    }

    private static double distance(BlockPos a, BlockPos b) {
        return CoarseRouteSketch.gradeDistance(a, b, true);
    }

    /** 已有长水段的局部试探扩大到可能漏标的低地和两侧路肩，只有精采确认才决定采用。 */
    private record ShoreField(PathTerrainField source, int radius) implements PathTerrainField {
        @Override public int seaLevel() { return source.seaLevel(); }
        @Override public boolean contains(int x, int z) { return source.contains(x, z); }
        @Override public int step() { return source.step(); }
        @Override public int verticalSampleStep() { return source.verticalSampleStep(); }
        @Override public Holder<Biome> biome(int x, int z) { return source.biome(x, z); }
        @Override public boolean isNearWater(int x, int z, int d) { return source.isNearWater(x, z, d); }
        @Override public int oceanFloor(int x, int z) { return source.oceanFloor(x, z); }
        @Override public boolean isColumnWater(int x, int z) { return source.isColumnWater(x, z); }

        @Override public int height(int x, int z) {
            int y = source.height(x, z);
            if (verticalSampleStep() == 1 || source.hasAccurateSample(x, z)) return y;
            // 粗高程是向下量化的密度面。沿岸先按相同水位估算桥台，避免把海床台阶当成坡障。
            return source.isRoutingWater(x, z) ? Math.max(y, seaLevel())
                    : Math.max(seaLevel(), y + 2 * verticalSampleStep());
        }

        @Override public boolean isRoutingWater(int x, int z) {
            return low(x, z) || radius > 0 && (low(x - radius, z) || low(x + radius, z)
                    || low(x, z - radius) || low(x, z + radius));
        }

        private boolean low(int x, int z) {
            if (!source.contains(x, z)) return false;
            return source.isRoutingWater(x, z) || verticalSampleStep() > 1 && !source.hasAccurateSample(x, z)
                    && source.height(x, z) <= seaLevel() - 12;
        }
    }
}
