/* 文件职责：协调施工高度的侧填修复、局部改线和剖面恢复，只交回有效且可施工的候选。 */
package net.shiroha233.roadweaver.pathlogic.pathcalc;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator.ConstructionContinuity;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator.FillConflictWidth;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.config.sub.RoadGenerationConfig;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathfinding.PathSpanExtractor;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.tunnel.DryRoadCutFinalizer;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.planning.terrain.AccurateGradeRepairPlanner;

import net.shiroha233.roadweaver.core.constants.GradeCap;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileGradeWindow;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileSlopeLimits;
import net.shiroha233.roadweaver.util.TaskFailures;

/** 复用每个候选已经计算的施工连续性，避免末次出口重复采样整路。 */
final class ConstructionHeightRepairer {
    private ConstructionHeightRepairer() {}

    static RoadData repair(RoadData road, ServerLevel level,
            TerrainSamplingCache cache, StructureConnection connection) {
        if (road == null || level == null || cache == null || connection == null
                || road.roadSegmentList() == null || road.targetY() == null
                || road.targetY().size() != road.roadSegmentList().size()) return null;
        ConstructionContinuity continuity = RoadPathCalculator.inspectConstructionContinuity(road, level, cache);
        // 先用定稿路幅补深挖洞身或短跨，避免为了单个路肩改动整路纵坡。
        boolean deepCut = continuity.maxCutDepth() > RoadPathCalculator.MAX_BUILDABLE_CENTER_CUT_DEPTH;
        if (deepCut || continuity.unsafeSideFill()
                || continuity.maxFillDepth() > RoadPathCalculator.MAX_BUILDABLE_CENTER_FILL_DEPTH) {
            RoadData supported = PathSpanExtractor.refineRoadEarthwork(road, level, cache, deepCut);
            if (supported != road && RoadDataValidator.validateFinalRoad(supported).valid()) {
                road = supported;
                continuity = RoadPathCalculator.inspectConstructionContinuity(road, level, cache);
            }
        }
        // 三格填方等软阈值仍在施工硬限内；重跑普通坡求解会改坏已定稿的整格坡、洞口和端高。
        if (acceptable(road, continuity)) {
            RoadPathCalculator.CONSTRUCTION_CONFLICT_HINTS.remove(PlannedPathKey.of(connection));
            RoadPathCalculator.LOGGER.info("【定稿纵断面通过施工硬限，保留坡度与接点】 [ROAD-CONSTRUCTION-PROFILE] owners={}->{} cut={} fill={} sampledColumns={} steepStations={}",
                    road.ownerA2dKey(), road.ownerB2dKey(), continuity.maxCutDepth(), continuity.maxFillDepth(),
                    continuity.sampledColumns(), road.roadSegmentList().stream().filter(RoadSegmentPlacement::steepGrade).count());
            return road;
        }

        RoadGenerationConfig cfg = RoadGenerationConfig.from(ConfigService.routeSettings());
        PathfindingCostConfig fine = cfg.pathfinding().snapshot();
        fine.setPathGridStep(1);
        fine.sanitize();
        List<BlockPos> profile = new ArrayList<>(road.roadSegmentList().size());
        for (int i = 0; i < road.roadSegmentList().size(); i++) {
            RoadSegmentPlacement segment = road.roadSegmentList().get(i);
            Integer y = road.targetY().get(i);
            if (segment == null || segment.middlePos() == null || y == null) return null;
            BlockPos p = segment.middlePos();
            profile.add(new BlockPos(p.getX(), y, p.getZ()));
        }
        List<BlockPos> originalProfile = List.copyOf(profile);

        RoadData repaired = repairLocalGeometry(road, continuity, originalProfile, level, cache, connection, fine, cfg);
        if (repaired == null) repaired = repairProfile(road, continuity, originalProfile, level, cache, connection, fine);
        if (repaired == null) repaired = retainUnbuildableSections(road, continuity, level, cache, "local-and-profile-repair");
        if (repaired != null) RoadPathCalculator.CONSTRUCTION_CONFLICT_HINTS.remove(PlannedPathKey.of(connection));
        return repaired;
    }

    /** 缺口会改变邻站的对角铺面，复检后只追加新出现的真实超限站，直到剩余路幅可施工。 */
    static RoadData retainConstructionGaps(RoadData road, ConstructionContinuity continuity,
            Function<RoadData, ConstructionContinuity> inspect) {
        RoadData candidate = road;
        while (true) {
            TaskFailures.throwIfInterrupted();
            candidate = addConstructionGaps(candidate, continuity);
            if (candidate == null) return null;
            continuity = inspect.apply(candidate);
            if (RoadPathCalculator.isBuildableContinuity(continuity)) return candidate;
            // 每轮至少新增一站缺口，已跳过的站不会再次加入，剩余路段不足时由下一轮停止。
        }
    }

    /** 仅从当前施工扫描中提取超限站，桥隧、接点和既有缺口沿用原跨度。 */
    private static RoadData addConstructionGaps(RoadData road, ConstructionContinuity continuity) {
        int size = road.roadSegmentList().size();
        if (RoadPathCalculator.isBuildableContinuity(continuity)) return null;
        var masks = ConstructionSpanMasks.of(road, 0);
        if (masks.unmatchedCount() > 0) return null;
        boolean[] bypass = RoadPathCalculator.physicalBypassMask(road);
        var gaps = new BitSet(size);
        boolean adjacentPavement = false;
        boolean previousPaved = false;
        for (int i = 0; i < size; i++) {
            if (!bypass[i] && continuity.minimumTerrainBySegment()[i] != Integer.MAX_VALUE) {
                int target = road.targetY().get(i);
                if (target < continuity.lowestBuildableY(i) || target > continuity.highestBuildableY(i, target)) {
                    // 保留实际路口的工程锚点。普通端点可局部停铺，锁高和站位仍留给后续补路。
                    if (masks.fixedGradeAt(i)) return null;
                    gaps.set(i);
                }
            }
            boolean paved = !gaps.get(i) && !masks.protectedGapAt(i) && !masks.networkReuseAt(i);
            adjacentPavement |= previousPaved && paved;
            previousPaved = paved;
        }
        // 以剩余可铺的连续路段为准。孤立站点没有可交付的路段。
        if (gaps.isEmpty() || !adjacentPavement) return null;

        var spans = new ArrayList<>(road.spans());
        for (int start = gaps.nextSetBit(0); start >= 0; ) {
            int end = gaps.nextClearBit(start) - 1;
            spans.add(new RoadSpan(road.roadSegmentList().get(start).middlePos(),
                    road.roadSegmentList().get(end).middlePos(), SpanType.PROTECTED_GAP,
                    "construction-height-limit"));
            start = gaps.nextSetBit(end + 1);
        }

        RoadData candidate = new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                road.roadSegmentList(), spans, road.targetY(), road.ownerA2dKey(), road.ownerB2dKey());
        return RoadDataValidator.validateForPublication(candidate).valid() ? candidate : null;
    }

    private static RoadData retainUnbuildableSections(
            RoadData road, ConstructionContinuity continuity, ServerLevel level, TerrainSamplingCache cache, String stage) {
        RoadData gapped = retainConstructionGaps(road, continuity,
                candidate -> RoadPathCalculator.inspectConstructionContinuity(candidate, level, cache, false));
        if (gapped != null) {
            RoadPathCalculator.LOGGER.warn(
                    "【局部施工修复失败，保留带原因的施工缺口】 [ROAD-CONSTRUCTION-GAP] stage={} owners={}->{} conflictSegment={} maxCutDepth={} maxFillDepth={} addedGapSpans={}",
                    stage, road.ownerA2dKey(), road.ownerB2dKey(), continuity.conflictSegment(),
                    continuity.maxCutDepth(), continuity.maxFillDepth(),
                    gapped.spans().size() - road.spans().size());
        }
        return gapped;
    }

    /** 优先恢复局部支撑或平面走廊，候选仍使用已经计算的连续性判据。 */
    private static RoadData repairLocalGeometry(RoadData road, RoadPathCalculator.ConstructionContinuity continuity,
            List<BlockPos> originalProfile, ServerLevel level, TerrainSamplingCache cache,
            StructureConnection connection, PathfindingCostConfig fine, RoadGenerationConfig cfg) {
        // 检测到深挖填时先尝试局部平面改线，随后才回退到仅调整高程。

        boolean[] physicalBypass = RoadPathCalculator.physicalBypassMask(road);
        boolean conflictIsPhysicalSpan = continuity.conflictSegment() >= 0
                && continuity.conflictSegment() < physicalBypass.length
                && physicalBypass[continuity.conflictSegment()];
        if (continuity.unsafeSideFill()) {
            var window = RoadPathCalculator.conflictWidth(road, continuity);
            var shelf = DryRoadCutFinalizer.repairSideFill(level, road, cache, window.start(), window.end(),
                    continuity.conflictSegment(), ConfigService.routeSettings().bridgeRampSegments(),
                    next -> RoadDataValidator.validateFinalRoad(next).valid() && RoadPathCalculator.hasBuildableConstructionHeight(next, level, cache));
            if (shelf != road) return shelf;
            var adjusted = RoadPathCalculator.repairSideFillProfile(road, continuity, physicalBypass,
                    next -> RoadPathCalculator.inspectConstructionContinuity(next, level, cache, false));
            if (adjusted != null) return adjusted;
        }
        if (continuity.requiresRepair() && continuity.conflictSegment() >= 0
                && !conflictIsPhysicalSpan) {
            List<BlockPos> rerouted = AccurateGradeRepairPlanner.rerouteConstructionHeightConflict(
                    originalProfile, continuity.conflictSegment(), level,
                    cache.getAccurateSampler(level), fine, connection);
            if (rerouted != null && !rerouted.equals(originalProfile)) {
                int clearance = Math.max(ConfigService.routeSettings().roadClearHeight(), cfg.tunnelClearHeight());
                RoadData reroutedRoad = RoadPathCalculator.rebuildRoadDataFromProfileInternal(road, rerouted, clearance);
                if (reroutedRoad != null) {
                    reroutedRoad = RoadDataValidator.repairFinalHeightSteps(
                            reroutedRoad, level, cache);
                    ConstructionContinuity reroutedContinuity = RoadPathCalculator.inspectConstructionContinuity(
                            reroutedRoad, level, cache);
                    if (acceptable(reroutedRoad, reroutedContinuity)) {
                        RoadPathCalculator.LOGGER.info("【施工前高度绕行已接受】 " + "RoadWeaver accepted pre-construction height reroute "
                                        + "maxFillDepth={} maxCutDepth={} conflictSegment={}",
                                continuity.maxFillDepth(), continuity.maxCutDepth(), continuity.conflictSegment());
                        return reroutedRoad;
                    }
                    RoadPathCalculator.LOGGER.warn("【施工前高度绕行仍不安全】 " + "RoadWeaver pre-construction height reroute still unsafe "
                                    + "maxFillDepth={} maxCutDepth={} conflictSegment={}",
                            reroutedContinuity.maxFillDepth(), reroutedContinuity.maxCutDepth(),
                            reroutedContinuity.conflictSegment());
                } else {
                    // 记录绕行剖面无法重建路段的原因。

                    RoadPathCalculator.LOGGER.warn("【高度绕行后的道路重建失败】 " + "RoadWeaver height reroute rebuild failed conflictSegment={} "
                                    + "nodes={} reason={} owners={} -> {}",
                            continuity.conflictSegment(), rerouted.size(),
                            RoadPathCalculator.consumeRebuildFailureReason(),
                            road.ownerA2dKey(), road.ownerB2dKey());
                }
            } else {
                // 记录绕行失败或几何未变的原因。

                RoadPathCalculator.LOGGER.warn("【高度绕行未产生可用替代走廊】 " + "RoadWeaver height reroute unavailable conflictSegment={} "
                                + "reason={} owners={} -> {}",
                        continuity.conflictSegment(),
                        rerouted == null ? "null_reroute" : "unchanged_corridor",
                        road.ownerA2dKey(), road.ownerB2dKey());
            }
        } else if (continuity.requiresRepair() && conflictIsPhysicalSpan) {
            // 物理跨度保留自身规则，记录跳过普通高度绕行的原因。

            RoadPathCalculator.LOGGER.info("【冲突位于物理跨度上，跳过高度绕行】 " + "RoadWeaver height reroute skipped: conflict lies on a physical span "
                            + "conflictSegment={} maxFillDepth={} maxCutDepth={} owners={} -> {}",
                    continuity.conflictSegment(), continuity.maxFillDepth(), continuity.maxCutDepth(),
                    road.ownerA2dKey(), road.ownerB2dKey());
        }

        return null;
    }

    /** 只修超出施工能力的挖填，保留可施工的深路堑。路肩低于中心时一起求坡，避免两次修改相互覆盖。 */
    static List<BlockPos> fitEarthwork(List<BlockPos> profile, ConstructionContinuity scan, boolean[] fixed) {
        int size = profile.size();
        int[] preferred = new int[size], lower = new int[size], upper = new int[size];
        for (int i = 0; i < size; i++) {
            preferred[i] = profile.get(i).getY();
            int ground = scan.minimumTerrainBySegment()[i];
            if (i == 0 || i == size - 1 || fixed[i] || ground == Integer.MAX_VALUE) {
                lower[i] = upper[i] = preferred[i];
                continue;
            }
            lower[i] = scan.lowestBuildableY(i);
            upper[i] = scan.highestBuildableY(i, preferred[i]);
        }
        var cfg = ConfigService.routeSettings().roadAppearance();
        int perTwo = cfg.slopeLimitEnabled() ? Math.max(1, cfg.maxSlopeStepPerTwoSegments()) : -1;
        var window = cfg.slopeLimitEnabled() ? ProfileGradeWindow.from(profile, fixed, null, GradeCap.current()) : null;
        var heights = new ProfileSlopeLimits(size, 1, perTwo, null, window).project(preferred, lower, upper);
        if (heights.isEmpty()) return profile;
        var result = new ArrayList<BlockPos>(size);
        for (int i = 0; i < size; i++) result.add(profile.get(i).atY(heights.get()[i]));
        return result;
    }

    /** 在既定几何上调整高程，重建后核对最终结构与真实挖填。 */
    private static RoadData repairProfile(RoadData road, RoadPathCalculator.ConstructionContinuity continuity,
            List<BlockPos> originalProfile, ServerLevel level, TerrainSamplingCache cache,
            StructureConnection connection, PathfindingCostConfig fine) {
        List<BlockPos> continuityProfile = originalProfile;
        if (continuity.requiresRepair()) {
            boolean[] fixed = RoadPathCalculator.fixedHeightMask(road, RoadPathCalculator.physicalBypassMask(road));
            continuityProfile = fitEarthwork(originalProfile, continuity, fixed);
            BlockPos conflict = RoadPathCalculator.conflictPosition(road, continuity.conflictSegment());
            int target = conflict == null || continuity.conflictSegment() < 0
                    || continuity.conflictSegment() >= road.targetY().size()
                    ? Integer.MIN_VALUE : road.targetY().get(continuity.conflictSegment());
            int terrain = continuity.conflictSegment() < 0
                    || continuity.conflictSegment() >= continuity.minimumTerrainBySegment().length
                    ? Integer.MAX_VALUE
                    : continuity.minimumTerrainBySegment()[continuity.conflictSegment()];
            FillConflictWidth width = RoadPathCalculator.conflictWidth(road, continuity);
            // 冲突范围有起止两项；少一个占位符会使宽度和道路身份变成错误诊断。
            RoadPathCalculator.LOGGER.info("【施工连续性预检的挖填与冲突位置】 " + "RoadWeaver continuity preflight: sampledColumns={} maxFillDepth={} maxCutDepth={} "
                        + "conflictSegment={} conflictPos={} targetY={} terrainY={} unsafeFillRange={}..{} "
                        + "unsafeWidthBlocks={} owners={} -> {}",
                    continuity.sampledColumns(), continuity.maxFillDepth(), continuity.maxCutDepth(),
                    continuity.conflictSegment(), conflict, target, terrain,
                    width.start(), width.end(), RoadPathCalculator.formatWidth(width.widthBlocks()),
                    road.ownerA2dKey(), road.ownerB2dKey());
        }
        List<BlockPos> repaired = AccurateGradeRepairPlanner.repair(
                continuityProfile, level, cache.getAccurateSampler(level), fine, connection);
        if (repaired == null || repaired.size() < 2) repaired = continuityProfile;
        if (repaired.equals(originalProfile)) {
            RoadPathCalculator.LOGGER.warn("【施工修复未改变未通过检查的原剖面】 owners={}->{} cut={} fill={} conflict={}",
                    road.ownerA2dKey(), road.ownerB2dKey(), continuity.maxCutDepth(),
                    continuity.maxFillDepth(), continuity.conflictSegment());
            return null;
        }

        RoadData candidate = RoadPathCalculator.rebuildRoadDataFromProfile(road, repaired, level, cache, connection);
        if (candidate == null) {
            // 修复没有产生可交付道路，原路仍保留在调用方作下一轮规划依据。

            RoadPathCalculator.LOGGER.warn("【连续性修复后的道路重建失败】 " + "RoadWeaver continuity repair rebuild failed owners={} -> {} conflictSegment={} "
                            + "nodes={} reason={}",
                    road.ownerA2dKey(), road.ownerB2dKey(), continuity.conflictSegment(), repaired.size(),
                    RoadPathCalculator.consumeRebuildFailureReason());
            return null;
        }
        List<RoadSegmentPlacement> rebuilt = candidate.roadSegmentList();
        candidate = RoadDataValidator.repairFinalHeightSteps(
                candidate, level, cache);
        RoadDataValidator.ValidationResult candidateValidation =
                RoadDataValidator.validateFinalRoad(candidate);
        if (!candidateValidation.valid()) {
            // 记录修复候选未通过最终结构校验的原因。

            RoadPathCalculator.LOGGER.warn("【连续性修复候选数据无效】 " + "RoadWeaver continuity repair candidate invalid reason={} index={} owners={} -> {} detail={}",
                    candidateValidation.reason(), candidateValidation.index(),
                    road.ownerA2dKey(), road.ownerB2dKey(), candidateValidation.detail());
            return null;
        }
        ConstructionContinuity repairedContinuity = RoadPathCalculator.inspectConstructionContinuity(candidate, level, cache);
        if (repairedContinuity.unsafeSideFill()) {
            // 通用修坡或改线可能改变对角铺面和侧填预算，给新出现的冲突一次定稿前修复机会。
            var adjusted = RoadPathCalculator.repairSideFillProfile(candidate, repairedContinuity, RoadPathCalculator.physicalBypassMask(candidate),
                    next -> RoadPathCalculator.inspectConstructionContinuity(next, level, cache, false));
            if (adjusted != null) return adjusted;
        }
        if (repairedContinuity.requiresRepair()) {
            if (acceptable(candidate, repairedContinuity)) {
                BlockPos bConflict = RoadPathCalculator.conflictPosition(candidate, repairedContinuity.conflictSegment());
                RoadPathCalculator.LOGGER.info("【剩余局部中心纵坡可施工，接受该修复】 " + "RoadWeaver accepted buildable residual local centre grade owners={} -> {} "
                                + "maxCutDepth={} maxFillDepth={} conflictSegment={} conflictPos=({},{}) nodes={} -> {}",
                        road.ownerA2dKey(), road.ownerB2dKey(),
                        repairedContinuity.maxCutDepth(), repairedContinuity.maxFillDepth(),
                        repairedContinuity.conflictSegment(),
                        bConflict == null ? "?" : bConflict.getX(),
                        bConflict == null ? "?" : bConflict.getZ(),
                        road.roadSegmentList().size(), rebuilt.size());
                return candidate;
            }
            BlockPos conflict = RoadPathCalculator.conflictPosition(candidate, repairedContinuity.conflictSegment());
            // 同时记录挖方与填方，便于区分实际超限原因。
            RoadPathCalculator.LOGGER.warn("【连续性修复不完整，尝试保留局部缺口】 " + "RoadWeaver local construction repair remains incomplete; checking a reasoned local gap "
                            + "owners={} -> {} maxCutDepth={} (limit={}) maxFillDepth={} (limit={}) "
                            + "conflictSegment={} conflictPos={}",
                    road.ownerA2dKey(), road.ownerB2dKey(),
                    repairedContinuity.maxCutDepth(), RoadPathCalculator.MAX_BUILDABLE_CENTER_CUT_DEPTH,
                    repairedContinuity.maxFillDepth(), RoadPathCalculator.MAX_BUILDABLE_CENTER_FILL_DEPTH,
                    repairedContinuity.conflictSegment(), conflict);
            return retainUnbuildableSections(candidate, repairedContinuity, level, cache, "profile-repair");
        }
        if (!acceptable(candidate, repairedContinuity)) return null;
        RoadPathCalculator.LOGGER.info("【局部连续性和高度修复已接受】 " + "RoadWeaver accepted local continuity/height repair owners={} -> {} nodes={} -> {}",
                road.ownerA2dKey(), road.ownerB2dKey(), road.roadSegmentList().size(), rebuilt.size());
        return candidate;
    }

    /** 几何与挖填必须同时通过，软阈值只决定是否值得尝试修复。 */
    private static boolean acceptable(RoadData road, ConstructionContinuity continuity) {
        return RoadPathCalculator.isBuildableContinuity(continuity) && RoadDataValidator.validateFinalRoad(road).valid();
    }
}
