/* 文件职责：选择村庄接入口，比较粗路径并交接已完成的候选。 */
package net.shiroha233.roadweaver.planning.terrain;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.core.model.PlannedRoute;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.metric.WaterExposure;
import net.shiroha233.roadweaver.pathfinding.Pathfinder;
import net.shiroha233.roadweaver.pathfinding.impl.CorridorBan;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathlogic.structures.ObstacleJudge;
import net.shiroha233.roadweaver.planning.RouteProfileTendency;
import net.shiroha233.roadweaver.solverbridge.InitialBandSolveReuse;
import net.shiroha233.roadweaver.util.TaskFailures;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Function;

/** 每次搜索持有同一份地形与寻路环境，候选只替换入口、出口及其局部约束。 */
final class VillageLandingSearch {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    // 首选之外最多再比较四组入口，优先让两端尚未尝试的村界方向参与。
    private static final int EXTRA_LANDING_ATTEMPTS = 4;

    private final ServerLevel level;
    private final StructureConnection connection;
    private final PathfindingCostConfig config;
    private final TerrainSamplingCache cache;
    private final PathTerrainField terrain;
    private final int step;
    private final Pathfinder pathfinder;
    private final StreamsReflowingCompat.SamplingSession rivers;
    private final VillageLandingInputs boundaryInputs;
    private final java.util.Map<VillageApproach, RawPathSearch.CandidateSearch> candidates = new java.util.HashMap<>();

    VillageLandingSearch(ServerLevel level, StructureConnection connection, PathfindingCostConfig config,
            TerrainSamplingCache cache, PathTerrainField terrain, int step, Pathfinder pathfinder,
            StreamsReflowingCompat.SamplingSession rivers) {
        this(level, connection, config, cache, terrain, step, pathfinder, rivers,
                new VillageLandingInputs(
                        point -> CoarseVillageLanding.sampleBoundary(point, cache.getAccurateSampler(level), rivers),
                        level == null ? null : points -> CoarseVillageLanding.sampleShore(
                                points, cache.getAccurateSampler(level), rivers)));
    }

    VillageLandingSearch(ServerLevel level, StructureConnection connection, PathfindingCostConfig config,
            TerrainSamplingCache cache, PathTerrainField terrain, int step, Pathfinder pathfinder,
            StreamsReflowingCompat.SamplingSession rivers, VillageLandingInputs inputs) {
        this.level = level;
        this.connection = connection;
        this.config = config;
        this.cache = cache;
        this.terrain = terrain;
        this.step = step;
        this.pathfinder = pathfinder;
        this.rivers = rivers;
        this.boundaryInputs = inputs;
    }

    VillageLandingInputs boundaryInputs() { return boundaryInputs; }

    List<BlockPos> find(BlockPos start, BlockPos end,
            CoarseCorridorPlanningAdapter.DraftCheckpoint checkpoint, boolean fixedEnd) {
        var first = ObstacleJudge.activeVillageApproachBox(connection, true);
        var last = ObstacleJudge.activeVillageApproachBox(connection, false);
        if (first != null || last != null) {
            return find(start, end, first, last, boundaryInputs::sample, checkpoint, fixedEnd);
        }
        var candidate = new RawPathSearch.CandidateSearch(level, connection, config, cache, terrain,
                start, end, step, pathfinder, rivers);
        if (fixedEnd || !preferLand() || level == null) return RawPathSearch.solve(candidate);
        var preview = RawPathSearch.measure(candidate::searchPlanarCandidate);
        var reviewed = reviewShore(preview.path(), null, null, false);
        var path = RawPathSearch.solve(candidate);
        return sameRoute(path, preview.path()) ? keepChoices(path, reviewed) : reviewShore(path, null, null, false);
    }

    private List<BlockPos> reviewShore(List<BlockPos> path, BoundingBox first, BoundingBox last, boolean fixedEnd) {
        if (!(path instanceof PlannedRoute draft) || fixedEnd || !preferLand()
                || !boundaryInputs.canSurvey() || rivers.isFailed()) {
            return path;
        }
        try {
            var settings = ConfigService.routeSettings();
            var villageBan = CorridorBan.villageBoxes(first, last);
            var review = new ShorelineRoute(terrain, settings.roadAppearance().roadWidth(),
                    settings.planning().landDetourFactor(), settings.planning().narrowWaterMaxWidth(), villageBan);
            return review.compare(draft, (from, to, field, grid) -> {
                var local = config.withPathGridStep(grid);
                local.setCoarseSearchPadding(128);
                local.setCorridorBan(villageBan);
                var solved = RawPathSearch.searchWithHardBuildingObstacles(
                        pathfinder, from, to, level, local, cache, field);
                if (solved == null || !solved.success() || !solved.hasRawPath()) return List.of();
                return solved.rawPath();
            }, boundaryInputs::survey);
        } catch (RuntimeException failure) {
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            InitialBandSolveReuse.skipDraftCapture();
            LOGGER.warn("【沿岸候选复核失败，交接原稿】 from={} to={}", connection.from(), connection.to(), failure);
            return path;
        }
    }

    private static boolean sameRoute(List<BlockPos> path, List<BlockPos> preview) {
        if (path == preview) return true;
        if (!(path instanceof PlannedRoute actual) || !(preview instanceof PlannedRoute earlier)
                || !path.equals(preview)) return false;
        for (int i = 0; i < actual.size(); i++) if (actual.modeAt(i) != earlier.modeAt(i)) return false;
        return true;
    }

    /** 入口恢复可能只增加了备选，沿岸稿仍须携带这些原始走廊。 */
    private static List<BlockPos> keepChoices(List<BlockPos> path, List<BlockPos> reviewed) {
        if (!(path instanceof PlannedRoute original) || !(reviewed instanceof PlannedRoute shore)
                || original.equals(shore)) return path;
        var choices = new ArrayList<>(PlannedRoute.alternativesOf(path));
        choices.addFirst(original);
        return shore.withAlternatives(choices);
    }

    /** 注入村界采样时仍走正式入口的换口、禁入、候选比较与草稿交接。 */
    List<BlockPos> find(BlockPos start, BlockPos end, BoundingBox first, BoundingBox last,
            Function<BlockPos, CoarseVillageLanding.Column> boundarySample,
            CoarseCorridorPlanningAdapter.DraftCheckpoint checkpoint, boolean fixedEnd) {
        // 拓扑据点坐标用来算交点，粗网格坐标只给没有村界的普通起终点。
        var from = connection.from().atY(start.getY());
        // 接点附近也可能查到村盒。支路只在起点选村口，终点交给主路的坐标与路面。
        var to = fixedEnd ? end : connection.to().atY(end.getY());
        var exitVillage = fixedEnd ? null : last;
        var entries = CoarseVillageLanding.candidates(first, first == null ? start : from, to, terrain, boundarySample);
        var exits = CoarseVillageLanding.candidates(exitVillage, exitVillage == null ? end : to,
                from, terrain, boundarySample);
        if (entries.preferred() == null || exits.preferred() == null) return null;
        var original = new VillageApproach(start, end);
        var preferred = new VillageApproach(entries.preferred(), exits.preferred());
        var alternatives = new ArrayList<VillageApproach>();
        var exitOptions = exits.options().get();
        for (BlockPos entry : entries.options().get()) {
            for (BlockPos exit : exitOptions) {
                var approach = new VillageApproach(entry, exit);
                if (!approach.equals(preferred) && !approach.sameColumn()) {
                    alternatives.add(approach);
                }
            }
        }
        // 只按必需行程的下界排序。超过直线的爬升或下降仍可盘山或走上坡隧道。
        var appearance = ConfigService.routeSettings().roadAppearance();
        boolean arc = !appearance.slopeLimitEnabled() || appearance.slopeByArcLength();
        double grade = CoarseHeightAwarePlanner.maxGradeFraction();
        double gradeLimit = appearance.slopeLimitEnabled()
                ? Math.min(grade, Math.max(1, appearance.maxSlopeStepPerTwoSegments()) / 2.0D)
                : grade;
        alternatives.sort(Comparator.comparingDouble(approach -> approach.minimumRun(gradeLimit, arc)));
        var seenEntries = new java.util.HashSet<Integer>();
        var seenExits = new java.util.HashSet<Integer>();
        seenEntries.add(face(preferred.entry(), first));
        seenExits.add(face(preferred.exit(), exitVillage));
        var selected = new ArrayList<VillageApproach>();
        selected.add(preferred);
        for (int i = 0; i < EXTRA_LANDING_ATTEMPTS && !alternatives.isEmpty(); i++) {
            // 昂贵恢复停止后仍比较其他方向的粗走廊，不能把首个村口冻结成唯一入口。
            TaskFailures.throwIfInterrupted();
            int selectedIndex = 0, novelty = -1;
            for (int j = 0; j < alternatives.size(); j++) {
                var option = alternatives.get(j);
                int score = (seenEntries.contains(face(option.entry(), first)) ? 0 : 1)
                        + (seenExits.contains(face(option.exit(), exitVillage)) ? 0 : 1);
                if (score > novelty) { selectedIndex = j; novelty = score; }
            }
            var approach = alternatives.remove(selectedIndex);
            seenEntries.add(face(approach.entry(), first));
            seenExits.add(face(approach.exit(), exitVillage));
            selected.add(approach);
        }
        var previews = new ArrayList<LandingDraft>();
        long started = System.nanoTime();
        for (var approach : selected) {
            TaskFailures.throwIfInterrupted();
            // 首轮、缺片或尚无可交接路线时始终比完所有方向。可选扩廊只在入口之间检查预算。
            if (!previews.isEmpty() && checkpoint != null && checkpoint.expansionExpired()) break;
            var preview = searchLanding(first, last, approach, fixedEnd,
                    entries.isWet(approach.entry()), exits.isWet(approach.exit()), null);
            previews.add(preview);
            if (checkpoint != null) checkpoint.offer(preview.draft(), preview.tendency());
        }
        long previewNanos = System.nanoTime() - started;
        previews.sort(LANDING_ORDER);
        var firstChoice = previews.getFirst();
        int recoveryAttempts = 0;
        // 先给首选走廊一次绕水机会。与盘山和隧道恢复共用原连接额度，避免先耗光再查岸线。
        var previewPath = firstChoice.draft().path();
        var reviewed = reviewShore(previewPath, first, last, fixedEnd);
        var bank = reviewedLanding(firstChoice, reviewed);
        var best = bank;
        if (checkpoint != null) checkpoint.offer(best.draft(), best.tendency(), true);
        // 所有方向已获得平面比较机会，昂贵恢复才开始共享计时。平面结果由候选自身复用。
        // 已接坡的入口只交接草稿。首选无路、仍撞建筑或缺少证据时，按质量顺序继续换口。
        for (var preview : previews) {
            TaskFailures.throwIfInterrupted();
            if (!SearchBudgetPolicy.hasRecoveryTime()) break;
            var approach = preview.approach();
            var candidate = searchLanding(first, last, approach, fixedEnd,
                    entries.isWet(approach.entry()), exits.isWet(approach.exit()), preview);
            if (!approach.sameColumn() && candidates.get(approach).recoveryAttempted()) recoveryAttempts++;
            if (bank != firstChoice && candidate.deficit() == firstChoice.deficit()
                    && candidate.blocked() == firstChoice.blocked() && sameRoute(candidate.draft().path(), previewPath)) {
                // 同一走廊恢复后可能多了备选。沿岸窗口已核实，仍让它带着更新后的原桥参与后续换口。
                var updated = keepChoices(candidate.draft().path(), reviewed);
                candidate = new LandingDraft(approach, new RawPathSearch.Draft(updated, bank.draft().score()),
                        candidate.tendency(), bank.quality());
            }
            if (LANDING_ORDER.compare(candidate, best) <= 0) best = candidate;
            if (best.draft().path() instanceof PlannedRoute && !best.blocked()
                    && Double.isFinite(best.deficit())
                    && !candidates.get(best.approach()).planarIncomplete()
                    && !InitialBandSolveReuse.reviewingPartialLandings()) {
                if (InitialBandSolveReuse.trackingLandings()) {
                    // 接坡已完成的备选只登记交接凭据，复核阶段仍可单独复用这些入口。
                    for (var other : previews.subList(previews.indexOf(preview) + 1, previews.size())) {
                        var gate = other.approach();
                        if (other.buildable() && candidates.get(gate).readySurface()) {
                            searchLanding(first, last, gate, fixedEnd,
                                    entries.isWet(gate.entry()), exits.isWet(gate.exit()), other);
                        }
                    }
                }
                break;
            }
            if (checkpoint != null) checkpoint.offer(best.draft(), best.tendency());
        }
        var path = best.draft().path();
        if (!best.draft().score().surveyedBank() && !sameRoute(path, previewPath)) {
            best = reviewedLanding(best, reviewShore(path, first, last, fixedEnd));
        }
        // 恢复阶段超时也要交接其他已确认的入口，精修失败后可以换口。
        if (best.draft().path() instanceof PlannedRoute && !best.blocked() && Double.isFinite(best.deficit())) {
            if (previews.size() == selected.size() && !InitialBandSolveReuse.searchIncomplete()) {
                InitialBandSolveReuse.markClearLandingComparison();
            }
            best = withOtherLandings(best, previews, previews.size() < selected.size() ? checkpoint : null);
        }
        if (checkpoint != null) checkpoint.offer(best.draft(), best.tendency(), true);
        long totalNanos = System.nanoTime() - started;
        LOGGER.info("【村口整组选线耗时】 [ROAD-LANDING-TIMING] from={} to={} step={} previews={} recoveryAttempts={} "
                        + "previewMs={} recoveryAndHandoffMs={} selectedEntry={} selectedExit={} deficit={} "
                        + "blocked={} plannedPreviews={} budgetSkipped={} surveyedBank={}",
                connection.from(), connection.to(), step, previews.size(), recoveryAttempts, previewNanos / 1_000_000L,
                (totalNanos - previewNanos) / 1_000_000L, best.approach().entry(), best.approach().exit(), best.deficit(),
                best.blocked(), selected.size(), selected.size() - previews.size(), best.draft().score().surveyedBank());
        // 可选扩廊未比完时，不能拿撞建筑的临时候选替换原先已避开建筑的首稿。
        if (previews.size() < selected.size() && best.blocked()) return null;
        return publishLanding(original, best);
    }

    private LandingDraft reviewedLanding(LandingDraft original, List<BlockPos> reviewed) {
        if (reviewed == original.draft().path()) return original;
        var quality = PathQuality.of(reviewed, terrain, true);
        // 精采确认的陆路可能仍落在粗网格的水列。原桥的代价是该窗口复核后的上界。
        var score = new DraftScore(original.deficit(),
                original.blocked() && RawPathSearch.hasCoarseStructureConflict(reviewed),
                Math.min(original.quality().crossingCost(), quality.crossingCost()), true);
        return new LandingDraft(original.approach(), new RawPathSearch.Draft(reviewed, score),
                original.tendency(), quality);
    }

    private static LandingDraft withOtherLandings(LandingDraft chosen, List<LandingDraft> previews,
                                                   CoarseCorridorPlanningAdapter.DraftCheckpoint partial) {
        var selected = (PlannedRoute) chosen.draft().path();
        var alternatives = new ArrayList<>(PlannedRoute.alternativesOf(selected));
        for (var other : previews) {
            if (other.blocked() || !Double.isFinite(other.deficit())
                    || !(other.draft().path() instanceof PlannedRoute route)
                    || route.equals(selected) || alternatives.contains(route)) continue;
            alternatives.add(route);
        }
        var draft = new RawPathSearch.Draft(selected.withAlternatives(alternatives), chosen.draft().score());
        if (partial != null) draft = partial.retainFirstChoices(draft);
        return new LandingDraft(chosen.approach(), draft, chosen.tendency(), chosen.quality());
    }

    private static int face(BlockPos point, BoundingBox village) {
        if (village == null) return -1;
        if (point.getX() < village.minX()) return 0;
        if (point.getX() > village.maxX()) return 1;
        return point.getZ() < village.minZ() ? 2 : 3;
    }

    private record VillageApproach(BlockPos entry, BlockPos exit) {
        boolean sameColumn() { return entry.getX() == exit.getX() && entry.getZ() == exit.getZ(); }

        double minimumRun(double grade, boolean arc) {
            double horizontal = CoarseRouteSketch.gradeDistance(entry, exit, arc);
            return Math.max(horizontal, Math.abs((double) entry.getY() - exit.getY()) / grade);
        }
    }

    private static final Comparator<LandingDraft> LANDING_ORDER = Comparator
            .comparing((LandingDraft value) -> value.draft().path() == null)
            .thenComparing(value -> value.draft().score(), DraftScore::compare)
            .thenComparingDouble(value -> value.quality().maxGrade())
            .thenComparingDouble(value -> value.quality().gradeEnergy())
            .thenComparingDouble(value -> value.quality().detour())
            .thenComparingDouble(value -> value.quality().length());

    private record PathQuality(double maxGrade, double gradeEnergy, double detour, double length,
                               WaterExposure water, double crossingCost) {
        static PathQuality of(List<BlockPos> path, PathTerrainField terrain, boolean preferLand) {
            var water = new WaterExposure();
            if (path == null || path.size() < 2)
                return new PathQuality(Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY,
                        0, water, Double.POSITIVE_INFINITY);
            double max = 0, energy = 0;
            water.add(0, preferLand && wet(path, 0, terrain));
            for (int i = 1; i < path.size(); i++) {
                var a = path.get(i - 1);
                var b = path.get(i);
                double run = Math.hypot((double) b.getX() - a.getX(), (double) b.getZ() - a.getZ());
                double rise = Math.abs((double) b.getY() - a.getY());
                max = Math.max(max, run == 0 ? (rise == 0 ? 0 : Double.POSITIVE_INFINITY) : rise / run);
                energy += run == 0 ? rise : rise * rise / run;
                water.add(run, preferLand && wet(path, i, terrain));
            }
            var a = path.getFirst();
            var b = path.getLast();
            double chord = Math.hypot((double) b.getX() - a.getX(), (double) b.getZ() - a.getZ());
            // 坡度亏损和建筑先行。陆路在绕行余量内仍按坡况排序，过远或过陡时允许保留短桥。
            double length = water.length();
            double crossingCost = preferLand ? water.penalty() + Math.max(0, length - 1.35 * chord)
                    + 120 * Math.max(0, max - 0.5) + 4 * Math.max(0, energy - length * 0.04) : 0;
            return new PathQuality(max, energy, length / Math.max(1, chord), length, water, crossingCost);
        }

        private static boolean wet(List<BlockPos> path, int index, PathTerrainField terrain) {
            var point = path.get(index);
            return path instanceof PlannedRoute route && route.modeAt(index) == PlannedRoute.Mode.BRIDGE
                    || terrain.isRoutingWater(point.getX(), point.getZ());
        }
    }

    private record LandingDraft(VillageApproach approach, RawPathSearch.Draft draft,
            RouteProfileTendency.Tendency tendency, PathQuality quality) {
        boolean blocked() { return draft.score().blocked(); }
        double deficit() { return draft.path() == null ? Double.POSITIVE_INFINITY : draft.deficit(); }
        boolean buildable() { return deficit() == 0.0D && !blocked(); }
    }

    private LandingDraft searchLanding(BoundingBox first, BoundingBox last,
            VillageApproach approach, boolean fixedEnd, boolean wetEntry, boolean wetExit, LandingDraft preview) {
        var entry = approach.entry();
        var exit = approach.exit();
        var tendency = RouteProfileTendency.get(connection);
        if (approach.sameColumn())
            return new LandingDraft(approach, new RawPathSearch.Draft(null,
                    new DraftScore(0, true, Double.POSITIVE_INFINITY, false)),
                    tendency, PathQuality.of(null, terrain, false));

        if (preview != null && candidates.get(approach).readySurface() && !InitialBandSolveReuse.trackingLandings()) {
            return preview;
        }
        var villageBan = CorridorBan.villageBoxes(first, last);
        long started = System.nanoTime();
        try {
            var key = new InitialBandSolveReuse.Landing(entry, exit, wetEntry, wetExit);
            var candidate = candidates.computeIfAbsent(approach, ignored -> {
                var routeConfig = config;
                var routeTerrain = terrain;
                if (first != null || last != null) {
                    if (first != null && !wetEntry) logLandingHeight(entry, "entry");
                    if (last != null && !fixedEnd && !wetExit) logLandingHeight(exit, "exit");
                    // 入口锁高交给粗剖面复核引道。借道支路也不得穿入附近的村盒。
                    routeConfig = config.snapshot();
                    routeConfig.setCoarseSearchPadding(Math.max(128, config.coarseSearchPadding()));
                    routeConfig.setCorridorBan(villageBan);
                    routeTerrain = new ConfirmedLandingTerrain(terrain, first != null && !wetEntry ? entry : null,
                            fixedEnd || last != null && !wetExit ? exit : null);
                }
                return new RawPathSearch.CandidateSearch(level, connection, routeConfig, cache, routeTerrain,
                        entry, exit, step, pathfinder, rivers);
            });
            var draft = preview == null ? RawPathSearch.measurePlanarLanding(candidate::searchPlanarCandidate)
                    : RawPathSearch.measureLanding(connection, key, candidate::searchCandidate);
            // 交接仍登记每个入口的缺片和倾向。同一份平面稿已验过村界、桥段和水列，换稿才重算。
            if (preview != null && draft.path() != null && draft.path() == preview.draft().path()) return preview;
            if (draft.path() != null && villageBan.intersectsPath(draft.path())) draft = new RawPathSearch.Draft(null, 0);
            if (draft.path() != null && (wetEntry || wetExit) && draft.deficit() == 0.0D) {
                // 确认湿口只交给精修尝试接岸。粗稿上的跨越净空不能代替村界的实际地面。
                draft = new RawPathSearch.Draft(draft.path(), 2.0D);
            }
            var quality = PathQuality.of(draft.path(), terrain, preferLand());
            LOGGER.info("【村界入口候选比较】 [ROAD-LANDING-CANDIDATE] from={} to={} entry={} exit={} entrySide={} exitSide={} elapsedMs={} result={} deficit={} wetBlocks={} longestWet={} crossings={}",
                    connection.from(), connection.to(), entry, exit, face(entry, first), face(exit, fixedEnd ? null : last),
                    (System.nanoTime() - started) / 1_000_000L,
                    draft.path() == null ? "no_path" : draft.deficit() == 0.0D ? "ready" : "needs_profile", draft.deficit(),
                    Math.round(quality.water().wet()), Math.round(quality.water().longest()), quality.water().crossings());
            var score = new DraftScore(draft.deficit(), candidate.hasStructureProblem(),
                    quality.crossingCost(), false);
            return new LandingDraft(approach, new RawPathSearch.Draft(draft.path(), score),
                    RouteProfileTendency.get(connection), quality);
        } finally {
            // 未入选的路线不能把桥隧倾向留给后续精修。
            RouteProfileTendency.set(connection, tendency);
        }
    }

    private boolean preferLand() {
        return config.biomeWeight() > 0 && config.biomeCostWater() > config.biomeCostOther()
                && (config.corridorAttract() == null || config.corridorAttract().isEmpty());
    }

    private void logLandingHeight(BlockPos point, String side) {
        if (!terrain.contains(point.getX(), point.getZ())) return;
        int coarse = terrain.height(point.getX(), point.getZ());
        if (coarse != point.getY()) {
            LOGGER.info("【村口锁高】 [ROAD-LANDING-HEIGHT] side={} pos={} coarseY={} actualY={} delta={}",
                    side, point, coarse, point.getY(), point.getY() - coarse);
        }
    }

    private List<BlockPos> publishLanding(VillageApproach original, LandingDraft best) {
        if (best.draft().path() != null) {
            RouteProfileTendency.set(connection, best.tendency());
            if (!best.approach().equals(original)) {
                LOGGER.info("【粗规划已采用新的村庄入口】 from={} to={} approachFrom={} approachTo={} slopeDeficit={}",
                        connection.from(), connection.to(), best.approach().entry(), best.approach().exit(), best.deficit());
            }
        }
        return RawPathSearch.publishDraft(best.draft());
    }

}
