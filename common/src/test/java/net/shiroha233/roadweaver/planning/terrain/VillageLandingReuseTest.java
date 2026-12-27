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
import net.shiroha233.roadweaver.pathlogic.structures.BenchmarkPlanningScope;
import net.shiroha233.roadweaver.pathlogic.structures.FootprintStructureFixture;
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

    @Test void unchangedVillageInputsReuseTheCompleteDraftAfterCheckingAllComparedBoundaryColumns() {
        var run = new Run();
        var first = run.find(false);
        int searches = run.searches.get(), samples = run.samples.get();
        assertEquals(4, run.faces.size(), "四方向先参加平面质量比较");
        assertEquals(first, run.find(true));
        assertEquals(first, run.find(false));
        assertEquals(first, run.find(true));
        assertEquals(1, run.comparisons.get());
        assertEquals(searches, run.searches.get(), "已比较的平面稿与正式恢复共用求解结果");
        assertEquals(4 * samples, run.samples.get(), "每批核对所有参与比较的准确列");
        assertEquals(3, run.memo.draftHits());
        assertFalse(run.memo.retainedInputsMatch(run.edge.from(), run.edge.to(), run.protection, 1,
                ignored -> true, run.terrain),
                "缺少村界精采入口的整批预筛不能直接跳过村口核对");
    }

    @Test void recaptureReconsidersAllEntrancesWhenAUsedColumnChanges() {
        var run = new Run();
        var route = run.find(false);
        int searches = run.searches.get();
        run.height = 68;
        var side = run.find(false);
        assertNotEquals(route.getFirst().atY(68), side.getFirst());
        assertEquals(2 * searches, run.searches.get());
        run.wet = true;
        var drySide = run.find(false);
        assertNotEquals(run.direct, drySide.getFirst().atY(0));
        assertEquals(drySide, run.find(true));
        assertEquals(3 * searches, run.searches.get());
        assertEquals(1, run.memo.draftHits());
    }

    @Test void dryVillageExitOutranksAFlatDirectApproachThroughWideWater() {
        var run = new Run();
        run.field = new FlatField() {
            @Override public boolean isRoutingWater(int x, int z) {
                return x >= 48 && x <= 72 && z == 0;
            }
        };
        run.planar = (from, to) -> {
            int bank = from.atY(0).equals(run.direct) ? 0 : 8;
            return List.of(from, new BlockPos(48, 64, bank), new BlockPos(72, 64, bank), to);
        };
        var selected = run.find(false);
        assertNotEquals(run.direct, selected.getFirst().atY(0));
        assertTrue(selected.stream().noneMatch(p -> run.field.isRoutingWater(p.getX(), p.getZ())));
        assertEquals(selected, run.find(true));
    }

    @Test void readyVillagePreviewsOnlyScoreWaterOnceEvenWhenTrackingAlternatives() {
        var run = new Run();
        var scored = new AtomicInteger();
        run.field = new FlatField() {
            @Override public boolean isRoutingWater(int x, int z) {
                if (x == 56) scored.incrementAndGet();
                return false;
            }
        };
        run.planar = (from, to) -> {
            int z = from.getZ() < 0 ? -14 : 14;
            return List.of(from, new BlockPos(from.getX(), 64, z), new BlockPos(56, 64, z), to);
        };
        var selected = run.find(false);
        assertEquals(4, run.faces.size());
        assertNotNull(selected);
        assertEquals(run.searches.get(), scored.get(), "每条首稿的中间水列只在四向比较中计分一次");
        assertEquals(selected, run.find(true));
        assertEquals(run.searches.get(), scored.get());
    }

    @Test void aMissingPlanarRouteOnlySkipsHardRecoveryWhenTheLockedLandingItselfIsBlocked() {
        var entry = new BlockPos(8, 64, 0);
        var exit = new BlockPos(96, 64, 0);
        var edge = new StructureConnection(entry, exit);
        var visited = new AtomicInteger();
        var field = new FlatField() {
            @Override public boolean contains(int x, int z) {
                visited.incrementAndGet();
                return super.contains(x, z);
            }
        };
        try {
            for (var obstacle : List.of(entry, exit, new BlockPos(52, 64, 0))) {
                var candidate = new RawPathSearch.CandidateSearch(null, edge, new PathfindingCostConfig(), null,
                        new ConfirmedLandingTerrain(field, entry, exit), entry, exit, 4,
                        (from, to, width, level, cache, sampled, settings) -> null, StreamsReflowingCompat.openSession(null));
                visited.set(0);
                FootprintStructureFixture.withSnapshot(FootprintStructureFixture.snapshot(obstacle), candidate::searchCandidate);
                assertEquals(obstacle.getX() == 52, candidate.recoveryAttempted());
                assertEquals(obstacle.getX() == 52, visited.get() > 0, "仅中段受阻仍须尝试三维绕行 " + obstacle);
            }
        } finally {
            RouteProfileTendency.clear(edge);
        }
    }

    @Test void expiredRecoveryStillComparesTheOtherVillageFacesAndReusesTheSelectedDraft() throws Exception {
        var now = new java.util.concurrent.atomic.AtomicLong(1_000);
        var constructor = net.shiroha233.roadweaver.runtime.ConnectionRecoveryBudget.Ledger.class
                .getDeclaredConstructor(long.class, java.util.function.LongSupplier.class);
        constructor.setAccessible(true);
        var ledger = constructor.newInstance(100L, (java.util.function.LongSupplier) now::get);
        var run = new Run();
        run.height = 88;
        run.otherHeight = 88;
        run.afterPlanar = () -> now.addAndGet(100);
        run.planar = (from, to) -> java.util.stream.IntStream.rangeClosed(0, 32).mapToObj(index -> {
            double t = index / 32.0;
            return new BlockPos((int) Math.round(from.getX() + (to.getX() - from.getX()) * t), 64,
                    (int) Math.round(from.getZ() + (to.getZ() - from.getZ()) * t));
        }).toList();
        List<BlockPos> first;
        try (var scope = ledger.open(run.edge)) {
            net.shiroha233.roadweaver.runtime.ConnectionRecoveryBudget.deadlineNanos();
            first = run.find(false);
        }
        assertNotNull(first, "恢复耗尽仍交接已找到的粗走廊");
        assertEquals(4, run.faces.size(), "停止昂贵恢复后，四个方向仍须参加粗选");
        int searches = run.searches.get();
        assertEquals(first, run.find(true));
        assertEquals(searches, run.searches.get(), "输入相同不能因正常预算结束而重做整组比较");
        assertEquals(1, run.memo.draftHits());
    }

    @Test void aBoundedOptionalSwitchbackMissDoesNotInvalidateACompletedDraft() {
        var from = new BlockPos(0, 64, 0);
        var to = new BlockPos(80, 80, 0);
        var edge = new StructureConnection(from, to);
        assertClimbDeficitReplay(edge, inputs -> {
            var result = MountainSwitchbackPlanner.findContourRoute(from, to, new FlatField(),
                    new PathfindingCostConfig().withPathGridStep(4), 4_000, 0);
            assertNull(result.path());
            return RawPathSearch.publishDraft(new RawPathSearch.Draft(List.of(from, to), 4));
        }, point -> new CoarseVillageLanding.Column(64, true), true);
    }

    @Test void changedAccurateHeightAndWetnessSelectTheCurrentVillageEntrance() {
        var run = new Run();
        var initial = run.find(false);
        int searches = run.searches.get();
        run.height = 68;
        var raised = run.find(true);
        assertNotEquals(initial.getFirst().atY(68), raised.getFirst(), "首选抬高后优先采用更平缓的侧向入口");
        assertEquals(64, raised.getFirst().getY());
        assertEquals(raised, run.find(true));
        assertEquals(2 * searches, run.searches.get());
        run.wet = true;
        var drySide = run.find(true);
        assertNotEquals(run.direct, drySide.getFirst().atY(0), "变湿的首选入口不能恢复旧稿");
        assertEquals(64, drySide.getFirst().getY());
        assertEquals(drySide, run.find(true));
        assertEquals(3, run.comparisons.get());
        assertEquals(3 * searches, run.searches.get());
    }

    @Test void theOtherVillagesAccurateExitHeightAlsoBelongsToTheDraftIdentity() {
        var run = new Run();
        run.secondVillage = new BoundingBox(84, 55, -7, 104, 90, 4);
        var initial = run.find(false);
        int searches = run.searches.get(), samples = run.samples.get();
        run.exitHeight = 68;
        var raised = run.find(true);
        assertNotEquals(initial.getLast().atY(68), raised.getLast(), "出口抬高后重新比较对侧村界");
        assertEquals(64, raised.getLast().getY());
        assertEquals(raised, run.find(true));
        assertEquals(2 * searches, run.searches.get());
        assertTrue(run.samples.get() >= 3 * samples, "两端所有比较列都须随批确认");
    }

    @Test void aPreviouslyRejectedWetFaceIsReconsideredWhenItBecomesDry() {
        var run = new Run();
        run.wet = true;
        var alternative = run.find(false);
        int searches = run.searches.get();
        assertNotEquals(run.direct, alternative.getFirst().atY(0));
        run.wet = false;
        var direct = run.find(true);
        assertEquals(run.direct, direct.getFirst().atY(0), "完整身份须包括曾经淘汰的首选列");
        assertEquals(direct, run.find(true));
        assertEquals(2 * searches, run.searches.get());
    }

    @Test void unavailableBoundaryColumnsKeepOtherCompletedCandidatesWithoutPublishingAWholeDraft() {
        var run = new Run();
        run.find(false);
        int searches = run.searches.get();
        run.unavailable = true;
        var alternative = run.find(true);
        int secondSearches = run.searches.get();
        assertNotNull(alternative);
        assertEquals(alternative, run.find(true));
        assertEquals(secondSearches, run.searches.get(), "第三批只复核入口证据，已完成平面候选不重搜");
        assertEquals(3, run.comparisons.get(), "缺列时每批仍需重新确认村口");
        assertTrue(run.searches.get() <= searches + 5,
                "缺失首选列只触发一次新比较，下一批复用其他入口的平面求解");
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
        int searches = run.searches.get();
        run.water++;
        run.find(true);
        run.config = "step4-new-cost";
        run.find(true);
        run.find(true);
        assertEquals(3 * searches, run.searches.get());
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

    @Test void accurateClimbRingsBelongToTheWholeDraftIdentity() {
        for (int change = 0; change < 3; change++) {
            var run = new ClimbRun();
            var initial = run.find(false);
            assertFalse(run.memo.retainedInputsMatch(run.start, run.goal, run.protection, 1,
                    ignored -> true, run.terrain), "整批预筛必须把准确接坡列交回逐路核对");
            assertEquals(initial, run.find(true));
            assertEquals(1, run.searches.get());
            if (change == 0) run.innerHeight = 74;
            if (change == 1) run.outerHeight = 74;
            if (change == 2) run.wet = true;
            var changed = run.find(true);
            assertNotEquals(initial, changed, "内圈高程、外圈高程和干湿变化都须重新判断接坡");
            assertEquals(changed, run.find(true));
            assertEquals(2, run.searches.get(), "变化后只重算一次，再复用当前准确证据");
        }
    }

    @Test void unknownClimbColumnsCannotPublishACompleteOrdinaryDraft() {
        for (boolean retainCandidate : List.of(false, true)) {
            var run = new ClimbRun();
            run.retainCandidate = retainCandidate;
            run.unknown = true;
            run.find(false);
            run.find(true);
            assertEquals(2, run.searches.get(), "含未知接坡列的候选也不能冻结为完成");
            assertEquals(0, run.memo.draftHits());
        }
    }

    @Test void repeatedClimbChecksShareColumnsAndReleaseTheirScope() {
        var calls = new AtomicInteger();
        var run = new ClimbRun();
        var inputs = new VillageLandingInputs(run::sample);
        inputs.inScope(() -> {
            for (int i = 0; i < 2; i++) run.check(point -> {
                calls.incrementAndGet();
                return run.sample(point);
            });
            return null;
        });
        assertEquals(17, calls.get());
        assertEquals(inputs.capture().size(), calls.get(), "同一条粗稿的重复接坡检查只精采一次");
        int before = calls.get();
        run.check(point -> {
            calls.incrementAndGet();
            return run.sample(point);
        });
        assertTrue(calls.get() > before, "离开整稿作用域后不能继续读上一条路的准确列");
    }

    @Test void aPartialDraftRechecksKnownClimbInputsBeforeRestoringCompletedCandidates() {
        var run = new ClimbRun();
        run.retainCandidate = true;
        run.unknownOther = true;
        var initial = run.find(false);
        assertEquals(initial, run.find(true));
        assertEquals(1, run.searches.get(), "另一候选缺列时仍可沿用完成的接坡候选");
        run.innerHeight = 74;
        assertNotEquals(initial, run.find(true), "完整候选的接坡列变化时不能因另一候选缺列丢掉已知证据");
        assertEquals(2, run.searches.get());
    }

    @Test void failedAndNestedClimbScopesRestoreThePreviousCollector() {
        var outer = new VillageLandingInputs(point -> new CoarseVillageLanding.Column(80, true));
        var inner = new VillageLandingInputs(point -> new CoarseVillageLanding.Column(70, true));
        var first = new BlockPos(1, 0, 0);
        var second = new BlockPos(2, 0, 0);
        outer.inScope(() -> {
            VillageLandingInputs.sampleClimb(first, point -> new CoarseVillageLanding.Column(80, true));
            assertThrows(IllegalStateException.class, () -> inner.inScope(() -> {
                VillageLandingInputs.sampleClimb(first, point -> new CoarseVillageLanding.Column(70, true));
                throw new IllegalStateException("失败候选");
            }));
            VillageLandingInputs.sampleClimb(second, point -> new CoarseVillageLanding.Column(81, true));
            return null;
        });
        assertEquals(2, outer.capture().size());
        assertEquals(1, inner.capture().size());
        assertEquals(80, outer.capture().get(first).height());
        assertEquals(70, inner.capture().get(first).height());
    }

    private static final class ClimbRun {
        final BlockPos start = new BlockPos(40, 82, 0), goal = new BlockPos(20, 88, 0);
        final InitialBandSolveReuse memo = new InitialBandSolveReuse();
        final AtomicInteger searches = new AtomicInteger();
        final PathTerrainField field = new FlatField() {
            @Override public int height(int x, int z) { return x >= 32 ? 82 : 74; }
        };
        final CoarseTerrainRegion.SolveTerrain terrain = new CoarseTerrainRegion.SolveTerrain(
                CoarseRegionBounds.aligned(ResourceLocation.withDefaultNamespace("overworld"), 0, -16, 112, 24, 4),
                63, Map.of());
        final PlanningSnapshot protection = new PlanningSnapshot(
                Set.of(), Map.of(), Set.of(), Set.of(), Set.of(), LongSet.of(1), 3);
        int innerHeight = 85, outerHeight = 83;
        boolean wet, unknown, retainCandidate, unknownOther;

        CoarseVillageLanding.Column sample(BlockPos point) {
            if (unknown || unknownOther && point.equals(start.atY(0))) return null;
            int height = point.getX() == 24 ? innerHeight : point.getX() == 28 ? outerHeight : 74;
            return new CoarseVillageLanding.Column(height, !wet);
        }

        CoarseClimbLanding check(java.util.function.Function<BlockPos, CoarseVillageLanding.Column> sample) {
            return CoarseClimbLanding.check(field, goal, 4, false, 0.5, 12, 3, sample);
        }

        List<BlockPos> find(boolean replay) {
            var inputs = new VillageLandingInputs(this::sample);
            return memo.inPass(replay, null, terrain, "step4", () -> InitialBandSolveReuse.wholeDraft(
                    start, goal, protection, 1, () -> inputs.inScope(() -> {
                        java.util.function.Supplier<List<BlockPos>> search = () -> {
                            searches.incrementAndGet();
                            var landing = check(this::sample);
                            // 用真实接坡搜索的可达性区分当前整稿，同时保留失败时的独立备选。
                            var grid = new PathfindingCostConfig().withPathGridStep(4).forCoarseDetourDisk();
                            try (var ignored = BenchmarkPlanningScope.openWithoutStructures()) {
                                var path = CoarseHeightAwarePlanner.findCoarseClimb(null, start, goal, landing.terrain(),
                                        grid, 4_000, 4.0, candidate -> true).path();
                                return path == null ? List.of(start, goal) : path;
                            }
                        };
                        var path = retainCandidate ? InitialBandSolveReuse.landing(
                                new InitialBandSolveReuse.Landing(start, goal, false, false), search, () -> () -> {})
                                : search.get();
                        if (unknownOther) inputs.sample(start);
                        return path;
                    }), () -> () -> {}, new InitialBandSolveReuse.DraftChecks(
                            new InitialBandSolveReuse.DraftWater<>(() -> 1, Integer.class, saved -> saved == 1),
                            inputs, () -> true)));
        }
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
        int height = 64, exitHeight = 64, otherHeight = 64, water = 1;
        Runnable afterPlanar = () -> {};
        java.util.function.BiFunction<BlockPos, BlockPos, List<BlockPos>> planar = List::of;
        final Set<Integer> faces = new java.util.HashSet<>();
        boolean wet, unavailable;
        FlatField field = new FlatField();
        String config = "step4";

        List<BlockPos> find(boolean replay) {
            var inputs = new VillageLandingInputs(point -> {
                samples.incrementAndGet();
                if (point.equals(direct)) return unavailable ? null : new CoarseVillageLanding.Column(height, !wet);
                if (point.equals(new BlockPos(83, 0, 0))) return new CoarseVillageLanding.Column(exitHeight, true);
                return new CoarseVillageLanding.Column(otherHeight, true);
            });
            var grid = new PathfindingCostConfig();
            grid.setPathGridStep(4);
            try {
                return RawPathSearch.measure(() -> memo.inPass(replay, null, terrain, config, () ->
                        InitialBandSolveReuse.wholeDraft(edge.from(), edge.to(), protection, 1, () -> {
                            comparisons.incrementAndGet();
                            return new VillageLandingSearch(null, edge, grid, null, field, 4,
                                    (from, to, width, level, cache, sampled, settings) -> {
                                        searches.incrementAndGet();
                                        faces.add(from.getX() < village.minX() ? 0 : from.getX() > village.maxX()
                                                ? 1 : from.getZ() < village.minZ() ? 2 : 3);
                                        afterPlanar.run();
                                        return PathResult.raw(planar.apply(from, to));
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

    private static class FlatField implements PathTerrainField {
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
