package net.shiroha233.roadweaver.pathlogic.core;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileDpSource;
import net.shiroha233.roadweaver.postprocess.PathPostProcessor;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 模拟勘测中一列深凹和旁边的缓坡；用真实施工剖面验证候选，不能靠 fake 宣称绕路成功。 */
final class RoadProfileRecoveryTest {
    @Test void floodedVillageBoundaryUsesTheSameSideDryLandingAndKeepsTheTail() {
        var road = PathPostProcessor.rasterizeStations(
                IntStream.rangeClosed(1, 18).mapToObj(x -> new BlockPos(x, 64, 0)).toList(), 3);
        var village = new net.minecraft.world.level.levelgen.structure.BoundingBox(-10, 0, -12, 0, 100, 12);
        var water = (net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner.Probe) (x, z) ->
                x <= 2 && Math.abs(z) < 3
                        ? net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner.Water.wet(63, 40)
                        : net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner.Water.dry();
        var candidate = VillageDryApproach.tryEnd(road, true, 3, village, water, (x, z) -> 64);
        assertNotSame(road, candidate);
        assertEquals(1, candidate.getFirst().middlePos().getX());
        assertTrue(candidate.getFirst().positions().stream().noneMatch(p -> water.at(p.getX(), p.getZ()).water()));
        assertTrue(candidate.stream().allMatch(s -> s.middlePos().getX() > 0));
        assertSame(road.getLast(), candidate.getLast());
        // 全是水时不得生成悬空的“旱岸入口”。
        assertSame(road, VillageDryApproach.tryEnd(road, true, 3, village,
                (x, z) -> net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner.Water.wet(63, 40), (x, z) -> 64));
        var checked = new java.util.ArrayList<Integer>();
        var second = VillageDryApproach.tryEnd(road, true, 3, village, water, (x, z) -> 64, next -> {
            checked.add(next.getFirst().middlePos().getZ());
            return checked.size() == 2;
        });
        // 首个旱口被纵断面否决仍应换点，否则第一次命中干地就会结束搜索。
        assertEquals(2, checked.size());
        assertNotEquals(checked.getFirst(), checked.getLast());
        assertEquals(checked.getLast().intValue(), second.getFirst().middlePos().getZ());
    }

    @Test void floodedSideCanReachDryAdjacentFaceWithoutEnteringVillage() {
        var village = new net.minecraft.world.level.levelgen.structure.BoundingBox(-12, 0, -8, 0, 100, 8);
        var line = IntStream.rangeClosed(1, 42).mapToObj(i -> new BlockPos(i / 3 + 1, 64, i - 1)).toList();
        var road = PathPostProcessor.rasterizeStations(line, 3);
        var result = VillageDryApproach.tryEnd(road, true, 3, village, (x, z) -> z <= 8
                ? net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner.Water.wet(63, 40)
                : net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner.Water.dry(), (x, z) -> 64);
        // 整个原边涉水，须从邻面接回，并沿用原路线尾部。
        assertNotSame(road, result);
        assertEquals(9, result.getFirst().middlePos().getZ());
        assertSame(road.getLast(), result.getLast());
        assertTrue(result.stream().flatMap(station -> station.positions().stream()).noneMatch(village::isInside));
    }

    private static final List<BlockPos> STRAIGHT = IntStream.rangeClosed(0, 12)
            .mapToObj(x -> new BlockPos(x, 64, 0)).toList();
    private static final List<BlockPos> AROUND = List.of(STRAIGHT.getFirst(), new BlockPos(2, 64, 3),
            new BlockPos(10, 64, 3), STRAIGHT.getLast());

    @Test void aCrestLockCanKeepBothEndsAndUseASideSlope() {
        var line = PathPostProcessor.rasterizeStations(STRAIGHT, 5);
        var original = assertThrows(ProfileConflict.Rejected.class, () -> profile(line));
        assertEquals(ProfileConflict.Reason.LOCKED_HEIGHT, original.conflict().reason());
        int expectedLimiter = original.conflict().limitingStation();
        assertEquals(6, expectedLimiter);
        var chosen = RoadProfileRecovery.solve(line, 5, RoadProfileRecoveryTest::profile, (seen, station, witness, perform) -> {
            assertEquals(STRAIGHT, seen);
            assertEquals(expectedLimiter, station);
            assertEquals(original.conflict(), witness, "地表搜索必须收到锁高端和限制端的同一份见证");
            assertFalse(perform.test(STRAIGHT), "原线不能假装是替代线");
            assertTrue(perform.test(AROUND), "相同端点有可施工的地表旁路");
        });
        assertEquals(STRAIGHT.getFirst(), chosen.segments().getFirst().middlePos());
        assertEquals(STRAIGHT.getLast(), chosen.segments().getLast().middlePos());
        assertTrue(chosen.segments().stream().anyMatch(s -> s.middlePos().getZ() == 3));
        assertEquals(64, chosen.heights().getFirst());
        assertEquals(64, chosen.heights().getLast());
        for (int i = 2; i < chosen.heights().size(); i++)
            assertTrue(Math.abs(chosen.heights().get(i) - chosen.heights().get(i - 2)) <= 1);
    }

    @Test void validRoutesDoNotSearchAndAnInvalidCandidateDoesNotPublish() {
        var valid = PathPostProcessor.rasterizeStations(PathPostProcessor.densifyStationGaps(AROUND, 2), 5);
        var untouched = RoadProfileRecovery.solve(valid, 5, RoadProfileRecoveryTest::profile,
                (line, station, witness, accept) -> fail("有效线路不应再次预采样或搜索"));
        assertSame(valid, untouched.segments());
        var input = PathPostProcessor.rasterizeStations(STRAIGHT, 5);
        var calls = new AtomicInteger();
        var failure = assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.solve(input, 5,
                RoadProfileRecoveryTest::profile, (line, station, witness, accept) -> {
                    calls.incrementAndGet();
                    assertFalse(accept.test(List.of(STRAIGHT.getFirst(), new BlockPos(11, 64, 3))));
                }));
        assertEquals(1, calls.get());
        assertEquals(ProfileConflict.Reason.LOCKED_HEIGHT, failure.conflict().reason());
        assertEquals(STRAIGHT.get(6), failure.conflict().repairCenter(),
                "下一轮必须用精采坐标选窗，正式站号不能作为粗线路下标");
    }

    private static RoadProfileRecovery.Profile profile(List<RoadSegmentPlacement> segments) {
        int n = segments.size();
        var y = segments.stream().map(RoadSegmentPlacement::middlePos)
                .mapToInt(p -> p.getX() == 6 && p.getZ() == 0 ? 48 : 64).toArray();
        int[] pin = new int[n];
        boolean[] fixed = new boolean[n];
        pin[0] = pin[n - 1] = 64;
        fixed[0] = fixed[n - 1] = true;
        var cfg = new ProfileDpSource.Constraints(pin, null, 8, null, fixed);
        var solution = TargetProfileRepair.solveForRoad(y, new boolean[n], 5, 4, 1, 1, cfg, ignored -> new boolean[n]);
        return new RoadProfileRecovery.Profile(segments, List.of(), java.util.Arrays.stream(solution.orElseThrow()).boxed().toList());
    }
}
