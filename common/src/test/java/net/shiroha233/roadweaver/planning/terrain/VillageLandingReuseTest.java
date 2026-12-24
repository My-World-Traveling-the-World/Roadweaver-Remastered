package net.shiroha233.roadweaver.planning.terrain;

import static org.junit.jupiter.api.Assertions.*;

import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathfinding.PathResult;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseRegionBounds;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainRegion;
import net.shiroha233.roadweaver.pathlogic.structures.PlanningSnapshot;
import net.shiroha233.roadweaver.planning.RouteProfileTendency;
import net.shiroha233.roadweaver.solverbridge.InitialBandSolveReuse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** 跨批复用仍经过生产村口枚举、准确列确认、粗坡评分与元数据恢复。 */
final class VillageLandingReuseTest {
    @BeforeAll static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test void unchangedVillageInputsReuseTheCompleteDraftAfterCheckingOneBoundaryColumn() {
        var run = new Run();
        var first = run.find(false);
        assertEquals(first, run.find(true));
        assertEquals(first, run.find(true));
        assertEquals(1, run.comparisons.get());
        assertEquals(1, run.searches.get());
        assertEquals(3, run.samples.get(), "每批只确认实际使用的首选列");
        assertEquals(2, run.memo.draftHits());
        assertFalse(run.memo.retainedInputsMatch(run.edge.from(), run.edge.to(), run.protection, 1,
                ignored -> true, run.terrain),
                "缺少村界精采入口的整批预筛不能直接跳过村口核对");
    }

    @Test void changedAccurateHeightAndWetnessSelectTheCurrentVillageEntrance() {
        var run = new Run();
        var initial = run.find(false);
        run.height = 68;
        var raised = run.find(true);
        assertEquals(initial.getFirst().atY(68), raised.getFirst());
        assertEquals(raised, run.find(true));
        assertEquals(2, run.searches.get());
        run.wet = true;
        var drySide = run.find(true);
        assertNotEquals(raised.getFirst(), drySide.getFirst(), "变湿的入口应重新比较其他村界");
        assertEquals(64, drySide.getFirst().getY());
        assertEquals(drySide, run.find(true));
        assertEquals(3, run.comparisons.get());
        assertEquals(3, run.searches.get());
    }

    @Test void theOtherVillagesAccurateExitHeightAlsoBelongsToTheDraftIdentity() {
        var run = new Run();
        run.secondVillage = new BoundingBox(84, 55, -7, 104, 90, 4);
        var initial = run.find(false);
        run.exitHeight = 68;
        var raised = run.find(true);
        assertEquals(initial.getLast().atY(68), raised.getLast());
        assertEquals(raised, run.find(true));
        assertEquals(2, run.searches.get());
        assertEquals(6, run.samples.get(), "两端村界每批各确认一列");
    }

    @Test void aPreviouslyRejectedWetFaceIsReconsideredWhenItBecomesDry() {
        var run = new Run();
        run.wet = true;
        var alternative = run.find(false);
        assertNotEquals(run.direct, alternative.getFirst().atY(0));
        run.wet = false;
        var direct = run.find(true);
        assertEquals(run.direct, direct.getFirst().atY(0), "完整身份须包括曾经淘汰的首选列");
        assertEquals(direct, run.find(true));
        assertEquals(2, run.searches.get());
    }

    @Test void unavailableBoundaryColumnsKeepOtherCompletedCandidatesWithoutPublishingAWholeDraft() {
        var run = new Run();
        run.find(false);
        run.unavailable = true;
        var alternative = run.find(true);
        assertNotNull(alternative);
        assertEquals(alternative, run.find(true));
        assertEquals(3, run.comparisons.get(), "缺列时每批仍需重新确认村口");
        assertEquals(2, run.searches.get(), "其他已完成村口仍按准确入口身份复用");
        assertEquals(0, run.memo.draftHits());
        run.unavailable = false;
        var restored = run.find(true);
        assertEquals(restored, run.find(true));
        assertEquals(4, run.comparisons.get());
        assertEquals(1, run.memo.draftHits());
    }

    @Test void waterOrConfigurationChangesCannotReuseAnEarlierVillageDraft() {
        var run = new Run();
        run.find(false);
        run.water++;
        run.find(true);
        run.config = "step4-new-cost";
        run.find(true);
        run.find(true);
        assertEquals(3, run.searches.get());
        assertEquals(1, run.memo.draftHits());
    }

    @Test void boundaryEvidenceIsAnImmutableSnapshotAndUnknownColumnsAreNotCachedAsKnown() {
        var calls = new AtomicInteger();
        var inputs = new VillageLandingInputs(point -> calls.incrementAndGet() == 1
                ? null : new CoarseVillageLanding.Column(64, true));
        var point = new BlockPos(29, 100, 0);
        assertNull(inputs.sample(point));
        assertEquals(new CoarseVillageLanding.Column(64, true), inputs.sample(point.atY(0)));
        assertEquals(2, calls.get());
        assertNull(inputs.capture(), "同批出现未知列后，后续命中不能反向证明早先比较完整");
        var known = new VillageLandingInputs(ignored -> new CoarseVillageLanding.Column(64, true));
        known.sample(point);
        var saved = known.capture();
        assertTrue(saved.containsKey(point.atY(0)));
        assertThrows(UnsupportedOperationException.class, saved::clear);
        assertTrue(known.unchanged(saved));
    }

    /** 粗坡测试共用正式交接入口，分别确认度量与桥隧倾向恢复。 */
    static RawPathSearch.Draft assertClimbDeficitReplay(StructureConnection connection,
            java.util.function.Function<VillageLandingInputs, List<BlockPos>> search,
            java.util.function.Function<BlockPos, CoarseVillageLanding.Column> sample, boolean expectReplay) {
        var bounds = CoarseRegionBounds.aligned(ResourceLocation.withDefaultNamespace("overworld"), 0, -4, 32, 4, 4);
        var terrain = new CoarseTerrainRegion.SolveTerrain(bounds, 63, Map.of());
        var protection = new PlanningSnapshot(Set.of(), Map.of(), Set.of(), Set.of(), Set.of(), LongSet.of(1), 3);
        var memo = new InitialBandSolveReuse();
        java.util.function.Function<Boolean, List<BlockPos>> reuse = skipSearch -> {
            var inputs = new VillageLandingInputs(sample);
            return InitialBandSolveReuse.wholeDraft(connection.from(), connection.to(), protection, 9,
                    () -> skipSearch ? fail("已完成粗稿在输入一致时应复用") : search.apply(inputs),
                    () -> RawPathSearch.captureDraftProfile(connection),
                    new InitialBandSolveReuse.DraftChecks(
                            new InitialBandSolveReuse.DraftWater<>(() -> 1, Integer.class, saved -> saved == 1),
                            inputs, () -> true));
        };
        var first = RouteProfileTendency.evaluate(connection, RouteProfileTendency.Tendency.BALANCED,
                () -> RawPathSearch.measure(() -> memo.inPass(false, null, terrain, "step4",
                        () -> reuse.apply(false))));
        var second = RouteProfileTendency.evaluate(connection, RouteProfileTendency.Tendency.BRIDGE_FIRST,
                () -> RawPathSearch.measure(() -> memo.inPass(true, null, terrain, "step4",
                        () -> reuse.apply(expectReplay))));
        assertEquals(first.result(), second.result());
        assertEquals(first.tendency(), second.tendency());
        assertEquals(expectReplay ? 1 : 0, memo.draftHits());
        return second.result();
    }

    private static final class Run {
        final StructureConnection edge = new StructureConnection(new BlockPos(24, 64, 0), new BlockPos(96, 64, 0));
        final BoundingBox village = new BoundingBox(17, 55, -7, 28, 90, 4);
        final BlockPos direct = new BlockPos(29, 0, 0);
        final InitialBandSolveReuse memo = new InitialBandSolveReuse();
        final CoarseTerrainRegion.SolveTerrain terrain = new CoarseTerrainRegion.SolveTerrain(
                CoarseRegionBounds.aligned(ResourceLocation.withDefaultNamespace("overworld"), 0, -16, 112, 24, 4),
                63, Map.of());
        final PlanningSnapshot protection = new PlanningSnapshot(
                Set.of(), Map.of(), Set.of(), Set.of(), Set.of(), LongSet.of(1), 3);
        final AtomicInteger searches = new AtomicInteger(), comparisons = new AtomicInteger(), samples = new AtomicInteger();
        BoundingBox secondVillage;
        int height = 64, exitHeight = 64, water = 1;
        boolean wet, unavailable;
        String config = "step4";

        List<BlockPos> find(boolean replay) {
            var inputs = new VillageLandingInputs(point -> {
                samples.incrementAndGet();
                if (point.equals(direct)) return unavailable ? null : new CoarseVillageLanding.Column(height, !wet);
                if (point.equals(new BlockPos(83, 0, 0))) return new CoarseVillageLanding.Column(exitHeight, true);
                return new CoarseVillageLanding.Column(64, true);
            });
            var grid = new PathfindingCostConfig();
            grid.setPathGridStep(4);
            var field = new FlatField();
            try {
                return RawPathSearch.measure(() -> memo.inPass(replay, null, terrain, config, () ->
                        InitialBandSolveReuse.wholeDraft(edge.from(), edge.to(), protection, 1, () -> {
                            comparisons.incrementAndGet();
                            return new VillageLandingSearch(null, edge, grid, null, field, 4,
                                    (from, to, width, level, cache, sampled, settings) -> {
                                        searches.incrementAndGet();
                                        return PathResult.raw(List.of(from, to));
                                    }, StreamsReflowingCompat.openSession(null))
                                    .find(edge.from(), edge.to(), village, secondVillage, inputs::sample, null, false);
                        }, () -> RawPathSearch.captureDraftProfile(edge),
                                new InitialBandSolveReuse.DraftChecks(new InitialBandSolveReuse.DraftWater<>(
                                        () -> water, Integer.class, saved -> saved == water), inputs, () -> true)))).path();
            } finally {
                RouteProfileTendency.clear(edge);
            }
        }
    }

    private static final class FlatField implements PathTerrainField {
        public int seaLevel() { return 63; }
        public int height(int x, int z) { return 64; }
        public int oceanFloor(int x, int z) { return 64; }
        public boolean isColumnWater(int x, int z) { return false; }
        public boolean isNearWater(int x, int z, int distance) { return false; }
        public Holder<Biome> biome(int x, int z) { return null; }
        public boolean contains(int x, int z) { return x >= 0 && x <= 112 && z >= -16 && z <= 24; }
        public int step() { return 4; }
        public boolean hasAccurateSample(int x, int z) { return contains(x, z); }
    }
}
