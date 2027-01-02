/* 文件职责：按绕行后的实际施工体积复验，多处建筑未全部绕开时保留缺口更少的走廊。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.sub.RoadGenerationConfig;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.generation.ConnectionDeletionService;
import net.shiroha233.roadweaver.generation.DetailedRoadGenerationStats;
import net.shiroha233.roadweaver.runtime.progress.SamplingTelemetry;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathlogic.construction.RoadConstructionVolumePlanner;
import net.shiroha233.roadweaver.pathlogic.metrics.RoadBuildEvidence;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathFinalizeOps;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator;
import net.shiroha233.roadweaver.pathlogic.structures.ProtectedGapEvaluator;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import net.shiroha233.roadweaver.pathlogic.structures.StructureOwnerKey;
import net.shiroha233.roadweaver.pathlogic.tunnel.HalfOpenTunnelRecovery;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadStructureValidator;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadWaterValidator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.planning.RoadPlanningService;
import net.shiroha233.roadweaver.util.RoadPlanningTimeoutException;
import net.shiroha233.roadweaver.util.TaskFailures;

import static net.shiroha233.roadweaver.pathlogic.core.Road.LOGGER;

final class RoadStructureFinalizer {
    private RoadStructureFinalizer() {}

    static RoadData finish(Road owner, RoadData rd, TerrainSamplingCache cache, PathTerrainField terrain,
            StreamsReflowingCompat.SamplingSession streams, UnaryOperator<RoadData> buildIntent) {
        return new StructureRepair(owner, rd, cache, terrain, streams, buildIntent).run();
    }

    /** 后一处绕行失败时，前一处已绕开的建筑不应重新变成缺口。两稿按各自站序复核。 */
    static RoadData recoverCorridor(RoadData original, RoadData detour, UnaryOperator<RoadData> recover) {
        RoadData repaired = recover.apply(detour);
        if (original == detour || repaired != null
                && ProtectedGapEvaluator.repairableGapMetrics(repaired).ranges().isEmpty()) return repaired;
        RoadData fallback = recover.apply(original);
        if (repaired == null) return fallback;
        if (fallback == null) return repaired;
        return ProtectedGapEvaluator.repairableGapMetrics(fallback)
                .leavesFewerGapsThan(ProtectedGapEvaluator.repairableGapMetrics(repaired))
                ? fallback : repaired;
    }

    /** 末轮旁路也可能碰到另一座建筑。按当前站序收口，停铺后再验邻站的涉水及挖填。 */
    static RoadData recoverGaps(ServerLevel level, StructureConnection connection, RoadData candidate,
            TerrainSamplingCache cache, StreamsReflowingCompat.SamplingSession streams) {
        // 留缺口入口按实际站序取得覆盖全线的快照，缺失时由它统一补齐。
        RoadData gapped = FinalRoadStructureValidator.retainConstructionGaps(level, connection, candidate, cache, streams);
        if (gapped == null || ConnectionDeletionService.shouldAbort(level, connection)) return null;
        var water = FinalRoadWaterValidator.validate(level, gapped, cache, streams);
        if (!water.safe()) {
            if (!FinalRoadWaterValidator.canRetainProtectedGap(water)) return null;
            gapped = FinalRoadWaterValidator.retainProtectedGaps(level, gapped, cache, streams);
            // 新增水域缺口会改变邻站对角铺面，结构占地也按同一候选复验。
            if (gapped == null || !FinalRoadStructureValidator.validate(level, connection, gapped, cache, streams).safe())
                return null;
        }
        return RoadPathCalculator.hasBuildableConstructionHeight(gapped, level, cache) ? gapped : null;
    }

    static void ensureSnapshot(ServerLevel level, StructureConnection connection, RoadData candidate) {
        var path = candidate.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        if (StructureAvoidanceService.findCoveredPlanningSnapshot(level, connection, path) == null) {
            PathFinalizeOps.refreshPlanningSnapshot(level, connection, path);
        }
    }

    /** 一条道路的结构重试共享原稿、采样输入及当前规划快照。 */
    private static final class StructureRepair {
        private static final int MAX_DETOURS = 3;
        private final Road owner;
        private final RoadData beforeStructureDetour;
        private final TerrainSamplingCache cache;
        private final PathTerrainField terrain;
        private final StreamsReflowingCompat.SamplingSession streams;
        private final UnaryOperator<RoadData> buildIntent;
        private final ServerLevel level;
        private final StructureConnection connection;
        private final RoadGenerationConfig genConfig;
        private final BlockPos rawStart;
        private final BlockPos rawEnd;
        private final long finalValidationStartedAt;
        private final Set<StructureOwnerKey> attemptedOwners = new HashSet<>();
        private final Set<BoundingBox> deferred = new HashSet<>();
        private RoadData rd;
        private RoadData shouldersChecked;
        private FinalRoadStructureValidator.ValidationResult structureValidation;

        private StructureRepair(Road owner, RoadData rd, TerrainSamplingCache cache, PathTerrainField terrain,
                StreamsReflowingCompat.SamplingSession streams, UnaryOperator<RoadData> buildIntent) {
            this.owner = owner;
            this.rd = rd;
            this.beforeStructureDetour = rd;
            this.cache = cache;
            this.terrain = terrain;
            this.streams = streams;
            this.buildIntent = buildIntent;
            this.level = owner.level;
            this.connection = owner.connection;
            this.genConfig = owner.genConfig;
            this.rawStart = connection.from();
            this.rawEnd = connection.to();
            this.finalValidationStartedAt = System.nanoTime();
        }

        private RoadData run() {
            // 防进水断面恢复独立于建筑避让开关，先用完整施工候选再进入结构重试。
            recoverWetHalfOpen();
            for (int attempt = 0; attempt <= MAX_DETOURS; attempt++) {
                structureValidation = FinalRoadStructureValidator.validateForRepair(level, connection, rd, cache, streams, deferred);
                SamplingTelemetry.advanceCurrentRoadTask(940, "road_structure_validation");
                if (ConnectionDeletionService.shouldAbort(level, connection)) return null;
                if (!structureValidation.safe() && owner.automatic && rd != shouldersChecked) fitShoulders();
                if (structureValidation.safe()) break;
                var collision = structureValidation.collision();
                logCollision(attempt, collision);
                if (!canRetry(attempt, collision)) break;
                prepareRetry(attempt, collision);
                // 先按真实楼层绕行。高楼檐口的投影可能封住低处的村口，只在实物绕行失败后扩大避让。
                boolean repeated = !attemptedOwners.add(collision.owner());
                if (repeated) StructureAvoidanceService.forceVerticalObstacle(level, connection, collision.owner());
                RoadData rebuilt;
                try {
                    rebuilt = repairCandidate(attempt);
                    if (rebuilt == null && !repeated && !ConnectionDeletionService.shouldAbort(level, connection)
                            && StructureAvoidanceService.forceVerticalObstacle(level, connection, collision.owner())) {
                        rebuilt = repairCandidate(attempt);
                    }
                } catch (RoadPlanningTimeoutException expired) {
                    TaskFailures.throwIfInterrupted();
                    LOGGER.warn("【结构绕行超时，回到已有走廊复验实际占地】 connection={}->{} station={}",
                            rawStart, rawEnd, collision.segmentIndex());
                    break;
                }
                if (rebuilt == null) {
                    // 一个村庄可能有多栋楼。只暂缓本栋，用剩下的原有次数处理其他独立碰撞。
                    if (collision.componentBox() == null || attempt + 1 == MAX_DETOURS) break;
                    deferred.add(collision.componentBox());
                    continue;
                }
                rd = rebuilt;
                LOGGER.info("【最终体积碰撞后的局部结构绕行已接受】 " + "RoadWeaver accepted local structure detour after final volume collision "
                                + "attempt={} connection={}->{}",
                        attempt + 1, rawStart, rawEnd);
            }
            retainLocalizedGaps();
            refreshPlanningSnapshotIfNeeded();
            recordValidation();
            return structureValidation.safe() ? rd : rejectRoad();
        }

        private void fitShoulders() {
            var collision = structureValidation.collision();
            if (collision == null || collision.owner() == null
                    || collision.kind() != RoadConstructionVolumePlanner.Kind.ROAD) return;
            shouldersChecked = rd;
            var candidate = FinalRoadStructureValidator.fitOrdinaryShoulders(level, connection, rd, cache, streams);
            if (candidate == rd || !RoadDataValidator.validateForPublication(candidate).valid()
                    || !RoadPathCalculator.hasBuildableConstructionHeight(candidate, level, cache)
                    || !FinalRoadWaterValidator.validate(level, candidate, cache, streams).safe()) return;
            rd = candidate;
            shouldersChecked = candidate;
            structureValidation = FinalRoadStructureValidator.validateForRepair(level, connection, candidate, cache, streams, deferred);
            LOGGER.info("【收窄触楼路肩并复验实际路幅】 connection={}->{} safe={}", rawStart, rawEnd, structureValidation.safe());
        }

        /** 侧壁隐水可能未出现在表面水验中。先比较闭洞，整路复验失败仍保留原稿。 */
        private void recoverWetHalfOpen() {
            var recovered = new java.util.concurrent.atomic.AtomicReference<RoadData>();
            var closed = HalfOpenTunnelRecovery.recover(level, rd, cache, streams, candidate -> {
                if (ConnectionDeletionService.shouldAbort(level, connection)) return false;
                var complete = recoverGaps(candidate);
                if (complete == null) return false;
                recovered.set(complete);
                return true;
            });
            rd = recovered.get() == null ? closed : recovered.get();
        }

        private void logCollision(int attempt, FinalRoadStructureValidator.Collision collision) {
            LOGGER.info("【施工候选与保护区域相交，转入绕行或局部留空】 [ROAD-STRUCTURE-CANDIDATE] {} -> {} reason={} "
                            + "attempt={} segment={} kind={} pos={} y={}..{} owner={} box={}",
                    rawStart, rawEnd, structureValidation.reason(), attempt + 1,
                    collision == null ? -1 : collision.segmentIndex(),
                    collision == null ? null : collision.kind(),
                    collision == null ? null : collision.position(),
                    collision == null ? null : collision.minY(),
                    collision == null ? null : collision.maxY(),
                    collision == null ? null : collision.owner(),
                    collision == null ? null : collision.componentBox());
        }

        private boolean canRetry(int attempt, FinalRoadStructureValidator.Collision collision) {
            if (collision != null && deferred.contains(collision.componentBox())) return false;
            if (collision != null && collision.owner() != null && attempt < MAX_DETOURS
                    && PathMetricsOps.canDetour(collision.segmentIndex(), rd.roadSegmentList().size())) return true;
            LOGGER.warn("【不再具备局部修复条件，结束结构修复循环】 " + "RoadWeaver structure repair loop exiting: no further local attempt possible "
                            + "reason={} attempt={} hasCollision={} hasOwner={} connection={}->{}",
                    structureValidation.reason(), attempt + 1,
                    collision != null, collision != null && collision.owner() != null,
                    rawStart, rawEnd);
            return false;
        }

        private void prepareRetry(int attempt, FinalRoadStructureValidator.Collision collision) {
            // 后续精修需要当前站序，否则会丢失已定位的改线窗口。
            RoadPlanningService.rebindGeneratedRouteForRetry(level, connection, rd, owner.localRetryStep());
            LOGGER.info("【局部结构绕行定位】 [ROAD-STRUCTURE-TARGET] attempt={} station={} owner={} pos={} connection={}->{}",
                    attempt + 1, collision.segmentIndex(), collision.owner(), collision.position(), rawStart, rawEnd);
        }

        private RoadData repairCandidate(int attempt) {
            var centreProfile = centreProfile(attempt);
            if (centreProfile == null) return null;
            PathfindingCostConfig detourCfg = genConfig.pathfinding().snapshot();
            detourCfg.sanitize();
            var collision = structureValidation.collision();
            List<BlockPos> repaired = RoadPathCalculator.repairStructureAtExactClearance(
                    centreProfile, level, cache, detourCfg, connection, 50,
                    collision.segmentIndex(), collision.componentBox());
            if (repaired == null || repaired.size() < 2 || repaired.equals(centreProfile)) {
                LOGGER.warn("【当前建筑局部绕行不可用】 " + "RoadWeaver local detour unavailable "
                                + "reason={} attempt={} nodes={}->{} connection={}->{}",
                        repaired == null ? "null_repair" : repaired.size() < 2 ? "path_too_short" : "unchanged_path",
                        attempt + 1, centreProfile.size(),
                        repaired == null ? -1 : repaired.size(), rawStart, rawEnd);
                return null;
            }
            RoadData rebuilt = RoadPathCalculator.rebuildRoadDataFromProfile(rd, repaired, level, cache, connection);
            if (rebuilt == null) {
                LOGGER.warn("【当前绕行纵断面重建失败】 " + "RoadWeaver rebuild from detour profile failed "
                                + "attempt={} nodes={}->{} connection={}->{}",
                        attempt + 1, centreProfile.size(), repaired.size(), rawStart, rawEnd);
                return null;
            }
            rebuilt = RoadPathCalculator.repairFinalHeightConflict(rebuilt, level, cache, connection);
            if (rebuilt == null) {
                LOGGER.warn("【当前绕行高度修复失败】 " + "RoadWeaver post-detour height repair failed "
                                + "attempt={} connection={}->{}", attempt + 1, rawStart, rawEnd);
                return null;
            }
            // 结构绕行重建了全线剖面，后续水域和保护判断使用将要写盘的路线。
            ensureSnapshot(level, connection, rebuilt);
            rebuilt = owner.reconcileSpans(rebuilt, cache, terrain, streams);
            if (rebuilt == null) return null;
            if (owner.automatic) rebuilt = ProtectedGapEvaluator.protectDetour(level, connection, rebuilt);
            rebuilt = buildIntent.apply(rebuilt);
            var rebuiltGeometry = RoadDataValidator.validateFinalRoad(rebuilt);
            if (!rebuiltGeometry.valid() || !RoadPathCalculator.hasBuildableConstructionHeight(rebuilt, level, cache)) {
                LOGGER.warn("【结构绕行后的几何或施工高程不可用，保留原候选】 connection={}->{} reason={}",
                        rawStart, rawEnd, rebuiltGeometry.valid() ? "construction-height" : rebuiltGeometry.reason());
                return null;
            }
            return validateWater(rebuilt, attempt);
        }

        private List<BlockPos> centreProfile(int attempt) {
            // 仅在碰撞建筑附近执行局部绕行。
            var segments = rd.roadSegmentList();
            var targetY = rd.targetY();
            List<BlockPos> centreProfile = new ArrayList<>(segments.size());
            for (int station = 0; station < segments.size(); station++) {
                BlockPos centre = segments.get(station).middlePos();
                Integer stationY = station < targetY.size() ? targetY.get(station) : null;
                if (centre == null || stationY == null) {
                    LOGGER.warn("【缺少道路中心或目标高度，结束结构修复】 " + "RoadWeaver structure repair loop exiting: centre profile unavailable "
                                    + "reason=missing_station_center_or_target attempt={} stations={} connection={}->{}",
                            attempt + 1, segments.size(), rawStart, rawEnd);
                    return null;
                }
                centreProfile.add(new BlockPos(centre.getX(), stationY, centre.getZ()));
            }
            return centreProfile;
        }

        private RoadData validateWater(RoadData rebuilt, int attempt) {
            FinalRoadWaterValidator.ValidationResult rebuiltWater =
                    FinalRoadWaterValidator.validate(level, rebuilt, cache, streams);
            if (rebuiltWater.safe()) return rebuilt;
            FinalRoadWaterValidator.Collision collision = rebuiltWater.collision();
            if (collision == null || collision.segmentIndex() < 0) {
                LOGGER.warn("【绕行后水域校验失败且无碰撞详情】 " + "RoadWeaver post-detour water check failed without collision "
                                + "reason={} attempt={} connection={}->{}",
                        rebuiltWater.reason(), attempt + 1, rawStart, rawEnd);
                return null;
            }
            // 普通水域或缺采样只影响当前站，危险流体仍不能转成保护缺口。
            RoadData gappedWater = FinalRoadWaterValidator.canRetainProtectedGap(rebuiltWater)
                    ? FinalRoadWaterValidator.retainProtectedGaps(level, rebuilt, cache, streams)
                    : null;
            if (gappedWater == null) {
                LOGGER.warn("【绕行后无法保留水域保护缺口】 " + "RoadWeaver post-detour water gap retention failed "
                                + "reason={} attempt={} segment={} pos={} connection={}->{}",
                        rebuiltWater.reason(), attempt + 1,
                        collision.segmentIndex(), collision.position(), rawStart, rawEnd);
                return null;
            }
            return gappedWater;
        }

        private void retainLocalizedGaps() {
            if (structureValidation.safe()) return;
            if (structureValidation.collision() == null) {
                if (rd == beforeStructureDetour) return;
                rd = beforeStructureDetour;
            }
            RoadData recovered = recoverCorridor(beforeStructureDetour, rd, this::recoverGaps);
            if (recovered == null) return;
            rd = recovered;
            structureValidation = FinalRoadStructureValidator.ValidationResult.success();
            var gaps = ProtectedGapEvaluator.repairableGapMetrics(rd);
            LOGGER.warn("【结构绕行未通过，保留合法路段并记录实际碰撞缺口】 connection={}->{} gapRanges={} gapBlocks={}",
                    rawStart, rawEnd, gaps.ranges().size(), gaps.totalBlocks());
        }

        private RoadData recoverGaps(RoadData candidate) {
            return RoadStructureFinalizer.recoverGaps(level, connection, candidate, cache, streams);
        }

        private void refreshPlanningSnapshotIfNeeded() {
            if (rd == beforeStructureDetour && structureValidation.collision() == null) return;
            // 失败绕行和原稿缺口尝试都可能替换快照，交回的道路必须对应当前走廊。
            ensureSnapshot(level, connection, rd);
        }

        private void recordValidation() {
            long finalValidationNanos = System.nanoTime() - finalValidationStartedAt;
            DetailedRoadGenerationStats.recordFinalValidation(finalValidationNanos);
            DetailedRoadGenerationStats.RouteTiming validationTiming = DetailedRoadGenerationStats.routeTiming();
            if (validationTiming != null) validationTiming.addValidation(finalValidationNanos);
            if (RoadBuildEvidence.enabled()) LOGGER.info("【路线最终结构校验证据】 " + "{}", RoadBuildEvidence.validation(
                    level.dimension().location().toString(), level.getSeed(), rd, "final-structure",
                    structureValidation.safe(), structureValidation.reason()));
        }

        private RoadData rejectRoad() {
            FinalRoadStructureValidator.Collision collision = structureValidation.collision();
            LOGGER.error("【结构修复结束仍未通过，最终拒绝路线】 " + "RoadWeaver route finally rejected after structure repair loop "
                            + "reason={} attemptExhausted=true segment={} pos={} owner={} box={} connection={}->{}",
                    structureValidation.reason(),
                    collision == null ? -1 : collision.segmentIndex(),
                    collision == null ? null : collision.position(),
                    collision == null ? null : collision.owner(),
                    collision == null ? null : collision.componentBox(),
                    rawStart, rawEnd);
            LOGGER.warn("【路线被过滤：施工体积与保护区域相交】 " + "RoadWeaver route filtered: reason=construction_volume_intersection:{} connection={}->{}",
                    structureValidation.reason(), rawStart, rawEnd);
            RoadPlanningService.rebindGeneratedRouteForRetry(
                    level, connection, rd, owner.localRetryStep());
            return null;
        }
    }
}
