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

/** .307冻结横断面与原高程；合成引道、宽松挖填窗口仅证明局部恢复机制，不代表原服地形可行。 */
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
