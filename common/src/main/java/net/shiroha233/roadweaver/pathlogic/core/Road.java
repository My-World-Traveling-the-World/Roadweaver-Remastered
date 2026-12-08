/* 文件职责：生成单条道路并协调精确地形路径、跨度与附属结构。 */
package net.shiroha233.roadweaver.pathlogic.core;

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
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.generation.ConnectionDeletionService;
import net.shiroha233.roadweaver.generation.DetailedRoadGenerationStats;
import net.shiroha233.roadweaver.generation.InitialGenManager;
import net.shiroha233.roadweaver.generation.progress.InitialGenerationProgressTracker;
import net.shiroha233.roadweaver.pathfinding.PathSpanExtractor;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver.PavementMode;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver;
import net.shiroha233.roadweaver.pathlogic.junction.RuntimeRoadJunction;
import net.shiroha233.roadweaver.pathlogic.metrics.RoadBuildEvidence;
import net.shiroha233.roadweaver.pathlogic.metrics.RoadQualityMetrics;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathFinalizeOps;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator.PathCalculationResult;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator;
import net.shiroha233.roadweaver.pathlogic.profile.ModeDpBridge;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileSolverMode;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import net.shiroha233.roadweaver.pathlogic.structures.StructureRoadOffsetService;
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
import net.shiroha233.roadweaver.structures.precompute.RoadsideStructurePrecomputer;
import net.shiroha233.roadweaver.structures.precompute.RoadsideVillagePrecomputer;
import net.shiroha233.roadweaver.util.TaskFailures;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static net.shiroha233.roadweaver.pathlogic.core.EndpointProfileOps.*;
import static net.shiroha233.roadweaver.pathlogic.core.RoadCrossingOps.*;
import static net.shiroha233.roadweaver.pathlogic.core.RoadSpanProfileOps.*;
import static net.shiroha233.roadweaver.pathlogic.structures.ProtectedGapEvaluator.*;
import static net.shiroha233.roadweaver.pathlogic.structures.WorldgenAvoidance.*;

/**
 * 道路生成器
 */
public final class Road {

    static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    /** T-21: 短浅滩(ROAD_CROSSING)甲板在水位之上的可涉水余量。 */
    static final int FORD_DECK_CLEARANCE = 2;
    final ServerLevel level;
    final StructureConnection connection;
    final PathFeatureConfig featureConfig;
    final RoadGenerationConfig genConfig;

    private final java.util.function.UnaryOperator<RoadData> buildIntent;
    private final boolean automatic;

    public Road(ServerLevel level, StructureConnection connection, 
                PathFeatureConfig featureConfig, RoadGenerationConfig genConfig) {
        this(level, connection, featureConfig, genConfig, null);
    }

    /** 施工入口交付玩家意图；几何层不依赖编辑器，自动道路使用原结果。 */
    public Road(ServerLevel level, StructureConnection connection, PathFeatureConfig featureConfig,
                RoadGenerationConfig genConfig, java.util.function.UnaryOperator<RoadData> buildIntent) {
        this.automatic = buildIntent == null;
        this.buildIntent = automatic ? java.util.function.UnaryOperator.identity() : buildIntent;
        this.level = level;
        this.connection = connection;
        this.featureConfig = featureConfig;
        this.genConfig = genConfig;
    }

    public RoadData generateRoad() {
        return generateRoad(true);
    }

    public RoadData generateRoad(boolean persistImmediately) {
        if (ConnectionDeletionService.shouldAbort(level, connection)) return null;
        // 运行期禁令必须重搜，缓存草图无法兑现本轮新增的结构避让。
        long lookupStarted = System.nanoTime();
        var corridorBan = genConfig.pathfinding().corridorBan();
        var primary = corridorBan != null && !corridorBan.isEmpty() ? null
                : PlannedPathCache.find(level, connection, TerrainSamplingSessions.forLevel(level).effectiveMode(),
                        genConfig.pathfinding()).orElse(null);
        var choices = PlannedPathCache.planningAlternatives(primary);
        long lookupNanos = System.nanoTime() - lookupStarted;
        if (choices.isEmpty()) return generateRoadCandidate(persistImmediately, primary, lookupNanos);
        ProfileConflict.Rejected lastConflict = null;
        try {
            RoadData result = generateRoadCandidate(persistImmediately, primary, lookupNanos);
            if (result != null) return result;
        } catch (ProfileConflict.Rejected failure) {
            lastConflict = failure;
        }
        // 首稿未能定稿才精采备选，刷新相应走廊快照后沿用同一套发布检查。
        for (var choice : choices) {
            if (ConnectionDeletionService.shouldAbort(level, connection)) return null;
            PathFinalizeOps.refreshPlanningSnapshot(level, connection, choice);
            LOGGER.info("【精修预先保留的粗规划备选】 connection={}->{} 草稿站数={}",
                    connection.from(), connection.to(), choice.size());
            try {
                RoadData result = generateRoadCandidate(persistImmediately, choice, 0);
                if (result != null) return result;
            } catch (ProfileConflict.Rejected failure) {
                lastConflict = failure;
            }
        }
        if (lastConflict != null) throw lastConflict;
        return null;
    }

    private RoadData generateRoadCandidate(boolean persistImmediately,
                                           List<BlockPos> planned, long lookupNanos) {
        var junction = new RuntimeRoadJunction();
        try {
            RoadData result = tryGenerateRoadCandidate(persistImmediately, planned, lookupNanos, junction);
            if (result != null || !junction.changed()) return result;
        } catch (RuntimeException failure) {
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            if (!junction.changed()) throw failure;
            LOGGER.warn("【运行期合并定稿失败，恢复独立原路】 connection={}->{}", connection.from(), connection.to(), failure);
        }
        if (!RoadLifecycle.allowsWrites() || ConnectionDeletionService.shouldAbort(level, connection)) return null;
        if (planned != null) PathFinalizeOps.refreshPlanningSnapshot(level, connection, planned);
        return tryGenerateRoadCandidate(persistImmediately, planned, 0, null);
    }

    private RoadData tryGenerateRoadCandidate(boolean persistImmediately,
            List<BlockPos> planned, long lookupNanos, RuntimeRoadJunction junction) {
        boolean legacyProfile = ProfileSolverMode.fromProperty() == ProfileSolverMode.LEGACY;
        long roadStartedAt = System.nanoTime();
        // 跨度回写（批 2 方案 A）：开场清掉上一条路可能残留的解。
        // 关闭时这是空操作；开启时保证「一条路最多消费一次、绝不跨路串味」。
        ModeDpBridge.clearStash();
        // 逐路计时：本线程一条路一份，阶段代码写、finally 打一行。
        DetailedRoadGenerationStats.beginRouteTiming(connection.from() + "->" + connection.to());
        DetailedRoadGenerationStats.recordPlannedPathLookup(lookupNanos);
        boolean completed = false;
        BlockPos rawStart = connection.from();
        BlockPos rawEnd = connection.to();
        long ownerA2d = PlanningUtils.pos2dKey(rawStart);
        long ownerB2d = PlanningUtils.pos2dKey(rawEnd);
        RandomSource random = RandomSource.create(deterministicRoadSeed(
                level.getSeed(), ownerA2d, ownerB2d));
        int width = genConfig.effectiveRoadWidth(getRandomWidth(random, featureConfig));
        boolean allowA = genConfig.allowArtificial();
        boolean allowN = genConfig.allowNatural();
        if (!allowA && !allowN) return null;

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
        try {
            PathCalculationResult pathResult;
            if (planned != null) {
                pathResult = PathFinalizeOps.calculateFromPlannedPath(
                        planned, width, level, cache, genConfig, connection);
            } else {
                pathResult = PathMetricsOps.calculateAStarRoadPathDetailed(
                        rawStart, rawEnd, width, level, cache, genConfig);
            }

            List<RoadSegmentPlacement> rawSegments = pathResult.segments();
            if (ConnectionDeletionService.shouldAbort(level, connection)) return null;
            if (rawSegments == null || rawSegments.size() < 5) return null;

            List<RoadSegmentPlacement> segments = StructureRoadOffsetService.trimPathNearStructure(
                    level, rawSegments, rawStart, rawEnd,
                    TargetYComputation.plannedJunctionEnd(level, connection) != null,
                    StructureAvoidanceService.requirePlanningSnapshot(level, connection));
            if (ConnectionDeletionService.shouldAbort(level, connection)) return null;
            if (segments == null || segments.size() < 5) return null;
            var unitSegments = RoadUnitStations.normalize(segments, width);
            if (unitSegments != segments) {
                LOGGER.info("【正式求坡前补齐单位施工站】 [ROAD-PROFILE-UNIT] stage=initial originalStations={} unitStations={} inserted={}",
                        segments.size(), unitSegments.size(), unitSegments.size() - segments.size());
                segments = unitSegments;
            }
            if (pathResult.terrain() != null) {
                terrain = pathResult.terrain();
            }
            StreamsReflowingCompat.SamplingSession streams = StreamsReflowingCompat.openSession(level);
            if (ConnectionDeletionService.shouldAbort(level, connection)) return null;
            // 开局发布道路任务前已等河流预热完毕，单路工人不能重复占用道路队列预热。
            if (InitialGenManager.isActive()) {
                InitialGenerationProgressTracker.advanceCurrentRoadTask(420, "road_span_extraction");
            }
            long targetHeightStartedAt = System.nanoTime();
            // 这时已有正式宽度的站序。先复用它定位问题，不能等到存出 RoadData 才允许绕行。
            var routeTerrain = terrain;
            var profileTemplate = new RoadData(width, type, materials, slabMaterials, List.of(), List.of(), List.of(), ownerA2d, ownerB2d);
            var preparation = legacyProfile
                    ? solveInitialProfile(segments, level, cache, routeTerrain, streams, false, pavementMode, profileTemplate)
                    : RoadProfileRecovery.solve(segments, width,
                    ProfileCandidateScope.recoverable(candidate -> solveInitialProfile(candidate, level, cache, routeTerrain, streams, false, pavementMode, profileTemplate)),
                    (candidate, conflict, accept) -> tryVillageApproaches(this, automatic, candidate, width,
                            FinalRoadWaterValidator.probe(level, cache, streams), cache.getAccurateSampler(level), conflict, accept),
                    (line, station, conflict, accept) -> ProfileSurfaceRepair.trySurface(line, station, conflict, width, level,
                            connection, cache, genConfig.pathfinding(), accept),
                    allowsSteepApproach(level)
                            ? ProfileCandidateScope.recoverable(candidate -> solveInitialProfile(candidate, level, cache, routeTerrain, streams, true, pavementMode, profileTemplate)) : null,
                    ProfileFailureFiles.footprintSink(this, width, type, materials, slabMaterials));
            if (preparation.segments() != segments) {
                boolean geometryChanged = !preparation.segments().stream().map(RoadSegmentPlacement::middlePos).toList()
                        .equals(segments.stream().map(RoadSegmentPlacement::middlePos).toList());
                segments = preparation.segments();
                if (geometryChanged) {
                    PathFinalizeOps.refreshPlanningSnapshot(level, connection,
                            segments.stream().map(RoadSegmentPlacement::middlePos).toList());
                    LOGGER.info("【纵断面地表绕行通过，进入原有施工校验】 connection={}->{} 站数={}",
                            rawStart, rawEnd, segments.size());
                }
            }
            List<RoadSpan> spans = preparation.spans();
            List<Integer> targetY = preparation.heights();
            InitialGenerationProgressTracker.advanceCurrentRoadTask(680, "road_target_height_ready");
            if (ConnectionDeletionService.shouldAbort(level, connection)) return null;
            List<RoadSpan> protectedGaps = protectedGapSpans(
                    level, connection, segments);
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
            // 收尾计时覆盖冲突修复、连续性整理及施工体积检查。

            // ── 跨度回写（批 2 收尾，用户 2026-11-15 拍板方案 A）──────────────
            // 把 computeTargetY 内部那次联合 DP 判出的桥隧**合并**进 spans。
            //
            // 三个必须说清的点：
            //   ① **merge 不是 replace**：`mergeByModes` 只替换桥隧段，`PROTECTED_GAP`
            //      （穿建筑的路）与 `NETWORK_REUSE`（防双铺）以及 `ROAD_CROSSING`
            //      （跨另一条路，走路口逻辑不是水上桥）全部原样保留。
            //   ② **DP 无解时保持原样**：`consumeStash()` 返回 null ⇒ 什么都不做，
            //      旧判定继续生效 —— 绝不能因为「DP 没算出来」就把桥删掉。
            //   ③ **默认关闭**：`-Droadweaver.spanWriteback=on` 才进来；
            //      关闭时本块零执行、零行为变化，可直接当回退开关用。
            spans = applySpanWriteback(spans, ownerA2d, ownerB2d, "main");
            long planningRepairStartedAt = System.nanoTime();
            RoadData rd = new RoadData(width, type, materials, slabMaterials, segments, spans, targetY, ownerA2d, ownerB2d);
            RoadData constructionRepaired = RoadPathCalculator.repairFinalHeightConflict(
                    rd, level, cache, connection);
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
                segments = rd.roadSegmentList();
                spans = rd.spans();
                targetY = rd.targetY();
                LOGGER.info("【已接受有界施工高度修复】 " + "RoadWeaver accepted bounded construction-feasibility height repair connection={}->{}",
                        rawStart, rawEnd);
            }
            if (persistImmediately && junction != null) {
                rd = junction.connect(level, rd, cache);
                if (ConnectionDeletionService.shouldAbort(level, connection)) return null;
                segments = rd.roadSegmentList();
                spans = rd.spans();
                targetY = rd.targetY();
                // 借道合并可能改写高程，提交前重新修复合并路的施工可行性，避免接缝产生过深挖填。

                RoadData mergedConstructionRepaired = RoadPathCalculator.repairFinalHeightConflict(
                        rd, level, cache, connection);
                if (mergedConstructionRepaired == null) {
                    LOGGER.warn("【路口合并后施工连续性修复失败，拒绝路线】 " + "RoadWeaver rejected merged route because post-junction construction continuity repair failed connection={}->{}",
                            rawStart, rawEnd);
                    LOGGER.warn("【路线被过滤：路口合并后施工连续性修复失败】 " + "RoadWeaver route filtered: reason=post_junction_construction_repair_failed connection={}->{}",
                            rawStart, rawEnd);
                    return null;
                }
                if (mergedConstructionRepaired != rd) {
                    rd = mergedConstructionRepaired;
                    segments = rd.roadSegmentList();
                    spans = rd.spans();
                    targetY = rd.targetY();
                    LOGGER.info("【已接受路口合并后的施工高度修复】 " + "RoadWeaver accepted post-junction construction-feasibility height repair connection={}->{}",
                            rawStart, rawEnd);
                }
            }
            RoadData consistencyInput = rd;
            rd = RoadPlanConsistencyService.reconcile(
                    level, rd, cache, terrain, streams, routeBridgeMinWaterDepth());
            if (rd == null) {
                LOGGER.warn("【最终计划一致性协调失败，拒绝路线】 " + "RoadWeaver rejected route because final plan consistency reconciliation failed connection={}->{}",
                        rawStart, rawEnd);
                LOGGER.warn("【路线被过滤：计划一致性协调失败】 " + "RoadWeaver route filtered: reason=plan_consistency_reconcile_failed connection={}->{}",
                        rawStart, rawEnd);
                RoadPlanningService.rebindGeneratedRouteForRetry(
                        level, connection, consistencyInput, localRetryStep());
                return null;
            }
            // 跨度整理可能暴露洞口、桥面或锁高接缝，再次收敛连续坡度后执行最终校验。

            rd = RoadDataValidator.repairFinalHeightSteps(rd);
            // 水域、结构、路边建筑和存档都必须看到同一条最终道路，包括玩家指定的桥高与隧道。
            rd = buildIntent.apply(rd);
            rd = repairPostprocessedFootprint(rd, cache, terrain, streams);
            segments = rd.roadSegmentList();
            spans = rd.spans();
            targetY = rd.targetY();
            RoadDataValidator.ValidationResult validation = RoadDataValidator.validateFinalRoad(rd);
            if (!validation.valid()) {
                LOGGER.error("【最终道路数据无效，拒绝路线】 " + "RoadWeaver rejected invalid finalized road {} -> {} reason={} index={} pos={} detail={}",
                        rawStart, rawEnd, validation.reason(), validation.index(),
                        validation.position(), validation.detail());
                LOGGER.warn("【路线被过滤：最终道路数据无效】 " + "RoadWeaver route filtered: reason=invalid_finalized_road:{} connection={}->{}",
                        validation.reason(), rawStart, rawEnd);
                RoadPlanningService.rebindGeneratedRouteForRetry(
                        level, connection, rd, localRetryStep());
                return null;
            }
            FinalRoadWaterValidator.ValidationResult waterValidation =
                    FinalRoadWaterValidator.validate(level, rd, cache, streams);
            InitialGenerationProgressTracker.advanceCurrentRoadTask(900, "road_water_validation");
            FinalRoadWaterValidator.Collision waterCollision = waterValidation.collision();
            if (ConnectionDeletionService.shouldAbort(level, connection)) return null;
            if (!waterValidation.safe()) {
                if ("ordinary_construction_in_water".equals(waterValidation.reason())
                        && waterCollision != null
                        && waterCollision.source() != null
                        && waterCollision.source().startsWith("streams_channel")) {
                    RoadData crossed = forceCrossingAtWaterCollision(rd, waterCollision.segmentIndex());
                    if (crossed != rd) {
                        try {
                            var settled = settleProfile(crossed.roadSegmentList(), crossed.spans(), level, cache,
                                    terrain, genConfig, streams);
                            // 最后发现入水时也要重新求坡，标签不能代替甲板；手绘高度意图仍由终验核实。
                            crossed = buildIntent.apply(new RoadData(rd.width(), rd.roadType(), rd.materials(),
                                    rd.slabMaterials(), settled.segments(), settled.spans(), settled.targetY(),
                                    rd.ownerA2dKey(), rd.ownerB2dKey()));
                        } catch (ProfileConflict.Rejected rejected) {
                            LOGGER.debug("【临时过水方案不可接坡】 {}", rejected.conflict());
                            crossed = rd;
                        }
                    }
                    if (crossed != rd) {
                        FinalRoadWaterValidator.ValidationResult crossedValidation =
                                FinalRoadWaterValidator.validate(level, crossed, cache, streams);
                        if (crossedValidation.safe()
                                && RoadDataValidator.validateFinalRoad(crossed).valid()) {
                            SpanType promotedType = crossingTypeAtCollision(
                                    crossed, waterCollision.segmentIndex());
                            rd = crossed;
                            segments = rd.roadSegmentList();
                            spans = rd.spans();
                            targetY = rd.targetY();
                            waterValidation = crossedValidation;
                            waterCollision = null;
                            LOGGER.warn("【河流碰撞已晋级为对应过水类型】 " + "RoadWeaver promoted Streams river collision to {} connection={}->{}",
                                    promotedType, rawStart, rawEnd);
                        }
                    }
                }
                if ("ordinary_construction_in_water".equals(waterValidation.reason())) {
                    RoadData rerouted = tryRiverRepair(rd, cache, terrain, streams);
                    if (rerouted != rd) {
                        // 绕河重新求解了高度和跨度，须对新中心线重新施加此分段的手绘意图。
                        rd = buildIntent.apply(rerouted);
                        segments = rd.roadSegmentList();
                        spans = rd.spans();
                        targetY = rd.targetY();
                        waterValidation = FinalRoadWaterValidator.validate(level, rd, cache, streams);
                        waterCollision = waterValidation.collision();
                    }
                }
                if (automatic && waterCollision != null
                        && FinalRoadWaterValidator.LOADED_SURFACE_WATER.equals(waterCollision.source())) {
                    var observed = CulvertPlanner.crossObserved(rd, shortCrossingMaxWidth(),
                            genConfig.slopeLimitEnabled() ? genConfig.maxSlopeStepPerTwoSegments() : 2,
                            ConfigService.get().bridgeRampSegments(),
                            FinalRoadWaterValidator.loadedWaterProbe(level, rd));
                    if (observed.changed()) {
                        var candidate = observed.road();
                        var geometry = RoadDataValidator.validateFinalRoad(candidate);
                        if (geometry.valid() && RoadPathCalculator.hasBuildableConstructionHeight(candidate, level, cache)) {
                            var checked = FinalRoadWaterValidator.validate(level, candidate, cache, streams);
                            if (checked.safe()) {
                                rd = candidate;
                                segments = rd.roadSegmentList();
                                spans = rd.spans();
                                targetY = rd.targetY();
                                waterValidation = checked;
                                waterCollision = null;
                            }
                            LOGGER.info("【已加载地表水跨越复验】 [ROAD-SURFACE-WATER] connection={}->{} runs={} stations={} safe={} reason={}",
                                    rawStart, rawEnd, observed.runs(), observed.stations(), checked.safe(), checked.reason());
                        } else {
                            LOGGER.info("【已加载地表水跨越不能接坡或全幅施工】 [ROAD-SURFACE-WATER] connection={}->{} runs={} stations={} geometry={}",
                                    rawStart, rawEnd, observed.runs(), observed.stations(), geometry.reason());
                        }
                    } else {
                        LOGGER.info("【已加载地表水跨越未找到可施工的引道】 [ROAD-SURFACE-WATER] connection={}->{} station={}",
                                rawStart, rawEnd, waterCollision.segmentIndex());
                    }
                }
                if ("ordinary_construction_in_water".equals(waterValidation.reason())
                        && waterCollision != null) {
                    // 浅水抬起路面留出过水断面，以免路基填成坝。
                    var roadCfg = ConfigService.get();
                    if (roadCfg != null && roadCfg.culvertEnabled()) {
                        CulvertPlanner.Result culvert = CulvertPlanner.cross(rd,
                                roadCfg.culvertMaxStations(), roadCfg.culvertMaxWaterDepth(),
                                roadCfg.slopeLimitEnabled() ? roadCfg.maxSlopeStepPerTwoSegments() : 2,
                                FinalRoadWaterValidator.probe(level, cache, streams));
                        if (culvert.changed()) {
                            RoadData culverted = culvert.road();
                            if (RoadDataValidator.validateFinalRoad(culverted).valid()) {
                                rd = culverted;
                                segments = rd.roadSegmentList();
                                spans = rd.spans();
                                targetY = rd.targetY();
                                waterValidation = FinalRoadWaterValidator.validate(level, rd, cache, streams);
                                waterCollision = waterValidation.collision();
                                LOGGER.warn("【窄水域已按涵洞方案处理，后续仍须终态校验】 " + "RoadWeaver culverted narrow water connection={}->{} runs={} "
                                                + "stations={} safe={} reason={}",
                                        rawStart, rawEnd, culvert.runs(), culvert.stations(),
                                        waterValidation.safe(), waterValidation.reason());
                            }
                        }
                    }
                }
                if ("ordinary_construction_in_water".equals(waterValidation.reason())
                        && waterCollision != null) {
                    // 同一条路可能碰到多个独立水洼，按实际碰撞逐个保留缺口。
                    RoadData gapped = FinalRoadWaterValidator.retainProtectedGaps(
                            rd, FinalRoadWaterValidator.MAX_PROTECTED_GAP_FALLBACK,
                            candidate -> FinalRoadWaterValidator.validate(level, candidate, cache, streams));
                    if (gapped != null) {
                        rd = gapped;
                        segments = rd.roadSegmentList();
                        spans = rd.spans();
                        targetY = rd.targetY();
                        waterValidation = FinalRoadWaterValidator.validate(level, rd, cache, streams);
                        waterCollision = waterValidation.collision();
                        LOGGER.warn("【保留河流保护缺口和剩余可用路线】 " + "RoadWeaver retained river protection gaps and preserved remaining route "
                                        + "connection={}->{} firstSegment={} pos={} source={}",
                                rawStart, rawEnd, waterCollision == null ? -1 : waterCollision.segmentIndex(),
                                waterCollision == null ? null : waterCollision.position(),
                                waterCollision == null ? null : waterCollision.source());
                    }
                }
            }
            // 自动规划可在定稿前绕开实测流体，手绘路线保留玩家画出的走向。
            if (automatic && !waterValidation.safe()) {
                var detour = LoadedFluidRoadRepair.tryRepair(level, connection, rd, cache, streams, waterValidation);
                if (detour != rd) {
                    rd = detour;
                    segments = rd.roadSegmentList();
                    spans = rd.spans();
                    targetY = rd.targetY();
                    waterValidation = FinalRoadWaterValidator.ValidationResult.success();
                    waterCollision = null;
                }
            }
            if (RoadBuildEvidence.enabled()) LOGGER.info("【路线最终水域校验证据】 " + "{}", RoadBuildEvidence.validation(
                    level.dimension().location().toString(), level.getSeed(), rd,
                    "final-water", waterValidation.safe(), waterValidation.reason()));
            if (!waterValidation.safe()) {
                LOGGER.error("【最终道路入水，拒绝路线】 " + "RoadWeaver rejected finalized road in water {} -> {} reason={} "
                                + "segment={} pos={} targetY={} waterSurfaceY={} bedY={} span={} source={}",
                        rawStart, rawEnd, waterValidation.reason(),
                        waterCollision == null ? -1 : waterCollision.segmentIndex(),
                        waterCollision == null ? null : waterCollision.position(),
                        waterCollision == null ? null : waterCollision.targetY(),
                        waterCollision == null ? null : waterCollision.waterSurfaceY(),
                        waterCollision == null ? null : waterCollision.bedY(),
                        waterCollision == null ? null : waterCollision.activeSpan(),
                        waterCollision == null ? null : waterCollision.source());
                LOGGER.warn("【路线被过滤：最终道路入水】 " + "RoadWeaver route filtered: reason=finalized_road_in_water:{} connection={}->{}",
                        waterValidation.reason(), rawStart, rawEnd);
                RoadPlanningService.rebindGeneratedRouteForRetry(
                        level, connection, rd, localRetryStep());
                return null;
            }
            // 只在撞到真实保护体积后尝试局部绕行，继续使用已采的地形。
            DetailedRoadGenerationStats.recordPlanningRepair(System.nanoTime() - planningRepairStartedAt);
            rd = RoadStructureFinalizer.finish(this, rd, cache, terrain, streams, buildIntent);
            if (rd == null) return null;
            segments = rd.roadSegmentList();
            spans = rd.spans();
            targetY = rd.targetY();
            long persistedFingerprint = 0L;
            // 自动路线在定稿时才比较海底方案，避免之后的桥隧重分类擦掉选中的洞身。
            if (persistImmediately) {
                // 只有自动道路按配置调整半砖平台，手绘路线仍以玩家的目标标高为准。
                var appearance = ConfigService.get().roadAppearance();
                rd = RoadPlanConsistencyService.finalizeTunnelRoles(level, rd, cache, streams,
                        automatic ? candidate -> FinalRoadStructureValidator.validate(level, connection, candidate, cache, streams).safe()
                                : null, appearance.slopeLimitEnabled() ? appearance.maxSlopeStepPerTwoSegments() : -1);
                spans = rd.spans();
                targetY = rd.targetY();
            }
            // 去抖只比较局部备选，失败会交回原路，旧版调坡同样可以使用。
            if (automatic) {
                RoadData qualityInput = rd;
                rd = RoadRouteQualityImprover.improve(qualityInput,
                        candidate -> RoadPathCalculator.rebuildRoadDataFromProfile(qualityInput, candidate, level, cache, connection),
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
                                // 候选的结构快照已切换；失败回退几何时同步恢复原路走廊。
                                if (!accepted) PathFinalizeOps.refreshPlanningSnapshot(level, connection,
                                        qualityInput.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList());
                            }
                        });
            }
            // 流体、结构和洞口修复可能改动首稿，最终返回与发布前再验完整路幅的三维争用。
            if (!legacyProfile) {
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
            }
            segments = rd.roadSegmentList();
            spans = rd.spans();
            targetY = rd.targetY();
            if (persistImmediately) {
                markRoadCorridorPrepared(segments);
            }
            if (!RoadLifecycle.allowsWrites() || ConnectionDeletionService.shouldAbort(level, connection)) return null;
            if (persistImmediately) {
                persistedFingerprint = RoadShardStorage.computeFingerprint(rd);
                boolean published = junction != null ? junction.publish(level, rd, (donorConnection, donor) ->
                        RoadDataValidator.validateForPublication(donor).valid()
                                && RoadPathCalculator.hasBuildableConstructionHeight(donor, level, cache)
                                && FinalRoadWaterValidator.validate(level, donor, cache, streams).safe()
                                && FinalRoadStructureValidator.validate(level, donorConnection, donor, cache, streams).safe())
                        : RoadShardStorage.addRoadsDetailed(level, List.of(rd)).acceptedRoads().contains(persistedFingerprint);
                if (!published) return null;
                if (ConnectionDeletionService.shouldAbort(level, connection)) {
                    RoadShardStorage.deleteRoad(level, persistedFingerprint);
                    return null;
                }
            }
            if (persistImmediately) PlannedPathCache.discard(level, connection);

            if (persistImmediately) {
                try {
                    long roadsideStructuresStartedAt = System.nanoTime();
                    RoadsideStructurePrecomputer.precomputeStructures(
                            level, segments, spans, width, cache, terrain, random, targetY);
                    if (ConnectionDeletionService.shouldAbort(level, connection)) {
                        RoadShardStorage.deleteRoad(level, persistedFingerprint);
                        return null;
                    }
                    DetailedRoadGenerationStats.recordRoadsideStructure(
                            System.nanoTime() - roadsideStructuresStartedAt);
                    long roadsideVillagesStartedAt = System.nanoTime();
                    RoadsideVillagePrecomputer.precomputeVillages(
                            level, segments, spans, width, cache, terrain, random, targetY);
                    if (ConnectionDeletionService.shouldAbort(level, connection)) {
                        RoadShardStorage.deleteRoad(level, persistedFingerprint);
                        return null;
                    }
                    DetailedRoadGenerationStats.recordRoadsideVillage(
                            System.nanoTime() - roadsideVillagesStartedAt);
                } catch (RuntimeException roadsideFailure) {
                    TaskFailures.rethrowIfCancelledOrFatal(roadsideFailure);
                    LOGGER.error("【道路已持久化，失败的沿路内容已跳过】 " + "RoadWeaver persisted road but skipped failed roadside content {} -> {}",
                            rawStart, rawEnd, roadsideFailure);
                }
            }
            completed = true;
            // 规划通过仍未证明区块施工完成，后者由PathFeature单独发布结案。
            if (RoadBuildEvidence.enabled()) LOGGER.info("【路线终态校验通过；尚不代表方块竣工】 " + "{}", RoadBuildEvidence.validation(
                    level.dimension().location().toString(), level.getSeed(), rd, "validated", true, "accepted"));
            LOGGER.info("【道路计划已通过校验】 " + "RoadWeaver route PLANNED_OK connection={}->{} stations={} spans={} {}",
                    rawStart, rawEnd, rd.roadSegmentList().size(), rd.spans().size(), summarizeSpans(rd.spans()));
            // 每条定稿道路记录质量指标，每十条输出一次会话汇总。

            RoadQualityMetrics.record(rd, rawStart, rawEnd);
            RoadBuildEvidence.logSpecIntegrity(rd, rawStart, rawEnd);
            return rd;
        } finally {
            if (terrain != null) terrain.dispose();
            cache.clear();
            DetailedRoadGenerationStats.recordRoad(System.nanoTime() - roadStartedAt, completed);
            DetailedRoadGenerationStats.logRouteTiming();
        }
    }

    private RoadData repairPostprocessedFootprint(RoadData road, TerrainSamplingCache cache,
            PathTerrainField terrain, StreamsReflowingCompat.SamplingSession streams) {
        if (!automatic || ProfileSolverMode.fromProperty() == ProfileSolverMode.LEGACY) return road;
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
                (line, station, conflict, accept) -> ProfileSurfaceRepair.trySurface(line, station, conflict, prepared.width(),
                        level, connection, cache, genConfig.pathfinding(), accept),
                ProfileFailureFiles.footprintSink(this, prepared));
        if (repaired == road) return road;
        var physical = applySpanWriteback(repaired.spans(), prepared.ownerA2dKey(), prepared.ownerB2dKey(), "post-footprint");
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

        List<RoadSpan> newSpans = PathSpanExtractor.extractSpans(
                rebuilt, level, cache, terrain, streams, routeBridgeMinWaterDepth());
        List<Integer> newTargetY = computeTargetY(level, rebuilt, newSpans, cache, terrain, genConfig, streams);
        newSpans = PathSpanExtractor.refineTunnelSpans(newSpans, rebuilt, newTargetY, level, cache);
        RoadData candidate = new RoadData(road.width(), road.roadType(), road.materials(),
                road.slabMaterials(), rebuilt, newSpans, newTargetY,
                road.ownerA2dKey(), road.ownerB2dKey());
        candidate = RoadDataValidator.repairFinalHeightSteps(
                RoadDataValidator.normalizeDuplicateJunctions(candidate));
        return RoadDataValidator.validateFinalRoad(candidate).valid() ? candidate : road;
    }

    /** 同一轮定稿的站点、物理跨度和目标高程。 */
    record SettledProfile(List<RoadSegmentPlacement> segments, List<RoadSpan> spans, List<Integer> targetY) {
    }

    /** 统一从最终站点和目标剖面提取物理跨度，避免两处不同输入口径。 */
    List<RoadSpan> extractPhysicalSpans(List<RoadSegmentPlacement> segments, ServerLevel level,
                                                TerrainSamplingCache cache, PathTerrainField terrain,
                                                StreamsReflowingCompat.SamplingSession streams) {
        return PathSpanExtractor.extractSpans(segments, level, cache, terrain, streams,
                routeBridgeMinWaterDepth());
    }

    /** 初稿和局部改线重新提取水域与隧道许可，不能把旧线的跨度直接贴到新线。 */
    private RoadProfileRecovery.Profile solveInitialProfile(List<RoadSegmentPlacement> segments, ServerLevel level,
            TerrainSamplingCache cache, PathTerrainField terrain, StreamsReflowingCompat.SamplingSession streams,
            boolean allowSteepApproach, PavementMode pavementMode, RoadData template) {
        // 局部高山搜索交出的整格段也属于规划候选，许可随具体站点进入后续求解和终验。
        allowSteepApproach = allowsSteepApproach(level)
                && (allowSteepApproach || segments.stream().anyMatch(RoadSegmentPlacement::steepGrade));
        return EarlyTunnelProfileRecovery.solve(this, segments, level, cache, terrain, streams,
                allowSteepApproach, pavementMode, template,
                automatic && ProfileSolverMode.fromProperty() == ProfileSolverMode.DP);
    }

    /** 初稿与桥头共用结算口径；两阶段输入跨度不同，仍须各自求坡并细化洞段。 */
    SettledProfile settleProfile(List<RoadSegmentPlacement> segments, List<RoadSpan> spans,
                                         ServerLevel level, TerrainSamplingCache cache,
                                         PathTerrainField terrain, RoadGenerationConfig genConfig,
                                         StreamsReflowingCompat.SamplingSession streams) {
        List<RoadSpan> mutable = new ArrayList<>(spans);
        boolean steep = allowsSteepApproach(level) && segments.stream().anyMatch(RoadSegmentPlacement::steepGrade);
        List<Integer> profile = computeTargetY(level, segments, mutable, cache, terrain, genConfig, streams, steep);
        List<RoadSpan> refined = PathSpanExtractor.refineTunnelSpans(mutable, segments, profile, level, cache);
        var planned = steep ? RoadProfileRecovery.markSteepStations(segments, profile)
                : RoadProfileRecovery.retainPermittedSteepStations(segments, profile);
        return new SettledProfile(planned, refined, profile);
    }

    /** 初稿与桥头重算使用同一资格，候选标记本身不能替代主路接点和跳步净空检查。 */
    private boolean allowsSteepApproach(ServerLevel level) {
        return automatic && genConfig.tunnelClearHeight() >= 3 && ConfigService.get().roadClearHeight() >= 3
                && TargetYComputation.plannedJunctionEnd(level, connection) == null;
    }

    List<Integer> computeTargetY(ServerLevel level, List<RoadSegmentPlacement> segments,
                                 List<RoadSpan> spans, TerrainSamplingCache cache,
                                 PathTerrainField terrain,
                                 RoadGenerationConfig cfg,
                                 StreamsReflowingCompat.SamplingSession streams) {
        return computeTargetY(level, segments, spans, cache, terrain, cfg, streams, false);
    }

    private List<Integer> computeTargetY(ServerLevel level, List<RoadSegmentPlacement> segments,
                                 List<RoadSpan> spans, TerrainSamplingCache cache, PathTerrainField terrain,
                                 RoadGenerationConfig cfg, StreamsReflowingCompat.SamplingSession streams,
                                 boolean allowSteepApproach) {
        return computeTargetY(level, segments, spans, cache, terrain, cfg, streams, allowSteepApproach,
                java.util.function.UnaryOperator.identity());
    }

    List<Integer> computeTargetY(ServerLevel level, List<RoadSegmentPlacement> segments,
                                 List<RoadSpan> spans, TerrainSamplingCache cache, PathTerrainField terrain,
                                 RoadGenerationConfig cfg, StreamsReflowingCompat.SamplingSession streams,
                                 boolean allowSteepApproach, java.util.function.UnaryOperator<List<RoadSpan>> sections) {
        return TargetYComputation.computeTargetY(level, segments, spans, cache, terrain, cfg, streams,
                connection, routeBridgeMinWaterDepth(),
                DetailedRoadGenerationStats::recordProfileWindow, DetailedRoadGenerationStats::recordProfileDp, allowSteepApproach,
                // 物理选址仍经原入口，剖面内核只消费逐站隧道权限，避免反向依赖采样与几何实现。
                preview -> RoadSpanProfileOps.excavationMask(
                        segments.stream().map(RoadSegmentPlacement::middlePos).toList(),
                        sections.apply(PathSpanExtractor.refineTunnelSpans(spans, segments, preview, level, cache))));
    }

    /** AUTO偏桥仅放宽本连接水深阈值，跨度提取继续使用全局桥模式。 */
    int routeBridgeMinWaterDepth() {
        return RouteProfileTendency.effectiveMode(connection)
                == PlanningConfig.TerrainProfileMode.BRIDGE_FIRST
                ? 1
                : genConfig.bridgeMinWaterDepth();
    }

    /** 真实结构与出生点入口共享地表锁高；未知端点另行协商，索引优化须覆盖快照全部变更入口。 */
    record SpanRange(int start, int end, SpanType type) {
    }

    /** 重绑时用局部修复精度保存走廊，后续窗口才能按同一键复用。 */
    int localRetryStep() {
        return genConfig.pathfinding().localRepairGridStep();
    }

}
