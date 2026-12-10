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
