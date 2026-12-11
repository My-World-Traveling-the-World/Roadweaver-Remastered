/* 文件职责：组织端点候选搜索、接锚拼接与整段走廊吸收。 */
package net.shiroha233.roadweaver.pathlogic.postprocess;
import net.shiroha233.roadweaver.pathlogic.postprocess.RoadSnapService.AnchorPlan;
import net.shiroha233.roadweaver.pathlogic.postprocess.RoadSnapService.JunctionCandidate;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 选择端点接点并构造次路接驳候选，复用主路锚段时同步生成借道跨度。
 * 整段走廊吸收分别核对边界、目标主路站索引的单调性和双路覆盖范围。
 * 候选使用独立站序与高程序列，接纳及主次路共同提交由路口协调器管理。
 */
public final class EndpointConnectOps {
    public static RoadData tryAbsorbEndpointCorridor(RoadData primary,
                                                      RoadData secondary,
                                                      int[] targets,
                                                      List<int[]> runs) {
        if (primary == null || secondary == null || targets == null || runs == null
                || secondary.roadSegmentList().size() < RoadSnapService.OVERLAP_MERGE_MIN_RUN) return null;
        List<RoadSegmentPlacement> pri = primary.roadSegmentList();
        List<RoadSegmentPlacement> sec = secondary.roadSegmentList();
        int[] corridor = null;
        for (int[] run : runs) {
            if (run != null && run.length >= 2
                    && run[0] <= RoadSnapService.ENDPOINT_RUN_MAX_OFFSET
                    && run[1] >= sec.size() - 1 - RoadSnapService.ENDPOINT_RUN_MAX_OFFSET) {
                corridor = run;
                break;
            }
        }
        if (corridor == null) return null;

        int secFrom = Math.max(0, corridor[0]);
        int secTo = Math.min(sec.size() - 1, corridor[1]);
        int primaryFrom = targets[secFrom];
        int primaryTo = targets[secTo];
        if (primaryFrom < 0 || primaryTo < 0 || primaryFrom == primaryTo
                || !monotonicTargetRun(targets, secFrom, secTo, Integer.signum(primaryTo - primaryFrom))) {
            return null;
        }

        boolean[] primaryBlocked = RoadSnapService.junctionBlockedSpanMask(primary);
        boolean[] secondaryBlocked = RoadSnapService.junctionBlockedSpanMask(secondary);
        if (!endpointCorridorBoundaryCompatible(
                primary, primaryFrom, primaryBlocked, secondary, secFrom, secondaryBlocked)
                || !endpointCorridorBoundaryCompatible(
                primary, primaryTo, primaryBlocked, secondary, secTo, secondaryBlocked)) return null;

        int primaryCount = Math.abs(primaryTo - primaryFrom) + 1;
        int secondaryCount = secTo - secFrom + 1;
        if (primaryCount < RoadSnapService.OVERLAP_MERGE_MIN_RUN
                || primaryCount > secondaryCount * 2 + RoadSnapService.SNAP_THRESHOLD * 2
                || !corridorCoverageCompatible(primary, primaryFrom, primaryTo, secondary)) return null;

        List<RoadSegmentPlacement> merged = new ArrayList<>();
        List<Integer> mergedY = new ArrayList<>();
        NetworkReuseMerger.appendRange(secondary, 0, secFrom + 1, merged, mergedY);

        boolean startExact = sameCenter(
                sec.get(secFrom).middlePos(), pri.get(primaryFrom).middlePos());
        if (startExact) {
            merged.removeLast();
            mergedY.removeLast();
        } else if (!EndpointApproachConnector.appendApproachConnector(merged, mergedY, secondary.width(),
                pri.get(primaryFrom), EndpointApproachConnector.targetAt(primary, primaryFrom))) {
            return null;
        }

        int reuseStart = merged.size();
        NetworkReuseMerger.appendDirected(primary, primaryFrom, primaryTo, merged, mergedY);
        int reuseEnd = merged.size() - 1;

        boolean endExact = sameCenter(
                pri.get(primaryTo).middlePos(), sec.get(secTo).middlePos());
        if (endExact) {
            NetworkReuseMerger.appendRange(secondary, secTo + 1, sec.size(), merged, mergedY);
        } else {
            if (!EndpointApproachConnector.appendApproachConnector(merged, mergedY, secondary.width(),
                    sec.get(secTo), EndpointApproachConnector.targetAt(secondary, secTo))) return null;
            NetworkReuseMerger.appendRange(secondary, secTo, sec.size(), merged, mergedY);
        }
        int[] stationMap = NetworkReuseMerger.removeConsecutiveDuplicateCenters(merged, mergedY);
        reuseStart = stationMap[reuseStart];
        reuseEnd = stationMap[reuseEnd];
        if (!NetworkReuseMerger.validMergedSequence(merged, mergedY)) return null;

        List<RoadSpan> spans = new ArrayList<>(
                filterSecondarySpansOutsideRange(secondary, secFrom, secTo, merged));
        RoadSnapService.addClippedOwnerSpans(spans, secondary, secFrom, secTo, merged);
        int pMin = Math.min(primaryFrom, primaryTo);
        int pMax = Math.max(primaryFrom, primaryTo);
        RoadSnapService.addClippedOwnerSpans(spans, primary, pMin, pMax, merged);
        NetworkReuseMerger.addNetworkReuse(spans, merged, reuseStart, reuseEnd);
        if (!startExact && reuseStart > 0) {
            NetworkReuseMerger.addJunctionMarker(spans, merged, reuseStart - 1, reuseStart, primary, primaryFrom);
        }
        if (!endExact && reuseEnd + 1 < merged.size()) {
            NetworkReuseMerger.addJunctionMarker(spans, merged, reuseEnd, reuseEnd + 1, primary, primaryTo);
        }
        return new RoadData(secondary.width(), secondary.roadType(), secondary.materials(),
                secondary.slabMaterials(), merged, spans, mergedY,
                secondary.ownerA2dKey(), secondary.ownerB2dKey());
    }

    public static boolean endpointCorridorBoundaryCompatible(RoadData primary,
                                                               int primaryIndex,
                                                               boolean[] primaryBlocked,
                                                               RoadData secondary,
                                                               int secondaryIndex,
                                                               boolean[] secondaryBlocked) {
        BlockPos a = primary.roadSegmentList().get(primaryIndex).middlePos();
        BlockPos b = secondary.roadSegmentList().get(secondaryIndex).middlePos();
        if (a == null || b == null) return false;
        int distance = Math.max(Math.abs(a.getX() - b.getX()), Math.abs(a.getZ() - b.getZ()));
        int height = Math.abs(EndpointApproachConnector.targetAt(primary, primaryIndex) - EndpointApproachConnector.targetAt(secondary, secondaryIndex));
        if (distance > RoadSnapService.MAX_APPROACH_CONNECTOR_DISTANCE
                || !RoadSnapService.gradeCompatibleAtJunction(primary, primaryIndex, secondary, secondaryIndex, distance)) {
            return false;
        }
        if (distance == 0) {
            return RoadSnapService.isTunnelJunctionPair(primary, primaryIndex, secondary, secondaryIndex)
                    && height <= RoadSnapService.MAX_TUNNEL_JUNCTION_GRADE_DELTA;
        }
        // 端点连接按水平里程限制坡度，每两格最多升高一格，避免大吸附半径接出陡崖。

        return ((height <= Math.max(1, distance / 2))
                || RoadSnapService.isTunnelJunctionPair(primary, primaryIndex, secondary, secondaryIndex))
                && !RoadSnapService.isSpecial(primaryBlocked, primaryIndex)
                && !RoadSnapService.isSpecial(secondaryBlocked, secondaryIndex);
    }

    public static boolean monotonicTargetRun(int[] targets, int from, int to, int step) {
        if (step == 0) return false;
        int previous = targets[from];
        if (previous < 0) return false;
        for (int i = from + 1; i <= to; i++) {
            int current = targets[i];
            if (current < 0 || (current != previous && Integer.signum(current - previous) != step)) return false;
            previous = current;
        }
        return true;
    }

    public static boolean corridorCoverageCompatible(RoadData primary,
                                                      int primaryFrom,
                                                      int primaryTo,
                                                      RoadData secondary) {
        SegmentGrid secondaryGrid = RoadSnapService.buildGrid(secondary, null);
        int step = primaryFrom <= primaryTo ? 1 : -1;
        int total = 0;
        int near = 0;
        for (int index = primaryFrom; ; index += step) {
            RoadSegmentPlacement segment = primary.roadSegmentList().get(index);
            NearestResult nearest = segment == null || segment.middlePos() == null
                    ? null : secondaryGrid.findNearest(segment.middlePos());
            if (nearest == null || nearest.dist2() > RoadSnapService.SPLIT_DIST2) return false;
            if (nearest.dist2() <= RoadSnapService.SNAP_DIST2) near++;
            total++;
            if (index == primaryTo) break;
        }
        return total > 0 && near * 10 >= total * 9;
    }

    public static boolean sameCenter(BlockPos first, BlockPos second) {
        return first != null && second != null
                && first.getX() == second.getX() && first.getZ() == second.getZ();
    }

    public static List<RoadSpan> filterSecondarySpansOutsideRange(RoadData secondary,
                                                                    int replacedFrom,
                                                                    int replacedTo,
                                                                    List<RoadSegmentPlacement> retained) {
        if (secondary.spans() == null || secondary.spans().isEmpty()) return List.of();
        Map<Long, Integer> indices = new HashMap<>();
        for (int i = 0; i < secondary.roadSegmentList().size(); i++) {
            RoadSegmentPlacement segment = secondary.roadSegmentList().get(i);
            if (segment != null && segment.middlePos() != null) indices.put(RoadSnapService.xzKey(segment.middlePos()), i);
        }
        Set<Long> retainedKeys = new HashSet<>();
        for (RoadSegmentPlacement segment : retained) {
            if (segment != null && segment.middlePos() != null) retainedKeys.add(RoadSnapService.xzKey(segment.middlePos()));
        }
        List<RoadSpan> spans = new ArrayList<>();
        for (RoadSpan span : secondary.spans()) {
            if (span == null || span.start() == null || span.end() == null) continue;
            Integer start = indices.get(RoadSnapService.xzKey(span.start()));
            Integer end = indices.get(RoadSnapService.xzKey(span.end()));
            if (start == null || end == null) continue;
            int from = Math.min(start, end);
            int to = Math.max(start, end);
            if (to >= replacedFrom && from <= replacedTo) continue;
            if (retainedKeys.contains(RoadSnapService.xzKey(span.start())) && retainedKeys.contains(RoadSnapService.xzKey(span.end()))) {
                spans.add(span);
            }
        }
        return spans;
    }

    /** 同一对道路共享吸附证据和保留掩码，分别尝试共享端点、起点与终点。 */
    record EndpointConnections(RoadData primary, boolean[] primarySpecial,
                               RoadData secondary, boolean[] secondarySpecial,
                               int[] snapTarget, List<int[]> runs) {
        /** 先选接点，再在独立序列上拼接锚段和保留次路，几何失败返回空候选。 */
        RoadData connect(boolean sharedAtStart, long sharedOwner, Boolean knownIncreasingTargets) {
            EndpointCandidate candidate = findJunction(sharedAtStart, sharedOwner, knownIncreasingTargets);
            if (candidate == null) return null;
            JunctionCandidate junction = candidate.junction();
            boolean increasingTargets = candidate.increasingTargets();
            boolean heightTransitionJoin = candidate.heightTransitionJoin();
            List<RoadSegmentPlacement> secSegs = secondary.roadSegmentList();
            List<RoadSegmentPlacement> priSegs = primary.roadSegmentList();

            JunctionTrimOps.logJunctionConnection(primary, secondary, junction, sharedAtStart);

            boolean tunnelGradeJoin = RoadSnapService.isTunnelJunctionPair(
                    primary, junction.primaryIndex(), secondary, junction.secondaryIndex());
            boolean oneSidedTunnelJoin = !tunnelGradeJoin
                    && RoadSnapService.isTunnelGradeTransitionPair(primary, junction.primaryIndex(), secondary,
                    junction.secondaryIndex());
            boolean gradeJoin = tunnelGradeJoin || oneSidedTunnelJoin || heightTransitionJoin;
            int tunnelGradeLimit = gradeJoin
                    ? RoadSnapService.tunnelGradeLimit(primary, junction.primaryIndex(), secondary, junction.secondaryIndex())
                    : RoadSnapService.MAX_TUNNEL_JUNCTION_GRADE_DELTA;
            int anchorSegmentCount = gradeJoin
                    ? RoadSnapService.requiredTunnelAnchorSegments(
                    EndpointApproachConnector.targetAt(primary, junction.primaryIndex()), EndpointApproachConnector.targetAt(secondary, junction.secondaryIndex()))
                    : RoadSnapService.JUNCTION_ANCHOR_SEGMENTS;
            AnchorPlan anchor = EndpointApproachConnector.buildAnchorPlan(
                    priSegs, primary.targetY(), primarySpecial,
                    junction.primaryIndex(), increasingTargets, sharedAtStart, anchorSegmentCount);
            if (anchor == null) return null;

            List<RoadSegmentPlacement> connectedSegments = new ArrayList<>();
            List<Integer> connectedY = new ArrayList<>();
            int retainedFrom;
            int retainedTo;
            int anchorFrom;
            int anchorTo;

            if (sharedAtStart) {
                connectedSegments.addAll(anchor.segments());
                connectedY.addAll(anchor.targetY());
                retainedFrom = junction.secondaryIndex() + 1;
                retainedTo = secSegs.size();
                if (!EndpointApproachConnector.appendApproachConnector(connectedSegments, connectedY,
                        secondary.width(), secSegs.get(retainedFrom), EndpointApproachConnector.targetAt(secondary, retainedFrom),
                        gradeJoin,
                        tunnelGradeLimit)) {
                    return null;
                }
                EndpointApproachConnector.appendSecondaryRange(secondary, retainedFrom, retainedTo, connectedSegments, connectedY);
                anchorFrom = 0;
                anchorTo = anchor.segments().size() - 1;
            } else {
                retainedFrom = 0;
                retainedTo = junction.secondaryIndex();
                EndpointApproachConnector.appendSecondaryRange(secondary, retainedFrom, retainedTo, connectedSegments, connectedY);
                if (connectedSegments.isEmpty()) return null;
                if (!EndpointApproachConnector.appendApproachConnector(connectedSegments, connectedY,
                        secondary.width(), anchor.segments().getFirst(), anchor.targetY().getFirst(),
                        gradeJoin,
                        tunnelGradeLimit)) {
                    return null;
                }
                anchorFrom = connectedSegments.size();
                connectedSegments.addAll(anchor.segments());
                connectedY.addAll(anchor.targetY());
                anchorTo = connectedSegments.size() - 1;
            }

            if (tunnelGradeJoin) {
                // 洞内接驳先选低位剖面，再做通用锚点对齐，防止通用抬高操作抬起低侧隧道。

                EndpointApproachConnector.alignJunctionToLowerTunnelGrade(connectedY, anchorFrom, anchorTo, sharedAtStart,
                        anchor.segments().size());
            } else if (oneSidedTunnelJoin) {
                boolean primaryTunnel = RoadSnapService.isTunnelAt(primary, junction.primaryIndex());
                boolean secondaryTunnel = RoadSnapService.isTunnelAt(secondary, junction.secondaryIndex());
                if (!primaryTunnel && secondaryTunnel) {
                    // 普通主路以其地表高度为准，将支洞抬到开放洞口过渡。

                    EndpointApproachConnector.alignSecondaryGradeToAnchor(connectedY, anchorFrom, anchorTo, sharedAtStart);
                } else {
                    // 隧道主路作为高程所有者，由主路降高步骤传播本次较低接点。

                    EndpointApproachConnector.alignJunctionToLowerTunnelGrade(connectedY, anchorFrom, anchorTo, sharedAtStart,
                            anchor.segments().size());
                }
            } else if (heightTransitionJoin) {
                // 普通路有较大高差时也用有界低位过渡，类型仍为普通路口。

                EndpointApproachConnector.alignJunctionToLowerTunnelGrade(connectedY, anchorFrom, anchorTo, sharedAtStart,
                        anchor.segments().size());
            }
            // 隧道路口由低位接坡处理，通用次路对齐会抬起低支洞，不能重复应用。

            if (!gradeJoin) {
                EndpointApproachConnector.alignSecondaryGradeToAnchor(connectedY, anchorFrom, anchorTo, sharedAtStart);
            }

            if (connectedSegments.size() < RoadSnapService.MIN_RUN
                    || !EndpointApproachConnector.validateJunctionGeometry(connectedSegments, connectedY, anchorFrom, anchorTo, sharedAtStart)) {
                return null;
            }

            List<RoadSpan> connectedSpans = new ArrayList<>(
                    RoadSnapService.filterSpansByRetainedSegments(secondary.spans(), connectedSegments));
            NetworkReuseMerger.addNetworkReuse(connectedSpans, connectedSegments, anchorFrom, anchorTo);
            int boundaryA = sharedAtStart ? anchorTo : Math.max(0, anchorFrom - 1);
            int boundaryB = sharedAtStart ? Math.min(connectedSegments.size() - 1, anchorTo + 1) : anchorFrom;
            boolean tunnelJunction = tunnelGradeJoin || oneSidedTunnelJoin;
            connectedSpans.add(new RoadSpan(
                    connectedSegments.get(boundaryA).middlePos(),
                    connectedSegments.get(boundaryB).middlePos(),
                    tunnelJunction ? SpanType.TUNNEL_JUNCTION : SpanType.JUNCTION_ANCHOR));

            RoadData connected = new RoadData(
                    secondary.width(), secondary.roadType(),
                    secondary.materials(), secondary.slabMaterials(),
                    connectedSegments, connectedSpans, connectedY,
                    secondary.ownerA2dKey(), secondary.ownerB2dKey());

            RoadSnapService.LOGGER.info("【主次道路直接路口连接结果】 " + "RoadWeaver direct junction primary={} secondary={} mode={} owner={} side={} segments={}->{} cutIndex={} anchorSegments={}",
                    RoadShardStorage.computeFingerprint(primary),
                    RoadShardStorage.computeFingerprint(secondary),
                    sharedOwner == RoadData.NO_OWNER_2D ? "spatial" : "shared-owner",
                    sharedOwner == RoadData.NO_OWNER_2D ? "none" : Long.toString(sharedOwner),
                    sharedAtStart ? "start" : "end",
                    secSegs.size(), connectedSegments.size(),
                    junction.secondaryIndex(), anchor.segments().size());
            return connected;
        }

        /** 按吸附窗口、共有端点、洞口过渡、高差过渡的既有顺序选取首个可用接点。 */
        private EndpointCandidate findJunction(boolean sharedAtStart, long sharedOwner, Boolean knownIncreasingTargets) {
            int[] endpointRun = selectEndpointRun(runs, secondary.roadSegmentList().size(), sharedAtStart);
            Boolean increasingTargets = knownIncreasingTargets;
            JunctionCandidate junction = null;
            if (endpointRun != null) {
                increasingTargets = increasingTargets != null
                        ? increasingTargets : EndpointApproachConnector.targetIndicesIncrease(snapTarget, endpointRun);
                if (increasingTargets != null) {
                    endpointRun = stableEndpointRun(snapTarget, endpointRun, increasingTargets, sharedAtStart);
                    if (endpointRun != null) {
                        junction = EndpointApproachConnector.findSafeJunction(
                                primary, primarySpecial, secondary, secondarySpecial,
                                snapTarget, endpointRun, sharedAtStart);
                    }
                }
            }
            if (junction == null && sharedOwner != RoadData.NO_OWNER_2D) {
                junction = EndpointApproachConnector.findSharedEndpointApproach(
                        primary, primarySpecial, secondary, secondarySpecial, sharedAtStart);
                if (junction == null) {
                    junction = EndpointApproachConnector.findSurfaceTunnelEndpointApproach(
                            primary, primarySpecial, secondary, secondarySpecial, sharedAtStart);
                }
                if (increasingTargets == null) {
                    increasingTargets = sharedAtStart == (primary.ownerA2dKey() == sharedOwner
                            && primary.ownerB2dKey() != sharedOwner);
                }
            }
            if (junction == null) {
                junction = EndpointApproachConnector.findSurfaceTunnelEndpointApproach(
                        primary, primarySpecial, secondary, secondarySpecial, sharedAtStart);
            }
            boolean heightTransitionJoin = false;
            if (junction == null) {
                junction = EndpointApproachConnector.findHeightTransitionEndpointApproach(
                        primary, primarySpecial, secondary, secondarySpecial, sharedAtStart);
                heightTransitionJoin = junction != null;
            }
            if (junction != null && increasingTargets == null) {
                // 空间发现的接点没有吸附目标单调数组，接坡会尝试两个方向，使用中性默认即可。

                increasingTargets = Boolean.TRUE;
            }
            if (junction == null || increasingTargets == null) {
                return null;
            }
            return new EndpointCandidate(junction, increasingTargets, heightTransitionJoin);
        }
    }

    /** 接点方向与候选来源一起传给拼接阶段，高差接入使用原有有界低位过渡。 */
    private record EndpointCandidate(JunctionCandidate junction, boolean increasingTargets,
                                     boolean heightTransitionJoin) {}

    public static int[] selectEndpointRun(List<int[]> runs, int size, boolean sharedAtStart) {
        if (runs == null || runs.isEmpty() || size <= 0) return null;
        if (sharedAtStart) {
            for (int[] run : runs) {
                if (run != null && run.length >= 2 && run[0] <= RoadSnapService.ENDPOINT_RUN_MAX_OFFSET) return run;
            }
            return null;
        }
        for (int i = runs.size() - 1; i >= 0; i--) {
            int[] run = runs.get(i);
            if (run != null && run.length >= 2 && run[1] >= size - 1 - RoadSnapService.ENDPOINT_RUN_MAX_OFFSET) return run;
        }
        return null;
    }

    public static int[] stableEndpointRun(int[] targets,
                                           int[] run,
                                           boolean increasing,
                                           boolean sharedAtStart) {
        if (targets == null || run == null || run.length < 2) return null;
        int index = sharedAtStart ? run[0] : run[1];
        int limit = sharedAtStart ? run[1] : run[0];
        int step = sharedAtStart ? 1 : -1;
        boolean outwardIncreasing = sharedAtStart ? increasing : !increasing;
        int previous = -1;
        int repeated = 0;
        int lastValid = index - step;
        for (; ; index += step) {
            int current = targets[index];
            if (current < 0) break;
            if (previous >= 0) {
                int delta = current - previous;
                if ((outwardIncreasing && delta < 0) || (!outwardIncreasing && delta > 0)
                        || Math.abs(delta) > RoadSnapService.MAX_TARGET_INDEX_STEP) break;
                if (delta == 0) {
                    repeated++;
                    if (repeated > RoadSnapService.MAX_REPEATED_TARGETS) break;
                } else {
                    repeated = 0;
                }
            }
            previous = current;
            lastValid = index;
            if (index == limit) break;
        }
        int start = Math.min(sharedAtStart ? run[0] : lastValid, sharedAtStart ? lastValid : run[1]);
        int end = Math.max(sharedAtStart ? run[0] : lastValid, sharedAtStart ? lastValid : run[1]);
        return end - start + 1 >= RoadSnapService.MIN_RUN ? new int[]{start, end} : null;
    }

    public static int[] markSnapTargets(RoadData primaryRoad,
                                         RoadData secondaryRoad,
                                         List<RoadSegmentPlacement> secondarySegments,
                                         List<RoadSegmentPlacement> primarySegments,
                                         SegmentGrid primaryGrid) {
        int n = secondarySegments.size();
        int[] snapTarget = new int[n];
        Arrays.fill(snapTarget, -1);
        boolean snapping = false;

        for (int i = 0; i < n; i++) {
            RoadSegmentPlacement secondary = secondarySegments.get(i);
            if (secondary == null || secondary.middlePos() == null) {
                snapping = false;
                continue;
            }
            NearestResult nearest = primaryGrid.findNearest(secondary.middlePos());
            if (nearest == null) {
                snapping = false;
                continue;
            }

            if (!snapping) {
                boolean endpointTunnelJunction = (i == 0 || i == n - 1)
                        && RoadSnapService.isTunnelJunctionPair(primaryRoad, nearest.index(), secondaryRoad, i);
                if (nearest.dist2() <= RoadSnapService.SNAP_DIST2
                        && (RoadSnapService.directionCompatible(secondarySegments, i, primarySegments, nearest.index())
                        || endpointTunnelJunction)) {
                    snapping = true;
                    snapTarget[i] = nearest.index();
                }
            } else if (nearest.dist2() > RoadSnapService.SPLIT_DIST2) {
                snapping = false;
            } else {
                snapTarget[i] = nearest.index();
            }
        }
        return snapTarget;
    }
}
