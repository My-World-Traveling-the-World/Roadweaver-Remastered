/* 文件职责：组织普通道路的精确量化寻路与最终路径段生成。 */
package net.shiroha233.roadweaver.pathlogic.pathcalc;

import net.shiroha233.roadweaver.planning.terrain.StructureRepair;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.config.sub.RoadGenerationConfig;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.RoadSpanStationIndex;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.planning.terrain.RoadTerrainPlanningPipeline;
import net.shiroha233.roadweaver.planning.terrain.AccurateGradeRepairPlanner;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.construction.OrdinaryFillPreflight;
import net.shiroha233.roadweaver.pathlogic.construction.RoadConstructionVolumePlanner;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.generation.RoutePrecisionRetryPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.HashMap;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Arrays;
import java.util.function.Function;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 道路路径计算器
 */
public final class RoadPathCalculator {
    static final RoadTerrainPlanningPipeline TERRAIN_PLANNING = new RoadTerrainPlanningPipeline();
    static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    static final int[] LOCAL_LAKE_DETOUR_BLOCKS = RoutePrecisionRetryPolicy.lakeDetourBlocks();
    static final int[] LOCAL_STRUCTURE_DETOUR_BLOCKS =
            RoutePrecisionRetryPolicy.structureDetourBlocks();
    static final int RIVER_LOCAL_DETOUR_BLOCKS = 50;
    static final int MAX_EXACT_CONSTRAINT_CYCLES = 4;
    /** 深凹地连续性修复使用独立阈值，不能把所有普通填方都当峡谷。 */
    static final int MAX_CONSTRUCTION_FILL_BEFORE_REPAIR = RoadConstructionSafety.MAX_FILL_DEPTH;
    /** 中心挖方硬限与施工端共用，规划接纳后须能真实开挖。 */
    static final int MAX_BUILDABLE_CENTER_CUT_DEPTH =
            RoadConstructionSafety.MAX_LOCAL_CENTER_CUT_DEPTH;

    /** 中心填方使用独立施工硬限，控制连续路基所需支撑深度。 */
    static final int MAX_BUILDABLE_CENTER_FILL_DEPTH =
            RoadConstructionSafety.MAX_LOCAL_CENTER_GRADE_DEPTH;
    /** 合流后长隧道链不重跑全路局部A*，避免主线程重复昂贵搜索。 */
    static final int NETWORK_MERGE_LONG_ROUTE_SEGMENTS = 512;
    static final int NETWORK_MERGE_LONG_TUNNEL_SEGMENTS = 64;
    static final int NETWORK_MERGE_INTERFACE_WINDOW = 24;
    /** 靠近端点的冲突允许在既定局部预算内升级半径，不放大成全路搜索。 */
    static final int ENDPOINT_APPROACH_STATIONS = 24;
    /** 建筑局部绕行站数相对进入修复时的原站数上限，超限结束半径升级并保留保护缺口。 */
    static final double LOCAL_DETOUR_MAX_LENGTH_RATIO = 1.6D;
    /** 重建成段前允许的最大相邻站点横向间距，与 RoadDataValidator.MAX_CENTER_STEP 对齐。 */
    static final int REBUILD_MAX_CENTER_STEP = 2;
    /** 未平滑版本相对平滑版本的站数上限，超限沿用平滑版本。 */
    static final double UNSMOOTHED_MAX_LENGTH_RATIO = 1.15D;
    static final ConcurrentHashMap<net.shiroha233.roadweaver.core.model.PlannedPathKey, BlockPos>
            CONSTRUCTION_CONFLICT_HINTS = new ConcurrentHashMap<>();

    record ConstructionContinuity(boolean requiresRepair,
                                          int[] sideCaps,
                                          int reliefStation,
                                          int reliefLift,
                                          int maxFillDepth,
                                          int maxCutDepth,
                                          int conflictSegment,
                                          int sampledColumns,
                                          int[] minimumTerrainBySegment) {
        boolean unsafeSideFill() { return sideCaps != null; }
    }

    private RoadPathCalculator() {}

    /** 先检查施工连续性，再判断长路能否省去昂贵的整路高度修复。 */
    public static boolean shouldSkipExpensiveNetworkMergeHeightRepair(RoadData road) {
        if (road == null || road.roadSegmentList() == null) return false;
        if (road.roadSegmentList().size() >= NETWORK_MERGE_LONG_ROUTE_SEGMENTS) return true;
        if (road.spans() == null) return false;
        Map<Long, Integer> indices = new HashMap<>();
        for (int i = 0; i < road.roadSegmentList().size(); i++) {
            RoadSegmentPlacement segment = road.roadSegmentList().get(i);
            if (segment != null && segment.middlePos() != null) indices.putIfAbsent(PathMetricsOps.xzKey(segment.middlePos()), i);
        }
        for (RoadSpan span : road.spans()) {
            if (span == null || span.start() == null || span.end() == null
                    || (span.type() != net.shiroha233.roadweaver.core.model.SpanType.TUNNEL
                    && span.type() != net.shiroha233.roadweaver.core.model.SpanType.BRIDGE)) continue;
            Integer start = indices.get(PathMetricsOps.xzKey(span.start()));
            Integer end = indices.get(PathMetricsOps.xzKey(span.end()));
            if (start != null && end != null
                    && Math.abs(start - end) >= NETWORK_MERGE_LONG_TUNNEL_SEGMENTS) return true;
        }
        return false;
    }

    public static RoadData repairAfterNetworkMerge(RoadData road,
                                                    ServerLevel level,
                                                    TerrainSamplingCache cache,
                                                    StructureConnection connection) {
        // 真机上 merge refine 里单条路的 repairMs=74,563 ms（2292 站 → 2292 站，
        // 块数一格没变）吃掉了 refineMs 的 94%，但日志只有总数、说不出钱花在哪。
        // 这里把一条链的三段拆开：短路径判定 / 连续性扫描 / 真正的高度修复。
        // changed= 是最关键的一列 —— 为 0 就说明这 74 秒确实是白跑。
        long startedAt = System.nanoTime();
        boolean shortcut = shouldSkipExpensiveNetworkMergeHeightRepair(road);
        long shortcutMs = (System.nanoTime() - startedAt) / 1_000_000L;
        if (shortcut) {
            // 长路跳过整路寻路前仍需线性扫描施工深度，只有真实超预算挖填才进入局部修复。

            long continuityStartedAt = System.nanoTime();
            ConstructionContinuity continuity = inspectConstructionContinuity(road, level, cache);
            long continuityMs = (System.nanoTime() - continuityStartedAt) / 1_000_000L;
            if (continuity.requiresRepair()) {
                LOGGER.warn("【高度冲突未解决，跳过长路网合并捷径并继续修复】 " + "RoadWeaver overriding long-network merge shortcut for unresolved height conflict "
                                + "segments={} maxFillDepth={} maxCutDepth={} conflictSegment={} owners={} -> {}",
                        road.roadSegmentList() == null ? 0 : road.roadSegmentList().size(),
                        continuity.maxFillDepth(), continuity.maxCutDepth(), continuity.conflictSegment(),
                        road.ownerA2dKey(), road.ownerB2dKey());
                long repairStartedAt = System.nanoTime();
                RoadData repaired = repairFinalHeightConflict(road, level, cache, connection);
                logMergeRepairTiming("conflict", road, repaired, shortcutMs, continuityMs,
                        (System.nanoTime() - repairStartedAt) / 1_000_000L,
                        (System.nanoTime() - startedAt) / 1_000_000L);
                return repaired;
            }
            long interfaceStartedAt = System.nanoTime();
            RoadData changed = repairNetworkMergeInterfaces(road, level, cache, connection);
            logMergeRepairTiming("interfaces", road, changed, shortcutMs, continuityMs,
                    (System.nanoTime() - interfaceStartedAt) / 1_000_000L,
                    (System.nanoTime() - startedAt) / 1_000_000L);
            return changed;
        }
        long repairStartedAt = System.nanoTime();
        RoadData repaired = repairFinalHeightConflict(road, level, cache, connection);
        logMergeRepairTiming("final-conflict", road, repaired, shortcutMs, -1L,
                (System.nanoTime() - repairStartedAt) / 1_000_000L,
                (System.nanoTime() - startedAt) / 1_000_000L);
        return repaired;
    }

    /**
     * N-06 的分段计时行。{@code changed} 是 {@code targetY} 真正变了的站数 ——
     * 这是「这趟到底有没有干活」唯一的直接证据（2292 → 2292 但 changed 未知时无法判断）。
     * 纯日志 + 一次线性 diff，不参与任何决策。
     */
    static void logMergeRepairTiming(String path, RoadData before, RoadData after,
                                             long shortcutMs, long continuityMs,
                                             long repairMs, long totalMs) {
        int nodesBefore = before == null || before.targetY() == null ? 0 : before.targetY().size();
        int nodesAfter = after == null || after.targetY() == null ? 0 : after.targetY().size();
        int changed = 0;
        if (before != null && after != null && before.targetY() != null && after.targetY() != null) {
            int n = Math.min(nodesBefore, nodesAfter);
            for (int i = 0; i < n; i++) {
                if (!java.util.Objects.equals(before.targetY().get(i), after.targetY().get(i))) changed++;
            }
        }
        LOGGER.info("【合并路线修复各阶段耗时】 " + "RoadWeaver merge repair timing path={} nodes={} -> {} changed={} "
                        + "shortcutMs={} continuityMs={} repairMs={} totalMs={}",
                path, nodesBefore, nodesAfter, changed, shortcutMs, continuityMs, repairMs, totalMs);
    }

    /** 仅修复路网合并影响的接口窗口。 */
    static RoadData repairNetworkMergeInterfaces(RoadData road,
                                                          ServerLevel level,
                                                          TerrainSamplingCache cache,
                                                          StructureConnection connection) {
        if (road == null || level == null || cache == null
                || road.roadSegmentList() == null || road.targetY() == null
                || road.roadSegmentList().size() != road.targetY().size()) return road;
        int size = road.roadSegmentList().size();
        Set<Integer> interfaces = new HashSet<>();
        interfaces.add(0);
        interfaces.add(size - 1);
        Map<Long, Integer> indices = new HashMap<>();
        for (int i = 0; i < size; i++) {
            RoadSegmentPlacement segment = road.roadSegmentList().get(i);
            if (segment != null && segment.middlePos() != null) indices.putIfAbsent(PathMetricsOps.xzKey(segment.middlePos()), i);
        }
        if (road.spans() != null) {
            for (RoadSpan span : road.spans()) {
                if (span == null || span.start() == null || span.end() == null) continue;
                if (span.type() != net.shiroha233.roadweaver.core.model.SpanType.NETWORK_REUSE
                        && span.type() != net.shiroha233.roadweaver.core.model.SpanType.JUNCTION_ANCHOR) continue;
                Integer start = indices.get(PathMetricsOps.xzKey(span.start()));
                Integer end = indices.get(PathMetricsOps.xzKey(span.end()));
                if (start != null) interfaces.add(start);
                if (end != null) interfaces.add(end);
            }
        }

        List<Integer> ordered = new ArrayList<>(interfaces);
        ordered.sort(Integer::compareTo);
        List<Integer> workingHeights = new ArrayList<>(road.targetY());
        var fixed = net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks.of(road, 0);
        boolean changed = false;
        AccurateHeightSampler accurate = cache.getAccurateSampler(level);
        for (int junctionIndex : ordered) {
            int from = Math.max(0, junctionIndex - NETWORK_MERGE_INTERFACE_WINDOW);
            int to = Math.min(size - 1, junctionIndex + NETWORK_MERGE_INTERFACE_WINDOW);
            List<BlockPos> local = new ArrayList<>(to - from + 1);
            for (int i = from; i <= to; i++) {
                RoadSegmentPlacement segment = road.roadSegmentList().get(i);
                if (segment != null && segment.middlePos() != null) {
                    local.add(new BlockPos(segment.middlePos().getX(), workingHeights.get(i),
                            segment.middlePos().getZ()));
                }
            }
            if (local.size() < 3) continue;
            List<BlockPos> repaired = AccurateGradeRepairPlanner.repair(
                    local, level, accurate,
                    RoadGenerationConfig.from(ConfigService.get()).pathfinding().snapshot(), connection);
            if (repaired == null || repaired.size() != local.size()) continue;
            boolean sameColumns = true;
            for (int i = 0; i < local.size(); i++) {
                if (repaired.get(i).getX() != local.get(i).getX() || repaired.get(i).getZ() != local.get(i).getZ()) {
                    sameColumns = false;
                    break;
                }
            }
            if (!sameColumns) continue;
            int[] preferred = repaired.stream().mapToInt(BlockPos::getY).toArray();
            int[] lower = new int[preferred.length], upper = new int[preferred.length];
            java.util.Arrays.fill(lower, level.getMinBuildHeight() + 1);
            java.util.Arrays.fill(upper, level.getMaxBuildHeight() - 1);
            for (int i = 0; i < preferred.length; i++) {
                if (i == 0 || i == preferred.length - 1 || fixed.fixedGradeAt(from + i))
                    lower[i] = upper[i] = workingHeights.get(from + i);
            }
            var projected = net.shiroha233.roadweaver.pathlogic.profile.ProfileFeasibility.project(
                    preferred, lower, upper, 1, -1);
            if (projected.isEmpty()) continue;
            int[] accepted = projected.get();
            for (int offset = 0; offset < repaired.size(); offset++) {
                int index = from + offset;
                int y = accepted[offset];
                if (workingHeights.get(index) != y) {
                    workingHeights.set(index, y);
                    changed = true;
                }
            }
        }
        if (!changed) {
            LOGGER.info("【合并路线接口局部检查完成】 " + "RoadWeaver checked merged route interfaces locally: interfaces={} window={} segments={} owners={} -> {}",
                    ordered.size(), NETWORK_MERGE_INTERFACE_WINDOW, size,
                    road.ownerA2dKey(), road.ownerB2dKey());
            return road;
        }
        List<BlockPos> profile = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            BlockPos center = road.roadSegmentList().get(i).middlePos();
            profile.add(new BlockPos(center.getX(), workingHeights.get(i), center.getZ()));
        }
        RoadData rebuilt = rebuildRoadDataFromProfile(road, profile, level, cache, connection);
        LOGGER.info("【合并路线接口局部修复完成】 " + "RoadWeaver repaired merged route interfaces locally: interfaces={} window={} segments={} owners={} -> {}",
                ordered.size(), NETWORK_MERGE_INTERFACE_WINDOW, size,
                road.ownerA2dKey(), road.ownerB2dKey());
        return rebuilt == null ? road : rebuilt;
    }

    /** 记录修复后实际端高以跟踪历史锁高问题；不把旧故障描述为当前必现。 */
    static void logRepairEndpoint(String stage, RoadData road, StructureConnection connection) {
        if (road == null || road.targetY() == null || road.targetY().isEmpty()
                || road.roadSegmentList() == null || road.roadSegmentList().isEmpty()
                || !LOGGER.isInfoEnabled()) return;
        int last = road.targetY().size() - 1;
        BlockPos head = road.roadSegmentList().get(0) == null
                ? null : road.roadSegmentList().get(0).middlePos();
        BlockPos tail = road.roadSegmentList().get(last) == null
                ? null : road.roadSegmentList().get(last).middlePos();
        LOGGER.info("【端点修复后的纵断面诊断】 " + "RoadWeaver endpoint repair profile stage={} connection={}->{} stations={} "
                        + "profileStart={} startPos=({},{}) profileEnd={} endPos=({},{})",
                stage,
                connection == null ? "?" : connection.from(),
                connection == null ? "?" : connection.to(),
                road.targetY().size(),
                road.targetY().get(0),
                head == null ? -1 : head.getX(), head == null ? -1 : head.getZ(),
                road.targetY().get(last),
                tail == null ? -1 : tail.getX(), tail == null ? -1 : tail.getZ());
    }

    public static RoadData repairFinalHeightConflict(RoadData road,
                                                       ServerLevel level,
                                                       TerrainSamplingCache cache,
                                                       StructureConnection connection) {
        RoadData result = ConstructionHeightRepairer.repair(road, level, cache, connection);
        if (result != null && result != road && level != null && connection != null
                && !result.roadSegmentList().equals(road.roadSegmentList())) {
            PathFinalizeOps.refreshPlanningSnapshot(level, connection,
                    result.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList());
        }
        // 记录修复前后真实端点高程，定位边界锁高丢失的阶段。

        logRepairEndpoint("exit", result, connection);
        return result;
    }

    /** 最终结构修复循环复用剖面重建入口，避免另写一套目标高度计算。 */
    public static List<BlockPos> repairStructureAtExactClearance(List<BlockPos> profile, ServerLevel level,
            TerrainSamplingCache cache, PathfindingCostConfig config, StructureConnection connection, int margin) {
        // 结构先绕开再重建横断面。两个步骤在道路几何这一层共用同一精采缓存。
        return StructureRepair.repairStructureIntersectionsAtExactClearance(
                profile, level, cache.getAccurateSampler(level), config, connection, margin);
    }

    public static RoadData rebuildRoadDataFromProfile(RoadData road,
                                                       List<BlockPos> profile,
                                                       ServerLevel level,
                                                       TerrainSamplingCache cache,
                                                       StructureConnection connection) {
        if (level == null || cache == null) {
            LAST_REBUILD_FAILURE.set("null_input");
            return null;
        }
        return rebuildRoadDataFromProfileInternal(road, profile, -1);
    }

    /**
     * 线程本地记录剖面重建失败原因，调用方读取后清空，仅供诊断。
     */
    static final ThreadLocal<String> LAST_REBUILD_FAILURE = new ThreadLocal<>();

    static String consumeRebuildFailureReason() {
        String reason = LAST_REBUILD_FAILURE.get();
        LAST_REBUILD_FAILURE.remove();
        return reason == null ? "unknown" : reason;
    }

    /** 保存最近精确施工冲突位置，供下一次局部重试使用。 */
    public static void recordConstructionConflictHint(StructureConnection connection, BlockPos position) {
        if (connection == null || position == null) return;
        CONSTRUCTION_CONFLICT_HINTS.put(
                net.shiroha233.roadweaver.core.model.PlannedPathKey.of(connection), position);
    }

    static RoadData rebuildRoadDataFromProfileInternal(RoadData road,
                                                       List<BlockPos> profile,
                                                       int detourClearance) {
        if (road == null || profile == null || profile.size() < 2) {
            LAST_REBUILD_FAILURE.set("null_input");
            return null;
        }
        // profile 里存在相邻 3 格的跳变（端点吸附 / 高度重路由造成），
        // 1:1 成段会把它原样带进 RoadData，被 RoadDataValidator 的 MAX_CENTER_STEP=2
        // 判成 invalid-center-step、整条路失败。先在重建前补插中间站再栅格化：
        // 段数依旧与（补点后的）站点序列 1:1，形状与两端位置不变。
        List<BlockPos> stations = PathPostProcessor.densifyStationGaps(profile,
                REBUILD_MAX_CENTER_STEP);
        // 补站可能落到另一条路腿上。用补齐后的站序验收施工高度绕行。
        if (detourClearance >= 0 && !AccurateGradeRepairPlanner.hasBuildableHeightDetour(stations, detourClearance)) {
            LAST_REBUILD_FAILURE.set("detour-section-overlap");
            return null;
        }
        List<RoadSegmentPlacement> rebuilt = PathPostProcessor.rasterizeStations(stations, road.width());
        if (rebuilt == null || rebuilt.size() != stations.size()) {
            LAST_REBUILD_FAILURE.set(rebuilt == null
                    ? "segments_rejected:" + PathMetricsOps.consumeSegmentFailureReason()
                    : "segment_count_mismatch profile=" + profile.size()
                            + " densified=" + stations.size() + " rebuilt=" + rebuilt.size());
            return null;
        }

        return road.withRebuiltProfile(rebuilt, stations.stream().map(BlockPos::getY).toList());
    }

    /** 读取并消费最后冲突点，避免粗路平坦时无法定位真实宽路面深沟。 */
    public static BlockPos consumeConstructionConflictHint(StructureConnection connection) {
        if (connection == null) return null;
        return CONSTRUCTION_CONFLICT_HINTS.remove(
                net.shiroha233.roadweaver.core.model.PlannedPathKey.of(connection));
    }

    public static void clearRuntimeHints() {
        CONSTRUCTION_CONFLICT_HINTS.clear();
    }

    /** 按实际路幅与目标高程统计挖填连续性。 */
    static ConstructionContinuity inspectConstructionContinuity(RoadData road,
                                                                         ServerLevel level,
                                                                         TerrainSamplingCache cache) {
        return inspectConstructionContinuity(road, level, cache, true);
    }

    /** 候选纵断面按施工硬限验收，未入选的候选不能覆盖正式线路的重试坐标。 */
    public static boolean hasBuildableConstructionHeight(RoadData road, ServerLevel level, TerrainSamplingCache cache) {
        return isBuildableContinuity(inspectConstructionContinuity(road, level, cache, false));
    }

    static RoadData repairSideFillProfile(RoadData road, ConstructionContinuity initial, boolean[] physicalSpans,
            Function<RoadData, ConstructionContinuity> inspect) {
        var appearance = ConfigService.get().roadAppearance();
        int perTwo = appearance.slopeLimitEnabled() ? Math.max(1, appearance.maxSlopeStepPerTwoSegments()) : -1;
        return repairSideFillProfile(road, initial, physicalSpans, perTwo, inspect);
    }

    static RoadData repairSideFillProfile(RoadData road, ConstructionContinuity initial, boolean[] physicalSpans, int perTwo,
            Function<RoadData, ConstructionContinuity> inspect) {
        boolean[] fixed = physicalSpans.clone();
        fixed[0] = fixed[fixed.length - 1] = true;
        var anchors = new HashSet<Long>();
        for (var span : road.spans()) {
            if (span.type() == SpanType.JUNCTION_ANCHOR) {
                anchors.add(PathMetricsOps.xzKey(span.start()));
                anchors.add(PathMetricsOps.xzKey(span.end()));
            }
        }
        // 路口锚点对应既有道路的高度，降低它会把侧填问题变成接驳台阶。
        for (int i = 0; !anchors.isEmpty() && i < fixed.length; i++) {
            if (anchors.contains(PathMetricsOps.xzKey(road.roadSegmentList().get(i).middlePos()))) fixed[i] = true;
        }

        int[] previous = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        var continuity = initial;
        for (int pass = 1; pass <= 4; pass++) {
            var adjusted = OrdinaryFillPreflight.lowerNearConflicts(previous, continuity.sideCaps(), fixed, 1, perTwo);
            // 固定桥隧挡住降坡时，试抬高可使用短填方的冲突断面，仍按原坡限和全部固定站验收。
            if (adjusted == null && continuity.reliefLift() > 0) {
                adjusted = OrdinaryFillPreflight.raiseNearConflict(previous, continuity.reliefStation(),
                        continuity.reliefLift(), fixed, 1, perTwo);
            }
            if (adjusted == null || Arrays.equals(previous, adjusted)) return null;
            var candidate = new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                    road.roadSegmentList(), road.spans(), Arrays.stream(adjusted).boxed().toList(),
                    road.ownerA2dKey(), road.ownerB2dKey());
            if (!RoadDataValidator.validateFinalRoad(candidate).valid()) return null;
            continuity = inspect.apply(candidate);
            // 只接受真实路幅与中心挖填均通过的定稿。中间剖面只用来继续传播已知约束。
            if (isBuildableContinuity(continuity)) {
                LOGGER.info("【普通道路侧填冲突已就地调整高程】 复核轮次={} owners={}->{}",
                        pass, road.ownerA2dKey(), road.ownerB2dKey());
                return candidate;
            }
            if (!continuity.unsafeSideFill()
                    || continuity.maxCutDepth() > MAX_BUILDABLE_CENTER_CUT_DEPTH) return null;
            previous = adjusted;
        }
        return null;
    }

    static ConstructionContinuity inspectConstructionContinuity(RoadData road, ServerLevel level,
            TerrainSamplingCache cache, boolean recordConflict) {
        int segmentCount = road == null || road.roadSegmentList() == null
                ? 0 : road.roadSegmentList().size();
        int[] minimumTerrain = new int[segmentCount];
        Arrays.fill(minimumTerrain, Integer.MAX_VALUE);
        if (segmentCount == 0 || level == null || cache == null) {
            return new ConstructionContinuity(false, null, -1, 0, 0, 0, -1, 0, minimumTerrain);
        }

        LinkedHashMap<Long, BlockPos> unique = new LinkedHashMap<>();
        boolean[] bypass = physicalBypassMask(road);
        for (int index = 0; index < segmentCount; index++) {
            RoadSegmentPlacement segment = road.roadSegmentList().get(index);
            if (segment == null || segment.middlePos() == null) continue;
            BlockPos centre = segment.middlePos();
            unique.putIfAbsent(AccurateHeightSample.key(centre.getX(), centre.getZ()), centre);
            // 只补最终普通路实际落方块的列，沿用精采缓存，不扩大到走廊或整片区块。
            if (!bypass[index] && segment.positions() != null) {
                for (BlockPos column : segment.positions()) {
                    if (column != null) unique.putIfAbsent(AccurateHeightSample.key(column.getX(), column.getZ()), column);
                }
            }
        }
        AccurateHeightSampler accurate = cache.getAccurateSampler(level);
        Map<Long, AccurateHeightSample> samples = accurate.samplePositions(unique.values());
        int maxFill = 0;
        int maxCut = 0;
        int conflictSegment = -1;
        // 无效站序留给数据校验器报告；侧列插值只接受完整中心序列和剖面。
        var centers = road.roadSegmentList().stream()
                .map(segment -> segment == null ? null : segment.middlePos()).toList();
        boolean canInterpolate = centers.stream().noneMatch(java.util.Objects::isNull)
                && road.targetY().stream().noneMatch(java.util.Objects::isNull);
        int[] profile = canInterpolate ? road.targetY().stream().mapToInt(Integer::intValue).toArray() : null;
        var masks = canInterpolate ? ConstructionSpanMasks.of(road, ConfigService.get().bridgeRampSegments()) : null;
        int sideConflictStation = -1;
        int reliefStation = -1, reliefLift = 0;
        OrdinaryFillPreflight.Conflict sideConflict = null;
        int[] sideCaps = null;
        for (int index = 0; index < segmentCount; index++) {
            RoadSegmentPlacement segment = road.roadSegmentList().get(index);
            Integer targetY = road.targetY().get(index);
            if (segment == null || targetY == null || segment.middlePos() == null) continue;
            BlockPos centre = segment.middlePos();
            AccurateHeightSample sample = samples.get(
                    AccurateHeightSample.key(centre.getX(), centre.getZ()));
            if (sample == null) continue;
            int terrainY = accurate.surfaceHeight(sample);
            minimumTerrain[index] = Math.min(minimumTerrain[index], terrainY);
            if (bypass[index]) continue;
            int fillDepth = Math.max(0, targetY - terrainY);
            if (fillDepth > maxFill) {
                maxFill = fillDepth;
                conflictSegment = index;
            }
            int cutDepth = Math.max(0, terrainY - targetY);
            if (cutDepth > maxCut) {
                maxCut = cutDepth;
                if (cutDepth > maxFill) conflictSegment = index;
            }
            if (!canInterpolate || segment.positions() == null || segment.positions().size() <= 1
                    || segment.positions().stream().anyMatch(java.util.Objects::isNull)) continue;
            var heights = RoadConstructionVolumePlanner.ordinaryRoadHeights(centers, profile, masks, segment, index);
            var unsafe = OrdinaryFillPreflight.deepestConflict(segment.middlePos(), segment.positions(), heights, column -> {
                var ground = samples.get(AccurateHeightSample.key(column.getX(), column.getZ()));
                return ground == null || ground.worldSurfaceWg() > ground.oceanFloorWg()
                        ? Integer.MAX_VALUE : accurate.surfaceHeight(ground);
            });
            if (unsafe != null) {
                if (sideCaps == null) {
                    sideCaps = profile.clone();
                }
                sideCaps[index] = targetY - (unsafe.depth() - unsafe.limit());

                if (reliefLift == 0 && unsafe.reliefLift() > 0 && targetY + unsafe.reliefLift() < level.getMaxBuildHeight()) {
                    reliefStation = index;
                    reliefLift = unsafe.reliefLift();
                }
                if (sideConflict == null || unsafe.depth() - unsafe.limit() > sideConflict.depth() - sideConflict.limit()) {
                    sideConflictStation = index;
                    sideConflict = unsafe;
                }
            }
        }
        if (sideConflict != null) {
            conflictSegment = sideConflictStation;
            maxFill = Math.max(maxFill, sideConflict.depth());
            if (recordConflict) LOGGER.info("【普通道路侧列超出填方预算】 station={} pos={} terrainY={} depth={} limit={}",
                    sideConflictStation, sideConflict.pavingColumn(), sideConflict.terrainY(), sideConflict.depth(),
                    sideConflict.limit());
        }
        boolean requiresRepair = sideConflict != null || maxFill > MAX_CONSTRUCTION_FILL_BEFORE_REPAIR
                || maxCut > RoadConstructionSafety.MAX_CUT_DEPTH;
        if (recordConflict && requiresRepair && road.hasOwnerPair() && conflictSegment >= 0
                && conflictSegment < road.roadSegmentList().size()) {
            BlockPos conflict = road.roadSegmentList().get(conflictSegment).middlePos();
            if (conflict != null) {
                CONSTRUCTION_CONFLICT_HINTS.put(
                        net.shiroha233.roadweaver.core.model.PlannedPathKey.of(
                                net.shiroha233.roadweaver.planning.PlanningUtils.posFrom2dKey(road.ownerA2dKey()),
                                net.shiroha233.roadweaver.planning.PlanningUtils.posFrom2dKey(road.ownerB2dKey())),
                        conflict);
            }
        }
        return new ConstructionContinuity(
                requiresRepair, sideCaps, reliefStation, reliefLift, maxFill, maxCut, conflictSegment, unique.size(), minimumTerrain);
    }

    static boolean[] physicalBypassMask(RoadData road) {
        int size = road == null || road.roadSegmentList() == null ? 0 : road.roadSegmentList().size();
        boolean[] mask = new boolean[size];
        if (size == 0 || road.spans() == null) return mask;
        // 同列折返按跨度保存的三维端点找路层，不能把另一层普通路当成隧道跳过挖填检查。
        var indices = RoadSpanStationIndex.firstMatch(road.roadSegmentList().stream()
                .map(segment -> segment == null ? null : segment.middlePos()).toList());
        for (RoadSpan span : road.spans()) {
            if (span == null || (span.type() != net.shiroha233.roadweaver.core.model.SpanType.BRIDGE
                    && span.type() != net.shiroha233.roadweaver.core.model.SpanType.ROAD_CROSSING
                    // 涵洞有承空路面，不能再以沟底普通填方预算要求重平整。
                    && span.type() != SpanType.CULVERT
                    && span.type() != net.shiroha233.roadweaver.core.model.SpanType.TUNNEL
                    && span.type() != net.shiroha233.roadweaver.core.model.SpanType.TUNNEL_JUNCTION
                    && span.type() != net.shiroha233.roadweaver.core.model.SpanType.NETWORK_REUSE
                    && span.type() != net.shiroha233.roadweaver.core.model.SpanType.PROTECTED_GAP)) continue;
            Integer start = indices.find(span.start());
            Integer end = indices.find(span.end());
            if (start == null || end == null) continue;
            for (int i = Math.min(start, end); i <= Math.max(start, end); i++) mask[i] = true;
        }
        return mask;
    }

    static BlockPos conflictPosition(RoadData road, int segment) {
        if (road == null || road.roadSegmentList() == null
                || segment < 0 || segment >= road.roadSegmentList().size()) return null;
        RoadSegmentPlacement placement = road.roadSegmentList().get(segment);
        return placement == null ? null : placement.middlePos();
    }

    /** 根据施工预算判断连续性扫描结果是否可建。 */
    static boolean isBuildableContinuity(ConstructionContinuity continuity) {
        return continuity != null
                && !continuity.unsafeSideFill()
                && continuity.maxCutDepth() <= MAX_BUILDABLE_CENTER_CUT_DEPTH
                && continuity.maxFillDepth() <= MAX_BUILDABLE_CENTER_FILL_DEPTH;
    }

    static FillConflictWidth conflictWidth(RoadData road, ConstructionContinuity continuity) {
        if (road == null || continuity == null || road.roadSegmentList() == null
                || continuity.minimumTerrainBySegment() == null
                || road.targetY() == null) return FillConflictWidth.EMPTY;
        int conflict = continuity.conflictSegment();
        int size = Math.min(road.roadSegmentList().size(), road.targetY().size());
        if (conflict < 0 || conflict >= size) return FillConflictWidth.EMPTY;
        int start = conflict;
        int end = conflict;
        while (start > 0 && isUnsafeFillStation(road, continuity, start - 1)) start--;
        while (end + 1 < size && isUnsafeFillStation(road, continuity, end + 1)) end++;
        double distance = 0.0D;
        for (int index = start; index < end; index++) {
            BlockPos a = conflictPosition(road, index);
            BlockPos b = conflictPosition(road, index + 1);
            if (a != null && b != null) {
                distance += Math.hypot(b.getX() - a.getX(), b.getZ() - a.getZ());
            }
        }
        if (start == end) {
            BlockPos center = conflictPosition(road, conflict);
            BlockPos before = conflict > 0 ? conflictPosition(road, conflict - 1) : null;
            BlockPos after = conflict + 1 < size ? conflictPosition(road, conflict + 1) : null;
            if (center != null && before != null) {
                distance += Math.hypot(center.getX() - before.getX(), center.getZ() - before.getZ()) * 0.5D;
            }
            if (center != null && after != null) {
                distance += Math.hypot(after.getX() - center.getX(), after.getZ() - center.getZ()) * 0.5D;
            }
        }
        return new FillConflictWidth(start, end, Math.max(1.0D, distance));
    }

    static boolean isUnsafeFillStation(RoadData road,
                                               ConstructionContinuity continuity,
                                               int index) {
        if (index < 0 || index >= road.targetY().size()
                || index >= continuity.minimumTerrainBySegment().length) return false;
        int terrain = continuity.minimumTerrainBySegment()[index];
        return terrain != Integer.MAX_VALUE
                && road.targetY().get(index) - terrain >= MAX_CONSTRUCTION_FILL_BEFORE_REPAIR;
    }

    static String formatWidth(double width) {
        return String.format(java.util.Locale.ROOT, "%.1f", width);
    }

    record FillConflictWidth(int start, int end, double widthBlocks) {
        private static final FillConflictWidth EMPTY = new FillConflictWidth(-1, -1, 0.0D);
    }

    /** 一次直连计算使用的规划连接与持久化所有者连接。 */
    record DirectRouteConnections(StructureConnection planningConnection,
                                  StructureConnection ownerConnection) {}

    /** 路段结果及其对应地形场；失败以空路段交回调用方。 */

    public record PathCalculationResult(List<RoadSegmentPlacement> segments, PathTerrainField terrain) {
        public static PathCalculationResult failure() {
            return new PathCalculationResult(null, null);
        }
    }
}
