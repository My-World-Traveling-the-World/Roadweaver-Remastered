/* 文件职责：合并之后、落盘之前的**最后一道结构校验** —— 含高度台阶修复与重复路口归一。
 *
 * 它是「信任边界」：通过之后的数据会被写入存档并影响后续施工，
 * 所以这里的修复宁可保守（拒绝）也不要猜。
 */
package net.shiroha233.roadweaver.pathlogic.validation;

// 日志保留原诊断标记与字段以兼容分析工具；中文主说明使用编译期常量，避免热路径翻译开销。

import net.minecraft.core.BlockPos;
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
    private static final int FINAL_HEIGHT_REPAIR_LOOKBEHIND = 16;
    private static final int FINAL_HEIGHT_REPAIR_LOOKAHEAD = 32;
    private static final int FINAL_HEIGHT_REPAIR_MAX_WINDOW = 128;
    private static final int MAX_PROTECTED_HEIGHT_GAP_DELTA = 3;
    private static final int MAX_GLOBAL_HEIGHT_SMOOTH_PASSES = 4096;
    /** 模型冻结后按实例复用，避免热命中仍扫描整路内容；弱键不延长道路生命周期。 */
    private static final WeakIdentityCache<RoadData, ValidationResult> VALIDATION_RESULTS = new WeakIdentityCache<>(4096);

    private RoadDataValidator() {
    }

    public static boolean isValidFinalRoad(RoadData road) {
        return validateFinalRoad(road).valid();
    }

    /** 默认按旧版道路数据规则发布，显式 DP 模式继续检查完整路幅。 */
    public static ValidationResult validateForPublication(RoadData road) {
        var data = validateFinalRoad(road);
        if (!data.valid() || ProfileSolverMode.fromProperty() == ProfileSolverMode.LEGACY) return data;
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
        var masks = ConstructionSpanMasks.of(candidate, 0);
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
        for (var station : before) oldCenters.add(xzKey(station.middlePos()));
        var newColumns = new LongOpenHashSet();
        for (int i = 0; i < candidate.roadSegmentList().size(); i++) {
            var station = candidate.roadSegmentList().get(i);
            if (heightChanged.test(i) || !oldCenters.contains(xzKey(station.middlePos()))) {
                for (var column : footprints.get(i)) newColumns.add(xzKey(column));
            }
        }
        if (newColumns.isEmpty()) return null;
        var pavement = new PavementClearance(candidate, centers, profile, pavementMode, tunnel);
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
                long key = xzKey(column);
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
                          boolean[] tunnel) {
            this.road = road;
            this.centers = centers;
            this.profile = profile;
            this.mode = mode;
            this.tunnel = tunnel;
            var config = ConfigService.get();
            masks = ConstructionSpanMasks.of(road, config.bridgeRampSegments());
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
                    cells.computeIfAbsent(xzKey(cell.position()), ignored -> new ArrayList<>(2)).add(cell);
                }
                byStation.set(station, cells);
            }
            return cells.getOrDefault(xzKey(column), List.of());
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
        if (road == null || road.roadSegmentList() == null || road.roadSegmentList().size() < 5) {
            return ValidationResult.failure("road-too-short", -1, null,
                    "road or segments are null, or fewer than five stations");
        }
        ValidationResult cached = VALIDATION_RESULTS.get(road);
        if (cached != null) return cached;
        ValidationResult computed = validateFinalRoadUncached(road);
        VALIDATION_RESULTS.put(road, computed);
        return computed;
    }

    private static ValidationResult validateFinalRoadUncached(RoadData road) {
        // 0.8.321：RoadData 的 roadSegmentList 是 List.copyOf（不可变），而下面在遇到
        // "相邻中心恰好相隔 3 格"时要往上一站的 footprint 里补一个合成站点。旧代码直接在
        // 不可变列表上 set → UnsupportedOperationException，整条路直接判失败
        // （真机 20260909 15.21 存档：(-1104,304)->(-813,716) 与 (0,0)->(97,281) 两条
        // 因此 ERROR 失败）。改为在可变副本上操作：校验语义不变，调用方的 road 依旧不被修改。
        List<RoadSegmentPlacement> segments = new ArrayList<>(road.roadSegmentList());
        List<Integer> targetY = road.targetY();
        if (targetY == null || targetY.size() != segments.size()) {
            return ValidationResult.failure("target-height-size", -1, null,
                    "segments=" + segments.size() + " targetY="
                            + (targetY == null ? "null" : targetY.size()));
        }

        // A final-height smoothing pass inserts ordinary stations between two
        // centers that drifted to three blocks apart. Keep those synthetic
        // stations in the footprint list so they still render as road rather
        // than an unclassified three-block center jump.
        for (int i = 1; i < segments.size(); i++) {
            BlockPos previous = segments.get(i - 1).middlePos();
            BlockPos current = segments.get(i).middlePos();
            if (previous == null || current == null) continue;
            if (Math.max(Math.abs(current.getX() - previous.getX()),
                    Math.abs(current.getZ() - previous.getZ())) != 3) continue;
            int gapX = current.getX() - previous.getX();
            int gapZ = current.getZ() - previous.getZ();
            int insertedX = previous.getX() + Integer.signum(gapX);
            int insertedZ = previous.getZ() + Integer.signum(gapZ);
            int insertedY = (previous.getY() + current.getY()) / 2;
            BlockPos inserted = new BlockPos(insertedX, insertedY, insertedZ);
            RoadSegmentPlacement previousSegment = segments.get(i - 1);
            List<BlockPos> expanded = previousSegment == null || previousSegment.positions() == null
                    ? new java.util.ArrayList<>()
                    : new java.util.ArrayList<>(previousSegment.positions());
            if (!expanded.contains(inserted)) expanded.add(inserted);
            segments.set(i - 1,
                    new RoadSegmentPlacement(previous, java.util.List.copyOf(expanded), previousSegment.steepGrade(),
                            previousSegment.openTunnelSide()));
        }

        Map<Long, List<Integer>> centerHeights = new HashMap<>();
        Map<Long, Integer> indices = new HashMap<>();
        Map<Long, Integer> positionIndices = new HashMap<>();
        for (int i = 0; i < segments.size(); i++) {
            RoadSegmentPlacement segment = segments.get(i);
            if (segment == null || segment.middlePos() == null
                    || segment.positions() == null || segment.positions().isEmpty()
                    || targetY.get(i) == null) {
                return ValidationResult.failure("invalid-station", i,
                        segment == null ? null : segment.middlePos(),
                        "missing center, footprint, or target height");
            }
            BlockPos center = segment.middlePos();
            long key = xzKey(center);
            List<Integer> existingHeights = centerHeights.computeIfAbsent(key, ignored -> new java.util.ArrayList<>());
            for (int existingY : existingHeights) {
                if (Math.abs(existingY - targetY.get(i)) <= 1) {
                    // Network reuse can intentionally place two approaches at
                    // one X/Z station. normalizeDuplicateJunctions() records
                    // the explicit junction metadata before persistence.
                    break;
                }
            }
            existingHeights.add(targetY.get(i));
            indices.put(xzKey(center), i);
            positionIndices.putIfAbsent(positionKey(center), i);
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

        if (road.spans() == null) {
            return ValidationResult.failure("null-spans", -1, null, "span list is null");
        }
        boolean[] bridge = new boolean[segments.size()];
        boolean[] crossing = new boolean[segments.size()];
        boolean[] tunnel = new boolean[segments.size()];
        boolean[] tunnelJunction = new boolean[segments.size()];
        boolean[] protectedGap = new boolean[segments.size()];
        Set<String> spanKeys = new HashSet<>();
        for (RoadSpan span : road.spans()) {
            if (span == null || span.start() == null || span.end() == null || span.type() == null) {
                return ValidationResult.failure("invalid-span", -1,
                        span == null ? null : span.start(), "missing span endpoint or type");
            }
            Integer start = lookupSpanIndex(positionIndices, indices, span.start());
            Integer end = lookupSpanIndex(positionIndices, indices, span.end());
            if (start == null || end == null
                    || (start.equals(end)
                    && span.type() != net.shiroha233.roadweaver.core.model.SpanType.PROTECTED_GAP
                    && span.type() != net.shiroha233.roadweaver.core.model.SpanType.JUNCTION_ANCHOR
                    && !isSingleStationCrossing(span))) {
                return ValidationResult.failure("invalid-span-endpoint", -1, span.start(),
                        "type=" + span.type() + " startIndex=" + start + " endIndex=" + end
                                + " end=" + span.end());
            }
            int from = Math.min(start, end);
            int to = Math.max(start, end);
            String spanKey = span.type() + ":" + from + ":" + to;
            if (!spanKeys.add(spanKey)) {
                // Refinement and network reuse can contribute the same
                // physical span more than once. It is idempotent; do not
                // discard an otherwise usable road for duplicate metadata.
                continue;
            }
            boolean[] physical = switch (span.type()) {
                case BRIDGE -> bridge;
                case ROAD_CROSSING -> crossing;
                case TUNNEL -> tunnel;
                default -> null;
            };
            if (physical != null) {
                for (int i = from; i <= to; i++) physical[i] = true;
            }
            if (span.type() == net.shiroha233.roadweaver.core.model.SpanType.TUNNEL_JUNCTION) {
                for (int i = from; i <= to; i++) tunnelJunction[i] = true;
            }
            if (span.type() == net.shiroha233.roadweaver.core.model.SpanType.PROTECTED_GAP) {
                for (int i = from; i <= to; i++) protectedGap[i] = true;
            }
        }
        for (int i = 0; i < segments.size(); i++) {
            // A bridge is the concrete crossing implementation. A narrow
            // water marker covering the same stations is only descriptive and
            // must not make the bridge look like two physical spans.
            //
            // 0.9.001：tunnel 覆盖的站同样吃掉 bridge / crossing。
            // PathSpanExtractor 在解析重叠物理 span 时早已按「tunnel wins」裁剪
            // （其日志 "resolved physical span overlap: tunnel wins"），校验器必须
            // 认同同一语义；否则每条被裁剪过的路都会在这里被判成
            // overlapping-physical-spans 而整条丢弃。tunnel[i] 为真说明隧道确实
            // 覆盖该站，不是凭空放行；只影响重叠站，非重叠站的判定逐位不变。
            if (tunnel[i]) {
                bridge[i] = false;
                crossing[i] = false;
            }
            if (bridge[i]) crossing[i] = false;
            int physicalCount = (bridge[i] ? 1 : 0) + (crossing[i] ? 1 : 0) + (tunnel[i] ? 1 : 0);
            if (physicalCount > 1) {
                return ValidationResult.failure("overlapping-physical-spans", i,
                        segments.get(i).middlePos(),
                        "bridge=" + bridge[i] + " crossing=" + crossing[i] + " tunnel=" + tunnel[i]
                                + " spans=" + describePhysicalSpans(road, positionIndices, indices, i));
            }
            if (tunnelJunction[i] && (bridge[i] || crossing[i])) {
                return ValidationResult.failure("junction-crossing-overlap", i,
                        segments.get(i).middlePos(),
                        "bridge=" + bridge[i] + " crossing=" + crossing[i]
                                + " spans=" + describePhysicalSpans(road, positionIndices, indices, i));
            }
        }
        int heightStepExceptions = 0;
        int firstExcessStep = -1;
        for (int i = 1; i < segments.size(); i++) {
            long heightStep = Math.abs((long) targetY.get(i) - targetY.get(i - 1));
            if (heightStep > RoadConstants.MAX_HEIGHT_STEP && !protectedGap[i] && !protectedGap[i - 1]) {
                // 两格过渡仍可由中间铺装列接平。更大的断层必须回炉选线，不能用末尾平滑改掉锁高。
                if (heightStep > RoadConstants.MAX_HEIGHT_STEP + 1) {
                    return heightStepFailure("height-step-over-hard-limit", segments, targetY, i, heightStep);
                }
                if (++heightStepExceptions == RoadConstants.MAX_HEIGHT_STEP_EXCEPTIONS + 1) firstExcessStep = i;
            }
        }
        // 先找完整条路的硬断层，再触发短台阶修补，避免普通修坡改写后面的桥隧或锁高。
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
            horizontal.put(xzKey(center), i);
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

    /** 只修路口连接带来的局部坡差，不重新搜索整条路线。
 *
     * Junction and reuse post-processing can join otherwise valid profiles at
     * heights one block too far apart. Repair only that final local profile;
     * this is deliberately not a new route search.
     */
    public static RoadData repairFinalHeightSteps(RoadData road) {
        // 0.9.013：planningRepair 段的另一个子项计时（见 DetailedRoadGenerationStats）。
        long startedAt = System.nanoTime();
        try {
            return repairFinalHeightStepsImpl(road);
        } finally {
            net.shiroha233.roadweaver.generation.DetailedRoadGenerationStats
                    .recordHeightStepRepair(System.nanoTime() - startedAt);
        }
    }

    private static RoadData repairFinalHeightStepsImpl(RoadData road) {
        ValidationResult validation = validateFinalRoad(road);
        if (validation.index() <= 0 || road == null || road.targetY() == null) {
            return road;
        }
        if ("height-step-over-hard-limit".equals(validation.reason())) {
            // 普通路仍可尝试调平，前提是保住两端标高。带跨度的断层须交回规划，不能靠抹平桥隧或加假缺口通过。
            if (!road.spans().isEmpty()) return road;
            RoadData smoothed = smoothAllOrdinaryHeightSteps(road);
            return smoothed.targetY().getFirst().equals(road.targetY().getFirst())
                    && smoothed.targetY().getLast().equals(road.targetY().getLast())
                    && validateFinalRoad(smoothed).valid() ? smoothed : road;
        }
        if (!"invalid-height-step".equals(validation.reason())) return road;

        int last = road.targetY().size() - 1;
        for (int expansion = 0; expansion < 4; expansion++) {
            int lookBehind = Math.min(FINAL_HEIGHT_REPAIR_MAX_WINDOW,
                    FINAL_HEIGHT_REPAIR_LOOKBEHIND + expansion * 24);
            int lookAhead = Math.min(FINAL_HEIGHT_REPAIR_MAX_WINDOW,
                    FINAL_HEIGHT_REPAIR_LOOKAHEAD + expansion * 32);
            int from = Math.max(0, validation.index() - lookBehind);
            int to = Math.min(last, validation.index() + lookAhead);
            List<Integer> heights = new ArrayList<>(road.targetY());

            // Pull the profile forward from the last safe point, then back
            // from the next safe point. The two passes keep the repair local
            // while allowing a long, gradual ramp instead of a hard cut.
            for (int index = Math.max(1, from + 1); index <= to; index++) {
                int previous = heights.get(index - 1);
                int current = heights.get(index);
                if (Math.abs(current - previous) > RoadConstants.MAX_HEIGHT_STEP) {
                    heights.set(index, previous + Integer.signum(current - previous));
                }
            }
            for (int index = Math.min(last - 1, to - 1); index >= from; index--) {
                int current = heights.get(index);
                int next = heights.get(index + 1);
                if (Math.abs(next - current) > RoadConstants.MAX_HEIGHT_STEP) {
                    heights.set(index, next - Integer.signum(next - current));
                }
            }

            RoadData repaired = new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                    road.roadSegmentList(), road.spans(), List.copyOf(heights), road.ownerA2dKey(), road.ownerB2dKey());
            if (validateFinalRoad(repaired).valid()) return repaired;
        }

        // A route may contain several separated two-block transitions. The
        // old bounded window only repaired the first reported transition, so
        // the fourth one could still trip RoadConstants.MAX_HEIGHT_STEP_EXCEPTIONS. Smooth
        // every ordinary edge in repeated forward/backward passes, leaving
        // explicit protected-gap and physical crossing edges untouched.
        RoadData globallySmoothed = smoothAllOrdinaryHeightSteps(road);
        if (globallySmoothed != road && validateFinalRoad(globallySmoothed).valid()) {
            return globallySmoothed;
        }

        // If bounded smoothing cannot produce a valid profile, preserve the
        // route and leave only small offending transitions unpaved. The old
        // implementation marked just the first reported transition; a later
        // fourth (or subsequent) two-block step then invalidated the whole
        // route again. Collect every local <=3-block step in this profile so
        // each one is an explicit construction gap and the valid sections
        // remain usable.
        List<RoadSpan> spans = new ArrayList<>(road.spans() == null ? List.of() : road.spans());
        List<RoadSegmentPlacement> segments = road.roadSegmentList();
        for (int gapIndex = 1; gapIndex < segments.size(); gapIndex++) {
            Integer previous = road.targetY().get(gapIndex - 1);
            Integer current = road.targetY().get(gapIndex);
            if (previous == null || current == null
                    || Math.abs(current - previous) > MAX_PROTECTED_HEIGHT_GAP_DELTA) continue;
            if (Math.abs(current - previous) <= RoadConstants.MAX_HEIGHT_STEP) continue;
            BlockPos gapStart = segments.get(gapIndex - 1).middlePos();
            BlockPos gapEnd = segments.get(gapIndex).middlePos();
            if (gapStart == null || gapEnd == null) continue;
            boolean alreadyMarked = spans.stream().anyMatch(span -> span != null
                    && span.type() == net.shiroha233.roadweaver.core.model.SpanType.PROTECTED_GAP
                    && ((gapStart.equals(span.start()) && gapEnd.equals(span.end()))
                    || (gapStart.equals(span.end()) && gapEnd.equals(span.start()))));
            if (!alreadyMarked) {
                // 两端都输出完整三维坐标，避免遗漏z占位符后把高差和道路身份全部错位。
                LOGGER.warn("【保护缺口内部存在高度突变】 " + "RoadWeaver protected-gap height step idx={}..{} from=({},y={},z={}) to=({},y={},z={}) delta={} owners={} -> {}",
                        gapIndex - 1, gapIndex,
                        gapStart.getX(), previous, gapStart.getZ(),
                        gapEnd.getX(), current, gapEnd.getZ(),
                        Math.abs(current - previous), road.ownerA2dKey(), road.ownerB2dKey());
                spans.add(new RoadSpan(gapStart, gapEnd,
                        net.shiroha233.roadweaver.core.model.SpanType.PROTECTED_GAP));
            }
        }
        RoadData gapped = new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                road.roadSegmentList(), List.copyOf(spans), road.targetY(), road.ownerA2dKey(), road.ownerB2dKey());
        return validateFinalRoad(gapped).valid() ? gapped : road;
    }

    private static RoadData smoothAllOrdinaryHeightSteps(RoadData road) {
        if (road == null || road.roadSegmentList() == null || road.targetY() == null
                || road.targetY().size() != road.roadSegmentList().size()) return road;
        int size = road.targetY().size();
        if (size < 2) return road;
        boolean[] protectedEdges = new boolean[size];
        if (road.spans() != null) {
            Map<Long, Integer> indices = new HashMap<>();
            for (int i = 0; i < size; i++) {
                RoadSegmentPlacement segment = road.roadSegmentList().get(i);
                if (segment != null && segment.middlePos() != null) {
                    indices.putIfAbsent(xzKey(segment.middlePos()), i);
                }
            }
            for (RoadSpan span : road.spans()) {
                if (span == null || span.start() == null || span.end() == null) continue;
                if (span.type() != net.shiroha233.roadweaver.core.model.SpanType.PROTECTED_GAP
                        && span.type() != net.shiroha233.roadweaver.core.model.SpanType.BRIDGE
                        && span.type() != net.shiroha233.roadweaver.core.model.SpanType.ROAD_CROSSING
                        && span.type() != net.shiroha233.roadweaver.core.model.SpanType.TUNNEL
                        && span.type() != net.shiroha233.roadweaver.core.model.SpanType.TUNNEL_JUNCTION
                        && span.type() != net.shiroha233.roadweaver.core.model.SpanType.NETWORK_REUSE) continue;
                Integer start = indices.get(xzKey(span.start()));
                Integer end = indices.get(xzKey(span.end()));
                if (start == null || end == null) continue;
                for (int i = Math.min(start, end); i < Math.max(start, end) && i + 1 < size; i++) {
                    protectedEdges[i + 1] = true;
                }
            }
        }

        List<Integer> heights = new ArrayList<>(road.targetY());
        boolean changed = false;
        for (int pass = 0; pass < MAX_GLOBAL_HEIGHT_SMOOTH_PASSES; pass++) {
            boolean passChanged = false;
            for (int i = 1; i < size; i++) {
                if (protectedEdges[i]) continue;
                int previous = heights.get(i - 1);
                int current = heights.get(i);
                if (Math.abs(current - previous) > RoadConstants.MAX_HEIGHT_STEP) {
                    heights.set(i, previous + Integer.signum(current - previous));
                    passChanged = true;
                }
            }
            for (int i = size - 1; i > 0; i--) {
                if (protectedEdges[i]) continue;
                int current = heights.get(i);
                int next = heights.get(i - 1);
                if (Math.abs(current - next) > RoadConstants.MAX_HEIGHT_STEP) {
                    heights.set(i - 1, current - Integer.signum(current - next));
                    passChanged = true;
                }
            }
            changed |= passChanged;
            if (!passChanged) break;
        }
        if (!changed) return road;
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                road.roadSegmentList(), road.spans(), List.copyOf(heights),
                road.ownerA2dKey(), road.ownerB2dKey());
    }

    /** 共用网络的重复XZ站显式标锚点，使重用与非法重复可区分。 */
    public static RoadData normalizeDuplicateJunctions(RoadData road) {
        if (road == null || road.roadSegmentList() == null || road.targetY() == null
                || road.targetY().size() != road.roadSegmentList().size()) return road;
        Map<Long, Integer> firstByXz = new HashMap<>();
        List<RoadSpan> spans = new ArrayList<>(road.spans() == null ? List.of() : road.spans());
        Set<String> anchors = new HashSet<>();
        for (RoadSpan span : spans) {
            if (span != null && span.type() == net.shiroha233.roadweaver.core.model.SpanType.JUNCTION_ANCHOR
                    && span.start() != null) {
                anchors.add(xzKey(span.start()) + ":" + span.start().getY());
            }
        }
        boolean changed = false;
        for (RoadSegmentPlacement segment : road.roadSegmentList()) {
            BlockPos center = segment == null ? null : segment.middlePos();
            if (center == null) continue;
            long xz = xzKey(center);
            if (firstByXz.putIfAbsent(xz, 1) == null) continue;
            String anchorKey = xz + ":" + center.getY();
            if (anchors.add(anchorKey)) {
                spans.add(new RoadSpan(center, center,
                        net.shiroha233.roadweaver.core.model.SpanType.JUNCTION_ANCHOR));
                changed = true;
            }
        }
        return changed ? new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                road.roadSegmentList(), List.copyOf(spans), road.targetY(), road.ownerA2dKey(), road.ownerB2dKey()) : road;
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

    /** 旧数据缺目标高度时允许补齐；新路或替换路仍必须通过完整终态校验。
 *
     * Accepts structurally usable roads written by older releases and fills
     * the construction profile that predates target_y. New and replacement
     * roads must still pass {@link #isValidFinalRoad(RoadData)}.
     */
    public static RoadData normalizeLegacyRoad(RoadData road) {
        if (road == null || road.roadSegmentList() == null || road.roadSegmentList().size() < 5) return null;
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

    private static long xzKey(BlockPos pos) {
        return ((long) pos.getX() << 32) | (pos.getZ() & 0xffffffffL);
    }

    /** 0.8.327：含高度的站点键，(x,z,y) 三元组位打包。 */
    private static long positionKey(BlockPos pos) {
        return ((long) (pos.getX() & 0x3FFFFFFL) << 38)
                | ((long) (pos.getZ() & 0x3FFFFFFL) << 12)
                | (pos.getY() & 0xFFFL);
    }

    /**
     * 0.9.001：列出覆盖该站的物理 span（含 type 与 from..to 站号），只用于失败 detail。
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
     * 0.8.327：span 端点定位优先按 (x,z,y) 精确匹配，匹配不到才退回 xz。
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
        return exact != null ? exact : xzIndices.get(xzKey(pos));
    }
}
