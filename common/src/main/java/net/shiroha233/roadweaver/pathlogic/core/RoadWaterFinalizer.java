/* 文件职责：处理最终水域碰撞、短跨、涵洞及局部绕水，交回同一份终态道路。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.generation.ConnectionDeletionService;
import net.shiroha233.roadweaver.runtime.ConnectionRecoveryBudget;
import net.shiroha233.roadweaver.runtime.progress.SamplingTelemetry;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner;
import net.shiroha233.roadweaver.pathlogic.metrics.RoadBuildEvidence;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadWaterValidator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.planning.RoadPlanningService;
import net.shiroha233.roadweaver.util.TaskFailures;

import static net.shiroha233.roadweaver.pathlogic.core.Road.LOGGER;

final class RoadWaterFinalizer {
    private RoadWaterFinalizer() {}

    static RoadData finish(Road owner, RoadData rd, TerrainSamplingCache cache, PathTerrainField terrain,
            StreamsReflowingCompat.SamplingSession streams, boolean automatic,
            UnaryOperator<RoadData> buildIntent) {
        return new WaterRepair(owner, rd, cache, terrain, streams, automatic, buildIntent).run();
    }

    /** 绕行不能接坡时，恢复原走廊，让短跨、涵洞和流体修复继续使用原碰撞位置。 */
    static RoadData tryDetour(RoadData original, Supplier<RoadData> solve, Runnable restore) {
        RoadData result = original;
        try {
            result = solve.get();
        } catch (ProfileConflict.Rejected rejected) {
            TaskFailures.throwIfInterrupted();
            LOGGER.debug("【绕河未能接坡，继续尝试原线过水】 {}", rejected.conflict());
        } finally {
            if (result == original) restore.run();
        }
        return result;
    }

    /** 一条道路共用同一份配置快照、当前路线及水域校验结果。 */
    private static final class WaterRepair {
        private final Road owner;
        private final TerrainSamplingCache cache;
        private final PathTerrainField terrain;
        private final StreamsReflowingCompat.SamplingSession streams;
        private final boolean automatic;
        private final UnaryOperator<RoadData> buildIntent;
        private final ServerLevel level;
        private final StructureConnection connection;
        private final ModConfig roadCfg;
        private final BlockPos rawStart;
        private final BlockPos rawEnd;
        private RoadData rd;
        private FinalRoadWaterValidator.ValidationResult waterValidation;
        private FinalRoadWaterValidator.Collision waterCollision;

        private WaterRepair(Road owner, RoadData rd, TerrainSamplingCache cache, PathTerrainField terrain,
                StreamsReflowingCompat.SamplingSession streams, boolean automatic,
                UnaryOperator<RoadData> buildIntent) {
            this.owner = owner;
            this.rd = rd;
            this.cache = cache;
            this.terrain = terrain;
            this.streams = streams;
            this.automatic = automatic;
            this.buildIntent = buildIntent;
            this.level = owner.level;
            this.connection = owner.connection;
            this.roadCfg = ConfigService.captureRouteSettings();
            this.rawStart = connection.from();
            this.rawEnd = connection.to();
            this.waterValidation = FinalRoadWaterValidator.validate(level, rd, cache, streams);
            this.waterCollision = waterValidation.collision();
        }

        private RoadData run() {
            SamplingTelemetry.advanceCurrentRoadTask(900, "road_water_validation");
            if (ConnectionDeletionService.shouldAbort(level, connection)) return null;
            if (!waterValidation.safe()) {
                promoteStreamCrossing();
                tryRiverRepair();
                tryObservedCrossing();
                tryCulvert();
            }
            // 每轮必须新增保护缺口或完成绕行，后一阶段始终沿用前一阶段已经验过的局部进展。
            for (int pass = 0; !waterValidation.safe() && pass < rd.roadSegmentList().size()
                    && ConnectionRecoveryBudget.hasTime(); pass++) {
                TaskFailures.throwIfInterrupted();
                RoadData before = rd;
                retainProtectedGaps();
                tryLoadedFluidRepair();
                if (rd == before) break;
            }
            recordValidation();
            return waterValidation.safe() ? rd : rejectRoad();
        }

        private void promoteStreamCrossing() {
            if (!"ordinary_construction_in_water".equals(waterValidation.reason())
                    || waterCollision == null || waterCollision.source() == null
                    || !waterCollision.source().startsWith("streams_channel")) return;
            RoadData crossed = RoadCrossingOps.forceCrossingAtWaterCollision(rd, waterCollision.segmentIndex());
            if (crossed != rd) {
                try {
                    var settled = owner.settleProfile(crossed.roadSegmentList(), crossed.spans(), level, cache,
                            terrain, streams);
                    // 最后发现入水时也要重新求坡，标签不能代替甲板；手绘高度意图仍由终验核实。
                    crossed = buildIntent.apply(new RoadData(rd.width(), rd.roadType(), rd.materials(),
                            rd.slabMaterials(), settled.segments(), settled.spans(), settled.targetY(),
                            rd.ownerA2dKey(), rd.ownerB2dKey()));
                } catch (ProfileConflict.Rejected rejected) {
                    LOGGER.debug("【临时过水方案不可接坡】 {}", rejected.conflict());
                    crossed = rd;
                }
            }
            if (crossed == rd) return;
            var crossedValidation = FinalRoadWaterValidator.validate(level, crossed, cache, streams);
            if (!crossedValidation.safe() || !RoadDataValidator.validateFinalRoad(crossed).valid()
                    || !RoadPathCalculator.hasBuildableConstructionHeight(crossed, level, cache)) return;
            SpanType promotedType = RoadCrossingOps.crossingTypeAtCollision(crossed, waterCollision.segmentIndex());
            rd = crossed;
            waterValidation = crossedValidation;
            waterCollision = null;
            LOGGER.warn("【河流碰撞已晋级为对应过水类型】 " + "RoadWeaver promoted Streams river collision to {} connection={}->{}",
                    promotedType, rawStart, rawEnd);
        }

        private void tryRiverRepair() {
            if (!automatic || !"ordinary_construction_in_water".equals(waterValidation.reason())) return;
            RoadData rerouted = owner.tryRiverRepair(rd, cache, terrain, streams);
            if (rerouted == rd) return;
            // 绕河重新求解了高度和跨度，须对新中心线重新施加此分段的手绘意图。
            rd = buildIntent.apply(rerouted);
            waterValidation = FinalRoadWaterValidator.validate(level, rd, cache, streams);
            waterCollision = waterValidation.collision();
        }

        private void tryObservedCrossing() {
            if (!automatic || waterCollision == null
                    || !FinalRoadWaterValidator.LOADED_SURFACE_WATER.equals(waterCollision.source())) return;
            var limits = new CulvertPlanner.CrossingLimits(roadCfg.planning().shortCrossingMaxWidthBlocks(),
                    roadCfg.bridgeUseBuoysInstead() ? 0 : roadCfg.bridgeMaxLengthBlocks(), roadCfg.bridgeDeckClearance());
            var observed = CulvertPlanner.crossObserved(rd, limits,
                    owner.genConfig.slopeLimitEnabled() ? owner.genConfig.maxSlopeStepPerTwoSegments() : 2,
                    owner.genConfig.bridgeRampSegments(),
                    FinalRoadWaterValidator.loadedWaterProbe(level, rd));
            if (!observed.changed()) {
                LOGGER.info("【已加载地表水跨越未找到可施工的引道】 [ROAD-SURFACE-WATER] connection={}->{} station={}",
                        rawStart, rawEnd, waterCollision.segmentIndex());
                return;
            }
            var candidate = observed.road();
            var geometry = RoadDataValidator.validateFinalRoad(candidate);
            if (!geometry.valid() || !RoadPathCalculator.hasBuildableConstructionHeight(candidate, level, cache)) {
                LOGGER.info("【已加载地表水跨越不能接坡或全幅施工】 [ROAD-SURFACE-WATER] connection={}->{} runs={} stations={} geometry={}",
                        rawStart, rawEnd, observed.runs(), observed.stations(), geometry.reason());
                return;
            }
            var checked = FinalRoadWaterValidator.validate(level, candidate, cache, streams);
            if (checked.safe()) {
                rd = candidate;
                waterValidation = checked;
                waterCollision = null;
            }
            LOGGER.info("【已加载地表水跨越复验】 [ROAD-SURFACE-WATER] connection={}->{} runs={} stations={} safe={} reason={}",
                    rawStart, rawEnd, observed.runs(), observed.stations(), checked.safe(), checked.reason());
        }

        private void tryCulvert() {
            if (!"ordinary_construction_in_water".equals(waterValidation.reason()) || waterCollision == null
                    || !roadCfg.culvertEnabled()) return;
            CulvertPlanner.Result culvert = CulvertPlanner.cross(rd,
                    roadCfg.culvertMaxStations(), roadCfg.culvertMaxWaterDepth(),
                    owner.genConfig.slopeLimitEnabled() ? owner.genConfig.maxSlopeStepPerTwoSegments() : 2,
                    roadCfg.planning().shortCrossingMaxWidthBlocks(),
                    FinalRoadWaterValidator.probe(level, cache, streams));
            if (!culvert.changed() || !RoadDataValidator.validateFinalRoad(culvert.road()).valid()
                    || !RoadPathCalculator.hasBuildableConstructionHeight(culvert.road(), level, cache)) return;
            rd = culvert.road();
            waterValidation = FinalRoadWaterValidator.validate(level, rd, cache, streams);
            waterCollision = waterValidation.collision();
            LOGGER.warn("【窄水域已按涵洞方案处理，后续仍须终态校验】 " + "RoadWeaver culverted narrow water connection={}->{} runs={} "
                            + "stations={} safe={} reason={}",
                    rawStart, rawEnd, culvert.runs(), culvert.stations(),
                    waterValidation.safe(), waterValidation.reason());
        }

        private void retainProtectedGaps() {
            if (!FinalRoadWaterValidator.canRetainProtectedGap(waterValidation) || waterCollision == null) return;
            // 同一条路可能碰到多个独立水洼，按实际碰撞逐个保留缺口。
            var originalCollision = waterCollision;
            RoadData gapped = FinalRoadWaterValidator.retainProtectedGapProgress(
                    rd, rd.roadSegmentList().size(),
                    candidate -> FinalRoadWaterValidator.validate(level, candidate, cache, streams));
            if (gapped == null || !RoadPathCalculator.hasBuildableConstructionHeight(gapped, level, cache)) return;
            rd = gapped;
            waterValidation = FinalRoadWaterValidator.validate(level, rd, cache, streams);
            waterCollision = waterValidation.collision();
            LOGGER.warn("【保留河流保护缺口和剩余可用路线】 " + "RoadWeaver retained river protection gaps and preserved remaining route "
                            + "connection={}->{} firstSegment={} pos={} source={}",
                    rawStart, rawEnd, originalCollision.segmentIndex(),
                    originalCollision.position(), originalCollision.source());
        }

        private void tryLoadedFluidRepair() {
            // 自动规划可在定稿前绕开实测流体，手绘路线保留玩家画出的走向。
            if (!automatic || waterValidation.safe()) return;
            var detour = LoadedFluidRoadRepair.tryRepair(level, connection, rd, cache, streams, waterValidation);
            if (detour == rd) return;
            rd = detour;
            // 有害流体留缺可能仍剩普通涉水，必须保留真实拒因再交回下一轮。
            waterValidation = FinalRoadWaterValidator.validate(level, rd, cache, streams);
            waterCollision = waterValidation.collision();
        }

        private void recordValidation() {
            if (RoadBuildEvidence.enabled()) LOGGER.info("【路线最终水域校验证据】 " + "{}", RoadBuildEvidence.validation(
                    level.dimension().location().toString(), level.getSeed(), rd,
                    "final-water", waterValidation.safe(), waterValidation.reason()));
        }

        private RoadData rejectRoad() {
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
    }
}
