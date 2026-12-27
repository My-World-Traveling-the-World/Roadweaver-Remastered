package net.shiroha233.roadweaver.pathlogic.core;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import net.shiroha233.roadweaver.pathlogic.postprocess.SawtoothMetric;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class RoadRouteQualityImproverTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void aValidatedShortcutReducesShortOscillationsAndKeepsBothEndpoints() {
        var original = road(false);
        var improved = RoadRouteQualityImprover.improve(original, path -> rebuild(original, path), candidate -> true);
        assertNotSame(original, improved);
        assertEquals(original.roadSegmentList().getFirst().middlePos(), improved.roadSegmentList().getFirst().middlePos());
        assertEquals(original.roadSegmentList().getLast().middlePos(), improved.roadSegmentList().getLast().middlePos());
        assertTrue(SawtoothMetric.measureStations(improved.roadSegmentList(), 2).flips()
                < SawtoothMetric.measureStations(original.roadSegmentList(), 2).flips());
        assertTrue(improved.roadSegmentList().size() <= original.roadSegmentList().size());
        assertEquals(original.materials(), improved.materials());
        assertEquals(original.ownerA2dKey(), improved.ownerA2dKey());
        assertEquals(original.ownerB2dKey(), improved.ownerB2dKey());
    }

    @Test
    void aLocallyShorterShortcutCannotIncreaseWholeRouteOscillations() {
        var original = road(false);
        var points = java.util.stream.IntStream.range(0, 49).mapToObj(index -> new BlockPos(index, 64,
                new int[]{0, 1, 0, -1}[index % 4])).toList();
        var shortPeriod = rebuild(original, points);
        int originalFlips = SawtoothMetric.measure(points, 2).flips();
        var improved = RoadRouteQualityImprover.improve(shortPeriod, path -> {
            assertTrue(SawtoothMetric.measure(path, 2).flips() <= originalFlips,
                    "进入重建的候选须已通过整路接缝质量判据");
            return rebuild(shortPeriod, path);
        }, candidate -> true);
        assertTrue(SawtoothMetric.measureStations(improved.roadSegmentList(), 2).flips() <= originalFlips);
    }

    @Test
    void rejectedCandidatesKeepTheAlreadyValidatedRoadAndShareOneLimit() {
        var original = road(false);
        var attempts = new AtomicInteger();
        var paths = new java.util.HashSet<List<BlockPos>>();
        var result = RoadRouteQualityImprover.improve(original, path -> {
            assertTrue(paths.add(path), "同一候选不能重复花验收额度");
            return rebuild(original, path);
        }, candidate -> { attempts.incrementAndGet(); return false; });
        assertSame(original, result);
        assertEquals(3, attempts.get());
    }

    @Test
    void failedRebuildSkipsValidationAndKeepsTheNextShortcutAvailable() {
        var original = road(false);
        var attempts = new AtomicInteger();
        var validations = new AtomicInteger();
        var result = RoadRouteQualityImprover.improve(original,
                path -> attempts.incrementAndGet() == 1 ? null : rebuild(original, path),
                candidate -> validations.incrementAndGet() == 1);
        assertNotSame(original, result);
        assertEquals(2, attempts.get());
        assertEquals(1, validations.get());
    }

    @Test
    void aLaterValidatedCandidateCanFollowARejectedOne() {
        var original = road(false);
        var attempts = new AtomicInteger();
        var result = RoadRouteQualityImprover.improve(original, path -> rebuild(original, path),
                candidate -> attempts.incrementAndGet() == 2);
        assertNotSame(original, result);
        assertEquals(2, attempts.get());
    }

    @Test
    void evaluationErrorsKeepTheFeasibleRoadAndCancellationPropagates() {
        var original = road(false);
        assertSame(original, RoadRouteQualityImprover.improve(original,
                path -> { throw new IllegalStateException("missing snapshot"); }, candidate -> true));
        assertThrows(CancellationException.class, () -> RoadRouteQualityImprover.improve(original,
                path -> { throw new CancellationException("world changed"); }, candidate -> true));
    }

    @Test
    void longBendCanBypassAHighPointAndKeepAFlatApproach() {
        var points = java.util.stream.IntStream.range(0, 121).mapToObj(i -> {
            int x = Math.min(i, 30) + Math.max(0, Math.min(30, i - 45)) + Math.max(0, i - 90);
            int z = Math.min(15, Math.max(0, Math.min(i - 30, 90 - i)));
            return new BlockPos(x, i < 44 ? 64 : i < 54 ? 65 : i < 65 ? 66 : 65, z);
        }).toList();
        var original = rebuild(road(false), points);
        var improved = RoadRouteQualityImprover.improve(original, shortcut -> true,
                candidate -> rebuild(original, candidate), candidate -> true);
        assertNotSame(original, improved);
        assertEquals(65, improved.targetY().stream().mapToInt(Integer::intValue).max().orElseThrow());
        assertEquals(64, improved.targetY().getFirst());
        assertEquals(65, improved.targetY().getLast());
        assertSame(original, RoadRouteQualityImprover.improve(original, ignored -> false,
                ignored -> fail("地形超出施工范围时保留原路"), ignored -> true));
    }

    @Test
    void shorteningCannotMoveTwoClimbsInsideOneGradeWindow() {
        var original = road(false);
        var flat = java.util.stream.IntStream.range(0, 17)
                .mapToObj(i -> new BlockPos(i, 64, new int[]{0, 1, 0, -1}[i % 4])).toList();
        var bend = rebuild(original, flat);
        assertNotSame(bend, RoadRouteQualityImprover.improve(bend, path -> rebuild(bend, path), ignored -> true));
        // 第3站和第12站各升一格。直接拉直第3至13站会把第二次升高提前到第8站。
        var climbing = rebuild(original, flat.stream().map(pos -> pos.atY(
                pos.getX() < 3 ? 64 : pos.getX() < 12 ? 65 : 66)).toList());
        assertSame(climbing, RoadRouteQualityImprover.improve(climbing,
                path -> fail("缩短坡长后接缝超限，不能用于重建"), ignored -> true));
    }

    @Test
    void climbingSwitchbacksKeepTheirRequiredLength() {
        var original = road(true);
        assertSame(original, RoadRouteQualityImprover.improve(original,
                path -> fail("持续高差不能从短平面质量入口剪掉坡长"), candidate -> true));
    }

    @Test
    void specialSpansAndTheirApproachesKeepTheirOriginalGeometry() {
        var original = road(false);
        for (var type : SpanType.values()) {
            var span = new RoadSpan(original.roadSegmentList().getFirst().middlePos(),
                    original.roadSegmentList().getLast().middlePos(), type);
            var marked = copy(original, original.roadSegmentList(), List.of(span), original.targetY());
            assertSame(marked, RoadRouteQualityImprover.improve(marked,
                    path -> fail("特殊工段必须保留定稿几何 " + type), candidate -> true));
        }
    }

    @Test
    void existingWholeBlockAndOpenSidePermissionsAreAnchors() {
        var original = road(false);
        for (boolean whole : new boolean[]{false, true}) {
            var stations = original.roadSegmentList().stream().map(station -> new RoadSegmentPlacement(
                    station.middlePos(), station.positions(), whole, whole ? 0 : 1)).toList();
            var marked = copy(original, stations, List.of(), original.targetY());
            assertSame(marked, RoadRouteQualityImprover.improve(marked,
                    path -> fail("已有整格或开敞断面不能被质量入口重建"), candidate -> true));
        }
    }

    @Test
    void missingProfileAndUnresolvedSpansKeepTheOldRoad() {
        var original = road(false);
        var missing = copy(original, original.roadSegmentList(), List.of(), List.of());
        assertSame(missing, RoadRouteQualityImprover.improve(missing, path -> fail(), candidate -> true));
        var unknown = copy(original, original.roadSegmentList(), List.of(new RoadSpan(
                new BlockPos(-500, 60, 0), new BlockPos(-400, 60, 0), SpanType.PROTECTED_GAP)), original.targetY());
        assertSame(unknown, RoadRouteQualityImprover.improve(unknown, path -> fail(), candidate -> true));
    }

    @Test
    void alreadyStraightRoadDoesNotRebuild() {
        var original = road(false);
        var points = java.util.stream.IntStream.range(0, 49).mapToObj(index -> new BlockPos(index, 64, 0)).toList();
        var straight = rebuild(original, points);
        assertSame(straight, RoadRouteQualityImprover.improve(straight, path -> fail(), candidate -> true));
    }

    @Test
    void anAmbiguousLegacySpanKeepsItsGeometryWithoutDiscardingTheRoad() {
        var original = road(false);
        var stations = new ArrayList<>(original.roadSegmentList());
        var repeated = stations.get(19).middlePos();
        var copied = new BlockPos(repeated.getX(), repeated.getY(), repeated.getZ());
        stations.set(20, new RoadSegmentPlacement(copied, List.of(copied)));
        var endpoint = new BlockPos(repeated.getX(), repeated.getY(), repeated.getZ());
        var marked = copy(original, stations, List.of(new RoadSpan(endpoint,
                stations.getLast().middlePos(), SpanType.TUNNEL)), original.targetY());
        assertSame(marked, RoadRouteQualityImprover.improve(marked,
                path -> fail("旧跨度无法唯一定位时保留原几何"), candidate -> true));
    }

    private static RoadData road(boolean climbing) {
        var points = new ArrayList<BlockPos>();
        int[] offsets = {0, 1, 1, 0, -1, -1};
        for (int index = 0; index < 49; index++) {
            points.add(new BlockPos(index, climbing ? 64 + index / 2 : 64, offsets[index % offsets.length]));
        }
        return new RoadData(3, 0, List.of(Blocks.COBBLESTONE.defaultBlockState()),
                List.of(Blocks.COBBLESTONE_SLAB.defaultBlockState()), PathPostProcessor.rasterizeStations(points, 3),
                List.of(), points.stream().map(BlockPos::getY).toList(), 11, 12);
    }

    private static RoadData rebuild(RoadData original, List<BlockPos> path) {
        return original.withRebuiltProfile(PathPostProcessor.rasterizeStations(path, original.width()),
                path.stream().map(BlockPos::getY).toList());
    }

    private static RoadData copy(RoadData original, List<RoadSegmentPlacement> stations,
                                 List<RoadSpan> spans, List<Integer> heights) {
        return new RoadData(original.width(), original.roadType(), original.materials(), original.slabMaterials(),
                stations, spans, heights, original.ownerA2dKey(), original.ownerB2dKey());
    }
}
