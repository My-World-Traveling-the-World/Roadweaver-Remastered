/* 文件职责：在开局规划中比较接入已定稿道路的候选。 */
package net.shiroha233.roadweaver.generation;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.function.LongFunction;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import net.shiroha233.roadweaver.planning.RouteRefinementOps;
import net.shiroha233.roadweaver.planning.path.PlannedPathKey;
import net.shiroha233.roadweaver.planning.path.PlannedJunctionPins;
import net.shiroha233.roadweaver.generation.progress.InitialGenerationProgressTracker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import static net.shiroha233.roadweaver.generation.InitialGenManager.*;
import static net.shiroha233.roadweaver.generation.InitialPlanLifecycleOps.ownerKey;

final class InitialNetworkAttachment {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final int MAX_PER_ROUTE = 3;
    private static final int MAX_PER_BATCH = 8;
    private static final int MIN_ANCHOR_SPACING = 16;

    private InitialNetworkAttachment() {}

    record Candidate(StructureConnection original, StructureConnection branch, PlannedPathKey donor,
                     long savedDonor, BlockPos anchor, double score) {}

    /** 在整路重算前先用已验收主路；每轮限量，避免借道失败又重采整张网。 */
    static Map<PlannedPathKey, Candidate> run(ServerLevel level, List<StructureConnection> pending,
            List<StructureConnection> current, List<RoadData> generated, Map<PlannedPathKey, GenResult> resolved,
            int step, int radius) throws InterruptedException, ExecutionException {
        if (pending.isEmpty() || radius <= 0) return Map.of();
        var occupied = new HashSet<PlannedPathKey>();
        for (var edge : current) occupied.add(PlannedPathKey.of(edge));
        var proposed = new ArrayList<Candidate>();
        int inspected = 0;
        for (var edge : pending) {
            if (proposed.size() >= MAX_PER_BATCH || inspected++ >= MAX_PER_BATCH) break;
            if (ConnectionDeletionService.shouldAbort(level, edge)
                    || RoadGenerationService.isPlayerRouteSafe(level, edge)) continue;
            var donors = new LinkedHashSet<>(generated);
            var saved = new HashSet<Long>();
            for (var target : List.of(edge.from(), edge.to())) {
                var roads = awaitInitialFuture(level, RoadShardStorage.queryRectAsync(level,
                        target.getX() - radius, target.getZ() - radius,
                        target.getX() + radius, target.getZ() + radius));
                for (var road : roads) if (donors.add(road)) saved.add(RoadShardStorage.computeFingerprint(road));
            }
            var options = candidates(edge, donors, saved, radius);
            int before = proposed.size();
            for (var candidate : options) {
                if (proposed.size() >= MAX_PER_BATCH) break;
                if (occupied.add(PlannedPathKey.of(candidate.branch()))) proposed.add(candidate);
            }
            LOGGER.info("【开局规划借道筛选】 [ROAD-ATTACH-OPTIONS] from={} to={} donors={} eligible={} submitted={}",
                    edge.from(), edge.to(), donors.size(), options.size(), proposed.size() - before);
        }
        if (proposed.isEmpty()) return Map.of();
        var branches = proposed.stream().map(Candidate::branch).toList();
        long started = System.nanoTime();
        var phase = InitialGenerationProgressTracker.RoutePhase.CANDIDATE;
        InitialGenerationProgressTracker.beginRoutePhase(phase, branches.size(), "planning");
        var pins = new HashMap<PlannedPathKey, BlockPos>();
        for (var candidate : proposed) pins.put(PlannedPathKey.of(candidate.branch()), candidate.anchor());
        BatchGenerationResult drafts;
        try (var ignored = new PlannedJunctionPins(level, pins)) {
            awaitInitialFuture(level, RouteRefinementOps.prepareConnectivityCandidates(level, branches));
            var bounds = branchBounds(branches);
            awaitInitialFuture(level, RouteRefinementOps.refineInitialBatchAsync(level, bounds, branches, step, null, 0));
            InitialGenerationProgressTracker.setRoutePhaseOperation(phase, "generating");
            drafts = InitialRouteSubmitOps.submitAndCollectAtStep(level, branches, step);
        }
        var accepted = new HashMap<PlannedPathKey, Candidate>();
        for (var candidate : proposed) {
            var originalKey = PlannedPathKey.of(candidate.original());
            var branchKey = PlannedPathKey.of(candidate.branch());
            var result = drafts.results().get(branchKey);
            RoadData branch = result == null ? null : result.road();
            String reason = accepted.containsKey(originalKey) ? "preferred_candidate_already_selected"
                    : branch == null ? "no_buildable_branch"
                    : branch.hasProtectedGap() ? "branch_protected_gap"
                    : !matchesBranch(branch, candidate) ? "branch_anchor_mismatch" : "selected";
            LOGGER.info("【开局规划借道结果】 [ROAD-ATTACH-CANDIDATE] from={} to={} anchor={} donor={} score={} reason={} conflict={}",
                    candidate.original().from(), candidate.original().to(), candidate.anchor(), candidate.donor(),
                    candidate.score(), reason, result == null ? null : result.profileConflict());
            if (!"selected".equals(reason)) continue;
            accepted.put(originalKey, candidate);
            resolved.put(originalKey, new GenResult(originalKey, candidate.branch(),
                    RoadGenerationService.InitialTaskResult.COMPLETED, branch));
            generated.add(branch);
        }
        LOGGER.info("【开局规划借道批次结束】 [ROAD-ATTACH-SUMMARY] attempted={} selected={} elapsedMs={}",
                proposed.size(), accepted.size(), (System.nanoTime() - started) / 1_000_000L);
        InitialGenerationProgressTracker.settleRoutePhase(phase, accepted.size(), proposed.size() - accepted.size(),
                0, 0, "finished");
        return Map.copyOf(accepted);
    }

    /** 按新建支路定采样范围，不能为几个路口重新采出生点全域。 */
    private static int[] branchBounds(List<StructureConnection> branches) {
        int[] bounds = {Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE};
        for (var branch : branches) {
            bounds[0] = Math.min(bounds[0], Math.min(branch.from().getX(), branch.to().getX()));
            bounds[1] = Math.min(bounds[1], Math.min(branch.from().getZ(), branch.to().getZ()));
            bounds[2] = Math.max(bounds[2], Math.max(branch.from().getX(), branch.to().getX()));
            bounds[3] = Math.max(bounds[3], Math.max(branch.from().getZ(), branch.to().getZ()));
        }
        return bounds;
    }

    static List<Candidate> candidates(StructureConnection original, Iterable<RoadData> donors,
                                      Set<Long> saved, int radius) {
        var found = new ArrayList<Candidate>();
        for (var road : donors) {
            if (!usableDonor(road)
                    || road.roadSegmentList().size() < 5 || road.targetY().size() != road.roadSegmentList().size()) continue;
            var key = ownerKey(road);
            if (key.equals(PlannedPathKey.of(original))) continue;
            long fingerprint = saved.isEmpty() ? 0 : RoadShardStorage.computeFingerprint(road);
            collect(found, original, original.from(), original.to(), road, key, saved.contains(fingerprint) ? fingerprint : 0, radius);
            collect(found, original, original.to(), original.from(), road, key, saved.contains(fingerprint) ? fingerprint : 0, radius);
        }
        found.sort(Comparator.comparingDouble(Candidate::score)
                .thenComparingInt(c -> c.anchor().getX()).thenComparingInt(c -> c.anchor().getZ())
                .thenComparingInt(c -> c.anchor().getY()));
        var selected = new ArrayList<Candidate>(MAX_PER_ROUTE);
        for (var option : found) {
            if (selected.stream().anyMatch(other -> distance(other.anchor(), option.anchor()) < MIN_ANCHOR_SPACING)) continue;
            selected.add(option);
            if (selected.size() == MAX_PER_ROUTE) break;
        }
        return selected;
    }

    private static void collect(List<Candidate> found, StructureConnection original, BlockPos source, BlockPos goal,
                                RoadData road, PlannedPathKey key, long savedDonor, int radius) {
        if (!road.containsOwner(PlanningUtils.pos2dKey(goal)) || road.containsOwner(PlanningUtils.pos2dKey(source))) return;
        var stations = road.roadSegmentList();
        var mask = ConstructionSpanMasks.of(road, 8);
        // 站序方向以实测两端判定，存档所有者的顺序不能代替施工站序。
        boolean goalAtStart = distance(stations.getFirst().middlePos(), goal) < distance(stations.getLast().middlePos(), goal);
        double remaining = 0;
        double direct = distance(source, goal);
        for (int offset = 0, last = stations.size() - 1; offset <= last; offset++) {
            int i = goalAtStart ? offset : last - offset;
            BlockPos center = stations.get(i).middlePos();
            if (offset > 0) remaining += distance(center, stations.get(i + (goalAtStart ? -1 : 1)).middlePos());
            if (offset < 2 || offset > last - 2 || distance(center, goal) > radius || !isJoinable(mask, i)
                    || Math.abs(road.targetY().get(i + 1) - road.targetY().get(i - 1)) > 1
                    || distance(center, source) < 8) continue;
            BlockPos anchor = center.atY(road.targetY().get(i));
            double newLength = distance(source, anchor);
            if (newLength + remaining > direct * 1.75 || newLength >= direct) continue;
            // 以原路所有者键和实际定稿高度分别验收，避免把坐标对象携带的地表 Y 当成路面。
            var branch = new StructureConnection(source.atY(0), anchor.atY(0), ConnectionStatus.PLANNED);
            found.add(new Candidate(original, branch, key, savedDonor, anchor, newLength + (newLength + remaining) * 0.5));
        }
    }

    static boolean matchesBranch(RoadData branch, Candidate candidate) {
        if (!branch.hasOwnerPair() || branch.hasProtectedGap()
                || !ownerKey(branch).equals(flatKey(candidate.branch()))) return false;
        int last = branch.roadSegmentList().size() - 1;
        return last >= 1 && (matchesStation(branch, 0, candidate.anchor()) || matchesStation(branch, last, candidate.anchor()));
    }

    static boolean matchesDonor(RoadData road, Candidate candidate) {
        if (!usableDonor(road) || !ownerKey(road).equals(candidate.donor())) return false;
        var mask = ConstructionSpanMasks.of(road, 8);
        if (mask.unmatchedCount() != 0) return false;
        for (int i = 2; i + 2 < road.roadSegmentList().size(); i++) {
            if (isJoinable(mask, i) && matchesStation(road, i, candidate.anchor())) return true;
        }
        return false;
    }

    private static boolean usableDonor(RoadData road) {
        // 借道需要主路自已可通。跨越可以在主路的其它位置，复用段的下一重依赖先不纳入首版。
        return road != null && road.hasOwnerPair() && !road.hasProtectedGap()
                && road.spans().stream().noneMatch(span -> span.type() == SpanType.NETWORK_REUSE);
    }

    private static boolean isJoinable(ConstructionSpanMasks.Masks mask, int index) {
        for (int i = index - 2; i <= index + 2; i++) {
            if (mask.preserveGradeAt(i) || mask.tunnelAt(i)) return false;
        }
        return true;
    }

    static Set<PlannedPathKey> rejectUnconnected(List<RoadData> finalRoads, Iterable<Candidate> attachments,
                                                 LongFunction<RoadData> saved) {
        var indexed = new HashMap<PlannedPathKey, RoadData>();
        for (var road : finalRoads) if (road.hasOwnerPair()) indexed.put(ownerKey(road), road);
        var rejected = new HashSet<PlannedPathKey>();
        for (var candidate : attachments) {
            var branchKey = flatKey(candidate.branch());
            var branch = indexed.get(branchKey);
            var donor = indexed.get(candidate.donor());
            if (donor == null && candidate.savedDonor() != 0) donor = saved.apply(candidate.savedDonor());
            String reason = branch == null ? "branch_not_finalized"
                    : !matchesBranch(branch, candidate) ? "branch_anchor_changed"
                    : !matchesDonor(donor, candidate) ? "donor_missing_or_anchor_changed" : "selected";
            if (!"selected".equals(reason)) rejected.add(branchKey);
            LOGGER.info("【开局借道路口终验】 [ROAD-ATTACH-FINAL] from={} to={} anchor={} reason={}",
                    candidate.original().from(), candidate.original().to(), candidate.anchor(), reason);
        }
        return rejected;
    }

    private static PlannedPathKey flatKey(StructureConnection edge) {
        return PlannedPathKey.of(edge.from().atY(0), edge.to().atY(0));
    }

    private static boolean matchesStation(RoadData road, int station, BlockPos anchor) {
        return road.targetY().size() == road.roadSegmentList().size()
                && road.roadSegmentList().get(station).middlePos().atY(road.targetY().get(station)).equals(anchor);
    }

    private static double distance(BlockPos a, BlockPos b) {
        return Math.hypot((double) a.getX() - b.getX(), (double) a.getZ() - b.getZ());
    }
}
