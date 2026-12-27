/* 文件职责：纵断面或完整路幅拒绝后，复核同端点的调坡与改线候选。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.function.BiConsumer;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver.PavementMode;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileDpSource;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.util.TaskFailures;

/** 在道路落盘前复算替代线；冲突见证对应的是当次站序，不能只把两个索引交给别的路线。 */
final class RoadProfileRecovery {
    // 实测长路有超过八处独立争用，逐处已能修复，不能仍由原短链额度提前否决整路。
    private static final int MAX_FOOTPRINT_REPAIRS = 12;
    private static final int MAX_PLATFORM_TRIALS = 48;
    private static final int MAX_RETAINED_PROFILE_RETRIES = 8;
    record Profile(List<RoadSegmentPlacement> segments, List<RoadSpan> spans, List<Integer> heights,
                   PavementMode pavementMode) {
        Profile(List<RoadSegmentPlacement> segments, List<RoadSpan> spans, List<Integer> heights) {
            this(segments, spans, heights, new PavementMode(false, false, false));
        }

        static Profile fromRoad(RoadData road) {
            return new Profile(road.roadSegmentList(), road.spans(), road.targetY(), SegmentPaver.pavementMode(road));
        }

        RoadData geometry(int width) {
            return new RoadData(width, 0, List.of(), List.of(), segments, spans, heights,
                    RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
        }
    }
    private record RetainedHeights(List<BlockPos> centers, int[] heights, boolean[] fixed, boolean[] wholeStepPairs,
                                  boolean[] trial, boolean[] soft) {}
    private static final ThreadLocal<RetainedHeights> RETAINED_HEIGHTS = new ThreadLocal<>();

    @FunctionalInterface
    interface Search {
        void tryAround(List<BlockPos> line, int station, ProfileConflict conflict, Predicate<List<BlockPos>> test);
    }

    private RoadProfileRecovery() {}

    static Profile solve(List<RoadSegmentPlacement> segments, int width,
            Function<List<RoadSegmentPlacement>, Profile> profiles, Search search) {
        return solve(segments, width, profiles, (line, conflict, accept) -> {}, search);
    }

    @FunctionalInterface
    interface LandingSearch {
        void tryCandidates(List<RoadSegmentPlacement> line, ProfileConflict conflict,
                           Predicate<List<RoadSegmentPlacement>> accept);
    }

    static Profile solve(List<RoadSegmentPlacement> segments, int width,
            Function<List<RoadSegmentPlacement>, Profile> profiles,
            LandingSearch landing, Search search) {
        return solve(segments, width, profiles, landing, search, null);
    }

    static Profile solve(List<RoadSegmentPlacement> segments, int width,
            Function<List<RoadSegmentPlacement>, Profile> profiles, LandingSearch landing, Search search,
            Function<List<RoadSegmentPlacement>, Profile> steepApproach) {
        return solve(segments, width, profiles, landing, search, steepApproach, (profile, conflict) -> {});
    }

    static Profile solve(List<RoadSegmentPlacement> segments, int width,
            Function<List<RoadSegmentPlacement>, Profile> profiles, LandingSearch landing, Search search,
            Function<List<RoadSegmentPlacement>, Profile> steepApproach, BiConsumer<Profile, ProfileConflict> failureOutput) {
        return solve(segments, width, false, profiles, landing, search, steepApproach, failureOutput);
    }

    /** 默认旧式自动路推迟首稿路幅检查。换口、改线和定稿仍须检查整幅净空。 */
    static Profile solve(List<RoadSegmentPlacement> segments, int width, boolean deferInitialFootprint,
            Function<List<RoadSegmentPlacement>, Profile> profiles, LandingSearch landing, Search search,
            Function<List<RoadSegmentPlacement>, Profile> steepApproach, BiConsumer<Profile, ProfileConflict> failureOutput) {
        var heightBudget = new ProfileFootprintHeightRepair.Budget(MAX_PLATFORM_TRIALS);
        return ProfileCandidateScope.inRoute(heightBudget::take, () -> {
            if (!deferInitialFootprint && ProfileCandidateScope.supportsLegacy(profiles)) {
                ProfileCandidateScope.registerLegacy(segments.stream().map(RoadSegmentPlacement::middlePos).toList());
            }
            return new ProfileRecoverySession(width, profiles, landing, search, failureOutput, heightBudget)
                    .solve(segments, MAX_FOOTPRINT_REPAIRS, steepApproach, deferInitialFootprint);
        });
    }

    static Profile solveRetainingExterior(List<RoadSegmentPlacement> original, Profile before,
            List<RoadSegmentPlacement> candidate, Function<List<RoadSegmentPlacement>, Profile> solve) {
        return solveRetainingExterior(original, before, candidate, solve, Function.identity());
    }

    static Profile solveRetainingExterior(List<RoadSegmentPlacement> original, Profile before,
            List<RoadSegmentPlacement> candidate, Function<List<RoadSegmentPlacement>, Profile> solve,
            Function<Profile, Profile> continuation) {
        if (before == null) return ProfileCandidateScope.gradeTrial(
                () -> continuation.apply(solve.apply(candidate)), java.util.Objects::nonNull);
        int prefix = 0, suffix = 0;
        while (prefix < Math.min(original.size(), candidate.size())
                && ProfileCandidateGeometry.sameColumn(original.get(prefix).middlePos(), candidate.get(prefix).middlePos())) prefix++;
        while (suffix < Math.min(original.size() - prefix, candidate.size() - prefix)
                && ProfileCandidateGeometry.sameColumn(original.get(original.size() - suffix - 1).middlePos(),
                        candidate.get(candidate.size() - suffix - 1).middlePos())) suffix++;
        int[] previous = RetainedProfileConstraints.retainedStationMapping(original, candidate, prefix, suffix);
        int[] heights = new int[candidate.size()];
        boolean[] fixed = new boolean[candidate.size()];
        boolean[] wholeStepPairs = new boolean[Math.max(0, candidate.size() - 2)];
        for (int i = 0; i < candidate.size(); i++) {
            int old = previous[i];
            if (old < 0) continue;
            heights[i] = before.heights().get(old);
            fixed[i] = true;
            // 只沿用旧路腿连续三站的原整格许可，新候选仍须单独取得豁免。
            if (i >= 2 && old >= 2 && fixed[i - 1] && fixed[i - 2]
                    && previous[i - 1] == old - 1 && previous[i - 2] == old - 2
                    && original.get(old).steepGrade() && original.get(old - 1).steepGrade() && original.get(old - 2).steepGrade()) {
                wholeStepPairs[i - 2] = true;
            }
        }
        RetainedProfileConstraints.apply(original, before, candidate, previous, heights, fixed, wholeStepPairs);
        return new RetainedSolve(before, candidate, previous, heights, fixed, wholeStepPairs,
                !ProfileCandidateGeometry.sameGeometry(original, candidate), null)
                .run(solve, continuation, RetainedProfileConstraints.retainedAnchors(before));
    }

    static Profile solveCorridorCandidate(Profile before, List<RoadSegmentPlacement> candidate,
            Function<List<RoadSegmentPlacement>, Profile> solve, int[] reference) {
        return solveCorridorCandidate(before, candidate, solve, reference, Function.identity());
    }

    static Profile solveCorridorCandidate(Profile before, List<RoadSegmentPlacement> candidate,
            Function<List<RoadSegmentPlacement>, Profile> solve, int[] reference,
            Function<Profile, Profile> continuation) {
        boolean legacy = reference == null;
        int n = candidate.size();
        int[] previous = java.util.stream.IntStream.range(0, n).toArray();
        int[] heights = before.heights().stream().mapToInt(Integer::intValue).toArray();
        boolean[] anchors = RetainedProfileConstraints.retainedAnchors(before), fixed = anchors.clone();
        boolean[] pairs = new boolean[Math.max(0, n - 2)];
        for (int i = 0; i < n; i++) {
            if (!legacy && reference[i] == heights[i]) fixed[i] = true;
            if (!legacy && anchors[i] && reference[i] != heights[i]) {
                throw new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT,
                        i, i, heights[i], reference[i]));
            }
            // 新标记仍由本轮正式规划入口审查资格，不能混入“旧路既有许可”绕过借道路口等限制。
            if (i >= 2) pairs[i - 2] = before.segments().get(i - 2).steepGrade()
                    && before.segments().get(i - 1).steepGrade() && before.segments().get(i).steepGrade();
        }
        Function<List<RoadSegmentPlacement>, Profile> proposed = line -> {
            var centers = line.stream().map(RoadSegmentPlacement::middlePos).toList();
            return legacy ? ProfileCandidateScope.legacy(centers, () -> solve.apply(line))
                    : ProfileCandidateScope.vertical(centers, reference, () -> solve.apply(line));
        };
        return new RetainedSolve(before, candidate, previous, heights, fixed, pairs, true, null)
                .run(proposed, continuation, anchors);
    }

    static Profile solveRetainingPlatform(Profile before, int first, int last, int platformY,
            Function<List<RoadSegmentPlacement>, Profile> solve) {
        return solveRetainingPlatform(before, first, last, platformY, 0, solve);
    }

    static Profile solveRetainingPlatform(Profile before, int first, int last, int platformY, int context,
            Function<List<RoadSegmentPlacement>, Profile> solve) {
        return solveRetainingPlatform(before, first, last, platformY,
                Math.max(0, first - Math.max(0, context)),
                Math.min(before.segments().size() - 1, last + Math.max(0, context)), solve);
    }

    static Profile solveRetainingPlatform(Profile before, int first, int last, int platformY,
            int repairFirst, int repairLast, Function<List<RoadSegmentPlacement>, Profile> solve) {
        return solveRetainingPlatform(before, first, last, platformY, repairFirst, repairLast, solve, Function.identity());
    }

    static Profile solveRetainingPlatform(Profile before, int first, int last, int platformY,
            int repairFirst, int repairLast, Function<List<RoadSegmentPlacement>, Profile> solve,
            Function<Profile, Profile> continuation) {
        int n = before.segments().size();
        int[] previous = java.util.stream.IntStream.range(0, n).toArray();
        int[] heights = before.heights().stream().mapToInt(Integer::intValue).toArray();
        boolean[] fixed = new boolean[n], trial = new boolean[n], anchors = RetainedProfileConstraints.retainedAnchors(before);
        boolean[] wholePairs = new boolean[Math.max(0, n - 2)];
        java.util.Arrays.fill(fixed, true);
        // 扩大接坡窗口只释放草稿，不把引道也钉成平台，否则近端会凭空失去可用坡长。
        for (int i = repairFirst; i <= repairLast; i++) if (!anchors[i]) fixed[i] = false;
        for (int i = first; i <= last; i++) if (!anchors[i]) {
            heights[i] = platformY;
            fixed[i] = trial[i] = true;
        }
        for (int i = 0; i < wholePairs.length; i++) {
            wholePairs[i] = before.segments().get(i).steepGrade() && before.segments().get(i + 1).steepGrade()
                    && before.segments().get(i + 2).steepGrade();
        }
        // 新容器让正式重算入口看到同走廊候选，同时原站对象保留路幅、保护及已获准的整格标记。
        return new RetainedSolve(before, new ArrayList<>(before.segments()), previous,
                heights, fixed, wholePairs, true, trial).run(solve, continuation, anchors);
    }

    /** 单个候选的锁高与来源映射共用状态，外层平台继承和失败重试分别处理。 */
    private static final class RetainedSolve {
        private final Profile before;
        private final List<RoadSegmentPlacement> candidate;
        private final int[] previous, heights;
        private final boolean[] fixed, wholeStepPairs;
        private final boolean mayExtend;
        private boolean[] trial;

        RetainedSolve(Profile before, List<RoadSegmentPlacement> candidate, int[] previous, int[] heights,
                boolean[] fixed, boolean[] wholeStepPairs, boolean mayExtend, boolean[] trial) {
            this.before = before;
            this.candidate = candidate;
            this.previous = previous;
            this.heights = heights;
            this.fixed = fixed;
            this.wholeStepPairs = wholeStepPairs;
            this.mayExtend = mayExtend;
            this.trial = trial;
        }

        private void inherit(RetainedHeights enclosing, List<BlockPos> centers) {
            if (enclosing == null) return;
            int[] inherited = RetainedProfileConstraints.trialMapping(enclosing.centers(), enclosing.trial(),
                    before.segments(), centers, previous);
            // 内层继承保留路腿的平台锁高与明确坡度许可。
            if (enclosing.trial() != null) {
                if (trial == null) trial = new boolean[fixed.length];
                for (int i = 0; i < fixed.length; i++) {
                    int old = inherited[i];
                    if (old < 0 || !enclosing.trial()[old]) continue;
                    if (fixed[i] && heights[i] != enclosing.heights()[old]) {
                        throw new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT,
                                i, i, enclosing.heights()[old], heights[i]));
                    }
                    heights[i] = enclosing.heights()[old];
                    fixed[i] = trial[i] = true;
                }
            }
            for (int i = 0; i < wholeStepPairs.length; i++) {
                int old = inherited[i];
                if (old >= 0 && old < enclosing.wholeStepPairs().length
                        && inherited[i + 1] == old + 1 && inherited[i + 2] == old + 2) {
                    wholeStepPairs[i] |= enclosing.wholeStepPairs()[old];
                }
            }
        }

        Profile run(Function<List<RoadSegmentPlacement>, Profile> solve, Function<Profile, Profile> continuation,
                    boolean[] anchors) {
            return ProfileCandidateScope.gradeTrial(() -> runCandidate(solve, continuation, anchors),
                    java.util.Objects::nonNull);
        }

        private Profile runCandidate(Function<List<RoadSegmentPlacement>, Profile> solve,
                Function<Profile, Profile> continuation, boolean[] anchors) {
            var enclosing = RETAINED_HEIGHTS.get();
            var centers = candidate.stream().map(RoadSegmentPlacement::middlePos).toList();
            inherit(enclosing, centers);
            var approved = ProfileCandidateScope.approvedGradePairs(centers);
            if (approved != null) for (int i = 0; i < wholeStepPairs.length; i++) wholeStepPairs[i] |= approved[i];
            // 同一候选的预览、正式DP和施工回落同步执行，按本线程作用域共享锁高，结束立即恢复。
            boolean[] soft = new boolean[fixed.length];
            for (int i = 0; i < fixed.length; i++) {
                soft[i] = mayExtend && fixed[i] && previous[i] >= 0 && !anchors[previous[i]]
                        && (trial == null || !trial[i]);
            }
            RETAINED_HEIGHTS.set(new RetainedHeights(centers, heights, fixed, wholeStepPairs, trial, soft));
            int count = 0, wholePairCount = 0;
            for (boolean pinned : fixed) if (pinned) count++;
            for (boolean permitted : wholeStepPairs) if (permitted) wholePairCount++;
            Road.LOGGER.info("【局部重算优先保留窗口外草稿高程】 [ROAD-PROFILE-PINS] stations={} retained={} retainedWholePairs={}",
                    candidate.size(), count, wholePairCount);
            try {
                Profile result;
                for (int attempt = 0; ; attempt++) {
                    try {
                        result = solve.apply(candidate);
                        break;
                    } catch (ProfileConflict.Rejected failure) {
                        if (!mayExtend || attempt >= MAX_RETAINED_PROFILE_RETRIES || !ProfileCandidateScope.hasRecoveryTime()
                                || !RetainedProfileConstraints.releaseConflictingDraftHeights(fixed, previous, anchors, trial, failure.conflict(), attempt + 1)) {
                            throw failure;
                        }
                    }
                }
                // 后续平台仍要继承本核心的来源；下游拒绝不能误入本次求解的草稿释放与重算循环。
                return continuation.apply(result);
            } finally {
                if (enclosing == null) RETAINED_HEIGHTS.remove();
                else RETAINED_HEIGHTS.set(enclosing);
            }
        }
    }

    static boolean[] retainedWholeStepPairs(List<BlockPos> centers) {
        var retained = RETAINED_HEIGHTS.get();
        var pairs = ProfileCandidateScope.approvedGradePairs(centers);
        if (retained == null || !retained.centers().equals(centers)) return pairs;
        for (int i = 0; i < retained.wholeStepPairs().length; i++) {
            if (!retained.wholeStepPairs()[i]) continue;
            if (pairs == null) pairs = new boolean[retained.wholeStepPairs().length];
            pairs[i] = true;
        }
        return pairs;
    }

    static boolean[] retainedTrialStations(List<RoadSegmentPlacement> segments) {
        var retained = RETAINED_HEIGHTS.get();
        var centers = segments.stream().map(RoadSegmentPlacement::middlePos).toList();
        if (retained == null || retained.trial() == null
                || !ProfileCandidateScope.sameColumns(retained.centers(), centers)) return new boolean[segments.size()];
        return retained.trial().clone();
    }

    static ProfileDpSource.Constraints retainHeightConstraints(List<BlockPos> centers, ProfileDpSource.Constraints constraints) {
        return retainHeightConstraints(centers, constraints, -1, -1);
    }

    static ProfileDpSource.Constraints retainHeightConstraints(List<BlockPos> centers,
            ProfileDpSource.Constraints constraints, int step, int perTwo) {
        var retained = RETAINED_HEIGHTS.get();
        if (retained == null || !retained.centers().equals(centers)) return constraints;
        if (step >= 0) {
            // 按正式坡限一次找出必然矛盾的草稿锁高，避免每次只放两站就耗尽依赖重解轮次。
            RetainedProfileConstraints.releaseIncompatibleDraftHeights(retained.heights(), retained.fixed(),
                    retained.soft(), constraints, step, perTwo,
                    step == 1 && perTwo == 1 ? retained.wholeStepPairs() : null);
        }
        int[] pin = constraints.pin().clone();
        boolean[] fixed = constraints.pinnedStations().clone();
        for (int i = 0; i < fixed.length; i++) {
            if (!retained.fixed()[i]) continue;
            if (fixed[i] && pin[i] != retained.heights()[i]) {
                throw new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT,
                        i, i, pin[i], retained.heights()[i]));
            }
            pin[i] = retained.heights()[i];
            fixed[i] = true;
        }
        return new ProfileDpSource.Constraints(pin,
                constraints.mustBeCovered(), constraints.minCover(), constraints.deckFloor(), fixed, constraints.gradeWindow(),
                constraints.ceilingY());
    }

    static void recordFootprintFailure(BiConsumer<Profile, ProfileConflict> output,
            Profile profile, ProfileConflict conflict) {
        if (profile == null) return;
        ProfileCandidateScope.rememberUsableProfile(profile);
        try {
            output.accept(profile, conflict);
            TaskFailures.throwIfInterrupted();
        } catch (RuntimeException failure) {
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            // 诊断损坏不能覆盖真实规划拒绝，也不能把未通过的路线交付施工。
            Road.LOGGER.warn("【完整路幅失败快照交接失败】 conflict={} cause={}", conflict, failure.toString());
        }
    }

    static RoadDataValidator.FootprintClash localFootprintClash(Profile before, Profile candidate,
            int width, BlockPos conflict) {
        // 按实际路面三维坐标保留同列的每一层，普通单层道路无需为每站另建高度集合。
        var previous = HashSet.<BlockPos>newHashSet(before.segments().size());
        for (int i = 0; i < before.segments().size(); i++) {
            previous.add(before.segments().get(i).middlePos().atY(before.heights().get(i)));
        }
        // 新占地、改高列和本次冲突邻域都必须已安全，不能用远处未修的旧冲突否决修复进展。
        // 中心携带原地形Y，局部搜索携带定稿Y，比较身份须用XZ及各层真实路面高。
        return clashAtNewFootprint(before.segments(), candidate, width, i -> {
            var center = candidate.segments().get(i).middlePos();
            return !previous.contains(center.atY(candidate.heights().get(i)))
                    || conflict != null && Math.max(Math.abs((long) center.getX() - conflict.getX()),
                            Math.abs((long) center.getZ() - conflict.getZ())) <= width + 4;
        });
    }

    static void requireFinalFootprint(RoadData road) {
        requireFinalFootprint(road, (profile, conflict) -> {});
    }

    static void requireFinalFootprint(RoadData road, BiConsumer<Profile, ProfileConflict> failureOutput) {
        var profile = Profile.fromRoad(road);
        try {
            checkedProfile(profile, road.width());
        } catch (ProfileConflict.Rejected failure) {
            recordFootprintFailure(failureOutput, profile, failure.conflict());
            throw failure;
        }
    }

    /** 后处理换高或重分类后也要有机会规划局部旁路，不能直到发布前才发现争用。 */
    static RoadData repairFinalFootprint(RoadData road, Function<List<RoadSegmentPlacement>, Profile> profiles,
            Search search, BiConsumer<Profile, ProfileConflict> failureOutput) {
        var initial = Profile.fromRoad(road);
        if (clashAtNewFootprint(List.of(), initial, road.width()) == null) return road;
        ProfileCandidateScope.beginProfile(road.roadSegmentList());
        Road.LOGGER.info("【后处理路幅冲突交回局部规划】 [ROAD-PROFILE-FOOTPRINT] phase=postprocessing owners={}->{} stations={}",
                road.ownerA2dKey(), road.ownerB2dKey(), road.roadSegmentList().size());
        Function<List<RoadSegmentPlacement>, Profile> decorated = candidate -> {
            if (candidate == road.roadSegmentList()) return initial;
            if (!keepsConstructionMetadata(road, candidate)) {
                throw new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.NO_FEASIBLE_PROFILE, -1, -1, 0, 0));
            }
            var profile = profiles.apply(candidate);
            return new Profile(profile.segments(), retainConstructionMetadata(profile.spans(), road.spans()),
                    profile.heights(), profile.pavementMode());
        };
        if (ProfileCandidateScope.supportsLegacy(profiles)) decorated = ProfileCandidateScope.recoverable(decorated);
        try {
            var result = solve(road.roadSegmentList(), road.width(), decorated,
                    (candidate, conflict, accept) -> {}, search, null, failureOutput);
            return withProfile(road, result);
        } catch (ProfileConflict.Rejected failure) {
            // 初稿已有可用高程。局修穷尽后只隔离仍争用的路幅，保留其它可施工路段。
            var gapped = ProfileGapRecovery.retainAfterRepairs(road, initial.pavementMode());
            if (gapped == null) throw failure;
            return gapped;
        }
    }

    static RoadData retainFootprintGaps(RoadData road) {
        return retainFootprintGaps(road, SegmentPaver.pavementMode(road));
    }

    static RoadData retainFootprintGaps(RoadData road, PavementMode mode) {
        return retainFootprintGaps(road, mode, null);
    }

    static RoadData retainFootprintGaps(RoadData road, PavementMode mode, BitSet eligible) {
        return retainFootprintGaps(road, mode, eligible, null);
    }

    static RoadData retainFootprintGaps(RoadData road, PavementMode mode, BitSet eligible, BitSet turns) {
        var current = road;
        var stopped = new BitSet();
        // 局修搜索半径包含重栅格需要的缓冲站。实际停铺只隔离相撞站，再验邻站的半砖与净空。
        while (true) {
            TaskFailures.throwIfInterrupted();
            var hits = RoadDataValidator.footprintGapStations(current, mode, eligible, turns);
            TaskFailures.throwIfInterrupted();
            if (hits.isEmpty()) return current;
            if (hits.intersects(stopped) || cutsJunction(current, hits)) return null;
            stopped.or(hits);
            var spans = new ArrayList<>(current.spans());
            for (int station = hits.nextSetBit(0); station >= 0; station = hits.nextSetBit(station + 1)) {
                var center = current.roadSegmentList().get(station).middlePos();
                spans.add(new RoadSpan(center, center, SpanType.PROTECTED_GAP, "profile-conflict"));
            }
            current = new RoadData(current.width(), current.roadType(), current.materials(), current.slabMaterials(),
                    current.roadSegmentList(), spans, current.targetY(), current.ownerA2dKey(), current.ownerB2dKey());
            Road.LOGGER.warn("【局修未解路幅保留局部缺口，其余路段继续】 [ROAD-PROFILE-GAP] stations={} first={} last={}",
                    hits.cardinality(), hits.nextSetBit(0), hits.length() - 1);
        }
    }

    /** 单点锚可被两条同层路腿共用，跨度索引只能标记其中一站。保留两侧实际交汇的铺面。 */
    private static boolean cutsJunction(RoadData road, BitSet hits) {
        var masks = ConstructionSpanMasks.of(road, 0);
        var segments = road.roadSegmentList();
        var pointAnchors = new HashSet<BlockPos>();
        for (var span : road.spans()) {
            if (span.type() == SpanType.JUNCTION_ANCHOR && span.start().equals(span.end())) pointAnchors.add(span.start());
        }
        for (int i = hits.nextSetBit(0); i >= 0; i = hits.nextSetBit(i + 1)) {
            if (masks.junctionAt(i)) return true;
        }
        if (pointAnchors.isEmpty()) return false;
        for (int i = 0; i < segments.size(); i++) {
            if (!pointAnchors.contains(segments.get(i).middlePos())) continue;
            // 路口的每条腿至少要连续铺至本路半幅之外，否则仍保留的接驳元数据会错误宣告贯通。
            int radius = road.width() / 2;
            int gap = hits.nextSetBit(Math.max(0, i - radius));
            if (gap >= 0 && gap <= i + radius) return true;
        }
        return false;
    }

    static Profile checkedProfile(Profile profile, int width) {
        // 首稿同样可能是紧折返，不能只验改线新增的列，让施工再互相挖掉两条路腿的路底。
        var clash = clashAtNewFootprint(List.of(), profile, width);
        if (clash != null) throw footprintRejection(profile, clash);
        return profile;
    }

    static ProfileConflict.Rejected footprintRejection(Profile profile, RoadDataValidator.FootprintClash clash) {
        Road.LOGGER.info("【定稿完整路幅争用净空，交回规划比选】 [ROAD-PROFILE-FOOTPRINT] pos={} stations={}/{} profileY={}/{} centers={}/{} pavementConflict={}",
                clash.column(), clash.earlier(), clash.later(), profile.heights().get(clash.earlier()),
                profile.heights().get(clash.later()), profile.segments().get(clash.earlier()).middlePos(),
                profile.segments().get(clash.later()).middlePos(), clash.pavementConflict());
        return new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.SLOPE_WINDOW,
                clash.later(), clash.earlier(), profile.heights().get(clash.later()),
                profile.heights().get(clash.earlier()), clash.column()));
    }

    /** 新建整格资格关闭时，也要交付旧路腿仍实际使用的明确许可，不能全路清除或全路重授。 */
    static List<RoadSegmentPlacement> retainPermittedSteepStations(List<RoadSegmentPlacement> segments, List<Integer> heights) {
        var pairs = retainedWholeStepPairs(segments.stream().map(RoadSegmentPlacement::middlePos).toList());
        return pairs == null ? ProfileCandidateGeometry.clearSteepStations(segments) : ProfileCandidateGeometry.markSteepStations(segments, heights, false, pairs);
    }

    /** 施工改线后也可能出现新的岸口冲突；发布时把重算过的站序、跨度和高度一起替换。 */
    static RoadData resettleConstructionRepair(RoadData repaired,
            Function<List<RoadSegmentPlacement>, Profile> profiles, LandingSearch landing, Predicate<RoadData> buildable) {
        var segments = repaired.roadSegmentList();
        try {
            var next = withProfile(repaired, profiles.apply(segments));
            if (buildable.test(next)) return next;
            // 这条候选已经通过施工修复，可继续交给终验。重算纵断面不能重新引入超预算的挖填。
            Road.LOGGER.info("【重算纵断面超出施工预算，沿用已通过挖填检查的施工候选】");
            return repaired;
        } catch (ProfileConflict.Rejected failure) {
            var conflict = failure.conflict();
            var result = tryLandings(segments, candidate -> {
                if (!keepsConstructionMetadata(repaired, candidate)) return null;
                return profiles.apply(candidate);
            }, landing, conflict, profile -> buildable.test(withProfile(repaired, profile)));
            if (result != null) return withProfile(repaired, result);
            // 重新求坡没有候选时，已经能施工且几何有效的修复稿仍可交付。
            if (buildable.test(repaired)
                    && net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator.validateFinalRoad(repaired).valid()) {
                return repaired;
            }
            int center = repairStation(conflict, segments.size());
            if (center < 0) throw failure;
            throw new ProfileConflict.Rejected(conflict.atRepairCenter(segments.get(center).middlePos()));
        }
    }

    static Profile tryLandings(List<RoadSegmentPlacement> segments,
            Function<List<RoadSegmentPlacement>, Profile> profiles, LandingSearch landing,
            ProfileConflict conflict, Predicate<Profile> accept) {
        // 只有端点锁高才换入口；路中固定在已有路网上的锚点留给原有合并流程。
        if (conflict.reason() != ProfileConflict.Reason.LOCKED_HEIGHT
                || (conflict.station() != 0 && conflict.station() != segments.size() - 1)) return null;
        var result = new AtomicReference<Profile>();
        landing.tryCandidates(segments, conflict, candidate -> ProfileCandidateScope.gradeTrial(() -> {
            try {
                var profile = profiles.apply(candidate);
                if (profile == null || !accept.test(profile)) return false;
                result.set(profile);
                return true;
            } catch (ProfileConflict.Rejected refused) {
                Road.LOGGER.debug("【替代村口未通过纵断面】 原因={}", refused.conflict());
                return false;
            }
        }, Boolean.TRUE::equals));
        return result.get();
    }

    static List<RoadSpan> retainConstructionMetadata(List<RoadSpan> physical, List<RoadSpan> previous) {
        var retained = new ArrayList<>(physical);
        for (RoadSpan span : previous) {
            if (RoadCrossingOps.isConstructionRepairMetadata(span)
                    || span.type() == SpanType.TUNNEL_JUNCTION) retained.add(span);
        }
        return retained;
    }

    private static boolean keepsConstructionMetadata(RoadData road, List<RoadSegmentPlacement> candidate) {
        if (road.spans().stream().noneMatch(RoadCrossingOps::isConstructionRepairMetadata)) return true;
        var retained = new IdentityHashMap<RoadSegmentPlacement, Integer>();
        for (int i = 0; i < candidate.size(); i++) retained.put(candidate.get(i), i);
        var old = road.roadSegmentList();
        var centers = old.stream().map(RoadSegmentPlacement::middlePos).toList();
        for (RoadSpan span : road.spans()) {
            if (!RoadCrossingOps.isConstructionRepairMetadata(span)) continue;
            int start = centers.indexOf(span.start()), end = centers.indexOf(span.end());
            if (start < 0 || end < 0) return false;
            int first = Math.min(start, end), last = Math.max(start, end);
            Integer next = retained.get(old.get(first));
            // 保护缺口和共用路段指向整段原有占地。仅有两个同坐标端点不足以证明中间没改线。
            if (next == null || next + last - first >= candidate.size()) return false;
            for (int i = first; i <= last; i++) {
                if (candidate.get(next + i - first) != old.get(i)) return false;
            }
        }
        return true;
    }

    static RoadData withProfile(RoadData road, Profile profile) {
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                profile.segments(), profile.spans(), profile.heights(), road.ownerA2dKey(), road.ownerB2dKey());
    }

    /** 河岸延伸重新求解；干谷只分类最终路面，不能再钉回原始陡岸。 */
    static Profile finish(Profile initial,
            Function<List<RoadSpan>, List<RoadSpan>> extendRiverBanks,
            Function<List<RoadSpan>, Profile> solve,
            Function<Profile, List<RoadSpan>> classifyDry) {
        var current = initial;
        for (int pass = 0; pass < 3; pass++) {
            var extended = extendRiverBanks.apply(current.spans());
            if (extended.equals(current.spans())) break;
            current = solve.apply(extended);
        }
        // 干谷来自最终路面与最低占地的差值；重新求桥弦会覆盖已经合法的缓坡。
        return new Profile(current.segments(), classifyDry.apply(current), current.heights(), current.pavementMode());
    }

    static int repairStation(ProfileConflict conflict, int size) {
        int station = conflict.station(), limiter = conflict.limitingStation();
        if (station < 0 || station >= size || limiter < 0 || limiter >= size) return -1;
        // 固定入口本身不可搬；优先绕过限制它的低洼点。挖方卡在独立山体时改绕该山体。
        return switch (conflict.reason()) {
            case LOCKED_HEIGHT -> limiter > 0 && limiter < size - 1 ? limiter : (station + limiter) / 2;
            case CUT_BUDGET, SLOPE_WINDOW -> station;
            case COVER -> -1;
            // 同层自交/折返的端点歧义保留限制站，交给外层局修绕开中间站。
            case NO_FEASIBLE_PROFILE -> limiter > 0 && limiter < size - 1 ? (station + limiter) / 2 : -1;
        };
    }

    static RoadDataValidator.FootprintClash clashAtNewFootprint(List<RoadSegmentPlacement> before, Profile candidate, int width) {
        return clashAtNewFootprint(before, candidate, width, i -> false);
    }

    static RoadDataValidator.FootprintClash clashAtNewFootprint(List<RoadSegmentPlacement> before, Profile candidate, int width,
            java.util.function.IntPredicate heightChanged) {
        // 薄剖面没有材料列表，真实铺面模式仍须进入终验，不能因“空材料”漏掉共列净空争用。
        TaskFailures.throwIfInterrupted();
        var clash = RoadDataValidator.findFootprintClash(candidate.geometry(width), before, heightChanged, candidate.pavementMode());
        TaskFailures.throwIfInterrupted();
        return clash;
    }

}
