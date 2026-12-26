package net.shiroha233.roadweaver.pathlogic.core;

import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileDpSource;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileFeasibility;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 冻结真实横断面与原高程，局部输入及合成引道用于验证恢复机制，完整存档仍须单独回放。 */
final class ProfileFootprintPropagationTest {
    @Test
    void theE17WitnessCanPropagateFiveStationsPastTheOriginalCoreAndHalo() throws Exception {
        assertObservedRepair("E17", 2);
    }

    @Test
    void theE1WitnessCanPropagateAcrossTwoAdjacentBends() throws Exception {
        assertObservedRepair("E1", 3);
    }

    @Test
    void equalE18CenterHeightsStillIncludeTheActualInterpolatingSupportEdge() throws Exception {
        var fixture = fixture("E18", 24);
        var before = RoadProfileRecovery.Profile.fromRoad(fixture.road());
        assertEquals(138, before.heights().get(fixture.first()));
        assertEquals(138, before.heights().get(fixture.last()));
        var projection = new Projection(before);
        var result = repair(fixture, before, projection, new ProfileFootprintHeightRepair.Budget(24));
        assertNotNull(result, "只钉原同高两站会空转，实际735→736的插值支撑也必须进入平台核心");
        assertEquals(4, projection.calls);
        for (int i = fixture.first() - 5; i <= fixture.last() + 3; i++) {
            assertEquals(138, result.heights().get(i));
        }
        assertNull(RoadProfileRecovery.clashAtNewFootprint(List.of(), result, 5));
        for (int i = 2; i < result.heights().size(); i++) {
            assertTrue(Math.abs(result.heights().get(i) - result.heights().get(i - 2)) <= 1,
                    "原普通坡仍须满足隔站半格坡限，扩核心不能授予新整格许可");
        }
    }

    @Test
    void everyCoreExpansionConsumesTheSameExistingBudget() throws Exception {
        var fixture = fixture("E1", 24);
        var before = RoadProfileRecovery.Profile.fromRoad(fixture.road());
        var shortBudget = new ProfileFootprintHeightRepair.Budget(2);
        var limited = new Projection(before);
        assertNull(repair(fixture, before, limited, shortBudget));
        assertEquals(2, limited.calls);
        assertFalse(shortBudget.take());
        var exactBudget = new ProfileFootprintHeightRepair.Budget(3);
        var sufficient = new Projection(before);
        assertNotNull(repair(fixture, before, sufficient, exactBudget));
        assertEquals(3, sufficient.calls);
        assertFalse(exactBudget.take(), "两次扩核心不得重建额度或绕过第三次正式试案的扣额");
    }

    @Test
    void aDistantReturningLegCannotTurnTheLocalTrialIntoAHugePlatform() throws Exception {
        var fixture = fixture("E17", 24);
        var road = fixture.road();
        var old = road.roadSegmentList();
        var target = old.get(fixture.first()).middlePos();
        var last = old.getLast().middlePos();
        var centers = new ArrayList<>(old.stream().map(RoadSegmentPlacement::middlePos).toList());
        centers.add(last.east(200));
        centers.add(new BlockPos(target.getX() + 200, last.getY(), target.getZ()));
        centers.add(target.above(32));
        var heights = new ArrayList<>(road.targetY());
        heights.add(road.targetY().getLast());
        heights.add(222);
        heights.add(222);
        var sections = new ArrayList<>(PathPostProcessor.rasterizeStations(centers, 5).stream()
                .map(station -> new RoadSegmentPlacement(station.middlePos(), station.positions(), true)).toList());
        for (int i = 0; i < old.size(); i++) sections.set(i, old.get(i));
        var spans = new ArrayList<>(road.spans());
        spans.add(new RoadSpan(last, centers.getLast(), SpanType.TUNNEL));
        var returning = RoadUnitStations.normalize(new RoadData(5, road.roadType(), road.materials(), road.slabMaterials(),
                sections, spans, heights, road.ownerA2dKey(), road.ownerB2dKey()));
        var before = RoadProfileRecovery.Profile.fromRoad(returning);
        var projection = new Projection(before);
        var farWitnesses = new AtomicInteger();
        var original = RoadProfileRecovery.clashAtNewFootprint(List.of(), RoadProfileRecovery.Profile.fromRoad(road), 5);
        assertNotNull(original);
        var conflict = new ProfileConflict(ProfileConflict.Reason.SLOPE_WINDOW, fixture.last(), fixture.first(),
                219, 223, original.column());
        var result = ProfileFootprintHeightRepair.tryCandidates(before, 5, conflict, line -> {
            var candidate = projection.apply(line);
            var clash = RoadProfileRecovery.localFootprintClash(before, candidate, 5, original.column());
            if (clash != null && clash.later() - clash.earlier() > 100) farWitnesses.incrementAndGet();
            return candidate;
        }, Function.identity(), new ProfileFootprintHeightRepair.Budget(24));
        assertNull(result, "远处同列路腿应交其他几何或分层候选，不能将几百站压成一个局部平台");
        assertEquals(3, farWitnesses.get(), "低中高每案都确实遇到真实远腿共列施工体积冲突");
        assertEquals(6, projection.calls, "每高度仅原核心和相邻扩核两案，不向远腿继续大幅扩展");
    }

    @Test
    void theAcceptedCoreRemainsHardDuringTheHelpersContinuation() throws Exception {
        var fixture = fixture("E1", 24);
        var before = RoadProfileRecovery.Profile.fromRoad(fixture.road());
        var continued = new AtomicInteger();
        var result = ProfileFootprintHeightRepair.tryCandidates(before, 5, conflict(fixture, before),
                new Projection(before), candidate -> {
                    continued.incrementAndGet();
                    var constraints = constraints(candidate, Map.of());
                    for (int i = fixture.first(); i <= fixture.last() + 15; i++) {
                        assertTrue(constraints.pinnedStations()[i], "后续恢复必须仍看到刚验收的扩展核心是TRIAL硬约束");
                        assertEquals(98, constraints.pin()[i]);
                    }
                    return candidate;
                }, new ProfileFootprintHeightRepair.Budget(24));
        assertNotNull(result);
        assertEquals(1, continued.get());
        assertFalse(constraints(before, Map.of()).pinnedStations()[fixture.first()], "退出后仍须释放临时作用域");
    }

    @Test
    void nativePinsCannotBeMovedToMakeTheExpandedPlatformFeasible() throws Exception {
        var fixture = fixture("E17", 24);
        var before = RoadProfileRecovery.Profile.fromRoad(fixture.road());
        var projection = new Projection(before, Map.of(fixture.first(), 223, fixture.last(), 219));
        assertNull(repair(fixture, before, projection, new ProfileFootprintHeightRepair.Budget(24)));
        assertEquals(3, projection.calls, "低、中、高均须真实服从两个不同高度的原生硬锚");
        assertEquals(223, before.heights().get(fixture.first()));
        assertEquals(219, before.heights().get(fixture.last()));
        assertFalse(constraints(before, Map.of()).pinnedStations()[fixture.first()]);
    }

    @Test
    void metadataAnchorsKeepTheirOriginalHeightsThroughPropagation() throws Exception {
        var fixture = fixture("E17", 24);
        for (var type : List.of(SpanType.NETWORK_REUSE, SpanType.PROTECTED_GAP, SpanType.JUNCTION_ANCHOR)) {
            var road = fixture.road();
            var spans = new ArrayList<>(road.spans());
            spans.add(new RoadSpan(road.roadSegmentList().get(fixture.first()).middlePos(),
                    road.roadSegmentList().get(fixture.last()).middlePos(), type));
            var before = new RoadProfileRecovery.Profile(road.roadSegmentList(), spans, road.targetY(),
                    RoadProfileRecovery.Profile.fromRoad(road).pavementMode());
            var projection = new Projection(before);
            var result = repair(fixture, before, line -> {
                var candidate = projection.apply(line);
                for (int i = fixture.first(); i <= fixture.last(); i++) {
                    assertEquals(before.heights().get(i), candidate.heights().get(i), type.toString());
                }
                return candidate;
            }, new ProfileFootprintHeightRepair.Budget(24));
            if (result != null) {
                for (int i = fixture.first(); i <= fixture.last(); i++) {
                    assertEquals(before.heights().get(i), result.heights().get(i));
                }
            }
            assertTrue(projection.calls > 0);
        }
    }

    @Test
    void observedEastParallelLegsExpandBeyondTenStationsWithinTheirSharedFootprint() throws Exception {
        try (var reader = new InputStreamReader(Objects.requireNonNull(getClass().getResourceAsStream(
                "/construction/east-basic-platform-20261211.json")), StandardCharsets.UTF_8)) {
            var fixture = JsonParser.parseReader(reader).getAsJsonObject();
            var road = RoadData.CODEC.parse(JsonOps.INSTANCE, fixture.get("road")).getOrThrow();
            var before = RoadProfileRecovery.Profile.fromRoad(road);
            int[] terrain = new com.google.gson.Gson().fromJson(fixture.get("terrain"), int[].class);
            int[] reference = before.heights().stream().mapToInt(Integer::intValue).toArray();
            var initial = RoadProfileRecovery.clashAtNewFootprint(List.of(), before, road.width());
            assertNotNull(initial);
            assertEquals(23, initial.earlier());
            assertEquals(83, initial.later());
            var conflict = new ProfileConflict(ProfileConflict.Reason.SLOPE_WINDOW, initial.later(), initial.earlier(),
                    reference[initial.later()], reference[initial.earlier()], initial.column());
            var expandedTrials = new AtomicInteger();
            var budget = new ProfileFootprintHeightRepair.Budget(2);
            ProfileFootprintHeightRepair.tryCandidates(before, road.width(), conflict, line -> {
                var current = new RoadProfileRecovery.Profile(line, before.spans(), before.heights(), before.pavementMode());
                var retained = constraints(current, Map.of());
                if (retained.pinnedStations()[11] && retained.pinnedStations()[91]
                        && retained.pin()[11] == 74 && retained.pin()[91] == 74) expandedTrials.incrementAndGet();
                var centers = line.stream().map(RoadSegmentPlacement::middlePos).toList();
                retained = new ProfileDpSource.Constraints(retained.pin(), retained.mustBeCovered(), retained.minCover(),
                        retained.deckFloor(), retained.pinnedStations(),
                        net.shiroha233.roadweaver.pathlogic.profile.ProfileGradeWindow.from(centers, null, null,
                                net.shiroha233.roadweaver.core.constants.GradeCap.Mode.LOOSE));
                int[] solved = TargetProfileRepair.solveForRoad(terrain, null, 5, 2, 1, 1, retained,
                        new TargetProfileRepair.Options(null, null, false, null, null, null,
                                ignored -> new boolean[line.size()], centers, reference)).orElseThrow();
                var bounds = ProfileDpSource.prepareBounds(terrain, null, 5, 2, 1, 1, retained);
                for (int i = 0; i < solved.length; i++) {
                    assertTrue(solved[i] >= bounds.lo()[i] && solved[i] <= bounds.hi()[i],
                            "真实采样的挖填与锚高窗口 station=" + i);
                }
                return new RoadProfileRecovery.Profile(line, before.spans(), Arrays.stream(solved).boxed().toList(),
                        before.pavementMode());
            }, Function.identity(), budget);
            assertTrue(expandedTrials.get() > 0, "同一空间争用带的11..91必须使用第二份额度重算，不能因新增20站放弃");
            assertFalse(budget.take(), "扩核仍须消耗原两份试案额度");
            assertFalse(constraints(before, Map.of()).pinnedStations()[23], "退出后恢复平台作用域");
        }
    }

    @Test
    void aGradedTunnelShellCannotCountItsOwnRepeatedColumnAsAnotherLeg() throws Exception {
        var centers = java.util.stream.IntStream.range(0, 51)
                .mapToObj(i -> new BlockPos(i, 64 + i / 2, i % 3)).toList();
        var line = PathPostProcessor.rasterizeStations(centers, 5);
        int[] heights = centers.stream().mapToInt(BlockPos::getY).toArray();
        var profile = new RoadProfileRecovery.Profile(line,
                List.of(new RoadSpan(centers.getFirst(), centers.getLast(), SpanType.TUNNEL)),
                Arrays.stream(heights).boxed().toList());
        var shell = net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder
                .plannedSection(line.get(25), 25, centers, heights, 0).shell();
        assertTrue(shell.stream().map(position -> position.atY(0)).distinct().count() < shell.size(),
                "正式斜坡洞壳必须真实包含同XZ不同Y的重复列");
        var method = ProfileFootprintHeightRepair.class.getDeclaredMethod("contestedColumns",
                RoadProfileRecovery.Profile.class, int.class, int.class, int.class);
        method.setAccessible(true);
        var contested = (java.util.Map<?, ?>) method.invoke(null, profile, 5, 0, line.size() - 1);
        assertTrue(contested.isEmpty(), "一条前行洞腿内的正常接坡和本身重复列都不能制造空间争用簇");
    }

    @Test
    void aSeparateSpatialClashCanContinueWhileTheCurrentPlatformRemainsHard() throws Exception {
        var fixture = independentFixture();
        var solver = new IndependentProjection(fixture);
        var handedOff = new AtomicInteger();
        var result = ProfileFootprintHeightRepair.tryCandidates(fixture.before(), 5,
                independentConflict(fixture.before()), solver, candidate -> {
                    handedOff.incrementAndGet();
                    var held = constraints(candidate, Map.of());
                    boolean[] trial = RoadProfileRecovery.retainedTrialStations(candidate.segments());
                    for (int i = 0; i < trial.length; i++) {
                        if (i >= 23 && i <= 83) assertTrue(trial[i]);
                        if (trial[i]) {
                            assertTrue(held.pinnedStations()[i]);
                            assertEquals(candidate.heights().get(i), held.pin()[i],
                                    "实际试案硬核心须全部继承，不能释放后再处理另一个空间簇");
                        }
                    }
                    var clash = RoadProfileRecovery.clashAtNewFootprint(List.of(), candidate, 5);
                    assertNotNull(clash, "本回调必须是带未修新见证的独立冲突交接");
                    int first = java.util.stream.IntStream.range(0, trial.length).filter(i -> trial[i]).min().orElseThrow();
                    int last = java.util.stream.IntStream.range(0, trial.length).filter(i -> trial[i]).max().orElseThrow();
                    assertTrue(Math.max(0, Math.max(first, clash.earlier()) - Math.min(last, clash.later())) <= 5,
                            "真实反例的站序区间相接，旧gap>context条件不能覆盖");
                    int nextStation = trial[clash.earlier()] ? clash.later() : clash.earlier();
                    if (nextStation == 0) nextStation = clash.later();
                    var nested = new AtomicInteger();
                    RoadProfileRecovery.solveRetainingPlatform(candidate, nextStation, nextStation,
                            candidate.heights().get(nextStation), Math.max(0, nextStation - 5),
                            Math.min(candidate.segments().size() - 1, nextStation + 5), solver, next -> {
                                nested.incrementAndGet();
                                var inherited = constraints(next, Map.of());
                                for (int i = 0; i < trial.length; i++) {
                                    if (trial[i]) {
                                        assertTrue(inherited.pinnedStations()[i]);
                                        assertEquals(held.pin()[i], inherited.pin()[i]);
                                    }
                                }
                                return null;
                            });
                    assertEquals(1, nested.get(), "后续真实求坡必须成功进入仍持有外层硬核心的作用域");
                    // 下一个簇尚未完成整路终验，此回调只验证正式交接及硬核心继承，不交付未完成稿。
                    return null;
                }, new ProfileFootprintHeightRepair.Budget(48), true);
        assertEquals(1, handedOff.get(), "已经修好的空间簇不能因另一簇站序相接而整案丢弃");
        assertNull(result);
        assertTrue(solver.calls > 1);
        assertFalse(constraints(fixture.before(), Map.of()).pinnedStations()[23]);
    }

    @Test
    void anIndependentContinuationCannotReturnAStillConflictingWholeRoad() throws Exception {
        var fixture = independentFixture();
        var calls = new AtomicInteger();
        var originalRegionStillClashes = new AtomicInteger();
        var result = ProfileFootprintHeightRepair.tryCandidates(fixture.before(), 5,
                independentConflict(fixture.before()), new IndependentProjection(fixture), candidate -> {
                    calls.incrementAndGet();
                    assertNotNull(RoadProfileRecovery.clashAtNewFootprint(List.of(), candidate, 5));
                    if (originalRegionClash(fixture.before(), candidate) != null) originalRegionStillClashes.incrementAndGet();
                    return candidate;
                }, new ProfileFootprintHeightRepair.Budget(48), true);
        assertTrue(calls.get() > 0, "必须实际进入新增交接，才证明终验拒绝了失效回调");
        assertTrue(originalRegionStillClashes.get() > 0,
                "交接允许继续联立原邻域中的其他冲突，原域未清的稿件仍必须通过整路终验才可交付");
        assertNull(result, "continuation返回未修完的剖面时仍须checkedProfile整路拒收");
        assertFalse(constraints(fixture.before(), Map.of()).pinnedStations()[23]);
    }

    @Test
    void cancellingAnIndependentContinuationReleasesItsHardPlatformScope() throws Exception {
        var fixture = independentFixture();
        var cancellation = new java.util.concurrent.CancellationException("取消独立空间簇交接");
        var actual = assertThrows(java.util.concurrent.CancellationException.class, () ->
                ProfileFootprintHeightRepair.tryCandidates(fixture.before(), 5,
                        independentConflict(fixture.before()), new IndependentProjection(fixture), candidate -> {
                            assertTrue(constraints(candidate, Map.of()).pinnedStations()[23]);
                            throw cancellation;
                        }, new ProfileFootprintHeightRepair.Budget(48), true));
        assertSame(cancellation, actual);
        assertFalse(constraints(fixture.before(), Map.of()).pinnedStations()[23]);
        boolean[] restored = RoadProfileRecovery.retainedTrialStations(fixture.before().segments());
        assertTrue(java.util.stream.IntStream.range(0, restored.length).noneMatch(i -> restored[i]));
    }

    @Test
    void theIndependentContinuationConsumesTheSameTrialBudget() throws Exception {
        var fixture = independentFixture();
        var solver = new IndependentProjection(fixture);
        var budget = new ProfileFootprintHeightRepair.Budget(48);
        var downstream = new AtomicInteger();
        var result = ProfileFootprintHeightRepair.tryCandidates(fixture.before(), 5,
                independentConflict(fixture.before()), solver, candidate -> {
                    while (budget.take()) downstream.incrementAndGet();
                    return null;
                }, budget, true);
        assertNull(result);
        assertTrue(downstream.get() > 0, "独立交接必须在原额度内继续，不能等旧低中高全部失败后丢弃进展");
        assertEquals(48, solver.platformTrials.size() + downstream.get(),
                "同一平台内部的依赖重解不另扣额度，实际平台试案与后续试案合计仍只有48次");
        assertFalse(budget.take());
    }

    @Test
    void theDefaultLocalEntryDoesNotHandoffAnAdjacentSpatialClash() throws Exception {
        var fixture = independentFixture();
        var calls = new AtomicInteger();
        var result = ProfileFootprintHeightRepair.tryCandidates(fixture.before(), 5,
                independentConflict(fixture.before()), new IndependentProjection(fixture), candidate -> {
                    calls.incrementAndGet();
                    return candidate;
                }, new ProfileFootprintHeightRepair.Budget(48));
        assertEquals(0, calls.get(), "只有正式整路恢复入口启用独立交接，默认局部入口仍按原逻辑试案");
        assertNull(result);
    }

    @Test
    void aWitnessInsideTheSameHardCoreCannotUseSpatialHandoff() throws Exception {
        var fixture = independentFixture();
        var original = independentConflict(fixture.before());
        var clash = RoadProfileRecovery.clashAtNewFootprint(List.of(), fixture.before(), 5);
        var method = ProfileFootprintHeightRepair.class.getDeclaredMethod("spatiallyIndependentClash",
                RoadProfileRecovery.Profile.class, int.class, ProfileConflict.class,
                net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator.FootprintClash.class,
                int.class, int.class, int.class);
        method.setAccessible(true);
        assertEquals(false, method.invoke(null, fixture.before(), 5, original, clash, 23, 83, 5),
                "同核心见证没有新增站段，不能因空间分簇判断改变而交接空转");
    }

    private static ProfileConflict independentConflict(RoadProfileRecovery.Profile before) {
        var clash = RoadProfileRecovery.clashAtNewFootprint(List.of(), before, 5);
        assertNotNull(clash);
        return new ProfileConflict(ProfileConflict.Reason.SLOPE_WINDOW, clash.later(), clash.earlier(),
                before.heights().get(clash.later()), before.heights().get(clash.earlier()), clash.column());
    }

    private static net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator.FootprintClash originalRegionClash(
            RoadProfileRecovery.Profile before, RoadProfileRecovery.Profile candidate) {
        var original = independentConflict(before).repairCenter();
        return RoadProfileRecovery.clashAtNewFootprint(before.segments(), candidate, 5, i -> {
            var center = candidate.segments().get(i).middlePos();
            return Math.max(Math.abs((long) center.getX() - original.getX()),
                    Math.abs((long) center.getZ() - original.getZ())) <= 9;
        });
    }

    private record IndependentFixture(RoadProfileRecovery.Profile before, int[] terrain) {}

    /** 真实前216站加合成接坡，只用于局部完整输入；原7708站仍有后续独立冲突。 */
    private static IndependentFixture independentFixture() throws Exception {
        try (var reader = new InputStreamReader(Objects.requireNonNull(ProfileFootprintPropagationTest.class
                .getResourceAsStream("/construction/east-basic-two-platforms-20261211.json")), StandardCharsets.UTF_8)) {
            var item = JsonParser.parseReader(reader).getAsJsonObject();
            var source = RoadData.CODEC.parse(JsonOps.INSTANCE, item.get("road")).getOrThrow();
            int[] sampled = new com.google.gson.Gson().fromJson(item.get("terrain"), int[].class);
            var centers = new ArrayList<>(source.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList());
            var end = centers.getLast();
            // 截断站保留草稿身份，向西64格的合成引道末端才固定为原截断站的76格高程。
            for (int i = 1; i <= 64; i++) centers.add(end.west(i));
            var sections = new ArrayList<>(PathPostProcessor.rasterizeStations(centers, source.width()));
            for (int i = 0; i < source.roadSegmentList().size(); i++) sections.set(i, source.roadSegmentList().get(i));
            var reference = new ArrayList<>(source.targetY());
            reference.addAll(java.util.Collections.nCopies(64, source.targetY().getLast()));
            int[] terrain = Arrays.copyOf(sampled, reference.size());
            Arrays.fill(terrain, sampled.length, terrain.length, source.targetY().getLast());
            return new IndependentFixture(new RoadProfileRecovery.Profile(sections, source.spans(), reference,
                    RoadProfileRecovery.Profile.fromRoad(source).pavementMode()), terrain);
        }
    }

    private static final class IndependentProjection implements Function<List<RoadSegmentPlacement>, RoadProfileRecovery.Profile> {
        private final IndependentFixture fixture;
        private final java.util.Set<List<Integer>> platformTrials = new java.util.HashSet<>();
        private int calls;

        IndependentProjection(IndependentFixture fixture) { this.fixture = fixture; }

        @Override public RoadProfileRecovery.Profile apply(List<RoadSegmentPlacement> line) {
            calls++;
            var before = fixture.before();
            var current = new RoadProfileRecovery.Profile(line, before.spans(), before.heights(), before.pavementMode());
            var retained = constraints(current, Map.of());
            boolean[] trial = RoadProfileRecovery.retainedTrialStations(line);
            int first = java.util.stream.IntStream.range(0, trial.length).filter(i -> trial[i]).min().orElseThrow();
            int last = java.util.stream.IntStream.range(0, trial.length).filter(i -> trial[i]).max().orElseThrow();
            platformTrials.add(List.of(first, last, retained.pin()[first]));
            var centers = line.stream().map(RoadSegmentPlacement::middlePos).toList();
            retained = new ProfileDpSource.Constraints(retained.pin(), retained.mustBeCovered(), retained.minCover(),
                    retained.deckFloor(), retained.pinnedStations(),
                    net.shiroha233.roadweaver.pathlogic.profile.ProfileGradeWindow.from(centers, null, null,
                            net.shiroha233.roadweaver.core.constants.GradeCap.Mode.LOOSE));
            int[] reference = before.heights().stream().mapToInt(Integer::intValue).toArray();
            int[] solved = TargetProfileRepair.solveForRoad(fixture.terrain(), null, 5, 2, 1, 1, retained,
                    new TargetProfileRepair.Options(null, null, false, null, null, null,
                            ignored -> new boolean[line.size()], centers, reference)).orElseThrow();
            return new RoadProfileRecovery.Profile(line, before.spans(), Arrays.stream(solved).boxed().toList(), before.pavementMode());
        }
    }

    private static void assertObservedRepair(String name, int expectedCalls) throws Exception {
        var fixture = fixture(name, 24);
        var before = RoadProfileRecovery.Profile.fromRoad(fixture.road());
        var original = RoadProfileRecovery.clashAtNewFootprint(List.of(), before, 5);
        assertNotNull(original);
        assertEquals(fixture.first(), original.earlier());
        assertEquals(fixture.last(), original.later());
        var projection = new Projection(before);
        var result = repair(fixture, before, projection, new ProfileFootprintHeightRepair.Budget(24));
        assertNotNull(result, name + "真实相邻见证应能在同一额度内联动平台");
        assertEquals(expectedCalls, projection.calls);
        assertEquals(before.heights().getFirst(), result.heights().getFirst());
        assertEquals(before.heights().getLast(), result.heights().getLast());
        for (int i = 0; i < before.segments().size(); i++) assertSame(before.segments().get(i), result.segments().get(i));
        assertNull(RoadProfileRecovery.clashAtNewFootprint(List.of(), result, 5));
    }

    private static RoadProfileRecovery.Profile repair(Fixture fixture, RoadProfileRecovery.Profile before,
            Function<List<RoadSegmentPlacement>, RoadProfileRecovery.Profile> profiles,
            ProfileFootprintHeightRepair.Budget budget) {
        return ProfileFootprintHeightRepair.tryCandidates(before, 5, conflict(fixture, before), profiles,
                Function.identity(), budget);
    }

    private static ProfileConflict conflict(Fixture fixture, RoadProfileRecovery.Profile before) {
        var clash = RoadProfileRecovery.clashAtNewFootprint(List.of(), before, 5);
        assertNotNull(clash);
        return new ProfileConflict(ProfileConflict.Reason.SLOPE_WINDOW, fixture.last(), fixture.first(),
                before.heights().get(fixture.last()), before.heights().get(fixture.first()), clash.column());
    }

    static final class Projection implements Function<List<RoadSegmentPlacement>, RoadProfileRecovery.Profile> {
        final RoadProfileRecovery.Profile before;
        final Map<Integer, Integer> nativePins;
        int calls;

        Projection(RoadProfileRecovery.Profile before) { this(before, Map.of()); }

        Projection(RoadProfileRecovery.Profile before, Map<Integer, Integer> nativePins) {
            this.before = before;
            this.nativePins = nativePins;
        }

        @Override
        public RoadProfileRecovery.Profile apply(List<RoadSegmentPlacement> line) {
            calls++;
            var current = new RoadProfileRecovery.Profile(line, before.spans(), before.heights(), before.pavementMode());
            var constraints = constraints(current, nativePins);
            int[] reference = before.heights().stream().mapToInt(Integer::intValue).toArray();
            var bounds = ProfileDpSource.prepareBounds(reference, null, 96, 96, 1, 1, constraints);
            var centers = line.stream().map(RoadSegmentPlacement::middlePos).toList();
            var pairs = RoadProfileRecovery.retainedWholeStepPairs(centers);
            int[] solved = ProfileFeasibility.project(reference, bounds.lo(), bounds.hi(), 1, 1, pairs)
                    .orElseThrow(() -> new IllegalArgumentException("真实坡限与原生硬锚无法同时满足"));
            return new RoadProfileRecovery.Profile(line, before.spans(), Arrays.stream(solved).boxed().toList(),
                    before.pavementMode());
        }
    }

    private static ProfileDpSource.Constraints constraints(RoadProfileRecovery.Profile profile,
            Map<Integer, Integer> nativePins) {
        int n = profile.segments().size();
        int[] pin = new int[n];
        boolean[] fixed = new boolean[n];
        fixed[0] = fixed[n - 1] = true;
        pin[0] = profile.heights().getFirst();
        pin[n - 1] = profile.heights().getLast();
        nativePins.forEach((station, height) -> {
            fixed[station] = true;
            pin[station] = height;
        });
        return RoadProfileRecovery.retainHeightConstraints(profile.segments().stream()
                .map(RoadSegmentPlacement::middlePos).toList(),
                new ProfileDpSource.Constraints(pin, null, 0, null, fixed), 1, 1);
    }

    record Fixture(RoadData road, int first, int last) {}

    static Fixture fixture(String name, int padding) throws Exception {
        try (var reader = new InputStreamReader(Objects.requireNonNull(ProfileFootprintPropagationTest.class
                .getResourceAsStream("/construction/adjacent-platform-307.json")), StandardCharsets.UTF_8)) {
            for (var element : JsonParser.parseReader(reader).getAsJsonObject().getAsJsonArray("cases")) {
                var item = element.getAsJsonObject();
                if (!name.equals(item.get("name").getAsString())) continue;
                var road = RoadData.CODEC.parse(JsonOps.INSTANCE, item.get("road")).getOrThrow();
                int offset = item.getAsJsonArray("sourceRange").get(0).getAsInt();
                return new Fixture(approaches(road, padding),
                        item.getAsJsonArray("sourceCore").get(0).getAsInt() - offset + padding,
                        item.getAsJsonArray("sourceCore").get(1).getAsInt() - offset + padding);
            }
        }
        throw new IllegalArgumentException(name);
    }

    private static RoadData approaches(RoadData road, int count) {
        if (count == 0) return road;
        var old = road.roadSegmentList();
        var first = old.getFirst().middlePos();
        var second = old.get(1).middlePos();
        var last = old.getLast().middlePos();
        var penultimate = old.get(old.size() - 2).middlePos();
        var points = new ArrayList<BlockPos>();
        var heights = new ArrayList<Integer>();
        for (int i = count; i > 0; i--) {
            points.add(first.offset(Integer.signum(first.getX() - second.getX()) * i, 0,
                    Integer.signum(first.getZ() - second.getZ()) * i));
            heights.add(road.targetY().getFirst());
        }
        points.addAll(old.stream().map(RoadSegmentPlacement::middlePos).toList());
        heights.addAll(road.targetY());
        for (int i = 1; i <= count; i++) {
            points.add(last.offset(Integer.signum(last.getX() - penultimate.getX()) * i, 0,
                    Integer.signum(last.getZ() - penultimate.getZ()) * i));
            heights.add(road.targetY().getLast());
        }
        var sections = new ArrayList<>(PathPostProcessor.rasterizeStations(points, road.width()).stream()
                .map(station -> new RoadSegmentPlacement(station.middlePos(), station.positions(), old.getFirst().steepGrade()))
                .toList());
        for (int i = 0; i < old.size(); i++) sections.set(i + count, old.get(i));
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(), sections,
                road.spans(), heights, road.ownerA2dKey(), road.ownerB2dKey());
    }
}
