package net.shiroha233.roadweaver.persistence.chunk;

import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.NbtOps;
import net.shiroha233.roadweaver.core.model.ConstructionGapReport;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** 通过真实落盘事务检查第三条支路的支撑和删路后的重新规划清单。 */
final class RoadDependencyTransactionTest {
    @TempDir Path root;

    @Test void lostDeckPropagatesOnlyToBorrowedStationsOnThatLayerAcrossReopen() {
        var donor = bridge(road(64, 1, 2, false));
        var branch = road(64, 3, 4, true);
        var upper = road(84, 5, 6, true);
        var report = new ConstructionGapReport(donor, List.of(1, 4, 5, 9));
        try (var store = new RoadChunkStore(root)) {
            store.addRoads(List.of(donor, branch, upper));
            var commit = store.mergeConstructionGaps(java.util.Map.of(RoadFingerprint.compute(donor), report::mergeInto));
            assertEquals(RoadChunkStore.GapOutcome.APPLIED, commit.outcome());
        }
        try (var store = new RoadChunkStore(root)) {
            var saved = store.loadByFingerprint(RoadFingerprint.compute(branch));
            var masks = net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks.of(saved, 0);
            assertEquals(2, masks.protectedGapCount());
            assertTrue(masks.protectedGapAt(4) && masks.protectedGapAt(5));
            assertTrue(masks.networkReuseAt(4));
            assertEquals(List.of("dependency-lost-support"), saved.spans().stream()
                    .filter(span -> span.type() == SpanType.PROTECTED_GAP)
                    .map(RoadSpan::reason).toList());
            assertEquals(upper, store.loadByFingerprint(RoadFingerprint.compute(upper)));
            assertEquals(SpanType.BRIDGE, store.loadByFingerprint(RoadFingerprint.compute(donor)).spans().getFirst().type());
        }
    }

    @Test void survivingDeckCanSupportTheBranchUntilBothDecksRefuseTheSameStation() {
        var donor = bridge(road(64, 1, 2, false));
        var alternate = bridge(road(64, 5, 6, false));
        var branch = road(64, 3, 4, true);
        try (var store = new RoadChunkStore(root)) {
            store.addRoads(List.of(donor, branch, alternate));
            store.mergeConstructionGaps(java.util.Map.of(RoadFingerprint.compute(donor),
                    new ConstructionGapReport(donor, List.of(4, 5))::mergeInto));
            assertEquals(branch, store.loadByFingerprint(RoadFingerprint.compute(branch)));
            assertEquals(alternate, store.loadByFingerprint(RoadFingerprint.compute(alternate)));
            store.mergeConstructionGaps(java.util.Map.of(RoadFingerprint.compute(alternate),
                    new ConstructionGapReport(alternate, List.of(5, 6))::mergeInto));
            var saved = store.loadByFingerprint(RoadFingerprint.compute(branch));
            var masks = net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks.of(saved, 0);
            assertEquals(1, masks.protectedGapCount());
            assertTrue(masks.protectedGapAt(5));
        }
    }

    @Test void alternateDeckAcrossChunkBoundarySupportsAnotherColumnOfTheSameBorrowedStation() {
        var donor = columnRoad(15, List.of(15), 1, 1, 2);
        var branch = withSpan(columnRoad(16, List.of(15, 16), 3, 3, 4),
                2, 7, SpanType.NETWORK_REUSE, "");
        var alternate = columnRoad(17, List.of(16), 1, 5, 6);
        try (var store = new RoadChunkStore(root)) {
            store.addRoads(List.of(donor, branch, alternate));
            assertEquals(RoadChunkStore.GapOutcome.APPLIED, store.mergeConstructionGaps(java.util.Map.of(
                    RoadFingerprint.compute(donor), new ConstructionGapReport(donor, List.of(4))::mergeInto)).outcome());
            assertEquals(branch, store.loadByFingerprint(RoadFingerprint.compute(branch)),
                    "同一横断面的另一列仍有相邻区块供体，借道站继续保留");
        }
        try (var store = new RoadChunkStore(root)) {
            assertEquals(branch, store.loadByFingerprint(RoadFingerprint.compute(branch)));
            assertEquals(RoadChunkStore.GapOutcome.APPLIED, store.mergeConstructionGaps(java.util.Map.of(
                    RoadFingerprint.compute(alternate),
                    new ConstructionGapReport(alternate, List.of(4))::mergeInto)).outcome());
        }
        try (var store = new RoadChunkStore(root)) {
            assertTrue(hasGap(store.loadByFingerprint(RoadFingerprint.compute(branch)), 4, "dependency-lost-support"),
                    "两个供体都拒建后才持久化支路缺口");
        }
    }

    @Test void donorGapKeepsUnrelatedRoadsAndPersistsTheLocalDependencyGroup() {
        var donor = bridge(road(64, 1, 2, false));
        var branch = road(64, 3, 4, true);
        var roads = new java.util.ArrayList<>(List.of(donor, branch));
        for (int i = 0; i < 100; i++) {
            roads.add(roadAt(64, 10 + 2L * i, 11 + 2L * i, line(1_000 + i * 64, 1_012 + i * 64, 100)));
        }
        try (var store = new RoadChunkStore(root)) {
            store.addRoads(roads);
            assertEquals(2, store.peekSnapshot().overlappingRoadFingerprints(donor).size());
            assertEquals(RoadChunkStore.GapOutcome.APPLIED, store.mergeConstructionGaps(java.util.Map.of(
                    RoadFingerprint.compute(donor), new ConstructionGapReport(donor, List.of(4, 5))::mergeInto)).outcome());
        }
        try (var store = new RoadChunkStore(root)) {
            assertTrue(hasGap(store.loadByFingerprint(RoadFingerprint.compute(branch)), 4, "dependency-lost-support"));
            for (var road : roads.subList(2, roads.size())) {
                assertEquals(road, store.loadByFingerprint(RoadFingerprint.compute(road)));
            }
        }
    }

    @Test void simultaneousDonorRefusalsPropagateAcrossRoadsAndKeepDirectReasons() {
        var donor = roadAt(64, 1, 2, line(0, 12, 0));
        var branch = roadAt(64, 3, 4, join(line(0, 4, 1), line(4, 8, 0), line(8, 12, 1)));
        var downstream = roadAt(64, 5, 6, join(line(4, 8, 1), line(8, 12, 1), line(12, 16, 2)));
        branch = withSpan(branch, 4, 7, SpanType.NETWORK_REUSE, "");
        downstream = withSpan(downstream, 4, 7, SpanType.NETWORK_REUSE, "");

        branch = withSpan(branch, 4, 4, SpanType.PROTECTED_GAP, "lava-near");
        var branchReport = new ConstructionGapReport(branch, List.of(8),
                java.util.Map.of(8, "structure-clearance"));
        var reports = new java.util.LinkedHashMap<Long, java.util.function.UnaryOperator<RoadData>>();
        reports.put(RoadFingerprint.compute(donor),
                new ConstructionGapReport(donor, List.of(4, 5))::mergeInto);
        reports.put(RoadFingerprint.compute(branch), branchReport::mergeInto);

        try (var store = new RoadChunkStore(root)) {
            store.addRoads(List.of(donor, branch, downstream));
            assertEquals(RoadChunkStore.GapOutcome.APPLIED, store.mergeConstructionGaps(reports).outcome());
        }

        try (var reopened = new RoadChunkStore(root)) {
            var savedBranch = reopened.loadByFingerprint(RoadFingerprint.compute(branch));
            assertTrue(hasGap(savedBranch, 4, "lava-near"), "直接拒建原因优先保留");
            assertTrue(hasGap(savedBranch, 5, "dependency-lost-support"), "失去供体的邻站写入派生缺口");
            assertTrue(hasGap(savedBranch, 8, "structure-clearance"), "另一处直接拒建原因仍保留");

            var savedDownstream = reopened.loadByFingerprint(RoadFingerprint.compute(downstream));
            assertTrue(net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks
                    .of(savedDownstream, 0).protectedGapAt(4),
                    "下游道路同步获得其借道路面失效后的缺口");
        }
    }

    @Test void constructionRefusalReasonsAreSavedPerGapAcrossReopen() {
        var donor = road(64, 1, 2, false);
        var report = new ConstructionGapReport(donor, List.of(4, 5, 6),
                java.util.Map.of(4, "lava-near", 5, "lava-near", 6, "clearance"));
        try (var store = new RoadChunkStore(root)) {
            store.addRoad(donor);
            assertEquals(RoadChunkStore.GapOutcome.APPLIED, store.mergeConstructionGaps(
                    java.util.Map.of(RoadFingerprint.compute(donor), report::mergeInto)).outcome());
        }
        try (var reopened = new RoadChunkStore(root)) {
            var saved = reopened.loadByFingerprint(RoadFingerprint.compute(donor));
            assertEquals(List.of("lava-near", "clearance"), saved.spans().stream().map(RoadSpan::reason).toList());
            var encoded = RoadData.CODEC.encodeStart(NbtOps.INSTANCE, saved).getOrThrow();
            assertEquals(saved, RoadData.CODEC.parse(NbtOps.INSTANCE, encoded).getOrThrow());
        }
    }

    @Test void overlappingGapReasonsSurviveStorageReopen() {
        var original = road(64, 1, 2, false);
        var first = original.roadSegmentList().get(3).middlePos();
        var last = original.roadSegmentList().get(8).middlePos();
        var withReasons = new RoadData(original.width(), original.roadType(), original.materials(),
                original.slabMaterials(), original.roadSegmentList(), List.of(
                        new RoadSpan(first, last, SpanType.PROTECTED_GAP, "fluid"),
                        new RoadSpan(first, last, SpanType.PROTECTED_GAP, "wall-biome")),
                original.targetY(), original.ownerA2dKey(), original.ownerB2dKey());
        try (var store = new RoadChunkStore(root)) {
            store.addRoad(withReasons);
        }
        try (var reopened = new RoadChunkStore(root)) {
            var saved = reopened.loadByFingerprint(RoadFingerprint.compute(withReasons));
            assertEquals(List.of("fluid", "wall-biome"), saved.spans().stream().map(RoadSpan::reason).toList());
        }
    }

    private static RoadData bridge(RoadData road) {
        var stations = road.roadSegmentList();
        var span = new RoadSpan(stations.get(2).middlePos(), stations.get(7).middlePos(), SpanType.BRIDGE);
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                stations, List.of(span), road.targetY(), road.ownerA2dKey(), road.ownerB2dKey());
    }

    private static List<BlockPos> line(int startX, int endX, int z) {
        return IntStream.range(startX, endX).mapToObj(x -> new BlockPos(x, 64, z)).toList();
    }

    @SafeVarargs
    private static List<BlockPos> join(List<BlockPos>... sections) {
        var points = new java.util.ArrayList<BlockPos>();
        for (var section : sections) points.addAll(section);
        return List.copyOf(points);
    }

    private static RoadData roadAt(int height, long a, long b, List<BlockPos> centers) {
        var stations = centers.stream().map(point -> {
            var elevated = point.atY(height);
            return new RoadSegmentPlacement(elevated, List.of(elevated));
        }).toList();
        return new RoadData(3, 0, List.of(), List.of(), stations, List.of(),
                Collections.nCopies(stations.size(), height), a, b);
    }

    private static RoadData withSpan(RoadData road, int first, int last, SpanType type, String reason) {
        var spans = new java.util.ArrayList<>(road.spans());
        spans.add(new RoadSpan(road.roadSegmentList().get(first).middlePos(),
                road.roadSegmentList().get(last).middlePos(), type, reason));
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                road.roadSegmentList(), spans, road.targetY(), road.ownerA2dKey(), road.ownerB2dKey());
    }

    private static boolean hasGap(RoadData road, int station, String reason) {
        return road.spans().stream().anyMatch(span -> span.type() == SpanType.PROTECTED_GAP
                && reason.equals(span.reason())
                && span.start().getX() <= road.roadSegmentList().get(station).middlePos().getX()
                && span.end().getX() >= road.roadSegmentList().get(station).middlePos().getX());
    }

    @Test void connectionReplanningReplacesEveryOldDraftAndSurvivesReopening() {
        var store = new RoadChunkStore(root);
        var old = road(64, 1, 2, false);
        var newer = road(65, 1, 2, false);
        var independentLayer = road(84, 7, 8, false);
        store.addRoads(List.of(old, newer, independentLayer));
        var replacement = road(62, 2, 1, false);
        var changed = store.addConnectionRoads(List.of(replacement), java.util.Map.of());
        assertEquals(java.util.Set.of(RoadFingerprint.compute(replacement)), changed.acceptedRoads());
        assertFalse(changed.reopened().isEmpty());
        assertEquals(java.util.Set.of(replacement, independentLayer), java.util.Set.copyOf(store.loadAll()));
        assertNull(store.loadByFingerprint(RoadFingerprint.compute(old)));
        assertNull(store.loadByFingerprint(RoadFingerprint.compute(newer)));
        store.close();
        try (var reopened = new RoadChunkStore(root)) {
            assertEquals(java.util.Set.of(replacement, independentLayer), java.util.Set.copyOf(reopened.loadAll()));
        }
    }

    @Test void connectionReplanningKeepsThePreviousRoadWhenABranchWouldLoseSupport() {
        var store = new RoadChunkStore(root);
        var old = road(64, 1, 2, false);
        var branch = road(64, 3, 4, true);
        store.addRoads(List.of(old, branch));
        assertTrue(store.addConnectionRoads(List.of(road(60, 1, 2, false)), java.util.Map.of()).acceptedRoads().isEmpty());
        assertEquals(java.util.Set.of(old, branch), java.util.Set.copyOf(store.loadAll()));
        assertTrue(store.addConnectionRoads(List.of(withGrade(old, 63)), java.util.Map.of())
                .acceptedRoads().contains(RoadFingerprint.compute(withGrade(old, 63))));
        assertEquals(branch, store.loadByFingerprint(RoadFingerprint.compute(branch)));
    }

    @Test void connectionJunctionReplacesEveryOldDraftAndRevokesThemInOneCommit() {
        var revocations = new java.util.ArrayList<java.util.Map<Long, java.util.Set<Long>>>();
        var store = new RoadChunkStore(root, (roadsByChunk, reopened) -> {
            revocations.add(java.util.Map.copyOf(roadsByChunk));
            return true;
        });
        var donor = road(64, 1, 2, false);
        var old = road(64, 3, 4, false);
        var newer = road(65, 3, 4, false);
        var independentLayer = road(84, 7, 8, false);
        store.addRoads(List.of(donor, old, newer, independentLayer));
        var lowered = withGrade(donor, 60);
        var replacement = road(60, 4, 3, true);

        var changed = store.commitConnectionJunction(donor, lowered, replacement);

        assertEquals(java.util.Set.of(RoadFingerprint.compute(replacement)), changed.acceptedRoads());
        assertFalse(changed.reopened().isEmpty());
        assertEquals(1, revocations.size());
        assertEquals(java.util.Set.of(RoadFingerprint.compute(donor), RoadFingerprint.compute(old),
                        RoadFingerprint.compute(newer), RoadFingerprint.compute(replacement)),
                revocations.getFirst().values().stream().flatMap(java.util.Set::stream)
                        .collect(java.util.stream.Collectors.toSet()));
        assertEquals(java.util.Set.of(lowered, replacement, independentLayer), java.util.Set.copyOf(store.loadAll()));
        store.close();
        try (var reopened = new RoadChunkStore(root)) {
            assertEquals(java.util.Set.of(lowered, replacement, independentLayer), java.util.Set.copyOf(reopened.loadAll()));
        }
    }

    @Test void connectionJunctionChecksOldDraftDependenciesAgainstThePublishedRoads() {
        var store = new RoadChunkStore(root);
        var donor = road(64, 1, 2, false);
        var old = road(64, 3, 4, false);
        var newer = road(65, 3, 4, false);
        var dependent = road(64, 5, 6, true);
        store.addRoads(List.of(donor, old, newer, dependent));
        var replacement = road(60, 4, 3, true);

        assertTrue(store.commitConnectionJunction(donor, withGrade(donor, 60), replacement).acceptedRoads().isEmpty());
        assertEquals(java.util.Set.of(donor, old, newer, dependent), java.util.Set.copyOf(store.loadAll()));
        try (var reopened = new RoadChunkStore(root)) {
            assertEquals(java.util.Set.of(donor, old, newer, dependent), java.util.Set.copyOf(reopened.loadAll()));
        }

        // 新主路仍能实际支撑既有支路时，允许全部旧次路一起退场。
        var supported = withGrade(replacement, 63);
        var lowered = withGrade(donor, 63);
        assertTrue(store.commitConnectionJunction(donor, lowered, supported).acceptedRoads()
                .contains(RoadFingerprint.compute(supported)));
        assertEquals(java.util.Set.of(lowered, supported, dependent), java.util.Set.copyOf(store.loadAll()));
    }

    @Test void ordinaryJunctionKeepsOtherDraftsOnTheSameConnection() {
        var store = new RoadChunkStore(root);
        var donor = road(64, 1, 2, false);
        var old = road(64, 3, 4, false);
        store.addRoads(List.of(donor, old));
        var replacement = road(60, 3, 4, true);
        var lowered = withGrade(donor, 60);
        assertTrue(store.commitJunction(donor, lowered, replacement).acceptedRoads()
                .contains(RoadFingerprint.compute(replacement)));
        assertEquals(java.util.Set.of(lowered, old, replacement), java.util.Set.copyOf(store.loadAll()));
    }

    @Test void collidingBranchCannotReplaceItsOwnDonorBeforeRejection() {
        var store = new RoadChunkStore(root);
        var donor = road(64, 1, 2, false);
        store.addRoad(donor);
        var result = store.commitJunction(donor, withGrade(donor, 60), withGrade(donor, 61));
        assertTrue(result.acceptedRoads().isEmpty());
        assertEquals(List.of(donor), new RoadChunkStore(root).loadAll());
    }

    @Test void interruptionAfterLoweringRestoresTheOriginalBeforeRetry() {
        var store = new RoadChunkStore(root);
        var original = road(64, 1, 2, false);
        var lowered = withGrade(original, 60);
        var branch = road(60, 3, 4, true);
        long donorKey = RoadFingerprint.compute(original);
        long branchKey = RoadFingerprint.compute(branch);
        store.addRoad(original);
        assertTrue(store.commitJunction(original, lowered, branch).acceptedRoads().contains(branchKey));
        assertEquals(lowered, store.loadByFingerprint(donorKey));
        Thread.currentThread().interrupt();
        try {
            // 对应 Road 在提交成功后收到取消并从 finally 撤销结果。
            store.deleteRoad(branchKey, branch);
        } finally {
            Thread.interrupted();
        }
        var reopened = new RoadChunkStore(root);
        assertNull(reopened.loadByFingerprint(branchKey));
        assertEquals(original, reopened.loadByFingerprint(donorKey));
        assertTrue(reopened.commitJunction(original, lowered, branch).acceptedRoads().contains(branchKey));
        reopened.acceptJunction(branch);
        reopened.deleteRoad(branchKey, branch);
        assertEquals(lowered, reopened.loadByFingerprint(donorKey), "已接纳后删路不能撤回历史变更");
    }

    @Test void cancellingABranchRespectsNewerDonorProfilesAndNewDependents() {
        var original = road(64, 1, 2, false);
        var lowered = withGrade(original, 60);
        var branch = road(60, 3, 4, true);
        long donorKey = RoadFingerprint.compute(original);
        long branchKey = RoadFingerprint.compute(branch);
        var changed = new RoadChunkStore(root.resolve("changed"));
        changed.addRoad(original);
        assertTrue(changed.commitJunction(original, lowered, branch).acceptedRoads().contains(branchKey));
        var newer = withGrade(original, 61);
        changed.replaceRoad(donorKey, newer);
        changed.deleteRoad(branchKey, branch);
        assertEquals(newer, changed.loadByFingerprint(donorKey));

        var shared = new RoadChunkStore(root.resolve("shared"));
        shared.addRoad(original);
        assertTrue(shared.commitJunction(original, lowered, branch).acceptedRoads().contains(branchKey));
        var other = road(60, 5, 6, true);
        shared.addRoad(other);
        assertTrue(shared.deleteRoadDetailed(branchKey, null).invalidated().isEmpty());
        assertEquals(lowered, shared.loadByFingerprint(donorKey));
        assertEquals(other, shared.loadByFingerprint(RoadFingerprint.compute(other)));
    }

    /** 路口降高只改定稿剖面，保留中心线及指纹。 */
    private static RoadData withGrade(RoadData road, int height) {
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                road.roadSegmentList(), road.spans(), Collections.nCopies(road.targetY().size(), height),
                road.ownerA2dKey(), road.ownerB2dKey());
    }

    @Test void loweringADonorCannotBreakAnAlreadyStoredBranch() {
        var store = new RoadChunkStore(root);
        var donor = road(64, 1, 2, false);
        var existingBranch = road(64, 3, 4, true);
        store.addRoads(List.of(donor, existingBranch));
        var result = store.commitJunction(donor, road(60, 1, 2, false), road(60, 5, 6, true));
        assertTrue(result.acceptedRoads().isEmpty());
        assertEquals(donor, store.loadByFingerprint(RoadFingerprint.compute(donor)));
        assertEquals(existingBranch, store.loadByFingerprint(RoadFingerprint.compute(existingBranch)));
    }

    @Test void deletingADonorRevokesDependentDataInTheSameCommit() {
        var store = new RoadChunkStore(root);
        var donor = road(64, 1, 2, false);
        var branch = road(64, 3, 4, true);
        var upperLayer = road(84, 5, 6, true);
        store.addRoads(List.of(donor, branch, upperLayer));
        var deletion = store.deleteRoadDetailed(RoadFingerprint.compute(donor), donor);
        assertEquals(List.of(branch), deletion.invalidated());
        assertFalse(deletion.changed().isEmpty());
        assertNull(store.loadByFingerprint(RoadFingerprint.compute(branch)));
        assertEquals(upperLayer, store.loadByFingerprint(RoadFingerprint.compute(upperLayer)));
        var reopened = new RoadChunkStore(root);
        assertNull(reopened.loadByFingerprint(RoadFingerprint.compute(branch)));
    }

    @Test void deletingOneDonorKeepsABranchSupportedByAnotherPhysicalRoad() {
        var store = new RoadChunkStore(root);
        var donor = road(64, 1, 2, false);
        var alternative = road(64, 7, 8, false);
        var branch = road(64, 3, 4, true);
        store.addRoads(List.of(donor, alternative, branch));
        var deletion = store.deleteRoadDetailed(RoadFingerprint.compute(donor), donor);
        assertTrue(deletion.invalidated().isEmpty());
        assertEquals(branch, new RoadChunkStore(root).loadByFingerprint(RoadFingerprint.compute(branch)));
    }

    private static RoadData road(int height, long a, long b, boolean reuse) {
        var stations = IntStream.range(0, 12).mapToObj(x -> {
            var point = new BlockPos(x, height, 0);
            return new RoadSegmentPlacement(point, List.of(point));
        }).toList();
        var spans = reuse ? List.of(new RoadSpan(stations.get(2).middlePos(), stations.get(7).middlePos(),
                SpanType.NETWORK_REUSE)) : List.<RoadSpan>of();
        return new RoadData(3, 0, List.of(), List.of(), stations, spans,
                Collections.nCopies(12, height), a, b);
    }

    /** 跨区块边界的平行路允许通过同一横断面的不同列接替支撑。 */
    private static RoadData columnRoad(int centerX, List<Integer> columns, int width, long a, long b) {
        var stations = IntStream.range(32, 44).mapToObj(z -> new RoadSegmentPlacement(
                new BlockPos(centerX, 64, z),
                columns.stream().map(x -> new BlockPos(x, 64, z)).toList())).toList();
        return new RoadData(width, 0, List.of(), List.of(), stations, List.of(),
                Collections.nCopies(stations.size(), 64), a, b);
    }
}
