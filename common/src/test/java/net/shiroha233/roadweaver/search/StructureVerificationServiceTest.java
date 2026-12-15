/* 文件职责：验证跨区块定位偏移与负坐标都能还原实际结构起点。 */
package net.shiroha233.roadweaver.search;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import net.minecraft.core.Holder;
import net.minecraft.core.Vec3i;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.structure.StructureCheckResult;
import net.minecraft.world.level.levelgen.structure.StructureSet;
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
    void spreadBoundsMatchFullEnumerationForBothDistributionsAndNegativeTiles() {
        var random = new java.util.Random(544010L);
        for (var type : RandomSpreadType.values()) {
            for (int trial = 0; trial < 384; trial++) {
                int spacing = 1 + random.nextInt(49);
                int separation = trial % 4 == 0 ? spacing - 1 : random.nextInt(spacing);
                var placement = new RandomSpreadStructurePlacement(spacing, separation, type, 182);
                int x = random.nextInt(-128, 128);
                int z = random.nextInt(-128, 128);
                var window = new StructurePredictor.ChunkWindow(x, z, x + random.nextInt(36), z + random.nextInt(36));
                long seed = random.nextLong();
                var baseline = new ArrayList<ChunkPos>();
                var filtered = new ArrayList<ChunkPos>();
                window.forEachSpread(placement, seed, false, baseline::add);
                window.forEachSpread(placement, seed, true, filtered::add);
                assertEquals(baseline, filtered, "起点与顺序均须相同");
            }
        }
    }

    @Test
    void overriddenSpreadCanUseEveryChunkRegardlessOfItsDeclaredSpacing() {
        var custom = new RandomSpreadStructurePlacement(32, 31, RandomSpreadType.LINEAR, 1) {
            @Override public boolean isStructureChunk(ChunkGeneratorStructureState state, int x, int z) {
                return z == -3;
            }
        };
        var window = new StructurePredictor.ChunkWindow(-3, -4, -1, -2);
        for (boolean prefilter : new boolean[]{false, true}) {
            var found = new ArrayList<ChunkPos>();
            window.forEachAvoidance(null, custom, prefilter, found::add);
            assertEquals(List.of(new ChunkPos(-3, -3), new ChunkPos(-2, -3), new ChunkPos(-1, -3)), found);
        }
    }

    @Test
    void customPlacementScansInclusiveBoundsInColumnOrder() {
        var custom = new RandomSpreadStructurePlacement(1, 0, RandomSpreadType.LINEAR, 1) {
            @Override public boolean applyAdditionalChunkRestrictions(int x, int z, long seed) {
                return fail("自定义放置不能按原版规则提前筛选");
            }
            @Override public boolean isStructureChunk(ChunkGeneratorStructureState state, int x, int z) {
                return true;
            }
        };
        var window = new StructurePredictor.ChunkWindow(-1, -1, 0, 1);
        var starts = new ArrayList<ChunkPos>();
        window.forEachAvoidance(null, custom, true, starts::add);
        assertEquals(List.of(new ChunkPos(-1, -1), new ChunkPos(-1, 0), new ChunkPos(-1, 1),
                new ChunkPos(0, -1), new ChunkPos(0, 0), new ChunkPos(0, 1)), starts);
    }

    @Test
    void denseSpreadPreservesAllFrequencyRulesAndExclusionZones() {
        var window = new StructurePredictor.ChunkWindow(-33, -19, 16, 28);
        var other = new RandomSpreadStructurePlacement(7, 3, RandomSpreadType.LINEAR, 1337);
        var zone = new StructurePlacement.ExclusionZone(Holder.direct(new StructureSet(List.of(), other)), 1);
        for (long seed : new long[]{42L, -544010L}) {
            var state = ChunkGeneratorStructureState.createForFlat(null, seed, null, Stream.empty());
            for (var method : StructurePlacement.FrequencyReductionMethod.values()) {
                var rule = new RandomSpreadStructurePlacement(Vec3i.ZERO, method, 0.17F, 181, Optional.of(zone),
                        1, 0, RandomSpreadType.TRIANGULAR);
                var expected = new ArrayList<ChunkPos>();
                var filtered = new ArrayList<ChunkPos>();
                window.forEachAvoidance(state, rule, false, expected::add);
                window.forEachAvoidance(state, rule, true, filtered::add);
                assertFalse(expected.isEmpty());
                assertEquals(expected, filtered, method.name());
            }
        }
    }
}
