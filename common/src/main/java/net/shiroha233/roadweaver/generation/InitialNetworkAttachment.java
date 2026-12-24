/* 文件职责：在开局规划中比较接入已定稿道路的候选。 */
package net.shiroha233.roadweaver.generation;
import net.shiroha233.roadweaver.route.RouteBuildRegistry;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.function.BiFunction;
import java.util.function.LongFunction;
import java.util.function.Predicate;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.generation.InitialGenManager.GenResult;
import net.shiroha233.roadweaver.generation.InitialGenManager.PersistedBatch;
import net.shiroha233.roadweaver.runtime.progress.SamplingTelemetry;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.junction.AttachmentSeamProfile;
import net.shiroha233.roadweaver.pathlogic.junction.RoadPavementConnectivity;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import net.shiroha233.roadweaver.planning.RouteRefinementOps;
import net.shiroha233.roadweaver.planning.path.PlannedJunctionPins;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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

    /** 第一条可用边才读手绘提交。删除标记和在线接管仍逐边查询，发布时重新取归属。 */
    static Predicate<StructureConnection> automaticEdges(ServerLevel level) {
        var submitted = StructureFileStorage.submittedPlayerEdgeFilter(level);
        return edge -> available(level, edge) && !submitted.test(edge);
    }

    /** 借道和补边提交前复核玩家手绘与主动删除的连接。 */
    static boolean allowsAutomaticReplacement(ServerLevel level, StructureConnection edge) {
        return automaticEdges(level).test(edge);
    }

    private static boolean available(ServerLevel level, StructureConnection edge) {
        return level != null && edge != null && net.minecraft.world.level.Level.OVERWORLD.equals(level.dimension())
                && !ConnectionDeletionService.shouldAbort(level, edge) && !RouteBuildRegistry.isPlayerRoute(level, edge)
                && !StructureFileStorage.isConnectionSuppressed(level, edge.from(), edge.to());
    }

    /** 删除标记先于分片清理生效。回读旧主路时也要查询同一份标记。 */
    static boolean suppressed(ServerLevel level, RoadData road) {
        return road != null && road.hasOwnerPair() && StructureFileStorage.isConnectionSuppressed(level,
                PlanningUtils.posFrom2dKey(road.ownerA2dKey()), PlanningUtils.posFrom2dKey(road.ownerB2dKey()));
    }

    /** 先处理直达失败的边，再试能明显减少新建工程的成路。两类候选共用同一预算。 */
    static Map<PlannedPathKey, Candidate> run(ServerLevel level, List<StructureConnection> pending,
            List<StructureConnection> requested, List<StructureConnection> current,
            List<RoadData> generated, Map<PlannedPathKey, GenResult> resolved,
            int step, int radius) throws InterruptedException, ExecutionException {
        if (radius <= 0) return Map.of();
        var occupied = new HashSet<PlannedPathKey>();
        for (var edge : current) occupied.add(flatKey(edge));
        var comparisons = new LinkedHashSet<>(pending);
        comparisons.addAll(requested);
        var automatic = automaticEdges(level);
        var proposed = new ArrayList<Candidate>();
        int inspected = 0;
        for (var edge : comparisons) {
            if (proposed.size() >= MAX_PER_BATCH || inspected++ >= MAX_PER_BATCH) break;
            if (!automatic.test(edge)) continue;
            var donors = new LinkedHashSet<>(generated);
            var direct = directRoad(edge, resolved);
            boolean compareDirect = direct != null && !direct.hasProtectedGap();
            if (compareDirect && direct.roadSegmentList().size() < MIN_NEW_BLOCKS_SAVED + 8) continue;
            var saved = new HashSet<Long>();
            for (var target : List.of(edge.from(), edge.to())) {
                var roads = InitialGenManager.awaitInitialFuture(level, RoadShardStorage.queryRectAsync(level,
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
                if (occupied.add(flatKey(candidate.branch())) && automatic.test(candidate.branch())) {
                    proposed.add(candidate);
                }
            }
            LOGGER.info("【开局规划借道筛选】 [ROAD-ATTACH-OPTIONS] from={} to={} donors={} eligible={} submitted={} directAvailable={} economicFilter={}",
                    edge.from(), edge.to(), donors.size(), options.size(), proposed.size() - before, compareDirect,
                    compareDirect ? "compare_actual_direct" : "connectivity_first");
        }
        if (proposed.isEmpty()) return Map.of();
        long started = System.nanoTime();
        var phase = SamplingTelemetry.RoutePhase.CANDIDATE;
        SamplingTelemetry.beginRoutePhase(phase, proposed.size(), "planning");
        int[] draftCounts = {0, 0};
        var drafts = planIndependently(proposed, batch -> {
            var candidate = batch.getFirst();
            var branches = batch.stream().map(Candidate::branch).toList();
            var pins = Map.of(PlannedPathKey.of(candidate.branch()), candidate.anchor());
            SamplingTelemetry.setRoutePhaseOperation(phase, "planning");
            try (var ignored = new PlannedJunctionPins(level, pins)) {
                InitialGenManager.awaitInitialFuture(level, RouteRefinementOps.prepareConnectivityCandidates(level, branches));
                var bounds = branchBounds(branches);
                InitialGenManager.awaitInitialFuture(level, RouteRefinementOps.refineInitialAttachmentBatchAsync(level, bounds, branches, step));
                SamplingTelemetry.setRoutePhaseOperation(phase, "generating");
                var results = InitialRouteSubmitOps.submitAndCollectAtStep(level, branches, step).results();
                var result = results.get(PlannedPathKey.of(candidate.branch()));
                if (result != null && result.result() == RoadGenerationService.InitialTaskResult.COMPLETED
                        && result.road() != null) draftCounts[0]++;
                else draftCounts[1]++;
                SamplingTelemetry.settleRoutePhase(phase, draftCounts[0], draftCounts[1], 0, 0, "planning");
                return results;
            }
        });
        SamplingTelemetry.setRoutePhaseOperation(phase, "checking_attachment_approaches");
        var checked = InitialGenManager.awaitInitialFuture(level, InitialRoutePersistOps.checkAttachmentApproaches(level, proposed, drafts));
        SamplingTelemetry.setRoutePhaseOperation(phase, "selecting_attachments");
        var accepted = selectCandidates(proposed, checked, resolved);
        for (var entry : accepted.entrySet()) {
            var originalKey = entry.getKey();
            var candidate = entry.getValue();
            RoadData branch = checked.get(PlannedPathKey.of(candidate.branch())).road();
            resolved.put(originalKey, new GenResult(originalKey, candidate.branch(),
                    RoadGenerationService.InitialTaskResult.COMPLETED, branch));
            generated.add(branch);
        }
        LOGGER.info("【开局规划借道批次结束】 [ROAD-ATTACH-SUMMARY] attempted={} selected={} elapsedMs={}",
                proposed.size(), accepted.size(), (System.nanoTime() - started) / 1_000_000L);
        SamplingTelemetry.settleRoutePhase(phase, accepted.size(), proposed.size() - accepted.size(),
                0, 0, "finished");
        return accepted;
    }

    @FunctionalInterface
    interface CandidatePlanner {
        Map<PlannedPathKey, GenResult> plan(List<Candidate> batch) throws InterruptedException, ExecutionException;
    }

    /** 备选尚未入选，不能相互裁切、生成交点或成为对方的借道主路。 */
    static Map<PlannedPathKey, GenResult> planIndependently(List<Candidate> proposed, CandidatePlanner planner)
            throws InterruptedException, ExecutionException {
        var results = new HashMap<PlannedPathKey, GenResult>();
        for (var candidate : proposed) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("开局借道比较已取消");
            results.putAll(planner.plan(List.of(candidate)));
        }
        return results;
    }

    static Map<PlannedPathKey, GenResult> repairApproaches(List<Candidate> proposed, Map<PlannedPathKey, GenResult> drafts,
            int risePerTwo, BiFunction<RoadData, Candidate, RoadData> validate) {
        var checked = new HashMap<>(drafts);
        for (var candidate : proposed) {
            var key = PlannedPathKey.of(candidate.branch());
            var result = drafts.get(key);
            if (result == null || result.result() != RoadGenerationService.InitialTaskResult.COMPLETED
                    || result.road() == null || !matchesBranch(result.road(), candidate)) continue;
            var donor = candidate.donorDraft();
            int join = donorStation(donor, candidate);
            if (join < 0) continue;
            var branch = result.road();
            if (!"junction_shared_column_grade".equals(AttachmentSeamProfile.rejection(
                    branch, donor, join, candidate.anchor()))) continue;
            var repaired = AttachmentSeamProfile.repair(branch, donor, join, candidate.anchor(), risePerTwo);
            if (repaired == null) {
                LOGGER.info("【开局借道接缝超出可修坡窗口】 [ROAD-ATTACH-SEAM] anchor={} result=profile_infeasible",
                        candidate.anchor());
                continue;
            }
            var validated = validate.apply(repaired, candidate);
            boolean safe = validated != null && matchesBranch(validated, candidate)
                    && seamRejection(validated, donor, candidate) == null;
            LOGGER.info("【开局借道接缝试修】 [ROAD-ATTACH-SEAM] anchor={} result={}", candidate.anchor(),
                    safe ? "approach_validated" : "approach_rejected");
            if (safe) checked.put(key, new GenResult(result.originalKey(), result.effectiveConnection(),
                    result.result(), validated, result.profileConflict(), result.failureReason()));
        }
        return checked;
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
                    || road.roadSegmentList().size() < RoadConstants.MIN_ROAD_STATIONS
                    || road.targetY().size() != road.roadSegmentList().size()) continue;
            var key = ownerKey(road);
            if (key.equals(flatKey(original))) continue;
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
        // 按施工配置保留桥头，再按实际路宽检查接坡，避免固定八站隔离带封死两跨之间的陆地。
        var mask = ConstructionSpanMasks.of(road, ConfigService.routeSettings().bridgeRampSegments());
        // 站序方向以实测两端判定，存档所有者的顺序不能代替施工站序。
        boolean goalAtStart = distance(stations.getFirst().middlePos(), goal) < distance(stations.getLast().middlePos(), goal);
        double remaining = 0;
        for (int offset = 0, last = stations.size() - 1; offset <= last; offset++) {
            int i = goalAtStart ? offset : last - offset;
            BlockPos center = stations.get(i).middlePos();
            if (offset > 0) remaining += distance(center, stations.get(i + (goalAtStart ? -1 : 1)).middlePos());
            if (offset < 2 || offset > last - 2 || distance(center, goal) > radius
                    || Math.abs(road.targetY().get(i + 1) - road.targetY().get(i - 1)) > 1
                    || Math.max(Math.abs(center.getX() - source.getX()), Math.abs(center.getZ() - source.getZ()))
                    < RoadConstants.MIN_ROAD_STATIONS - 1) continue;
            BlockPos anchor = center.atY(road.targetY().get(i));
            double newLength = distance(source, anchor);
            // 直达失败时应先争取连通；只有存在可通的直达成稿，外层才按其实际长度比较工程量。
            if (!AttachmentSeamProfile.donorHasFullApproach(road, i, mask)
                    || !AttachmentSeamProfile.donorAnchorIsStable(road, i)) continue;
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
        var mask = ConstructionSpanMasks.of(road, ConfigService.routeSettings().bridgeRampSegments());
        for (int i = 2; i + 2 < road.roadSegmentList().size(); i++) {
            if (matchesStation(road, i, candidate.anchor())
                    && AttachmentSeamProfile.donorHasFullApproach(road, i, mask)) return i;
        }
        return -1;
    }

    private static String seamRejection(RoadData branch, RoadData donor, Candidate candidate) {
        int join = donorStation(donor, candidate);
        if (join < 0) return "donor_missing_or_anchor_changed";
        return AttachmentSeamProfile.rejection(branch, donor, join, candidate.anchor());
    }

    private static boolean usableDonor(RoadData road) {
        // 借道需要主路自已可通。跨越可以在主路的其它位置，复用段的下一重依赖先不纳入首版。
        return road != null && road.hasOwnerPair() && !road.hasProtectedGap()
                && road.spans().stream().noneMatch(span -> span.type() == SpanType.NETWORK_REUSE);
    }

    static Set<PlannedPathKey> rejectUnconnected(List<RoadData> finalRoads, Iterable<Candidate> attachments,
                                                 LongFunction<RoadData> saved) {
        return rejectUnconnected(null, finalRoads, attachments, saved, (branch, donor) -> {});
    }

    private static Set<PlannedPathKey> rejectUnconnected(ServerLevel level, List<RoadData> finalRoads,
            Iterable<Candidate> attachments, LongFunction<RoadData> saved,
            java.util.function.BiConsumer<RoadData, RoadData> recordDependency) {
        var indexed = new HashMap<PlannedPathKey, RoadData>();
        for (var road : finalRoads) if (road.hasOwnerPair()) indexed.put(ownerKey(road), road);
        var rejected = new HashSet<PlannedPathKey>();
        for (var candidate : attachments) {
            var branchKey = flatKey(candidate.branch());
            var branch = indexed.get(branchKey);
            var donor = indexed.get(candidate.donor());
            boolean fromStorage = donor == null && candidate.savedDonor() != 0;
            if (fromStorage) donor = saved.apply(candidate.savedDonor());
            var independent = indexed.get(flatKey(candidate.original()));
            String reason = branch == null ? "branch_not_finalized"
                    : !matchesBranch(branch, candidate) ? "branch_anchor_changed"
                    : seamRejection(branch, donor, candidate);
            // 同高接缝只证明局部接上。供路远端被再次裁短时仍需保住原路的两个实际入口。
            if (reason == null && !RoadPavementConnectivity.retainsAccess(independent, branch, donor)) {
                reason = "original_endpoints_disconnected";
            }
            // 直达失败或原路存在保护缺口时，同样按世界出生点和村界入口验收实际通路。
            if (reason == null && level != null && !RoadTaskExecutor.reachesOriginalEndpoints(
                    level, candidate.original(), branch, List.of(donor))) {
                reason = "requested_entrances_disconnected";
            }
            // 没有独立原稿可比时，也不能用后来被裁短的主路冒充候选选中时的完整供路。
            if (reason == null && donor != candidate.donorDraft()
                    && !RoadPavementConnectivity.retainsAccess(candidate.donorDraft(), donor, branch)) {
                reason = "donor_endpoints_disconnected";
            }
            if (reason != null) rejected.add(branchKey);
            else if (fromStorage) recordDependency.accept(branch, donor);
            LOGGER.info("【开局借道路口终验】 [ROAD-ATTACH-FINAL] from={} to={} anchor={} reason={}",
                    candidate.original().from(), candidate.original().to(), candidate.anchor(),
                    reason == null ? "selected" : reason);
        }
        return rejected;
    }

    static Set<PlannedPathKey> discardAlternatives(List<RoadData> finalRoads, Iterable<Candidate> attachments,
                                                   LongFunction<RoadData> saved) {
        return discardAlternatives(null, finalRoads, attachments, saved, (branch, donor) -> {});
    }

    static Set<PlannedPathKey> discardAlternatives(ServerLevel level, List<RoadData> finalRoads,
            Iterable<Candidate> attachments, LongFunction<RoadData> saved,
            java.util.function.BiConsumer<RoadData, RoadData> recordDependency) {
        var discarded = rejectUnconnected(level, finalRoads, attachments, saved, recordDependency);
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
        return PlanningUtils.topologyKey(edge);
    }

    private static boolean matchesStation(RoadData road, int station, BlockPos anchor) {
        return road.targetY().size() == road.roadSegmentList().size()
                && road.roadSegmentList().get(station).middlePos().atY(road.targetY().get(station)).equals(anchor);
    }

    private static double distance(BlockPos a, BlockPos b) {
        return Math.hypot((double) a.getX() - b.getX(), (double) a.getZ() - b.getZ());
    }

}
