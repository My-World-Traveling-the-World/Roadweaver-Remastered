package net.shiroha233.roadweaver.generation;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.ArrayList;
import java.util.Collections;
import java.util.function.IntUnaryOperator;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class InitialNetworkAttachmentTest {
    private final BlockPos a = new BlockPos(0, 0, 0);
    private final BlockPos b = new BlockPos(70, 0, 0);
    private final BlockPos c = new BlockPos(32, 0, 20);
    private final StructureConnection original = new StructureConnection(c, b, ConnectionStatus.PLANNED);

    @Test void mutuallyExclusiveBranchesNeverShareThePlanningBatch() throws Exception {
        var donor = mainRoad(x -> 75, List.of());
        var options = InitialNetworkAttachment.candidates(original, List.of(donor), Set.of(), 64);
        assertTrue(options.size() > 1);
        var visited = new ArrayList<InitialNetworkAttachment.Candidate>();
        var results = InitialNetworkAttachment.planIndependently(options, batch -> {
            assertEquals(1, batch.size(), "互斥接点不能一起参与交点和跨度协商");
            var candidate = batch.getFirst();
            visited.add(candidate);
            var key = PlannedPathKey.of(candidate.branch());
            return Map.of(key, new InitialGenManager.GenResult(key, candidate.branch(),
                    RoadGenerationService.InitialTaskResult.COMPLETED, completeBranch(candidate)));
        });
        assertEquals(options, visited);
        assertEquals(options.size(), results.size());
        assertEquals(1, InitialNetworkAttachment.selectCandidates(options, results, Map.of()).size());
        assertTrue(results.values().stream().allMatch(result -> result.road().spans().isEmpty()));
    }

    @Test void interruptedAttachmentStopsBeforeStartingAnotherAlternative() {
        var options = InitialNetworkAttachment.candidates(original, List.of(mainRoad(x -> 75, List.of())), Set.of(), 64);
        Thread.currentThread().interrupt();
        try {
            assertThrows(InterruptedException.class, () -> InitialNetworkAttachment.planIndependently(options,
                    batch -> fail("取消后不能开始下一候选")));
        } finally {
            Thread.interrupted();
        }
    }

    @Test void aShortBranchBetweenWaterApproachesReachesAnExistingRoad() {
        // 岸上有完整接坡面。两侧短跨各离接点八格，旧逻辑在两侧各额外封锁八站。
        var donor = mainRoad(x -> 75, List.of(
                new RoadSpan(a, a.east(52), SpanType.BRIDGE),
                new RoadSpan(b.west(2), b, SpanType.ROAD_CROSSING)));
        var source = a.east(60).south(6);
        var edge = new StructureConnection(source, b, ConnectionStatus.PLANNED);
        var options = InitialNetworkAttachment.candidates(edge, List.of(donor), Set.of(), 10);
        assertFalse(options.isEmpty());
        var option = options.getFirst();
        assertEquals(a.east(60).atY(75), option.anchor());
        var branch = completeBranch(option);
        assertEquals(7, branch.roadSegmentList().size());
        assertTrue(net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator.validateForPublication(branch).valid());
        assertTrue(InitialNetworkAttachment.rejectUnconnected(List.of(donor, branch), options, id -> null).isEmpty());
        // 伸长桥头引坡后，原接点已在引坡内。选点与发布复核必须使用相同的范围。
        var settings = ConfigService.routeSettings().snapshot();
        settings.bridge().setRampSegments(8);
        try (var scope = ConfigService.useRouteSettings(settings)) {
            assertTrue(InitialNetworkAttachment.candidates(edge, List.of(donor), Set.of(), 10).isEmpty());
            assertFalse(InitialNetworkAttachment.matchesDonor(donor, option));
        }
        assertTrue(InitialNetworkAttachment.matchesDonor(donor, option));
    }

    @Test void sameBatchRoadSuppliesSeparatedAnchorsAndUsesThePublishedHeight() {
        RoadData donor = mainRoad(x -> 75 + Math.clamp((x - 40) / 2, 0, 5), List.of());
        var candidates = InitialNetworkAttachment.candidates(original, List.of(donor), Set.of(), 64);
        // 同批主路没有存档指纹。平面坐标的 Y=0 与真实铺面不同，锁高必须来自主路定稿。
        assertTrue(candidates.size() >= 2);
        var nearest = candidates.getFirst();
        assertEquals(0, nearest.savedDonor());
        assertEquals(donor.targetY().get(nearest.anchor().getX()), nearest.anchor().getY());
        assertEquals(c, nearest.branch().from());
        assertEquals(b, nearest.original().to());
        assertTrue(candidates.stream().anyMatch(option -> option.anchor().getY() != nearest.anchor().getY()));
        assertTrue(InitialNetworkAttachment.matchesDonor(donor, nearest));
        var unrelated = mainRoad(x -> 75, List.of());
        assertTrue(InitialNetworkAttachment.candidates(new StructureConnection(c, b.offset(0, 0, 5),
                ConnectionStatus.PLANNED), List.of(unrelated), Set.of(), 64).isEmpty());
    }

    @Test void finalPublicationRejectsMissingMovedOrGappedDonorAndWrongBranchHeight() {
        var donor = mainRoad(x -> 75, List.of());
        var candidate = InitialNetworkAttachment.candidates(original, List.of(donor), Set.of(), 64).getFirst();
        var branchKey = PlannedPathKey.of(candidate.branch());
        var branch = branch(candidate, 75);
        assertTrue(InitialNetworkAttachment.rejectUnconnected(List.of(donor, branch), List.of(candidate), id -> null).isEmpty());
        assertEquals(Set.of(branchKey), InitialNetworkAttachment.rejectUnconnected(
                List.of(branch), List.of(candidate), id -> null));
        assertEquals(Set.of(branchKey), InitialNetworkAttachment.rejectUnconnected(
                List.of(mainRoad(x -> 74, List.of()), branch), List.of(candidate), id -> null));
        var gap = new RoadSpan(new BlockPos(61, 0, 0), new BlockPos(65, 0, 0), SpanType.PROTECTED_GAP);
        assertEquals(Set.of(branchKey), InitialNetworkAttachment.rejectUnconnected(
                List.of(mainRoad(x -> 75, List.of(gap)), branch), List.of(candidate), id -> null));
        assertEquals(Set.of(branchKey), InitialNetworkAttachment.rejectUnconnected(
                List.of(donor, branch(candidate, 76)), List.of(candidate), id -> null));
    }

    @Test void reservesCandidateSlotsForAnchorsWithoutADonorHalfStep() {
        var flat = mainRoad(x -> 75, List.of());
        int nearest = InitialNetworkAttachment.candidates(original, List.of(flat), Set.of(), 64)
                .getFirst().anchor().getX();
        // 更高一格的下一站会让最近接点成为底半砖。候选窗口仍要送验其它接点。
        var incline = new RoadData(flat.width(), 1, flat.materials(), flat.slabMaterials(),
                flat.roadSegmentList(), flat.spans(), IntStream.rangeClosed(0, 70)
                        .map(x -> x <= nearest ? 75 : 76).boxed().toList(),
                flat.ownerA2dKey(), flat.ownerB2dKey());
        var alternatives = InitialNetworkAttachment.candidates(original, List.of(incline), Set.of(), 64);
        assertFalse(alternatives.isEmpty());
        assertTrue(alternatives.stream().noneMatch(option -> option.anchor().getX() == nearest));
    }

    @Test void reservesCandidateSlotsForAnchorsWithFullWidthOnBothSides() {
        var flat = mainRoad(x -> 75, List.of());
        int nearest = InitialNetworkAttachment.candidates(original, List.of(flat), Set.of(), 64)
                .getFirst().anchor().getX();
        var stations = new ArrayList<>(flat.roadSegmentList());
        var narrow = stations.get(nearest - 1);
        stations.set(nearest - 1, new RoadSegmentPlacement(narrow.middlePos(), List.of(narrow.middlePos())));
        var donor = new RoadData(flat.width(), flat.roadType(), flat.materials(), flat.slabMaterials(),
                stations, flat.spans(), flat.targetY(), flat.ownerA2dKey(), flat.ownerB2dKey());
        var alternatives = InitialNetworkAttachment.candidates(original, List.of(donor), Set.of(), 64);
        assertFalse(alternatives.isEmpty());
        assertTrue(alternatives.stream().noneMatch(option -> option.anchor().getX() == nearest));
    }

    @Test void directAndBorrowingCompareTravelAndConstructionSeparately() {
        // 同样省新建路的候选中，过长的共用段不能用更少的新建量抵消。
        assertTrue(InitialNetworkAttachment.worthReplacing(120, 60, 65));
        assertFalse(InitialNetworkAttachment.worthReplacing(120, 60, 100));
        assertFalse(InitialNetworkAttachment.worthReplacing(120, 100, 15));
    }

    @Test void onlyPublishedBorrowingReplacesTheDirectRoute() {
        var donor = mainRoad(x -> 75, List.of());
        var candidate = InitialNetworkAttachment.candidates(original, List.of(donor), Set.of(), 64).getFirst();
        var goodBranch = branch(candidate, 75);
        var branchKey = PlannedPathKey.of(candidate.branch());
        var originalKey = PlannedPathKey.of(original);
        assertEquals(Set.of(originalKey), InitialNetworkAttachment.discardAlternatives(
                List.of(donor, goodBranch), List.of(candidate), id -> null));
        assertEquals(Set.of(branchKey), InitialNetworkAttachment.discardAlternatives(
                List.of(goodBranch), List.of(candidate), id -> null));
        assertEquals(Set.of(branchKey), InitialNetworkAttachment.discardAlternatives(
                List.of(donor, branch(candidate, 76)), List.of(candidate), id -> null));
    }

    @Test void networkSummaryJoinsThePublishedBranchToTheMiddleOfItsDonor() {
        var donor = mainRoad(x -> 75, List.of());
        var candidate = InitialNetworkAttachment.candidates(original, List.of(donor), Set.of(), 64).getFirst();
        var mainEdge = new StructureConnection(a, b, ConnectionStatus.COMPLETED);
        var spur = new StructureConnection(c, candidate.anchor().atY(0), ConnectionStatus.COMPLETED);
        var spurKey = PlannedPathKey.of(spur);
        var all = List.of(mainEdge, spur);
        // 施工主路只有 A–B 所有者边，接点不在端点上。必须纳入已发布的共用路段。
        var persisted = new InitialGenManager.PersistedBatch(Set.of(PlannedPathKey.of(mainEdge), spurKey), Set.of(), Set.of());
        var joins = InitialNetworkAttachment.publishedJunctions(List.of(candidate), persisted);
        assertEquals(new InitialNetworkConnectivity.Summary(4, 1, 4, 4), InitialNetworkConnectivity.summarize(all, joins, c));
        var unpublished = new InitialGenManager.PersistedBatch(Set.of(PlannedPathKey.of(mainEdge)), Set.of(), Set.of());
        assertTrue(InitialNetworkAttachment.publishedJunctions(List.of(candidate), unpublished).isEmpty());
    }

    @Test void unsettledAlternativesCannotServeAsDonorsDuringBatchMerge() {
        var donor = mainRoad(x -> 75, List.of());
        var candidate = InitialNetworkAttachment.candidates(original, List.of(donor), Set.of(), 64).getFirst();
        var branch = branch(candidate, 75);
        var direct = new RoadData(3, 0, List.of(), List.of(), branch.roadSegmentList(), List.of(),
                branch.targetY(), PlanningUtils.pos2dKey(c), PlanningUtils.pos2dKey(b));
        var inputs = InitialRoadBatchPublisher.partitionMergeInputs(List.of(direct, donor, branch), List.of(candidate));
        // 直达和支路都尚未发布，只有已经确定的主路能在批量合并中捐赠。
        assertEquals(List.of(donor), inputs.network());
        assertEquals(List.of(direct, branch), inputs.alternatives());
    }

    @Test void failedNearestApproachLeavesAFartherUnpublishedDonorConnection() {
        var donor = mainRoad(x -> 75, List.of());
        var options = InitialNetworkAttachment.candidates(original, List.of(donor), Set.of(), 64);
        var nearest = options.getFirst();
        var farther = options.get(1);
        assertEquals(0, farther.savedDonor());
        assertTrue(nearest.anchor().distSqr(c) < farther.anchor().distSqr(c));
        var nearestKey = PlannedPathKey.of(nearest.branch());
        var fartherKey = PlannedPathKey.of(farther.branch());
        var originalKey = PlannedPathKey.of(original);
        var failure = RoadGenerationService.InitialTaskResult.FAILED;
        var success = RoadGenerationService.InitialTaskResult.COMPLETED;
        var lowApproach = new net.shiroha233.roadweaver.core.model.ProfileConflict(
                net.shiroha233.roadweaver.core.model.ProfileConflict.Reason.LOCKED_HEIGHT, 2, 0, 75, 72);
        // 最近接点由纵断面拒绝。第二个接点的产物必须经过生产比选与发布校验。
        var fartherRoad = completeBranch(farther);
        assertTrue(net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator.validateFinalRoad(fartherRoad).valid());
        var drafts = Map.of(nearestKey, new InitialGenManager.GenResult(nearestKey, nearest.branch(), failure, null, lowApproach),
                fartherKey, new InitialGenManager.GenResult(fartherKey, farther.branch(), success, fartherRoad));
        var selected = InitialNetworkAttachment.selectCandidates(options, drafts, Map.of(
                originalKey, new InitialGenManager.GenResult(originalKey, original, failure, null, lowApproach)));
        assertEquals(Map.of(originalKey, farther), selected);
        assertEquals(Set.of(originalKey), InitialNetworkAttachment.discardAlternatives(
                List.of(donor, drafts.get(fartherKey).road()), selected.values(), id -> fail("同批主路无需读盘")));
        var main = new StructureConnection(a, b, ConnectionStatus.COMPLETED);
        var spur = new StructureConnection(c, farther.anchor().atY(0), ConnectionStatus.COMPLETED);
        var persisted = new InitialGenManager.PersistedBatch(Set.of(PlannedPathKey.of(main), fartherKey), Set.of(), Set.of());
        var junctions = InitialNetworkAttachment.publishedJunctions(selected.values(), persisted);
        assertEquals(4, InitialNetworkConnectivity.summarize(List.of(main, spur), junctions, c).spawnComponent());
    }

    @Test void failedDirectRouteCanUseAFartherAnchorBeyondStraightLineDetourLimits() {
        var source = b.south(20);
        var edge = new StructureConnection(source, b, ConnectionStatus.PLANNED);
        var donor = mainRoad(x -> 75, List.of());
        var options = InitialNetworkAttachment.candidates(edge, List.of(donor), Set.of(), 64);
        assertEquals(3, options.size());
        var nearest = options.getFirst();
        var farther = options.get(1);
        double straightLength = Math.sqrt(source.distSqr(b));
        double branchLowerBound = Math.sqrt(source.distSqr(farther.anchor().atY(0)));
        assertTrue(source.distSqr(nearest.anchor().atY(0)) < source.distSqr(farther.anchor().atY(0)));
        assertTrue(branchLowerBound >= straightLength);
        assertTrue(branchLowerBound + farther.donorLength() > straightLength * 1.75);

        var nearestKey = PlannedPathKey.of(nearest.branch());
        var fartherKey = PlannedPathKey.of(farther.branch());
        var originalKey = PlannedPathKey.of(edge);
        var failure = RoadGenerationService.InitialTaskResult.FAILED;
        var success = RoadGenerationService.InitialTaskResult.COMPLETED;
        var conflict = new net.shiroha233.roadweaver.core.model.ProfileConflict(
                net.shiroha233.roadweaver.core.model.ProfileConflict.Reason.LOCKED_HEIGHT, 2, 0, 75, 72);
        var fartherRoad = completeBranch(farther);
        assertTrue(net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator.validateFinalRoad(fartherRoad).valid());
        var drafts = Map.of(
                nearestKey, new InitialGenManager.GenResult(nearestKey, nearest.branch(), failure, null, conflict),
                fartherKey, new InitialGenManager.GenResult(fartherKey, farther.branch(), success, fartherRoad));
        var failedDirect = Map.of(originalKey, new InitialGenManager.GenResult(originalKey, edge, failure, null, conflict));
        var selected = InitialNetworkAttachment.selectCandidates(options, drafts, failedDirect);
        assertEquals(Map.of(originalKey, farther), selected);
        assertEquals(Set.of(originalKey), InitialNetworkAttachment.discardAlternatives(
                List.of(donor, fartherRoad), selected.values(), id -> fail("同批主路无需读盘")));
        assertEquals(Set.of(fartherKey), InitialNetworkAttachment.rejectUnconnected(
                List.of(fartherRoad), selected.values(), id -> null));

        // 可通直达仍使用实际工程量比较，放开远接点不应让较贵借道取代这条短直路。
        var directStations = IntStream.rangeClosed(0, 20).mapToObj(offset -> {
            var pos = source.north(offset);
            return new RoadSegmentPlacement(pos, List.of(pos.west(), pos, pos.east()));
        }).toList();
        var direct = new RoadData(3, 0, List.of(), List.of(), directStations, List.of(),
                Collections.nCopies(directStations.size(), 75), PlanningUtils.pos2dKey(source), PlanningUtils.pos2dKey(b));
        var completedDirect = Map.of(originalKey, new InitialGenManager.GenResult(originalKey, edge, success, direct));
        assertTrue(InitialNetworkAttachment.selectCandidates(options, drafts, completedDirect).isEmpty());
    }

    @Test void sameAnchorDoesNotHideOverlappingRoadSurfacesAtDifferentHeights() {
        var donor = mainRoad(x -> 75, List.of());
        var candidate = InitialNetworkAttachment.candidates(original, List.of(donor), Set.of(), 64).getFirst();
        var flat = branch(candidate, 75);
        // 支路端点仍与主路同高，但相邻的施工列将跨在主路一侧上方。
        var stepped = new RoadData(3, 0, List.of(), List.of(), flat.roadSegmentList(), List.of(),
                List.of(76, 76, 75), flat.ownerA2dKey(), flat.ownerB2dKey());
        assertTrue(InitialNetworkAttachment.matchesBranch(stepped, candidate));
        assertEquals(Set.of(PlannedPathKey.of(candidate.branch())), InitialNetworkAttachment.rejectUnconnected(
                List.of(donor, stepped), List.of(candidate), id -> null));
        // 重复三次中心列并没有形成三格宽路幅。
        var end = candidate.anchor().atY(0);
        var narrowStations = List.of(flat.roadSegmentList().get(0), flat.roadSegmentList().get(1),
                new RoadSegmentPlacement(end, List.of(end, end, end)));
        var narrow = new RoadData(3, 0, List.of(), List.of(), narrowStations, List.of(),
                flat.targetY(), flat.ownerA2dKey(), flat.ownerB2dKey());
        assertTrue(InitialNetworkAttachment.matchesBranch(narrow, candidate));
        assertEquals(Set.of(PlannedPathKey.of(candidate.branch())), InitialNetworkAttachment.rejectUnconnected(
                List.of(donor, narrow), List.of(candidate), id -> null));
    }

    @Test void branchApproachRepairsSharedColumnsBeforeSelectionAndChecksTheResult() {
        var donor = mainRoad(x -> 75, List.of());
        var option = InitialNetworkAttachment.candidates(original, List.of(donor), Set.of(), 64).getFirst();
        var branch = completeBranch(option);
        var stations = branch.roadSegmentList();
        var heights = stations.stream().map(station -> {
            int z = station.middlePos().getZ();
            return z == 0 ? 75 : z < 3 ? 76 : 77;
        }).toList();
        var mismatched = new RoadData(branch.width(), branch.roadType(), branch.materials(), branch.slabMaterials(),
                stations, branch.spans(), heights, branch.ownerA2dKey(), branch.ownerB2dKey());
        var originalKey = PlannedPathKey.of(original);
        var branchKey = PlannedPathKey.of(option.branch());
        var drafts = Map.of(branchKey, new InitialGenManager.GenResult(branchKey, option.branch(),
                RoadGenerationService.InitialTaskResult.COMPLETED, mismatched));
        assertTrue(InitialNetworkAttachment.selectCandidates(List.of(option), drafts, Map.of()).isEmpty());

        var checked = InitialNetworkAttachment.repairApproaches(List.of(option), drafts, 1, (candidate, attachment) -> candidate);
        var repaired = checked.get(branchKey).road();
        assertEquals(List.of(76, 75, 75), repaired.targetY().subList(heights.size() - 3, heights.size()));
        assertEquals(77, repaired.targetY().getFirst());
        assertEquals(stations, repaired.roadSegmentList());
        assertEquals(mismatched.spans(), repaired.spans());
        assertEquals(Map.of(originalKey, option), InitialNetworkAttachment.selectCandidates(List.of(option), checked, Map.of()));
        assertEquals(Set.of(originalKey), InitialNetworkAttachment.discardAlternatives(
                List.of(donor, repaired), List.of(option), id -> null));

        var rejected = InitialNetworkAttachment.repairApproaches(List.of(option), drafts, 1, (candidate, attachment) -> null);
        assertSame(mismatched, rejected.get(branchKey).road());
        assertTrue(InitialNetworkAttachment.selectCandidates(List.of(option), rejected, Map.of()).isEmpty());
    }

    private RoadData mainRoad(IntUnaryOperator height, List<RoadSpan> spans) {
        var stations = IntStream.rangeClosed(0, 70).mapToObj(x -> station(new BlockPos(x, 0, 0))).toList();
        var heights = IntStream.rangeClosed(0, 70).map(height).boxed().toList();
        return new RoadData(3, 0, List.of(), List.of(), stations, spans, heights,
                PlanningUtils.pos2dKey(a), PlanningUtils.pos2dKey(b));
    }

    private static RoadData branch(InitialNetworkAttachment.Candidate candidate, int height) {
        // 终验只比较借道接缝，给支路一个逐格走到接点的最小几何。
        var anchor = candidate.anchor();
        var end = anchor.atY(0);
        var stations = java.util.stream.Stream.of(end.south(2), end.south(), end)
                .map(pos -> new RoadSegmentPlacement(pos, List.of(pos.west(), pos, pos.east()))).toList();
        return new RoadData(3, 0, List.of(), List.of(), stations, List.of(), List.of(height, height, height),
                PlanningUtils.pos2dKey(candidate.branch().from()), PlanningUtils.pos2dKey(candidate.branch().to()));
    }

    private RoadData completeBranch(InitialNetworkAttachment.Candidate candidate) {
        // 让成功的夹具确实从 C 铺到接点，便于检查发布分量而不是只凭伪造所有者编号。
        var anchor = candidate.anchor();
        var source = candidate.branch().from();
        var stations = new ArrayList<RoadSegmentPlacement>();
        int sign = Integer.signum(anchor.getX() - source.getX());
        for (int x = source.getX(); x != anchor.getX(); x += sign) {
            stations.add(station(new BlockPos(x, 0, source.getZ())));
        }
        for (int z = source.getZ(); z >= anchor.getZ(); z--) {
            var pos = new BlockPos(anchor.getX(), 0, z);
            stations.add(new RoadSegmentPlacement(pos, List.of(pos.west(), pos, pos.east())));
        }
        return new RoadData(3, 0, List.of(), List.of(), stations, List.of(),
                Collections.nCopies(stations.size(), anchor.getY()),
                PlanningUtils.pos2dKey(candidate.branch().from()), PlanningUtils.pos2dKey(candidate.branch().to()));
    }

    private static RoadSegmentPlacement station(BlockPos pos) {
        return new RoadSegmentPlacement(pos, List.of(pos.north(), pos, pos.south()));
    }
}
