package net.shiroha233.roadweaver.pathlogic.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 从正式村口入口核对候选顺序、逐阶段额度、两端方向及取消传播。 */
final class VillageDryApproachTest {
    private static final BoundingBox VILLAGE = new BoundingBox(0, 0, 0, 16, 100, 100);
    private static final BlockPos WET_MOUTH = new BlockPos(-1, 64, 50);
    private static final CulvertPlanner.Probe WATER = (x, z) -> x == WET_MOUTH.getX() && z == WET_MOUTH.getZ()
            ? CulvertPlanner.Water.wet(63, 40) : CulvertPlanner.Water.dry();

    @BeforeAll
    static void bootstrapMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void rejectedCandidatesKeepAllFourStagesAndTheirOwnAcceptanceBudgets() {
        var expected = new ArrayList<String>();
        for (String stage : List.of("near", "alternate", "far", "raised")) {
            expected.addAll(Collections.nCopies(4, stage));
        }
        for (boolean fromStart : new boolean[]{true, false}) {
            var road = road(fromStart);
            var before = List.copyOf(road);
            var stages = new ArrayList<String>();
            var result = VillageDryApproach.tryEnd(road, fromStart, 3, VILLAGE, WATER, (x, z) -> 64, candidate -> {
                assertCandidate(road, candidate, fromStart);
                stages.add(stage(road, candidate, fromStart));
                return false;
            });
            assertEquals(expected, stages);
            assertSame(road, result);
            assertEquals(before, road);
        }
    }

    @Test
    void theFirstAcceptedCandidateOfEachStageStopsTheSearchAndKeepsTheOppositeEnd() {
        var stages = List.of("near", "alternate", "far", "raised");
        for (boolean fromStart : new boolean[]{true, false}) {
            for (int stageIndex = 0; stageIndex < stages.size(); stageIndex++) {
                var road = road(fromStart);
                int acceptedCall = stageIndex * 4 + 1;
                var calls = new AtomicInteger();
                var accepted = new AtomicReference<List<RoadSegmentPlacement>>();
                var result = VillageDryApproach.tryEnd(road, fromStart, 3, VILLAGE, WATER, (x, z) -> 64, candidate -> {
                    if (calls.incrementAndGet() != acceptedCall) return false;
                    accepted.set(candidate);
                    return true;
                });
                assertEquals(acceptedCall, calls.get());
                assertSame(accepted.get(), result);
                assertCandidate(road, result, fromStart);
                assertEquals(stages.get(stageIndex), stage(road, result, fromStart));
            }
        }
    }

    @Test
    void cancellationFromAnyStagePropagatesWithoutTryingAnotherCandidate() {
        for (boolean fromStart : new boolean[]{true, false}) {
            for (int cancelledCall : new int[]{1, 5, 9, 13}) {
                var road = road(fromStart);
                var before = List.copyOf(road);
                var calls = new AtomicInteger();
                var cancellation = new CancellationException("村口验收取消");
                var actual = assertThrows(CancellationException.class, () -> VillageDryApproach.tryEnd(
                        road, fromStart, 3, VILLAGE, WATER, (x, z) -> 64, candidate -> {
                            if (calls.incrementAndGet() == cancelledCall) throw cancellation;
                            return false;
                        }));
                assertSame(cancellation, actual);
                assertEquals(cancelledCall, calls.get());
                assertEquals(before, road);
            }
        }
    }

    @Test
    void lowerMouthsKeepDistanceOrderSpacingAndFourProfileAttemptsFromEitherEnd() {
        var village = new BoundingBox(-10, 0, -12, 0, 100, 12);
        var original = PathPostProcessor.rasterizeStations(IntStream.rangeClosed(1, 18)
                .mapToObj(x -> new BlockPos(x, 64, 0)).toList(), 3);
        for (boolean fromStart : new boolean[]{true, false}) {
            var road = fromStart ? original : original.reversed();
            var mouths = new ArrayList<Integer>();
            var result = VillageDryApproach.tryLowerEnd(road, fromStart, 3, village,
                    (x, z) -> CulvertPlanner.Water.dry(), (x, z) -> x == 1 && z == 0 ? 84 : 64, 84, candidate -> {
                        var mouth = fromStart ? candidate.getFirst() : candidate.getLast();
                        assertSame(fromStart ? road.getLast() : road.getFirst(),
                                fromStart ? candidate.getLast() : candidate.getFirst());
                        assertEquals(64, mouth.middlePos().getY());
                        mouths.add(mouth.middlePos().getZ());
                        return false;
                    });
            assertEquals(List.of(-4, 4, -12, 12), mouths);
            assertSame(road, result);
        }
    }

    private static List<RoadSegmentPlacement> road(boolean fromStart) {
        var road = PathPostProcessor.rasterizeStations(IntStream.rangeClosed(0, 180)
                .mapToObj(i -> new BlockPos(-1 - i, 64, 50 - i)).toList(), 3);
        return fromStart ? road : road.reversed();
    }

    private static void assertCandidate(List<RoadSegmentPlacement> road, List<RoadSegmentPlacement> candidate,
            boolean fromStart) {
        assertNotSame(road, candidate);
        assertSame(fromStart ? road.getLast() : road.getFirst(),
                fromStart ? candidate.getLast() : candidate.getFirst());
        var mouth = fromStart ? candidate.getFirst() : candidate.getLast();
        assertFalse(mouth.positions().isEmpty());
        assertTrue(mouth.positions().stream().allMatch(p -> !WATER.at(p.getX(), p.getZ()).water()));
        // 村界裁切作用于新引道，追加引道会保留整段原路及其原有路幅。
        assertTrue(candidate.stream().filter(station -> road.stream().noneMatch(original -> original == station))
                .flatMap(station -> station.positions().stream()).noneMatch(p ->
                p.getX() >= VILLAGE.minX() && p.getX() <= VILLAGE.maxX()
                        && p.getZ() >= VILLAGE.minZ() && p.getZ() <= VILLAGE.maxZ()));
        var originalMouth = fromStart ? road.getFirst() : road.getLast();
        if (candidate.stream().anyMatch(station -> station == originalMouth)) {
            int retainedStart = fromStart ? candidate.size() - road.size() : 0;
            for (int index = 0; index < road.size(); index++) {
                assertSame(road.get(index), candidate.get(retainedStart + index));
            }
        }
    }

    private static String stage(List<RoadSegmentPlacement> road, List<RoadSegmentPlacement> candidate,
            boolean fromStart) {
        var originalMouth = fromStart ? road.getFirst() : road.getLast();
        if (candidate.stream().anyMatch(station -> station == originalMouth)) return "raised";
        var mouth = (fromStart ? candidate.getFirst() : candidate.getLast()).middlePos();
        if (mouth.getZ() == -1) return "alternate";
        return Math.abs(mouth.getZ() - WET_MOUTH.getZ()) <= 24 ? "near" : "far";
    }
}
