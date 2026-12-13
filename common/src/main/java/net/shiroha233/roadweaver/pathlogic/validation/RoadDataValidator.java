/* 文件职责：校验最终道路的站序、跨度与高程，协调末次接坡。 */
package net.shiroha233.roadweaver.pathlogic.validation;
import net.shiroha233.roadweaver.core.model.CoordKeys;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.RoadSpanStationIndex;
import net.shiroha233.roadweaver.core.model.SpanType;

import java.util.HashMap;
import java.util.HashSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.shiroha233.roadweaver.util.WeakIdentityCache;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileFeasibility;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileSolverMode;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadHeightInterpolator;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.construction.BuildFrame;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.decoration.system.AboveColumnClearer;
import net.shiroha233.roadweaver.persistence.chunk.RoadFingerprint;
import net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder;
import net.shiroha233.roadweaver.pathlogic.tunnel.RoadTunnelBuilder;

/** 合流后、落盘前检查最终结构约束，不能拿合流前结果替代。 */
public final class RoadDataValidator {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    /** 模型冻结后按实例复用，避免热命中仍扫描整路内容；弱键不延长道路生命周期。 */
    private static final WeakIdentityCache<RoadData, ValidationResult> VALIDATION_RESULTS = new WeakIdentityCache<>(4096);

    private RoadDataValidator() {
    }

    public static boolean isValidFinalRoad(RoadData road) {
        return validateFinalRoad(road).valid();
    }

    /** 普通台阶和超过硬限的台阶均交给末次接坡使用同一组约束修复。 */
    public static boolean isRepairableHeightStep(ValidationResult validation) {
        return "invalid-height-step".equals(validation.reason())
                || "height-step-over-hard-limit".equals(validation.reason());
    }

    /** 所有求坡模式发布前均检查完整路幅净空。 */
    public static ValidationResult validateForPublication(RoadData road) {
        var data = validateFinalRoad(road);
        if (!data.valid()) return data;
        var clash = findFootprintClash(road, List.of(), i -> false);
        return clash == null ? data : ValidationResult.failure("full-width-clearance-conflict", clash.later(),
                clash.column(), "stations=" + clash.earlier() + "/" + clash.later()
                        + " profileY=" + road.targetY().get(clash.earlier()) + "/" + road.targetY().get(clash.later())
                        + (clash.pavementConflict() == null ? "" : " pavementConflict=" + clash.pavementConflict()));
    }

    public record PavementConflict(int pavedStation, int clearingStation, BlockPos pavement,
                                   int clearanceMinY, long clearanceMaxY) {}

    public record FootprintClash(BlockPos column, int earlier, int later, PavementConflict pavementConflict) {
        public FootprintClash(BlockPos column, int earlier, int later) {
            this(column, earlier, later, null);
        }
    }

    public static FootprintClash findFootprintClash(RoadData candidate, List<RoadSegmentPlacement> before,
            java.util.function.IntPredicate heightChanged) {
        return findFootprintClash(candidate, before, heightChanged, SegmentPaver.pavementMode(candidate));
    }

    /** 草稿尚未携带材料时也要按本次真实铺面模式验几何，不能用空材料跳过共列冲突。 */
    public static FootprintClash findFootprintClash(RoadData candidate, List<RoadSegmentPlacement> before,
            java.util.function.IntPredicate heightChanged, SegmentPaver.PavementMode pavementMode) {
        var centers = candidate.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] profile = candidate.targetY().stream().mapToInt(Integer::intValue).toArray();
        // 坡道范围只影响桥头保高位，隧道和保护缺口可与铺面净空共用同一份索引。
        var masks = ConstructionSpanMasks.of(candidate, ConfigService.get().bridgeRampSegments());
        boolean[] tunnel = masks.tunnel();
        for (var span : candidate.spans()) {
            if (span.type() != SpanType.TUNNEL_JUNCTION) continue;
            int first = PlannedSectionBuilder.indexOf(centers, span.start());
            int last = PlannedSectionBuilder.indexOf(centers, span.end());
            if (first >= 0 && last >= 0) java.util.Arrays.fill(tunnel, Math.min(first, last), Math.max(first, last) + 1, true);
        }
        var footprints = new ArrayList<List<BlockPos>>(centers.size());
        for (int i = 0; i < centers.size(); i++) {
            var station = candidate.roadSegmentList().get(i);
            var section = tunnel[i] ? PlannedSectionBuilder.plannedSection(station, i, centers, profile, i) : null;
            // 比较整幅洞身和侧壁，避免两条路腿只有路肩或衬砌撞在一起时漏检。
            footprints.add(section == null ? station.positions() : section.shell());
        }
        var oldCenters = new LongOpenHashSet(before.size());
        for (var station : before) oldCenters.add(CoordKeys.blockXz(station.middlePos()));
        var newColumns = new LongOpenHashSet();
        for (int i = 0; i < candidate.roadSegmentList().size(); i++) {
            var station = candidate.roadSegmentList().get(i);
            if (heightChanged.test(i) || !oldCenters.contains(CoordKeys.blockXz(station.middlePos()))) {
                for (var column : footprints.get(i)) newColumns.add(CoordKeys.blockXz(column));
            }
        }
        if (newColumns.isEmpty()) return null;
        var pavement = new PavementClearance(candidate, centers, profile, pavementMode, tunnel, masks);
        var visits = new Long2ObjectOpenHashMap<IntArrayList>(newColumns.size());
        var distance = new double[centers.size()];
        for (int i = 1; i < centers.size(); i++) {
            distance[i] = distance[i - 1] + PathMetricsOps.horizontalDistance(centers.get(i - 1), centers.get(i));
        }
        // 保留每次经过的站序，最高和最低不能区分正常接坡与真正折返。
        for (int i = 0; i < candidate.roadSegmentList().size(); i++) {
            if (masks.protectedGapAt(i)) continue;
            for (var column : footprints.get(i)) {
                int y = tunnel[i] ? RoadHeightInterpolator.getInterpolatedYNear(
                        column.getX(), column.getZ(), centers, profile, i, 2) : profile[i];
                long key = CoordKeys.blockXz(column);
                if (!newColumns.contains(key)) continue;
                var stations = visits.computeIfAbsent(key, ignored -> new IntArrayList(2));
                for (int j = 0; j < stations.size(); j++) {
                    int earlier = stations.getInt(j);
                    int oldY = tunnel[earlier] ? RoadHeightInterpolator.getInterpolatedYNear(
                            column.getX(), column.getZ(), centers, profile, earlier, 2) : profile[earlier];
                    long separation = Math.abs((long) y - oldY);
                    // 洞顶、上层路基之外至少留两格岩层，才允许不同路腿同列经过。
                    boolean stackedTunnel = tunnel[i] && tunnel[earlier]
                            && separation >= RoadTunnelBuilder.roofOffset() + 4;
                    int sectionWidth = tunnel[i] || tunnel[earlier] ? candidate.width() + 4 : candidate.width();
                    if (separation >= 2 && !stackedTunnel
                            && !sharesApproach(centers, distance, column, earlier, i, sectionWidth)) {
                        return new FootprintClash(column, earlier, i);
                    }
                    // 连续的中心坡不代表宽路面能同时存在，高处铺面也不能落进低站必需净空。
                    var conflict = pavement.conflict(column, earlier, i);
                    if (conflict != null) return new FootprintClash(column, earlier, i, conflict);
                }
                stations.add(i);
            }
        }
        return null;
    }

    /** 一次验收按站懒建铺面列，避免每对共列都重算整站插值和半砖归属。 */
    private static final class PavementClearance {
        private final RoadData road;
        private final List<BlockPos> centers;
        private final int[] profile;
        private final ConstructionSpanMasks.Masks masks;
        private final SegmentPaver.PavementMode mode;
        private final boolean[] tunnel;
        private final int roadTop, tunnelTop;
        private final boolean[] bridge, skippedBridge;
        private final List<Long2ObjectOpenHashMap<List<SegmentPaver.PavementCell>>> byStation;

        PavementClearance(RoadData road, List<BlockPos> centers, int[] profile, SegmentPaver.PavementMode mode,
                          boolean[] tunnel, ConstructionSpanMasks.Masks masks) {
            this.road = road;
            this.centers = centers;
            this.profile = profile;
            this.mode = mode;
            this.tunnel = tunnel;
            var config = ConfigService.get();
            this.masks = masks;
            roadTop = AboveColumnClearer.clearExtent(false, config.roadClearHeight()).topDy();
            tunnelTop = AboveColumnClearer.clearExtent(true, config.tunnelClearHeight()).topDy();
            var frame = BuildFrame.of(RoadFingerprint.compute(road), road.roadSegmentList(), road.spans(), config).copyForUser();
            bridge = frame.isBridge();
            skippedBridge = frame.skipSegments();
            byStation = new ArrayList<>(java.util.Collections.nCopies(centers.size(), null));
        }

        PavementConflict conflict(BlockPos column, int first, int last) {
            var earlier = at(first, column);
            var later = at(last, column);
            if (earlier.isEmpty() || later.isEmpty()) return null;
            int firstY = earlier.getFirst().materialY(), lastY = later.getFirst().materialY();
            // 正常相邻半格坡仍共用归并铺面；跨两格以上的高低路幅必须各自保住实体和净空。
            if (Math.abs((long) firstY - lastY) < 2) return null;
            boolean firstIsLower = firstY < lastY;
            int lower = firstIsLower ? first : last;
            int floor = firstIsLower ? firstY : lastY;
            long ceiling = (long) floor + (tunnel[lower] ? tunnelTop : roadTop);
            for (var cell : firstIsLower ? later : earlier) {
                if (cell.position().getY() >= floor && cell.position().getY() <= ceiling) {
                    return new PavementConflict(firstIsLower ? last : first, lower, cell.position(), floor, ceiling);
                }
            }
            return null;
        }

        private List<SegmentPaver.PavementCell> at(int station, BlockPos column) {
            // 真桥由独立甲板落块，不能用普通铺路器的列和净空替代其三维断面。
            if (bridge[station] || skippedBridge[station]) return List.of();
            var cells = byStation.get(station);
            if (cells == null) {
                cells = new Long2ObjectOpenHashMap<>();
                for (var cell : SegmentPaver.plannedPavementGeometry(road, station, centers, profile, masks,
                        tunnel[station], mode)) {
                    cells.computeIfAbsent(CoordKeys.blockXz(cell.position()), ignored -> new ArrayList<>(2)).add(cell);
                }
                byStation.set(station, cells);
            }
            return cells.getOrDefault(CoordKeys.blockXz(column), List.of());
        }
    }

    /** 局部搜索与发布终验共用连续接坡判据，不能只凭行程短就放过路幅外折回。 */
    public static boolean sharesApproach(List<BlockPos> centers, double[] distance, BlockPos column,
            int first, int last, int width) {
        double chord = PathMetricsOps.horizontalDistance(centers.get(first), centers.get(last));
        double travel = distance[last] - distance[first];
        // 同列中心无法视为两块不同的横坡，多绕出一个全路幅再折回也属于另一条路腿。
        if (chord == 0 || travel > chord + width) return false;
        double reach = width / 2.0D + 1.0D;
        for (int i = first; i <= last; i++) {
            if (PathMetricsOps.horizontalDistance(centers.get(i), column) > reach) return false;
        }
        return true;
    }

    public static ValidationResult validateFinalRoad(RoadData road) {
        if (road == null || road.roadSegmentList() == null || road.roadSegmentList().size() < RoadConstants.MIN_ROAD_STATIONS) {
            return ValidationResult.failure("road-too-short", -1, null,
                    "road or segments are null, or fewer than five stations");
        }
        ValidationResult cached = VALIDATION_RESULTS.get(road);
        if (cached != null) return cached;
        ValidationResult computed = validateFinalRoadUncached(road);
        VALIDATION_RESULTS.put(road, computed);
        return computed;
    }

    /** 调用方按首个失败原因选择恢复策略，须先确认站序和跨度，再交给修坡。 */
    private static ValidationResult validateFinalRoadUncached(RoadData road) {
        int count = road.roadSegmentList().size();
        if (road.targetY().size() != count) {
            return ValidationResult.failure("target-height-size", -1, null,
                    "segments=" + count + " targetY=" + road.targetY().size());
        }
        var exact = new HashMap<Long, Integer>();
        var horizontal = new HashMap<Long, Integer>();
        var stationFailure = indexStations(road, exact, horizontal);
        if (stationFailure != null) return stationFailure;

        boolean[] protectedGap = new boolean[count];
        if (!road.spans().isEmpty()) {
            var spanFailure = checkSpans(road, exact, horizontal, protectedGap);
            if (spanFailure != null) return spanFailure;
        }
        return validateHeightSteps(road, protectedGap);
    }

    /** 三维坐标保留首站，仅有高度漂移时回退到同列末站。成功时两个索引可直接用于跨度解析。 */
    private static ValidationResult indexStations(RoadData road, Map<Long, Integer> exact,
                                                  Map<Long, Integer> horizontal) {
        var segments = road.roadSegmentList();
        var targetY = road.targetY();
        for (int i = 0; i < segments.size(); i++) {
            RoadSegmentPlacement segment = segments.get(i);
            BlockPos center = segment.middlePos();
            if (center == null || segment.positions() == null || segment.positions().isEmpty()) {
                return ValidationResult.failure("invalid-station", i, center,
                        "missing center, footprint, or target height");
            }
            horizontal.put(CoordKeys.blockXz(center), i);
            exact.putIfAbsent(positionKey(center), i);
            if (i == 0) continue;
            BlockPos previous = segments.get(i - 1).middlePos();
            int step = Math.max(Math.abs(center.getX() - previous.getX()), Math.abs(center.getZ() - previous.getZ()));
            if (step == 0) {
                int heightDelta = Math.abs(targetY.get(i) - targetY.get(i - 1));
                if (heightDelta <= 1) continue;
                return ValidationResult.failure("invalid-center-step", i, center,
                        "previous=" + previous + " horizontalStep=0 heightDelta=" + heightDelta);
            }
            if (step > RoadConstants.MAX_CENTER_STEP) {
                return ValidationResult.failure("invalid-center-step", i, center,
                        "previous=" + previous + " horizontalStep=" + step);
            }
        }
        return null;
    }

    /** 先按跨度顺序定位端点，再按站号报首个洞内路口冲突。保护缺口掩码也供后续坡差检查使用。 */
    private static ValidationResult checkSpans(RoadData road, Map<Long, Integer> exact,
                                                Map<Long, Integer> horizontal, boolean[] protectedGap) {
        int count = protectedGap.length;
        boolean[] bridge = new boolean[count];
        boolean[] crossing = new boolean[count];
        boolean[] tunnel = new boolean[count];
        boolean[] tunnelJunction = new boolean[count];
        Set<StationSpanKey> spanKeys = new HashSet<>();
        for (RoadSpan span : road.spans()) {
            if (span.start() == null || span.end() == null || span.type() == null) {
                return ValidationResult.failure("invalid-span", -1, span.start(), "missing span endpoint or type");
            }
            Integer start = lookupSpanIndex(exact, horizontal, span.start());
            Integer end = lookupSpanIndex(exact, horizontal, span.end());
            if (start == null || end == null
                    || (start.equals(end)
                    && span.type() != SpanType.PROTECTED_GAP
                    && span.type() != SpanType.JUNCTION_ANCHOR
                    && span.type() != SpanType.TUNNEL
                    && !isSingleStationCrossing(span))) {
                return ValidationResult.failure("invalid-span-endpoint", -1, span.start(),
                        "type=" + span.type() + " startIndex=" + start + " endIndex=" + end
                                + " end=" + span.end());
            }
            int from = Math.min(start, end);
            int to = Math.max(start, end);
            // 精修与借道可能贡献同一跨度，按类型和归一后的站号去重。
            if (!spanKeys.add(new StationSpanKey(span.type(), from, to))) continue;
            boolean[] mask = switch (span.type()) {
                case BRIDGE -> bridge;
                case ROAD_CROSSING -> crossing;
                case TUNNEL -> tunnel;
                case TUNNEL_JUNCTION -> tunnelJunction;
                case PROTECTED_GAP -> protectedGap;
                default -> null;
            };
            if (mask != null) java.util.Arrays.fill(mask, from, to + 1, true);
        }
        for (int i = 0; i < count; i++) {
            // 同站隧道优先于地表跨水结构。桥面覆盖短跨时只标记桥面冲突，明细保留全部跨度。
            if (tunnelJunction[i] && !tunnel[i] && (bridge[i] || crossing[i])) {
                return ValidationResult.failure("junction-crossing-overlap", i,
                        road.roadSegmentList().get(i).middlePos(),
                        "bridge=" + bridge[i] + " crossing=" + (crossing[i] && !bridge[i])
                                + " spans=" + describePhysicalSpans(road, exact, horizontal, i));
            }
        }
        return null;
    }

    /** 先报告首处硬断层。全路没有硬断层时，才报告两格台阶首次超过容许次数的位置。 */
    private static ValidationResult validateHeightSteps(RoadData road, boolean[] protectedGap) {
        var segments = road.roadSegmentList();
        var targetY = road.targetY();
        int heightStepExceptions = 0;
        int firstExcessStep = -1;
        for (int i = 1; i < segments.size(); i++) {
            long heightStep = Math.abs((long) targetY.get(i) - targetY.get(i - 1));
            if (heightStep > RoadConstants.MAX_HEIGHT_STEP && !protectedGap[i] && !protectedGap[i - 1]) {
                if (heightStep > RoadConstants.MAX_HEIGHT_STEP + 1) {
                    return heightStepFailure("height-step-over-hard-limit", segments, targetY, i, heightStep);
                }
                if (++heightStepExceptions == RoadConstants.MAX_HEIGHT_STEP_EXCEPTIONS + 1) firstExcessStep = i;
            }
        }
        if (firstExcessStep > 0) {
            return heightStepFailure("invalid-height-step", segments, targetY, firstExcessStep,
                    Math.abs((long) targetY.get(firstExcessStep) - targetY.get(firstExcessStep - 1)));
        }
        return ValidationResult.success();
    }

    /** 给逐格定稿的普通路坡面预留半砖平台。物理跨度、路口和数据中固定的两端继续保高。 */
    static RoadData softenOrdinaryGrade(RoadData road, int risePerTwo) {
        if (risePerTwo != 1) return road;
        var original = road.targetY();
        boolean needsRepair = false;
        for (int i = 2; i < original.size(); i++) {
            if (Math.abs((long) original.get(i) - original.get(i - 2)) > risePerTwo) {
                needsRepair = true;
                break;
            }
        }
        if (!needsRepair) return road;

        var segments = road.roadSegmentList();
        boolean[] fixed = new boolean[segments.size()];
        var exact = new HashMap<Long, Integer>();
        var horizontal = new HashMap<Long, Integer>();
        for (int i = 0; i < segments.size(); i++) {
            BlockPos center = segments.get(i).middlePos();
            exact.putIfAbsent(positionKey(center), i);
            horizontal.put(CoordKeys.blockXz(center), i);
            // 整格接坡是终验输入，后处理只为普通坡补半格平台。
            fixed[i] = segments.get(i).steepGrade();
        }
        for (var span : road.spans()) {
            Integer first = lookupSpanIndex(exact, horizontal, span.start());
            Integer last = lookupSpanIndex(exact, horizontal, span.end());
            if (first == null || last == null) return road;
            // 洞口和桥端附近的逐列铺装会读两站以外的剖面，给现有接缝保留两站缓冲。
            java.util.Arrays.fill(fixed, Math.max(0, Math.min(first, last) - 2),
                    Math.min(fixed.length, Math.max(first, last) + 3), true);
        }

        var adjusted = new ArrayList<>(original);
        for (int from = 0; from < segments.size(); ) {
            if (fixed[from]) { from++; continue; }
            int to = from;
            while (to + 1 < segments.size() && !fixed[to + 1]
                    && isUnitStationLink(segments.get(to), segments.get(to + 1))) to++;
            if (to - from >= 2) softenGradeRun(original, adjusted, from, to, risePerTwo);
            from = to + 1;
        }
        if (adjusted.equals(original)) return road;
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                segments, road.spans(), adjusted, road.ownerA2dKey(), road.ownerB2dKey());
    }

    private static boolean isUnitStationLink(RoadSegmentPlacement a, RoadSegmentPlacement b) {
        var first = a.middlePos();
        var next = b.middlePos();
        return Math.max(Math.abs(first.getX() - next.getX()), Math.abs(first.getZ() - next.getZ())) == 1;
    }

    private static void softenGradeRun(List<Integer> original, List<Integer> adjusted, int from, int to, int risePerTwo) {
        for (int i = from + 2; i <= to; i++) {
            if (Math.abs((long) original.get(i) - original.get(i - 2)) <= risePerTwo) continue;
            // 保留接入较稀疏站序或物理跨度的两端，把中间的升高最多挪动一格。
            int[] preferred = new int[to - from + 1];
            int[] lower = new int[preferred.length], upper = new int[preferred.length];
            for (int j = 0; j < preferred.length; j++) {
                int y = original.get(from + j);
                int freedom = j == 0 || j + 1 == preferred.length ? 0 : 1;
                preferred[j] = y;
                lower[j] = y - freedom;
                upper[j] = y + freedom;
            }
            ProfileFeasibility.project(preferred, lower, upper, RoadConstants.MAX_HEIGHT_STEP, risePerTwo)
                    .ifPresent(result -> {
                        for (int j = 0; j < result.length; j++) adjusted.set(from + j, result[j]);
                    });
            return;
        }
    }

    private static ValidationResult heightStepFailure(String reason, List<RoadSegmentPlacement> segments,
            List<Integer> targetY, int index, long heightStep) {
        return ValidationResult.failure(reason, index, segments.get(index).middlePos(),
                "previous=" + segments.get(index - 1).middlePos() + " previousTargetY=" + targetY.get(index - 1)
                        + " targetY=" + targetY.get(index) + " heightStep=" + heightStep);
    }

    /** 无地形输入时只修复固定端点与跨度之间的几何坡差，施工条件由持有世界的入口复验。 */
    public static RoadData repairFinalHeightSteps(RoadData road) {
        return repairFinalHeightSteps(road, null, null);
    }

    /** 复用施工预检的精确地形与挖填硬限，计时覆盖采样、修坡和几何验收。 */
    public static RoadData repairFinalHeightSteps(RoadData road, ServerLevel level, TerrainSamplingCache cache) {
        long startedAt = System.nanoTime();
        try {
            if (level == null || cache == null || !isRepairableHeightStep(validateFinalRoad(road))) {
                return FinalRoadHeightRepair.repair(road, null);
            }
            var sampler = cache.getAccurateSampler(level);
            var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
            var samples = sampler.samplePositions(centers);
            return FinalRoadHeightRepair.repair(road, position -> sampler.surfaceHeight(samples.get(
                    AccurateHeightSample.key(position.getX(), position.getZ()))));
        } finally {
            net.shiroha233.roadweaver.generation.DetailedRoadGenerationStats
                    .recordHeightStepRepair(System.nanoTime() - startedAt);
        }
    }

    public record ValidationResult(boolean valid,
                                   String reason,
                                   int index,
                                   BlockPos position,
                                   String detail) {
        private static ValidationResult success() {
            return new ValidationResult(true, "ok", -1, null, "");
        }

        private static ValidationResult failure(String reason,
                                                int index,
                                                BlockPos position,
                                                String detail) {
            return new ValidationResult(false, reason, index, position, detail);
        }
    }

    /** 旧数据缺目标高度时允许补齐；新路或替换路仍必须通过完整终态校验。 */
    public static RoadData normalizeLegacyRoad(RoadData road) {
        if (road == null || road.roadSegmentList() == null || road.roadSegmentList().size() < RoadConstants.MIN_ROAD_STATIONS) return null;
        List<RoadSegmentPlacement> segments = road.roadSegmentList();
        var centers = new RoadSpanStationIndex();
        for (int index = 0; index < segments.size(); index++) {
            var segment = segments.get(index);
            if (segment == null || segment.middlePos() == null
                    || segment.positions() == null || segment.positions().isEmpty()) return null;
            centers.add(segment.middlePos(), index);
        }

        List<Integer> normalizedY = new ArrayList<>(segments.size());
        List<Integer> sourceY = road.targetY();
        for (int i = 0; i < segments.size(); i++) {
            Integer height = sourceY != null && i < sourceY.size() ? sourceY.get(i) : null;
            normalizedY.add(height != null ? height : segments.get(i).middlePos().getY());
        }

        List<RoadSpan> normalizedSpans = new ArrayList<>();
        Set<StationSpanKey> spanKeys = new HashSet<>();
        if (road.spans() != null) {
            for (RoadSpan span : road.spans()) {
                if (span == null || span.type() == null) continue;
                var start = centers.find(span.start());
                var end = centers.find(span.end());
                if (start == null || end == null) continue;
                if (span.start().equals(span.end())
                        && span.type() != net.shiroha233.roadweaver.core.model.SpanType.PROTECTED_GAP
                        && span.type() != net.shiroha233.roadweaver.core.model.SpanType.JUNCTION_ANCHOR
                        && span.type() != net.shiroha233.roadweaver.core.model.SpanType.TUNNEL
                        && !isSingleStationCrossing(span)) continue;
                // 同一段可能以相反方向写入两次。按恢复出的站号去重，保留同投影的另一层。
                var key = new StationSpanKey(span.type(), Math.min(start, end), Math.max(start, end));
                if (spanKeys.add(key)) normalizedSpans.add(span);
            }
        }
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                segments, normalizedSpans, normalizedY, road.ownerA2dKey(), road.ownerB2dKey());
    }

    private record StationSpanKey(SpanType type, int first, int last) {}

    private static boolean isSingleStationCrossing(RoadSpan span) {
        // 隧道裁去重叠站后，剩下的一站仍可能要按短跨铺设。端点必须指向同一坐标，
        // 以免把仅因 XZ 回查而重合的两个端点误放行。旧档归一也保留这项施工信息。
        return switch (span.type()) {
            case ROAD_CROSSING -> span.start().equals(span.end());
            default -> false;
        };
    }

    /** 含高度的站点键，(x,z,y) 三元组位打包。 */
    private static long positionKey(BlockPos pos) {
        return ((long) (pos.getX() & 0x3FFFFFFL) << 38)
                | ((long) (pos.getZ() & 0x3FFFFFFL) << 12)
                | (pos.getY() & 0xFFFL);
    }

    /**
     * 列出覆盖该站的物理 span（含 type 与 from..to 站号），只用于失败 detail。
     *
     * <p>三个布尔只能说明"有两个物理 span 同时为真"，看不出是哪两个、各自覆盖
     * 哪些站，也无法判断是桥/隧道重叠还是 junction 与桥重叠。这里按与主循环
     * 完全相同的端点定位（{@link #lookupSpanIndex}）重放一遍 span 列表，
     * 只读、不参与任何判定。</p>
     */
    private static String describePhysicalSpans(RoadData road,
                                                Map<Long, Integer> positionIndices,
                                                Map<Long, Integer> xzIndices,
                                                int station) {
        if (road.spans() == null) return "[]";
        List<String> parts = new ArrayList<>();
        for (RoadSpan span : road.spans()) {
            if (span == null || span.type() == null
                    || span.start() == null || span.end() == null) continue;
            if (span.type() != net.shiroha233.roadweaver.core.model.SpanType.BRIDGE
                    && span.type() != net.shiroha233.roadweaver.core.model.SpanType.ROAD_CROSSING
                    && span.type() != net.shiroha233.roadweaver.core.model.SpanType.TUNNEL
                    && span.type() != net.shiroha233.roadweaver.core.model.SpanType.TUNNEL_JUNCTION) {
                continue;
            }
            Integer start = lookupSpanIndex(positionIndices, xzIndices, span.start());
            Integer end = lookupSpanIndex(positionIndices, xzIndices, span.end());
            if (start == null || end == null) continue;
            int from = Math.min(start, end);
            int to = Math.max(start, end);
            if (station < from || station > to) continue;
            parts.add(span.type() + " " + from + ".." + to);
        }
        return "[" + String.join(", ", parts) + "]";
    }

    /**
     * span 端点定位优先按 (x,z,y) 精确匹配，匹配不到才退回 xz。
     *
     * <p>同一个 xz 上可能存在两站（垂直落差、网络复用两端），只用 xz 定位会把
     * span 的两端映到同一个索引，被 {@code invalid-span-endpoint} 误判成
     * "单站物理 span"（真机 20260909 19.53 存档 {@code (-1104,304)->(-813,716)}
     * 的 ROAD_CROSSING：两端同 xz、y 差 2，整条路因此被丢）。</p>
     */
    private static Integer lookupSpanIndex(Map<Long, Integer> positionIndices,
                                           Map<Long, Integer> xzIndices,
                                           BlockPos pos) {
        if (pos == null) return null;
        Integer exact = positionIndices.get(positionKey(pos));
        return exact != null ? exact : xzIndices.get(CoordKeys.blockXz(pos));
    }
}
