package net.shiroha233.roadweaver.generation;

import java.util.List;
import java.util.Set;
import java.util.function.IntUnaryOperator;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import net.shiroha233.roadweaver.planning.path.PlannedPathKey;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class InitialNetworkAttachmentTest {
    private final BlockPos a = new BlockPos(0, 0, 0);
    private final BlockPos b = new BlockPos(70, 0, 0);
    private final BlockPos c = new BlockPos(32, 0, 20);
    private final StructureConnection original = new StructureConnection(c, b, ConnectionStatus.PLANNED);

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
        var inputs = InitialRoutePersistOps.partitionMergeInputs(List.of(direct, donor, branch), List.of(candidate));
        // 直达和支路都尚未发布，只有已经确定的主路能在批量合并中捐赠。
        assertEquals(List.of(donor), inputs.network());
        assertEquals(List.of(direct, branch), inputs.alternatives());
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
        var stations = List.of(station(end.south(2)), station(end.south()), station(end));
        return new RoadData(3, 0, List.of(), List.of(), stations, List.of(), List.of(height, height, height),
                PlanningUtils.pos2dKey(candidate.branch().from()), PlanningUtils.pos2dKey(candidate.branch().to()));
    }

    private static RoadSegmentPlacement station(BlockPos pos) {
        return new RoadSegmentPlacement(pos, List.of(pos));
    }
}
