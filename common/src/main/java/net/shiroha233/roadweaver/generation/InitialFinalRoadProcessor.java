/* 文件职责：完成开局单路发布前的合并修复、水域与结构复核以及桥隧角色收尾。 */
package net.shiroha233.roadweaver.generation;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.generation.InitialGenManager.FinalRoadWork;
import net.shiroha233.roadweaver.generation.InitialRoutePersistOps.FinalChecks;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathlogic.bridge.OriginalColumnReadScope;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadStructureValidator;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadWaterValidator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadPlanConsistencyService;
import net.shiroha233.roadweaver.pathlogic.structures.ProtectedGapEvaluator;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.planning.terrain.TerrainSamplingSessions;
import net.shiroha233.roadweaver.util.RouteFailureScope;

/** 一次单路终验持有自己的采样缓存和检查入口，批次存储及结果回写由调用方处理。 */
final class InitialFinalRoadProcessor {
    private final ServerLevel level;
    private final ModConfig settings = ConfigService.captureRouteSettings();
    private final StreamsReflowingCompat.SamplingSession streams;
    private final TerrainSamplingCache roadsideCache;
    private final FinalChecks checks;
    private final boolean automatic;

    InitialFinalRoadProcessor(ServerLevel level, StreamsReflowingCompat.SamplingSession streams,
            TerrainSamplingCache roadsideCache, FinalChecks checks, boolean automatic) {
        this.level = level;
        this.streams = streams;
        this.roadsideCache = roadsideCache;
        this.checks = checks;
        this.automatic = automatic;
    }

    /** 改写失败时优先保留已验收原路，定稿结束后清理单路缓存。 */
    FinalRoadWork process(RoadData connectedRoad, Map<PlannedPathKey, RoadData> originalsByEdge,
            Set<Long> refinedRoadFingerprints) {
        DetailedRoadGenerationStats.beginRouteTiming(connectedRoad.ownerA2dKey() + "->" + connectedRoad.ownerB2dKey());
        try (var failure = RouteFailureScope.open();
                var scope = ConfigService.useRouteSettings(settings);
                var columns = level == null ? null : OriginalColumnReadScope.open(level,
                        TerrainSamplingSessions.forLevel(level).columnBatch())) {
            RoadData original = originalsByEdge.get(InitialPlanLifecycleOps.ownerKey(connectedRoad));
            var publication = new PublicationChecks(original);
            RoadData road = finishCandidate(connectedRoad, publication, refinedRoadFingerprints);
            return new FinalRoadWork(InitialPlanLifecycleOps.ownerKey(connectedRoad), road);
        } finally {
            roadsideCache.clear();
            DetailedRoadGenerationStats.logRouteTiming();
        }
    }

    private RoadData finishCandidate(RoadData connectedRoad, PublicationChecks publication,
            Set<Long> refinedRoadFingerprints) {
        try {
            RoadData road = repairMergedRoad(connectedRoad, publication.original, refinedRoadFingerprints);
            road = publicationCandidate(road, publication);
            if (road == null) return null;
            road = acceptWater(road, publication);
            if (road == null) return null;
            road = acceptStructures(road, publication);
            if (road == null) return null;
            if (road.hasProtectedGap() && publication.canFallback(road)
                    && InitialRoutePersistOps.leavesFewerGaps(publication.original, road)) {
                InitialGenManager.LOGGER.info("【合路新增施工缺口，保留更连通的原路】 owners={}->{}",
                        road.ownerA2dKey(), road.ownerB2dKey());
                road = publication.original;
            }
            return finalizeRoles(road, publication, connectedRoad);
        } catch (RuntimeException failure) {
            var reason = RouteFailureScope.classify(failure);
            if (!publication.canFallback(connectedRoad)) throw failure;
            InitialGenManager.LOGGER.warn("【合路定稿异常，恢复已验收原路】 owners={}->{} reason={}",
                    connectedRoad.ownerA2dKey(), connectedRoad.ownerB2dKey(), reason, failure);
            RoadPlanConsistencyService.prepareTunnelRoles(level, publication.original, roadsideCache);
            return publication.original;
        }
    }

    /** 合并改写先完成施工修复，再按实际剖面重整跨度，已精修实例沿用既有结果。 */
    private RoadData repairMergedRoad(RoadData connectedRoad, RoadData original,
            Set<Long> refinedRoadFingerprints) {
        RoadData road = ProtectedGapEvaluator.retainWallBiomeGaps(connectedRoad);
        // 原路已经通过正式验收。合并结果与自身相同只证明去重没有修改，不能免掉复验。
        boolean alreadyRefined = road == connectedRoad && refinedRoadFingerprints.contains(
                RoadShardStorage.computeFingerprint(connectedRoad));
        if (road != null && road.hasOwnerPair() && road != original && !alreadyRefined) {
            RoadData postJunctionRepair = checks.repair().apply(road);
            if (postJunctionRepair == null) {
                InitialGenManager.LOGGER.warn("【合并后施工修复没有可用结果，转入原路回退】 RoadWeaver merged construction repair failed owners={} -> {}",
                        road.ownerA2dKey(), road.ownerB2dKey());
            }
            road = postJunctionRepair;
        }
        // 合并和改高程后按实际剖面重整桥隧跨度，再交最终校验与持久化。

        if (road != null && road != original) {
            RoadData reconciled = checks.reconcile().apply(road);
            if (reconciled == null) {
                InitialGenManager.LOGGER.warn("【合并后跨度协调没有可用结果，转入原路回退】 RoadWeaver merged span reconciliation failed owners={} -> {}",
                        road.ownerA2dKey(), road.ownerB2dKey());
            }
            road = reconciled;
        }
        return road;
    }

    /** 仅在本次定稿的配置快照内复用同一实例的几何检查。改高、留缺口和角色改写均产生新实例。 */
    private final class PublicationChecks {
        private final RoadData original;
        private final Map<RoadData, RoadDataValidator.ValidationResult> results = new IdentityHashMap<>(4);

        PublicationChecks(RoadData original) {
            this.original = original;
        }

        RoadDataValidator.ValidationResult validate(RoadData road) {
            return results.computeIfAbsent(road, checks.publication());
        }

        boolean canFallback(RoadData road) {
            return original != null && original != road && validate(original).valid();
        }
    }

    private RoadData publicationCandidate(RoadData road, PublicationChecks publication) {
        road = ProtectedGapEvaluator.retainWallBiomeGaps(road);
        RoadDataValidator.ValidationResult validation = publication.validate(road);
        if (!validation.valid() && RoadDataValidator.isRepairableHeightStep(validation)) {
            int repairedIndex = validation.index();
            RoadData smoothed = RoadDataValidator.repairFinalHeightSteps(road, level, roadsideCache);
            if (smoothed != road && RoadPathCalculator.hasBuildableConstructionHeight(smoothed, level, roadsideCache)) {
                road = smoothed;
                validation = publication.validate(road);
                InitialGenManager.LOGGER.info("【已修复最终道路的局部纵断面】 " + "RoadWeaver repaired finalized local height profile owners={} -> {} index={}",
                        road.ownerA2dKey(), road.ownerB2dKey(), repairedIndex);
            }
        }
        if (!validation.valid() && publication.canFallback(road)) {
            RoadData original = publication.original;
            InitialGenManager.LOGGER.warn("【合并结果未通过发布检查，沿用已终验原路】 [ROAD-PUBLISH-FALLBACK] owners={}->{} reason={} station={} pos={} detail={}",
                    original.ownerA2dKey(), original.ownerB2dKey(), validation.reason(),
                    validation.index(), validation.position(), validation.detail());
            return original;
        }
        if (!validation.valid()) {
            InitialGenManager.LOGGER.error("【最终道路数据无效，拒绝写入】 " + "RoadWeaver rejected invalid finalized initial road owners={} -> {} "
                            + "reason={} index={} pos={} detail={}",
                    road == null ? "null" : road.ownerA2dKey(),
                    road == null ? "null" : road.ownerB2dKey(),
                    validation.reason(), validation.index(),
                    validation.position(), validation.detail());
            InitialGenManager.LOGGER.warn("【路线被过滤：最终道路数据无效】 " + "RoadWeaver route filtered: reason=invalid_finalized_initial_road:{} owners={} -> {}",
                    validation.reason(), road == null ? "null" : road.ownerA2dKey(),
                    road == null ? "null" : road.ownerB2dKey());
            return null;
        }
        return road;
    }

    /** 合并入水时优先采用已验收原路，其余候选按真实碰撞保留保护缺口。 */
    private RoadData acceptWater(RoadData road, PublicationChecks publication) {
        RoadData original = publication.original;
        FinalRoadWaterValidator.ValidationResult waterValidation =
                road == original ? FinalRoadWaterValidator.ValidationResult.success()
                        : checks.water().apply(road);
        if (!waterValidation.safe()) {
            // 原稿来自本批成功生成结果，水域和结构已经验过，回退沿用同一实例。
            if (publication.canFallback(road)) {
                InitialGenManager.LOGGER.warn("【路口改写导致入水，保留已通过校验的原路】 " + "RoadWeaver discarded underwater initial junction rewrite and retained the "
                                + "validated original road owners={} -> {} collision={}",
                        road.ownerA2dKey(), road.ownerB2dKey(), waterValidation.collision());
                road = original;
            } else {
                FinalRoadWaterValidator.Collision collision = waterValidation.collision();
                // 正式入口批量扫描水站，注入的离线检查继续使用自己的恢复函数。
                RoadData gapped = collision != null
                        && FinalRoadWaterValidator.canRetainProtectedGap(waterValidation)
                        ? checks.waterRecovery().apply(road)
                        : null;
                if (gapped != null) {
                    road = gapped;
                    InitialGenManager.LOGGER.warn("【初始路线保留河流保护缺口】 " + "RoadWeaver retained initial river protection gaps owners={} -> {} "
                                    + "firstSegment={} pos={} source={}",
                            road.ownerA2dKey(), road.ownerB2dKey(),
                            collision == null ? -1 : collision.segmentIndex(),
                            collision == null ? null : collision.position(),
                            collision == null ? null : collision.source());
                } else {
                    InitialGenManager.LOGGER.error("【最终初始道路入水，拒绝该路线】 " + "RoadWeaver rejected finalized initial road in water owners={} -> {} reason={} "
                                    + "segment={} pos={} targetY={} waterSurfaceY={} bedY={} span={} source={}",
                            road.ownerA2dKey(), road.ownerB2dKey(), waterValidation.reason(),
                            collision == null ? -1 : collision.segmentIndex(),
                            collision == null ? null : collision.position(),
                            collision == null ? null : collision.targetY(),
                            collision == null ? null : collision.waterSurfaceY(),
                            collision == null ? null : collision.bedY(),
                            collision == null ? null : collision.activeSpan(),
                            collision == null ? null : collision.source());
                    InitialGenManager.LOGGER.warn("【路线被过滤：最终道路入水】 " + "RoadWeaver route filtered: reason=finalized_initial_road_in_water:{} owners={} -> {}",
                            waterValidation.reason(), road.ownerA2dKey(), road.ownerB2dKey());
                    return null;
                }
            }
        }
        return road;
    }

    /** 结构改写复核后仍需核对缺口的水域安全，保持本路发布前的实际断面一致。 */
    private RoadData acceptStructures(RoadData road, PublicationChecks publication) {
        RoadData original = publication.original;
        FinalRoadStructureValidator.ValidationResult structureValidation =
                road == original ? FinalRoadStructureValidator.ValidationResult.success()
                        : checks.structure().apply(road);
        if (!structureValidation.safe() && publication.canFallback(road)) {
            InitialGenManager.LOGGER.warn("【路口改写不安全，保留已通过校验的原路】 " + "RoadWeaver discarded unsafe initial junction rewrite and retained the "
                            + "validated original road owners={} -> {} collision={}",
                    road.ownerA2dKey(), road.ownerB2dKey(), structureValidation.collision());
            road = original;
            structureValidation = FinalRoadStructureValidator.ValidationResult.success();
        }
        if (!structureValidation.safe()) {
            // 合并后的普通路和桥隧共用碰撞收集。接坡可能改变涉水列，重新检查实际铺面。
            RoadData gapped = checks.structureRecovery().apply(road);
            if (gapped != null) {
                RoadData accepted = acceptWater(gapped, publication);
                if (accepted != null) {
                    var gapValidation = checks.structure().apply(accepted);
                    if (gapValidation.safe()) {
                        road = accepted;
                        structureValidation = gapValidation;
                        InitialGenManager.LOGGER.warn("【开局合路保留碰撞外的可施工路段】 owners={}->{}",
                                road.ownerA2dKey(), road.ownerB2dKey());
                    }
                }
            }
        }
        if (!structureValidation.safe()) {
            InitialGenManager.LOGGER.error("【初始路线最终施工体积校验失败，拒绝该路线】 " + "RoadWeaver rejected initial road after final construction-volume validation "
                            + "owners={} -> {} collision={}",
                    road.ownerA2dKey(), road.ownerB2dKey(), structureValidation.collision());
            InitialGenManager.LOGGER.warn("【路线被过滤：施工体积与保护区域相交】 " + "RoadWeaver route filtered: reason=initial_construction_volume_intersection:{} owners={} -> {}",
                    structureValidation.reason(), road.ownerA2dKey(), road.ownerB2dKey());
            return null;
        }
        return road;
    }

    /** 角色改写只接收终验结果，最终几何不成立时退回改写前的已验收候选。 */
    private RoadData finalizeRoles(RoadData road, PublicationChecks publication, RoadData connectedRoad) {
        // 开局合并可能重写跨度，自动改写等终态路口通过验收后进行。
        var appearance = settings.roadAppearance();
        var beforeRoles = road;
        road = RoadPlanConsistencyService.finalizeTunnelRoles(
                level, road, roadsideCache, streams,
                automatic ? candidate -> checks.structure().apply(candidate).safe() : null,
                appearance.slopeLimitEnabled() ? appearance.maxSlopeStepPerTwoSegments() : -1);
        var finalized = road;
        var finalValidation = publication.validate(finalized);
        if (!finalValidation.valid()) {
            InitialGenManager.LOGGER.warn("【桥隧断面调整未通过最终发布检查，沿用已终验方案】 [ROAD-PUBLISH-FOOTPRINT] owners={}->{} reason={} station={} pos={} detail={}",
                    road.ownerA2dKey(), road.ownerB2dKey(), finalValidation.reason(), finalValidation.index(),
                    finalValidation.position(), finalValidation.detail());
            road = beforeRoles;
            if (!publication.validate(road).valid()) {
                if (!publication.canFallback(road)) {
                    InitialGenManager.LOGGER.warn("【最终发布没有可用候选，交回规划】 [ROAD-PUBLISH-FOOTPRINT] owners={}->{}",
                            connectedRoad.ownerA2dKey(), connectedRoad.ownerB2dKey());
                    return null;
                }
                road = publication.original;
            }
        }
        if (road != finalized) {
            RoadPlanConsistencyService.prepareTunnelRoles(level, road, roadsideCache);
        }
        return road;
    }
}
