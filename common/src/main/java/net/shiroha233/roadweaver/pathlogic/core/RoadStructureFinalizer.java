/* 文件职责：收尾结构碰撞处理，按实际绕行几何复验，失败时恢复原走廊的真实保护缺口。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.generation.ConnectionDeletionService;
import net.shiroha233.roadweaver.generation.DetailedRoadGenerationStats;
import net.shiroha233.roadweaver.runtime.progress.SamplingTelemetry;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathlogic.metrics.RoadBuildEvidence;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathFinalizeOps;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadStructureValidator;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadWaterValidator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadPlanConsistencyService;
import net.shiroha233.roadweaver.planning.RoadPlanningService;

import static net.shiroha233.roadweaver.pathlogic.core.Road.LOGGER;

final class RoadStructureFinalizer {
    private RoadStructureFinalizer() {}

    static RoadData finish(Road owner, RoadData rd, TerrainSamplingCache cache, PathTerrainField terrain,
            StreamsReflowingCompat.SamplingSession streams,
            UnaryOperator<RoadData> buildIntent) {
        var level = owner.level;
        var connection = owner.connection;
        var genConfig = owner.genConfig;
        var rawStart = connection.from();
        var rawEnd = connection.to();
        var segments = rd.roadSegmentList();
        var targetY = rd.targetY();
        long finalValidationStartedAt = System.nanoTime();
        FinalRoadStructureValidator.ValidationResult structureValidation = null;
        // 绕行无解时原候选仍可能只需保留一个小缺口，不能让失败的绕行吃掉它。
        RoadData beforeStructureDetour = rd;
        for (int structureAttempt = 0; structureAttempt <= 3; structureAttempt++) {
            structureValidation = FinalRoadStructureValidator.validate(level, connection, rd, cache, streams);
            SamplingTelemetry.advanceCurrentRoadTask(940, "road_structure_validation");
            if (ConnectionDeletionService.shouldAbort(level, connection)) return null;
            if (structureValidation.safe()) break;
            FinalRoadStructureValidator.Collision collision = structureValidation.collision();
            LOGGER.error("【最终施工体积与保护区域相交，拒绝当前产物】 " + "RoadWeaver rejected finalized construction volume {} -> {} reason={} "
                            + "attempt={} segment={} kind={} pos={} y={}..{} owner={} box={}",
                    rawStart, rawEnd, structureValidation.reason(), structureAttempt + 1,
                    collision == null ? -1 : collision.segmentIndex(),
                    collision == null ? null : collision.kind(),
                    collision == null ? null : collision.position(),
                    collision == null ? null : collision.minY(),
                    collision == null ? null : collision.maxY(),
                    collision == null ? null : collision.owner(),
                    collision == null ? null : collision.componentBox());
            if (collision == null || collision.owner() == null || structureAttempt >= 3) {
                LOGGER.warn("【不再具备局部修复条件，结束结构修复循环】 " + "RoadWeaver structure repair loop exiting: no further local attempt possible "
                                + "reason={} attempt={} hasCollision={} hasOwner={} connection={}->{}",
                        structureValidation.reason(), structureAttempt + 1,
                        collision != null, collision != null && collision.owner() != null,
                        rawStart, rawEnd);
                break;
            }
            StructureAvoidanceService.forceVerticalObstacle(level, connection, collision.owner());
            // 后续精修需要当前站序，否则会丢失已定位的改线窗口。
            RoadPlanningService.rebindGeneratedRouteForRetry(
                    level, connection, rd, owner.localRetryStep());
            if (collision.position() != null) {
                RoadPathCalculator.recordConstructionConflictHint(connection, collision.position());
                LOGGER.info("【已写入局部结构冲突提示】 " + "RoadWeaver structure conflict hint written attempt={} owner={} pos={} connection={}->{}",
                        structureAttempt + 1, collision.owner(), collision.position(), rawStart, rawEnd);
            }
            // 仅在碰撞建筑附近执行局部绕行。
            List<BlockPos> centreProfile = new ArrayList<>(segments.size());
            for (int station = 0; station < segments.size(); station++) {
                BlockPos centre = segments.get(station).middlePos();
                Integer stationY = station < targetY.size() ? targetY.get(station) : null;
                if (centre == null || stationY == null) {
                    centreProfile = null;
                    break;
                }
                centreProfile.add(new BlockPos(centre.getX(), stationY, centre.getZ()));
            }
            if (centreProfile == null) {
                LOGGER.warn("【缺少道路中心或目标高度，结束结构修复】 " + "RoadWeaver structure repair loop exiting: centre profile unavailable "
                                + "reason=missing_station_center_or_target attempt={} stations={} connection={}->{}",
                        structureAttempt + 1, segments.size(), rawStart, rawEnd);
                break;
            }
            PathfindingCostConfig detourCfg = genConfig.pathfinding().snapshot();
            detourCfg.sanitize();
            List<BlockPos> repaired = RoadPathCalculator.repairStructureAtExactClearance(
                    centreProfile, level, cache, detourCfg, connection, 50);
            if (repaired == null || repaired.size() < 2 || repaired.equals(centreProfile)) {
                LOGGER.warn("【局部绕行不可用，结束结构修复】 " + "RoadWeaver structure repair loop exiting: local detour unavailable "
                                + "reason={} attempt={} nodes={}->{} connection={}->{}",
                        repaired == null ? "null_repair" : repaired.size() < 2 ? "path_too_short" : "unchanged_path",
                        structureAttempt + 1, centreProfile.size(),
                        repaired == null ? -1 : repaired.size(), rawStart, rawEnd);
                break;
            }
            RoadData rebuilt = RoadPathCalculator.rebuildRoadDataFromProfile(rd, repaired, level, cache, connection);
            if (rebuilt == null) {
                LOGGER.warn("【绕行纵断面重建失败，结束结构修复】 " + "RoadWeaver structure repair loop exiting: rebuild from detour profile failed "
                                + "attempt={} nodes={}->{} connection={}->{}",
                        structureAttempt + 1, centreProfile.size(), repaired.size(), rawStart, rawEnd);
                break;
            }
            rebuilt = RoadPathCalculator.repairFinalHeightConflict(rebuilt, level, cache, connection);
            if (rebuilt == null) {
                LOGGER.warn("【绕行后的高度修复失败，结束结构修复】 " + "RoadWeaver structure repair loop exiting: post-detour height repair failed "
                                + "attempt={} connection={}->{}", structureAttempt + 1, rawStart, rawEnd);
                break;
            }
            // 结构绕行也重建了全线剖面，水域和保护判定必须使用将被写盘的那一份。
            PathFinalizeOps.refreshPlanningSnapshot(level, connection,
                    rebuilt.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList());
            rebuilt = RoadPlanConsistencyService.reconcile(
                    level, rebuilt, cache, terrain, streams, owner.routeBridgeMinWaterDepth());
            if (rebuilt == null) break;
            rebuilt = buildIntent.apply(rebuilt);
            var rebuiltGeometry = net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator.validateFinalRoad(rebuilt);
            if (!rebuiltGeometry.valid() || !RoadPathCalculator.hasBuildableConstructionHeight(rebuilt, level, cache)) {
                LOGGER.warn("【结构绕行后的几何或施工高程不可用，保留原候选】 connection={}->{} reason={}",
                        rawStart, rawEnd, rebuiltGeometry.valid() ? "construction-height" : rebuiltGeometry.reason());
                break;
            }
            FinalRoadWaterValidator.ValidationResult rebuiltWater =
                    FinalRoadWaterValidator.validate(level, rebuilt, cache, streams);
            if (!rebuiltWater.safe()) {
                FinalRoadWaterValidator.Collision rebuiltWaterCollision = rebuiltWater.collision();
                if (rebuiltWaterCollision == null || rebuiltWaterCollision.segmentIndex() < 0) {
                    LOGGER.warn("【绕行后水域校验失败且无碰撞详情，结束结构修复】 " + "RoadWeaver structure repair loop exiting: post-detour water check failed without collision "
                                    + "reason={} attempt={} connection={}->{}",
                            rebuiltWater.reason(), structureAttempt + 1, rawStart, rawEnd);
                    break;
                }
                // 绕开建筑不能把危险流体或缺采样伪报为普通水域缺口。
                RoadData gappedWater = "ordinary_construction_in_water".equals(rebuiltWater.reason())
                        ? FinalRoadWaterValidator.retainProtectedGapAt(rebuilt, rebuiltWaterCollision.segmentIndex())
                        : null;
                if (gappedWater == null
                        || !FinalRoadWaterValidator.validate(level, gappedWater, cache, streams).safe()) {
                    LOGGER.warn("【绕行后无法保留水域保护缺口，结束结构修复】 " + "RoadWeaver structure repair loop exiting: post-detour water gap retention failed "
                                    + "reason={} attempt={} segment={} pos={} connection={}->{}",
                            rebuiltWater.reason(), structureAttempt + 1,
                            rebuiltWaterCollision.segmentIndex(), rebuiltWaterCollision.position(),
                            rawStart, rawEnd);
                    break;
                }
                rebuilt = gappedWater;
            }
            rd = rebuilt;
            segments = rd.roadSegmentList();
            targetY = rd.targetY();
            LOGGER.info("【最终体积碰撞后的局部结构绕行已接受】 " + "RoadWeaver accepted local structure detour after final volume collision "
                            + "attempt={} connection={}->{}",
                    structureAttempt + 1, rawStart, rawEnd);
        }
        if (!structureValidation.safe() && rd != beforeStructureDetour) {
            // 后续绕行失败时回到初始走廊，缺口定位与水域复验均重新使用这份站序。
            rd = beforeStructureDetour;
            PathFinalizeOps.refreshPlanningSnapshot(level, connection,
                    rd.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList());
            structureValidation = FinalRoadStructureValidator.validate(level, connection, rd, cache, streams);
        }
        if (!structureValidation.safe() && structureValidation.collision() != null) {
            PathFinalizeOps.refreshPlanningSnapshot(level, connection,
                    rd.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList());
            RoadData gapped = FinalRoadStructureValidator.retainLocalizedSurfaceGaps(
                    level, connection, rd, cache, streams);
            if (gapped == null) {
                // 保留原本已支持的实物建筑缺口；新分支只处理中间普通路面。
                gapped = FinalRoadStructureValidator.retainVerifiedBuildingGaps(
                        level, connection, rd, cache, streams);
            }
            if (gapped != null && FinalRoadWaterValidator.validate(level, gapped, cache, streams).safe()) {
                rd = gapped;
                structureValidation = FinalRoadStructureValidator.ValidationResult.success();
                LOGGER.warn("【结构绕行未通过，仅保留实际碰撞的施工缺口】 connection={}->{}", rawStart, rawEnd);
            }
        }
        // 失败的绕行及原稿缺口尝试都可能换过快照，交回的道路必须对应当前真实走廊。
        if (rd != beforeStructureDetour || structureValidation.collision() != null) {
            PathFinalizeOps.refreshPlanningSnapshot(level, connection,
                    rd.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList());
        }
        long finalValidationNanos = System.nanoTime() - finalValidationStartedAt;
        DetailedRoadGenerationStats.recordFinalValidation(finalValidationNanos);
        DetailedRoadGenerationStats.RouteTiming validationTiming = DetailedRoadGenerationStats.routeTiming();
        if (validationTiming != null) validationTiming.addValidation(finalValidationNanos);
        if (RoadBuildEvidence.enabled()) LOGGER.info("【路线最终结构校验证据】 " + "{}", RoadBuildEvidence.validation(
                level.dimension().location().toString(), level.getSeed(), rd, "final-structure",
                structureValidation.safe(),
                structureValidation.reason()));
        if (!structureValidation.safe()) {
            FinalRoadStructureValidator.Collision finalCollision = structureValidation.collision();
            LOGGER.error("【结构修复结束仍未通过，最终拒绝路线】 " + "RoadWeaver route finally rejected after structure repair loop "
                            + "reason={} attemptExhausted=true segment={} pos={} owner={} box={} connection={}->{}",
                    structureValidation.reason(),
                    finalCollision == null ? -1 : finalCollision.segmentIndex(),
                    finalCollision == null ? null : finalCollision.position(),
                    finalCollision == null ? null : finalCollision.owner(),
                    finalCollision == null ? null : finalCollision.componentBox(),
                    rawStart, rawEnd);
            LOGGER.warn("【路线被过滤：施工体积与保护区域相交】 " + "RoadWeaver route filtered: reason=construction_volume_intersection:{} connection={}->{}",
                    structureValidation.reason(),
                    rawStart, rawEnd);
            RoadPlanningService.rebindGeneratedRouteForRetry(
                    level, connection, rd, owner.localRetryStep());
            return null;
        }
        return rd;
    }
}
