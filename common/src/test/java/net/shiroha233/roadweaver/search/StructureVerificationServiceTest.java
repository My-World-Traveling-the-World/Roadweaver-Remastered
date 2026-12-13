/* 文件职责：验证跨区块定位偏移与负坐标都能还原实际结构起点。 */
package net.shiroha233.roadweaver.search;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import net.minecraft.core.Vec3i;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.StructureCheckResult;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadType;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StructureVerificationServiceTest {
    @org.junit.jupiter.api.BeforeAll
    static void bootstrap() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test
    void failedChecksRequireRetryUnlessAnotherPlacementConfirmsTheCandidate() {
        StructurePlacement a = new RandomSpreadStructurePlacement(32, 8, RandomSpreadType.LINEAR, 1);
        StructurePlacement b = new RandomSpreadStructurePlacement(32, 8, RandomSpreadType.LINEAR, 2);
        var rules = List.of(a, b);
        var failure = new IllegalStateException("区块暂不可读");
        assertSame(failure, assertThrows(IllegalStateException.class, () ->
                StructureVerificationService.hasPossibleStart(rules, p -> { throw failure; })));
        assertSame(failure, assertThrows(IllegalStateException.class, () ->
                StructureVerificationService.hasPossibleStart(rules, p -> {
                    if (p == a) throw failure;
                    return StructureCheckResult.START_NOT_PRESENT;
                })));
        assertTrue(StructureVerificationService.hasPossibleStart(rules, p -> {
            if (p == a) throw failure;
            return StructureCheckResult.CHUNK_LOAD_NEEDED;
        }));
        assertTrue(StructureVerificationService.hasPossibleStart(rules, p -> StructureCheckResult.START_PRESENT));
        assertFalse(StructureVerificationService.hasPossibleStart(rules, p -> StructureCheckResult.START_NOT_PRESENT));
        assertThrows(java.util.concurrent.CancellationException.class, () ->
                StructureVerificationService.hasPossibleStart(rules, p -> {
                    if (p == a) throw new java.util.concurrent.CancellationException();
                    return StructureCheckResult.START_PRESENT;
                }));
    }

    @Test
    void offsetLocatePositionMapsBackToItsOriginalStartChunk() {
        var placement = new RandomSpreadStructurePlacement(new Vec3i(40, 0, -35),
                StructurePlacement.FrequencyReductionMethod.DEFAULT, 1F, 0, Optional.empty(),
                32, 8, RandomSpreadType.LINEAR);
        for (var chunk : new ChunkPos[]{new ChunkPos(0, 0), new ChunkPos(-3, -7), new ChunkPos(5, 11)}) {
            var locate = placement.getLocatePos(chunk);
            assertNotEquals(chunk, new ChunkPos(locate), "夹具必须真实跨越起点区块");
            assertEquals(chunk, StructureVerificationService.startChunk(placement, locate));
        }
    }

    @Test
    void spreadPredictionClipsByStartChunkBeforeApplyingLocateOffset() {
        var placement = new RandomSpreadStructurePlacement(new Vec3i(40, 0, -35),
                StructurePlacement.FrequencyReductionMethod.DEFAULT, 1F, 181, Optional.empty(),
                32, 8, RandomSpreadType.LINEAR);
        long seed = 544010L;
        var origin = placement.getPotentialStructureChunk(seed, -64, -96);
        var window = new StructurePredictor.ChunkWindow(origin.x, origin.z, origin.x, origin.z);
        var starts = new ArrayList<ChunkPos>();
        window.forEachSpread(placement, seed, starts::add);
        assertEquals(List.of(origin), starts);
        var locate = placement.getLocatePos(starts.getFirst());
        assertFalse(window.contains(new ChunkPos(locate)));
        assertEquals(origin, StructureVerificationService.startChunk(placement, locate));

        // 相邻位置仍在同一散布单元，只扫描该列时应剔除窗外起点。
        var adjacent = new StructurePredictor.ChunkWindow(origin.x + 1, origin.z, origin.x + 1, origin.z);
        adjacent.forEachSpread(placement, seed, ignored -> fail("窗外起点不能进入避让预测"));
    }

    @Test
    void customPlacementScansInclusiveBoundsInColumnOrder() {
        var window = new StructurePredictor.ChunkWindow(-1, -1, 0, 1);
        var starts = new ArrayList<ChunkPos>();
        window.forEachChunk(starts::add);
        assertEquals(List.of(new ChunkPos(-1, -1), new ChunkPos(-1, 0), new ChunkPos(-1, 1),
                new ChunkPos(0, -1), new ChunkPos(0, 0), new ChunkPos(0, 1)), starts);
    }
}
