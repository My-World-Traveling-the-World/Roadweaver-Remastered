/* 文件职责：在定稿时尝试绕开已知有害流体。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathlogic.construction.RoadFluidClearance;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathFinalizeOps;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadStructureValidator;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadWaterValidator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.postprocess.PathPostProcessor;

final class LoadedFluidRoadRepair {
    private static final int MAX_HAZARD_SPREAD = 32;
    private static final int MAX_WINDOW_EXTENSIONS = 3;
    private static final int MAX_DETOUR_WINDOWS = 3;
    private static final int MAX_FLUID_VALIDATIONS = 24;

    private LoadedFluidRoadRepair() {}

    static RoadData tryRepair(ServerLevel level, StructureConnection connection, RoadData road,
            TerrainSamplingCache cache, StreamsReflowingCompat.SamplingSession streams,
            FinalRoadWaterValidator.ValidationResult failure) {
        var structureEnabled = ConfigService.get().structureAvoidanceEnabled();
        return tryRepair(road, failure, ConfigService.get().bridgeRampSegments(),
                candidate -> FinalRoadWaterValidator.validate(level, candidate, cache, streams),
                candidate -> PathFinalizeOps.fitDetourProfile(road, candidate, level, cache), candidate -> {
            // 流体和挖填已通过，才刷新结构快照做最后验收。
            if (!structureEnabled) return true;
            PathFinalizeOps.refreshPlanningSnapshot(level, connection, centers(candidate));
            var structure = FinalRoadStructureValidator.validate(level, connection, candidate, cache, streams);
            if (structure.safe()) return true;
            Road.LOGGER.info("【绕行与结构保护相交】 原因={} 碰撞={}", structure.reason(), structure.collision());
            PathFinalizeOps.refreshPlanningSnapshot(level, connection, centers(road));
            return false;
        });
    }

    static RoadData tryRepair(RoadData road, FinalRoadWaterValidator.ValidationResult failure,
            int bridgeRamp, FinalRoadWaterValidator.WaterValidation validateFluid, Predicate<RoadData> accept) {
        return tryRepair(road, failure, bridgeRamp, validateFluid, UnaryOperator.identity(), accept);
    }

    static RoadData tryRepair(RoadData road, FinalRoadWaterValidator.ValidationResult failure,
            int bridgeRamp, FinalRoadWaterValidator.WaterValidation validateFluid,
            UnaryOperator<RoadData> fit, Predicate<RoadData> accept) {
        var budget = new DetourBudget(bridgeRamp, validateFluid, fit, accept);
        var repaired = tryWindow(road, failure, budget, MAX_DETOUR_WINDOWS);
        return repaired == null ? road : repaired;
    }

    private static RoadData tryWindow(RoadData road, FinalRoadWaterValidator.ValidationResult failure,
            DetourBudget budget, int windowsLeft) {
        if (windowsLeft == 0 || !RoadFluidClearance.REFUSAL.equals(failure.reason()) || failure.collision() == null) return null;
        var hit = failure.collision();
        int station = hit.segmentIndex();
        if (station <= 0 || station >= road.roadSegmentList().size() - 1) return null;
        var centers = centers(road);
        var before = centers.get(station - 1);
        var after = centers.get(station + 1);
        int dx = after.getX() - before.getX(), dz = after.getZ() - before.getZ();
        if (dx == 0 && dz == 0) return null;
        boolean shiftZ = Math.abs(dx) >= Math.abs(dz);
        int clearance = road.width() / 2 + 3;
        // 按实际冲突列决定先往哪边走。横移保留原逐站高度，近岸或近村口也不必重锁高度。
        var center = centers.get(station);
        int side = (shiftZ ? hit.position().getZ() > center.getZ() : hit.position().getX() > center.getX()) ? -1 : 1;
        for (int distance : new int[]{clearance, clearance + 4}) {
            for (int direction : new int[]{side, -side}) {
                int offset = direction * distance;
                if (budget.remaining == 0) return null;
                var candidate = tryOffset(road, centers, station, shiftZ, offset, budget, windowsLeft);
                if (candidate != null) return candidate;
            }
        }
        return null;
    }

    private static RoadData tryOffset(RoadData road, List<BlockPos> centers, int station, boolean shiftZ, int offset,
            DetourBudget budget, int windowsLeft) {
        int first = station, last = station;
        for (int extension = 0; extension <= MAX_WINDOW_EXTENSIONS && budget.remaining > 0; extension++) {
            var candidate = shift(road, centers, first, last, shiftZ, offset, budget.bridgeRamp);
            if (candidate == null) {
                Road.LOGGER.info("【有害流体绕行候选几何或锁定跨度不符】 owners={}->{} 站={}..{} 侧移={}",
                        road.ownerA2dKey(), road.ownerB2dKey(), first, last, offset);
                return null;
            }
            budget.remaining--;
            var validation = budget.validateFluid.validate(candidate);
            if (validation.safe()) {
                var fitted = budget.fit.apply(candidate);
                if (fitted == null) {
                    Road.LOGGER.info("【绕行路幅无法在坡限内贴合地形】 站={}..{} 侧移={}", first, last, offset);
                    return null;
                }
                if (fitted != candidate) {
                    var profile = new RoadProfileRecovery.Profile(fitted.roadSegmentList(), fitted.spans(), fitted.targetY());
                    if (RoadProfileRecovery.clashAtNewFootprint(road.roadSegmentList(), profile, fitted.width(),
                            i -> !candidate.targetY().get(i).equals(fitted.targetY().get(i))) != null
                            || budget.remaining == 0) return null;
                    budget.remaining--;
                    var fittedValidation = budget.validateFluid.validate(fitted);
                    if (!fittedValidation.safe()) {
                        Road.LOGGER.info("【旁路重拟合仍触及流体或缺少地形】 原因={} 碰撞={}",
                                fittedValidation.reason(), fittedValidation.collision());
                        return null;
                    }
                }
                if (!budget.accept.test(fitted)) return null;
                Road.LOGGER.info("【定稿已绕开有害流体】 owners={}->{} 站={}..{} 侧移={}",
                        road.ownerA2dKey(), road.ownerB2dKey(), first, last, offset);
                return fitted;
            }
            var hit = validation.collision();
            Road.LOGGER.info("【绕行仍触及流体或缺少地形】 站={}..{} 侧移={} 原因={} 碰撞={}",
                    first, last, offset, validation.reason(), hit);
            if (!RoadFluidClearance.REFUSAL.equals(validation.reason()) || hit == null) return null;
            int next = hit.segmentIndex();
            // 只延长被实际查到的险段。已完整横移仍撞流体时，当前侧要换方向或距离。
            if (next >= first && next <= last) return null;
            int expandedFirst = Math.min(first, next), expandedLast = Math.max(last, next);
            if (expandedLast - expandedFirst > MAX_HAZARD_SPREAD) {
                // 相距较远的两段各自绕行，前一段的候选暂存。整条通过后才交给发布方。
                int shoulder = Math.abs(offset) + 5;
                if (next >= first - shoulder && next <= last + shoulder) return null;
                return tryWindow(candidate, validation, budget, windowsLeft - 1);
            }
            first = expandedFirst;
            last = expandedLast;
        }
        return null;
    }

    private static final class DetourBudget {
        private final int bridgeRamp;
        private final FinalRoadWaterValidator.WaterValidation validateFluid;
        private final UnaryOperator<RoadData> fit;
        private final Predicate<RoadData> accept;
        private int remaining = MAX_FLUID_VALIDATIONS;

        private DetourBudget(int bridgeRamp, FinalRoadWaterValidator.WaterValidation validateFluid,
                             UnaryOperator<RoadData> fit, Predicate<RoadData> accept) {
            this.bridgeRamp = bridgeRamp;
            this.validateFluid = validateFluid;
            this.fit = fit;
            this.accept = accept;
        }
    }

    private static List<BlockPos> centers(RoadData road) {
        return road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
    }

    private static RoadData shift(RoadData road, List<BlockPos> centers, int firstHazard, int lastHazard, boolean shiftZ, int offset,
                                  int bridgeRamp) {
        int length = Math.abs(offset);
        int offsetStart = firstHazard - length - 2;
        int offsetEnd = lastHazard + length + 2;
        if (offsetStart < 0 || offsetEnd >= centers.size()) return null;
        int from = Math.max(0, offsetStart - 3), to = Math.min(centers.size() - 1, offsetEnd + 3);
        int sampleStart = Math.max(0, from - 4), sampleEnd = Math.min(centers.size() - 1, to + 4);
        var slice = new ArrayList<>(centers.subList(sampleStart, sampleEnd + 1));
        for (int i = offsetStart + 1; i < offsetEnd; i++) {
            // 每站最多改变一格横移量，两头接回原走向，中心附近保留一个完整断面。
            int move = Integer.signum(offset) * Math.min(length, Math.min(i - offsetStart, offsetEnd - i));
            slice.set(i - sampleStart, centers.get(i).offset(shiftZ ? 0 : move, 0, shiftZ ? move : 0));
        }
        var spans = new ArrayList<RoadSpan>(road.spans().size());
        for (var span : road.spans()) {
            int first = centers.indexOf(span.start()), last = centers.indexOf(span.end());
            if (first < 0 || last < 0) return null;
            if (span.type() != SpanType.TUNNEL) {
                // 桥头、共用路段和路口已经有各自接缝，候选不得改动这些位置的铺面。
                int pad = switch (span.type()) {
                    case BRIDGE, ROAD_CROSSING, CULVERT -> bridgeRamp;
                    default -> 0;
                };
                if (Math.min(first, last) - pad <= to && Math.max(first, last) + pad >= from) return null;
                spans.add(span);
            } else {
                var a = first < sampleStart || first > sampleEnd ? span.start() : slice.get(first - sampleStart);
                var b = last < sampleStart || last > sampleEnd ? span.end() : slice.get(last - sampleStart);
                spans.add(new RoadSpan(a, b, span.type()));
            }
        }
        if (slice.stream().distinct().count() != slice.size()) return null;
        // 栅格化只替换受影响的落列。多取前后站供归属计算，窗外原路幅继续复用。
        var raster = PathPostProcessor.rasterizeStations(slice, road.width());
        var sections = new ArrayList<>(road.roadSegmentList());
        for (int i = from; i <= to; i++) sections.set(i, raster.get(i - sampleStart));
        var profile = new RoadProfileRecovery.Profile(sections, spans, road.targetY());
        var candidate = RoadProfileRecovery.withProfile(road, profile);
        if (!RoadDataValidator.validateFinalRoad(candidate).valid()
                || RoadProfileRecovery.clashAtNewFootprint(road.roadSegmentList(), profile, road.width()) != null) return null;
        return candidate;
    }
}
