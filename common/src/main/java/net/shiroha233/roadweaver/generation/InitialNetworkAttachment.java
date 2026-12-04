/* 文件职责：在开局规划中比较接入已定稿道路的候选。 */
package net.shiroha233.roadweaver.generation;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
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
    private static final int MIN_NEW_BLOCKS_SAVED = 32;
    private static final double MAX_TOTAL_DETOUR = 1.25;

    private InitialNetworkAttachment() {}

    record Candidate(StructureConnection original, StructureConnection branch, PlannedPathKey donor,
                     long savedDonor, BlockPos anchor, double score, double donorLength, RoadData donorDraft) {}

    /** 先处理直达失败的边，再试能明显减少新建工程的成路。两类候选共用同一预算。 */
    static Map<PlannedPathKey, Candidate> run(ServerLevel level, List<StructureConnection> pending,
            List<StructureConnection> requested, List<StructureConnection> current,
            List<RoadData> generated, Map<PlannedPathKey, GenResult> resolved,
            int step, int radius) throws InterruptedException, ExecutionException {
        if (radius <= 0) return Map.of();
        var occupied = new HashSet<PlannedPathKey>();
        for (var edge : current) occupied.add(PlannedPathKey.of(edge));
        var comparisons = new LinkedHashSet<>(pending);
        comparisons.addAll(requested);
        var proposed = new ArrayList<Candidate>();
        int inspected = 0;
        for (var edge : comparisons) {
            if (proposed.size() >= MAX_PER_BATCH || inspected++ >= MAX_PER_BATCH) break;
            if (ConnectionDeletionService.shouldAbort(level, edge)
                    || RoadGenerationService.isPlayerRouteSafe(level, edge)) continue;
            var donors = new LinkedHashSet<>(generated);
            var direct = directRoad(edge, resolved);
            boolean compareDirect = direct != null && !direct.hasProtectedGap();
            if (compareDirect && direct.roadSegmentList().size() < MIN_NEW_BLOCKS_SAVED + 8) continue;
            var saved = new HashSet<Long>();
            for (var target : List.of(edge.from(), edge.to())) {
                var roads = awaitInitialFuture(level, RoadShardStorage.queryRectAsync(level,
                        target.getX() - radius, target.getZ() - radius,
                        target.getX() + radius, target.getZ() + radius));
                for (var road : roads) if (donors.add(road)) saved.add(RoadShardStorage.computeFingerprint(road));
            }
            var options = candidates(edge, donors, saved, radius);
            int before = proposed.size();
            double directLength = compareDirect ? length(direct) : 0;
            for (var candidate : options) {
                if (proposed.size() >= MAX_PER_BATCH) break;
                double lowerBound = distance(candidate.branch().from(), candidate.anchor());
                if (compareDirect && !worthReplacing(directLength, lowerBound, candidate.donorLength())) continue;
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
            awaitInitialFuture(level, RouteRefinementOps.refineInitialAttachmentBatchAsync(level, bounds, branches, step));
            InitialGenerationProgressTracker.setRoutePhaseOperation(phase, "generating");
            drafts = InitialRouteSubmitOps.submitAndCollectAtStep(level, branches, step);
        }
        var accepted = selectCandidates(proposed, drafts.results(), resolved);
        for (var entry : accepted.entrySet()) {
            var originalKey = entry.getKey();
            var candidate = entry.getValue();
            RoadData branch = drafts.results().get(PlannedPathKey.of(candidate.branch())).road();
            resolved.put(originalKey, new GenResult(originalKey, candidate.branch(),
                    RoadGenerationService.InitialTaskResult.COMPLETED, branch));
            generated.add(branch);
        }
        LOGGER.info("【开局规划借道批次结束】 [ROAD-ATTACH-SUMMARY] attempted={} selected={} elapsedMs={}",
                proposed.size(), accepted.size(), (System.nanoTime() - started) / 1_000_000L);
        InitialGenerationProgressTracker.settleRoutePhase(phase, accepted.size(), proposed.size() - accepted.size(),
                0, 0, "finished");
        return accepted;
    }

    /** 按真实生成的候选选路，单个接点拒绝也要继续比较其余接点。 */
    static Map<PlannedPathKey, Candidate> selectCandidates(List<Candidate> proposed,
            Map<PlannedPathKey, GenResult> drafts, Map<PlannedPathKey, GenResult> resolved) {
        var accepted = new HashMap<PlannedPathKey, Candidate>();
        var acceptedCosts = new HashMap<PlannedPathKey, Double>();
        var proposedDonors = new HashSet<PlannedPathKey>();
        for (var candidate : proposed) proposedDonors.add(candidate.donor());
        for (var candidate : proposed) {
            var originalKey = PlannedPathKey.of(candidate.original());
            var branchKey = PlannedPathKey.of(candidate.branch());
            var result = drafts.get(branchKey);
            RoadData branch = result != null && result.result() == RoadGenerationService.InitialTaskResult.COMPLETED
                    ? result.road() : null;
            RoadData direct = directRoad(candidate.original(), resolved);
            boolean compareDirect = direct != null && !direct.hasProtectedGap();
            double directLength = compareDirect ? length(direct) : 0;
            double branchLength = branch == null ? Double.POSITIVE_INFINITY : length(branch);
            double cost = cost(branchLength, candidate.donorLength());
            String rejection = branch == null ? "no_buildable_branch"
                    : branch.hasProtectedGap() ? "branch_protected_gap"
                    : !matchesBranch(branch, candidate) ? "branch_anchor_mismatch"
                    : seamRejection(branch, candidate.donorDraft(), candidate);
            String reason = rejection != null ? rejection
                    : compareDirect && proposedDonors.contains(ownerKey(direct)) ? "direct_used_as_donor"
                    : compareDirect && !worthReplacing(directLength, branchLength, candidate.donorLength()) ? "direct_preferred"
                    : cost >= acceptedCosts.getOrDefault(originalKey, Double.POSITIVE_INFINITY) ? "better_branch_exists"
                    : "shortlisted";
            LOGGER.info("【开局规划借道结果】 [ROAD-ATTACH-CANDIDATE] from={} to={} anchor={} donor={} directLength={} branchLength={} donorLength={} reason={} conflict={}",
                    candidate.original().from(), candidate.original().to(), candidate.anchor(), candidate.donor(),
                    directLength, branchLength, candidate.donorLength(), reason, result == null ? null : result.profileConflict());
            if (!"shortlisted".equals(reason)) continue;
            accepted.put(originalKey, candidate);
            acceptedCosts.put(originalKey, cost);
        }
        return Map.copyOf(accepted);
    }

    private static RoadData directRoad(StructureConnection edge, Map<PlannedPathKey, GenResult> resolved) {
        var result = resolved.get(PlannedPathKey.of(edge));
        if (result == null || result.road() == null || !result.road().hasOwnerPair()) return null;
        return ownerKey(result.road()).equals(flatKey(edge)) ? result.road() : null;
    }

    static boolean worthReplacing(double direct, double branch, double donor) {
        // 留出明显的新建量差额，避免为省几格把玩家导向长距离绕路。
        return direct - branch >= MIN_NEW_BLOCKS_SAVED && branch + donor <= direct * MAX_TOTAL_DETOUR;
    }

    private static double cost(double branch, double donor) {
        return branch + (branch + donor) * 0.5;
    }

    private static double length(RoadData road) {
        double length = 0;
        var stations = road.roadSegmentList();
        for (int i = 1; i < stations.size(); i++) {
            length += distance(stations.get(i - 1).middlePos(), stations.get(i).middlePos());
        }
        return length;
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
            found.add(new Candidate(original, branch, key, savedDonor, anchor, cost(newLength, remaining), remaining, road));
        }
    }

    static boolean matchesBranch(RoadData branch, Candidate candidate) {
        if (!branch.hasOwnerPair() || branch.hasProtectedGap()
                || !ownerKey(branch).equals(flatKey(candidate.branch()))) return false;
        int last = branch.roadSegmentList().size() - 1;
        return last >= 1 && (matchesStation(branch, 0, candidate.anchor()) || matchesStation(branch, last, candidate.anchor()));
    }

    static boolean matchesDonor(RoadData road, Candidate candidate) {
        return donorStation(road, candidate) >= 0;
    }

    private static int donorStation(RoadData road, Candidate candidate) {
        if (!usableDonor(road) || !ownerKey(road).equals(candidate.donor())) return -1;
        var mask = ConstructionSpanMasks.of(road, 8);
        if (mask.unmatchedCount() != 0) return -1;
        for (int i = 2; i + 2 < road.roadSegmentList().size(); i++) {
            if (isJoinable(mask, i) && matchesStation(road, i, candidate.anchor())) return i;
        }
        return -1;
    }

    private static String seamRejection(RoadData branch, RoadData donor, Candidate candidate) {
        int join = donorStation(donor, candidate);
        if (join < 0) return "donor_missing_or_anchor_changed";
        var original = candidate.original();
        var goal = candidate.branch().from().equals(original.from().atY(0)) ? original.to() : original.from();
        return checkSeam(branch, donor, join, candidate.anchor(),
                distance(donor.roadSegmentList().getFirst().middlePos(), goal)
                        < distance(donor.roadSegmentList().getLast().middlePos(), goal));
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
                    : seamRejection(branch, donor, candidate);
            if (reason != null) rejected.add(branchKey);
            LOGGER.info("【开局借道路口终验】 [ROAD-ATTACH-FINAL] from={} to={} anchor={} reason={}",
                    candidate.original().from(), candidate.original().to(), candidate.anchor(),
                    reason == null ? "selected" : reason);
        }
        return rejected;
    }

    static Set<PlannedPathKey> discardAlternatives(List<RoadData> finalRoads, Iterable<Candidate> attachments,
                                                   LongFunction<RoadData> saved) {
        var discarded = rejectUnconnected(finalRoads, attachments, saved);
        for (var candidate : attachments) {
            // 借道最终通过才删除原直达线；备选没通过时仍可下发已经终验的原线。
            if (!discarded.contains(flatKey(candidate.branch()))) discarded.add(flatKey(candidate.original()));
        }
        return discarded;
    }

    static Set<PlannedPathKey> provisionalEdges(Iterable<Candidate> attachments) {
        var edges = new HashSet<PlannedPathKey>();
        for (var candidate : attachments) {
            // 两个备选还未决定，不能让其它道路在批量合并时依赖其中任何一条。
            edges.add(flatKey(candidate.original()));
            edges.add(flatKey(candidate.branch()));
        }
        return edges;
    }

    static List<StructureConnection> publishedJunctions(Iterable<Candidate> attachments, PersistedBatch persisted) {
        var junctions = new ArrayList<StructureConnection>();
        for (var candidate : attachments) {
            var branch = candidate.branch();
            var key = flatKey(branch);
            if (!persisted.edges().contains(key) || persisted.protectedEdges().contains(key)) continue;
            var original = candidate.original();
            var goal = branch.from().equals(original.from().atY(0)) ? original.to() : original.from();
            // 主路的所有者边不会在接点拆开，用已验收的共用路段补齐统计图。
            junctions.add(new StructureConnection(candidate.anchor(), goal, ConnectionStatus.COMPLETED));
        }
        return junctions;
    }

    static PlannedPathKey flatKey(StructureConnection edge) {
        return PlannedPathKey.of(edge.from().atY(0), edge.to().atY(0));
    }

    private static boolean matchesStation(RoadData road, int station, BlockPos anchor) {
        return road.targetY().size() == road.roadSegmentList().size()
                && road.roadSegmentList().get(station).middlePos().atY(road.targetY().get(station)).equals(anchor);
    }

    private static double distance(BlockPos a, BlockPos b) {
        return Math.hypot((double) a.getX() - b.getX(), (double) a.getZ() - b.getZ());
    }

    private static String checkSeam(RoadData branch, RoadData donor, int join, BlockPos anchor, boolean goalAtStart) {
        int branchLast = branch.roadSegmentList().size() - 1;
        int branchEnd = branch.roadSegmentList().getFirst().middlePos().atY(anchor.getY()).equals(anchor) ? 0 : branchLast;
        int branchStep = branchEnd == 0 ? 1 : -1;
        int donorStep = goalAtStart ? -1 : 1;
        // 检查主路朝目的地的出口。横向支路和顺向合流共用同一个施工列判据。
        int radius = Math.max(2, (Math.max(branch.width(), donor.width()) + 1) / 2 + 1);
        var branchColumns = columns(branch, branchEnd, branchStep, radius);
        var donorColumns = columns(donor, join, donorStep, radius);
        var behindDonor = columns(donor, join, -donorStep, radius);
        if (branchColumns == null || donorColumns == null || behindDonor == null) return "junction_approach_width_or_span";
        // 两份施工计划都会写重合列。路表高程不同会使较高路面盖住下方净空或形成台阶。
        for (var column : branchColumns.entrySet()) {
            var forward = donorColumns.get(column.getKey());
            var backward = behindDonor.get(column.getKey());
            if ((forward != null && !column.getValue().equals(forward))
                    || (backward != null && !column.getValue().equals(backward))) return "junction_shared_column_grade";
        }
        return null;
    }

    private static Map<Long, Integer> columns(RoadData road, int start, int direction, int radius) {
        var mask = ConstructionSpanMasks.of(road, 0);
        if (mask.unmatchedCount() != 0) return null;
        var columns = new HashMap<Long, Integer>();
        var stations = road.roadSegmentList();
        var footprint = new LongOpenHashSet();
        for (int offset = 0; offset <= radius; offset++) {
            int i = start + direction * offset;
            if (i < 0 || i >= stations.size()) return offset >= 2 ? columns : null;
            // 洞口、桥面和缺口使用各自的断面，不能当作可从侧面接入的普通铺面。
            if (mask.preserveGradeAt(i) || mask.tunnelAt(i) || mask.protectedGapAt(i)) return null;
            var station = stations.get(i);
            footprint.clear();
            for (var pos : station.positions()) {
                long key = pos.atY(0).asLong();
                footprint.add(key);
                columns.merge(key, road.targetY().get(i), Math::max);
            }
            if (!footprint.contains(station.middlePos().atY(0).asLong()) || footprint.size() < road.width()) return null;
        }
        return columns;
    }
}
