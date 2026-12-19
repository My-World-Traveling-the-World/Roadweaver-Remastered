/* 文件职责：路口修剪 —— 副线接到主线后，把多余的头尾裁掉、把跨度标记搬对。 */
package net.shiroha233.roadweaver.pathlogic.postprocess;
import net.shiroha233.roadweaver.pathlogic.postprocess.RoadSnapService.JunctionCandidate;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 按实际可通行的主路铺面裁切次路重复头尾，同步保留目标高程与跨度端点。 */
public final class JunctionTrimOps {
    public static RoadData tryConnect(RoadData primary,
                                       SegmentGrid primaryGrid,
                                       boolean[] primarySpecial,
                                       RoadData secondary) {
        List<RoadSegmentPlacement> secSegs = secondary.roadSegmentList();
        List<RoadSegmentPlacement> priSegs = primary.roadSegmentList();
        int n = secSegs.size();

        boolean[] secondarySpecial = RoadSnapService.junctionBlockedSpanMask(secondary);
        int[] snapTarget = EndpointConnectOps.markSnapTargets(primary, secondary, secSegs, priSegs, primaryGrid);
        List<int[]> runs = RoadSnapService.extractRuns(snapTarget, n);
        List<int[]> junctionRuns = RoadSnapService.extractJunctionRuns(primary, secondary, snapTarget);
        long sharedOwner = secondary.sharedOwnerWith(primary);
        var endpoints = new EndpointConnectOps.EndpointConnections(
                primary, primarySpecial, secondary, secondarySpecial, snapTarget, runs);
        List<ConnectionOption> options = new ArrayList<>();

        // 原稿近平行不能提前否决所有接法，先尝试共用走廊与端点接驳。
        boolean rejectBraid = !ConfigService.routeSettings().pathfindingCost().braidAllowParallelOverlap()
                && NetworkReuseMerger.detectsBraid(primary, secondary, snapTarget, runs);

        addConnectionOption(options, "endpoint-corridor",
                EndpointConnectOps.tryAbsorbEndpointCorridor(primary, secondary, snapTarget, runs), secondary);
        addConnectionOption(options, "two-junctions",
                NetworkReuseMerger.tryReuseBetweenTwoJunctions(primary, secondary, snapTarget, junctionRuns), secondary);
        if (sharedOwner != RoadData.NO_OWNER_2D) {
            boolean sharedAtStart = secondary.ownerA2dKey() == sharedOwner
                    && secondary.ownerB2dKey() != sharedOwner;
            boolean sharedAtEnd = secondary.ownerB2dKey() == sharedOwner
                    && secondary.ownerA2dKey() != sharedOwner;
            if (sharedAtStart || sharedAtEnd) {
                RoadData sharedEndpointCandidate = endpoints.connect(sharedAtStart, sharedOwner,
                        sharedAtStart == (primary.ownerA2dKey() == sharedOwner
                                && primary.ownerB2dKey() != sharedOwner));
                addConnectionOption(options, "shared-endpoint", sharedEndpointCandidate, secondary);
            }
        }

        // 次路端点实际贴合任何已完成主路时均可形成T形接驳，不要求两路共有结构所有者。

        RoadData atStart = endpoints.connect(true, RoadData.NO_OWNER_2D, null);
        RoadData atEnd = endpoints.connect(false, RoadData.NO_OWNER_2D, null);
        RoadData overlap = NetworkReuseMerger.tryMergeOverlappingRun(primary, secondary, snapTarget, runs);
        addConnectionOption(options, "spatial-start", atStart, secondary);
        addConnectionOption(options, "spatial-end", atEnd, secondary);
        addConnectionOption(options, "parallel-overlap", overlap, secondary);
        addConnectionOption(options, "two-approaches",
                NetworkReuseMerger.tryReuseBetweenTwoApproaches(primary, secondary, snapTarget, runs), secondary);

        ConnectionOption best = null;
        for (ConnectionOption option : options) {
            if (rejectBraid && stillBraided(primary, primaryGrid, option.road())) continue;
            if (best == null || option.betterThan(best)) best = option;
        }
        if (best == null) return null;
        RoadSnapService.LOGGER.info("【已选取路口吸附候选】 " + "RoadWeaver selected snap candidate mode={} primary={} secondary={} "
                        + "constructionLength={} -> {} reuseStations={} segments={}->{}",
                best.mode(), RoadShardStorage.computeFingerprint(primary),
                RoadShardStorage.computeFingerprint(secondary),
                ordinaryConstructionLength(secondary), best.constructionLength(),
                best.reuseStations(), secondary.roadSegmentList().size(),
                best.road().roadSegmentList().size());
        RoadData trimmed = trimSecondaryTailAtJunction(primary, best.road(), best.mode());
        RoadData result = trimmed == null ? best.road() : trimmed;
        RoadData headTrimmed = trimSecondaryHeadAtJunction(primary, result);
        return headTrimmed == null ? result : headTrimmed;
    }

    /** 只拒绝修复后仍存在的缠绕，允许已解决重叠的候选继续参与接路选择。 */
    private static boolean stillBraided(RoadData primary, SegmentGrid grid, RoadData candidate) {
        var stations = candidate.roadSegmentList();
        var targets = EndpointConnectOps.markSnapTargets(primary, candidate, stations,
                primary.roadSegmentList(), grid);
        return NetworkReuseMerger.detectsBraid(primary, candidate, targets,
                RoadSnapService.extractRuns(targets, stations.size()));
    }

    /** 头部裁剪的重合容差（格）。真机共享端点那对相差 1~2 格。 */
    public static final int HEAD_TRIM_TOLERANCE = 2;

    /**
     * 共享端点合并后，secondary 的<b>头部</b>仍可能有一整段贴在 primary
     * 走廊上，而合并只把"交汇锚点之后"标成 NETWORK_REUSE，于是地图把两段都画出来、
     * 施工也铺两遍（真机 (992,-1024)↔(1425,-1179) 与 (1280,-352)↔(992,-1024)：
     * A 的前 20 站与 B 的尾部只差 1 格，图上就是村口那处交叉扭曲）。
     *
     * <p>做法与既有的 {@link #trimSecondaryTailAtJunction} 对称：从头开始吃掉
     * "落在 primary 走廊内（切比雪夫距离 ≤ {@value #HEAD_TRIM_TOLERANCE}）且不是任何
     * span 端点"的连续站点，剩下的站点、targetY、span 一起重建；裁完必须能通过
     * {@link RoadDataValidator#validateFinalRoad}，否则返回 null 让调用方保留原样。</p>
     *
     * <p>不改变合并方案的选择，只清理已经重合的头部——因此不会影响其它路的合并结果。</p>
     */
    public static RoadData trimSecondaryHeadAtJunction(RoadData primary, RoadData candidate) {
        if (primary == null || candidate == null) return null;
        List<RoadSegmentPlacement> priSegs = primary.roadSegmentList();
        List<RoadSegmentPlacement> secSegs = candidate.roadSegmentList();
        if (priSegs == null || secSegs == null || secSegs.size() < 7) return null;

        Map<Long, Set<Integer>> primaryStations = physicalHeights(primary);
        if (primaryStations.isEmpty()) return null;

        var indices = RoadSnapService.roadIndex(candidate).stations;
        int n = secSegs.size();
        int firstEndpoint = n;
        for (RoadSpan span : candidate.spans()) {
            Integer start = indices.find(span.start());
            Integer end = indices.find(span.end());
            if (start == null || end == null) return null;
            firstEndpoint = Math.min(firstEndpoint, Math.min(start, end));
        }

        int head = 0;
        while (head < firstEndpoint) {
            RoadSegmentPlacement station = secSegs.get(head);
            if (station == null || station.middlePos() == null) break;
            BlockPos pos = station.middlePos();
            if (!touchesPrimary(primaryStations, pos, candidate.targetY().get(head), HEAD_TRIM_TOLERANCE)) break;
            head++;
        }
        // 保留最后一个贴主路的站作为接点，不能从已经离开主路的站开始裁后路线。
        head--;
        if (head < 1 || n - head < 5) return null;

        // 已在最早的跨度端点之前停止，全部跨度仍在保留区间内。
        List<RoadSpan> retainedSpans = new ArrayList<>(candidate.spans());
        List<RoadSegmentPlacement> retainedSegments = new ArrayList<>(secSegs.subList(head, n));
        List<Integer> retainedTargetY = new ArrayList<>(candidate.targetY().subList(head, n));
        retainedSpans.add(new RoadSpan(retainedSegments.getFirst().middlePos(),
                retainedSegments.get(Math.min(RoadSnapService.JUNCTION_ANCHOR_SEGMENTS, retainedSegments.size() - 1)).middlePos(),
                SpanType.JUNCTION_ANCHOR));
        RoadData trimmed = new RoadData(candidate.width(), candidate.roadType(),
                candidate.materials(), candidate.slabMaterials(),
                retainedSegments, List.copyOf(retainedSpans), retainedTargetY,
                candidate.ownerA2dKey(), candidate.ownerB2dKey());
        RoadDataValidator.ValidationResult validation = RoadDataValidator.validateFinalRoad(trimmed);
        if (!validation.valid()) {
            RoadSnapService.LOGGER.warn("【裁切结果无效，保留次路头段】 " + "RoadWeaver kept secondary head: trimmed route failed validation reason={} index={} pos={} detail={} "
                            + "primary={} secondary={} head={}",
                    validation.reason(), validation.index(), validation.position(), validation.detail(),
                    RoadShardStorage.computeFingerprint(primary),
                    RoadShardStorage.computeFingerprint(candidate), head);
            return null;
        }
        BlockPos startPos = retainedSegments.get(0).middlePos();
        RoadSnapService.LOGGER.info("【次路头段已裁至路口】 " + "RoadWeaver trimmed secondary head at junction primary={} secondary={} "
                        + "start=({},{}) segments={} -> {}",
                RoadShardStorage.computeFingerprint(primary),
                RoadShardStorage.computeFingerprint(candidate),
                startPos.getX(), startPos.getZ(), n, retainedSegments.size());
        return trimmed;
    }

    /** 只收集主路实际承担施工的路面，同列上下层分别保留。 */
    private static Map<Long, Set<Integer>> physicalHeights(RoadData primary) {
        var heights = new HashMap<Long, Set<Integer>>();
        var masks = net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks.of(primary, 0);
        for (int i = 0; i < primary.roadSegmentList().size(); i++) {
            if (masks.networkReuseAt(i) || masks.protectedGapAt(i)) continue;
            var station = primary.roadSegmentList().get(i);
            heights.computeIfAbsent(RoadSnapService.xzKey(station.middlePos()), ignored -> new HashSet<>())
                    .add(primary.targetY().get(i));
        }
        return heights;
    }

    /** 近邻平面重合且台阶可通行时才裁掉重复施工段。 */
    private static boolean touchesPrimary(Map<Long, Set<Integer>> heights, BlockPos pos, int targetY, int tolerance) {
        for (int dx = -tolerance; dx <= tolerance; dx++) {
            for (int dz = -tolerance; dz <= tolerance; dz++) {
                var values = heights.get(RoadSnapService.xzKey(pos.offset(dx, 0, dz)));
                if (values != null && values.stream().anyMatch(y -> Math.abs((long) y - targetY) <= 1)) return true;
            }
        }
        return false;
    }

    /** 只有端点吸附模式裁尾，共用中段模式保留离开主路后的次路尾部。 */
    public static boolean isEndpointAttachmentMode(String mode) {
        return "spatial-start".equals(mode) || "spatial-end".equals(mode)
                || "shared-endpoint".equals(mode) || "endpoint-corridor".equals(mode);
    }

    /** 按实际交汇站点裁去次路重复尾段并保留连接元数据。 */
    public static RoadData trimSecondaryTailAtJunction(RoadData primary, RoadData candidate, String mode) {
        if (primary == null || candidate == null || !isEndpointAttachmentMode(mode)) return null;
        List<RoadSegmentPlacement> priSegs = primary.roadSegmentList();
        List<RoadSegmentPlacement> secSegs = candidate.roadSegmentList();
        if (priSegs == null || secSegs == null || secSegs.size() < 5) return null;
        Map<Long, Set<Integer>> primaryStations = physicalHeights(primary);
        int n = secSegs.size();
        int junction = n;
        while (junction - 1 >= 0) {
            RoadSegmentPlacement station = secSegs.get(junction - 1);
            if (station == null || station.middlePos() == null
                    || !touchesPrimary(primaryStations, station.middlePos(), candidate.targetY().get(junction - 1), 0)) {
                break;
            }
            junction--;
        }
        // 末端没有主路重叠或只剩一个接点时，无须裁切。

        if (junction >= n - 1) return null;
        // 保留已被其他道路使用的锚点和完整借道区间，锚点之后仍可裁去重复铺面。
        var indices = RoadSnapService.roadIndex(candidate).stations;
        for (RoadSpan span : candidate.spans()) {
            if (span.type() != SpanType.NETWORK_REUSE && span.type() != SpanType.JUNCTION_ANCHOR
                    && span.type() != SpanType.TUNNEL_JUNCTION) continue;
            Integer start = indices.find(span.start());
            Integer end = indices.find(span.end());
            if (start == null || end == null) return null;
            junction = Math.max(junction, Math.max(start, end));
            if (junction == n - 1) return null;
        }
        if (junction + 1 < 5) {
            RoadSnapService.LOGGER.warn("【裁切后站数不足，保留次路尾段】 " + "RoadWeaver kept secondary tail: trimming would leave too few segments "
                            + "primary={} secondary={} junction={} segments={}",
                    RoadShardStorage.computeFingerprint(primary),
                    RoadShardStorage.computeFingerprint(candidate), junction, n);
            return null;
        }
        List<RoadSegmentPlacement> retainedSegments = new ArrayList<>(secSegs.subList(0, junction + 1));
        List<Integer> retainedTargetY = new ArrayList<>(candidate.targetY().subList(0, junction + 1));
        RoadData trimmed = new RoadData(candidate.width(), candidate.roadType(),
                candidate.materials(), candidate.slabMaterials(),
                retainedSegments, retainSpans(candidate, 0, junction + 1), retainedTargetY,
                candidate.ownerA2dKey(), candidate.ownerB2dKey());
        RoadDataValidator.ValidationResult trimmedValidation =
                RoadDataValidator.validateFinalRoad(trimmed);
        if (!trimmedValidation.valid()) {
            RoadSnapService.LOGGER.warn("【裁切结果无效，保留次路尾段】 " + "RoadWeaver kept secondary tail: trimmed route failed validation reason={} index={} pos={} detail={} "
                            + "primary={} secondary={} junction={}",
                    trimmedValidation.reason(), trimmedValidation.index(),
                    trimmedValidation.position(), trimmedValidation.detail(),
                    RoadShardStorage.computeFingerprint(primary),
                    RoadShardStorage.computeFingerprint(candidate), junction);
            return null;
        }
        BlockPos junctionPos = retainedSegments.get(retainedSegments.size() - 1).middlePos();
        RoadSnapService.LOGGER.info("【次路尾段已裁至路口】 " + "RoadWeaver trimmed secondary tail at junction primary={} secondary={} "
                        + "junction=({},{}) segments={} -> {}",
                RoadShardStorage.computeFingerprint(primary),
                RoadShardStorage.computeFingerprint(candidate),
                junctionPos.getX(), junctionPos.getZ(), n, retainedSegments.size());
        return trimmed;
    }

    /** 按原站号与保留区间求交，保留跨度方向和实际层高。调用方按同一区间截取站点与目标高度。 */
    public static List<RoadSpan> retainSpans(RoadData road, int from, int toExclusive) {
        if (road.spans().isEmpty()) return List.of();
        var indices = RoadSnapService.roadIndex(road).stations;
        var segments = road.roadSegmentList();
        List<RoadSpan> result = new ArrayList<>();
        for (var span : road.spans()) {
            Integer start = indices.find(span.start());
            Integer end = indices.find(span.end());
            if (start == null || end == null) continue;
            int first = Math.max(from, Math.min(start, end));
            int last = Math.min(toExclusive - 1, Math.max(start, end));
            if (first > last) continue;
            BlockPos left = segments.get(first).middlePos();
            BlockPos right = segments.get(last).middlePos();
            result.add(start <= end ? span.retainedBetween(left, right) : span.retainedBetween(right, left));
        }
        return result;
    }

    public static void addConnectionOption(List<ConnectionOption> options,
                                            String mode,
                                            RoadData candidate,
                                            RoadData secondary) {
        if (candidate == null || candidate.equals(secondary)) return;
        RoadData normalized = RoadSnapService.deduplicateExactSpans(candidate);
        RoadDataValidator.ValidationResult validation = RoadDataValidator.validateFinalRoad(normalized);
        if (!validation.valid()) {
            RoadSnapService.LOGGER.debug("【路口吸附候选数据无效，拒绝该候选】 " + "RoadWeaver rejected snap option mode={} reason={} index={} pos={} detail={}",
                    mode, validation.reason(), validation.index(), validation.position(), validation.detail());
            return;
        }
        // 长度用于同等复用条件下的排序，允许为接坡或绕障增加施工里程。
        options.add(new ConnectionOption(mode, normalized,
                ordinaryConstructionLength(normalized), networkReuseStationCount(normalized)));
    }

    /** 记录合流坐标及双方目标高程，便于定位路口错台；不以日志替代实际坡差校验。 */
    public static void logJunctionConnection(RoadData primary, RoadData secondary,
                                              JunctionCandidate junction,
                                              boolean sharedAtStart) {
        if (primary == null || secondary == null || junction == null) return;
        BlockPos priPos = null;
        BlockPos secPos = null;
        if (primary.roadSegmentList() != null && junction.primaryIndex() >= 0
                && junction.primaryIndex() < primary.roadSegmentList().size()) {
            RoadSegmentPlacement p = primary.roadSegmentList().get(junction.primaryIndex());
            if (p != null) priPos = p.middlePos();
        }
        if (secondary.roadSegmentList() != null && junction.secondaryIndex() >= 0
                && junction.secondaryIndex() < secondary.roadSegmentList().size()) {
            RoadSegmentPlacement s = secondary.roadSegmentList().get(junction.secondaryIndex());
            if (s != null) secPos = s.middlePos();
        }
        int priY = EndpointApproachConnector.targetAt(primary, junction.primaryIndex());
        int secY = EndpointApproachConnector.targetAt(secondary, junction.secondaryIndex());
        RoadSnapService.LOGGER.info("【路口接线位置与道路高度差】 " + "RoadWeaver junction+connect primary={} secondary={} junction=({},{}) "
                        + "idx={}/{} roadY={}->{} delta={} side={}",
                RoadShardStorage.computeFingerprint(primary),
                RoadShardStorage.computeFingerprint(secondary),
                priPos == null ? "?" : priPos.getX() + "," + priPos.getZ(),
                secPos == null ? "?" : secPos.getX() + "," + secPos.getZ(),
                junction.primaryIndex(), junction.secondaryIndex(),
                priY, secY, Math.abs(priY - secY), sharedAtStart ? "start" : "end");
    }

    public static double ordinaryConstructionLength(RoadData road) {
        if (road == null || road.roadSegmentList() == null) return Double.POSITIVE_INFINITY;
        boolean[] reused = spanMask(road, SpanType.NETWORK_REUSE);
        double length = 0.0D;
        for (int i = 1; i < road.roadSegmentList().size(); i++) {
            BlockPos previous = road.roadSegmentList().get(i - 1).middlePos();
            BlockPos current = road.roadSegmentList().get(i).middlePos();
            if (previous == null || current == null) return Double.POSITIVE_INFINITY;
            if (reused[i - 1] && reused[i]) continue;
            length += Math.hypot(current.getX() - previous.getX(), current.getZ() - previous.getZ());
        }
        return length;
    }

    public static int networkReuseStationCount(RoadData road) {
        boolean[] reused = spanMask(road, SpanType.NETWORK_REUSE);
        int count = 0;
        for (boolean value : reused) if (value) count++;
        return count;
    }

    /** 只读复用按路缓存掩码，禁止调用方改写共享数组。 */
    public static boolean[] spanMask(RoadData road, SpanType type) {
        if (road == null || type == null) return new boolean[0];
        return RoadSnapService.roadIndex(road).spanMask(type);
    }
}
