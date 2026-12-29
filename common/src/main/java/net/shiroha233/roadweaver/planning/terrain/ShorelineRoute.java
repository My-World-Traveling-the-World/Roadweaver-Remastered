/* 文件职责：对已选走廊中的过水段试走两岸，用同一批精采列比较原桥和沿岸方案。 */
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
import net.shiroha233.roadweaver.pathfinding.impl.CorridorBan;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import net.shiroha233.roadweaver.solverbridge.InitialBandSolveReuse;
import net.shiroha233.roadweaver.util.TaskFailures;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 走廊复用原瓦片、建筑快照和 BAND。备选与原路同端点，正式求坡失败时仍能交回整条原路。 */
record ShorelineRoute(PathTerrainField terrain, int width, double detourFactor, int narrowWidth, CorridorBan ban) {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final int LONG_SPAN = 96;
    static final int APPROACH = 64;
    private static final int MAX_WINDOW = 1024;
    private static final int MAX_ATTEMPTS = 2;
    private static final int SURVEY_STEP = 4;
    private static final int LOW_GROUND_LIMIT = 512;

    ShorelineRoute(PathTerrainField terrain, int width, double detourFactor, int narrowWidth) {
        this(terrain, width, detourFactor, narrowWidth, CorridorBan.NONE);
    }

    @FunctionalInterface
    interface Search {
        List<BlockPos> route(BlockPos from, BlockPos to, PathTerrainField shore, int grid);
    }

    private record Window(int first, int last, double wet, double length) {
        Window shift(int offset) { return new Window(first + offset, last + offset, wet, length); }
    }

    List<BlockPos> compare(PlannedRoute original, Search search,
            Function<List<BlockPos>, Map<BlockPos, CoarseVillageLanding.Column>> sample) {
        if (original.size() < 4 || detourFactor <= 0) return original;
        var current = reuseShore(original, sample);
        var windows = windows(current, sample);
        var baseline = current;
        // 短水段先复核，避免一次长跨重搜吃完本连接的预算。按累计站数变化还原其余窗口下标。
        var changes = new java.util.LinkedHashMap<Window, Integer>();
        for (var window : windows) {
            TaskFailures.throwIfInterrupted();
            if (changes.keySet().stream().anyMatch(change -> change.first() < window.last() && change.last() > window.first())) {
                continue;
            }
            if (!SearchBudgetPolicy.hasRecoveryTime()) {
                RawPathSearch.markIncompleteSearch();
                LOGGER.info("【沿岸复核】 [ROAD-SHORE] from={} to={} result=budget",
                        baseline.get(window.first()), baseline.get(window.last()));
                break;
            }
            int shift = changes.entrySet().stream().filter(e -> e.getKey().last() <= window.first())
                    .mapToInt(Map.Entry::getValue).sum();
            var replacement = tryShore(current, window.shift(shift), search, sample);
            if (replacement != null) {
                changes.put(window, replacement.size() - current.size());
                current = replacement;
            }
        }
        if (current == original) return original;
        var alternatives = new ArrayList<>(PlannedRoute.alternativesOf(original));
        alternatives.addFirst(original);
        return current.withAlternatives(alternatives);
    }

    private PlannedRoute reuseShore(PlannedRoute route,
            Function<List<BlockPos>, Map<BlockPos, CoarseVillageLanding.Column>> sample) {
        var current = route;
        for (var prior : InitialBandSolveReuse.shoreDetours(route)) {
            int start = java.util.Collections.indexOfSubList(current, prior.before());
            if (start < 0) continue;
            int end = start + prior.before().size() - 1;
            if (java.util.stream.IntStream.rangeClosed(start, end).mapToObj(current::modeAt)
                    .anyMatch(mode -> mode == PlannedRoute.Mode.TUNNEL)) continue;
            TaskFailures.throwIfInterrupted();
            var from = current.get(start);
            var to = current.get(end);
            var window = new Window(start, end, prior.wet(), length(prior.before()));
            double cap = WaterCostModel.landDetourCap(distance(from, to), window.length(), detourFactor);
            var checked = evaluate(current, window, prior.detour(), sample, prior.step(), cap, System.nanoTime());
            LOGGER.info("【沿岸旧窗复核】 [ROAD-SHORE-REUSE] from={} to={} accepted={} before={} after={}",
                    from, to, checked != null, current.hashCode(), checked == null ? null : checked.hashCode());
            if (checked != null) current = checked;
        }
        return current;
    }

    /** 低于海面的粗密度列既可能是陆地也可能是浅滩，只对入选走廊补查稀疏中心点。 */
    private Map<BlockPos, CoarseVillageLanding.Column> confirmLowGround(PlannedRoute path,
            Function<List<BlockPos>, Map<BlockPos, CoarseVillageLanding.Column>> sample) {
        if (terrain.verticalSampleStep() <= 1) return Map.of();
        var probes = new LinkedHashSet<BlockPos>();
        BlockPos previous = null;
        for (int i = 0; i < path.size(); i++) {
            var p = path.get(i);
            if (path.modeAt(i) != PlannedRoute.Mode.ROAD || !terrain.contains(p.getX(), p.getZ())
                    || terrain.hasAccurateSample(p.getX(), p.getZ())
                    || terrain.height(p.getX(), p.getZ()) > terrain.seaLevel() - 2 * terrain.verticalSampleStep()) continue;
            if (previous != null && distance(previous, p) < SURVEY_STEP) continue;
            probes.add(p.atY(0));
            previous = p;
        }
        if (probes.isEmpty()) return Map.of();
        if (!SearchBudgetPolicy.hasRecoveryTime()) {
            RawPathSearch.markIncompleteSearch();
            return Map.of();
        }
        if (probes.size() > LOW_GROUND_LIMIT) {
            // 超长低地在全程等距取点，保留远端短水口获得核验的机会。
            var all = List.copyOf(probes);
            probes.clear();
            for (int i = 0; i < LOW_GROUND_LIMIT; i++) {
                probes.add(all.get((int) ((long) i * (all.size() - 1) / (LOW_GROUND_LIMIT - 1))));
            }
        }
        return sample.apply(List.copyOf(probes));
    }

    /** 岸线复核和村口计价都优先采用已核实的列，缺列时才看粗图。 */
    static boolean routingWater(BlockPos point, PathTerrainField terrain) {
        var column = VillageLandingInputs.knownColumn(point);
        return column == null ? terrain.isRoutingWater(point.getX(), point.getZ()) : !column.dry();
    }

    /** 忽略粗网格的一两处断点，窄水以外的短跨和长跨各保留两次试走机会。 */
    private List<Window> windows(PlannedRoute path,
            Function<List<BlockPos>, Map<BlockPos, CoarseVillageLanding.Column>> sample) {
        var known = confirmLowGround(path, sample);
        var windows = new ArrayList<Window>();
        int first = -1, last = -1;
        double wet = 0, gap = 0;
        for (int i = 0; i <= path.size(); i++) {
            boolean end = i == path.size();
            boolean tunnel = !end && path.modeAt(i) == PlannedRoute.Mode.TUNNEL;
            double step = end || i == 0 ? 0 : distance(path.get(i - 1), path.get(i));
            var column = end || known.isEmpty() ? null : known.get(path.get(i).atY(0));
            if (!end && !tunnel && (path.modeAt(i) == PlannedRoute.Mode.BRIDGE
                    || (column == null ? routingWater(path.get(i), terrain) : !column.dry()))) {
                if (first < 0) {
                    first = i;
                    gap = 0;
                }
                wet += step + gap;
                last = i;
                gap = 0;
                continue;
            }
            if (first < 0) continue;
            gap += step;
            if (!end && !tunnel && gap <= 16) continue;
            if (wet > Math.max(16, narrowWidth)) {
                int reach = wet < LONG_SPAN ? 24 : APPROACH;
                int from = approach(path, first, -1, reach);
                int to = approach(path, last, 1, reach);
                // 先算含两岸引道的实际路程。无法发起搜索的长跨不占后续窄口的名额。
                if (from < first && to > last && distance(path.get(from), path.get(to)) >= reach / 2) {
                    double length = length(path.subList(from, to + 1));
                    if (length <= MAX_WINDOW) windows.add(new Window(from, to, wet, length));
                }
            }
            first = -1;
            wet = 0;
        }
        if (windows.size() <= 1) return windows;
        windows.sort(Comparator.comparingDouble(Window::wet).reversed());
        var selected = new ArrayList<Window>();
        windows.stream().filter(w -> w.wet() < LONG_SPAN).limit(MAX_ATTEMPTS).forEach(selected::add);
        windows.stream().filter(w -> w.wet() >= LONG_SPAN).limit(MAX_ATTEMPTS).forEach(selected::add);
        return selected;
    }

    private static int approach(PlannedRoute path, int index, int direction, int reach) {
        double length = 0;
        for (int next = index + direction; next >= 0 && next < path.size() && length < reach; next += direction) {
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
        double cap = WaterCostModel.landDetourCap(distance(from, to), originalLength, detourFactor);
        if (window.wet() < LONG_SPAN && terrain.verticalSampleStep() > 1) {
            var land = new ShorelineSearch(this, sample).find(from, to, cap);
            if (!land.isEmpty()) {
                var selected = evaluate(path, window, land, sample, 1, cap, started);
                if (selected != null) return selected;
            }
            if (!SearchBudgetPolicy.hasRecoveryTime()) {
                RawPathSearch.markIncompleteSearch();
                return null;
            }
        }
        int grid = Math.clamp(terrain.step(), 4, 8);
        // 预留半幅和半个量化格，避免贴岸时粗采中心已上岸、外侧铺面仍浸水。
        int setback = Math.max(grid, width / 2 + (grid + 1) / 2);
        var proposed = search.route(from, to, new ShoreField(terrain, setback), grid);
        return evaluate(path, window, proposed, sample, grid, cap, started);
    }

    private PlannedRoute evaluate(PlannedRoute path, Window window, List<BlockPos> proposed,
            Function<List<BlockPos>, Map<BlockPos, CoarseVillageLanding.Column>> sample, int grid,
            double cap, long started) {
        var before = path.subList(window.first(), window.last() + 1);
        var from = before.getFirst();
        var to = before.getLast();
        if (proposed == null || proposed.size() < 3 || proposed.equals(before)
                || !proposed.getFirst().atY(from.getY()).equals(from)
                || !proposed.getLast().atY(to.getY()).equals(to)
                || length(proposed) > cap || ban.intersectsPath(proposed)
                || CoarseFrontierRetry.touchesBoundary(proposed, terrain, grid)) {
            LOGGER.info("【沿岸复核】 [ROAD-SHORE] from={} to={} grid={} result={}", from, to, grid,
                    proposed == null || proposed.size() < 3 ? "no_route" : "geometry");
            return null;
        }

        // 按相同步长补齐两条折线上的长边，避免平面拟合已把中间水列和陡坎省去。
        int step = window.wet() < LONG_SPAN ? 1 : SURVEY_STEP;
        before = PathPostProcessor.densifyStationGaps(before, step);
        proposed = PathPostProcessor.densifyStationGaps(proposed, step);
        var probes = new LinkedHashSet<BlockPos>();
        for (var line : List.of(before, proposed)) {
            for (var point : line) probes.addAll(footprint(point, step));
        }
        TaskFailures.throwIfInterrupted();
        var columns = sample.apply(List.copyOf(probes));
        if (columns.size() != probes.size()) {
            LOGGER.info("【沿岸复核】 [ROAD-SHORE] from={} to={} grid={} result=missing_columns", from, to, grid);
            return null;
        }
        var earlier = survey(before, columns, step, false);
        var later = survey(proposed, columns, step, true);
        if (earlier == null || later == null) {
            LOGGER.info("【沿岸复核】 [ROAD-SHORE] from={} to={} grid={} result=bank_or_shoulder", from, to, grid);
            return null;
        }
        var selected = later.improves(earlier, narrowWidth) ? splice(path, window, later.line()) : null;
        if (selected != null) {
            InitialBandSolveReuse.rememberShore(path, new InitialBandSolveReuse.ShoreDetour(
                    path.subList(window.first(), window.last() + 1), proposed, grid, window.wet()));
        }
        LOGGER.info("【沿岸复核】 [ROAD-SHORE] from={} to={} grid={} samples={} wet={}->{} footprintWet={}->{} longest={}->{} "
                        + "crossings={}->{} wide={}->{} length={}->{} rise={}->{} shoulder={}->{} "
                        + "deficit={}->{} accepted={} elapsedMs={}",
                from, to, grid, columns.size(), Math.round(earlier.water().wet()), Math.round(later.water().wet()),
                Math.round(earlier.footprint().wet()), Math.round(later.footprint().wet()),
                Math.round(earlier.water().longest()), Math.round(later.water().longest()),
                earlier.water().crossings(), later.water().crossings(),
                earlier.water().wideCrossings(), later.water().wideCrossings(), Math.round(window.length()),
                Math.round(later.water().length()), earlier.rise(), later.rise(), earlier.shoulder(), later.shoulder(),
                earlier.deficit(), later.deficit(), selected != null,
                (System.nanoTime() - started) / 1_000_000L);
        return selected;
    }

    private List<BlockPos> footprint(BlockPos point, int step) {
        int radius = width / 2;
        var center = point.atY(0);
        if (step == 1) {
            var columns = new ArrayList<BlockPos>();
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) columns.add(center.offset(dx, 0, dz));
            }
            return columns;
        }
        return radius == 0 ? List.of(center)
                : List.of(center, center.east(radius), center.west(radius), center.north(radius), center.south(radius));
    }

    private record Survey(PlannedRoute line, WaterExposure water, WaterExposure footprint,
                          int rise, int shoulder, double deficit) {
        boolean improves(Survey before, int narrowWidth) {
            if (before.water.longest() <= Math.max(16, narrowWidth)
                    || water.longest() > before.water.longest() || water.wet() > before.water.wet()
                    || footprint.wet() > before.footprint.wet() || footprint.longest() > before.footprint.longest()
                    || deficit > before.deficit) return false;
            // 窗口内多走几格陆地若能少下水、少爬坡，也应参加比选。避免用短桥反复进出河道。
            if (footprint.wet() == before.footprint.wet() && footprint.longest() == before.footprint.longest()
                    && footprint.crossings() >= before.footprint.crossings()) return false;
            if (water.wideCrossings() > before.water.wideCrossings() + 1
                    || water.crossings() > before.water.crossings() + 2) return false;
            return water.length() + footprint.penalty() + 4 * rise
                    < before.water.length() + before.footprint.penalty() + 4 * before.rise;
        }
    }

    private Survey survey(List<BlockPos> line, Map<BlockPos, CoarseVillageLanding.Column> samples,
                          int step, boolean candidate) {
        int n = line.size();
        int[] ground = new int[n], top = new int[n], depth = new int[n];
        int rise = 0, shoulder = 0;
        var water = new WaterExposure(ConfigService.routeSettings().bridgeMergeGap(), narrowWidth);
        var footprint = new WaterExposure(ConfigService.routeSettings().bridgeMergeGap(), narrowWidth);
        var positions = new ArrayList<BlockPos>(n);
        int start = samples.get(line.getFirst().atY(0)).height();
        int end = samples.get(line.getLast().atY(0)).height();
        boolean level = step == 1 && Math.abs(start - end) <= 3;
        int deck = Math.max(start, end);
        int cutLimit = ConfigService.routeSettings().planning().surfaceCutMaxBlocks();
        for (int i = 0; i < n; i++) {
            var point = line.get(i);
            var center = samples.get(point.atY(0));
            int y = ground[i] = center.height();
            int low = y, high = y;
            for (var probe : footprint(point, step)) {
                var column = samples.get(probe);
                // 长跨仍需按草图架桥，海床仅用于短水段陆路的路肩填方核验。
                low = Math.min(low, step == 1 ? column.height() - column.depth() : column.height());
                high = Math.max(high, column.height());
                if (column.dry()) {
                    if (center.dry()) shoulder = Math.max(shoulder, Math.abs(column.height() - y));
                } else {
                    if (depth[i] == 0 || column.height() > top[i]) top[i] = column.height();
                    depth[i] = Math.max(depth[i], column.depth());
                }
            }
            // 岸肩贴水仍交给草图保留实际水位和水深。以能否挖填判定平缓陆带，避免一列浅水否决整条陆路。
            if (candidate && center.dry()) {
                // 在接入端保留两岸的真实高程，避免较低一侧出现单站数格高差。
                int target = level ? Math.min(deck, Math.min(start + i / 2, end + (n - 1 - i) / 2)) : y;
                if ((step == 1 && depth[i] > 0 && top[i] >= target) || high - target > cutLimit
                        || !RoadConstructionSafety.openRoadGradeFits(target, y, low, high)) {
                    return null;
                }
                if (step == 1) y = ground[i] = target;
            }
            positions.add(point.atY(y));
            if (i > 0) rise += Math.abs(y - ground[i - 1]);
            double run = i == 0 ? 0 : distance(line.get(i - 1), point);
            water.add(run, step == 1 ? !center.dry() : depth[i] > 0);
            footprint.add(run, depth[i] > 0);
        }
        if (depth[0] > 0 || depth[n - 1] > 0) return null;
        var sketch = CoarseRouteSketch.build(positions, ground, ground, top, depth,
                CoarseTerrainProfilePlanner.rules(positions, CoarseHeightAwarePlanner.maxGradeFraction(), step));
        return new Survey((PlannedRoute) sketch.plannedRoute(positions), water, footprint,
                rise, shoulder, sketch.gradeDeficit());
    }

    private PlannedRoute splice(PlannedRoute path, Window window, PlannedRoute local) {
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
        // 实际拼接沿用原稿两端的高度，按交接后的窗口核对建筑，远端冲突仍由整路处理。
        if (RawPathSearch.hasCoarseStructureConflict(positions.subList(window.first(), last + 1))) return null;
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
