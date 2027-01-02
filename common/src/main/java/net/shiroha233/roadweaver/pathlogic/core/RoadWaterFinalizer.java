/* 文件职责：处理最终水域碰撞、短跨、涵洞及局部绕水，交回同一份终态道路。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.function.Predicate;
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
            result = ProfileCandidateScope.gradeTrial(solve, candidate -> candidate != original);
        } catch (ProfileConflict.Rejected rejected) {
            TaskFailures.throwIfInterrupted();
            LOGGER.debug("【绕河未能接坡，继续尝试原线过水】 {}", rejected.conflict());
        } finally {
            if (result == original) restore.run();
        }
        return result;
    }

    /** 临时过水的求坡许可只随通过水验、几何和全幅施工检查的候选一起提交。 */
    static RoadData tryStreamCrossing(RoadData original, int station, UnaryOperator<RoadData> settle,
            FinalRoadWaterValidator.WaterValidation water, Predicate<RoadData> buildable) {
        var crossed = RoadCrossingOps.forceCrossingAtWaterCollision(original, station);
        if (crossed == original) return original;
        return ProfileCandidateScope.gradeTrial(() -> {
            RoadData candidate;
            try {
                candidate = settle.apply(crossed);
            } catch (ProfileConflict.Rejected rejected) {
                TaskFailures.throwIfInterrupted();
                LOGGER.debug("【临时过水方案不可接坡】 {}", rejected.conflict());
                return original;
            }
            if (candidate == original || !water.validate(candidate).safe()
                    || !RoadDataValidator.validateFinalRoad(candidate).valid() || !buildable.test(candidate)) return original;
            return candidate;
        }, candidate -> candidate != original);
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
                tryWaterSpans();
                promoteStreamCrossing();
                var beforeDetour = rd;
                tryRiverRepair();
                if (rd != beforeDetour) tryWaterSpans();
            }
            // 搜索超时仍可一次收集剩余水站并复验干路。只有继续寻找绕行才消耗搜索额度。
            for (int pass = 0; !waterValidation.safe() && pass < rd.roadSegmentList().size(); pass++) {
                TaskFailures.throwIfInterrupted();
                RoadData before = rd;
                retainProtectedGaps();
                if (waterValidation.safe() || !ConnectionRecoveryBudget.hasTime()) break;
                tryLoadedFluidRepair();
                if (rd == before) break;
            }
            recordValidation();
            return waterValidation.safe() ? rd : rejectRoad();
        }

        private void promoteStreamCrossing() {
            if (!"ordinary_construction_in_water".equals(waterValidation.reason())
                    || waterCollision == null || waterCollision.source() == null
                    || waterCollision.activeSpan() != null
                    || !waterCollision.source().startsWith("streams_channel")) return;
            RoadData crossed = tryStreamCrossing(rd, waterCollision.segmentIndex(), candidate -> {
                var settled = owner.settleProfile(candidate.roadSegmentList(), candidate.spans(), level, cache,
                        terrain, streams);
                // 最后发现入水时也要重新求坡，标签不能代替甲板；手绘高度意图仍由终验核实。
                return buildIntent.apply(new RoadData(rd.width(), rd.roadType(), rd.materials(),
                        rd.slabMaterials(), settled.segments(), settled.spans(), settled.targetY(),
                        rd.ownerA2dKey(), rd.ownerB2dKey()));
            }, candidate -> FinalRoadWaterValidator.validate(level, candidate, cache, streams),
                    candidate -> RoadPathCalculator.hasBuildableConstructionHeight(candidate, level, cache));
            if (crossed == rd) return;
            SpanType promotedType = RoadCrossingOps.crossingTypeAtCollision(crossed, waterCollision.segmentIndex());
            rd = crossed;
            waterValidation = FinalRoadWaterValidator.ValidationResult.success();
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

        private void tryWaterSpans() {
            if (waterCollision == null || !"ordinary_construction_in_water".equals(waterValidation.reason())) return;
            if (automatic && FinalRoadWaterValidator.LOADED_SURFACE_WATER.equals(waterCollision.source())) {
                tryCrossing(FinalRoadWaterValidator.loadedWaterProbe(level, rd), true);
                if (waterValidation.safe()) return;
            }
            boolean allowCrossing = automatic && roadCfg.bridgeEnabled() && !roadCfg.bridgeUseBuoysInstead();
            boolean allowCulvert = roadCfg.culvertEnabled();
            if (!allowCrossing && !allowCulvert) return;
            var probe = FinalRoadWaterValidator.probe(level, cache, streams);
            if (allowCulvert && allowCrossing) probe = sharedTerrainWater(probe);
            if (allowCulvert) tryCulvert(probe);
            if (allowCrossing && waterCollision != null && "ordinary_construction_in_water".equals(waterValidation.reason())
                    && !FinalRoadWaterValidator.LOADED_SURFACE_WATER.equals(waterCollision.source())) {
                tryCrossing(probe, false);
            }
        }

        /** 涵洞和补跨共用本次精采列。现场流体依赖路面高度，始终由独立探针读取。 */
        private static CulvertPlanner.Probe sharedTerrainWater(CulvertPlanner.Probe source) {
            var columns = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<CulvertPlanner.Water>();
            return (x, z) -> {
                long key = BlockPos.asLong(x, 0, z);
                var column = columns.get(key);
                if (column == null) {
                    column = source.at(x, z);
                    columns.put(key, column);
                }
                return column;
            };
        }

        private void tryCrossing(CulvertPlanner.Probe probe, boolean observed) {
            var limits = new CulvertPlanner.CrossingLimits(roadCfg.planning().shortCrossingMaxWidthBlocks(),
                    roadCfg.bridgeUseBuoysInstead() ? 0 : roadCfg.bridgeMaxLengthBlocks(), roadCfg.bridgeDeckClearance());
            int perTwo = owner.genConfig.slopeLimitEnabled() ? owner.genConfig.maxSlopeStepPerTwoSegments() : 2;
            int ramp = owner.genConfig.bridgeRampSegments();
            var crossing = observed ? CulvertPlanner.crossObserved(rd, limits, perTwo, ramp, probe)
                    : CulvertPlanner.crossSampled(rd, limits, perTwo, ramp, probe);
            if (!crossing.changed()) {
                LOGGER.info("【已加载地表水跨越未找到可施工的引道】 [ROAD-SURFACE-WATER] connection={}->{} station={}",
                        rawStart, rawEnd, waterCollision.segmentIndex());
                return;
            }
            var candidate = crossing.road();
            var geometry = RoadDataValidator.validateFinalRoad(candidate);
            if (!geometry.valid() || !RoadPathCalculator.hasBuildableConstructionHeight(candidate, level, cache)) {
                LOGGER.info("【已加载地表水跨越不能接坡或全幅施工】 [ROAD-SURFACE-WATER] connection={}->{} runs={} stations={} geometry={}",
                        rawStart, rawEnd, crossing.runs(), crossing.stations(), geometry.reason());
                return;
            }
            var checked = FinalRoadWaterValidator.validate(level, candidate, cache, streams);
            // 同一路线可有多处水带。已复验的跨越不能因为后方另一处仍需处理而整批丢弃。
            if (checked.safe() || crossingAdvanced(waterCollision, checked)) {
                rd = candidate;
                waterValidation = checked;
                waterCollision = checked.collision();
            }
            LOGGER.info("【地表水跨越复验】 [ROAD-SURFACE-WATER] connection={}->{} source={} runs={} stations={} safe={} reason={}",
                    rawStart, rawEnd, observed ? "loaded" : "sampled", crossing.runs(), crossing.stations(),
                    checked.safe(), checked.reason());
        }

        private void tryCulvert(CulvertPlanner.Probe probe) {
            CulvertPlanner.Result culvert = CulvertPlanner.cross(rd,
                    roadCfg.culvertMaxStations(), roadCfg.culvertMaxWaterDepth(),
                    owner.genConfig.slopeLimitEnabled() ? owner.genConfig.maxSlopeStepPerTwoSegments() : 2,
                    roadCfg.planning().shortCrossingMaxWidthBlocks(), probe);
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
            // 同一轮扫描收集全路幅普通水站，保留其余可用路段，再沿用末次完整复验结果。
            var originalCollision = waterCollision;
            var recovery = FinalRoadWaterValidator.recoverProtectedGaps(level, rd, cache, streams);
            RoadData gapped = recovery == null ? null : recovery.road();
            if (gapped == null || !RoadPathCalculator.hasBuildableConstructionHeight(gapped, level, cache)) return;
            rd = gapped;
            waterValidation = recovery.validation();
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

    static boolean crossingAdvanced(FinalRoadWaterValidator.Collision before,
            FinalRoadWaterValidator.ValidationResult checked) {
        var next = checked.collision();
        return next != null && "ordinary_construction_in_water".equals(checked.reason())
                && next.segmentIndex() > before.segmentIndex();
    }
}
