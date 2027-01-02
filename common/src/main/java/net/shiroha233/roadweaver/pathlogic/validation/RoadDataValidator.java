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

import java.util.HashSet;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import net.shiroha233.roadweaver.util.WeakIdentityCache;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileFeasibility;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileSolverMode;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadHeightInterpolator;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.construction.BuildFrame;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeRangeCalculator;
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
    private static final WeakIdentityCache<RoadData, FullFootprint> FOOTPRINTS = new WeakIdentityCache<>(512);

    /** 只保存冻结道路的纯几何结果。路幅、站高、停铺与跨度变化均由新道路实例承接。 */
    private record FootprintSettings(SegmentPaver.PavementMode mode, BridgeRangeCalculator.Settings bridges,
                                     int ramp, int roadClear, int tunnelClear) {
        static FootprintSettings current(SegmentPaver.PavementMode mode) {
            var config = ConfigService.routeSettings();
            return new FootprintSettings(mode, BridgeRangeCalculator.Settings.from(config),
                    config.bridgeRampSegments(), config.roadClearHeight(), config.tunnelClearHeight());
        }
    }
    private record FullFootprint(FootprintSettings settings, FootprintClash clash) {}

    static ConstructionSpanMasks.Masks validationMasks(List<BlockPos> centers, List<RoadSpan> spans) {
        return ConstructionSpanMasks.forSpans(centers, spans, ConfigService.routeSettings().bridgeRampSegments());
    }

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
        var bridge = validateBridgeLimit(road);
        if (!bridge.valid()) return bridge;
        var clash = findFootprintClash(road, List.of(), i -> false);
        return clash == null ? data : ValidationResult.failure("full-width-clearance-conflict", clash.later(),
                clash.column(), "stations=" + clash.earlier() + "/" + clash.later()
                        + " profileY=" + road.targetY().get(clash.earlier()) + "/" + road.targetY().get(clash.later())
                        + (clash.pavementConflict() == null ? "" : " pavementConflict=" + clash.pavementConflict()));
    }

    /** 候选改线与定稿共用施工计划中的实际限长，含相邻桥段合并。 */
    public static ValidationResult validateBridgeLimit(RoadData road) {
        // 限长随本次施工配置变化，不能缓存到只按道路实例复用的数据校验结果中。
        var settings = ConfigService.routeSettings();
        if (settings.bridgeMaxLengthBlocks() > 0 && road.spans().stream().anyMatch(s -> s.type() == SpanType.BRIDGE)) {
            var frame = BuildFrame.of(RoadFingerprint.compute(road), road.roadSegmentList(), road.spans(), settings);
            int skipped = frame.firstSkippedStation();
            if (skipped >= 0) {
                return ValidationResult.failure("bridge-over-length-limit", skipped,
                        road.roadSegmentList().get(skipped).middlePos(), "maxLength=" + settings.bridgeMaxLengthBlocks());
            }
        }
        return ValidationResult.success();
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
        if (!before.isEmpty()) return scanFootprint(candidate, before, heightChanged, pavementMode, null);
        var settings = FootprintSettings.current(pavementMode);
        var previous = FOOTPRINTS.get(candidate);
        if (previous != null && previous.settings().equals(settings)) return previous.clash();
        var clash = scanFootprint(candidate, before, heightChanged, pavementMode, null);
        if (settings.equals(FootprintSettings.current(pavementMode))) {
            FOOTPRINTS.put(candidate, new FullFootprint(settings, clash));
        }
        return clash;
    }

    /** 折返路的一站可能同时和对侧数站相撞。整幅只扫一次，比较两侧实际相撞的站数。 */
    public static BitSet footprintGapStations(RoadData road, SegmentPaver.PavementMode mode, BitSet eligible) {
        return footprintGapStations(road, mode, eligible, null);
    }

    /** 已有冲突见证时同时标出短折返及两端的插值邻站，供原路幅最后一次联合调坡。 */
    public static BitSet footprintGapStations(RoadData road, SegmentPaver.PavementMode mode, BitSet eligible,
            BitSet turns) {
        return footprintGapStations(road, mode, eligible, turns, null);
    }

    static BitSet footprintGapStations(RoadData road, SegmentPaver.PavementMode mode, BitSet eligible,
            BitSet turns, Consumer<FootprintClash> shortTurn) {
        var earlier = new BitSet();
        var later = new BitSet();
        scanFootprint(road, List.of(), i -> false, mode, clash -> {
            int first = clash.earlier(), last = clash.later();
            // 终验接平只可重新停铺原来就是缺口的站，不能把缺口挪到已通的另一侧。
            boolean mayStopFirst = eligible == null || eligible.get(first);
            boolean mayStopLast = eligible == null || eligible.get(last);
            if (!mayStopFirst && !mayStopLast) return;
            if (last - first <= 2 * (road.width() + 4)) {
                if (turns != null) turns.set(Math.max(0, first - 2), Math.min(road.targetY().size(), last + 3));
                if (shortTurn != null) shortTurn.accept(clash);
            }
            earlier.set(mayStopFirst ? first : last);
            later.set(mayStopLast ? last : first);
        });
        return earlier.cardinality() < later.cardinality() ? earlier : later;
    }

    /** 同列的两个台阶只差一格就能错开时，把其中一级挪到弯外。复验前不改原断面和原停铺站。 */
    static RoadData shiftTurnSteps(RoadData road, List<FootprintClash> turns) {
        var heights = new ArrayList<>(road.targetY());
        var masks = ConstructionSpanMasks.of(road, ConfigService.routeSettings().bridgeRampSegments());
        if (masks.unmatchedCount() != 0) return road;
        for (var turn : turns) {
            int a = turn.earlier(), b = turn.later();
            if (Math.abs((long) heights.get(a) - heights.get(b)) != 2) continue;
            int high = heights.get(a) > heights.get(b) ? a : b;
            int low = high == a ? b : a;
            // 洞内优先推迟上坡，保留原覆土。桥头、洞口、保护、借道和接驳均沿用原高程。
            if (!shiftStep(road, masks, heights, high, -1)) shiftStep(road, masks, heights, low, 1);
        }
        if (heights.equals(road.targetY())) return road;
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                road.roadSegmentList(), road.spans(), heights, road.ownerA2dKey(), road.ownerB2dKey());
    }

    private static boolean shiftStep(RoadData road, ConstructionSpanMasks.Masks masks,
            List<Integer> heights, int station, int delta) {
        if (station < 2 || station + 2 >= heights.size() || !heights.get(station).equals(road.targetY().get(station))) {
            return false;
        }
        boolean tunnel = masks.tunnelAt(station);
        if (tunnel && (delta > 0 || station < 3 || station + 3 >= heights.size()
                || !masks.tunnelAt(station - 3) || !masks.tunnelAt(station + 3))) return false;
        int y = heights.get(station) + delta;
        if (heights.get(station - 1) != y && heights.get(station + 1) != y) return false;
        for (int i = station - 2; i <= station + 2; i++) {
            if (masks.tunnelAt(i) != tunnel || masks.protectedGapAt(i) || masks.preserveGradeAt(i)
                    || masks.networkReuseAt(i) || masks.junctionAt(i) || road.roadSegmentList().get(i).openTunnelSide() != 0
                    || Math.abs((long) heights.get(i) - y) > 1) return false;
        }
        heights.set(station, y);
        return true;
    }

    private static FootprintClash scanFootprint(RoadData candidate, List<RoadSegmentPlacement> before,
            java.util.function.IntPredicate heightChanged, SegmentPaver.PavementMode pavementMode,
            Consumer<FootprintClash> collect) {
        var centers = candidate.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] profile = candidate.targetY().stream().mapToInt(Integer::intValue).toArray();
        // 坡道范围只影响桥头保高位，隧道和保护缺口可与铺面净空共用同一份索引。
        var masks = ConstructionSpanMasks.of(candidate, ConfigService.routeSettings().bridgeRampSegments());
        boolean[] tunnel = masks.tunnel();
        for (var span : candidate.spans()) {
            if (span.type() != SpanType.TUNNEL_JUNCTION) continue;
            int first = PlannedSectionBuilder.indexOf(centers, span.start());
            int last = PlannedSectionBuilder.indexOf(centers, span.end());
            if (first >= 0 && last >= 0) java.util.Arrays.fill(tunnel, Math.min(first, last), Math.max(first, last) + 1, true);
        }
        var columns = new FootprintColumns(candidate.roadSegmentList(), centers, profile, tunnel, before, heightChanged);
        if (columns.empty()) return null;
        var pavement = new PavementClearance(candidate, centers, profile, pavementMode, tunnel, masks);
        var visits = new Long2ObjectOpenHashMap<IntArrayList>(columns.expectedColumns());
        var distance = new double[centers.size()];
        for (int i = 1; i < centers.size(); i++) {
            distance[i] = distance[i - 1] + PathMetricsOps.horizontalDistance(centers.get(i - 1), centers.get(i));
        }
        // 保留每次经过的站序，最高和最低不能区分正常接坡与真正折返。
        for (int i = 0; i < candidate.roadSegmentList().size(); i++) {
            if (masks.protectedGapAt(i)) continue;
            for (var column : columns.at(i)) {
                long key = CoordKeys.blockXz(column);
                if (!columns.includes(key)) continue;
                int y = tunnel[i] ? RoadHeightInterpolator.getInterpolatedYNear(
                        column.getX(), column.getZ(), centers, profile, i, 2) : profile[i];
                var stations = visits.computeIfAbsent(key, ignored -> new IntArrayList(2));
                for (int j = 0; j < stations.size(); j++) {
                    int earlier = stations.getInt(j);
                    int oldY = tunnel[earlier] ? RoadHeightInterpolator.getInterpolatedYNear(
                            column.getX(), column.getZ(), centers, profile, earlier, 2) : profile[earlier];
                    long separation = Math.abs((long) y - oldY);
                    // 只要下层是洞身且竖向间距足以留出洞顶保护层，就可让上层地表路或高架桥经过。
                    boolean stackedTunnel = clearsLowerTunnel(oldY, tunnel[earlier], y, tunnel[i]);
                    int sectionWidth = tunnel[i] || tunnel[earlier] ? candidate.width() + 4 : candidate.width();
                    if (separation >= 2 && !stackedTunnel
                            && !sharesApproach(centers, distance, column, earlier, i, sectionWidth)) {
                        var clash = new FootprintClash(column, earlier, i);
                        if (collect == null) return clash;
                        collect.accept(clash);
                        continue;
                    }
                    // 连续的中心坡不代表宽路面能同时存在，高处铺面也不能落进低站必需净空。
                    var conflict = pavement.conflict(column, earlier, i);
                    if (conflict != null) {
                        var clash = new FootprintClash(column, earlier, i, conflict);
                        if (collect == null) return clash;
                        collect.accept(clash);
                    }
                }
                stations.add(i);
            }
        }
        return null;
    }

    /** 折返时先经过的站也可能在上层。局搜与定稿均按当前共列的实际铺面高度决定下层。 */
    public static boolean clearsLowerTunnel(int firstY, boolean firstTunnel, int secondY, boolean secondTunnel) {
        return (firstY < secondY ? firstTunnel : secondTunnel)
                && Math.abs((long) firstY - secondY) >= RoadTunnelBuilder.roofOffset() + 4;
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
        private final BuildFrame.Frames frame;
        private final List<Long2ObjectOpenHashMap<List<SegmentPaver.PavementCell>>> byStation;

        PavementClearance(RoadData road, List<BlockPos> centers, int[] profile, SegmentPaver.PavementMode mode,
                          boolean[] tunnel, ConstructionSpanMasks.Masks masks) {
            this.road = road;
            this.centers = centers;
            this.profile = profile;
            this.mode = mode;
            this.tunnel = tunnel;
            var config = ConfigService.routeSettings();
            this.masks = masks;
            roadTop = AboveColumnClearer.clearExtent(false, config.roadClearHeight()).topDy();
            tunnelTop = AboveColumnClearer.clearExtent(true, config.tunnelClearHeight()).topDy();
            frame = BuildFrame.of(RoadFingerprint.compute(road), road.roadSegmentList(), road.spans(), config);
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
            if (frame.bridgeOrSkipped(station)) return List.of();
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
        var indices = road.spans().isEmpty() ? null : new RoadSpanStationIndex();
        var stationFailure = indexStations(road, indices);
        if (stationFailure != null) return stationFailure;

        boolean[] protectedGap = new boolean[count];
        if (indices != null) {
            var spanFailure = checkSpans(road, indices, protectedGap);
            if (spanFailure != null) return spanFailure;
        }
        return validateHeightSteps(road, protectedGap);
    }

    /** 逐站核对相邻步长，有跨度时同步建立与施工一致的分层索引。 */
    private static ValidationResult indexStations(RoadData road, RoadSpanStationIndex indices) {
        var segments = road.roadSegmentList();
        var targetY = road.targetY();
        for (int i = 0; i < segments.size(); i++) {
            RoadSegmentPlacement segment = segments.get(i);
            BlockPos center = segment.middlePos();
            if (center == null || segment.positions() == null || segment.positions().isEmpty()) {
                return ValidationResult.failure("invalid-station", i, center,
                        "missing center, footprint, or target height");
            }
            if (indices != null) indices.add(center, i);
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
    private static ValidationResult checkSpans(RoadData road, RoadSpanStationIndex indices, boolean[] protectedGap) {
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
            Integer start = indices.find(span.start());
            Integer end = indices.find(span.end());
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
                                + " spans=" + describePhysicalSpans(road, indices, i));
            }
        }
        return null;
    }

    /** 保留有限的两格跳变额度，超过额度后再交给末次接坡或局部缺口处理。 */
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
                if (firstExcessStep < 0
                        && ++heightStepExceptions > RoadConstants.MAX_HEIGHT_STEP_EXCEPTIONS) firstExcessStep = i;
            }
        }
        if (firstExcessStep > 0) {
            return heightStepFailure("invalid-height-step", segments, targetY, firstExcessStep,
                    Math.abs((long) targetY.get(firstExcessStep) - targetY.get(firstExcessStep - 1)));
        }
        return ValidationResult.success();
    }

    /** 给逐格定稿坡面预留半砖平台，洞内先尝试普通坡限，洞口和显式锚点继续保高。 */
    static RoadData softenOrdinaryGrade(RoadData road, int risePerTwo) {
        if (risePerTwo != 1) return road;
        var original = road.targetY();
        var segments = road.roadSegmentList();
        var masks = ConstructionSpanMasks.of(road, 0);
        boolean needsRepair = false;
        for (int i = 0; i < original.size(); i++) {
            if (masks.tunnelAt(i) && segments.get(i).steepGrade()
                    || i >= 2 && Math.abs((long) original.get(i) - original.get(i - 2)) > risePerTwo) {
                needsRepair = true;
                break;
            }
        }
        if (!needsRepair) return road;

        boolean[] fixed = new boolean[segments.size()];
        var indices = new RoadSpanStationIndex();
        for (int i = 0; i < segments.size(); i++) {
            indices.add(segments.get(i).middlePos(), i);
            // 隧道内已有整格许可也先比较半格坡，外部高山接坡仍按原许可验收。
            fixed[i] = segments.get(i).steepGrade() && !masks.tunnelAt(i);
        }
        for (var span : road.spans()) {
            Integer first = indices.find(span.start());
            Integer last = indices.find(span.end());
            if (first == null || last == null) return road;
            int from = Math.min(first, last), to = Math.max(first, last);
            // 洞口和桥端的逐列铺装读取邻站。洞身可在独立复验下调坡，显式接驳仍锁定全段。
            java.util.Arrays.fill(fixed, Math.max(0, from - 2),
                    Math.min(fixed.length, (span.type() == SpanType.TUNNEL ? from : to) + 3), true);
            if (span.type() == SpanType.TUNNEL) {
                java.util.Arrays.fill(fixed, Math.max(0, to - 2), Math.min(fixed.length, to + 3), true);
            }
        }

        var adjusted = new ArrayList<>(original);
        var softenedSegments = new ArrayList<>(segments);
        for (int from = 0; from < segments.size(); ) {
            if (fixed[from]) { from++; continue; }
            int to = from;
            while (to + 1 < segments.size() && !fixed[to + 1]
                    && isUnitStationLink(segments.get(to), segments.get(to + 1))) to++;
            if (to - from >= 2 && softenGradeRun(original, adjusted, from, to, risePerTwo, masks)) {
                for (int i = from; i <= to; i++) {
                    var segment = segments.get(i);
                    if (masks.tunnelAt(i) && segment.steepGrade()) {
                        softenedSegments.set(i, new RoadSegmentPlacement(segment.middlePos(), segment.positions(),
                                false, segment.openTunnelSide()));
                    }
                }
            }
            from = to + 1;
        }
        if (adjusted.equals(original) && softenedSegments.equals(segments)) return road;
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                softenedSegments, road.spans(), adjusted, road.ownerA2dKey(), road.ownerB2dKey());
    }

    private static boolean isUnitStationLink(RoadSegmentPlacement a, RoadSegmentPlacement b) {
        var first = a.middlePos();
        var next = b.middlePos();
        return Math.max(Math.abs(first.getX() - next.getX()), Math.abs(first.getZ() - next.getZ())) == 1;
    }

    private static boolean softenGradeRun(List<Integer> original, List<Integer> adjusted, int from, int to, int risePerTwo,
                                         ConstructionSpanMasks.Masks masks) {
        // 四站连续整格坡需要把中点挪动两格才有半砖平台，洞内新增体积仍须通过正式终验。
        // 隔站坡限也连接窗口外两站，沿用已调整的邻段高度，避免在接缝清掉仍需要的整格许可。
        int first = Math.max(0, from - 2), last = Math.min(original.size() - 1, to + 2);
        int[] preferred = new int[last - first + 1];
        int[] lower = new int[preferred.length], upper = new int[preferred.length];
        for (int j = 0; j < preferred.length; j++) {
            int station = first + j;
            int y = adjusted.get(station);
            int freedom = station <= from || station >= to ? 0 : masks.tunnelAt(station) ? 2 : 1;
            preferred[j] = y;
            lower[j] = y - freedom;
            upper[j] = y + freedom;
        }
        var result = ProfileFeasibility.project(preferred, lower, upper, RoadConstants.MAX_HEIGHT_STEP, risePerTwo);
        result.ifPresent(profile -> {
            for (int j = 0; j < profile.length; j++) adjusted.set(first + j, profile[j]);
        });
        return result.isPresent();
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
            return FinalRoadHeightRepair.repair(road, position -> {
                var sample = samples.get(AccurateHeightSample.key(position.getX(), position.getZ()));
                // 缺样时保留当前站高，交由后续施工采样补采，不在工具里抛空指针。
                return sample == null ? position.getY() : sampler.surfaceHeight(sample);
            });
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
        var centers = road.spans().isEmpty() ? null : new RoadSpanStationIndex();
        for (int index = 0; index < segments.size(); index++) {
            var segment = segments.get(index);
            if (segment == null || segment.middlePos() == null
                    || segment.positions() == null || segment.positions().isEmpty()) return null;
            if (centers != null) centers.add(segment.middlePos(), index);
        }

        List<Integer> normalizedY = road.targetY();
        if (normalizedY.size() != segments.size()) {
            normalizedY = new ArrayList<>(normalizedY.subList(0, Math.min(normalizedY.size(), segments.size())));
            for (int i = normalizedY.size(); i < segments.size(); i++) normalizedY.add(segments.get(i).middlePos().getY());
        }

        List<RoadSpan> normalizedSpans = new ArrayList<>();
        if (centers != null) {
            Set<StationSpanKey> spanKeys = new HashSet<>();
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
                String reason = span.type() == SpanType.PROTECTED_GAP
                        ? span.reason() : "";
                var key = new StationSpanKey(span.type(), Math.min(start, end), Math.max(start, end), reason);
                if (spanKeys.add(key)) normalizedSpans.add(span);
            }
        }
        if (normalizedY == road.targetY() && normalizedSpans.size() == road.spans().size()) return road;
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                segments, normalizedSpans, normalizedY, road.ownerA2dKey(), road.ownerB2dKey());
    }

    private record StationSpanKey(SpanType type, int first, int last, String reason) {
        private StationSpanKey(SpanType type, int first, int last) {
            this(type, first, last, "");
        }
    }

    private static boolean isSingleStationCrossing(RoadSpan span) {
        // 隧道裁去重叠站后，剩下的一站仍可能要按短跨铺设。端点必须指向同一坐标，
        // 以免把仅因 XZ 回查而重合的两个端点误放行。旧档归一也保留这项施工信息。
        return switch (span.type()) {
            case ROAD_CROSSING -> span.start().equals(span.end());
            default -> false;
        };
    }

    /** 按终验索引列出失败站涉及的物理跨度和闭区间，仅用于诊断。 */
    private static String describePhysicalSpans(RoadData road, RoadSpanStationIndex indices, int station) {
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
            Integer start = indices.find(span.start());
            Integer end = indices.find(span.end());
            if (start == null || end == null) continue;
            int from = Math.min(start, end);
            int to = Math.max(start, end);
            if (station < from || station > to) continue;
            parts.add(span.type() + " " + from + ".." + to);
        }
        return "[" + String.join(", ", parts) + "]";
    }

}
