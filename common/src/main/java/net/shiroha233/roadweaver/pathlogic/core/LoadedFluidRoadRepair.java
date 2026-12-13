/* 文件职责：在定稿时尝试绕开已知有害流体。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.function.BinaryOperator;
import java.util.function.Predicate;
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
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathFinalizeOps;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadStructureValidator;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadWaterValidator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;

public final class LoadedFluidRoadRepair {
    private static final int MAX_HAZARD_SPREAD = 32;
    private static final int MAX_WINDOW_EXTENSIONS = 3;
    private static final int MAX_DETOUR_WINDOWS = 3;
    private static final int MAX_FLUID_VALIDATIONS = 24;
    private static final int MAX_FLUID_GAP_STATIONS = 128;
    private static final int MAX_CONTIGUOUS_FLUID_GAP = 64;

    private LoadedFluidRoadRepair() {}

    static RoadData tryRepair(ServerLevel level, StructureConnection connection, RoadData road,
            TerrainSamplingCache cache, StreamsReflowingCompat.SamplingSession streams,
            FinalRoadWaterValidator.ValidationResult failure) {
        var structureEnabled = ConfigService.routeSettings().structureAvoidanceEnabled();
        FinalRoadWaterValidator.WaterValidation validate = candidate ->
                FinalRoadWaterValidator.validate(level, candidate, cache, streams);
        if (!RoadFluidClearance.REFUSAL.equals(failure.reason())) return road;
        Predicate<RoadData> accept = candidate -> {
            // 流体和挖填已通过，才刷新结构快照做最后验收。
            if (!structureEnabled) return true;
            PathFinalizeOps.refreshPlanningSnapshot(level, connection, centers(candidate));
            var structure = FinalRoadStructureValidator.validate(level, connection, candidate, cache, streams);
            if (structure.safe()) return true;
            Road.LOGGER.info("【绕行与结构保护相交】 原因={} 碰撞={}", structure.reason(), structure.collision());
            PathFinalizeOps.refreshPlanningSnapshot(level, connection, centers(road));
            return false;
        };
        var collisions = FinalRoadWaterValidator.loadedHazardCollisions(level, road, cache);
        var bypass = tryUnderpass(road, collisions, level.getMinBuildHeight(), validate,
                candidate -> FinalRoadWaterValidator.loadedHazardCollisions(level, candidate, cache),
                candidate -> RoadPathCalculator.hasBuildableConstructionHeight(candidate, level, cache)
                        && accept.test(candidate));
        if (bypass != road) return bypass;
        var detour = tryRepair(road, failure, ConfigService.routeSettings().bridgeRampSegments(), validate,
                (base, candidate) -> PathFinalizeOps.fitDetourProfile(base, candidate, level, cache), accept);
        return detour != road ? detour : retainHazardGaps(road, collisions, validate);
    }

    /** 一次收齐多站岩浆的下穿约束。下降后若露出更低一层岩浆，按新净空重采。 */
    public static RoadData tryUnderpass(RoadData road, List<FinalRoadWaterValidator.Collision> collisions, int minY,
            FinalRoadWaterValidator.WaterValidation validate,
            java.util.function.Function<RoadData, List<FinalRoadWaterValidator.Collision>> rescan,
            Predicate<RoadData> accept) {
        RoadData current = road;
        for (int pass = 0; pass < MAX_WINDOW_EXTENSIONS; pass++) {
            var candidate = FluidTunnelBypass.lower(current, collisions, minY);
            if (candidate == current || !RoadDataValidator.validateFinalRoad(candidate).valid()) return road;
            var validation = validate.validate(candidate);
            if (validation.safe()) {
                var profile = RoadProfileRecovery.Profile.fromRoad(candidate);
                if (RoadProfileRecovery.clashAtNewFootprint(road.roadSegmentList(), profile, candidate.width(),
                        i -> !road.targetY().get(i).equals(candidate.targetY().get(i))) != null
                        || !accept.test(candidate)) return road;
                Road.LOGGER.info("【定稿已从有害流体下方穿过】 owners={}->{} 轮次={} 冲突数={}",
                        road.ownerA2dKey(), road.ownerB2dKey(), pass + 1, collisions.size());
                return candidate;
            }
            if (!RoadFluidClearance.REFUSAL.equals(validation.reason()) || pass + 1 == MAX_WINDOW_EXTENSIONS) break;
            current = candidate;
            collisions = rescan.apply(current);
        }
        return road;
    }

    static RoadData tryRepair(RoadData road, FinalRoadWaterValidator.ValidationResult failure,
            int bridgeRamp, FinalRoadWaterValidator.WaterValidation validateFluid, Predicate<RoadData> accept) {
        return tryRepair(road, failure, bridgeRamp, validateFluid, (base, candidate) -> candidate, accept);
    }

    static RoadData tryRepair(RoadData road, FinalRoadWaterValidator.ValidationResult failure,
            int bridgeRamp, FinalRoadWaterValidator.WaterValidation validateFluid,
            BinaryOperator<RoadData> fit, Predicate<RoadData> accept) {
        var budget = new DetourBudget(bridgeRamp, validateFluid, fit, accept);
        var repaired = tryWindow(road, failure, budget, MAX_DETOUR_WINDOWS);
        return repaired == null ? road : repaired;
    }

    /** 合并已确认的事故站和洞口两侧安全余量，再终验整条剩余道路。 */
    static RoadData retainHazardGaps(RoadData road, List<FinalRoadWaterValidator.Collision> collisions,
            FinalRoadWaterValidator.WaterValidation validate) {
        if (collisions.isEmpty()) return road;
        long startedAt = System.nanoTime();
        int size = road.roadSegmentList().size();
        var masks = ConstructionSpanMasks.of(road, 0);
        var marked = new BitSet(size);
        for (var hit : collisions) {
            int margin = "loaded_portal_excavation_fluid".equals(hit.source()) ? 1 : 0;
            int first = hit.segmentIndex() - margin, last = hit.segmentIndex() + margin;
            if (first <= 0 || last >= size - 1) return rejectGap(road, "fixed_endpoint", hit.segmentIndex());
            for (int station = first; station <= last; station++) {
                if (masks.protectedGapAt(station)) continue;
                if (masks.junctionAt(station) || masks.networkReuseAt(station) || masks.preserveGradeAt(station)) {
                    return rejectGap(road, "fixed_crossing_or_junction", station);
                }
                marked.set(station);
            }
        }
        if (marked.isEmpty()) return road;
        // 长路上的实测岩浆带允许独立留缺。较短路线沿用原先可接受的缺口额度。
        int limit = Math.min(MAX_FLUID_GAP_STATIONS, Math.max(24, size / 10));
        int continuousLimit = Math.min(MAX_CONTIGUOUS_FLUID_GAP, Math.max(32, size / 12));
        if (marked.cardinality() > limit) {
            return rejectGap(road, "route_budget", marked.cardinality(), limit);
        }
        var centers = centers(road);
        var spans = new ArrayList<>(road.spans());
        var ranges = new ArrayList<String>();
        for (int first = marked.nextSetBit(0); first >= 0; ) {
            int end = marked.nextClearBit(first);
            if (end - first > continuousLimit) {
                return rejectGap(road, "continuous_gap_budget_" + first + ".." + (end - 1), end - first, continuousLimit);
            }
            spans.add(new RoadSpan(centers.get(first), centers.get(end - 1), SpanType.PROTECTED_GAP));
            ranges.add(first + ".." + (end - 1));
            first = marked.nextSetBit(end);
        }
        var candidate = new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                road.roadSegmentList(), spans, road.targetY(), road.ownerA2dKey(), road.ownerB2dKey());
        var geometry = RoadDataValidator.validateFinalRoad(candidate);
        if (!geometry.valid()) return rejectGap(road, geometry.reason(), geometry.index());
        var result = validate.validate(candidate);
        if (!result.safe()) return rejectGap(road, result.reason(),
                result.collision() == null ? -1 : result.collision().segmentIndex());
        Road.LOGGER.info("【有害流体局部缺口复验通过】 [ROAD-FLUID-GAP] owners={}->{} stations={} ranges={} collisions={} budget={} elapsedMs={} result=validated",
                road.ownerA2dKey(), road.ownerB2dKey(), marked.cardinality(), ranges, collisions.size(), limit,
                (System.nanoTime() - startedAt) / 1_000_000L);
        return candidate;
    }

    private static RoadData rejectGap(RoadData road, String reason, int stationOrCount) {
        Road.LOGGER.info("【有害流体缺口候选未通过】 [ROAD-FLUID-GAP] owners={}->{} reason={} stationOrCount={} result=rejected",
                road.ownerA2dKey(), road.ownerB2dKey(), reason, stationOrCount);
        return road;
    }

    private static RoadData rejectGap(RoadData road, String reason, int stations, int limit) {
        Road.LOGGER.info("【有害流体缺口超过额度】 [ROAD-FLUID-GAP] owners={}->{} reason={} stationOrCount={} budget={} result=rejected",
                road.ownerA2dKey(), road.ownerB2dKey(), reason, stations, limit);
        return road;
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
            var shifted = shift(road, centers, first, last, shiftZ, offset, budget.bridgeRamp);
            if (shifted == null) {
                Road.LOGGER.info("【有害流体绕行候选几何或锁定跨度不符】 owners={}->{} 站={}..{} 侧移={}",
                        road.ownerA2dKey(), road.ownerB2dKey(), first, last, offset);
                return null;
            }
            var candidate = shifted;
            budget.remaining--;
            var validation = budget.validateFluid.validate(shifted);
            if (validation.safe()) {
                var fitted = budget.fit.apply(road, shifted);
                if (fitted == null) {
                    Road.LOGGER.info("【绕行路幅无法在坡限内贴合地形】 站={}..{} 侧移={}", first, last, offset);
                    return null;
                }
                if (fitted != shifted) {
                    var profile = RoadProfileRecovery.Profile.fromRoad(fitted);
                    if (RoadProfileRecovery.clashAtNewFootprint(road.roadSegmentList(), profile, fitted.width(),
                            i -> !shifted.targetY().get(i).equals(fitted.targetY().get(i))) != null
                            || budget.remaining == 0) return null;
                    budget.remaining--;
                    validation = budget.validateFluid.validate(fitted);
                }
                candidate = fitted;
            }
            if (validation.safe()) {
                if (!budget.accept.test(candidate)) return null;
                Road.LOGGER.info("【定稿已绕开有害流体】 owners={}->{} 站={}..{} 侧移={}",
                        road.ownerA2dKey(), road.ownerB2dKey(), first, last, offset);
                return candidate;
            }
            var hit = validation.collision();
            Road.LOGGER.info("【绕行仍触及流体或缺少地形】 站={}..{} 侧移={} 已重拟合={} 原因={} 碰撞={}",
                    first, last, offset, candidate != shifted, validation.reason(), hit);
            if (!RoadFluidClearance.REFUSAL.equals(validation.reason()) || hit == null) return null;
            int next = hit.segmentIndex();
            // 只延长被实际查到的险段。已完整横移仍撞流体时，当前侧要换方向或距离。
            if (next >= first && next <= last) return null;
            int expandedFirst = Math.min(first, next), expandedLast = Math.max(last, next);
            if (expandedLast - expandedFirst > MAX_HAZARD_SPREAD) {
                // 重拟合可能在引道暴露新的岩浆。远处另开窗口时带上已经修好的路幅和标高。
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
        private final BinaryOperator<RoadData> fit;
        private final Predicate<RoadData> accept;
        private int remaining = MAX_FLUID_VALIDATIONS;

        private DetourBudget(int bridgeRamp, FinalRoadWaterValidator.WaterValidation validateFluid,
                             BinaryOperator<RoadData> fit, Predicate<RoadData> accept) {
            this.bridgeRamp = bridgeRamp;
            this.validateFluid = validateFluid;
            this.fit = fit;
            this.accept = accept;
        }
    }

    private static List<BlockPos> centers(RoadData road) {
        return road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
    }

    /** 有界横移共用于避险和靠山切入，保留窗外原路及每站已定稿的施工标记。 */
    public static RoadData shift(RoadData road, List<BlockPos> centers, int firstHazard, int lastHazard, boolean shiftZ, int offset,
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
        for (int i = from; i <= to; i++) {
            var next = raster.get(i - sampleStart);
            var previous = road.roadSegmentList().get(i);
            sections.set(i, new RoadSegmentPlacement(next.middlePos(), next.positions(),
                    previous.steepGrade(), previous.openTunnelSide()));
        }
        var profile = new RoadProfileRecovery.Profile(sections, spans, road.targetY(), SegmentPaver.pavementMode(road));
        var candidate = RoadProfileRecovery.withProfile(road, profile);
        if (!RoadDataValidator.validateFinalRoad(candidate).valid()
                || RoadProfileRecovery.clashAtNewFootprint(road.roadSegmentList(), profile, road.width()) != null) return null;
        return candidate;
    }
}
