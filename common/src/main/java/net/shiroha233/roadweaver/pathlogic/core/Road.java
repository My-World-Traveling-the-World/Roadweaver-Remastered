/* 文件职责：编排单路路径、精采、求坡、跨度与施工修复，协调路口合并、发布落盘及失败重试。 */
package net.shiroha233.roadweaver.pathlogic.core;

import net.shiroha233.roadweaver.runtime.ConnectionRecoveryBudget;
import net.shiroha233.roadweaver.pathlogic.metrics.RoadBuildEvidence;
import net.shiroha233.roadweaver.pathlogic.metrics.RoadQualityMetrics;
import net.shiroha233.roadweaver.pathlogic.structures.ProtectedGapEvaluator;

import java.util.*;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.PathFeatureConfig;
import net.shiroha233.roadweaver.config.PresetService;
import net.shiroha233.roadweaver.config.sub.PlanningConfig;
import net.shiroha233.roadweaver.config.sub.RoadGenerationConfig;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.generation.ConnectionDeletionService;
import net.shiroha233.roadweaver.generation.DetailedRoadGenerationStats;
import net.shiroha233.roadweaver.generation.InitialGenManager;
import net.shiroha233.roadweaver.runtime.progress.SamplingTelemetry;
import net.shiroha233.roadweaver.pathfinding.PathSpanExtractor;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.RoadTerrainCapture;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver.PavementMode;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver;
import net.shiroha233.roadweaver.pathlogic.grade.SurfaceGradeLimits;
import net.shiroha233.roadweaver.pathlogic.junction.RuntimeRoadJunction;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathFinalizeOps;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator.PathCalculationResult;
import net.shiroha233.roadweaver.pathlogic.bridge.OriginalColumnReadScope;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator;
import net.shiroha233.roadweaver.pathlogic.profile.ModeDpBridge;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileSolverMode;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import net.shiroha233.roadweaver.pathlogic.structures.StructureRoadOffsetService;
import net.shiroha233.roadweaver.pathlogic.structures.VillagePathConnector;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadStructureValidator;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadWaterValidator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadPlanConsistencyService;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import net.shiroha233.roadweaver.planning.RoadPlanningService;
import net.shiroha233.roadweaver.planning.RouteProfileTendency;
import net.shiroha233.roadweaver.planning.path.PlannedPathCache;
import net.shiroha233.roadweaver.planning.terrain.ProfileSurfaceRepair;
import net.shiroha233.roadweaver.planning.terrain.TerrainSamplingSessions;
import net.shiroha233.roadweaver.runtime.RoadLifecycle;
import net.shiroha233.roadweaver.util.RoadFlowDiagnostics;
import net.shiroha233.roadweaver.util.RouteFailureScope;
import net.shiroha233.roadweaver.util.TaskFailures;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 道路生成器
 */
public final class Road {

    static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    final ServerLevel level;
    final StructureConnection connection;
    final RoadGenerationConfig genConfig;

    private final java.util.function.UnaryOperator<RoadData> buildIntent;
    final boolean automatic;
    private final List<BlockPos> submittedPath;
    private final PathSpanExtractor.ReuseCache spanExtractionCache = new PathSpanExtractor.ReuseCache();

    public Road(ServerLevel level, StructureConnection connection,
                PathFeatureConfig featureConfig, RoadGenerationConfig genConfig) {
        this(level, connection, featureConfig, genConfig, null);
    }

    /** 施工入口交付玩家意图；几何层不依赖编辑器，自动道路使用原结果。 */
    public Road(ServerLevel level, StructureConnection connection, PathFeatureConfig featureConfig,
                RoadGenerationConfig genConfig, java.util.function.UnaryOperator<RoadData> buildIntent) {
        this(level, connection, featureConfig, genConfig, buildIntent, null);
    }

    public Road(ServerLevel level, StructureConnection connection, PathFeatureConfig featureConfig,
                RoadGenerationConfig genConfig, java.util.function.UnaryOperator<RoadData> buildIntent,
                List<BlockPos> submittedPath) {
        this.submittedPath = submittedPath == null ? null : List.copyOf(submittedPath);
        this.automatic = buildIntent == null;
        this.buildIntent = automatic ? java.util.function.UnaryOperator.identity() : buildIntent;
        this.level = level;
        this.connection = connection;
        this.genConfig = genConfig;
    }

    public RoadData generateRoad() {
        return generateRoad(true);
    }

    public RoadData generateRoad(boolean persistImmediately) {
        return generateRoad(persistImmediately, road -> true);
    }

    /** 端点改接以最终几何核对原请求。拒绝的候选继续尝试其它走廊，不进入分片和施工队列。 */
    public RoadData generateRoad(boolean persistImmediately, java.util.function.Predicate<RoadData> accept) {
        boolean trace = RoadFlowDiagnostics.enabled();
        String scope = trace ? connection.from() + "->" + connection.to() : "";
        long startedAt = trace ? System.nanoTime() : 0L;
        String outcome = "no_candidate";
        if (trace) {
            RoadFlowDiagnostics.log("route.begin", scope,
                    "automatic=" + automatic + " persist=" + persistImmediately
                            + " submittedPath=" + (submittedPath != null)
                            + " width=" + genConfig.effectiveRoadWidth(0));
        }
        try (var settings = ConfigService.useRouteWidth(genConfig.effectiveRoadWidth(0));
             var capture = RoadTerrainCapture.begin(
                     level, connection.from(), connection.to(), genConfig.effectiveRoadWidth(0),
                     () -> ConfigService.coarseReplayInputs(genConfig.pathfinding()));
             var recovery = ConnectionRecoveryBudget.begin()) {
            RoadData result = generateRoadAttempt(persistImmediately, accept);
            outcome = result == null ? "no_candidate" : "accepted";
            return result;
        } catch (ProfileConflict.Rejected failure) {
            var conflict = failure.conflict();
            outcome = "profile_rejected:" + conflict.reason();
            if (trace) {
                RoadFlowDiagnostics.log("route.profile_rejected", scope,
                        "reason=" + conflict.reason() + " station=" + conflict.station()
                                + " limiting_station=" + conflict.limitingStation()
                                + " required_y=" + conflict.requiredMinY()
                                + " reachable_y=" + conflict.reachableMaxY());
            }
            throw failure;
        } catch (RuntimeException | Error failure) {
            outcome = "exception:" + failure.getClass().getSimpleName();
            throw failure;
        } finally {
            if (trace) {
                RoadFlowDiagnostics.log("route.end", scope,
                        "outcome=" + outcome + " duration_us=" + (System.nanoTime() - startedAt) / 1_000L);
            }
        }
    }

    private RoadData generateRoadAttempt(
            boolean persistImmediately, java.util.function.Predicate<RoadData> accept) {
        if (ConnectionDeletionService.shouldAbort(level, connection)) return null;
        // 运行期禁令必须重搜，缓存草图无法兑现本轮新增的结构避让。
        long lookupStarted = System.nanoTime();
        var corridorBan = genConfig.pathfinding().corridorBan();
        var primary = submittedPath != null ? submittedPath
                : corridorBan != null && !corridorBan.isEmpty() ? null
                : PlannedPathCache.find(level, connection, TerrainSamplingSessions.forLevel(level).effectiveMode(),
                        genConfig.pathfinding()).orElse(null);
        DetailedRoadGenerationStats.recordPlannedPathLookup(System.nanoTime() - lookupStarted);
        if (RoadFlowDiagnostics.enabled()) {
            RoadFlowDiagnostics.log("path.cache_lookup", connection.from() + "->" + connection.to(),
                    "result=" + (primary == null ? "miss" : "hit")
                            + " duration_us=" + (System.nanoTime() - lookupStarted) / 1_000L
                            + " corridor_ban=" + (corridorBan != null && !corridorBan.isEmpty()));
        }
        if (!genConfig.allowArtificial() && !genConfig.allowNatural()) return null;
        long candidateStarted = System.nanoTime();
        if (primary == null) {
            var pathConfig = genConfig.pathfinding().snapshot();
            pathConfig.sanitize();
            primary = PathMetricsOps.planDirectPath(level, connection, pathConfig);
            if (RoadFlowDiagnostics.enabled()) {
                RoadFlowDiagnostics.log("path.search", connection.from() + "->" + connection.to(),
                        "result=" + (primary == null ? "no_path" : "found")
                                + " stations=" + (primary == null ? 0 : primary.size())
                                + " duration_us=" + (System.nanoTime() - candidateStarted) / 1_000L
                                + " grid_step=" + pathConfig.effectivePathGridStep());
            }
            if (primary == null || ConnectionDeletionService.shouldAbort(level, connection)) {
                DetailedRoadGenerationStats.recordRoad(System.nanoTime() - candidateStarted, false);
                return null;
            }
        } else {
            if (RoadFlowDiagnostics.enabled()) {
                RoadFlowDiagnostics.log("path.search", connection.from() + "->" + connection.to(),
                        "result=cache_reused stations=" + primary.size());
            }
        }
        List<BlockPos> preferred = primary;
        if (automatic && submittedPath == null) {
            try (var ignored = StructureAvoidanceService.activatePlanningSnapshot(level, connection)) {
                preferred = AutomaticRouteLoops.shorten(primary, genConfig.effectiveRoadWidth(0), level, corridorBan);
            } catch (RuntimeException failure) {
                TaskFailures.rethrowIfCancelledOrFatal(failure);
                LOGGER.warn("【回环接缝预检失败，沿用原始路线】 connection={}->{}", connection.from(), connection.to(), failure);
            }
        }
        var choices = candidates(primary, preferred);
        RoadTerrainCapture.recordChoices(choices);
        return tryRoadCandidates(choices, preferred, persistImmediately, candidateStarted, accept);
    }

    /** 每个备选独立记录停止原因，只有全部备选都有确定冲突时才提交剖面拒绝。 */
    private RoadData tryRoadCandidates(List<List<BlockPos>> choices, List<BlockPos> preferred,
            boolean persistImmediately, long candidateStarted, java.util.function.Predicate<RoadData> accept) {
        String route = connection.from() + "->" + connection.to();
        boolean trace = RoadFlowDiagnostics.enabled();
        if (trace) RoadFlowDiagnostics.log("route.candidates", route,
                "count=" + choices.size() + " preferred_stations=" + preferred.size());
        var failures = new RoadCandidateFailures();
        int candidateIndex = 0;
        for (var choice : choices) {
            candidateIndex++;
            if (ConnectionDeletionService.shouldAbort(level, connection)) return null;
            if (trace) {
                RoadFlowDiagnostics.log("candidate.begin", route,
                        "index=" + candidateIndex + " total=" + choices.size()
                                + " source=" + (choice == preferred ? "preferred" : "retained_alternative")
                                + " stations=" + choice.size());
            }
            long started = choice == preferred ? candidateStarted : System.nanoTime();
            try (var scope = RouteFailureScope.open()) {
                ProfileConflict.Rejected rejected = null;
                try {
                    if (choice != preferred) PathFinalizeOps.refreshPlanningSnapshot(level, connection, choice);
                    RoadData result = generateRoadCandidate(persistImmediately, choice, started, accept);
                    if (result != null) {
                        if (trace) RoadFlowDiagnostics.log("candidate.end", route,
                                "index=" + candidateIndex + " outcome=accepted"
                                        + " duration_us=" + (System.nanoTime() - started) / 1_000L);
                        return result;
                    }
                } catch (ProfileConflict.Rejected failure) {
                    rejected = failure;
                } catch (RuntimeException failure) {
                    var reason = RouteFailureScope.classify(failure);
                    if (reason != RouteFailureScope.Reason.MISSING_INPUT
                            && reason != RouteFailureScope.Reason.DEADLINE) throw failure;
                    RouteFailureScope.note(reason);
                    LOGGER.warn("【道路备选暂未完成，继续检查剩余入口】 connection={} candidate={} reason={}",
                            route, candidateIndex, reason, failure);
                }
                var conflict = rejected == null ? null : rejected.conflict();
                var reason = RouteFailureScope.reason(conflict);
                failures.record(reason, rejected);
                if (trace) RoadFlowDiagnostics.log("candidate.end", route,
                        "index=" + candidateIndex + " outcome=" + (rejected == null ? "no_result" : "profile_rejected")
                                + " reason=" + reason + " conflict=" + conflict
                                + " duration_us=" + (System.nanoTime() - started) / 1_000L);
            }
        }
        failures.finish();
        return null;
    }

    /** 短接未能定稿时优先恢复原稿，再按原顺序尝试它携带的粗搜备选。 */
    static List<List<BlockPos>> candidates(List<BlockPos> primary, List<BlockPos> preferred) {
        var choices = new ArrayList<List<BlockPos>>();
        if (preferred != primary) choices.add(preferred);
        choices.add(primary);
        choices.addAll(PlannedPathCache.planningAlternatives(primary));
        return choices;
    }

    private RoadData generateRoadCandidate(boolean persistImmediately, List<BlockPos> planned,
            long roadStartedAt, java.util.function.Predicate<RoadData> accept) {
        var junction = new RuntimeRoadJunction();
        try {
            RoadData result = ProfileCandidateScope.inRoadCandidate(() ->
                    tryGenerateRoadCandidate(persistImmediately, planned, roadStartedAt, junction, accept));
            if (result != null || !junction.changed()) return result;
        } catch (RuntimeException failure) {
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            if (!junction.changed()) throw failure;
            LOGGER.warn("【运行期合并定稿失败，恢复独立原路】 connection={}->{}", connection.from(), connection.to(), failure);
        }
        if (!RoadLifecycle.allowsWrites() || ConnectionDeletionService.shouldAbort(level, connection)) return null;
        PathFinalizeOps.refreshPlanningSnapshot(level, connection, planned);
        return ProfileCandidateScope.inRoadCandidate(() ->
                tryGenerateRoadCandidate(persistImmediately, planned, System.nanoTime(), null, accept));
    }

    /** 同一对端点的所有备选共用选材规则，求坡前就能确定允许的半砖过渡。 */
    private RoadData profileTemplate(long ownerA, long ownerB) {
        var random = RandomSource.create(RoadCrossingOps.deterministicRoadSeed(level.getSeed(), ownerA, ownerB));
        int width = genConfig.effectiveRoadWidth(0);
        boolean artificial = genConfig.allowArtificial() && (!genConfig.allowNatural() || random.nextBoolean());
        if (!artificial) {
            return new RoadData(width, 1, List.of(), List.of(), List.of(), List.of(), List.of(), ownerA, ownerB);
        }
        var preset = PresetService.choosePreset(random, PresetService.RoadType.ARTIFICIAL);
        return new RoadData(width, 0, PresetService.toBlockStatesFromIds(preset.materials()),
                PresetService.toBlockStatesFromIds(preset.slabMaterials()), List.of(), List.of(), List.of(), ownerA, ownerB);
    }

    private RoadData tryGenerateRoadCandidate(boolean persistImmediately,
            List<BlockPos> planned, long roadStartedAt, RuntimeRoadJunction junction,
            java.util.function.Predicate<RoadData> accept) {
        boolean legacyProfile = ProfileSolverMode.fromProperty() == ProfileSolverMode.LEGACY;
        // 每次候选生成先清除线程内的跨度暂存，避免消费上一候选的求解结果。
        ModeDpBridge.clearStash();
        DetailedRoadGenerationStats.beginRouteTiming(connection.from() + "->" + connection.to());
        boolean completed = false;
        BlockPos rawStart = connection.from();
        BlockPos rawEnd = connection.to();
        long ownerA2d = PlanningUtils.pos2dKey(rawStart);
        long ownerB2d = PlanningUtils.pos2dKey(rawEnd);
        TerrainSamplingCache cache = new TerrainSamplingCache();
        PathTerrainField terrain = null;
        RoadData publishedRoad = null;
        RoadCandidateFinish finish = new RoadCandidateFinish();
        String stage = "profile_template";
        try (var columns = OriginalColumnReadScope.open(level, TerrainSamplingSessions.forLevel(level).columnBatch())) {
            var profileTemplate = profileTemplate(ownerA2d, ownerB2d);
            int width = profileTemplate.width();
            var pavementMode = SegmentPaver.pavementMode(profileTemplate);
            long stageStartedAt = System.nanoTime();
            stage = "geometry";
            PathCalculationResult pathResult;
            try (var geometry = ConnectionRecoveryBudget.geometry()) {
                pathResult = PathFinalizeOps.calculateFromPlannedPath(
                        planned, width, level, cache, genConfig, connection);
            }
            // 取消、裁短和空候选也由本次生成负责释放地形。
            terrain = pathResult.terrain();
            List<RoadSegmentPlacement> rawSegments = pathResult.segments();
            if (RoadFlowDiagnostics.enabled()) {
                RoadFlowDiagnostics.log("candidate.stage", rawStart + "->" + rawEnd,
                        "stage=geometry outcome=" + (rawSegments == null || rawSegments.size() < 2 ? "empty" : "ready")
                                + " stations=" + (rawSegments == null ? 0 : rawSegments.size())
                                + " width=" + width + " duration_us=" + (System.nanoTime() - stageStartedAt) / 1_000L);
            }
            if (ConnectionDeletionService.shouldAbort(level, connection)) return finish.reject("cancelled_after_geometry");
            if (rawSegments == null || rawSegments.size() < 2) return finish.reject("empty_geometry");

            stageStartedAt = System.nanoTime();
            stage = "unit_station_normalization";
            boolean fixedEnd = automatic && TargetYComputation.plannedJunctionEnd(level, connection) != null;
            List<RoadSegmentPlacement> segments = automatic ? StructureRoadOffsetService.trimPathNearStructure(
                    level, rawSegments, rawStart, rawEnd, fixedEnd,
                    StructureAvoidanceService.requirePlanningSnapshot(level, connection)) : rawSegments;
            if (ConnectionDeletionService.shouldAbort(level, connection)) return finish.reject("cancelled_after_normalization");
            if (segments == null) return finish.reject("trim_removed_all_stations");
            var unitSegments = RoadUnitStations.normalize(segments, width);
            if (unitSegments != segments) {
                LOGGER.info("【正式求坡前补齐单位施工站】 [ROAD-PROFILE-UNIT] stage=initial originalStations={} unitStations={} inserted={}",
                        segments.size(), unitSegments.size(), unitSegments.size() - segments.size());
                segments = unitSegments;
            }
            // 稀疏控制点不足五个时，补齐后的实际施工站仍可能足够。
            if (segments.size() < RoadConstants.MIN_ROAD_STATIONS) return finish.reject("too_few_stations");
            if (RoadFlowDiagnostics.enabled()) {
                RoadFlowDiagnostics.log("candidate.stage", rawStart + "->" + rawEnd,
                        "stage=unit_station_normalization outcome=ready stations=" + segments.size()
                                + " duration_us=" + (System.nanoTime() - stageStartedAt) / 1_000L);
            }
            StreamsReflowingCompat.SamplingSession streams = StreamsReflowingCompat.openSession(level);
            if (ConnectionDeletionService.shouldAbort(level, connection)) return finish.reject("cancelled_before_profile");
            // 开局发布道路任务前已等河流预热完毕，单路工人不能重复占用道路队列预热。
            if (InitialGenManager.isActive()) {
                SamplingTelemetry.advanceCurrentRoadTask(420, "road_span_extraction");
            }
            stageStartedAt = System.nanoTime();
            stage = "profile_and_span_extraction";
            var preparation = prepareInitialRoadProfile(
                    segments, cache, terrain, streams, pavementMode, profileTemplate, legacyProfile);
            if (preparation == null) return finish.reject("cancelled_after_profile");
            segments = preparation.segments();
            var spans = RoadSpanProfileOps.applySpanWriteback(preparation.spans(), ownerA2d, ownerB2d, "main");
            if (RoadFlowDiagnostics.enabled()) {
                RoadFlowDiagnostics.log("candidate.stage", rawStart + "->" + rawEnd,
                        "stage=profile_and_span_extraction outcome=ready stations=" + segments.size()
                                + " spans=" + spans.size() + " target_heights=" + preparation.heights().size()
                                + " duration_us=" + (System.nanoTime() - stageStartedAt) / 1_000L);
            }
            long planningRepairStartedAt = System.nanoTime();
            stage = "construction_profile_repair";
            RoadData rd = new RoadData(width, profileTemplate.roadType(), profileTemplate.materials(),
                    profileTemplate.slabMaterials(), segments, spans, preparation.heights(), ownerA2d, ownerB2d);
            rd = prepareRoadForStructureFinalization(
                    rd, persistImmediately, junction, cache, terrain, streams, legacyProfile, planningRepairStartedAt);
            if (RoadFlowDiagnostics.enabled()) {
                RoadFlowDiagnostics.log("candidate.stage", rawStart + "->" + rawEnd,
                        "stage=construction_profile_repair outcome=" + (rd == null ? "rejected" : "ready")
                                + " duration_us=" + (System.nanoTime() - planningRepairStartedAt) / 1_000L);
            }
            if (rd == null) return finish.reject("construction_profile_rejected");
            // 只在撞到真实保护体积后尝试局部绕行，继续使用已采的地形。
            stageStartedAt = System.nanoTime();
            stage = "structure_and_footprint_finalization";
            rd = RoadStructureFinalizer.finish(this, rd, cache, terrain, streams, buildIntent);
            if (RoadFlowDiagnostics.enabled()) {
                RoadFlowDiagnostics.log("candidate.stage", rawStart + "->" + rawEnd,
                        "stage=structure_and_footprint_finalization outcome=" + (rd == null ? "rejected" : "ready")
                                + " duration_us=" + (System.nanoTime() - stageStartedAt) / 1_000L);
            }
            if (rd == null) return finish.reject("structure_or_footprint_rejected");
            // 局部拉直只比较备选，失败会交回原路，旧版调坡同样可以使用。
            stageStartedAt = System.nanoTime();
            stage = "automatic_route_smoothing";
            if (automatic) rd = improveAutomaticRoute(rd, cache, streams);
            if (RoadFlowDiagnostics.enabled()) {
                RoadFlowDiagnostics.log("candidate.stage", rawStart + "->" + rawEnd,
                        "stage=automatic_route_smoothing outcome=ready"
                                + " duration_us=" + (System.nanoTime() - stageStartedAt) / 1_000L);
            }
            // 流体、结构和洞口修复可能改动首稿，最终返回与发布前再验完整路幅的三维争用。
            RoadData beforeFinalFootprint = rd;
            stageStartedAt = System.nanoTime();
            stage = "final_footprint_repair";
            rd = repairPostprocessedFootprint(rd, cache, terrain, streams);
            if (rd != beforeFinalFootprint) {
                // 旁路会重抽跨度，给新增水列一次补桥涵的机会，再复核实际交付的路幅。
                rd = ProtectedGapEvaluator.retainWallBiomeGaps(rd);
                rd = RoadWaterFinalizer.finish(this, rd, cache, terrain, streams, automatic, buildIntent);
                rd = ProtectedGapEvaluator.retainWallBiomeGaps(rd);
                if (rd == null) return finish.reject("postprocessed_footprint_rejected");
                boolean valid = RoadDataValidator.validateForPublication(rd).valid();
                if (valid && !FinalRoadStructureValidator.validate(level, connection, rd, cache, streams).safe()) {
                    var recovered = RoadStructureFinalizer.recoverGaps(level, connection, rd, cache, streams);
                    valid = recovered != null && RoadDataValidator.validateForPublication(recovered).valid();
                    if (valid) rd = recovered;
                }
                if (!valid) {
                    LOGGER.warn("【末尾路幅旁路未通过发布前复验】 [ROAD-PROFILE-FOOTPRINT] phase=final-recheck result=rejected connection={}->{}",
                            rawStart, rawEnd);
                    RoadPlanningService.rebindGeneratedRouteForRetry(level, connection, rd, localRetryStep());
                    return finish.reject("postprocessed_footprint_recheck_rejected");
                }
            }
            if (RoadFlowDiagnostics.enabled()) {
                RoadFlowDiagnostics.log("candidate.stage", rawStart + "->" + rawEnd,
                        "stage=final_footprint_repair outcome=ready changed=" + (rd != beforeFinalFootprint)
                                + " duration_us=" + (System.nanoTime() - stageStartedAt) / 1_000L);
            }
            RoadProfileRecovery.requireFinalFootprint(rd, ProfileFailureFiles.footprintSink(this, rd));
            // 自动路线在定稿时才比较海底方案，避免之后的桥隧重分类擦掉选中的洞身。
            stageStartedAt = System.nanoTime();
            stage = "span_role_finalization";
            if (persistImmediately) {
                // 只有自动道路按配置调整半砖平台，手绘路线仍以玩家的目标标高为准。
                rd = RoadPlanConsistencyService.finalizeTunnelRoles(level, rd, cache, streams,
                        automatic ? candidate -> FinalRoadStructureValidator.validate(level, connection, candidate, cache, streams).safe()
                                && RoadDataValidator.findFootprintClash(candidate, List.of(), i -> false) == null
                                : null, genConfig.slopeLimitEnabled() ? genConfig.maxSlopeStepPerTwoSegments() : -1);
            }
            if (RoadFlowDiagnostics.enabled()) {
                RoadFlowDiagnostics.log("candidate.stage", rawStart + "->" + rawEnd,
                        "stage=span_role_finalization outcome=ready stations=" + rd.roadSegmentList().size()
                                + " spans=" + rd.spans().size()
                                + " duration_us=" + (System.nanoTime() - stageStartedAt) / 1_000L);
            }
            RoadData rolesPreparedFor = rd;
            stageStartedAt = System.nanoTime();
            stage = "village_connection";
            if (automatic) {
                var sampler = cache.getAccurateSampler(level);
                rd = VillagePathConnector.connect(rd, connection, fixedEnd,
                        StructureAvoidanceService.requirePlanningSnapshot(level, connection), (x, z) -> {
                            // 已采列直接复用，村口新增列按当前生成器补采。
                            var sample = sampler.cachedSample(x, z);
                            return sample == null ? sampler.constructionSurface(x, z) : sampler.surfaceHeight(sample);
                        }, FinalRoadWaterValidator.probe(level, cache, streams),
                        candidate -> publishable(connection,
                                ProtectedGapEvaluator.retainWallBiomeGaps(candidate), cache, streams));
            }
            // 村口接驳会插入新站，验收与持久化必须看到新路幅上的长城缺口。
            rd = ProtectedGapEvaluator.retainWallBiomeGaps(rd);
            if (persistImmediately && rd != rolesPreparedFor)
                RoadPlanConsistencyService.prepareTunnelRoles(level, rd, cache);
            if (RoadFlowDiagnostics.enabled()) {
                RoadFlowDiagnostics.log("candidate.stage", rawStart + "->" + rawEnd,
                        "stage=village_connection outcome=ready stations=" + rd.roadSegmentList().size()
                                + " spans=" + rd.spans().size()
                                + " duration_us=" + (System.nanoTime() - stageStartedAt) / 1_000L);
            }
            stage = "candidate_acceptance";
            if (!accept.test(rd)) return finish.reject("caller_acceptance_rejected");
            if (!RoadLifecycle.allowsWrites()) return finish.reject("road_writes_disabled");
            if (ConnectionDeletionService.shouldAbort(level, connection)) return finish.reject("connection_deleted_before_publish");
            stageStartedAt = System.nanoTime();
            stage = "persist";
            if (persistImmediately) {
                boolean published = junction != null ? junction.publish(level, rd, (donorConnection, donor) ->
                        publishable(donorConnection, donor, cache, streams), automatic)
                        : (automatic ? RoadShardStorage.addConnectionRoads(level, List.of(rd), java.util.Map.of())
                                : RoadShardStorage.addRoadsDetailed(level, List.of(rd))).acceptedRoads()
                                .contains(RoadShardStorage.computeFingerprint(rd));
                if (RoadFlowDiagnostics.enabled()) {
                    RoadFlowDiagnostics.log("candidate.stage", rawStart + "->" + rawEnd,
                            "stage=persist outcome=" + (published ? "accepted" : "not_published")
                                    + " stations=" + rd.roadSegmentList().size()
                                    + " spans=" + rd.spans().size()
                                    + " duration_us=" + (System.nanoTime() - stageStartedAt) / 1_000L);
                }
                if (!published) return finish.reject("publish_rejected");
                publishedRoad = rd;
                if (ConnectionDeletionService.shouldAbort(level, connection)) return finish.reject("connection_deleted_after_publish");
                PlannedPathCache.discard(level, connection);
            }
            completed = true;
            finish.accept();
            // 规划通过仍未证明区块施工完成，后者由PathFeature单独发布结案。
            if (RoadBuildEvidence.enabled()) LOGGER.info("【路线终态校验通过；尚不代表方块竣工】 " + "{}", RoadBuildEvidence.validation(
                    level.dimension().location().toString(), level.getSeed(), rd, "validated", true, "accepted"));
            LOGGER.info("【道路计划已通过校验】 " + "RoadWeaver route PLANNED_OK connection={}->{} stations={} spans={} {}",
                    rawStart, rawEnd, rd.roadSegmentList().size(), rd.spans().size(), RoadSpanProfileOps.summarizeSpans(rd.spans()));
            RoadQualityMetrics.record(rd, rawStart, rawEnd);
            RoadBuildEvidence.logSpecIntegrity(rd, rawStart, rawEnd);
            return rd;
        } catch (RuntimeException | Error failure) {
            finish.fail(failure, RoadFlowDiagnostics.enabled());
            throw failure;
        } finally {
            try {
                if (!completed && publishedRoad != null) RoadShardStorage.deleteRoad(level, publishedRoad);
            } finally {
                if (terrain != null) terrain.dispose();
                cache.clear();
                DetailedRoadGenerationStats.recordRoad(System.nanoTime() - roadStartedAt, completed);
                DetailedRoadGenerationStats.logRouteTiming();
                finish.log(RoadFlowDiagnostics.enabled(), rawStart + "->" + rawEnd, stage,
                        (System.nanoTime() - roadStartedAt) / 1_000L);
            }
        }
    }

    /** 接入村道和路口改写供给路都按各自的连接归属复核。 */
    private boolean publishable(StructureConnection owner, RoadData road, TerrainSamplingCache cache,
                                StreamsReflowingCompat.SamplingSession streams) {
        return RoadDataValidator.validateForPublication(road).valid()
                && RoadPathCalculator.hasBuildableConstructionHeight(road, level, cache)
                && FinalRoadWaterValidator.validate(level, road, cache, streams).safe()
                && FinalRoadStructureValidator.validate(level, owner, road, cache, streams).safe();
    }

    /** 完成结构定稿前的施工修高、路口接驳和涉水收尾，拒收时返回空值。 */
    private RoadData prepareRoadForStructureFinalization(
            RoadData rd,
            boolean persistImmediately,
            RuntimeRoadJunction junction,
            TerrainSamplingCache cache,
            PathTerrainField terrain,
            StreamsReflowingCompat.SamplingSession streams,
            boolean legacyProfile,
            long planningRepairStartedAt) {
        BlockPos rawStart = connection.from();
        BlockPos rawEnd = connection.to();
        // 合路前后共用一次修高流程。仅当首轮无需修高且合路原样返回时，复用已核对的整幅施工结果。
        for (int pass = 0; pass < 2; pass++) {
            rd = ProtectedGapEvaluator.retainWallBiomeGaps(rd);
            var checked = rd;
            var repaired = RoadPathCalculator.repairFinalHeightConflict(rd, level, cache, connection);
            if (repaired == null) {
                String reason = pass == 0 ? "construction_continuity_repair_failed" : "post_junction_construction_repair_failed";
                LOGGER.warn("【路线被过滤：施工连续性修复失败】 RoadWeaver route filtered: reason={} connection={}->{}",
                        reason, rawStart, rawEnd);
                return null;
            }
            if (repaired != rd) {
                rd = ConstructionRepairFinalizer.resettle(this, automatic, repaired, cache, terrain, streams);
                LOGGER.info("【已接受施工高度修复】 postJunction={} connection={}->{}", pass > 0, rawStart, rawEnd);
            }
            if (pass > 0 || !persistImmediately || junction == null) break;
            rd = junction.connect(level, rd, cache);
            if (ConnectionDeletionService.shouldAbort(level, connection)) return null;
            if (rd == checked) break;
        }
        RoadData consistencyInput = rd;
        rd = reconcileSpans(rd, cache, terrain, streams);
        if (rd == null) {
            LOGGER.warn("【最终计划一致性协调失败，拒绝路线】 " + "RoadWeaver rejected route because final plan consistency reconciliation failed connection={}->{}",
                    rawStart, rawEnd);
            LOGGER.warn("【路线被过滤：计划一致性协调失败】 " + "RoadWeaver route filtered: reason=plan_consistency_reconcile_failed connection={}->{}",
                    rawStart, rawEnd);
            RoadPlanningService.rebindGeneratedRouteForRetry(level, connection, consistencyInput, localRetryStep());
            return null;
        }
        // 跨度整理可能暴露洞口、桥面或锁高接缝，再次收敛连续坡度后执行最终校验。
        rd = RoadDataValidator.repairFinalHeightSteps(rd, level, cache);
        // 水域、结构、路边建筑和存档都必须看到同一条最终道路，包括玩家指定的桥高与隧道。
        rd = ProtectedGapEvaluator.retainWallBiomeGaps(buildIntent.apply(rd));
        if (!legacyProfile) rd = repairPostprocessedFootprint(rd, cache, terrain, streams);
        // 接坡与手绘高程都可能改变挖填量，发布前以实际地形复检并使用原施工修复入口。
        if (!RoadPathCalculator.hasBuildableConstructionHeight(rd, level, cache)) {
            rd = RoadPathCalculator.repairFinalHeightConflict(rd, level, cache, connection);
            if (rd == null) return null;
            rd = buildIntent.apply(rd);
            if (!RoadPathCalculator.hasBuildableConstructionHeight(rd, level, cache)) {
                RoadPlanningService.rebindGeneratedRouteForRetry(level, connection, rd, localRetryStep());
                return null;
            }
        }
        RoadDataValidator.ValidationResult validation = RoadDataValidator.validateFinalRoad(rd);
        if (!validation.valid()) {
            LOGGER.error("【最终道路数据无效，拒绝路线】 " + "RoadWeaver rejected invalid finalized road {} -> {} reason={} index={} pos={} detail={}",
                    rawStart, rawEnd, validation.reason(), validation.index(),
                    validation.position(), validation.detail());
            LOGGER.warn("【路线被过滤：最终道路数据无效】 " + "RoadWeaver route filtered: reason=invalid_finalized_road:{} connection={}->{}",
                    validation.reason(), rawStart, rawEnd);
            RoadPlanningService.rebindGeneratedRouteForRetry(level, connection, rd, localRetryStep());
            return null;
        }
        rd = ProtectedGapEvaluator.retainWallBiomeGaps(rd);
        rd = RoadWaterFinalizer.finish(this, rd, cache, terrain, streams, automatic, buildIntent);
        if (rd == null) return null;
        DetailedRoadGenerationStats.recordPlanningRepair(System.nanoTime() - planningRepairStartedAt);
        return ProtectedGapEvaluator.retainWallBiomeGaps(rd);
    }

    /** 在正式宽度站序上求初稿剖面，再补齐保护缺口与既有路网复用跨度。 */
    private RoadProfileRecovery.Profile prepareInitialRoadProfile(
            List<RoadSegmentPlacement> segments,
            TerrainSamplingCache cache,
            PathTerrainField terrain,
            StreamsReflowingCompat.SamplingSession streams,
            SegmentPaver.PavementMode pavementMode,
            RoadData profileTemplate,
            boolean legacyProfile) {
        long targetHeightStartedAt = System.nanoTime();
        int width = profileTemplate.width();
        // 旧式自动路首稿遇同站锁高先试岸边接入，远端锁高可提前改线，定稿前再核对整幅路面。
        var sourceSegments = segments;
        var preparation = ProfileGapRecovery.solve(segments, width, pavementMode, () -> legacyProfile && !automatic
                ? solveInitialProfile(sourceSegments, level, cache, terrain, streams, false, pavementMode, profileTemplate)
                : RoadProfileRecovery.solve(sourceSegments, width, legacyProfile,
                ProfileCandidateScope.recoverable(candidate -> solveInitialProfile(candidate, level, cache, terrain, streams, false, pavementMode, profileTemplate)),
                (candidate, conflict, accept) -> EndpointProfileOps.tryVillageApproaches(this, automatic, candidate, width,
                        FinalRoadWaterValidator.probe(level, cache, streams), cache.getAccurateSampler(level), conflict, accept),
                new ProfileSurfaceRepair(width, level, connection, cache, genConfig.pathfinding())::trySurface,
                allowsSteepApproach()
                        ? ProfileCandidateScope.recoverable(candidate -> solveInitialProfile(candidate, level, cache, terrain, streams, true, pavementMode, profileTemplate)) : null,
                ProfileFailureFiles.footprintSink(this, width, profileTemplate.roadType(),
                        profileTemplate.materials(), profileTemplate.slabMaterials())),
                allowsSteepApproach(), automatic ? (spans, heights) -> PathSpanExtractor.refineTunnelSpans(
                        spans, sourceSegments, heights, level, cache) : null);
        if (preparation.segments() != segments) {
            boolean geometryChanged = !preparation.segments().stream().map(RoadSegmentPlacement::middlePos).toList()
                    .equals(segments.stream().map(RoadSegmentPlacement::middlePos).toList());
            segments = preparation.segments();
            if (geometryChanged) {
                PathFinalizeOps.refreshPlanningSnapshot(level, connection,
                        segments.stream().map(RoadSegmentPlacement::middlePos).toList());
                LOGGER.info("【纵断面地表绕行通过，进入原有施工校验】 connection={}->{} 站数={}",
                        connection.from(), connection.to(), segments.size());
            }
        }
        SamplingTelemetry.advanceCurrentRoadTask(680, "road_target_height_ready");
        if (ConnectionDeletionService.shouldAbort(level, connection)) return null;
        List<RoadSpan> spans = preparation.spans();
        List<RoadSpan> protectedGaps = ProtectedGapEvaluator.protectedGapSpans(level, connection, segments, automatic);
        if (!protectedGaps.isEmpty()) {
            ArrayList<RoadSpan> withGaps = new ArrayList<>(spans);
            withGaps.addAll(protectedGaps);
            spans = List.copyOf(withGaps);
            LOGGER.info("【道路候选预留保护范围】 RoadWeaver reserved protected spans connection={}->{} count={}",
                    connection.from(), connection.to(), protectedGaps.size());
        }
        List<RoadSpan> plannedReuse = PlannedPathCache.plannedReuseSpans(level, connection, segments);
        if (!plannedReuse.isEmpty()) {
            ArrayList<RoadSpan> withReuse = new ArrayList<>(spans);
            withReuse.addAll(plannedReuse);
            spans = List.copyOf(withReuse);
            LOGGER.info("【既有路网复用跨度已持久化】 " + "RoadWeaver persisted planned NETWORK_REUSE spans connection={}->{} count={}",
                    connection.from(), connection.to(), plannedReuse.size());
        }
        DetailedRoadGenerationStats.recordTargetHeight(System.nanoTime() - targetHeightStartedAt);
        return new RoadProfileRecovery.Profile(segments, spans, preparation.heights(), preparation.pavementMode());
    }

    /** 只接受通过施工、涉水和结构复验的自动路线改良候选。 */
    RoadData improveAutomaticRoute(RoadData road, TerrainSamplingCache cache,
                                          StreamsReflowingCompat.SamplingSession streams) {
        var ban = genConfig.pathfinding().corridorBan();
        var limits = SurfaceGradeLimits.capture(RouteProfileTendency.effectiveMode(connection));
        return RoadRouteQualityImprover.improve(road, shortcut -> {
                    var sampler = cache.getAccurateSampler(level);
                    var samples = sampler.samplePositions(shortcut);
                    for (var pos : shortcut) {
                        var sample = samples.get(AccurateHeightSample.key(pos.getX(), pos.getZ()));
                        if (sample == null) return false;
                        int cut = sampler.surfaceHeight(sample) - pos.getY();
                        if (cut > limits.plainCut() || -cut > limits.plainFill()) return false;
                    }
                    return true;
                },
                candidate -> ban != null && ban.intersectsPath(candidate) ? null
                        : RoadPathCalculator.rebuildRoadDataFromProfile(road, candidate, level, cache, connection),
                candidate -> {
                    if (!RoadDataValidator.validateForPublication(candidate).valid()
                            || !RoadPathCalculator.hasBuildableConstructionHeight(candidate, level, cache)) return false;
                    boolean accepted = false;
                    try {
                        PathFinalizeOps.refreshPlanningSnapshot(level, connection,
                                candidate.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList());
                        accepted = FinalRoadWaterValidator.validate(level, candidate, cache, streams).safe()
                                && FinalRoadStructureValidator.validate(level, connection, candidate, cache, streams).safe();
                        return accepted;
                    } finally {
                        // 候选快照切换后如被拒绝，恢复首稿走廊。
                        if (!accepted) PathFinalizeOps.refreshPlanningSnapshot(level, connection,
                                road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList());
                    }
                });
    }

    private RoadData repairPostprocessedFootprint(RoadData road, TerrainSamplingCache cache,
            PathTerrainField terrain, StreamsReflowingCompat.SamplingSession streams) {
        if (!automatic) return road;
        boolean steep = road.roadSegmentList().stream().anyMatch(RoadSegmentPlacement::steepGrade);
        var pavementMode = SegmentPaver.pavementMode(road);
        var unitPreparation = RoadUnitStations.prepare(road);
        var normalized = unitPreparation.road();
        if (normalized != road && (!RoadDataValidator.validateFinalRoad(normalized).valid()
                || !RoadPathCalculator.hasBuildableConstructionHeight(normalized, level, cache))) {
            LOGGER.info("【后处理补齐单位施工站并复核新增路幅】 [ROAD-PROFILE-UNIT] stage=postprocessing originalStations={} unitStations={} inserted={}",
                    road.roadSegmentList().size(), normalized.roadSegmentList().size(),
                    normalized.roadSegmentList().size() - road.roadSegmentList().size());
            var baseline = unitPreparation.before();
            var before = RoadProfileRecovery.Profile.fromRoad(baseline);
            var profile = RoadProfileRecovery.solveRetainingExterior(baseline.roadSegmentList(), before,
                    normalized.roadSegmentList(), candidate -> {
                        // 新列必须进入原精采和求解，旧站高度及主路锚由恢复作用域按身份保留。
                        var solved = solveInitialProfile(candidate, level, cache, terrain, streams, steep, pavementMode, baseline);
                        return new RoadProfileRecovery.Profile(solved.segments(),
                                RoadProfileRecovery.retainConstructionMetadata(solved.spans(), baseline.spans()),
                                solved.heights(), solved.pavementMode());
                    });
            normalized = RoadProfileRecovery.withProfile(normalized, profile);
        } else if (normalized != road) {
            // 插站高程可施工时保留已有剖面。整幅净空冲突交给紧接着的局部修复，不能先被整路重求坡挡住。
            LOGGER.info("【单位插站沿用可施工剖面并继续局部净空修复】 [ROAD-PROFILE-UNIT] stage=postprocessing result=profile_retained originalStations={} unitStations={}",
                    road.roadSegmentList().size(), normalized.roadSegmentList().size());
        }
        final RoadData prepared = normalized;
        var repaired = RoadProfileRecovery.repairFinalFootprint(prepared,
                ProfileCandidateScope.recoverable(candidate -> solveInitialProfile(candidate, level, cache, terrain, streams, steep, pavementMode, prepared)),
                new ProfileSurfaceRepair(prepared.width(), level, connection, cache, genConfig.pathfinding())::trySurface,
                ProfileFailureFiles.footprintSink(this, prepared));
        if (repaired == road) return road;
        var physical = RoadSpanProfileOps.applySpanWriteback(repaired.spans(), prepared.ownerA2dKey(), prepared.ownerB2dKey(), "post-footprint");
        repaired = RoadProfileRecovery.withProfile(repaired, new RoadProfileRecovery.Profile(
                repaired.roadSegmentList(), physical, repaired.targetY(), SegmentPaver.pavementMode(repaired)));
        RoadStructureFinalizer.ensureSnapshot(level, connection, repaired);
        var fitted = RoadPathCalculator.repairFinalHeightConflict(repaired, level, cache, connection);
        if (fitted == null) throw new ProfileConflict.Rejected(new ProfileConflict(
                ProfileConflict.Reason.NO_FEASIBLE_PROFILE, -1, -1, 0, 0));
        RoadProfileRecovery.requireFinalFootprint(fitted, ProfileFailureFiles.footprintSink(this, fitted));
        return fitted;
    }

    RoadData tryRiverRepair(RoadData road,
                                    TerrainSamplingCache cache,
                                    PathTerrainField terrain,
                                    StreamsReflowingCompat.SamplingSession streams) {
        if (road == null || road.hasProtectedGap() || road.spans().stream().anyMatch(
                span -> span != null && span.type() == SpanType.NETWORK_REUSE)) return road;
        List<RoadSegmentPlacement> rebuilt = PathFinalizeOps.repairRiverRouteSegments(
                road.roadSegmentList(), road.width(), level, cache, genConfig, connection);
        if (rebuilt == road.roadSegmentList()) return road;

        return RoadWaterFinalizer.tryDetour(road, () -> {
            PathFinalizeOps.refreshPlanningSnapshot(level, connection,
                    rebuilt.stream().map(RoadSegmentPlacement::middlePos).toList());
            List<RoadSpan> newSpans = extractPhysicalSpans(rebuilt, level, cache, terrain, streams);
            List<Integer> newTargetY = computeTargetY(rebuilt, newSpans, cache, terrain, streams);
            newSpans = PathSpanExtractor.refineTunnelSpans(newSpans, rebuilt, newTargetY, level, cache);
            RoadData candidate = new RoadData(road.width(), road.roadType(), road.materials(),
                    road.slabMaterials(), rebuilt, newSpans, newTargetY,
                    road.ownerA2dKey(), road.ownerB2dKey());
            candidate = ProtectedGapEvaluator.protectDetour(level, connection, candidate);
            candidate = RoadDataValidator.repairFinalHeightSteps(
                    candidate, level, cache);
            return RoadDataValidator.validateFinalRoad(candidate).valid()
                    && RoadPathCalculator.hasBuildableConstructionHeight(candidate, level, cache) ? candidate : road;
        }, () -> PathFinalizeOps.refreshPlanningSnapshot(level, connection,
                road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList()));
    }

    /** 同一轮定稿的站点、物理跨度和目标高程。 */
    record SettledProfile(List<RoadSegmentPlacement> segments, List<RoadSpan> spans, List<Integer> targetY) {
    }

    /** 首稿与定稿沿用同一连接的桥深及跨度缓存，具体输入是否仍可复用由提取器判定。 */
    RoadData reconcileSpans(RoadData road, TerrainSamplingCache cache, PathTerrainField terrain,
            StreamsReflowingCompat.SamplingSession streams) {
        return RoadPlanConsistencyService.reconcile(
                level, road, cache, terrain, streams, routeBridgeMinWaterDepth(), spanExtractionCache);
    }

    /** 统一从最终站点和目标剖面提取物理跨度，避免两处不同输入口径。 */
    List<RoadSpan> extractPhysicalSpans(List<RoadSegmentPlacement> segments, ServerLevel level,
                                                TerrainSamplingCache cache, PathTerrainField terrain,
                                                StreamsReflowingCompat.SamplingSession streams) {
        return PathSpanExtractor.extractSpans(segments, level, cache, terrain, streams,
                routeBridgeMinWaterDepth(), spanExtractionCache);
    }

    /** 初稿和局部改线重新提取水域与隧道许可，不能把旧线的跨度直接贴到新线。 */
    private RoadProfileRecovery.Profile solveInitialProfile(List<RoadSegmentPlacement> segments, ServerLevel level,
            TerrainSamplingCache cache, PathTerrainField terrain, StreamsReflowingCompat.SamplingSession streams,
            boolean allowSteepApproach, PavementMode pavementMode, RoadData template) {
        // 局部高山搜索交出的整格段也属于规划候选，许可随具体站点进入后续求解和终验。
        allowSteepApproach = allowsSteepApproach()
                && (allowSteepApproach || segments.stream().anyMatch(RoadSegmentPlacement::steepGrade));
        return EarlyTunnelProfileRecovery.solve(
                new EarlyTunnelProfileRecovery.Context(this, level, cache, terrain, streams,
                        allowSteepApproach, pavementMode, template), segments,
                automatic && ProfileSolverMode.fromProperty() == ProfileSolverMode.DP,
                spanExtractionCache);
    }

    /** 初稿与桥头共用结算口径；两阶段输入跨度不同，仍须各自求坡并细化洞段。 */
    SettledProfile settleProfile(List<RoadSegmentPlacement> segments, List<RoadSpan> spans,
                                         ServerLevel level, TerrainSamplingCache cache,
                                         PathTerrainField terrain,
                                         StreamsReflowingCompat.SamplingSession streams) {
        List<RoadSpan> mutable = new ArrayList<>(spans);
        boolean steep = allowsSteepApproach() && segments.stream().anyMatch(RoadSegmentPlacement::steepGrade);
        List<Integer> profile = computeTargetY(segments, mutable, cache, terrain, streams, steep);
        List<RoadSpan> refined = PathSpanExtractor.refineTunnelSpans(mutable, segments, profile, level, cache);
        var planned = steep ? ProfileCandidateGeometry.markSteepStations(segments, profile)
                : RoadProfileRecovery.retainPermittedSteepStations(segments, profile);
        return new SettledProfile(planned, refined, profile);
    }

    /** 主路接点由边界锁高固定。山侧仍可在普通绕行失败后试算局部接坡，桥涵沿用普通坡限。 */
    private boolean allowsSteepApproach() {
        return automatic && genConfig.tunnelClearHeight() >= 3 && ConfigService.routeSettings().roadClearHeight() >= 3;
    }

    /** 普通重算沿用本条道路的世界、配置与接坡默认值。 */
    List<Integer> computeTargetY(List<RoadSegmentPlacement> segments, List<RoadSpan> spans,
            TerrainSamplingCache cache, PathTerrainField terrain, StreamsReflowingCompat.SamplingSession streams) {
        return computeTargetY(segments, spans, cache, terrain, streams, false);
    }

    private List<Integer> computeTargetY(List<RoadSegmentPlacement> segments, List<RoadSpan> spans,
            TerrainSamplingCache cache, PathTerrainField terrain, StreamsReflowingCompat.SamplingSession streams,
            boolean allowSteepApproach) {
        return computeTargetY(segments, spans, cache, terrain, streams, allowSteepApproach,
                java.util.function.UnaryOperator.identity());
    }

    /** 具体候选交接站序、跨度与断面选择，世界和生成配置统一由道路所有者提供。 */
    List<Integer> computeTargetY(List<RoadSegmentPlacement> segments, List<RoadSpan> spans,
            TerrainSamplingCache cache, PathTerrainField terrain, StreamsReflowingCompat.SamplingSession streams,
            boolean allowSteepApproach, java.util.function.UnaryOperator<List<RoadSpan>> sections) {
        return TargetYComputation.computeTargetY(
                new TargetYComputation.Request(level, segments, spans, cache, terrain, genConfig, streams,
                        connection, routeBridgeMinWaterDepth()),
                new TargetYComputation.Options(DetailedRoadGenerationStats::recordProfileWindow,
                        DetailedRoadGenerationStats::recordProfileDp, allowSteepApproach,
                        // 物理选址仍经原入口，剖面内核只消费逐站隧道权限。
                        preview -> RoadSpanProfileOps.excavationMask(
                                segments.stream().map(RoadSegmentPlacement::middlePos).toList(),
                                sections.apply(PathSpanExtractor.refineTunnelSpans(spans, segments, preview, level, cache)))));
    }

    /** AUTO 偏桥仅放宽本连接水深阈值，跨度提取使用本次生成入口捕获的桥模式。 */
    int routeBridgeMinWaterDepth() {
        return RouteProfileTendency.effectiveMode(connection)
                == PlanningConfig.TerrainProfileMode.BRIDGE_FIRST
                ? 1
                : genConfig.bridgeMinWaterDepth();
    }

    /** 重绑时用局部修复精度保存走廊，后续窗口才能按同一键复用。 */
    int localRetryStep() {
        return genConfig.pathfinding().localRepairGridStep();
    }

}
