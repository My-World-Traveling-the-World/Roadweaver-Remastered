package net.shiroha233.roadweaver.persistence.chunk;

import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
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
}
