/* 文件职责：统一使用量化地形场执行道路原始路径搜索。 */
package net.shiroha233.roadweaver.planning.terrain;
import net.shiroha233.roadweaver.planning.terrain.CoarseTerrainProfilePlanner.CoarseProfile;
import net.shiroha233.roadweaver.pathlogic.structures.ObstacleJudge;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.solverbridge.InitialBandSolveReuse;
import net.shiroha233.roadweaver.solverbridge.BandPathfinder;
import net.shiroha233.roadweaver.solverbridge.PathfinderFactory;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.config.sub.PlanningConfig;
import net.shiroha233.roadweaver.core.model.PlannedRoute;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.planning.RouteProfileTendency;
import net.shiroha233.roadweaver.planning.path.PlannedJunctionPins;
import net.shiroha233.roadweaver.pathfinding.PathResult;
import net.shiroha233.roadweaver.pathfinding.Pathfinder;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainRegion;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainTileKey;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import net.shiroha233.roadweaver.pathlogic.construction.HugeTreeReservation;
import net.shiroha233.roadweaver.pathfinding.impl.PathfindingHelper;
import net.shiroha233.roadweaver.pathfinding.impl.CorridorBan;
import net.shiroha233.roadweaver.util.TaskFailures;
import net.shiroha233.roadweaver.util.RouteFailureScope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

final class RawPathSearch {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final ThreadLocal<double[]> DRAFT_DEFICIT = new ThreadLocal<>();
    private static final ThreadLocal<MissingTerrain> MISSING_TERRAIN = new ThreadLocal<>();
    private RawPathSearch() {}

    record Draft(List<BlockPos> path, double deficit) {
        boolean needsWiderSearch() { return path == null || deficit > 0.0D; }
    }

    @FunctionalInterface
    interface MissingTerrain { void note(int x, int z); }

    static MissingTerrain missingTerrainProbe() { return MISSING_TERRAIN.get(); }

    private record Frontier(CoarseTerrainRegion.MissingTiles missing) implements MissingTerrain {
        @Override public void note(int x, int z) { missing.note(x, z); }
    }

    /** 两轮都记录整条路的缺片，包含换村口时未入选的候选，顺序与重算一致。 */
    static Draft measure(Supplier<List<BlockPos>> search, CoarseTerrainRegion.MissingTiles missing) {
        return measure(search, new Frontier(missing));
    }

    /** 只在这条粗稿的工作线程收集边界见证，局部精修不能沿用旧路线的补采点。 */
    static Draft measure(Supplier<List<BlockPos>> search, MissingTerrain probe) {
        var previous = MISSING_TERRAIN.get();
        MISSING_TERRAIN.set(probe);
        try {
            return measure(search);
        } finally {
            if (previous == null) MISSING_TERRAIN.remove();
            else MISSING_TERRAIN.set(previous);
        }
    }

    static Draft measure(Supplier<List<BlockPos>> search) {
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
        return find(level, connection, config, cache, terrain, 0, null, null);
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
        // 整路按配置吸附，已定稿主路接点沿用路面高。局修两端则是原路切片的实际站位。
        boolean localSplice = snapshotOwner != null;
        BlockPos junction = localSplice ? null : PlannedJunctionPins.end(level, connection);
        BlockPos start = searchEndpoint(connection.from(), localSplice, step, terrain);
        BlockPos end = searchEndpoint(junction == null ? connection.to() : junction,
                localSplice || junction != null, step, terrain);
        if (start == null || end == null) {
            InitialBandSolveReuse.missingEndpoint(connection);
            return null;
        }
        Pathfinder pathfinder = PathfinderFactory.create(config.pathfindingAlgorithm());
        try (var settings = ConfigService.useRouteSettings(ConfigService.captureRouteSettings());
             StructureAvoidanceService.PlanningScope ignored =
                     StructureAvoidanceService.activatePlanningSnapshot(
                             level, snapshotOwner == null ? connection : snapshotOwner, additionalRoadRadius)) {
            var rivers = StreamsReflowingCompat.openSession(level);
            if (junction != null) terrain = new ConfirmedLandingTerrain(terrain, null, junction);
            // 只继承碰撞保护。拼接口在原路中间，不能用原道路的村盒重新挑选接入点。
            if (localSplice) {
                InitialBandSolveReuse.bypass(InitialBandSolveReuse.Decision.LOCAL_SPLICE);
                return solveSplice(new CandidateSearch(level, connection, config, cache, terrain, start, end,
                        step, pathfinder, rivers), true);
            }
            var ban = config.corridorBan();
            var attract = config.corridorAttract();
            if (ban != null && !ban.isEmpty()) {
                InitialBandSolveReuse.bypass(InitialBandSolveReuse.Decision.CORRIDOR_BAN);
                return solve(new CandidateSearch(level, connection, config, cache, terrain, start, end, step, pathfinder, rivers));
            }
            var landings = new VillageLandingSearch(level, connection, config, cache, terrain, step, pathfinder, rivers);
            // 借道的主路标高来自本批定稿，不能按平面连接键套用旧粗稿。
            if (junction != null || attract != null && !attract.isEmpty()) {
                InitialBandSolveReuse.bypass(junction != null ? InitialBandSolveReuse.Decision.PINNED_END
                        : InitialBandSolveReuse.Decision.SHARED_CROSSING);
                return landings.find(start, end, checkpoint, junction != null);
            }
            long trees = HugeTreeReservation.routingRevision();
            return InitialBandSolveReuse.wholeDraft(connection.from(), connection.to(), ObstacleJudge.activeRoutingSnapshot(), trees,
                    () -> landings.boundaryInputs().inScope(() -> landings.find(start, end, checkpoint, false)),
                    () -> captureDraftProfile(connection),
                    new InitialBandSolveReuse.DraftChecks(
                            new InitialBandSolveReuse.DraftWater<>(rivers::planningEvidence,
                                    StreamsReflowingCompat.SamplingSession.PlanningEvidence.class,
                                    evidence -> evidence.matches(rivers)), landings.boundaryInputs(),
                            () -> HugeTreeReservation.routingRevision() == trees && !rivers.isFailed()));
        }
    }

    /** 调用方已激活整路保护。局部试探只做接坡折返和平面剖面，三维恢复留给原宽廊。 */
    static List<BlockPos> previewSplice(ServerLevel level, StructureConnection section, PathfindingCostConfig config,
            TerrainSamplingCache cache, PathTerrainField terrain, StreamsReflowingCompat.SamplingSession rivers) {
        return solveSplice(new CandidateSearch(level, section, config, cache, terrain, section.from(), section.to(),
                config.effectivePathGridStep(), PathfinderFactory.create(config.pathfindingAlgorithm()), rivers), false);
    }

    private static List<BlockPos> solveSplice(CandidateSearch search, boolean allowRecovery) {
        // 短陡坡先试一条能容纳整幅路面的折返。逐格重搜保留另一条选线机会。
        if (search.step > 1) {
            var bend = MountainApproachBend.find(search.start, search.end, search.terrain, search.config,
                    search.level, search.streams);
            if (bend != null) return restoreSpliceHeights(exportSketch(bend), search.start, search.end);
        }
        var path = allowRecovery ? solve(search) : search.searchPlanarCandidate();
        return restoreSpliceHeights(path, search.start, search.end);
    }

    private static BlockPos searchEndpoint(BlockPos point, boolean pinned, int step, PathTerrainField terrain) {
        if (pinned) return endpointAvailable(point.getX(), point.getZ(), terrain) ? point : null;
        int x = PathfindingHelper.snapToGrid(point.getX(), step);
        int z = PathfindingHelper.snapToGrid(point.getZ(), step);
        if (terrain.contains(x, z)) return new BlockPos(x, terrain.height(x, z), z);
        // 真实端点在边界内时保留它，后续接边检查负责连接合法粗格，不能为对齐把端点移出采样区。
        if (endpointAvailable(point.getX(), point.getZ(), terrain)) {
            return point.atY(terrain.height(point.getX(), point.getZ()));
        }
        return null;
    }

    private static boolean endpointAvailable(int x, int z, PathTerrainField terrain) {
        if (terrain.contains(x, z)) return true;
        RouteFailureScope.note(RouteFailureScope.Reason.MISSING_INPUT);
        var probe = missingTerrainProbe();
        if (probe != null) probe.note(x, z);
        return false;
    }

    /** 原路接点可能位于桥面。先按实际水深判定施工模式，再把路面标高交给拼接端。 */
    private static List<BlockPos> restoreSpliceHeights(List<BlockPos> path, BlockPos start, BlockPos end) {
        if (path == null || path.size() < 2) return null;
        if (path.getFirst().equals(start) && path.getLast().equals(end)) return path;
        var adjusted = new ArrayList<>(path);
        adjusted.set(0, path.getFirst().atY(start.getY()));
        adjusted.set(adjusted.size() - 1, path.getLast().atY(end.getY()));
        var result = PlannedRoute.keepOnVerticalAdjustment(path, List.copyOf(adjusted));
        return result instanceof PlannedRoute route ? route.withAlternatives(PlannedRoute.alternativesOf(path)) : result;
    }

    static Runnable captureDraftProfile(StructureConnection connection) {
        var tendency = RouteProfileTendency.get(connection);
        var measured = DRAFT_DEFICIT.get();
        double deficit = measured == null ? 0.0D : measured[0];
        if (!Double.isFinite(deficit)) return null;
        if (deficit > 0 && InitialBandSolveReuse.requiresFrontier() && !(missingTerrainProbe() instanceof Frontier)) {
            return null;
        }
        List<CoarseTerrainTileKey> keys = missingTerrainProbe() instanceof Frontier frontier
                ? frontier.missing().keys() : List.of();
        return () -> {
            RouteProfileTendency.set(connection, tendency);
            // 复核可能换工作线程。正亏损也交给当前度量，继续比较扩廊的实际收益。
            var replay = DRAFT_DEFICIT.get();
            if (replay != null) replay[0] = deficit;
            // 由复核线程的记录器过滤当前已有瓦片，并沿用这一轮的补采上限。
            restoreMissing(keys);
        };
    }

    private static void restoreMissing(List<CoarseTerrainTileKey> keys) {
        var probe = missingTerrainProbe();
        if (probe != null) {
            for (var key : keys) probe.note(key.minBlockX(), key.minBlockZ());
        }
    }

    private static Runnable capturePlanarFrontier() {
        if (!(missingTerrainProbe() instanceof Frontier frontier))
            return InitialBandSolveReuse.requiresFrontier() ? null : () -> {};
        var keys = frontier.missing().keys();
        return () -> restoreMissing(keys);
    }

    /** 每个候选独立保留前六片。另一村口重算后可能少用几片，合并时按实际尝试顺序去重。 */
    static Draft measureLanding(StructureConnection connection, InitialBandSolveReuse.Landing key,
                                Supplier<List<BlockPos>> search) {
        if (!InitialBandSolveReuse.trackingLandings()) return measure(search);
        Supplier<List<BlockPos>> attempt = () -> InitialBandSolveReuse.landing(key, search,
                () -> captureDraftProfile(connection));
        if (!(missingTerrainProbe() instanceof Frontier frontier)) return measure(attempt);
        var local = frontier.missing().forCandidate();
        Draft draft = measure(attempt, local);
        restoreMissing(local.keys());
        return draft;
    }

    /** 预比较单独记录缺片，随后正式恢复复用平面结果时仍能交接本入口的边界证据。 */
    static Draft measurePlanarLanding(Supplier<List<BlockPos>> search) {
        if (!(missingTerrainProbe() instanceof Frontier frontier)) return measure(search);
        var local = frontier.missing().forCandidate();
        var draft = measure(search, local);
        restoreMissing(local.keys());
        return draft;
    }

    /** 比较中途超时后，已找到的候选仍可使用，但下一遍须重新比较。 */
    static void markIncompleteSearch() {
        InitialBandSolveReuse.skipDraftCapture();
    }

    static PathfindingCostConfig respectPinnedVillageBoundary(PathfindingCostConfig config,
            StructureConnection connection, BlockPos entrance, boolean fromStart) {
        return withVillageCorridorBan(config, ObstacleJudge.activeVillageApproachBox(connection, entrance, fromStart));
    }

    static PathfindingCostConfig withVillageCorridorBan(PathfindingCostConfig config, BoundingBox village) {
        if (village == null) return config;
        var local = config.snapshot();
        var existing = local.corridorBan();
        // 原快照允许接入端点村庄。固定在村界外的接坡只需接到入口，无需从盒内折回来。
        local.setCorridorBan((existing == null ? CorridorBan.NONE : existing).withVillageBox(village));
        return local;
    }

    // 保留注入的寻路器，使离线回归能走同一套地表与洞内候选比较。
    static List<BlockPos> solve(CandidateSearch search) {
        return publishDraft(measure(search::searchCandidate));
    }

    static List<BlockPos> publishDraft(Draft draft) {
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

    /** 单个入口候选独占搜索状态，换村口时重新创建，草稿度量仍由外层管理。 */
    static final class CandidateSearch {
        private final ServerLevel level;
        private final StructureConnection connection;
        private final PathfindingCostConfig config;
        private final TerrainSamplingCache cache;
        private final PathTerrainField terrain;
        private final BlockPos start;
        private final BlockPos end;
        private final int step;
        private final Pathfinder pathfinder;
        private final StreamsReflowingCompat.SamplingSession streams;
        private PlanningConfig planning;
        private PlanningConfig.TerrainProfileMode profileMode;
        private RouteProfileTendency.Tendency tendency;
        private CoarseProfile routeProfile;
        private CoarseRouteChoices routeChoices;
        private boolean mountain;
        private boolean tunnelFirst;
        private boolean structureProblem;
        private boolean sharedCrossing;
        private double waterFraction;
        private double initialDeficit;
        private int heightAwareStates;
        private int initialNodes;
        private PathResult planarResult;
        private boolean planarReady;
        private boolean planarIncomplete;
        private boolean recoveryAttempted;
        private Runnable planarFrontier;
        private Draft preparedDraft;

        CandidateSearch(ServerLevel level, StructureConnection connection,
                PathfindingCostConfig config, TerrainSamplingCache cache, PathTerrainField terrain,
                BlockPos start, BlockPos end, int step, Pathfinder pathfinder,
                StreamsReflowingCompat.SamplingSession streams) {
            this.level = level;
            this.connection = connection;
            this.config = config;
            this.cache = cache;
            this.terrain = terrain;
            this.start = start;
            this.end = end;
            this.step = step;
            this.pathfinder = pathfinder;
            this.streams = streams;
        }

        List<BlockPos> searchCandidate() {
            return searchCandidate(true);
        }

        /** 全方向先比较平面与粗剖面，尚不消耗接坡、盘山和隧道恢复预算。 */
        List<BlockPos> searchPlanarCandidate() {
            return searchCandidate(false);
        }

        boolean hasStructureProblem() { return structureProblem; }
        boolean recoveryAttempted() { return recoveryAttempted; }

        /** 接坡、洞线和山腰备选都要原位接回已精采的村口。固定端点撞建筑时，整线无碰撞的分支必然失败。 */
        private boolean blockedLanding() {
            if (!(terrain instanceof ConfirmedLandingTerrain pins)) return false;
            int radius = ObstacleJudge.planningRoadRadius();
            return start.equals(pins.entry()) && ObstacleJudge.blocksVerifiedBuilding(start, radius)
                    || end.equals(pins.exit()) && ObstacleJudge.blocksVerifiedBuilding(end, radius);
        }

        private List<BlockPos> searchCandidate(boolean allowRecovery) {
            long started = System.nanoTime();
            long planarNanos = 0, prepareNanos = 0;
            int phase = 0;
            try {
                var landing = new InitialBandSolveReuse.Landing(start, end,
                        terrain.isRoutingWater(start.getX(), start.getZ()),
                        terrain.isRoutingWater(end.getX(), end.getZ()));
                if (!planarReady) {
                    planarResult = InitialBandSolveReuse.planar(landing,
                        () -> {
                            InitialBandSolveReuse.countSearch();
                            var found = searchWithHardBuildingObstacles(pathfinder, start, end, level, config, cache, terrain);
                            planarIncomplete = InitialBandSolveReuse.searchIncomplete();
                            return found;
                        },
                        RawPathSearch::capturePlanarFrontier);
                    planarReady = true;
                    planarFrontier = capturePlanarFrontier();
                } else if (planarFrontier != null) {
                    planarFrontier.run();
                }
                if (planarIncomplete) InitialBandSolveReuse.skipDraftCapture();
                PathResult result = planarResult;
                planarNanos = System.nanoTime() - started;
                phase = 2;
                TaskFailures.throwIfInterrupted();
                if (result == null || !result.success() || !result.hasRawPath())
                    return allowRecovery ? recoverAfterPlanarMiss() : null;
                long prepareStarted = System.nanoTime();
                phase = 1;
                if (routeProfile == null || allowRecovery
                        && !Double.isFinite(routeProfile.sketch().gradeDeficit())) prepareProfile(result.rawPath());
                if (allowRecovery && !readySurface() && SearchBudgetPolicy.hasRecoveryTime()) {
                    recoveryAttempted = true;
                    var rerouted = keepAllowedReplacement(config, result.rawPath(),
                            MountainSwitchbackPlanner.replaceIfSafer(result.rawPath(),
                                    start, end, terrain, config, true));
                    if (!rerouted.equals(result.rawPath())) prepareProfile(rerouted);
                }
                prepareNanos = System.nanoTime() - prepareStarted;
                phase = 2;
                if (!allowRecovery || readySurface()) {
                    RouteProfileTendency.set(connection, effectiveAutoTendency(tendency, routeProfile.needsTunnel()));
                    if (preparedDraft == null) {
                        preparedDraft = new Draft(exportSketch(routeProfile), routeProfile.sketch().gradeDeficit());
                    }
                    var deficit = DRAFT_DEFICIT.get();
                    if (deficit != null) deficit[0] = preparedDraft.deficit();
                    return preparedDraft.path();
                }
                if (!SearchBudgetPolicy.hasRecoveryTime()) {
                    RouteProfileTendency.set(connection, effectiveAutoTendency(tendency, routeProfile.needsTunnel()));
                    LOGGER.info("【粗规划恢复预算已用完，交接当前走廊供精修】 [ROAD-COARSE-HANDOFF] from={} to={} "
                                    + "entry={} exit={} reason=recovery_budget deficit={}",
                            connection.from(), connection.to(), start, end, routeProfile.sketch().gradeDeficit());
                    return routeChoices.publish(routeProfile, exportSketch(routeProfile));
                }
                // 保留能改善坡度并交给精修留局部缺口的搜索，只省去必须整线无碰撞的重复尝试。
                boolean blockedPin = structureProblem && blockedLanding();
                if (!blockedPin && mountain && config.coarseDetourDisk()) {
                    offerSlopeShelf(routeProfile, terrain, config, streams, step, planning.surfaceFillMaxBlocks(), routeChoices);
                }
                // 共用跨越走廊保留既定水段，独立路线仍可只重搜陆地山坡。
                var crossing = config.corridorAttract();
                sharedCrossing = crossing != null && !crossing.isEmpty();
                if (!selectSurfaceProfile()) {
                    // 有实际洞深提示时先比较穿山走廊，成功接坡即可省掉后面的整路多层搜索。
                    boolean earlyTunnel = config.coarseDetourDisk() && step >= 8 && routeProfile.needsTunnel();
                    if (!blockedPin && earlyTunnel) offerTunnelProfile();
                    if (routeProfile.sketch().gradeDeficit() > 0.0D || structureProblem) {
                        heightAwareStates = planning.heightAwareStateLimit();
                        if (!blockedPin) selectClimbProfile();
                        selectHeightAwareProfile();
                    }
                    if (!blockedPin && !earlyTunnel) offerTunnelProfile();
                }
                RouteProfileTendency.set(connection, effectiveAutoTendency(tendency, routeProfile.needsTunnel()));
                return routeChoices.publish(routeProfile, exportSketch(routeProfile));
            } finally {
                long total = System.nanoTime() - started;
                if (phase == 0) planarNanos = total;
                if (phase == 1) prepareNanos = Math.max(0, total - planarNanos);
                // 分开平面求解、粗剖面与可选恢复，复测直接据此定位耗时阶段。
                LOGGER.info("【村口粗候选分项耗时】 [ROAD-COARSE-CANDIDATE-TIMING] from={} to={} entry={} exit={} "
                                + "step={} phase={} planarUs={} prepareUs={} recoveryUs={} totalUs={}",
                        connection.from(), connection.to(), start, end, step, allowRecovery ? "recovery" : "preview", planarNanos / 1_000,
                        prepareNanos / 1_000, Math.max(0, total - planarNanos - prepareNanos) / 1_000, total / 1_000);
            }
        }

        boolean planarIncomplete() { return planarIncomplete; }

        boolean readySurface() {
            return routeProfile != null && !routeProfile.needsTunnel() && !structureProblem
                    && routeProfile.sketch().gradeDeficit() == 0.0D;
        }

        private void prepareProfile(List<BlockPos> route) {
            preparedDraft = null;
            // 粗地形分类和三维改线服务全部纵断面模式，求坡模式只决定后续高程算法。
            routeProfile = CoarseTerrainProfilePlanner.applyCoarseTerrainModes(route, terrain, config, streams);
            initialNodes = route.size();
            routeChoices = new CoarseRouteChoices(routeProfile);
            // 实时Streams河道参与道路分类，防止改道后的河流因原版生物群系未同步而被误判为隧道优先。
            var terrainCounts = RoadTerrainClassifier.classifyRoute(routeProfile.stations(), terrain, streams);
            mountain = terrainCounts.getOrDefault(RoadTerrainType.MOUNTAIN, 0) >= 3;
            planning = ConfigService.routeSettings().planning();
            profileMode = planning.terrainProfileMode();
            double mountainFraction = mountainFraction(terrainCounts);
            waterFraction = waterFraction(terrainCounts);
            // AUTO按本连接地形占比确定倾向，供精细求坡和桥深使用。显式倾向直接生效，结果属于该连接。
            tendency = resolveAutoTendency(
                    profileMode, mountainFraction, waterFraction,
                    planning.autoMountainThresholdFraction(),
                    planning.autoWaterThresholdFraction());
            tunnelFirst = profileMode == PlanningConfig.TerrainProfileMode.TUNNEL_FIRST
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
            initialDeficit = routeProfile.sketch().gradeDeficit();
            structureProblem = hasCoarseStructureConflict(routeProfile.stations());
        }

        private boolean selectSurfaceProfile() {
            CoarseProfile surfaceProfile = null;
            if (planning.coarseHeightAwareEnabled() && profileMode.prefersExistingSurface()
                    && (routeProfile.needsTunnel() || initialDeficit > 0.0D)
                    && !sharedCrossing) {
                surfaceProfile = findSurfaceProfile(routeProfile);
            }
            if (surfaceProfile != null) {
                routeProfile = surfaceProfile;
                routeChoices.offer(surfaceProfile);
                structureProblem = hasCoarseStructureConflict(routeProfile.stations());
                // 地表绕坡能减少隧道，未解的接坡与障碍继续和三维走廊比较。
                if (surfaceProfile.sketch().gradeDeficit() == 0.0D && !structureProblem) {
                    return true;
                }
            }
            return false;
        }

        private void selectClimbProfile() {
            double currentDeficit = routeProfile.sketch().gradeDeficit();
            var climb = config.coarseDetourDisk() && planning.coarseHeightAwareEnabled()
                    && !sharedCrossing
                    ? CoarseClimbSplice.findWindow(routeProfile) : null;
            if (climb != null) {
                var climbResult = findClimbProfile(climb, routeProfile, heightAwareStates);
                heightAwareStates = climbResult.remainingStates();
                var candidate = climbResult.profile();
                if (candidate != null) {
                    routeChoices.offer(candidate);
                    routeProfile = candidate;
                    currentDeficit = candidate.sketch().gradeDeficit();
                    structureProblem = false;
                    LOGGER.info("【粗规划缺坡段接坡已选中】 from={} to={} 原缺高={} 新缺高={}",
                            start, end, climb.witness().missingHeight(), currentDeficit);
                }
            } else if (config.coarseDetourDisk() && currentDeficit >= 12) {
                // 保留未进入三维搜索的证据，避免把跨越窗口拒绝误判成算力不足。
                LOGGER.info("【粗规划接坡窗口不可用】 [ROAD-CLIMB] from={} to={} missingY={} step={} result={}",
                        connection.from(), connection.to(), currentDeficit, step,
                        !planning.coarseHeightAwareEnabled() ? "height_search_disabled"
                                : sharedCrossing ? "shared_crossing"
                                : routeProfile.sketch().climb() == null ? "no_endpoint_witness" : "window_unavailable");
            }
        }

        private void selectHeightAwareProfile() {
            double currentDeficit = routeProfile.sketch().gradeDeficit();
            if (wantsHeightAware(
                    planning.coarseHeightAwareEnabled(),
                    currentDeficit > 0.0D || structureProblem, tunnelFirst && routeProfile.needsTunnel(), mountain)) {
                // 地表局部改线可以减小缺口，三维搜索仍需要原缺口对应的走廊宽度。
                List<BlockPos> heightAware = CoarseHeightAwarePlanner.find(
                        start, end, terrain, config, heightAwareStates,
                        initialDeficit);
                if (heightAware != null && heightAware.size() >= 2
                        && allowedByCorridor(config, heightAware)) {
                    var candidateProfile = CoarseTerrainProfilePlanner.applyHeightAwareModes(heightAware, terrain, config, streams);
                    heightAware = candidateProfile.stations();
                    // 直廊超过挖填或单跨爬升预算时优先采用可施工改线，再比较当前候选的偏好得分。
                    double candidateDeficit = candidateProfile.sketch().gradeDeficit();
                    boolean currentBuildable = currentDeficit == 0.0D;
                    boolean candidateBuildable = candidateDeficit == 0.0D;
                    boolean currentClear = !structureProblem;
                    boolean candidateClear = !hasCoarseStructureConflict(heightAware);
                    if (candidateClear) routeChoices.offer(candidateProfile);
                    // 直廊撞建筑而高程改线能避开时，采用改线以保持道路连续。
                    boolean preferSafer = (!currentBuildable && candidateBuildable)
                            || (!currentClear && candidateClear);
                    boolean preferSurface = preferSurfaceCorridor(profileMode, routeProfile.needsTunnel(),
                            candidateProfile.needsTunnel(), candidateBuildable, candidateClear);
                    // 先保留可接坡的线。都需精修时，优先保留限制缺口更小的一条。
                    boolean fewerConflicts = candidateDeficit < currentDeficit;
                    if ((!currentBuildable || candidateBuildable) && (preferSafer || preferSurface
                            || fewerConflicts || candidateDeficit == currentDeficit
                            && betterCoarseCandidate(heightAware, routeProfile.stations(), terrain))) {
                        LOGGER.info("【高度感知的粗规划绕行已接受】 " + "RoadWeaver accepted height-aware coarse reroute: originalNodes={} reroutedNodes={} forced={} step={}",
                                routeProfile.stations().size(), heightAware.size(), preferSafer, step);
                        routeProfile = candidateProfile;
                        structureProblem = !candidateClear;
                    }
                }
            }
        }

        private void offerTunnelProfile() {
            if (routeProfile.needsTunnel() && SearchBudgetPolicy.hasRecoveryTime()) {
                var hintedTerrain = new TunnelHintTerrainField(terrain, routeProfile.surface(), routeProfile.stations(), step);
                // 三维走廊本身带洞内标高，空提示再搜只会重复原求解并可能覆盖已选剖面。
                if (!hintedTerrain.hasHints()) return;
                // 隧道提示重搜沿用建筑硬障碍，避免为缩短走廊重新穿入已确认建筑。
                final PathResult hintedResult;
                try (StructureAvoidanceService.BuildingObstacleScope tunnelScope =
                             ObstacleJudge.withBuildingObstacleMode(
                                     StructureAvoidanceService.BuildingObstacleMode.HARD_BUILDINGS_AND_CLUSTERS)) {
                    hintedResult = pathfinder.findRawPath(
                            start, end, level, cache, hintedTerrain, config);
                }
                if (hintedResult.success() && hintedResult.hasRawPath()) {
                    List<BlockPos> rerouted = keepAllowedReplacement(config, hintedResult.rawPath(),
                            MountainSwitchbackPlanner.replaceIfSafer(
                                    hintedResult.rawPath(), start, end, hintedTerrain, config));
                    if (rerouted != null && rerouted.size() >= 2) {
                        var candidate = CoarseTerrainProfilePlanner.applyCoarseTerrainModes(rerouted, terrain, config, streams);
                        if (improvesCoarseGrade(routeProfile.sketch().gradeDeficit(),
                                    candidate.sketch().gradeDeficit())
                                && !hasCoarseStructureConflict(candidate.stations())) {
                            LOGGER.info("【考虑隧道的粗规划绕行已接受】 RoadWeaver coarse tunnel-aware reroute accepted: originalNodes={} reroutedNodes={} step={}",
                                    initialNodes, rerouted.size(), step);
                            routeProfile = candidate;
                            structureProblem = false;
                            routeChoices.offer(candidate);
                        }
                    }
                }
            }
        }

        /** 地表搜索只交回改善接坡或隧道占比的候选，接纳与交接由调用方完成。 */
        private CoarseProfile findSurfaceProfile(CoarseProfile profile) {
            double detour = ConfigService.routeSettings().terrainProfile().mountainDetourMultiplier();
            boolean wholeRoad = !profile.hasWater() && waterFraction == 0.0D;
            var surface = wholeRoad
                    ? CoarseSurfaceDetour.whole(CoarseHeightAwarePlanner.findSurface(level, start, end, terrain, config,
                            planning.heightAwareStateLimit(), new CoarseHeightAwarePlanner.SurfaceSearch(
                                    profile.stations(), detour, profile.sketch().gradeDeficit())))
                    : findLandDetour(level, profile, terrain, config,
                            streams, planning.heightAwareStateLimit(), detour);
            if (surface != null && (!wholeRoad || !streams.isAvailable() || surface.path().stream().noneMatch(
                    p -> streams.sample(p.getX(), p.getZ()).inChannel()))) {
                var surfaceProfile = CoarseTerrainProfilePlanner.applyCoarseTerrainModes(surface.path(), terrain, config, streams,
                        surface.from(), surface.to());
                double surfaceDeficit = surfaceProfile.sketch().gradeDeficit();
                if (Double.isFinite(surfaceDeficit) && (wholeRoad
                        ? improvesCoarseGrade(profile.sketch().gradeDeficit(), surfaceDeficit)
                                && (!surfaceProfile.needsTunnel()
                                || surfaceProfile.sketch().stationCounts()[CoarseRouteSketch.TUNNEL]
                                   < profile.sketch().stationCounts()[CoarseRouteSketch.TUNNEL])
                        : surface.improves(profile, surfaceProfile))) {
                    LOGGER.info("【粗规划找到地表绕坡候选】 originalNodes={} surfaceNodes={} step={} wholeRoad={} slopeDeficit={}",
                            profile.stations().size(), surface.path().size(), step, wholeRoad, surfaceDeficit);
                    return surfaceProfile;
                }
            }
            return null;
        }

        private record ClimbResult(CoarseProfile profile, int remainingStates) {}

        /** 局部接坡复查整线几何，搜索消耗从整路三维状态预算中扣除。 */
        private ClimbResult findClimbProfile(CoarseClimbSplice.Window climb, CoarseProfile base, int stateBudget) {
            // 从原三维预算划出一部分给缺坡段，避免拓宽圆后又为每条路追加整轮搜索。
            long climbStarted = System.nanoTime();
            int climbStates = stateBudget / 3;
            double baseDeficit = base.sketch().gradeDeficit();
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
                                approach, ObstacleJudge.planningRoadRadius() * 2, CoarseHeightAwarePlanner.foldClearance());
                        boolean inCorridor = detour != null && allowedByCorridor(config, detour);
                        var candidate = inCorridor ? CoarseTerrainProfilePlanner.applyHeightAwareModes(detour, climbTerrain, config, streams) : null;
                        double deficit = candidate == null ? Double.NaN : candidate.sketch().gradeDeficit();
                        String decision = wet ? "new_crossing" : detour == null ? "splice_overlap_or_endpoint"
                                : !inCorridor ? "outside_corridor" : !improvesCoarseGrade(baseDeficit, deficit)
                                ? "grade_not_improved" : hasCoarseStructureConflict(candidate.stations())
                                ? "structure_conflict" : "selected";
                        LOGGER.info("【粗规划接坡候选验收】 [ROAD-CLIMB-CANDIDATE] from={} to={} candidateMissingY={} result={}",
                                connection.from(), connection.to(), deficit, decision);
                        if (!"selected".equals(decision)) return false;
                        selected[0] = candidate;
                        return true;
                    });
            var candidate = selected[0];
            LOGGER.info("【粗规划接坡候选诊断】 [ROAD-CLIMB] from={} to={} low={} high={} missingY={} expanded={} limit={} candidates={} candidateMissingY={} result={} elapsedMs={} entrySamples={} addedStates={} missingEdges={}",
                    connection.from(), connection.to(), climb.low(), climb.high(), climb.witness().missingHeight(),
                    search.expanded(), climbStates + search.addedStates(), search.candidates(), candidate == null ? Double.NaN : candidate.sketch().gradeDeficit(),
                    search.outcome(), (System.nanoTime() - climbStarted) / 1_000_000L, landing.sampled(),
                    search.addedStates(), search.missingEdges());
            // 接坡预留额度独立计算，整路搜索只分摊首段实际用掉的状态。
            return new ClimbResult(candidate, stateBudget - Math.min(climbStates, search.expanded()));
        }

        private List<BlockPos> recoverAfterPlanarMiss() {
            if (config.obstacleGridRetry()) return null;
            var planning = ConfigService.routeSettings().planning();
            if (!planning.coarseHeightAwareEnabled()) return null;
            // 共桥重搜的结果会压到指定甲板，独立找到的三维走廊没有兑现这个条件。
            var sharedCrossing = config.corridorAttract();
            if (sharedCrossing != null && !sharedCrossing.isEmpty()) return null;
            if (blockedLanding()) return null;
            recoveryAttempted = true;
            var path = CoarseHeightAwarePlanner.findAfterPlanarMiss(level, start, end, terrain, config, planning.heightAwareStateLimit());
            if (path == null || path.size() < 2 || !allowedByCorridor(config, path)) return null;
            var profile = CoarseTerrainProfilePlanner.applyHeightAwareModes(path, terrain, config, streams);
            if (profile.sketch().gradeDeficit() != 0.0D
                    || !CoarseHeightAwarePlanner.clearsBuildings(profile.sketch().seedCrossings(profile.stations()))) {
                return null;
            }
            var counts = RoadTerrainClassifier.classifyRoute(profile.stations(), terrain, streams);
            var tendency = resolveAutoTendency(planning.terrainProfileMode(), mountainFraction(counts), waterFraction(counts),
                    planning.autoMountainThresholdFraction(), planning.autoWaterThresholdFraction());
            RouteProfileTendency.set(connection, effectiveAutoTendency(tendency, profile.needsTunnel()));
            LOGGER.info("【平面寻路无解后找到可接坡的三维走廊】 start={} end={} step={} stations={}", start, end, step, path.size());
            return exportSketch(profile);
        }
    }

    /** 山腰挖填按铺面半宽取列。建筑避让另有净距，精采再确认岩顶和施工断面。 */
    private static void offerSlopeShelf(CoarseProfile profile, PathTerrainField terrain,
            PathfindingCostConfig config, StreamsReflowingCompat.SamplingSession streams,
            int step, int fillLimit, CoarseRouteChoices choices) {
        var shelf = CoarseSlopeShelf.shift(profile, (x, z) ->
                terrain.contains(x, z) && !terrain.isRoutingWater(x, z) ? terrain.height(x, z) : Integer.MIN_VALUE,
                step, ConfigService.routeSettings().roadAppearance().roadWidth() / 2, fillLimit);
        if (shelf != null && allowedByCorridor(config, shelf)) {
            var candidate = CoarseTerrainProfilePlanner.applyHeightAwareModes(shelf, terrain, config, streams);
            if (!hasCoarseStructureConflict(candidate.stations())) {
                choices.offer(candidate);
            }
        }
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

    static boolean allowedByCorridor(PathfindingCostConfig config, List<BlockPos> candidate) {
        var ban = config.corridorBan();
        return ban == null || ban.isEmpty() || !ban.intersectsPath(candidate);
    }

    /** 只有AUTO按山水占比选倾向；两项都高时取较大者，显式模式不被自动覆盖。 */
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
                                                 PathTerrainField terrain) {
        if (candidate == null || candidate.size() < 2 || current == null || current.size() < 2) {
            return false;
        }
        return coarseCandidateScore(candidate, terrain)
                < coarseCandidateScore(current, terrain) - 1.0D;
    }

    private static double coarseCandidateScore(List<BlockPos> path,
                                               PathTerrainField terrain) {
        if (path == null || path.size() < 2) return Double.POSITIVE_INFINITY;
        double length = 0.0D;
        double maxGrade = 0.0D;
        int conflicts = 0;
        var edges = coarseEdgeChecks();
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
            if (edges.intersects(previous, current)) conflicts++;
        }
        return length + maxGrade * 900.0D + conflicts * 25_000.0D;
    }

    /** 先绕开建筑硬障碍，无解后在外层障碍模式下重搜一次，保留真实软势代价。 */
    static PathResult searchWithHardBuildingObstacles(Pathfinder pathfinder,
                                                     BlockPos start,
                                                     BlockPos end,
                                                     ServerLevel level,
                                                     PathfindingCostConfig config,
                                                     TerrainSamplingCache cache,
                                                     PathTerrainField terrain) {
        long started = System.nanoTime();
        var search = BandPathfinder.prepareRawSearch(pathfinder, start, end, level, cache, terrain, config);
        PathResult hard;
        try (StructureAvoidanceService.BuildingObstacleScope ignored =
                     ObstacleJudge.withBuildingObstacleMode(
                             StructureAvoidanceService.BuildingObstacleMode.HARD_BUILDINGS_AND_CLUSTERS)) {
            hard = search.findRawPath();
        }
        TaskFailures.throwIfInterrupted();
        long afterHard = System.nanoTime();
        boolean retry = hard == null || !hard.success() || !hard.hasRawPath();
        var result = retry ? search.findRawPath() : hard;
        String action = retry ? "RoadWeaver relaxed building hard obstacles after no-route" : "RoadWeaver hard obstacles";
        LOGGER.info("【粗选建筑避让分项】 [ROAD-PLANAR-AVOIDANCE] {} step={} start={} end={} hardUs={} retry={} relaxedUs={} reachable={}",
                action, config.effectivePathGridStep(), start, end, (afterHard - started) / 1_000L, retry,
                retry ? (System.nanoTime() - afterHard) / 1_000L : 0L,
                result != null && result.success() && result.hasRawPath());
        return result;
    }

    /** 检查粗路径是否进入已确认结构的禁行范围。 */
    static boolean hasCoarseStructureConflict(List<BlockPos> path) {
        if (path == null || path.size() < 2) return false;
        var edges = coarseEdgeChecks();
        for (int i = 1; i < path.size(); i++) {
            BlockPos previous = path.get(i - 1);
            BlockPos current = path.get(i);
            if (previous == null || current == null) continue;
            if (edges.intersects(previous, current)) return true;
        }
        return false;
    }

    private static PathfindingHelper.PlanningEdges coarseEdgeChecks() {
        int radius = ObstacleJudge.planningRoadRadius();
        return new PathfindingHelper.PlanningEdges(pos -> StructureAvoidanceService.shouldAvoidPlanning(pos, radius));
    }

    static CoarseSurfaceDetour findLandDetour(ServerLevel level, CoarseProfile profile, PathTerrainField terrain,
            PathfindingCostConfig config, StreamsReflowingCompat.SamplingSession streams, int stateLimit, double detour) {
        // 编排层提供正式水体和寻路查询；窗口选择及拼接本身不依赖世界。
        boolean rivers = streams != null && streams.isAvailable();
        return CoarseSurfaceDetour.landSection(profile, terrain::isRoutingWater,
                (x, z) -> !terrain.contains(x, z) || terrain.isRoutingWater(x, z)
                        || (rivers && (streams.sample(x, z).inChannel() || streams.sampleLake(x, z).present())),
                slice -> CoarseHeightAwarePlanner.findSurface(level, slice.getFirst(), slice.getLast(),
                        terrain, config, stateLimit, new CoarseHeightAwarePlanner.SurfaceSearch(
                                slice, detour, profile.sketch().gradeDeficit())));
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
