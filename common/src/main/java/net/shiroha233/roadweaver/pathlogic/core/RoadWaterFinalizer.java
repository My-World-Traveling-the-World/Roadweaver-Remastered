/* 文件职责：处理最终水域碰撞、短跨、涵洞及局部绕水，交回同一份终态道路。 */
package net.shiroha233.roadweaver.pathlogic.core;

import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.generation.ConnectionDeletionService;
import net.shiroha233.roadweaver.generation.progress.InitialGenerationProgressTracker;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner;
import net.shiroha233.roadweaver.pathlogic.metrics.RoadBuildEvidence;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadWaterValidator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.planning.RoadPlanningService;
import static net.shiroha233.roadweaver.pathlogic.core.Road.LOGGER;

final class RoadWaterFinalizer {
    private RoadWaterFinalizer() {}

    static RoadData finish(Road owner, RoadData rd, TerrainSamplingCache cache, PathTerrainField terrain,
            StreamsReflowingCompat.SamplingSession streams, boolean automatic,
            java.util.function.UnaryOperator<RoadData> buildIntent) {
        var level = owner.level;
        var connection = owner.connection;
        var genConfig = owner.genConfig;
        var roadCfg = ConfigService.get().snapshot();
        var rawStart = connection.from();
        var rawEnd = connection.to();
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
                RoadData crossed = RoadCrossingOps.forceCrossingAtWaterCollision(rd, waterCollision.segmentIndex());
                if (crossed != rd) {
                    try {
                        var settled = owner.settleProfile(crossed.roadSegmentList(), crossed.spans(), level, cache,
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
                        SpanType promotedType = RoadCrossingOps.crossingTypeAtCollision(
                                crossed, waterCollision.segmentIndex());
                        rd = crossed;

                        waterValidation = crossedValidation;
                        waterCollision = null;
                        LOGGER.warn("【河流碰撞已晋级为对应过水类型】 " + "RoadWeaver promoted Streams river collision to {} connection={}->{}",
                                promotedType, rawStart, rawEnd);
                    }
                }
            }
            if ("ordinary_construction_in_water".equals(waterValidation.reason())) {
                RoadData rerouted = owner.tryRiverRepair(rd, cache, terrain, streams);
                if (rerouted != rd) {
                    // 绕河重新求解了高度和跨度，须对新中心线重新施加此分段的手绘意图。
                    rd = buildIntent.apply(rerouted);

                    waterValidation = FinalRoadWaterValidator.validate(level, rd, cache, streams);
                    waterCollision = waterValidation.collision();
                }
            }
            if (automatic && waterCollision != null
                    && FinalRoadWaterValidator.LOADED_SURFACE_WATER.equals(waterCollision.source())) {
                var observed = CulvertPlanner.crossObserved(rd, RoadSpanProfileOps.shortCrossingMaxWidth(),
                        genConfig.slopeLimitEnabled() ? genConfig.maxSlopeStepPerTwoSegments() : 2,
                        genConfig.bridgeRampSegments(),
                        FinalRoadWaterValidator.loadedWaterProbe(level, rd));
                if (observed.changed()) {
                    var candidate = observed.road();
                    var geometry = RoadDataValidator.validateFinalRoad(candidate);
                    if (geometry.valid() && RoadPathCalculator.hasBuildableConstructionHeight(candidate, level, cache)) {
                        var checked = FinalRoadWaterValidator.validate(level, candidate, cache, streams);
                        if (checked.safe()) {
                            rd = candidate;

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
                if (roadCfg.culvertEnabled()) {
                    CulvertPlanner.Result culvert = CulvertPlanner.cross(rd,
                            roadCfg.culvertMaxStations(), roadCfg.culvertMaxWaterDepth(),
                            genConfig.slopeLimitEnabled() ? genConfig.maxSlopeStepPerTwoSegments() : 2,
                            FinalRoadWaterValidator.probe(level, cache, streams));
                    if (culvert.changed()) {
                        RoadData culverted = culvert.road();
                        if (RoadDataValidator.validateFinalRoad(culverted).valid()) {
                            rd = culverted;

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
                    level, connection, rd, owner.localRetryStep());
            return null;
        }
        return rd;
    }
}
