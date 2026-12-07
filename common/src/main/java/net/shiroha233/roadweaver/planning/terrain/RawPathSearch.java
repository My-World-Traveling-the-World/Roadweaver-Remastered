/* 文件职责：统一使用量化地形场执行道路原始路径搜索。 */
package net.shiroha233.roadweaver.planning.terrain;

// 日志保留原诊断标记与字段以兼容分析工具；中文主说明使用编译期常量，避免热路径翻译开销。

import static net.shiroha233.roadweaver.pathlogic.structures.ObstacleJudge.*;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.bridge.InitialBandSolveReuse;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.config.sub.PlanningConfig;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.planning.RouteProfileTendency;
import net.shiroha233.roadweaver.planning.path.PlannedJunctionPins;
import net.shiroha233.roadweaver.pathfinding.PathResult;
import net.shiroha233.roadweaver.pathfinding.Pathfinder;
import net.shiroha233.roadweaver.pathfinding.PathfinderFactory;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import net.shiroha233.roadweaver.pathlogic.construction.HugeTreeReservation;
import net.shiroha233.roadweaver.pathlogic.grade.RoadGradePlanner;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileSolverMode;
import net.shiroha233.roadweaver.pathfinding.impl.PathfindingHelper;
import net.shiroha233.roadweaver.pathfinding.impl.CorridorBan;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

final class RawPathSearch {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    // 每个候选都需要粗寻路。限制额外比选，避免高山或海湾把两侧村口变成批量重搜。
    private static final int EXTRA_LANDING_ATTEMPTS = 4;
    private static final ThreadLocal<double[]> DRAFT_DEFICIT = new ThreadLocal<>();
    private static final ThreadLocal<MissingTerrain> MISSING_TERRAIN = new ThreadLocal<>();
    private RawPathSearch() {}

    record Draft(List<BlockPos> path, double deficit) {
        boolean needsWiderSearch() { return path == null || deficit > 0.0D; }
    }

    @FunctionalInterface
    interface MissingTerrain { void note(int x, int z); }

    static MissingTerrain missingTerrainProbe() { return MISSING_TERRAIN.get(); }

    /** 只在这条粗稿的工作线程收集边界见证，局部精修不能沿用旧路线的补采点。 */
    static Draft measure(java.util.function.Supplier<List<BlockPos>> search, MissingTerrain probe) {
        MISSING_TERRAIN.set(probe);
        try {
            return measure(search);
        } finally {
            MISSING_TERRAIN.remove();
        }
    }

    static Draft measure(java.util.function.Supplier<List<BlockPos>> search) {
        double[] previous = DRAFT_DEFICIT.get();
        double[] deficit = new double[1];
        DRAFT_DEFICIT.set(deficit);
        try {
            return new Draft(search.get(), deficit[0]);
        } finally {
            // 换口要单独衡量候选，返回后外层仍需收到入选草稿的缺口。
            if (previous == null) DRAFT_DEFICIT.remove();
            else DRAFT_DEFICIT.set(previous);
        }
    }

    static List<BlockPos> find(ServerLevel level,
                               StructureConnection connection,
                               PathfindingCostConfig config,
                               TerrainSamplingCache cache,
                               PathTerrainField terrain) {
        return find(level, connection, config, cache, terrain, 0);
    }

    static List<BlockPos> find(ServerLevel level,
                               StructureConnection connection,
                               PathfindingCostConfig config,
                               TerrainSamplingCache cache,
                               PathTerrainField terrain,
                               int additionalRoadRadius) {
        return find(level, connection, config, cache, terrain, additionalRoadRadius, null);
    }

    static List<BlockPos> find(ServerLevel level, StructureConnection connection,
            PathfindingCostConfig config, TerrainSamplingCache cache, PathTerrainField terrain,
            int additionalRoadRadius, StructureConnection snapshotOwner) {
        return find(level, connection, config, cache, terrain, additionalRoadRadius, snapshotOwner, null);
    }

    /** 开局可交接已经完成的村口候选，方便协调线程在单路超时时继续精修。 */
    static List<BlockPos> find(ServerLevel level, StructureConnection connection,
            PathfindingCostConfig config, TerrainSamplingCache cache, PathTerrainField terrain,
            int additionalRoadRadius, StructureConnection snapshotOwner,
            CoarseCorridorPlanningAdapter.DraftCheckpoint checkpoint) {
        int step = config.effectivePathGridStep();
        int startX = PathfindingHelper.snapToGrid(connection.from().getX(), step);
        int startZ = PathfindingHelper.snapToGrid(connection.from().getZ(), step);
        // 已定稿主路的接点不能吸到粗网格，也不能拿原地形重算路面高。
        BlockPos junction = PlannedJunctionPins.end(level, connection);
        int endX = junction == null ? PathfindingHelper.snapToGrid(connection.to().getX(), step) : junction.getX();
        int endZ = junction == null ? PathfindingHelper.snapToGrid(connection.to().getZ(), step) : junction.getZ();
        if (!terrain.contains(startX, startZ) || !terrain.contains(endX, endZ)) {
            return null;
        }
        BlockPos start = new BlockPos(startX, terrain.height(startX, startZ), startZ);
        BlockPos end = junction == null ? new BlockPos(endX, terrain.height(endX, endZ), endZ) : junction;
        Pathfinder pathfinder = PathfinderFactory.create(config.pathfindingAlgorithm());
        try (StructureAvoidanceService.PlanningScope ignored =
                     StructureAvoidanceService.activatePlanningSnapshot(
                             level, snapshotOwner == null ? connection : snapshotOwner, additionalRoadRadius)) {
            var rivers = StreamsReflowingCompat.openSession(level);
            if (junction != null) terrain = new ConfirmedLandingTerrain(terrain, null, junction);
            // 只继承碰撞保护。拼接口在原路中间，不能用原道路的村盒重新挑选接入点。
            if (snapshotOwner != null) {
                return solve(level, connection, config, cache, terrain, start, end, step, pathfinder, rivers);
            }
            var ban = config.corridorBan();
            var attract = config.corridorAttract();
            if (ban != null && !ban.isEmpty()) {
                return solve(level, connection, config, cache, terrain, start, end, step, pathfinder, rivers);
            }
            // 借道的主路标高来自本批定稿，不能按平面连接键套用旧粗稿。
            if (junction != null || attract != null && !attract.isEmpty()) {
                return solveWithVillageLandings(level, connection, config, cache, terrain,
                        start, end, step, pathfinder, rivers, checkpoint, junction != null);
            }
            var searchTerrain = terrain;
            long trees = HugeTreeReservation.routingRevision();
            return InitialBandSolveReuse.wholeDraft(connection.from(), connection.to(), activeRoutingSnapshot(), trees,
                    () -> solveWithVillageLandings(level, connection, config, cache, searchTerrain,
                            start, end, step, pathfinder, rivers, checkpoint, false),
                    () -> captureDraftProfile(connection),
                    rivers::planningEvidence, StreamsReflowingCompat.SamplingSession.PlanningEvidence.class,
                    evidence -> evidence.matches(rivers), () -> HugeTreeReservation.routingRevision() == trees);
        }
    }

    static Runnable captureDraftProfile(StructureConnection connection) {
        var tendency = RouteProfileTendency.get(connection);
        var measured = DRAFT_DEFICIT.get();
        double deficit = measured == null ? 0.0D : measured[0];
        return () -> {
            RouteProfileTendency.set(connection, tendency);
            // 复核可能换工作线程。正亏损也交给当前度量，继续比较扩廊的实际收益。
            var replay = DRAFT_DEFICIT.get();
            if (replay != null) replay[0] = deficit;
        };
    }

    /** 比较中途超时后，已找到的候选仍可使用，但下一遍须重新比较。 */
    static void markIncompleteSearch() {
        InitialBandSolveReuse.skipDraftCapture();
    }

    static PathfindingCostConfig respectPinnedVillageBoundary(PathfindingCostConfig config,
            StructureConnection connection, BlockPos entrance, boolean fromStart) {
        return withVillageCorridorBan(config, activeVillageApproachBox(connection, entrance, fromStart));
    }

    static PathfindingCostConfig withVillageCorridorBan(PathfindingCostConfig config, BoundingBox village) {
        if (village == null) return config;
        var local = config.snapshot();
        var existing = local.corridorBan();
        // 原快照允许接入端点村庄。固定在村界外的接坡只需接到入口，无需从盒内折回来。
        local.setCorridorBan((existing == null ? CorridorBan.NONE : existing).withVillageBox(village));
        return local;
    }

    private static List<BlockPos> solveWithVillageLandings(ServerLevel level, StructureConnection connection,
            PathfindingCostConfig config, TerrainSamplingCache cache, PathTerrainField terrain,
            BlockPos start, BlockPos end, int step, Pathfinder pathfinder, StreamsReflowingCompat.SamplingSession rivers,
            CoarseCorridorPlanningAdapter.DraftCheckpoint checkpoint, boolean fixedEnd) {
        var first = activeVillageApproachBox(connection, true);
        var last = activeVillageApproachBox(connection, false);
        if (first == null && last == null) {
            return solve(level, connection, config, cache, terrain, start, end, step, pathfinder, rivers);
        }
        var accurate = cache.getAccurateSampler(level);
        return solveWithVillageLandings(level, connection, config, cache, terrain, start, end, step, pathfinder,
                rivers, first, last, point -> CoarseVillageLanding.sampleBoundary(point, accurate, rivers), checkpoint, fixedEnd);
    }

    // 注入旱岸查询，离线用例能走与开局相同的换口、禁入和粗坡面交接。
    static List<BlockPos> solveWithVillageLandings(ServerLevel level, StructureConnection connection,
            PathfindingCostConfig config, TerrainSamplingCache cache, PathTerrainField terrain, BlockPos start,
            BlockPos end, int step, Pathfinder pathfinder, StreamsReflowingCompat.SamplingSession rivers,
            BoundingBox first, BoundingBox last, Function<BlockPos, CoarseVillageLanding.Column> boundarySample) {
        return solveWithVillageLandings(level, connection, config, cache, terrain, start, end, step, pathfinder,
                rivers, first, last, boundarySample, null, false);
    }

    static List<BlockPos> solveWithVillageLandings(ServerLevel level, StructureConnection connection,
            PathfindingCostConfig config, TerrainSamplingCache cache, PathTerrainField terrain, BlockPos start,
            BlockPos end, int step, Pathfinder pathfinder, StreamsReflowingCompat.SamplingSession rivers,
            BoundingBox first, BoundingBox last, Function<BlockPos, CoarseVillageLanding.Column> boundarySample,
            CoarseCorridorPlanningAdapter.DraftCheckpoint checkpoint) {
        return solveWithVillageLandings(level, connection, config, cache, terrain, start, end, step, pathfinder,
                rivers, first, last, boundarySample, checkpoint, false);
    }

    static List<BlockPos> solveWithVillageLandings(ServerLevel level, StructureConnection connection,
            PathfindingCostConfig config, TerrainSamplingCache cache, PathTerrainField terrain, BlockPos start,
            BlockPos end, int step, Pathfinder pathfinder, StreamsReflowingCompat.SamplingSession rivers,
            BoundingBox first, BoundingBox last, Function<BlockPos, CoarseVillageLanding.Column> boundarySample,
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
        Function<VillageApproach, LandingDraft> search = approach -> searchLanding(level, connection, config, cache,
                terrain, step, pathfinder, rivers, first, last, approach, fixedEnd,
                entries.isWet(approach.entry()), exits.isWet(approach.exit()));

        var best = search.apply(preferred);
        // 此时村界禁入、地形模式与桥隧倾向已确定，其他入口耗尽预算时仍可将草稿交给精修。
        if (checkpoint != null) checkpoint.offer(best.draft(), best.tendency());
        if (best.buildable()) return publishLanding(connection, original, best);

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
        if (alternatives.isEmpty()) return publishLanding(connection, original, best);

        // 只按必需行程的下界排序。超过直线的爬升或下降仍可盘山或走上坡隧道。
        var appearance = ConfigService.get().roadAppearance();
        boolean arc = !appearance.slopeLimitEnabled() || appearance.slopeByArcLength();
        double grade = CoarseHeightAwarePlanner.maxGradeFraction();
        double gradeLimit = appearance.slopeLimitEnabled()
                ? Math.min(grade, Math.max(1, appearance.maxSlopeStepPerTwoSegments()) / 2.0D)
                : grade;
        alternatives.sort(Comparator.comparingDouble(approach -> approach.minimumRun(gradeLimit, arc)));
        for (int i = 0; i < Math.min(EXTRA_LANDING_ATTEMPTS, alternatives.size()); i++) {
            var candidate = search.apply(alternatives.get(i));
            if (candidate.buildable()) {
                if (checkpoint != null) checkpoint.offer(candidate.draft(), candidate.tendency());
                return publishLanding(connection, original, candidate);
            }
            // 坡度预检失败也能把已找到的走廊交给精修。因此空稿不能和未知坡度的有效走廊打平。
            if (candidate.draft().path() != null
                    && (best.draft().path() == null || candidate.deficit() < best.deficit())) {
                best = candidate;
                if (checkpoint != null) checkpoint.offer(best.draft(), best.tendency());
            }
        }
        return publishLanding(connection, original, best);
    }

    private record VillageApproach(BlockPos entry, BlockPos exit) {
        boolean sameColumn() { return entry.getX() == exit.getX() && entry.getZ() == exit.getZ(); }

        double minimumRun(double grade, boolean arc) {
            double horizontal = CoarseRouteSketch.gradeDistance(entry, exit, arc);
            return Math.max(horizontal, Math.abs((double) entry.getY() - exit.getY()) / grade);
        }
    }

    private record LandingDraft(VillageApproach approach, Draft draft, RouteProfileTendency.Tendency tendency) {
        double deficit() { return draft.path() == null ? Double.POSITIVE_INFINITY : draft.deficit(); }
        boolean buildable() { return deficit() == 0.0D; }
    }

    private static LandingDraft searchLanding(ServerLevel level, StructureConnection connection,
            PathfindingCostConfig config, TerrainSamplingCache cache, PathTerrainField terrain, int step,
            Pathfinder pathfinder, StreamsReflowingCompat.SamplingSession rivers, BoundingBox first, BoundingBox last,
            VillageApproach approach, boolean fixedEnd, boolean wetEntry, boolean wetExit) {
        var entry = approach.entry();
        var exit = approach.exit();
        var tendency = RouteProfileTendency.get(connection);
        if (approach.sameColumn())
            return new LandingDraft(approach, new Draft(null, 0), tendency);

        var villageBan = CorridorBan.villageBoxes(first, last);
        var routeConfig = config;
        var routeTerrain = terrain;
        if (first != null || last != null) {
            // 精采只覆盖入口列。即使借道跳过终点换口，支路也不得穿入附近的村盒。
            routeConfig = config.snapshot();
            routeConfig.setCoarseSearchPadding(Math.max(128, config.coarseSearchPadding()));
            routeConfig.setCorridorBan(villageBan);
            routeTerrain = new ConfirmedLandingTerrain(terrain, first != null && !wetEntry ? entry : null,
                    fixedEnd || last != null && !wetExit ? exit : null);
        }
        var candidateConfig = routeConfig;
        var candidateTerrain = routeTerrain;
        try {
            Draft draft = measure(() -> searchCandidate(level, connection, candidateConfig, cache, candidateTerrain,
                    entry, exit, step, pathfinder, rivers));
            if (draft.path() != null && villageBan.intersectsPath(draft.path())) draft = new Draft(null, 0);
            if (draft.path() != null && (wetEntry || wetExit) && draft.deficit() == 0.0D) {
                // 确认湿口只交给精修尝试接岸。粗稿上的跨越净空不能代替村界的实际地面。
                draft = new Draft(draft.path(), 2.0D);
            }
            return new LandingDraft(approach, draft, RouteProfileTendency.get(connection));
        } finally {
            // 未入选的路线不能把桥隧倾向留给后续精修。
            RouteProfileTendency.set(connection, tendency);
        }
    }

    private static List<BlockPos> publishLanding(StructureConnection connection, VillageApproach original, LandingDraft best) {
        if (best.draft().path() != null) {
            RouteProfileTendency.set(connection, best.tendency());
            if (!best.approach().equals(original)) {
                LOGGER.info("【粗规划已采用新的村庄入口】 from={} to={} approachFrom={} approachTo={} slopeDeficit={}",
                        connection.from(), connection.to(), best.approach().entry(), best.approach().exit(), best.deficit());
            }
        }
        return publishDraft(best.draft());
    }

    // 保留注入的寻路器，使离线回归能走同一套地表与洞内候选比较。
    static List<BlockPos> solve(ServerLevel level, StructureConnection connection,
            PathfindingCostConfig config, TerrainSamplingCache cache, PathTerrainField terrain,
            BlockPos start, BlockPos end, int step, Pathfinder pathfinder, StreamsReflowingCompat.SamplingSession streams) {
        return publishDraft(measure(() -> searchCandidate(level, connection, config, cache, terrain,
                start, end, step, pathfinder, streams)));
    }

    private static List<BlockPos> publishDraft(Draft draft) {
        double[] measured = DRAFT_DEFICIT.get();
        if (measured != null) measured[0] = draft.deficit();
        // 零亏损草稿沿用旧的复用条件。只有带亏损的草稿须证明候选比较没有超时。
        if (draft.path() != null && draft.deficit() == 0.0D) {
            InitialBandSolveReuse.allowFeasibleDraftCapture();
        } else if (!Double.isFinite(draft.deficit())) {
            markIncompleteSearch();
        }
        return draft.path();
    }

    private static List<BlockPos> searchCandidate(ServerLevel level, StructureConnection connection,
            PathfindingCostConfig config, TerrainSamplingCache cache, PathTerrainField terrain,
            BlockPos start, BlockPos end, int step, Pathfinder pathfinder, StreamsReflowingCompat.SamplingSession streams) {
            PathResult result = searchWithHardBuildingObstacles(
                    pathfinder, start, end, level, config, cache, terrain);
            if (result == null || !result.success() || !result.hasRawPath()) {
                return recoverAfterPlanarMiss(level, connection, config, terrain, start, end, step, streams);
            }
            List<BlockPos> route = keepAllowedReplacement(config, result.rawPath(),
                    MountainSwitchbackPlanner.replaceIfSafer(
                            result.rawPath(), start, end, terrain, config, true));
            // 旧版先交付平面走廊，再由精采后的连续调坡、桥面和隧道处理真实高差。
            if (ProfileSolverMode.fromProperty() == ProfileSolverMode.LEGACY) return route;
            var routeProfile = applyCoarseTerrainModes(route, terrain, config, streams);
            List<BlockPos> modeRoute = routeProfile.stations();
            var routeChoices = new CoarseRouteChoices(routeProfile);
            // The live Streams channel is part of the route classification:
            // a rerouted river leaves the vanilla river biome, and without
            // this probe the route resolves as river=0 -> TUNNEL_FIRST and
            // zig-zags across the channel instead of bridging it once.
            var terrainCounts = RoadTerrainClassifier.classifyRoute(modeRoute, terrain, streams);
            boolean mountain = terrainCounts.getOrDefault(RoadTerrainType.MOUNTAIN, 0) >= 3;
            PlanningConfig planning = ConfigService.get().planning();
            PlanningConfig.TerrainProfileMode profileMode = planning.terrainProfileMode();
            double mountainFraction = mountainFraction(terrainCounts);
            double waterFraction = waterFraction(terrainCounts);
            // AUTO resolves a route-level tendency from the terrain shares and
            // stores it for this connection only (the exact generation phase
            // reads it for grade clamps and bridge depth). Explicit
            // TUNNEL_FIRST / BRIDGE_FIRST / LIGHT_CUT selections ignore the
            // thresholds entirely; nothing is written back to ConfigService.
            RouteProfileTendency.Tendency tendency = resolveAutoTendency(
                    profileMode, mountainFraction, waterFraction,
                    planning.autoMountainThresholdFraction(),
                    planning.autoWaterThresholdFraction());
            boolean tunnelFirst = profileMode == PlanningConfig.TerrainProfileMode.TUNNEL_FIRST
                    || (profileMode == PlanningConfig.TerrainProfileMode.AUTO
                    && tendency == RouteProfileTendency.Tendency.TUNNEL_FIRST);
            LOGGER.info("【粗地形分类和自动倾向统计】 " + "RoadWeaver coarse terrain profile: mountain={}({}) plain={} coast={} river={} lake={} ocean={} "
                            + "water=({}) mode={} autoTendency={} step={}",
                    terrainCounts.getOrDefault(RoadTerrainType.MOUNTAIN, 0),
                    String.format("%.2f", mountainFraction),
                    terrainCounts.getOrDefault(RoadTerrainType.PLAIN, 0),
                    terrainCounts.getOrDefault(RoadTerrainType.COAST, 0),
                    terrainCounts.getOrDefault(RoadTerrainType.RIVER, 0),
                    terrainCounts.getOrDefault(RoadTerrainType.LAKE, 0),
                    terrainCounts.getOrDefault(RoadTerrainType.OCEAN, 0),
                    String.format("%.2f", waterFraction),
                    profileMode, tendency, step);
            double initialDeficit = routeProfile.sketch().gradeDeficit();
            boolean structureProblem = hasCoarseStructureConflict(modeRoute, terrain, step);
            // 先用粗横断面找有支撑的山腰走廊，精采才确认可保留的岩顶和切方。
            if (mountain && config.coarseDetourDisk()) {
                var shelf = CoarseSlopeShelf.shift(routeProfile, (x, z) ->
                        terrain.contains(x, z) && !terrain.isRoutingWater(x, z) ? terrain.height(x, z) : Integer.MIN_VALUE,
                        step, planningRoadRadius(), planning.surfaceFillMaxBlocks());
                if (shelf != null && allowedByCorridor(config, shelf)) {
                    var candidate = applyHeightAwareModes(shelf, terrain, config, streams);
                    if (!hasCoarseStructureConflict(candidate.stations(), terrain, step)) {
                        routeChoices.offer(candidate);
                    }
                }
            }
            // 共用跨越走廊不改线；开局有独立过水段时仍可只重搜无关的陆地山坡。
            var sharedCrossing = config.corridorAttract();
            if (planning.coarseHeightAwareEnabled() && profileMode.prefersExistingSurface()
                    && (routeProfile.needsTunnel() || initialDeficit > 0.0D)
                    && (sharedCrossing == null || sharedCrossing.isEmpty())) {
                double detour = ConfigService.get().terrainProfile().mountainDetourMultiplier();
                boolean wholeRoad = !routeProfile.hasWater() && waterFraction == 0.0D;
                var surface = wholeRoad
                        ? CoarseSurfaceDetour.whole(CoarseHeightAwarePlanner.findSurface(level, start, end, terrain, config,
                                planning.heightAwareStateLimit(), modeRoute, detour, routeProfile.sketch().gradeDeficit()))
                        : findLandDetour(level, routeProfile, terrain, config,
                                streams, planning.heightAwareStateLimit(), detour);
                if (surface != null && (!wholeRoad || !streams.isAvailable() || surface.path().stream().noneMatch(
                        p -> streams.sample(p.getX(), p.getZ()).inChannel()))) {
                    var surfaceProfile = applyCoarseTerrainModes(surface.path(), terrain, config, streams,
                            surface.from(), surface.to());
                    double surfaceDeficit = surfaceProfile.sketch().gradeDeficit();
                    if (Double.isFinite(surfaceDeficit) && (wholeRoad
                            ? improvesCoarseGrade(initialDeficit, surfaceDeficit)
                                    && (!surfaceProfile.needsTunnel()
                                    || surfaceProfile.sketch().stationCounts()[CoarseRouteSketch.TUNNEL]
                                       < routeProfile.sketch().stationCounts()[CoarseRouteSketch.TUNNEL])
                            : surface.improves(routeProfile, surfaceProfile))) {
                        LOGGER.info("【粗规划找到地表绕坡候选】 originalNodes={} surfaceNodes={} step={} wholeRoad={} slopeDeficit={}",
                                modeRoute.size(), surface.path().size(), step, wholeRoad, surfaceDeficit);
                        routeProfile = surfaceProfile;
                        routeChoices.offer(surfaceProfile);
                        modeRoute = surfaceProfile.stations();
                        structureProblem = hasCoarseStructureConflict(modeRoute, terrain, step);
                        // 地表绕坡能减少隧道，但未解的接坡与障碍仍需和三维走廊比较。
                        if (surfaceDeficit == 0.0D && !structureProblem) {
                            RouteProfileTendency.set(connection, effectiveAutoTendency(tendency, surfaceProfile.needsTunnel()));
                            return routeChoices.publish(surfaceProfile, exportSketch(surfaceProfile));
                        }
                    }
                }
            }
            double currentDeficit = routeProfile.sketch().gradeDeficit();
            int heightAwareStates = planning.heightAwareStateLimit();
            var climb = config.coarseDetourDisk() && planning.coarseHeightAwareEnabled()
                    && (sharedCrossing == null || sharedCrossing.isEmpty())
                    ? CoarseClimbSplice.findWindow(routeProfile) : null;
            if (climb != null) {
                // 从原三维预算划出一部分给缺坡段，避免拓宽圆后又为每条路追加整轮搜索。
                long climbStarted = System.nanoTime();
                int climbStates = heightAwareStates / 3;
                var base = routeProfile;
                double baseDeficit = currentDeficit;
                var selected = new CoarseProfile[1];
                var landing = CoarseClimbLanding.inWorld(level, cache, terrain, climb.high(), step, streams);
                var climbTerrain = landing.terrain();
                var search = landing.blocked()
                        ? new CoarseHeightAwarePlanner.ClimbSearch(null, 0, 0, "locked_entry_unreachable", 0, 0)
                        : CoarseHeightAwarePlanner.findCoarseClimb(level, climb.low(), climb.high(), climbTerrain,
                        config, climbStates, climb.witness().missingHeight(), approach -> {
                            // 局部接坡必须保留既定跨越。拼回整条路复核后才能结束搜索。
                            boolean wet = approach.stream().anyMatch(pos -> climbTerrain.isColumnWater(pos.getX(), pos.getZ()));
                            var detour = wet ? null : climb.splice(base.sketch().seedCrossings(base.stations()),
                                    approach, planningRoadRadius() * 2, CoarseHeightAwarePlanner.foldClearance());
                            boolean inCorridor = detour != null && allowedByCorridor(config, detour);
                            var candidate = inCorridor ? applyHeightAwareModes(detour, climbTerrain, config, streams) : null;
                            double deficit = candidate == null ? Double.NaN : candidate.sketch().gradeDeficit();
                            String decision = wet ? "new_crossing" : detour == null ? "splice_overlap_or_endpoint"
                                    : !inCorridor ? "outside_corridor" : !improvesCoarseGrade(baseDeficit, deficit)
                                    ? "grade_not_improved" : hasCoarseStructureConflict(candidate.stations(), terrain, step)
                                    ? "structure_conflict" : "selected";
                            LOGGER.info("【粗规划接坡候选验收】 [ROAD-CLIMB-CANDIDATE] from={} to={} candidateMissingY={} result={}",
                                    connection.from(), connection.to(), deficit, decision);
                            if (!"selected".equals(decision)) return false;
                            selected[0] = candidate;
                            return true;
                        });
                // 接坡预留额度独立计算，整路搜索只分摊首段实际用掉的状态。
                heightAwareStates -= Math.min(climbStates, search.expanded());
                var candidate = selected[0];
                if (candidate != null) {
                    routeChoices.offer(candidate);
                    routeProfile = candidate;
                    modeRoute = candidate.stations();
                    currentDeficit = candidate.sketch().gradeDeficit();
                    structureProblem = false;
                    LOGGER.info("【粗规划缺坡段接坡已选中】 from={} to={} 原缺高={} 新缺高={}",
                            start, end, climb.witness().missingHeight(), currentDeficit);
                }
                LOGGER.info("【粗规划接坡候选诊断】 [ROAD-CLIMB] from={} to={} low={} high={} missingY={} expanded={} limit={} candidates={} candidateMissingY={} result={} elapsedMs={} entrySamples={} addedStates={} missingEdges={}",
                        connection.from(), connection.to(), climb.low(), climb.high(), climb.witness().missingHeight(),
                        search.expanded(), climbStates + search.addedStates(), search.candidates(), candidate == null ? Double.NaN : currentDeficit,
                        search.outcome(), (System.nanoTime() - climbStarted) / 1_000_000L, landing.sampled(),
                        search.addedStates(), search.missingEdges());
            } else if (config.coarseDetourDisk() && currentDeficit >= 12) {
                // 保留未进入三维搜索的证据，避免把跨越窗口拒绝误判成算力不足。
                LOGGER.info("【粗规划接坡窗口不可用】 [ROAD-CLIMB] from={} to={} missingY={} step={} result={}",
                        connection.from(), connection.to(), currentDeficit, step,
                        !planning.coarseHeightAwareEnabled() ? "height_search_disabled"
                                : sharedCrossing != null && !sharedCrossing.isEmpty() ? "shared_crossing"
                                : routeProfile.sketch().climb() == null ? "no_endpoint_witness" : "window_unavailable");
            }
            if (wantsHeightAware(
                    planning.coarseHeightAwareEnabled(),
                    currentDeficit > 0.0D || structureProblem, tunnelFirst && routeProfile.needsTunnel(), mountain)) {
                // 地表局部改线可以减小缺口，三维搜索仍需要原缺口对应的走廊宽度。
                List<BlockPos> heightAware = CoarseHeightAwarePlanner.find(
                        start, end, terrain, config, heightAwareStates,
                        initialDeficit);
                if (heightAware != null && heightAware.size() >= 2
                        && allowedByCorridor(config, heightAware)) {
                    var candidateProfile = applyHeightAwareModes(heightAware, terrain, config, streams);
                    heightAware = candidateProfile.stations();
                    // A straight corridor whose cut/fill (or single span rise)
                    // exceeds the build thresholds must be replaced by a longer
                    // but buildable height-aware reroute. Score preference only
                    // applies when both candidates are buildable, so a cliff is
                    // crossed by ramp/tunnel/bridge instead of a hard profile.
                    // 比较当前保留的地表候选；保护检查已在候选换线时更新。
                    double candidateDeficit = candidateProfile.sketch().gradeDeficit();
                    boolean currentBuildable = currentDeficit == 0.0D;
                    boolean candidateBuildable = candidateDeficit == 0.0D;
                    boolean currentClear = !structureProblem;
                    boolean candidateClear = !hasCoarseStructureConflict(heightAware, terrain, step);
                    if (candidateClear) routeChoices.offer(candidateProfile);
                    // Structure avoidance is front-loaded: if the straight
                    // corridor is blocked by a building but the height-aware
                    // reroute clears it, take the reroute instead of leaving a
                    // protected gap behind an unavoidable building.
                    boolean preferSafer = (!currentBuildable && candidateBuildable)
                            || (!currentClear && candidateClear);
                    boolean preferSurface = preferSurfaceCorridor(profileMode, routeProfile.needsTunnel(),
                            candidateProfile.needsTunnel(), candidateBuildable, candidateClear);
                    // 更短的线不能换掉可接坡的线；都需精修时，先选限制缺口更小的一条。
                    boolean fewerConflicts = candidateDeficit < currentDeficit;
                    if ((!currentBuildable || candidateBuildable) && (preferSafer || preferSurface
                            || fewerConflicts || candidateDeficit == currentDeficit
                            && betterCoarseCandidate(heightAware, modeRoute, terrain, step))) {
                        LOGGER.info("【高度感知的粗规划绕行已接受】 " + "RoadWeaver accepted height-aware coarse reroute: originalNodes={} reroutedNodes={} forced={} step={}",
                                modeRoute.size(), heightAware.size(), preferSafer, step);
                        modeRoute = heightAware;
                        routeProfile = candidateProfile;
                    }
                }
            }
            // 山地比例只是启动候选的信号；找到可走的地表走廊后不再授权后续算法偏向挖隧道。
            RouteProfileTendency.set(connection, effectiveAutoTendency(tendency, routeProfile.needsTunnel()));
            if (routeProfile.needsTunnel()) {
                var hintedTerrain = new TunnelHintTerrainField(terrain, routeProfile.surface(), modeRoute, step);
                // 三维走廊本身带洞内标高，空提示再搜只会重复原求解并可能覆盖已选剖面。
                if (!hintedTerrain.hasHints()) return routeChoices.publish(routeProfile, exportSketch(routeProfile));
                // 2026-11-14 修复（审计 NEW-8）：这次隧道提示重搜原先在 HARD 作用域之外
                // 直接调 findRawPath —— 此时 BuildingObstacleMode 已回落到 PENALTY，
                // 硬障碍被全部无视。与主搜索同一口径包进 HARD 作用域。
                final PathResult hintedResult;
                try (StructureAvoidanceService.BuildingObstacleScope tunnelScope =
                             withBuildingObstacleMode(
                                     StructureAvoidanceService.BuildingObstacleMode.HARD_BUILDINGS_AND_CLUSTERS)) {
                    hintedResult = pathfinder.findRawPath(
                            start, end, level, cache, hintedTerrain, config);
                }
                if (hintedResult.success() && hintedResult.hasRawPath()) {
                    List<BlockPos> rerouted = keepAllowedReplacement(config, hintedResult.rawPath(),
                            MountainSwitchbackPlanner.replaceIfSafer(
                                    hintedResult.rawPath(), start, end, hintedTerrain, config));
                    if (rerouted != null && rerouted.size() >= 2) {
                        var candidate = applyCoarseTerrainModes(rerouted, terrain, config, streams);
                        if (improvesCoarseGrade(routeProfile.sketch().gradeDeficit(),
                                    candidate.sketch().gradeDeficit())
                                && !hasCoarseStructureConflict(candidate.stations(), terrain, step)) {
                            LOGGER.info("【考虑隧道的粗规划绕行已接受】 RoadWeaver coarse tunnel-aware reroute accepted: originalNodes={} reroutedNodes={} step={}",
                                    route.size(), rerouted.size(), step);
                            RouteProfileTendency.set(connection, effectiveAutoTendency(tendency, candidate.needsTunnel()));
                            return routeChoices.publish(candidate, exportSketch(candidate));
                        }
                    }
                }
            }
            return routeChoices.publish(routeProfile, exportSketch(routeProfile));
    }

    private static List<BlockPos> recoverAfterPlanarMiss(ServerLevel level, StructureConnection connection, PathfindingCostConfig config,
            PathTerrainField terrain, BlockPos start, BlockPos end, int step,
            StreamsReflowingCompat.SamplingSession streams) {
        var planning = ConfigService.get().planning();
        if (!planning.coarseHeightAwareEnabled() || Thread.currentThread().isInterrupted()) return null;
        // 共桥重搜的结果会压到指定甲板，独立找到的三维走廊没有兑现这个条件。
        var sharedCrossing = config.corridorAttract();
        if (sharedCrossing != null && !sharedCrossing.isEmpty()) return null;
        var path = CoarseHeightAwarePlanner.findAfterPlanarMiss(level, start, end, terrain, config, planning.heightAwareStateLimit());
        if (path == null || path.size() < 2 || !allowedByCorridor(config, path)) return null;
        var profile = applyHeightAwareModes(path, terrain, config, streams);
        if (profile.sketch().gradeDeficit() != 0.0D
                || !CoarseHeightAwarePlanner.clearsBuildings(profile.sketch().seedCrossings(profile.stations()), step)) {
            return null;
        }
        var counts = RoadTerrainClassifier.classifyRoute(profile.stations(), terrain, streams);
        var tendency = resolveAutoTendency(planning.terrainProfileMode(), mountainFraction(counts), waterFraction(counts),
                planning.autoMountainThresholdFraction(), planning.autoWaterThresholdFraction());
        RouteProfileTendency.set(connection, effectiveAutoTendency(tendency, profile.needsTunnel()));
        LOGGER.info("【平面寻路无解后找到可接坡的三维走廊】 start={} end={} step={} stations={}", start, end, step, path.size());
        return exportSketch(profile);
    }

    static boolean improvesCoarseGrade(double currentDeficit, double candidateDeficit) {
        // 粗采剩余的小缺口交给精修，但不能用它替换已经接通或缺口更小的走廊。
        return candidateDeficit == 0.0D || (Double.isFinite(candidateDeficit) && candidateDeficit < currentDeficit);
    }

    static boolean preferSurfaceCorridor(PlanningConfig.TerrainProfileMode mode, boolean currentNeedsTunnel,
            boolean candidateNeedsTunnel, boolean buildable, boolean clear) {
        return mode.prefersExistingSurface() && currentNeedsTunnel && !candidateNeedsTunnel && buildable && clear;
    }

    static RouteProfileTendency.Tendency effectiveAutoTendency(RouteProfileTendency.Tendency tendency,
            boolean needsTunnel) {
        return tendency == RouteProfileTendency.Tendency.TUNNEL_FIRST && !needsTunnel
                ? RouteProfileTendency.Tendency.BALANCED : tendency;
    }

    /** 山路换线不是重新授权；越线候选不能替掉已经遵守禁令的 BAND 主线。 */
    static List<BlockPos> keepAllowedReplacement(PathfindingCostConfig config,
                                                 List<BlockPos> allowed, List<BlockPos> candidate) {
        return candidate == allowed || allowedByCorridor(config, candidate) ? candidate : allowed;
    }

    private static boolean allowedByCorridor(PathfindingCostConfig config, List<BlockPos> candidate) {
        var ban = config.corridorBan();
        return ban == null || ban.isEmpty() || !ban.intersectsPath(candidate);
    }

    /** 全局模式先给基础桥深，再按该路AUTO倾向调整。 */


    /** 只有AUTO按山水占比选倾向；两项都高时取较大者，显式模式不被自动覆盖。
 *
     * Route-level AUTO tendency from the classified terrain shares. Only AUTO
     * switches; when both shares exceed their thresholds the larger share
     * wins, otherwise the balanced baseline applies. Explicit profile modes
     * never produce a route-level override.
     */
    static RouteProfileTendency.Tendency resolveAutoTendency(
            PlanningConfig.TerrainProfileMode mode,
            double mountainFraction,
            double waterFraction,
            double mountainThreshold,
            double waterThreshold) {
        if (mode != PlanningConfig.TerrainProfileMode.AUTO) {
            return RouteProfileTendency.Tendency.BALANCED;
        }
        boolean overMountain = mountainFraction >= mountainThreshold;
        boolean overWater = waterFraction >= waterThreshold;
        if (overMountain && overWater) {
            return mountainFraction >= waterFraction
                    ? RouteProfileTendency.Tendency.TUNNEL_FIRST
                    : RouteProfileTendency.Tendency.BRIDGE_FIRST;
        }
        if (overMountain) return RouteProfileTendency.Tendency.TUNNEL_FIRST;
        if (overWater) return RouteProfileTendency.Tendency.BRIDGE_FIRST;
        return RouteProfileTendency.Tendency.BALANCED;
    }

    /** 统计真实水列占比，海岸陆地不能仅因群系名称计水。 */
    static double waterFraction(Map<RoadTerrainType, Integer> counts) {
        return countedFraction(counts,
                RoadTerrainType.RIVER, RoadTerrainType.LAKE, RoadTerrainType.OCEAN);
    }

    static double mountainFraction(Map<RoadTerrainType, Integer> counts) {
        return countedFraction(counts, RoadTerrainType.MOUNTAIN);
    }

    private static double countedFraction(Map<RoadTerrainType, Integer> counts,
                                          RoadTerrainType... selectedTypes) {
        if (counts == null || counts.isEmpty()) return 0.0D;
        int total = 0;
        int selected = 0;
        for (Map.Entry<RoadTerrainType, Integer> entry : counts.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null || entry.getValue() <= 0) continue;
            total += entry.getValue();
            for (RoadTerrainType type : selectedTypes) {
                if (entry.getKey() == type) {
                    selected += entry.getValue();
                    break;
                }
            }
        }
        return total == 0 ? 0.0D : selected / (double) total;
    }

    /** 三维高度候选触发独立纯判据，便于直接验证模式边界。 */
    static boolean wantsHeightAware(boolean coarseHeightAwareEnabled,
                                    boolean transitionProblem,
                                    boolean tunnelFirst,
                                    boolean mountain) {
        return coarseHeightAwareEnabled && (transitionProblem || (tunnelFirst && mountain));
    }

    private static boolean betterCoarseCandidate(List<BlockPos> candidate,
                                                 List<BlockPos> current,
                                                 PathTerrainField terrain,
                                                 int step) {
        if (candidate == null || candidate.size() < 2 || current == null || current.size() < 2) {
            return false;
        }
        return coarseCandidateScore(candidate, terrain, step)
                < coarseCandidateScore(current, terrain, step) - 1.0D;
    }

    private static double coarseCandidateScore(List<BlockPos> path,
                                               PathTerrainField terrain,
                                               int step) {
        if (path == null || path.size() < 2) return Double.POSITIVE_INFINITY;
        double length = 0.0D;
        double maxGrade = 0.0D;
        int conflicts = 0;
        for (int i = 1; i < path.size(); i++) {
            BlockPos previous = path.get(i - 1);
            BlockPos current = path.get(i);
            if (previous == null || current == null) continue;
            double horizontal = Math.hypot(current.getX() - previous.getX(),
                    current.getZ() - previous.getZ());
            if (horizontal < 0.001D) continue;
            length += horizontal;
            double rise = Math.abs(terrain.height(current.getX(), current.getZ())
                    - terrain.height(previous.getX(), previous.getZ()));
            maxGrade = Math.max(maxGrade, rise / horizontal);
            if (PathfindingHelper.edgeIntersectsPlanningObstacle(
                    previous, current, planningRoadRadius(), step)) {
                conflicts++;
            }
        }
        return length + maxGrade * 900.0D + conflicts * 25_000.0D;
    }

    /**
     * 先按"建筑硬障碍"搜索；无解时自动降级为历史的高代价模式重搜一次。
     *
     * <p>硬障碍让搜索真正绕开已验证建筑（用户要求"建筑该绕行还是得绕行"），
     * 但村庄封死整条走廊时硬障碍会无解，所以必须保留降级兜底。</p>
     *
     * <p><b>2026-11-14（审计 A / NEW-8）更正</b>：这里原本写着「降级后的结果与改动前
     * 完全一致」，现在<b>不再成立</b>，而且那个「一致」本身就是缺陷 ——
     * 降级时 {@code BuildingObstacleMode} 回落到 PENALTY，
     * {@code blocksPlanningObstacle} 直接返回 false ⇒ 障碍场全空、软势恒 0，
     * 等于在无障碍地图上找路（穿村穿楼）。现在降级路径仍有真实的软障碍势，
     * 只是不再硬禁；隧道提示重搜也已纳入同一个 HARD 作用域。</p>
     */
    private static PathResult searchWithHardBuildingObstacles(Pathfinder pathfinder,
                                                              BlockPos start,
                                                              BlockPos end,
                                                              ServerLevel level,
                                                              PathfindingCostConfig config,
                                                              TerrainSamplingCache cache,
                                                              PathTerrainField terrain) {
        PathResult hard;
        try (StructureAvoidanceService.BuildingObstacleScope ignored =
                     withBuildingObstacleMode(
                             StructureAvoidanceService.BuildingObstacleMode.HARD_BUILDINGS_AND_CLUSTERS)) {
            hard = pathfinder.findRawPath(start, end, level, cache, terrain, config);
        }
        if (hard != null && hard.success() && hard.hasRawPath()) return hard;
        LOGGER.info("【无可用路径，按既有规则放松建筑硬障碍并继续求解】 " + "RoadWeaver relaxed building hard obstacles after no-route step={} start={} end={}",
                config.effectivePathGridStep(), start, end);
        return pathfinder.findRawPath(start, end, level, cache, terrain, config);
    }

    /** 粗边过渡与搜索共用保护半径，避免走廊留下本可绕开的建筑缺口。
 *
     * True when any coarse transition crosses a protected structure footprint.
     * Reuses the same planning-road radius as the search cost, so a chosen
     * corridor is not silently left with a protected gap behind a building it
     * could have routed around.
     */
    private static boolean hasCoarseStructureConflict(List<BlockPos> path,
                                                       PathTerrainField terrain,
                                                       int step) {
        if (path == null || path.size() < 2) return false;
        int radius = planningRoadRadius();
        for (int i = 1; i < path.size(); i++) {
            BlockPos previous = path.get(i - 1);
            BlockPos current = path.get(i);
            if (previous == null || current == null) continue;
            if (PathfindingHelper.edgeIntersectsPlanningObstacle(
                    previous, current, radius, step)) {
                return true;
            }
        }
        return false;
    }

    /** 提示剖面对应自己的原始站序；两次搜索生成的不同站序不能逐索引对比。 */
    record CoarseProfile(List<BlockPos> surface, List<BlockPos> stations, boolean needsTunnel, boolean hasWater, CoarseRouteSketch sketch) {}

    static CoarseSurfaceDetour findLandDetour(ServerLevel level, CoarseProfile profile, PathTerrainField terrain,
            PathfindingCostConfig config, StreamsReflowingCompat.SamplingSession streams, int stateLimit, double detour) {
        // 编排层提供正式水体和寻路查询；窗口选择及拼接本身不依赖世界。
        boolean rivers = streams != null && streams.isAvailable();
        return CoarseSurfaceDetour.landSection(profile, terrain::isRoutingWater,
                (x, z) -> !terrain.contains(x, z) || terrain.isRoutingWater(x, z)
                        || (rivers && (streams.sample(x, z).inChannel() || streams.sampleLake(x, z).present())),
                slice -> CoarseHeightAwarePlanner.findSurface(level, slice.getFirst(), slice.getLast(),
                        terrain, config, stateLimit, slice, detour, profile.sketch().gradeDeficit()));
    }

    /** 粗地形的持续山脊可投影隧道弦；水列受跨越保护，不在这里变山体隧道。
 *
     * Carries an inexpensive mountain decision into the persisted coarse
     * corridor. The coarse field already contains sampled heights; use them
     * to lower sustained mountain humps onto a tunnel chord before exact
     * height resolution. Water columns remain crossing-protected and are not
     * converted into mountain tunnels here.
     */
    static CoarseProfile applyCoarseTerrainModes(List<BlockPos> path,
                                                           PathTerrainField terrain,
                                                           PathfindingCostConfig config,
                                                           StreamsReflowingCompat.SamplingSession streams) {
        return applyCoarseTerrainModes(path, terrain, config, streams, false);
    }

    static CoarseProfile applyCoarseTerrainModes(List<BlockPos> path, PathTerrainField terrain,
            PathfindingCostConfig config, StreamsReflowingCompat.SamplingSession streams, boolean acceptedSurfaceWindow) {
        return applyCoarseTerrainModes(path, terrain, config, streams, 0, acceptedSurfaceWindow ? path.size() : 0);
    }

    static CoarseProfile applyCoarseTerrainModes(List<BlockPos> path, PathTerrainField terrain,
            PathfindingCostConfig config, StreamsReflowingCompat.SamplingSession streams, int surfaceFrom, int surfaceTo) {
        return applyCoarseTerrainModes(path, terrain, config, streams, surfaceFrom, surfaceTo, false);
    }

    static CoarseProfile applyHeightAwareModes(List<BlockPos> path, PathTerrainField terrain,
            PathfindingCostConfig config, StreamsReflowingCompat.SamplingSession streams) {
        return applyCoarseTerrainModes(path, terrain, config, streams, 0, 0, true);
    }

    private static CoarseProfile applyCoarseTerrainModes(List<BlockPos> path, PathTerrainField terrain,
            PathfindingCostConfig config, StreamsReflowingCompat.SamplingSession streams,
            int surfaceFrom, int surfaceTo, boolean useSearchedGrade) {
        // 短线也要给出水域模式；隧道求解器本身会跳过节点不足的输入。
        int size = path.size();
        int[] sampledTerrain = new int[size];
        int[] rise = new int[size];
        boolean[] crossings = new boolean[size];
        int[] waterTop = new int[size], depth = new int[size];
        boolean hasWater = false;
        try {
            double grade = CoarseHeightAwarePlanner.maxGradeFraction();
            var cfg = ConfigService.get();
            var planning = cfg.planning();
            var appearance = cfg.roadAppearance();
            boolean byArc = !appearance.slopeLimitEnabled() || appearance.slopeByArcLength();
            double draftGrade = appearance.slopeLimitEnabled()
                    ? Math.min(grade, Math.max(1, appearance.maxSlopeStepPerTwoSegments()) / 2.0D) : grade;
            int[] stationAllowances = config.effectivePathGridStep() == 1 ? new int[size] : null;
            int perTwo = appearance.slopeLimitEnabled() ? appearance.maxSlopeStepPerTwoSegments() : 0;
            int axial = stationAllowances == null ? 0 : CoarseStationSlope.allowance(draftGrade, byArc, false, perTwo);
            int diagonal = stationAllowances == null ? 0 : CoarseStationSlope.allowance(draftGrade, byArc, true, perTwo);
            // 过水列不参与山体隧道预检；桥深与后续提取使用同一趋势口径。
            for (int i = 0; i < size; i++) {
                BlockPos point = path.get(i);
                var sample = terrain.sampleBundle(point.getX(), point.getZ());
                sampledTerrain[i] = sample.height();
                // 已确认的新河槽会离开原版河流群系；查询失败时保留粗采样的水深和高程。
                var river = streams == null || !streams.isAvailable() ? null
                        : streams.sample(point.getX(), point.getZ());
                if (river != null && river.isConfirmedChannel()) {
                    waterTop[i] = river.waterSurfaceY();
                    depth[i] = Math.max(1, waterTop[i] - river.bedY() + 1);
                } else if (sample.columnWater()) {
                    depth[i] = Math.max(1, sample.waterDepth());
                    waterTop[i] = sample.oceanFloor() + depth[i];
                }
                crossings[i] = depth[i] > 0;
                hasWater |= crossings[i];
                if (useSearchedGrade && !crossings[i] && (i == 0 || i == size - 1)) {
                    // 与搜索使用同一个入口锁高，避免拿村口所在粗格的地表替换已确认入口。
                    sampledTerrain[i] = point.getY();
                }
                // 仅接收地表搜索在对应量化窗口内求出的高程；普通路径 Y 和水位一律不从提示覆盖。
                boolean surfaceStation = i >= surfaceFrom && i < surfaceTo;
                if (surfaceStation && !crossings[i] && point.getY() >= sampledTerrain[i]
                        && point.getY() - sampledTerrain[i] < terrain.verticalSampleStep()) {
                    sampledTerrain[i] = point.getY();
                }
                if (i > 0) {
                    var previous = path.get(i - 1);
                    if (stationAllowances != null) {
                        if (CoarseRouteSketch.gradeDistance(previous, point, false) == 1.0D) {
                            boolean diagonalEdge = previous.getX() != point.getX() && previous.getZ() != point.getZ();
                            stationAllowances[i] = diagonalEdge ? diagonal : axial;
                        } else {
                            // 混合间距用实际站间距离，不能按密集草图少算绕行路程。
                            stationAllowances = null;
                        }
                    }
                    // 隧道预检沿用原地形坡率；地表候选不重复以未恢复的粗台阶判断。
                    boolean surfaceEdge = surfaceStation && i > surfaceFrom;
                    rise[i] = (int) Math.floor((surfaceEdge ? draftGrade : grade)
                            * CoarseRouteSketch.gradeDistance(previous, point, !surfaceEdge || byArc));
                }
            }
            // 多层搜索已有一份走廊的逐站坡面。再从地表压弦会覆盖洞内折返和洞口的爬升。
            if (!useSearchedGrade && stationAllowances != null) {
                // 单边可以升一格，是否连续升得太快由完整陆段的高程包络决定。
                java.util.Arrays.fill(rise, 1);
            }
            int[] tunnelAwareProfile = useSearchedGrade ? new int[size]
                    : RoadGradePlanner.planCoarseTerrainProfile(sampledTerrain, crossings, rise);
            if (!useSearchedGrade && stationAllowances != null) {
                CoarseStationSlope.constrainDryGrades(tunnelAwareProfile, crossings, stationAllowances);
            }
            if (!useSearchedGrade && terrain instanceof ConfirmedLandingTerrain landings) {
                landings.pinEnds(path, tunnelAwareProfile);
            }
            int changed = 0;
            List<BlockPos> result = new ArrayList<>(size);
            for (int i = 0; i < size; i++) {
                if (useSearchedGrade) {
                    tunnelAwareProfile[i] = crossings[i] ? sampledTerrain[i] : path.get(i).getY();
                }
                int y = tunnelAwareProfile[i];
                if (y + 2 < sampledTerrain[i]) changed++;
                BlockPos point = path.get(i);
                result.add(new BlockPos(point.getX(), y, point.getZ()));
            }
            if (changed > 0) {
                LOGGER.info("【粗规划桥隧模式预检统计】 " + "RoadWeaver coarse terrain mode precheck: tunnelCandidateStations={} totalStations={} step={}",
                        changed, size, config.effectivePathGridStep());
            }
            // 初筛看坡限和挖填窗口；精修仍以真实结构入口、占地与地形为准。
            var sketch = CoarseRouteSketch.build(path, sampledTerrain, tunnelAwareProfile, waterTop, depth,
                    planning.surfaceCutMaxBlocks(), planning.surfaceFillMaxBlocks(),
                    planning.mountainOverburdenBlocks(), draftGrade, planning.shortCrossingMaxWidthBlocks(),
                    appearance.culvertEnabled() ? appearance.culvertMaxStations() : 0, appearance.culvertMaxWaterDepth(),
                    planning.dryDepressionBridgeDepth(), byArc, stationAllowances);
            return new CoarseProfile(path, List.copyOf(result), changed > 0, hasWater, sketch);
        } catch (RuntimeException failure) {
            LOGGER.debug("【粗规划桥隧模式预检已跳过】 " + "RoadWeaver coarse terrain mode precheck skipped", failure);
            // 无草图不得把该候选判作已满足接坡；后续仍可精修已找到的 XZ 走廊。
            return new CoarseProfile(path, path, false, false,
                    new CoarseRouteSketch(new byte[0], new int[0], Double.POSITIVE_INFINITY));
        }
    }

    private static List<BlockPos> exportSketch(CoarseProfile profile) {
        int[] counts = profile.sketch().stationCounts();
        double[] measured = DRAFT_DEFICIT.get();
        if (measured != null) measured[0] = profile.sketch().gradeDeficit();
        LOGGER.info("【粗规划走廊草图】 road={} culvert={} shortCrossing={} bridge={} tunnel={} slopeDeficit={} start={} end={}",
                counts[0], counts[1], counts[2], counts[3], counts[4], profile.sketch().gradeDeficit(),
                profile.stations().isEmpty() ? null : profile.stations().getFirst(),
                profile.stations().isEmpty() ? null : profile.stations().getLast());
        return profile.sketch().plannedRoute(profile.stations());
    }
}
