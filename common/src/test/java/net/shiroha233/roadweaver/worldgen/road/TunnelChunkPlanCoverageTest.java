package net.shiroha233.roadweaver.worldgen.road;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class TunnelChunkPlanCoverageTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void shellOnlyNeighborReceivesTheTunnelStations() {
        var road = tunnel(12, 4, 9, SpanType.TUNNEL, true);
        var plan = RoadChunkPlanCompiler.compile(new ChunkPos(1, 0), List.of(road), false, 4, 1);
        assertEquals(1, plan.slices().size());
        assertTrue(indices(plan).contains(4), "邻块只有洞壳，也必须收到中间站");
        assertTrue(road.roadSegmentList().get(4).positions().stream().allMatch(pos -> pos.getX() < 16));
    }

    @Test
    void negativeBoundaryUsesFloorDividedChunkOwnership() {
        var road = tunnel(-13, 4, 9, SpanType.TUNNEL, true);
        var plan = RoadChunkPlanCompiler.compile(new ChunkPos(-2, 0), List.of(road), false, 4, 1);
        assertEquals(1, plan.slices().size());
        assertTrue(indices(plan).contains(4));
    }

    @Test
    void northSouthBoundaryUsesTheSameCrossSection() {
        var original = tunnel(12, 4, 9, SpanType.TUNNEL, true);
        var stations = original.roadSegmentList().stream().map(station -> new RoadSegmentPlacement(
                transpose(station.middlePos()), station.positions().stream().map(TunnelChunkPlanCoverageTest::transpose).toList())).toList();
        var road = new RoadData(5, 0, List.of(), List.of(), stations,
                List.of(new RoadSpan(stations.getFirst().middlePos(), stations.getLast().middlePos(), SpanType.TUNNEL)),
                original.targetY(), 11, 12);
        assertFalse(RoadChunkPlanCompiler.compile(new ChunkPos(0, 1), List.of(road), false, 4, 1).slices().isEmpty());
    }

    @Test
    void explicitTunnelJunctionReceivesAShellOnlySlice() {
        var road = tunnel(12, 4, 9, SpanType.TUNNEL_JUNCTION, true);
        var plan = RoadChunkPlanCompiler.compile(new ChunkPos(1, 0), List.of(road), false, 4, 1);
        assertEquals(1, plan.slices().size());
        assertTrue(plan.slices().getFirst().isTunnelJunction(4));
        assertTrue(indices(plan).contains(4));
    }

    @Test
    void legacyTunnelWithoutAProfileStillHasHorizontalCoverage() {
        var road = tunnel(12, 4, 9, SpanType.TUNNEL, false);
        assertFalse(RoadChunkPlanCompiler.compile(new ChunkPos(1, 0), List.of(road), false, 4, 1).slices().isEmpty());
    }

    @Test
    void geometryCacheRetainsTheSameShellOnlyStations() {
        var road = tunnel(12, 4, 300, SpanType.TUNNEL, true);
        var chunk = new ChunkPos(1, 8);
        var cache = new RoadChunkIntersection.GeometryCache();
        assertNotNull(cache.near(road.roadSegmentList(), chunk, 10));
        var direct = RoadChunkPlanCompiler.compile(chunk, List.of(road), false, 4, 1);
        var cached = RoadChunkPlanCompiler.compile(chunk, List.of(road), false, 4, 1, cache);
        assertFalse(direct.slices().isEmpty());
        assertEquals(indices(direct), indices(cached));
    }

    @Test
    void ordinaryRoadDoesNotAcquireTunnelShellCoverage() {
        var tunnel = tunnel(12, 4, 9, SpanType.TUNNEL, true);
        var road = new RoadData(5, 0, List.of(), List.of(), tunnel.roadSegmentList(), List.of(), tunnel.targetY(), 11, 12);
        assertTrue(RoadChunkPlanCompiler.compile(new ChunkPos(1, 0), List.of(road), false, 4, 1).slices().isEmpty());
        assertTrue(RoadChunkPlanCompiler.compile(new ChunkPos(2, 0), List.of(tunnel), false, 4, 1).slices().isEmpty());
    }

    @Test
    void protectedGapDoesNotCreateNeighborExcavation() {
        var tunnel = tunnel(12, 4, 9, SpanType.TUNNEL, true);
        var spans = new ArrayList<>(tunnel.spans());
        spans.add(new RoadSpan(tunnel.roadSegmentList().getFirst().middlePos(),
                tunnel.roadSegmentList().getLast().middlePos(), SpanType.PROTECTED_GAP));
        var road = new RoadData(5, 0, List.of(), List.of(), tunnel.roadSegmentList(), spans, tunnel.targetY(), 11, 12);
        assertTrue(RoadChunkPlanCompiler.compile(new ChunkPos(1, 0), List.of(road), false, 4, 1).slices().isEmpty());
    }

    private static List<Integer> indices(RoadChunkPlan plan) {
        return plan.slices().stream().flatMap(slice -> IntStream.range(0, slice.segmentCount())
                .map(slice::segmentIndexAt).boxed()).toList();
    }

    private static BlockPos transpose(BlockPos position) {
        return new BlockPos(position.getZ(), position.getY(), position.getX());
    }

    private static RoadData tunnel(int x, int firstZ, int count, SpanType type, boolean profile) {
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int i = 0; i < count; i++) {
            var center = new BlockPos(x, 64, firstZ + i);
            var positions = IntStream.rangeClosed(-2, 2).mapToObj(offset -> center.offset(offset, 0, 0)).toList();
            stations.add(new RoadSegmentPlacement(center, positions));
        }
        return new RoadData(5, 0, List.of(), List.of(), stations,
                List.of(new RoadSpan(stations.getFirst().middlePos(), stations.getLast().middlePos(), type)),
                profile ? java.util.Collections.nCopies(count, 64) : List.of(), 11, 12);
    }
}
