/* 文件职责：按定稿高程重整物理跨度，统一桥隧方案与施工角色。 */
package net.shiroha233.roadweaver.pathlogic.validation;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.pathfinding.SpanConflictResolver;
import net.shiroha233.roadweaver.pathfinding.FillBridgeExtender;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.RoadSpanStationIndex;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathfinding.PathSpanExtractor;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver;
import net.shiroha233.roadweaver.pathlogic.tunnel.DryRoadCutFinalizer;
import net.shiroha233.roadweaver.pathlogic.tunnel.DryRoadCutFinalizer.Rejection;
import net.shiroha233.roadweaver.pathlogic.tunnel.TunnelStationRoles;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator;
import net.shiroha233.roadweaver.util.TaskFailures;

/** 在既定高程上重整物理跨度、接坡和施工角色，供开局与运行期共同使用。 */
public final class RoadPlanConsistencyService {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger("roadweaver");
    private static final int MAX_GROUP_RETRIES = 12;
    private RoadPlanConsistencyService() {
    }

    /** 施工时出现的干沟与精采短沟共用水平格距，只计算两处有实地的岸之间的空档。 */
    public static int dryNotchDepthLimit(List<BlockPos> centers, int[] targetY,
            int leftBank, int rightBank, int maxWidth) {
        if (leftBank < 0 || rightBank <= leftBank + 1 || rightBank >= centers.size()
                || PathSpanExtractor.crossingWidthBlocks(centers, leftBank + 1, rightBank - 1) > maxWidth) return -1;
        return FillBridgeExtender.dryCrossingDepthLimit(Math.abs(targetY[leftBank] - targetY[rightBank]));
    }

    /** 选择复验通过的施工方案并准备隧道站点角色，由调用方接收返回的道路。 */
    public static RoadData finalizeTunnelRoles(ServerLevel level, RoadData road, TerrainSamplingCache cache,
            StreamsReflowingCompat.SamplingSession streams, java.util.function.Predicate<RoadData> structureSafe) {
        return finalizeTunnelRoles(level, road, cache, streams, structureSafe, -1);
    }

    public static RoadData finalizeTunnelRoles(ServerLevel level, RoadData road, TerrainSamplingCache cache,
            StreamsReflowingCompat.SamplingSession streams, java.util.function.Predicate<RoadData> structureSafe,
            int ordinaryRisePerTwo) {
        if (level == null) return road;
        RoadData selected = road;
        if (structureSafe != null) {
            // 定稿以后才知道缩线和接驳留下了哪些短陡坡。变化后的路幅仍须通过全部原有施工终验。
            var softened = RoadDataValidator.softenOrdinaryGrade(road, ordinaryRisePerTwo);
            if (softened != road && RoadDataValidator.validateFinalRoad(softened).valid()
                    && RoadPathCalculator.hasBuildableConstructionHeight(softened, level, cache)
                    && FinalRoadWaterValidator.validate(level, softened, cache, streams).safe()
                    && structureSafe.test(softened)) {
                selected = softened;
                LOGGER.info("【最终路坡面已补足半砖平台】 owners={} -> {}", road.ownerA2dKey(), road.ownerB2dKey());
            }
            // 末次修坡与路口改写都已结束。用新路堑的施工体积复验，才允许改动发布的跨度。
            try {
                selected = DryRoadCutFinalizer.preferHalfOpen(level, selected, cache, candidate -> {
                    var geometry = RoadDataValidator.validateFinalRoad(candidate);
                    if (!geometry.valid()) return new Rejection(geometry.reason(), geometry.position());
                    var water = FinalRoadWaterValidator.validate(level, candidate, cache, streams);
                    if (!water.safe()) return new Rejection(water.reason(),
                            water.collision() == null ? null : water.collision().position());
                    return structureSafe.test(candidate) ? null : new Rejection("construction-protection", null);
                });
                RoadData beforeCut = selected;
                selected = DryRoadCutFinalizer.prefer(level, beforeCut, cache, candidate -> {
                    var geometry = RoadDataValidator.validateFinalRoad(candidate);
                    if (!geometry.valid()) return new Rejection(geometry.reason(), geometry.position());
                    var stamp = DryRoadCutStampSafety.rejection(level, beforeCut, candidate, cache, streams);
                    if (stamp != null) return stamp;
                    var water = FinalRoadWaterValidator.validate(level, candidate, cache, streams);
                    if (!water.safe()) return new Rejection(water.reason(),
                            water.collision() == null ? null : water.collision().position());
                    return structureSafe.test(candidate) ? null : new Rejection("construction-protection", null);
                });
            } catch (RuntimeException failure) {
                TaskFailures.rethrowIfCancelledOrFatal(failure);
                // 新候选复验失败时，原先验收通过的施工仍可交付。
                LOGGER.warn("【明挖候选复验失败，保留已验收的施工】 owners={} -> {}",
                        road.ownerA2dKey(), road.ownerB2dKey(), failure);
            }
            try {
                selected = FinalOceanTunnelPlanner.prefer(level, selected, cache, streams, structureSafe);
            } catch (RuntimeException failure) {
                TaskFailures.rethrowIfCancelledOrFatal(failure);
                // 海底候选的补采失败时，已通过终验的海桥仍可以交付施工。
                LOGGER.warn("【海底方案验收失败，保留已验收的海桥】 owners={} -> {}",
                        road.ownerA2dKey(), road.ownerB2dKey(), failure);
            }
        }
        var crossings = cache == null ? selected
                : net.shiroha233.roadweaver.pathlogic.construction.SelfCrossingSpans.complete(selected);
        if (crossings != selected && RoadDataValidator.validateFinalRoad(crossings).valid()
                && FinalRoadWaterValidator.validate(level, crossings, cache, streams).safe()
                && (structureSafe == null || structureSafe.test(crossings))) {
            selected = crossings;
        }
        if (structureSafe != null && cache != null) {
            Predicate<RoadData> verify = candidate -> RoadPathCalculator.hasBuildableConstructionHeight(candidate, level, cache)
                    && FinalRoadWaterValidator.validate(level, candidate, cache, streams).safe()
                    && structureSafe.test(candidate);
            selected = restoreSupportedHeights(selected, candidate -> RoadDataValidator.validateForPublication(candidate).valid()
                    && verify.test(candidate));
            selected = restoreConnectedProfiles(selected, candidate -> FillBridgeExtender.refineReopenedApproaches(
                    candidate.spans(), candidate.roadSegmentList(), candidate.targetY(), level, cache), verify);
        }
        prepareTunnelRoles(level, selected, cache);
        return selected;
    }

    /** 早期投影留下的断点可能已由定稿接平。先排除陡坎和路幅自撞，再统一验一次挖填、水域与保护。 */
    static RoadData restoreConnectedProfiles(RoadData road, Function<RoadData, List<RoadSpan>> supports,
                                             Predicate<RoadData> verify) {
        if (road.spans().stream().noneMatch(RoadPlanConsistencyService::profileGap)) return road;
        try {
            var centers = centersOf(road.roadSegmentList());
            var index = RoadSpanStationIndex.firstMatch(centers);
            var checks = new ProfileChecks(supports, verify);
            road = restoreCrossingApproaches(road, centers, index, checks);
            // 暂时撤去待验的纵断面缺口，保留桥涵、保护与借道对整格施工许可的限制。
            var roles = RoadDataValidator.validationMasks(centers,
                    road.spans().stream().filter(span -> !profileGap(span)).toList());
            var retained = new ArrayList<RoadSpan>();
            var withWindows = new ArrayList<RoadSpan>();
            var singles = new BitSet();
            for (var span : road.spans()) {
                if (profileGap(span)) {
                    Integer a = index.findExact(span.start()), b = index.findExact(span.end());
                    if (a != null && b != null && continuousGrade(road, Math.min(a, b), Math.max(a, b), roles)) {
                        if (a.equals(b)) singles.set(a);
                        else withWindows.add(span);
                        continue;
                    }
                }
                retained.add(span);
                withWindows.add(span);
            }
            if (retained.size() == road.spans().size()) return road;
            var candidate = reconnect(road, retained, singles, checks);
            // 整幅冲突会留下多站窗口。窗口仍相撞时仅重试独立断点，避免每个断点各扫一次整路。
            if (candidate == null && retained.size() < withWindows.size() && withWindows.size() < road.spans().size()) {
                candidate = reconnect(road, withWindows, singles, checks);
            }
            if (candidate == null) candidate = checks.recoverGroups();
            if (candidate == null) return road;
            long restored = road.spans().stream().filter(RoadPlanConsistencyService::profileGap).count()
                    - candidate.spans().stream().filter(RoadPlanConsistencyService::profileGap).count();
            if (restored <= 0) return road;
            LOGGER.info("【定稿接平原纵坡缺口】 [ROAD-PROFILE-GAP] owners={}->{} restored={}",
                    road.ownerA2dKey(), road.ownerB2dKey(), restored);
            return candidate;
        } catch (RuntimeException failure) {
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            LOGGER.warn("【接坡复验异常，保留原纵坡缺口】 owners={} -> {}", road.ownerA2dKey(), road.ownerB2dKey(), failure);
            return road;
        }
    }

    private record CrossingTrial(RoadSpan span, int first, int last) {}

    /** 涵洞和短跨共用路面。只联修碰到断点的跨度，其他已验收的桥涵继续锁高。 */
    private static RoadData restoreCrossingApproaches(RoadData road, List<BlockPos> centers,
            RoadSpanStationIndex index, ProfileChecks checks) {
        var broken = new BitSet();
        for (var span : road.spans()) {
            if (!profileGap(span) || !span.start().equals(span.end())) continue;
            Integer station = index.findExact(span.start());
            if (station != null && !continuousGrade(road, station, station, null)) broken.set(station);
        }
        if (broken.isEmpty()) return road;
        var crossings = new ArrayList<CrossingTrial>();
        for (var span : road.spans()) {
            if (span.type() != SpanType.ROAD_CROSSING && span.type() != SpanType.CULVERT) continue;
            Integer a = index.findExact(span.start()), b = index.findExact(span.end());
            if (a == null || b == null) continue;
            int first = Math.min(a, b), last = Math.max(a, b);
            int gap = broken.nextSetBit(Math.max(0, first - 1));
            if (gap >= 0 && gap <= last + 1) crossings.add(new CrossingTrial(span, first, last));
        }
        if (crossings.isEmpty()) return road;
        // 整批共用两次承托扫描，只有复验失败才拆组。已验收的桥和断点不回退。
        crossings.sort(java.util.Comparator.comparingInt(CrossingTrial::first));
        var groups = new ArrayDeque<List<CrossingTrial>>();
        groups.add(crossings);
        for (int attempt = 0; attempt <= MAX_GROUP_RETRIES && !groups.isEmpty(); attempt++) {
            TaskFailures.throwIfInterrupted();
            var group = groups.removeFirst();
            var targets = new BitSet();
            var selected = new ArrayList<RoadSpan>(group.size());
            for (var crossing : group) {
                targets.set(crossing.first(), crossing.last() + 1);
                selected.add(crossing.span());
            }
            var retained = new ArrayList<RoadSpan>();
            for (var item : road.spans()) {
                if (profileGap(item) && item.start().equals(item.end())) {
                    Integer i = index.findExact(item.start());
                    if (i != null && (targets.get(i) || i > 0 && targets.get(i - 1) || targets.get(i + 1))) continue;
                }
                retained.add(item);
            }
            if (retained.size() == road.spans().size()) continue;
            var open = withSpans(road, retained);
            var candidate = FinalRoadHeightRepair.raiseCrossings(open, centers, selected, targets, checks::supported,
                    trial -> RoadDataValidator.validateForPublication(trial).valid() && checks.verify.test(trial));
            if (candidate != null) {
                LOGGER.info("【短跨引道复验通过并接回纵坡】 [ROAD-PROFILE-GAP] owners={}->{} crossings={} restored={} addedSpans={}",
                        road.ownerA2dKey(), road.ownerB2dKey(), group.size(), road.spans().size() - retained.size(),
                        candidate.spans().size() - retained.size());
                road = candidate;
            } else if (group.size() > 1) {
                int middle = splitCrossings(group);
                groups.addLast(group.subList(0, middle));
                groups.addLast(group.subList(middle, group.size()));
            }
        }
        if (!groups.isEmpty()) {
            LOGGER.info("【短跨分组复验达到限额，未复验组保留缺口】 [ROAD-PROFILE-GAP] owners={}->{} crossings={} pending={} retries={}",
                    road.ownerA2dKey(), road.ownerB2dKey(), crossings.size(),
                    groups.stream().mapToInt(List::size).sum(), MAX_GROUP_RETRIES);
        }
        return road;
    }

    /** 两个引道相接或仅隔一站时，优先在别处拆组，避免各自把另一侧锁死。 */
    private static int splitCrossings(List<CrossingTrial> group) {
        int middle = group.size() / 2;
        int split = middle, distance = group.size();
        int end = group.getFirst().last();
        for (int i = 1; i < group.size(); i++) {
            var next = group.get(i);
            if (next.first() > end + 2 && Math.abs(i - middle) < distance) {
                split = i;
                distance = Math.abs(i - middle);
            }
            end = Math.max(end, next.last());
        }
        return split;
    }

    private static RoadData reconnect(RoadData road, List<RoadSpan> spans, BitSet singles, ProfileChecks checks) {
        var open = withSpans(road, spans);
        var candidate = checks.supported(open);
        var validation = RoadDataValidator.validateForPublication(candidate);
        if (validation.valid()) return checks.accept(open, candidate, singles);
        if (singles.isEmpty() || !"full-width-clearance-conflict".equals(validation.reason())) return null;
        // 独立断点已接平时，只退回复验仍相撞的原停铺站。重新展开短跨后再验完整路幅。
        var turns = new ArrayList<RoadDataValidator.FootprintClash>();
        var blocked = RoadDataValidator.footprintGapStations(candidate, SegmentPaver.pavementMode(candidate),
                singles, null, turns::add);
        if (blocked.isEmpty()) return null;
        // 原桥涵和保护范围先锁高，移阶后再按新高程展开承托，整幅及现场条件全部通过才接回。
        var adjusted = RoadDataValidator.shiftTurnSteps(candidate, turns);
        if (adjusted != candidate) {
            var shifted = withSpans(adjusted, spans);
            var rebuilt = checks.supported(shifted);
            var check = RoadDataValidator.validateForPublication(rebuilt);
            if (check.valid()) {
                var repaired = checks.accept(shifted, rebuilt, singles);
                if (repaired != null) return repaired;
            } else if (blocked.cardinality() > 1 && "full-width-clearance-conflict".equals(check.reason())) {
                // 多个折返共用一次移阶。只退回移阶后仍冲突的原断点，避免一处险弯连带撤销其余接坡。
                var remaining = RoadDataValidator.footprintGapStations(rebuilt, SegmentPaver.pavementMode(rebuilt), singles);
                if (!remaining.isEmpty() && remaining.cardinality() < blocked.cardinality()
                        && remaining.stream().allMatch(blocked::get)) {
                    var repaired = checks.reconnectSubset(shifted, remaining, singles);
                    if (repaired != null) return repaired;
                }
            }
        }
        if (spans.size() + blocked.cardinality() == road.spans().size()) return null;
        return checks.reconnectSubset(open, blocked, singles);
    }

    /** 末次整幅几何已通过，挖填、水或保护却未通过时，保留展开临时承托之前的版本供分组复验。 */
    private static final class ProfileChecks {
        private final Function<RoadData, List<RoadSpan>> supports;
        private final Predicate<RoadData> verify;
        private RoadData failed;
        private BitSet retry;

        ProfileChecks(Function<RoadData, List<RoadSpan>> supports, Predicate<RoadData> verify) {
            this.supports = supports;
            this.verify = verify;
        }

        RoadData supported(RoadData open) {
            return withSpans(open, supports.apply(open));
        }

        RoadData accept(RoadData open, RoadData candidate, BitSet singles) {
            if (verify.test(candidate)) return candidate;
            if (singles.cardinality() > 1) {
                failed = open;
                retry = singles;
            }
            return null;
        }

        RoadData reconnectSubset(RoadData road, BitSet blocked, BitSet singles) {
            var open = withProfileGaps(road, blocked);
            var candidate = supported(open);
            if (!RoadDataValidator.validateForPublication(candidate).valid()) return null;
            var remaining = (BitSet) singles.clone();
            remaining.andNot(blocked);
            return accept(open, candidate, remaining);
        }

        /** 先试整组，只拆失败组。后续候选连同已接回的站一起终验，最多再查十二次，限制长路最坏开销。 */
        RoadData recoverGroups() {
            if (failed == null) return null;
            var groups = new ArrayDeque<BitSet>();
            split(retry, groups);
            var pending = retry;
            RoadData best = null;
            for (int attempt = 0; attempt < MAX_GROUP_RETRIES && !groups.isEmpty(); attempt++) {
                TaskFailures.throwIfInterrupted();
                var group = groups.removeFirst();
                var blocked = (BitSet) pending.clone();
                blocked.andNot(group);
                if (!blocked.isEmpty()) {
                    var candidate = supported(withProfileGaps(failed, blocked));
                    if (RoadDataValidator.validateForPublication(candidate).valid() && verify.test(candidate)) {
                        best = candidate;
                        pending = blocked;
                        continue;
                    }
                }
                // 全开稿在进入该方法前已经失败，最后一组直接拆小。
                if (group.cardinality() > 1) split(group, groups);
            }
            return best;
        }

        private static void split(BitSet group, ArrayDeque<BitSet> groups) {
            var first = (BitSet) group.clone();
            int middle = group.stream().skip(group.cardinality() / 2).findFirst().orElseThrow();
            first.clear(middle, group.length());
            var second = (BitSet) group.clone();
            second.andNot(first);
            groups.addLast(first);
            groups.addLast(second);
        }
    }

    private static RoadData withProfileGaps(RoadData road, BitSet blocked) {
        var partial = new ArrayList<>(road.spans());
        for (int i = blocked.nextSetBit(0); i >= 0; i = blocked.nextSetBit(i + 1)) {
            var center = road.roadSegmentList().get(i).middlePos();
            partial.add(new RoadSpan(center, center, SpanType.PROTECTED_GAP, "profile-conflict"));
        }
        return withSpans(road, partial);
    }

    private static boolean profileGap(RoadSpan span) {
        return span.type() == SpanType.PROTECTED_GAP && "profile-conflict".equals(span.reason());
    }

    private static boolean continuousGrade(RoadData road, int first, int last,
            ConstructionSpanMasks.Masks roles) {
        var heights = road.targetY();
        for (int i = Math.max(1, first); i <= Math.min(last + 1, heights.size() - 1); i++) {
            if (Math.abs(heights.get(i) - heights.get(i - 1)) > 1) return false;
        }
        for (int i = Math.max(2, first); i <= Math.min(last + 2, heights.size() - 1); i++) {
            int rise = Math.abs(heights.get(i) - heights.get(i - 2));
            if (rise <= 1) continue;
            // 施工已经逐边批准整格踏步的山坡也要经过路幅终验，不能先按普通半格坡判死。
            if (rise != 2 || roles == null || roles.unmatchedCount() != 0
                    || !SegmentPaver.wholeStepEdge(road.roadSegmentList(), roles, i - 2, i - 1)
                    || !SegmentPaver.wholeStepEdge(road.roadSegmentList(), roles, i - 1, i)) return false;
        }
        return true;
    }

    /** 合路补跨后只复核被物理跨度完整接管的施工高度缺口。 */
    static RoadData restoreSupportedHeights(RoadData road, Predicate<RoadData> verify) {
        if (road.spans().stream().noneMatch(RoadPlanConsistencyService::heightGap)) return road;
        var indices = RoadSpanStationIndex.firstMatch(centersOf(road.roadSegmentList()));
        var supported = new java.util.BitSet(road.roadSegmentList().size());
        for (var span : road.spans()) {
            if (span.type() != SpanType.ROAD_CROSSING && span.type() != SpanType.BRIDGE
                    && span.type() != SpanType.TUNNEL) continue;
            Integer a = indices.findExact(span.start()), b = indices.findExact(span.end());
            if (a != null && b != null) supported.set(Math.min(a, b), Math.max(a, b) + 1);
        }
        var retained = new ArrayList<RoadSpan>();
        for (var span : road.spans()) {
            if (heightGap(span)) {
                Integer a = indices.findExact(span.start()), b = indices.findExact(span.end());
                if (a != null && b != null && supported.nextClearBit(Math.min(a, b)) > Math.max(a, b)) continue;
            }
            retained.add(span);
        }
        if (retained.size() == road.spans().size()) return road;
        var candidate = withSpans(road, retained);
        try {
            if (!verify.test(candidate)) return road;
        } catch (RuntimeException failure) {
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            LOGGER.warn("【补跨复核异常，保留原施工缺口】 owners={} -> {}", road.ownerA2dKey(), road.ownerB2dKey(), failure);
            return road;
        }
        LOGGER.info("【定稿跨度已接管施工高度缺口】 [ROAD-CONSTRUCTION-GAP] owners={}->{} restored={}",
                road.ownerA2dKey(), road.ownerB2dKey(), road.spans().size() - retained.size());
        return candidate;
    }

    private static boolean heightGap(RoadSpan span) {
        return span.type() == SpanType.PROTECTED_GAP && "construction-height-limit".equals(span.reason());
    }

    /** 几何、接驳或缺口重建后，把角色缓存绑定到最终发布的同一份道路实例。 */
    public static void prepareTunnelRoles(ServerLevel level, RoadData selected, TerrainSamplingCache cache) {
        if (level == null) return;
        if (cache == null) {
            TunnelStationRoles.prepare(level, selected);
        } else if (selected.spans().stream().anyMatch(span -> span.type() == SpanType.TUNNEL)) {
            var sampler = cache.getAccurateSampler(level);
            var loaded = net.shiroha233.roadweaver.pathlogic.construction.LoadedRoadFluids.captureGround(level,
                    selected.roadSegmentList().stream().flatMap(segment -> segment.positions().stream()).toList(),
                    selected.targetY());
            TunnelStationRoles.prepare(level, selected, TunnelStationRoles.withCachedSurface(
                    (x, z) -> {
                        Integer original = sampler.cachedWorldSurfaceWg(x, z);
                        int actual = loaded.ground(x, z);
                        return actual == Integer.MIN_VALUE ? original
                                : original == null ? actual : Math.max(original, actual);
                    }, TunnelStationRoles.originalGround(level)));
        }
    }

    /** 在已有站序与高程上重新提取物理跨度，细化隧道和高填方桥，再修复合并后的高度差。 */
    public static RoadData reconcile(ServerLevel level,
                                     RoadData road,
                                     TerrainSamplingCache cache,
                                     PathTerrainField terrain,
                                     StreamsReflowingCompat.SamplingSession streams,
                                     int bridgeMinWaterDepth) {
        return reconcile(level, road, cache, terrain, streams, bridgeMinWaterDepth, null);
    }

    public static RoadData reconcile(ServerLevel level,
                                     RoadData road,
                                     TerrainSamplingCache cache,
                                     PathTerrainField terrain,
                                     StreamsReflowingCompat.SamplingSession streams,
                                     int bridgeMinWaterDepth,
                                     PathSpanExtractor.ReuseCache spanExtractionCache) {
        if (level == null || road == null || cache == null
                || road.roadSegmentList() == null
                || road.targetY() == null
                || road.roadSegmentList().size() != road.targetY().size()) {
            return road;
        }
        if (!hasUsableSegmentFootprints(road)) {
            return null;
        }

        List<RoadSpan> physical = PathSpanExtractor.extractSpans(
                road.roadSegmentList(), level, cache, terrain, streams, bridgeMinWaterDepth,
                spanExtractionCache);
        // 先划定全幅临空段。洞口向外寻找稳定地表时必须止于桥头，不能横穿整段干谷桥。
        physical = FillBridgeExtender.refineFinalFillBridgeSpans(
                physical, road.roadSegmentList(), road.targetY(), level, cache);
        physical = PathSpanExtractor.refineTunnelSpans(
                physical, road.roadSegmentList(), road.targetY(), level, cache);
        RoadData merged = mergeRecomputedSpans(road, physical);
        // Streams 河岸外延在合并后保留原桥，再接岸；无模组时原流程不变。
        merged = withSpans(merged, FillBridgeExtender.extendExistingStreamsBridgeApproaches(
                merged.spans(), merged.roadSegmentList(), streams));
        return RoadDataValidator.repairFinalHeightSteps(merged, level, cache);
    }

    private static RoadData withSpans(RoadData road, List<RoadSpan> spans) {
        if (spans.equals(road.spans())) return road;
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                road.roadSegmentList(), spans, road.targetY(), road.ownerA2dKey(), road.ownerB2dKey());
    }

    /**
     * 先规范化重算跨度，再补入仍有效的原跨度。桥、短跨、涵洞和隧道的两端都须能定位到新站序。
     * 定位优先匹配三维坐标，仅高度漂移时选择同列最近层。完全重合的折返站依靠原对象引用消歧，
     * 无法区分时由站点索引拒绝。保护缺口、路网复用和路口标记沿用上游记录。
     */
    static RoadData mergeRecomputedSpans(RoadData road, List<RoadSpan> physical) {
        var centers = centersOf(road.roadSegmentList());
        physical = SpanConflictResolver.resolvePhysicalSpanOverlaps(physical, centers);
        List<RoadSpan> metadata = new ArrayList<>();
        var stationIndex = RoadSpanStationIndex.firstMatch(centers);
        if (road.spans() != null) {
            for (RoadSpan span : road.spans()) {
                if (span == null) continue;
                if (span.type() == SpanType.PROTECTED_GAP
                        || span.type() == SpanType.NETWORK_REUSE
                        || span.type() == SpanType.JUNCTION_ANCHOR
                        || span.type() == SpanType.TUNNEL_JUNCTION
                        || span.type() == SpanType.BRIDGE
                        || span.type() == SpanType.ROAD_CROSSING
                        || span.type() == SpanType.CULVERT
                        || span.type() == SpanType.TUNNEL) {
                    metadata.add(span);
                }
            }
        }
        int staleSpanCount = 0;
        ArrayList<RoadSpan> merged = new ArrayList<>(physical);
        // 同类记录按起终点去重，物理跨度还按站序闭区间去重。不同类型交给末次规范化消解。
        for (RoadSpan span : metadata) {
            boolean physicalType = span.type() == SpanType.BRIDGE
                    || span.type() == SpanType.ROAD_CROSSING
                    || span.type() == SpanType.CULVERT || span.type() == SpanType.TUNNEL;
            if (physicalType) {
                // 改线后失去端点的旧物理跨度已经失效，不能再次追加到新站序。
                boolean startKnown = stationIndex.find(span.start()) != null;
                boolean endKnown = stationIndex.find(span.end()) != null;
                if (!startKnown || !endKnown) {
                    staleSpanCount++;
                    continue;
                }
            }
            // 早期已选水底隧道优先于重算桥，避免同一区间被重建桥覆盖后误放行水下桥面。
            if (span.type() == SpanType.TUNNEL) {
                var tunnelRange = spanRange(stationIndex, span);
                if (tunnelRange != null) {
                    merged.removeIf(existing -> existing != null && existing.type() == SpanType.BRIDGE
                            && overlapsRange(stationIndex, existing, tunnelRange[0], tunnelRange[1]));
                    if (containsRange(merged, stationIndex, span)) continue;
                    merged.add(span);
                    continue;
                }
            }
            boolean duplicate = false;
            for (RoadSpan existing : merged) {
                if (existing == null || existing.type() != span.type()
                        || existing.start() == null || existing.end() == null) {
                    continue;
                }
                // 同站长城停铺可以随路肩变化撤销，建筑及施工缺口须保留各自的依据。
                if (span.type() == SpanType.PROTECTED_GAP && !existing.reason().equals(span.reason())) continue;
                if (sameStation(stationIndex, existing.start(), span.start())
                        && sameStation(stationIndex, existing.end(), span.end())) {
                    duplicate = true;
                    break;
                }
                if (physicalType && overlaps(existing, span, stationIndex)) {
                    duplicate = true;
                    break;
                }
            }
            if (!duplicate) merged.add(span);
        }
        // 合并同类桥隧并消解隧道、涵洞与桥面重叠，高程交由持有地形样本的调用方修复。
        int spanCountBeforeFinalNormalize = merged.size();
        merged = new ArrayList<>(SpanConflictResolver.resolvePhysicalSpanOverlaps(merged, centers));
        if (merged.size() != spanCountBeforeFinalNormalize) {
            org.slf4j.LoggerFactory.getLogger("roadweaver").info(
                    "【道路跨度已规范化】 " + "RoadWeaver [ROAD-SPAN-NORMALIZE] owner={}->{} spans {} -> {}",
                    road.ownerA2dKey(), road.ownerB2dKey(),
                    spanCountBeforeFinalNormalize, merged.size());
        }
        if (staleSpanCount > 0) {
            org.slf4j.LoggerFactory.getLogger("roadweaver").info(
                    "【已删除失效桥梁或过路跨度】 " + "RoadWeaver [ROAD-SPAN-STALE] owner={}->{} dropped {} stale BRIDGE/ROAD_CROSSING spans",
                    road.ownerA2dKey(), road.ownerB2dKey(), staleSpanCount);
        }
        // 只替换跨度列表，保留原站序、目标高程和连接所有者。
        return new RoadData(
                road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                road.roadSegmentList(), merged, road.targetY(),
                road.ownerA2dKey(), road.ownerB2dKey());
    }

    private static int[] spanRange(RoadSpanStationIndex index, RoadSpan span) {
        if (span == null || span.start() == null || span.end() == null) return null;
        Integer first = index.find(span.start());
        Integer last = index.find(span.end());
        if (first == null || last == null) return null;
        return new int[]{Math.min(first, last), Math.max(first, last)};
    }

    private static boolean overlapsRange(RoadSpanStationIndex index, RoadSpan span, int from, int to) {
        var range = spanRange(index, span);
        return range != null && range[1] >= from && range[0] <= to;
    }

    private static boolean containsRange(List<RoadSpan> spans, RoadSpanStationIndex index, RoadSpan target) {
        var wanted = spanRange(index, target);
        if (wanted == null) return false;
        for (RoadSpan span : spans) {
            if (span == null || span.type() != target.type()) continue;
            var range = spanRange(index, span);
            if (range != null && range[0] <= wanted[0] && range[1] >= wanted[1]) return true;
        }
        return false;
    }

    /** 检查各站点是否具备实际施工足迹。 */
    static boolean hasUsableSegmentFootprints(RoadData road) {
        if (road == null || road.roadSegmentList() == null) return false;
        int index = 0;
        for (RoadSegmentPlacement segment : road.roadSegmentList()) {
            if (segment == null || segment.middlePos() == null
                    || segment.positions() == null || segment.positions().isEmpty()) {
                org.slf4j.LoggerFactory.getLogger("roadweaver").warn(
                        "【道路站点占地为空，一致性校验拒绝该路线】 " + "RoadWeaver consistency rejected empty segment footprint index={} width={}",
                        index, road.width());
                return false;
            }
            index++;
        }
        return true;
    }

    private static java.util.List<net.minecraft.core.BlockPos> centersOf(
            java.util.List<net.shiroha233.roadweaver.core.model.RoadSegmentPlacement> segments) {
        java.util.List<net.minecraft.core.BlockPos> centers = new java.util.ArrayList<>();
        if (segments != null) {
            for (net.shiroha233.roadweaver.core.model.RoadSegmentPlacement segment : segments) {
                centers.add(segment == null ? null : segment.middlePos());
            }
        }
        return centers;
    }

    /** 端点坐标相同即匹配，坐标有差异时要求索引解析到同一个站号。 */
    private static boolean sameStation(RoadSpanStationIndex index,
            net.minecraft.core.BlockPos a, net.minecraft.core.BlockPos b) {
        if (a == null || b == null) return false;
        if (a.equals(b)) return true;
        var station = index.find(a);
        return station != null && station.equals(index.find(b));
    }

    /** 同类跨度重叠按站序而非空间盒判断，避免折返路两个相近桥被误当同桥。 */
    private static boolean overlaps(RoadSpan a, RoadSpan b, RoadSpanStationIndex stationIndex) {
        Integer a0 = stationIndex.find(a.start());
        Integer a1 = stationIndex.find(a.end());
        Integer b0 = stationIndex.find(b.start());
        Integer b1 = stationIndex.find(b.end());
        if (a0 == null || a1 == null || b0 == null || b1 == null) return false;
        int aMin = Math.min(a0, a1);
        int aMax = Math.max(a0, a1);
        int bMin = Math.min(b0, b1);
        int bMax = Math.max(b0, b1);
        return aMax >= bMin && aMin <= bMax;
    }
}

