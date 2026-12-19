/* 文件职责：两条路「复用同一段走廊」时的合并判定 —— 判定 + 合并，不改既有路。 */
package net.shiroha233.roadweaver.pathlogic.postprocess;
import net.shiroha233.roadweaver.pathlogic.postprocess.RoadSnapService.ApproachBoundary;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import java.util.ArrayList;
import java.util.List;

// 仍留在 RoadSnapService 里的常量、类型与工具（包内可见）。

/**
 * 路网复用（NETWORK_REUSE）的合并判定。
 *
 * <h2>它在决定什么</h2>
 * <p>两条路如果有一段走廊重合，让它们<b>共用一段路面</b>比各铺一条更合理 ——
 * 否则会出现两条几乎平行的路。但「看起来重合」不等于「可以合」：高低不同、
 * 隧道/桥的等级不同、端点朝向不一致，合了就是错。所以这里有一整套判据。</p>
 *
 * <h2>三种合并来源</h2>
 * <ul>
 *   <li>{@code tryReuseBetweenTwoApproaches} —— 两条路的<b>接近段</b>重合；</li>
 *   <li>{@code tryReuseBetweenTwoJunctions} —— 两条路<b>各自的路口</b>相邻；</li>
 *   <li>{@code tryMergeOverlappingRun} —— 已经确认重合，按候选顺序筛选并构造可用合并路。</li>
 * </ul>
 *
 * <h2>★ 与 PROTECTED_GAP 的关键差别</h2>
 * <p>复用这条链路有<b>校验兜底</b>（{@code verifySurrenderedReuse}）——交出施工权后会回头
 * 验证接收方真的接管了；保护缺口那条判据没有 fail-safe。任何改动都必须同时改那个校验。</p>
 *
 */
final class NetworkReuseMerger {
    static RoadData tryReuseBetweenTwoApproaches(RoadData primary,
                                                          RoadData secondary,
                                                          int[] targets,
                                                          List<int[]> runs) {
        if (targets == null || runs == null || runs.isEmpty()) return null;
        List<RoadSegmentPlacement> primarySegments = primary.roadSegmentList();
        List<RoadSegmentPlacement> secondarySegments = secondary.roadSegmentList();
        boolean[] primaryBlocked = mergeBlockedSpanMask(primary);
        boolean[] secondaryBlocked = mergeBlockedSpanMask(secondary);
        for (int[] run : runs) {
            if (run == null || run.length < 2) continue;
            int fromLimit = Math.max(run[0], RoadSnapService.ENDPOINT_RUN_MAX_OFFSET + 1);
            int toLimit = Math.min(run[1], secondarySegments.size() - 2 - RoadSnapService.ENDPOINT_RUN_MAX_OFFSET);
            if (toLimit - fromLimit + 1 < RoadSnapService.OVERLAP_MERGE_MIN_RUN) continue;

            ApproachBoundary fromBoundary = findApproachBoundary(
                    primary, primaryBlocked, secondary, targets, fromLimit, toLimit, 1);
            ApproachBoundary toBoundary = findApproachBoundary(
                    primary, primaryBlocked, secondary, targets, toLimit, fromLimit, -1);
            if (fromBoundary == null || toBoundary == null) continue;
            int from = fromBoundary.secondaryIndex();
            int to = toBoundary.secondaryIndex();
            if (to - from + 1 < RoadSnapService.OVERLAP_MERGE_MIN_RUN) continue;
            int primaryFrom = fromBoundary.primaryIndex();
            int primaryTo = toBoundary.primaryIndex();
            if (primaryFrom < 0 || primaryTo < 0 || primaryFrom == primaryTo) continue;
            int primaryMin = Math.min(primaryFrom, primaryTo);
            int primaryMax = Math.max(primaryFrom, primaryTo);
            if (primaryMax - primaryMin + 1 < RoadSnapService.OVERLAP_MERGE_MIN_RUN
                    || rangeHasSpecial(primaryBlocked, primaryMin, primaryMax)
                    || rangeHasSpecial(secondaryBlocked, from, to)) continue;
            Boolean increasing = EndpointApproachConnector.targetIndicesIncrease(targets, new int[]{from, to});
            if (increasing == null
                    || !stableContactRun(targets, new int[]{from, to}, increasing ? 1 : -1)) continue;

            List<RoadSegmentPlacement> merged = new ArrayList<>();
            List<Integer> mergedY = new ArrayList<>();
            appendRange(secondary, 0, from + 1, merged, mergedY);
            if (!EndpointApproachConnector.appendApproachConnector(merged, mergedY, secondary.width(),
                    primarySegments.get(primaryFrom), EndpointApproachConnector.targetAt(primary, primaryFrom))) continue;
            int reuseStart = merged.size();
            appendDirected(primary, primaryFrom, primaryTo, merged, mergedY);
            int reuseEnd = merged.size() - 1;
            if (!EndpointApproachConnector.appendApproachConnector(merged, mergedY, secondary.width(),
                    secondarySegments.get(to), EndpointApproachConnector.targetAt(secondary, to))) continue;
            appendRange(secondary, to, secondarySegments.size(), merged, mergedY);
            int[] stationMap = removeConsecutiveDuplicateCenters(merged, mergedY);
            reuseStart = stationMap[reuseStart];
            reuseEnd = stationMap[reuseEnd];
            if (!repairMergedSequence(primary, secondary, merged, mergedY)) continue;

            List<RoadSpan> spans = new ArrayList<>(RoadSnapService.filterSpansByRetainedSegments(secondary.spans(), merged));
            RoadSnapService.addClippedOwnerSpans(spans, secondary, from, to, merged);
            RoadSnapService.addClippedOwnerSpans(spans, primary, primaryMin, primaryMax, merged);
            addNetworkReuse(spans, merged, reuseStart, reuseEnd);
            addJunctionMarker(spans, merged, Math.max(0, reuseStart - 1), reuseStart,
                    primary, primaryFrom);
            addJunctionMarker(spans, merged, reuseEnd, Math.min(merged.size() - 1, reuseEnd + 1),
                    primary, primaryTo);
            RoadSnapService.LOGGER.info("【邻近中部走廊已连接】 " + "RoadWeaver joined nearby middle corridor primary={} secondary={} secondaryRun={}..{} "
                            + "primaryRun={}..{} segments={}",
                    RoadShardStorage.computeFingerprint(primary), RoadShardStorage.computeFingerprint(secondary),
                    from, to, primaryFrom, primaryTo, merged.size());
            return new RoadData(secondary.width(), secondary.roadType(), secondary.materials(),
                    secondary.slabMaterials(), merged, spans, mergedY,
                    secondary.ownerA2dKey(), secondary.ownerB2dKey());
        }
        return null;
    }

    static ApproachBoundary findApproachBoundary(RoadData primary,
                                                          boolean[] primaryBlocked,
                                                          RoadData secondary,
                                                          int[] targets,
                                                          int start,
                                                          int end,
                                                          int step) {
        for (int index = start; ; index += step) {
            int primaryIndex = EndpointApproachConnector.findSafePrimaryIndex(
                    primary, primaryBlocked, secondary, index, targets[index]);
            if (primaryIndex >= 0 && RoadSnapService.isSafeJunctionIndex(secondary, index)) {
                return new ApproachBoundary(index, primaryIndex);
            }
            if (index == end) break;
        }
        return null;
    }

    static void addJunctionMarker(List<RoadSpan> spans,
                                          List<RoadSegmentPlacement> segments,
                                          int from,
                                          int to,
                                          RoadData primary,
                                          int primaryIndex) {
        if (from < 0 || to < 0 || from >= segments.size() || to >= segments.size() || from == to) return;
        BlockPos first = segments.get(from).middlePos();
        BlockPos second = segments.get(to).middlePos();
        if (first == null || second == null) return;
        SpanType type = RoadSnapService.isIndexInSpan(primary, primaryIndex, SpanType.TUNNEL)
                ? SpanType.TUNNEL_JUNCTION : SpanType.JUNCTION_ANCHOR;
        spans.add(new RoadSpan(first, second, type));
    }

    /** 在两个安全路口之间用主路走廊替换次路。 */
    static RoadData tryReuseBetweenTwoJunctions(RoadData primary,
                                                        RoadData secondary,
                                                        int[] targets,
                                                        List<int[]> runs) {
        if (targets == null || runs == null || runs.size() < 2) return null;
        List<RoadSegmentPlacement> pri = primary.roadSegmentList();
        List<RoadSegmentPlacement> sec = secondary.roadSegmentList();
        boolean[] primaryBlocked = mergeBlockedSpanMask(primary);
        boolean[] secondaryBlocked = mergeBlockedSpanMask(secondary);
        for (int first = 0; first < runs.size() - 1; first++) {
            int[] left = runs.get(first);
            if (left == null || left.length < 2) continue;
            for (int second = first + 1; second < runs.size(); second++) {
                int[] right = runs.get(second);
                if (right == null || right.length < 2) continue;
                int secFrom = Math.max(0, left[1]);
                int secTo = Math.min(sec.size() - 1, right[0]);
                if (secFrom >= secTo || secFrom < RoadSnapService.ENDPOINT_RUN_MAX_OFFSET
                        || secTo >= sec.size() - 1 - RoadSnapService.ENDPOINT_RUN_MAX_OFFSET) continue;
                int pFrom = targets[secFrom];
                int pTo = targets[secTo];
                if (pFrom < 0 || pTo < 0 || pFrom == pTo) continue;
                int pStep = pTo > pFrom ? 1 : -1;
                int pStart = Math.min(pFrom, pTo);
                int pEnd = Math.max(pFrom, pTo);
                if (pEnd - pStart + 1 < RoadSnapService.OVERLAP_MERGE_MIN_RUN
                        || rangeHasSpecial(primaryBlocked, pStart, pEnd)) continue;
                if (!stableContactRun(targets, left, Integer.signum(targets[left[1]] - targets[left[0]]))
                        || !stableContactRun(targets, right, Integer.signum(targets[right[1]] - targets[right[0]]))
                        || !junctionNear(primary, secondary, targets, secFrom)
                        || !junctionNear(primary, secondary, targets, secTo)) continue;
                if (rangeHasSpecial(secondaryBlocked, secFrom, secTo)
                        && !boundaryOnlySpecial(secondaryBlocked, secFrom, secTo)) continue;
                List<RoadSegmentPlacement> merged = new ArrayList<>();
                List<Integer> mergedY = new ArrayList<>();
                appendRange(secondary, 0, secFrom, merged, mergedY);
                appendDirected(primary, pFrom, pTo, merged, mergedY);
                appendRange(secondary, secTo, sec.size(), merged, mergedY);
                int[] stationMap = removeConsecutiveDuplicateCenters(merged, mergedY);
                if (!repairMergedSequence(primary, secondary, merged, mergedY)) continue;

                List<RoadSpan> spans = new ArrayList<>(RoadSnapService.filterSpansByRetainedSegments(secondary.spans(), merged));
                RoadSnapService.addClippedOwnerSpans(spans, secondary, secFrom, secTo, merged);
                int sharedStart = stationMap[secFrom];
                int sharedEnd = stationMap[secFrom + Math.abs(pTo - pFrom)];
                RoadSnapService.addClippedOwnerSpans(spans, primary, pStart, pEnd, merged);
                addNetworkReuse(spans, merged, sharedStart, sharedEnd);
                addJunctionAnchor(spans, merged, Math.max(0, sharedStart - 1), sharedStart);
                addJunctionAnchor(spans, merged, sharedEnd, Math.min(merged.size() - 1, sharedEnd + 1));
                RoadSnapService.LOGGER.info("【规划路网复用段已建立】 " + "RoadWeaver planned network reuse primary={} secondary={} entry={} exit={} ownerSpan={} segments={}",
                        RoadShardStorage.computeFingerprint(primary), RoadShardStorage.computeFingerprint(secondary),
                        secFrom, secTo, pStart + ".." + pEnd, merged.size());
                return new RoadData(secondary.width(), secondary.roadType(), secondary.materials(),
                        secondary.slabMaterials(), merged, spans, mergedY,
                        secondary.ownerA2dKey(), secondary.ownerB2dKey());
            }
        }
        return null;
    }

    static boolean stableContactRun(int[] targets, int[] run, int step) {
        if (run == null || run.length < 2 || run[1] - run[0] + 1 < RoadSnapService.OVERLAP_MERGE_MIN_RUN) return false;
        if (step == 0) return false;
        int previous = -1;
        for (int i = run[0]; i <= run[1]; i++) {
            int current = targets[i];
            if (current < 0) return false;
            if (previous >= 0 && current != previous && Integer.signum(current - previous) != step) return false;
            previous = current;
        }
        return true;
    }

    static boolean boundaryOnlySpecial(boolean[] blocked, int from, int to) {
        for (int i = from + 1; i < to; i++) if (blocked[i]) return false;
        return true;
    }

    /** 长且同向的平行段才合并；先取最长无物理跨度阻断子窗，避免一个坏站否决全部可用共用段。 */
    static RoadData tryMergeOverlappingRun(RoadData primary,
                                                   RoadData secondary,
                                                   int[] targets,
                                                   List<int[]> runs) {
        if (primary == null || secondary == null || targets == null || runs == null) return null;
        return new OverlappingRunMerge(primary, secondary, targets, runs).merge();
    }

    private static final class OverlappingRunMerge {
        private final RoadData primary;
        private final RoadData secondary;
        private final int[] targets;
        private final List<int[]> runs;
        private List<RoadSegmentPlacement> primarySegments;
        private List<RoadSegmentPlacement> secondarySegments;
        private boolean[] primaryBlocked;
        private boolean[] secondaryBlocked;

        private OverlappingRunMerge(RoadData primary, RoadData secondary, int[] targets, List<int[]> runs) {
            this.primary = primary;
            this.secondary = secondary;
            this.targets = targets;
            this.runs = runs;
        }

        private RoadData merge() {
            primarySegments = primary.roadSegmentList();
            secondarySegments = secondary.roadSegmentList();
            if (primarySegments == null || secondarySegments == null
                    || secondarySegments.size() < RoadSnapService.OVERLAP_MERGE_MIN_RUN * 2) {
                logOverlapReject("size", primary, secondary, -1, -1, -1, -1);
                return null;
            }
            primaryBlocked = mergeBlockedSpanMask(primary);
            secondaryBlocked = mergeBlockedSpanMask(secondary);
            for (int[] run : runs) {
                if (run == null || run.length < 2) continue;
                OverlapWindow window = resolveWindow(run);
                if (window == null) continue;
                MergedPath path = buildPath(window);
                if (path == null) continue;
                return createMergedRoad(window, path);
            }
            return null;
        }

        private OverlapWindow resolveWindow(int[] run) {
            int from = Math.max(0, run[0]);
            int to = Math.min(secondarySegments.size() - 1, run[1]);
            while (from <= to && !corridorBoundaryNear(primary, secondary, targets, from)) from++;
            while (to >= from && !corridorBoundaryNear(primary, secondary, targets, to)) to--;
            if (to - from + 1 < RoadSnapService.OVERLAP_MERGE_MIN_RUN) {
                logOverlapReject("corridor-boundary", primary, secondary, run[0], run[1], from, to);
                return null;
            }

            // 端点保护范围先裁入安全窗，再检查其余共用条件。
            int safeFrom = Math.max(from, RoadSnapService.ENDPOINT_RUN_MAX_OFFSET + 1);
            int safeTo = Math.min(to, secondarySegments.size() - 2 - RoadSnapService.ENDPOINT_RUN_MAX_OFFSET);
            if (safeTo - safeFrom + 1 < RoadSnapService.OVERLAP_MERGE_MIN_RUN) {
                logOverlapReject("endpoint-margin", primary, secondary, from, to, safeFrom, safeTo);
                return null;
            }
            if (EndpointApproachConnector.targetIndicesIncrease(targets, new int[]{safeFrom, safeTo}) == null) {
                logOverlapReject("targets-not-monotonic", primary, secondary, safeFrom, safeTo, -1, -1);
                return null;
            }

            int[] clean = longestUnblockedSubRun(safeFrom, safeTo, targets, primaryBlocked, secondaryBlocked);
            if (clean == null) {
                logOverlapReject("no-clean-subrun", primary, secondary, safeFrom, safeTo, -1, -1);
                return null;
            }
            int primaryFrom = targets[clean[0]];
            int primaryTo = targets[clean[1]];
            if (primaryFrom < 0 || primaryTo < 0) {
                logOverlapReject("primary-map-missing", primary, secondary,
                        clean[0], clean[1], primaryFrom, primaryTo);
                return null;
            }
            int primaryStart = Math.min(primaryFrom, primaryTo);
            int primaryEnd = Math.max(primaryFrom, primaryTo);
            if (primaryEnd - primaryStart + 1 < RoadSnapService.OVERLAP_MERGE_MIN_RUN) {
                logOverlapReject("primary-range-short", primary, secondary,
                        clean[0], clean[1], primaryStart, primaryEnd);
                return null;
            }
            if (rangeHasSpecial(primaryBlocked, primaryStart, primaryEnd)) {
                logOverlapReject("primary-range-engineered", primary, secondary,
                        clean[0], clean[1], primaryStart, primaryEnd);
                return null;
            }
            if (!parallelCorridor(secondary, clean[0], clean[1], primary,
                    primaryStart, primaryEnd, targets)) {
                logOverlapReject("not-parallel", primary, secondary,
                        clean[0], clean[1], primaryStart, primaryEnd);
                return null;
            }
            return new OverlapWindow(clean[0], clean[1], primaryFrom, primaryTo, primaryStart, primaryEnd);
        }

        private MergedPath buildPath(OverlapWindow window) {
            List<RoadSegmentPlacement> merged = new ArrayList<>(secondarySegments.size()
                    - (window.to() - window.from() + 1) + (window.primaryEnd() - window.primaryStart() + 1));
            List<Integer> mergedY = new ArrayList<>(merged.size());
            // 共用接缝使用主路站形和高程，接缝下标以拼接结果为准。
            boolean sameStart = RoadSnapService.xzKey(secondarySegments.get(window.from()).middlePos())
                    == RoadSnapService.xzKey(primarySegments.get(window.primaryFrom()).middlePos());
            boolean sameEnd = RoadSnapService.xzKey(secondarySegments.get(window.to()).middlePos())
                    == RoadSnapService.xzKey(primarySegments.get(window.primaryTo()).middlePos());
            appendRange(secondary, 0, sameStart ? window.from() : window.from() + 1, merged, mergedY);
            int sharedStart = merged.size();
            appendDirected(primary, window.primaryFrom(), window.primaryTo(), merged, mergedY);
            int sharedEnd = merged.size() - 1;
            appendRange(secondary, sameEnd ? window.to() + 1 : window.to(),
                    secondarySegments.size(), merged, mergedY);
            if (!repairMergedSequence(primary, secondary, merged, mergedY)) {
                if (!alignApproaches(merged, mergedY, sharedStart, sharedEnd)) return null;
                RoadSnapService.LOGGER.info("【并行走廊接入高度已对齐】 "
                                + "RoadWeaver aligned parallel corridor join grades primary={} secondary={} "
                                + "secondaryRun={}..{} primaryRun={}..{} segments={}",
                        RoadShardStorage.computeFingerprint(primary), RoadShardStorage.computeFingerprint(secondary),
                        window.from(), window.to(), window.primaryStart(), window.primaryEnd(), merged.size());
            }
            return new MergedPath(merged, mergedY, sharedStart, sharedEnd);
        }

        private boolean alignApproaches(List<RoadSegmentPlacement> merged, List<Integer> mergedY,
                                        int sharedStart, int sharedEnd) {
            var masks = net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks.of(secondary, 0);
            boolean[] fixed = new boolean[merged.size()];
            for (int i = 0; i < fixed.length; i++) {
                if (i >= sharedStart && i <= sharedEnd) fixed[i] = true;
                else {
                    int source = i < sharedStart ? i : secondarySegments.size() - merged.size() + i;
                    fixed[i] = source == 0 || source == secondarySegments.size() - 1 || masks.fixedGradeAt(source);
                }
            }
            boolean lowered = false;
            if (sharedStart > 0 && sharedStart < mergedY.size()) {
                lowered |= lowerToward(mergedY, sharedStart, -1, mergedY.get(sharedStart), fixed);
            }
            if (sharedEnd >= 0 && sharedEnd + 1 < mergedY.size()) {
                lowered |= lowerToward(mergedY, sharedEnd, 1, mergedY.get(sharedEnd), fixed);
            }
            repairLocalHeightJoins(mergedY, fixed);
            return lowered && validMergedSequence(merged, mergedY);
        }

        private RoadData createMergedRoad(OverlapWindow window, MergedPath path) {
            List<RoadSpan> spans = new ArrayList<>(
                    RoadSnapService.filterSpansByRetainedSegments(secondary.spans(), path.segments()));
            RoadSnapService.addClippedOwnerSpans(spans, secondary,
                    window.from(), window.to(), path.segments());
            RoadSnapService.addClippedOwnerSpans(spans, primary,
                    window.primaryStart(), window.primaryEnd(), path.segments());
            addNetworkReuse(spans, path.segments(), path.sharedStart(), path.sharedEnd());
            addJunctionAnchor(spans, path.segments(), Math.max(0, path.sharedStart() - 1), path.sharedStart());
            addJunctionAnchor(spans, path.segments(), path.sharedEnd(),
                    Math.min(path.segments().size() - 1, path.sharedEnd() + 1));
            RoadSnapService.LOGGER.info("【并行走廊合并完成】 "
                            + "RoadWeaver merged parallel corridor primary={} secondary={} secondaryRun={}..{} "
                            + "primaryRun={}..{} segments={}",
                    RoadShardStorage.computeFingerprint(primary), RoadShardStorage.computeFingerprint(secondary),
                    window.from(), window.to(), window.primaryStart(), window.primaryEnd(), path.segments().size());
            return new RoadData(secondary.width(), secondary.roadType(), secondary.materials(),
                    secondary.slabMaterials(), path.segments(), spans, path.targetY(),
                    secondary.ownerA2dKey(), secondary.ownerB2dKey());
        }
    }

    private record OverlapWindow(int from, int to, int primaryFrom, int primaryTo,
                                 int primaryStart, int primaryEnd) {}

    private record MergedPath(List<RoadSegmentPlacement> segments, List<Integer> targetY,
                              int sharedStart, int sharedEnd) {}

    /** 并行段拒绝原因只作诊断，历史某存档未产生候选不代表当前代码必然不工作。 */
    static void logOverlapReject(String reason,
                                         RoadData primary,
                                         RoadData secondary,
                                         int from,
                                         int to,
                                         int primaryFrom,
                                         int primaryTo) {
        if (!RoadSnapService.LOGGER.isInfoEnabled()) return;
        RoadSnapService.LOGGER.info("【并行走廊不满足条件，拒绝合并】 " + "RoadWeaver parallel corridor rejected reason={} primary={} secondary={} "
                        + "secondaryRange={}..{} primaryRange={}..{}",
                reason,
                RoadShardStorage.computeFingerprint(primary),
                RoadShardStorage.computeFingerprint(secondary),
                from, to, primaryFrom, primaryTo);
    }

    static boolean junctionNear(RoadData primary, RoadData secondary, int[] targets, int secondaryIndex) {
        if (secondaryIndex < 0 || secondaryIndex >= targets.length) return false;
        int primaryIndex = targets[secondaryIndex];
        if (primaryIndex < 0 || primaryIndex >= primary.roadSegmentList().size()) return false;
        BlockPos a = secondary.roadSegmentList().get(secondaryIndex).middlePos();
        BlockPos b = primary.roadSegmentList().get(primaryIndex).middlePos();
        if (a == null || b == null) return false;
        int distance = Math.max(Math.abs(a.getX() - b.getX()), Math.abs(a.getZ() - b.getZ()));
        return distance <= RoadConstants.MAX_CENTER_STEP
                && RoadSnapService.gradeCompatibleAtJunction(primary, primaryIndex, secondary, secondaryIndex, distance);
    }

    /** 方向以多点多数票判定并使用实际最近站映射，避免长弯道单点方向误判。 */
    static boolean parallelCorridor(RoadData secondaryRoad, int from, int to,
                                            RoadData primaryRoad, int pFrom, int pTo,
                                            int[] targets) {
        List<RoadSegmentPlacement> secondary = secondaryRoad.roadSegmentList();
        List<RoadSegmentPlacement> primary = primaryRoad.roadSegmentList();
        int secondaryCount = to - from + 1;
        int primaryCount = pTo - pFrom + 1;
        int count = Math.min(secondaryCount, primaryCount);
        if (count < RoadSnapService.OVERLAP_MERGE_MIN_RUN) return false;
        int tolerance = Math.max(0, (int) Math.floor(count * RoadSnapService.PARALLEL_CORRIDOR_OUTLIER_FRACTION));
        int stride = Math.max(1, count / RoadSnapService.PARALLEL_CORRIDOR_HEADING_SAMPLES);
        // 改走 targets（真实最近邻映射）。targets[secondaryIndex] 是
        // markSnapTargets 为每个 secondary 站点找出的空间最近 primary 站点，
        // 也是 extractRuns 划出本 run 的依据；用等比例公式配对照样是这两条路，
        // 但会把不同物理位置的站点比在一起（真机实测 91.9% 的点相距 12~22 格）。
        int outliers = 0;
        int checked = 0;
        double minDot = ConfigService.routeSettings().pathfindingCost().braidMinDirectionDot();
        int parallelVotes = 0;
        int votes = 0;
        double worstDot = 1.0D;
        for (int si = from; si <= to; si++) {
            int pi = mappedTarget(targets, si, pFrom, pTo);
            if (pi < 0) continue;
            RoadSegmentPlacement a = secondary.get(si);
            RoadSegmentPlacement b = primary.get(pi);
            if (a == null || b == null || a.middlePos() == null || b.middlePos() == null) return false;
            checked++;
            int distance = Math.max(Math.abs(a.middlePos().getX() - b.middlePos().getX()),
                    Math.abs(a.middlePos().getZ() - b.middlePos().getZ()));
            if (distance > RoadSnapService.OVERLAP_MERGE_MAX_DISTANCE
                    || !RoadSnapService.gradeCompatibleAtJunction(primaryRoad, pi, secondaryRoad, si, distance)) {
                outliers++;
                if (outliers > tolerance) {
                    RoadSnapService.LOGGER.info("【并行走廊距离不满足条件，拒绝合并】 " + "RoadWeaver parallel corridor rejected reason=not-parallel-distance "
                                    + "primary={} secondary={} secondaryRange={}..{} primaryRange={}..{} "
                                    + "outliers={} tolerance={} checked={} sampleDistance={}",
                            RoadShardStorage.computeFingerprint(primaryRoad),
                            RoadShardStorage.computeFingerprint(secondaryRoad),
                            from, to, pFrom, pTo, outliers, tolerance, checked, distance);
                    return false;
                }
            }
            // 方向投票：按站间隔取样，用同一套 targets 映射。
            if ((si - from) % stride == 0) {
                double[] aDir = RoadSnapService.segmentDirection(secondary, si);
                double[] bDir = RoadSnapService.segmentDirection(primary, pi);
                if (aDir != null && bDir != null) {
                    votes++;
                    double dot = Math.abs(aDir[0] * bDir[0] + aDir[1] * bDir[1]);
                    worstDot = Math.min(worstDot, dot);
                    if (dot >= minDot) parallelVotes++;
                }
            }
        }
        if (checked == 0) return false;
        boolean accepted = votes == 0 || parallelVotes * 2 >= votes;
        // 原走廊是否缠绕交由接驳候选筛选，不在方向投票中提前结束整条接路链。
        if (!accepted) {
            RoadSnapService.LOGGER.info("【并行走廊采样方向不满足条件，拒绝合并】 " + "RoadWeaver parallel corridor rejected reason=not-parallel-samples "
                            + "primary={} secondary={} secondaryRange={}..{} primaryRange={}..{} "
                            + "votes={}/{} worstDot={} checked={}",
                    RoadShardStorage.computeFingerprint(primaryRoad),
                    RoadShardStorage.computeFingerprint(secondaryRoad),
                    from, to, pFrom, pTo,
                    parallelVotes, votes, String.format("%.3f", worstDot), checked);
        }
        return accepted;
    }

    /**
     * 取 secondary 站点在 primary 上的映射索引。
     * 优先用 markSnapTargets 的真实最近邻结果；缺失时退化为所在 run 内的等比例位置，
     * 保证边界站仍有定义（run 的两端来自 corridorBoundaryNear，本身就是合法的映射）。
     */
    static int mappedTarget(int[] targets, int secondaryIndex, int pFrom, int pTo) {
        if (targets != null && secondaryIndex >= 0 && secondaryIndex < targets.length) {
            int mapped = targets[secondaryIndex];
            if (mapped >= 0) return mapped;
        }
        return -1;
    }

    /**
     * 0.8.409 麻花检测：两条路在某个重叠 run 内方向「近平行」（点积落在危险区）却无法
     * 被 {@link #parallelCorridor} 合并时，它们的并排重叠就是麻花。丁字/十字（方向接近
     * 正交，点积低）不算麻花。
     *
     * <p>判定：对每个 run 的 sampled 站，算 secondary 与 primary 的方向点积，取最小点积
     * {@code worstDot}。当 {@code worstDot} 落在 [braidMinDirectionDot, braidNearParallelDot]
     * 区间（近平行危险区）时，该 run 是麻花。点积 < minDot（正交）或 > nearParallelDot
     * （明确平行、parallelCorridor 会合并）都不算麻花。</p>
     */
    static boolean detectsBraid(RoadData primary, RoadData secondary,
                                        int[] targets, List<int[]> runs) {
        if (primary == null || secondary == null || targets == null || runs == null || runs.isEmpty()) {
            return false;
        }
        PathfindingCostConfig cfg = ConfigService.routeSettings().pathfindingCost();
        double minDot = cfg.braidMinDirectionDot();
        double nearParallelDot = cfg.braidNearParallelDot();
        List<RoadSegmentPlacement> sec = secondary.roadSegmentList();
        List<RoadSegmentPlacement> pri = primary.roadSegmentList();
        if (sec == null || pri == null) return false;
        for (int[] run : runs) {
            if (run == null || run.length < 2) continue;
            int from = Math.max(0, run[0]);
            int to = Math.min(sec.size() - 1, run[1]);
            if (to - from + 1 < RoadSnapService.OVERLAP_MERGE_MIN_RUN) continue;
            int stride = Math.max(1, (to - from + 1) / RoadSnapService.PARALLEL_CORRIDOR_HEADING_SAMPLES);
            int samples = 0;
            double worstDot = 1.0D;
            for (int si = from; si <= to; si++) {
                int pi = mappedTarget(targets, si, -1, -1);
                if (pi < 0) continue;
                if ((si - from) % stride != 0) continue;
                double[] aDir = RoadSnapService.segmentDirection(sec, si);
                double[] bDir = RoadSnapService.segmentDirection(pri, pi);
                if (aDir == null || bDir == null) continue;
                samples++;
                double dot = Math.abs(aDir[0] * bDir[0] + aDir[1] * bDir[1]);
                worstDot = Math.min(worstDot, dot);
            }
            if (samples == 0) continue;
            // 近平行危险区：方向点积高到不该是丁字，但平行合并没有成功。
            if (worstDot >= minDot && worstDot <= nearParallelDot) {
                return true;
            }
        }
        return false;
    }

    static boolean rangeHasSpecial(boolean[] mask, int from, int to) {
        if (mask == null) return false;
        for (int i = Math.max(0, from); i <= Math.min(mask.length - 1, to); i++) if (mask[i]) return true;
        return false;
    }

    /** 在给定区间选出最长的未受阻连续子段。 */
    static int[] longestUnblockedSubRun(int from, int to, int[] targets,
                                                boolean[] priBlocked, boolean[] secBlocked) {
        int bestStart = -1;
        int bestEnd = -1;
        int start = -1;
        int previousTarget = -1;
        /** 站号单调方向只在当前窗口确定：升序、降序与未定分开，避免沿用其他窗口方向。 */
        int direction = 0;
        for (int i = from; i <= to; i++) {
            boolean blocked = (secBlocked != null && i < secBlocked.length && secBlocked[i]);
            int target = (targets != null && i < targets.length) ? targets[i] : -1;
            if (target < 0) blocked = true;
            if (!blocked && priBlocked != null && target < priBlocked.length && priBlocked[target]) blocked = true;
            if (!blocked && start >= 0 && previousTarget >= 0 && target != previousTarget) {
                int step = target > previousTarget ? 1 : -1;
                if (direction == 0) {
                    direction = step;
                } else if (step != direction) {
                    // 折返会让拼接走廊形成之字抖动。
                    blocked = true;
                }
            }
            if (blocked) {
                if (start >= 0 && i - 1 - start > bestEnd - bestStart) {
                    bestStart = start;
                    bestEnd = i - 1;
                }
                start = -1;
                previousTarget = -1;
                direction = 0;
                continue;
            }
            if (start < 0) start = i;
            previousTarget = target;
        }
        if (start >= 0 && to - start > bestEnd - bestStart) {
            bestStart = start;
            bestEnd = to;
        }
        if (bestStart < 0 || bestEnd - bestStart + 1 < RoadSnapService.OVERLAP_MERGE_MIN_RUN) return null;
        return new int[]{bestStart, bestEnd};
    }

    static void appendRange(RoadData road, int from, int to,
                                    List<RoadSegmentPlacement> segments, List<Integer> targetY) {
        int start = Math.max(0, from);
        int end = Math.min(road.roadSegmentList().size(), to);
        for (int i = start; i < end; i++) {
            segments.add(road.roadSegmentList().get(i));
            targetY.add(EndpointApproachConnector.targetAt(road, i));
        }
    }

    static void appendDirected(RoadData road, int from, int to,
                                       List<RoadSegmentPlacement> segments, List<Integer> targetY) {
        int step = from <= to ? 1 : -1;
        for (int i = from; ; i += step) {
            segments.add(road.roadSegmentList().get(i));
            targetY.add(EndpointApproachConnector.targetAt(road, i));
            if (i == to) break;
        }
    }

    /** 同列相邻站保留首站，并返回原站到新站的映射，供借道和锚点同步重绑。 */
    static int[] removeConsecutiveDuplicateCenters(List<RoadSegmentPlacement> segments,
                                                   List<Integer> targetY) {
        int[] mapping = new int[segments.size()];
        int retained = 0;
        for (int i = 0; i < mapping.length; i++) {
            BlockPos current = segments.get(i).middlePos();
            BlockPos previous = retained == 0 ? null : segments.get(retained - 1).middlePos();
            if (previous == null || current == null || previous.getX() != current.getX()
                    || previous.getZ() != current.getZ()) {
                segments.set(retained, segments.get(i));
                targetY.set(retained, targetY.get(i));
                retained++;
            }
            mapping[i] = retained - 1;
        }
        segments.subList(retained, segments.size()).clear();
        targetY.subList(retained, targetY.size()).clear();
        return mapping;
    }

    static boolean validMergedSequence(List<RoadSegmentPlacement> segments, List<Integer> targetY) {
        if (segments.size() < RoadSnapService.MIN_RUN || segments.size() != targetY.size()) return false;
        int heightStepExceptions = 0;
        for (int i = 1; i < segments.size(); i++) {
            BlockPos a = segments.get(i - 1).middlePos();
            BlockPos b = segments.get(i).middlePos();
            if (a == null || b == null || (a.getX() == b.getX() && a.getZ() == b.getZ())
                    || Math.max(Math.abs(a.getX() - b.getX()), Math.abs(a.getZ() - b.getZ())) > RoadConstants.MAX_CENTER_STEP) return false;
            if (Math.abs(targetY.get(i) - targetY.get(i - 1)) > RoadConstants.MAX_HEIGHT_STEP
                    && ++heightStepExceptions > RoadConstants.MAX_HEIGHT_STEP_EXCEPTIONS) return false;
        }
        return true;
    }

    /** 借来的整段主路、原路端点及桥隧锁高站保持原值，仅修普通接入路面。 */
    static boolean repairMergedSequence(RoadData primary, RoadData secondary,
            List<RoadSegmentPlacement> segments, List<Integer> targetY) {
        var protectedStations = new java.util.IdentityHashMap<RoadSegmentPlacement, Boolean>();
        for (var station : primary.roadSegmentList()) protectedStations.put(station, true);
        var masks = net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks.of(secondary, 0);
        for (int i = 0; i < secondary.roadSegmentList().size(); i++) {
            if (i == 0 || i == secondary.roadSegmentList().size() - 1 || masks.fixedGradeAt(i))
                protectedStations.put(secondary.roadSegmentList().get(i), true);
        }
        boolean[] fixed = new boolean[segments.size()];
        for (int i = 0; i < fixed.length; i++) fixed[i] = protectedStations.containsKey(segments.get(i));
        repairLocalHeightJoins(targetY, fixed);
        return validMergedSequence(segments, targetY);
    }

    static boolean corridorBoundaryNear(RoadData primary, RoadData secondary,
                                                int[] targets, int secondaryIndex) {
        if (secondaryIndex < 0 || secondaryIndex >= targets.length) return false;
        int primaryIndex = targets[secondaryIndex];
        if (primaryIndex < 0 || primaryIndex >= primary.roadSegmentList().size()) return false;
        BlockPos a = secondary.roadSegmentList().get(secondaryIndex).middlePos();
        BlockPos b = primary.roadSegmentList().get(primaryIndex).middlePos();
        if (a == null || b == null) return false;
        int distance = Math.max(Math.abs(a.getX() - b.getX()), Math.abs(a.getZ() - b.getZ()));
        return distance <= RoadSnapService.MAX_APPROACH_CONNECTOR_DISTANCE
                && RoadSnapService.gradeCompatibleAtJunction(primary, primaryIndex, secondary, secondaryIndex, distance);
    }

    /** 对替换接缝执行局部高程修复。 */
    static void repairLocalHeightJoins(List<Integer> targetY) {
        repairLocalHeightJoins(targetY, null);
    }

    /** 锁高站不随顺序扫描被拖动，反向再扫一次允许接入侧朝固定接点平顺收口。 */
    static void repairLocalHeightJoins(List<Integer> targetY, boolean[] fixed) {
        if (targetY == null || targetY.size() < 2) return;
        for (int direction : fixed == null ? new int[]{1} : new int[]{1, -1}) {
            for (int i = direction > 0 ? 1 : targetY.size() - 2;
                    i >= 0 && i < targetY.size(); i += direction) {
                if (fixed != null && fixed[i]) continue;
                Integer previous = targetY.get(i - direction);
                Integer current = targetY.get(i);
                if (previous == null || current == null) continue;
                long delta = (long) current - previous;
                if (Math.abs(delta) == RoadConstants.MAX_HEIGHT_STEP + 1)
                    targetY.set(i, previous + Long.signum(delta));
            }
        }
    }

    /** 从锚点向外只降低普通路面，既有跨度及端点保持原高程，候选仍由整路接续检查决定。 */
    static boolean lowerToward(List<Integer> targetY, int anchorIndex, int step, int seatY, boolean[] fixed) {
        if (targetY == null || step == 0) return false;
        boolean changed = false;
        for (int distance = 1, index = anchorIndex + step;
             index >= 0 && index < targetY.size();
             distance++, index += step) {
            Integer current = targetY.get(index);
            if (current == null) break;
            int ceiling = seatY + distance;
            if (current > ceiling) {
                if (fixed[index]) return false;
                targetY.set(index, ceiling);
                changed = true;
            }
        }
        return changed;
    }

    static void addJunctionAnchor(List<RoadSpan> spans, List<RoadSegmentPlacement> segments, int a, int b) {
        if (a < 0 || b < 0 || a >= segments.size() || b >= segments.size()) return;
        BlockPos first = segments.get(a).middlePos();
        BlockPos second = segments.get(b).middlePos();
        if (first != null && second != null) spans.add(new RoadSpan(first, second, SpanType.JUNCTION_ANCHOR));
    }

    static void addNetworkReuse(List<RoadSpan> spans, List<RoadSegmentPlacement> segments, int a, int b) {
        if (a < 0 || b < 0 || a >= segments.size() || b >= segments.size() || a == b) return;
        BlockPos first = segments.get(a).middlePos();
        BlockPos second = segments.get(b).middlePos();
        if (first != null && second != null) spans.add(new RoadSpan(first, second, SpanType.NETWORK_REUSE));
    }

    /** 按共享施工掩码排除桥涵、隧道、已有借道和保护缺口，普通走廊仅在剩余站间替换。 */
    static boolean[] mergeBlockedSpanMask(RoadData road) {
        var masks = net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks.of(road, 0);
        boolean[] blocked = new boolean[masks.size()];
        for (int i = 0; i < blocked.length; i++) {
            blocked[i] = masks.preserveGradeAt(i) || masks.protectedGapAt(i)
                    || masks.networkReuseAt(i) || masks.tunnelAt(i);
        }
        return blocked;
    }
}
