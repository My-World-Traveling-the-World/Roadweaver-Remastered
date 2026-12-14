/* 文件职责：编排单路路径、精采、求坡、跨度与施工修复，协调路口合并、发布落盘及失败重试。 */
package net.shiroha233.roadweaver.pathlogic.core;
import net.shiroha233.roadweaver.pathlogic.metrics.RoadBuildEvidence;
import net.shiroha233.roadweaver.pathlogic.metrics.RoadQualityMetrics;
import net.shiroha233.roadweaver.pathlogic.structures.ProtectedGapEvaluator;

import java.util.*;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;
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
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver.PavementMode;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver;
import net.shiroha233.roadweaver.pathlogic.grade.SurfaceGradeLimits;
import net.shiroha233.roadweaver.pathlogic.junction.RuntimeRoadJunction;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathFinalizeOps;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator.PathCalculationResult;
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
    private final boolean automatic;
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
        if (ConnectionDeletionService.shouldAbort(level, connection)) return null;
        // 运行期禁令必须重搜，缓存草图无法兑现本轮新增的结构避让。
        long lookupStarted = System.nanoTime();
        var corridorBan = genConfig.pathfinding().corridorBan();
        var primary = submittedPath != null ? submittedPath
                : corridorBan != null && !corridorBan.isEmpty() ? null
                : PlannedPathCache.find(level, connection, TerrainSamplingSessions.forLevel(level).effectiveMode(),
                        genConfig.pathfinding()).orElse(null);
        DetailedRoadGenerationStats.recordPlannedPathLookup(System.nanoTime() - lookupStarted);
        if (!genConfig.allowArtificial() && !genConfig.allowNatural()) return null;
        long candidateStarted = System.nanoTime();
        if (primary == null) {
            var pathConfig = genConfig.pathfinding().snapshot();
            pathConfig.sanitize();
            primary = PathMetricsOps.planDirectPath(level, connection, pathConfig);
            if (primary == null || ConnectionDeletionService.shouldAbort(level, connection)) {
                DetailedRoadGenerationStats.recordRoad(System.nanoTime() - candidateStarted, false);
                return null;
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
        ProfileConflict.Rejected lastConflict = null;
        for (var choice : choices) {
            if (ConnectionDeletionService.shouldAbort(level, connection)) return null;
            if (choice != preferred) {
                candidateStarted = System.nanoTime();
                PathFinalizeOps.refreshPlanningSnapshot(level, connection, choice);
                LOGGER.info("【精修预先保留的粗规划备选】 connection={}->{} 草稿站数={}",
                        connection.from(), connection.to(), choice.size());
            }
            try {
                RoadData result = generateRoadCandidate(persistImmediately, choice, candidateStarted, accept);
                if (result != null) return result;
            } catch (ProfileConflict.Rejected failure) {
                lastConflict = failure;
            }
        }
        if (lastConflict != null) throw lastConflict;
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
            RoadData result = tryGenerateRoadCandidate(persistImmediately, planned, roadStartedAt, junction, accept);
            if (result != null || !junction.changed()) return result;
        } catch (RuntimeException failure) {
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            if (!junction.changed()) throw failure;
            LOGGER.warn("【运行期合并定稿失败，恢复独立原路】 connection={}->{}", connection.from(), connection.to(), failure);
        }
        if (!RoadLifecycle.allowsWrites() || ConnectionDeletionService.shouldAbort(level, connection)) return null;
        PathFinalizeOps.refreshPlanningSnapshot(level, connection, planned);
        return tryGenerateRoadCandidate(persistImmediately, planned, System.nanoTime(), null, accept);
    }

    private RoadData tryGenerateRoadCandidate(boolean persistImmediately,
            List<BlockPos> planned, long roadStartedAt, RuntimeRoadJunction junction,
            java.util.function.Predicate<RoadData> accept) {
        boolean legacyProfile = ProfileSolverMode.fromProperty() == ProfileSolverMode.LEGACY;
        // 每次候选生成先清除线程内的跨度暂存，避免消费上一候选的求解结果。
        ModeDpBridge.clearStash();
        // 逐路计时：本线程一条路一份，阶段代码写、finally 打一行。
        DetailedRoadGenerationStats.beginRouteTiming(connection.from() + "->" + connection.to());
        boolean completed = false;
        BlockPos rawStart = connection.from();
        BlockPos rawEnd = connection.to();
        long ownerA2d = PlanningUtils.pos2dKey(rawStart);
        long ownerB2d = PlanningUtils.pos2dKey(rawEnd);
        RandomSource random = RandomSource.create(RoadCrossingOps.deterministicRoadSeed(
                level.getSeed(), ownerA2d, ownerB2d));
        int width = genConfig.effectiveRoadWidth(0);
        boolean allowA = genConfig.allowArtificial();
        boolean allowN = genConfig.allowNatural();

        int type = allowA && allowN ? (random.nextBoolean() ? 0 : 1) : (allowA ? 0 : 1);
        List<BlockState> materials;
        List<BlockState> slabMaterials;
        PresetService.RoadType presetType = (type == 0) ? PresetService.RoadType.ARTIFICIAL : PresetService.RoadType.NATURAL;
        if (presetType == PresetService.RoadType.ARTIFICIAL) {
            PresetService.PresetDef preset = PresetService.choosePreset(random, presetType);
            materials = PresetService.toBlockStatesFromIds(preset.materials());
            slabMaterials = PresetService.toBlockStatesFromIds(preset.slabMaterials());
        } else {
            materials = List.of();
            slabMaterials = List.of();
        }
        var pavementMode = SegmentPaver.pavementMode(type, slabMaterials);

        TerrainSamplingCache cache = new TerrainSamplingCache();
        PathTerrainField terrain = null;
        RoadData publishedRoad = null;
        try {
            PathCalculationResult pathResult = PathFinalizeOps.calculateFromPlannedPath(
                    planned, width, level, cache, genConfig, connection);
            List<RoadSegmentPlacement> rawSegments = pathResult.segments();
            if (ConnectionDeletionService.shouldAbort(level, connection)) return null;
            if (rawSegments == null || rawSegments.size() < 2) return null;

            boolean fixedEnd = automatic && TargetYComputation.plannedJunctionEnd(level, connection) != null;
            List<RoadSegmentPlacement> segments = automatic ? StructureRoadOffsetService.trimPathNearStructure(
                    level, rawSegments, rawStart, rawEnd, fixedEnd,
                    StructureAvoidanceService.requirePlanningSnapshot(level, connection)) : rawSegments;
            if (ConnectionDeletionService.shouldAbort(level, connection)) return null;
            if (segments == null) return null;
            var unitSegments = RoadUnitStations.normalize(segments, width);
            if (unitSegments != segments) {
                LOGGER.info("【正式求坡前补齐单位施工站】 [ROAD-PROFILE-UNIT] stage=initial originalStations={} unitStations={} inserted={}",
                        segments.size(), unitSegments.size(), unitSegments.size() - segments.size());
                segments = unitSegments;
            }
            // 稀疏控制点不足五个时，补齐后的实际施工站仍可能足够。
            if (segments.size() < RoadConstants.MIN_ROAD_STATIONS) return null;
            if (pathResult.terrain() != null) {
                terrain = pathResult.terrain();
            }
            StreamsReflowingCompat.SamplingSession streams = StreamsReflowingCompat.openSession(level);
            if (ConnectionDeletionService.shouldAbort(level, connection)) return null;
            // 开局发布道路任务前已等河流预热完毕，单路工人不能重复占用道路队列预热。
            if (InitialGenManager.isActive()) {
                SamplingTelemetry.advanceCurrentRoadTask(420, "road_span_extraction");
            }
            var profileTemplate = new RoadData(width, type, materials, slabMaterials, List.of(), List.of(), List.of(), ownerA2d, ownerB2d);
            var preparation = prepareInitialRoadProfile(
                    segments, cache, terrain, streams, pavementMode, profileTemplate, legacyProfile);
            if (preparation == null) return null;
            segments = preparation.segments();
            List<RoadSpan> spans = preparation.spans();
            List<Integer> targetY = preparation.heights();
            // 收尾计时覆盖冲突修复、连续性整理及施工体积检查。

            // 启用跨度回写时合并联合求坡的桥隧结果，保留保护缺口、借道及短浅滩涉水路面。
            // 求坡未提供可用跨度时沿用当前分类。
            spans = RoadSpanProfileOps.applySpanWriteback(spans, ownerA2d, ownerB2d, "main");
            long planningRepairStartedAt = System.nanoTime();
            RoadData rd = new RoadData(width, type, materials, slabMaterials, segments, spans, targetY, ownerA2d, ownerB2d);
            rd = prepareRoadForStructureFinalization(
                    rd, persistImmediately, junction, cache, terrain, streams, legacyProfile, planningRepairStartedAt);
            if (rd == null) return null;
            // 只在撞到真实保护体积后尝试局部绕行，继续使用已采的地形。
            rd = RoadStructureFinalizer.finish(this, rd, cache, terrain, streams, buildIntent);
            if (rd == null) return null;
            long persistedFingerprint = 0L;
            // 局部拉直只比较备选，失败会交回原路，旧版调坡同样可以使用。
            if (automatic) rd = improveAutomaticRoute(rd, cache, streams);
            // 流体、结构和洞口修复可能改动首稿，最终返回与发布前再验完整路幅的三维争用。
            RoadData beforeFinalFootprint = rd;
            rd = repairPostprocessedFootprint(rd, cache, terrain, streams);
            if (rd != beforeFinalFootprint && (!RoadDataValidator.validateForPublication(rd).valid()
                    || !FinalRoadWaterValidator.validate(level, rd, cache, streams).safe()
                    || !FinalRoadStructureValidator.validate(level, connection, rd, cache, streams).safe())) {
                LOGGER.warn("【末尾路幅旁路未通过发布前复验】 [ROAD-PROFILE-FOOTPRINT] phase=final-recheck result=rejected connection={}->{}",
                        rawStart, rawEnd);
                RoadPlanningService.rebindGeneratedRouteForRetry(level, connection, rd, localRetryStep());
                return null;
            }
            RoadProfileRecovery.requireFinalFootprint(rd, ProfileFailureFiles.footprintSink(this, rd));
            // 自动路线在定稿时才比较海底方案，避免之后的桥隧重分类擦掉选中的洞身。
            if (persistImmediately) {
                // 只有自动道路按配置调整半砖平台，手绘路线仍以玩家的目标标高为准。
                rd = RoadPlanConsistencyService.finalizeTunnelRoles(level, rd, cache, streams,
                        automatic ? candidate -> FinalRoadStructureValidator.validate(level, connection, candidate, cache, streams).safe()
                                && RoadDataValidator.findFootprintClash(candidate, List.of(), i -> false) == null
                                : null, genConfig.slopeLimitEnabled() ? genConfig.maxSlopeStepPerTwoSegments() : -1);
            }
            if (automatic) {
                var sampler = cache.getAccurateSampler(level);
                rd = VillagePathConnector.connect(rd, connection, fixedEnd,
                        StructureAvoidanceService.requirePlanningSnapshot(level, connection), (x, z) -> {
                            // 水体探针已补齐干地列，复用同一列高程，避免再次采整块。
                            var sample = sampler.cachedSample(x, z);
                            return sample == null ? Integer.MIN_VALUE : sampler.surfaceHeight(sample);
                        }, FinalRoadWaterValidator.probe(level, cache, streams),
                        candidate -> publishable(connection, candidate, cache, streams));
            }
            if (!accept.test(rd) || !RoadLifecycle.allowsWrites() || ConnectionDeletionService.shouldAbort(level, connection)) return null;
            if (persistImmediately) {
                persistedFingerprint = RoadShardStorage.computeFingerprint(rd);
                boolean published = junction != null ? junction.publish(level, rd, (donorConnection, donor) ->
                        publishable(donorConnection, donor, cache, streams))
                        : RoadShardStorage.addRoadsDetailed(level, List.of(rd)).acceptedRoads().contains(persistedFingerprint);
                if (!published) return null;
                publishedRoad = rd;
                if (ConnectionDeletionService.shouldAbort(level, connection)) {
                    return null;
                }
            }
            if (persistImmediately) PlannedPathCache.discard(level, connection);


            completed = true;
            // 规划通过仍未证明区块施工完成，后者由PathFeature单独发布结案。
            if (RoadBuildEvidence.enabled()) LOGGER.info("【路线终态校验通过；尚不代表方块竣工】 " + "{}", RoadBuildEvidence.validation(
                    level.dimension().location().toString(), level.getSeed(), rd, "validated", true, "accepted"));
            LOGGER.info("【道路计划已通过校验】 " + "RoadWeaver route PLANNED_OK connection={}->{} stations={} spans={} {}",
                    rawStart, rawEnd, rd.roadSegmentList().size(), rd.spans().size(), RoadSpanProfileOps.summarizeSpans(rd.spans()));
            // 每条定稿道路记录质量指标，每十条输出一次会话汇总。

            RoadQualityMetrics.record(rd, rawStart, rawEnd);
            RoadBuildEvidence.logSpecIntegrity(rd, rawStart, rawEnd);
            return rd;
        } finally {
            try {
                if (!completed && publishedRoad != null) RoadShardStorage.deleteRoad(level, publishedRoad);
            } finally {
                if (terrain != null) terrain.dispose();
                cache.clear();
                DetailedRoadGenerationStats.recordRoad(System.nanoTime() - roadStartedAt, completed);
                DetailedRoadGenerationStats.logRouteTiming();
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

    /** 完成结构定稿前的施工修高、路口接驳和涉水收尾，拒收时返回null。 */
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
        RoadData constructionRepaired = RoadPathCalculator.repairFinalHeightConflict(rd, level, cache, connection);
        if (constructionRepaired == null) {
            LOGGER.warn("【持久化前施工连续性修复失败，拒绝路线】 " + "RoadWeaver rejected route before persistence because local construction continuity repair failed connection={}->{}",
                    rawStart, rawEnd);
            LOGGER.warn("【路线被过滤：施工连续性修复失败】 " + "RoadWeaver route filtered: reason=construction_continuity_repair_failed connection={}->{}",
                    rawStart, rawEnd);
            return null;
        }
        if (constructionRepaired != rd) {
            // 校验与落盘必须看到同一组站序、跨度和高度，否则重算结果只停留在局部变量。
            rd = ConstructionRepairFinalizer.resettle(this, automatic, constructionRepaired, cache, terrain, streams);
            LOGGER.info("【已接受有界施工高度修复】 " + "RoadWeaver accepted bounded construction-feasibility height repair connection={}->{}",
                    rawStart, rawEnd);
        }
        if (persistImmediately && junction != null) {
            rd = junction.connect(level, rd, cache);
            if (ConnectionDeletionService.shouldAbort(level, connection)) return null;
            // 借道合并可能改写高程，提交前重新修复合并路的施工可行性，避免接缝产生过深挖填。
            RoadData mergedConstructionRepaired = RoadPathCalculator.repairFinalHeightConflict(rd, level, cache, connection);
            if (mergedConstructionRepaired == null) {
                LOGGER.warn("【路口合并后施工连续性修复失败，拒绝路线】 " + "RoadWeaver rejected merged route because post-junction construction continuity repair failed connection={}->{}",
                        rawStart, rawEnd);
                LOGGER.warn("【路线被过滤：路口合并后施工连续性修复失败】 " + "RoadWeaver route filtered: reason=post_junction_construction_repair_failed connection={}->{}",
                        rawStart, rawEnd);
                return null;
            }
            if (mergedConstructionRepaired != rd) {
                rd = ConstructionRepairFinalizer.resettle(this, automatic, mergedConstructionRepaired, cache, terrain, streams);
                LOGGER.info("【已接受路口合并后的施工高度修复】 " + "RoadWeaver accepted post-junction construction-feasibility height repair connection={}->{}",
                        rawStart, rawEnd);
            }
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
        rd = buildIntent.apply(rd);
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
        rd = RoadWaterFinalizer.finish(this, rd, cache, terrain, streams, automatic, buildIntent);
        if (rd == null) return null;
        DetailedRoadGenerationStats.recordPlanningRepair(System.nanoTime() - planningRepairStartedAt);
        return rd;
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
        // 旧式自动路只在首稿遇到远端锁高时提前改线，成功后仍在定稿前处理路幅。
        var preparation = legacyProfile && !automatic
                ? solveInitialProfile(segments, level, cache, terrain, streams, false, pavementMode, profileTemplate)
                : RoadProfileRecovery.solve(segments, width, legacyProfile,
                ProfileCandidateScope.recoverable(candidate -> solveInitialProfile(candidate, level, cache, terrain, streams, false, pavementMode, profileTemplate)),
                (candidate, conflict, accept) -> EndpointProfileOps.tryVillageApproaches(this, automatic, candidate, width,
                        FinalRoadWaterValidator.probe(level, cache, streams), cache.getAccurateSampler(level), conflict, accept),
                new ProfileSurfaceRepair(width, level, connection, cache, genConfig.pathfinding())::trySurface,
                allowsSteepApproach(level)
                        ? ProfileCandidateScope.recoverable(candidate -> solveInitialProfile(candidate, level, cache, terrain, streams, true, pavementMode, profileTemplate)) : null,
                ProfileFailureFiles.footprintSink(this, width, profileTemplate.roadType(),
                        profileTemplate.materials(), profileTemplate.slabMaterials()));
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
        List<RoadSpan> protectedGaps = ProtectedGapEvaluator.protectedGapSpans(level, connection, segments);
        if (!protectedGaps.isEmpty()) {
            ArrayList<RoadSpan> withGaps = new ArrayList<>(spans);
            withGaps.addAll(protectedGaps);
            spans = List.copyOf(withGaps);
            LOGGER.warn("【建筑保护缺口已持久化】 " + "RoadWeaver persisted protected building gaps connection={}->{} count={}",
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
        if (normalized != road) {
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
        PathFinalizeOps.refreshPlanningSnapshot(level, connection,
                repaired.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList());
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
        if (rebuilt == null || rebuilt == road.roadSegmentList()
                || rebuilt.equals(road.roadSegmentList())) return road;

        PathFinalizeOps.refreshPlanningSnapshot(level, connection,
                rebuilt.stream().map(RoadSegmentPlacement::middlePos).toList());
        boolean accepted = false;
        try {
            List<RoadSpan> newSpans = PathSpanExtractor.extractSpans(
                    rebuilt, level, cache, terrain, streams, routeBridgeMinWaterDepth());
            List<Integer> newTargetY = computeTargetY(rebuilt, newSpans, cache, terrain, streams);
            newSpans = PathSpanExtractor.refineTunnelSpans(newSpans, rebuilt, newTargetY, level, cache);
            RoadData candidate = new RoadData(road.width(), road.roadType(), road.materials(),
                    road.slabMaterials(), rebuilt, newSpans, newTargetY,
                    road.ownerA2dKey(), road.ownerB2dKey());
            candidate = RoadDataValidator.repairFinalHeightSteps(
                    candidate, level, cache);
            accepted = RoadDataValidator.validateFinalRoad(candidate).valid()
                    && RoadPathCalculator.hasBuildableConstructionHeight(candidate, level, cache);
            return accepted ? candidate : road;
        } finally {
            if (!accepted) PathFinalizeOps.refreshPlanningSnapshot(level, connection,
                    road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList());
        }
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
        allowSteepApproach = allowsSteepApproach(level)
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
        boolean steep = allowsSteepApproach(level) && segments.stream().anyMatch(RoadSegmentPlacement::steepGrade);
        List<Integer> profile = computeTargetY(segments, mutable, cache, terrain, streams, steep);
        List<RoadSpan> refined = PathSpanExtractor.refineTunnelSpans(mutable, segments, profile, level, cache);
        var planned = steep ? ProfileCandidateGeometry.markSteepStations(segments, profile)
                : RoadProfileRecovery.retainPermittedSteepStations(segments, profile);
        return new SettledProfile(planned, refined, profile);
    }

    /** 初稿与桥头重算使用同一资格，候选标记本身不能替代主路接点和跳步净空检查。 */
    private boolean allowsSteepApproach(ServerLevel level) {
        return automatic && genConfig.tunnelClearHeight() >= 3 && ConfigService.routeSettings().roadClearHeight() >= 3
                && TargetYComputation.plannedJunctionEnd(level, connection) == null;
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
