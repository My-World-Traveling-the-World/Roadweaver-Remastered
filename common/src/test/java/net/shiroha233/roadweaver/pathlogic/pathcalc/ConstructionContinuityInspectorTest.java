package net.shiroha233.roadweaver.pathlogic.pathcalc;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightBackend;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightChunk;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ConstructionContinuityInspectorTest {
    @Test
    void jointRepairKeepsDeepCutsAndConnectsBothShouldersToFixedEnds() {
        var profile = java.util.stream.IntStream.range(0, 41)
                .mapToObj(x -> new BlockPos(x, 80, 0)).toList();
        var terrain = new int[41];
        var caps = new int[41];
        java.util.Arrays.fill(terrain, 80);
        java.util.Arrays.fill(caps, 80);
        terrain[1] = 90; // 已可施工的十格路堑应保留原高。
        terrain[10] = 91;
        caps[30] = 79;
        var fixed = new boolean[41];
        fixed[20] = true;
        var scan = new RoadPathCalculator.ConstructionContinuity(true, caps, -1, 0, 6, 11, 10, 41, terrain);
        var result = ConstructionHeightRepairer.fitEarthwork(profile, scan, fixed);
        for (int station : List.of(0, 1, 20, 40)) assertEquals(profile.get(station), result.get(station));
        assertEquals(81, result.get(10).getY());
        assertEquals(79, result.get(30).getY());
        for (int i = 7; i < result.size(); i++) {
            assertTrue(Math.abs(result.get(i).getY() - result.get(i - 7).getY()) <= 1);
        }
    }

    @Test
    void reportsCenterFillAndKeepsItsTerrainSample() throws Exception {
        BlockPos center = new BlockPos(12, 74, -8);
        RoadData road = new RoadData(1, 0, List.of(), List.of(),
                List.of(new RoadSegmentPlacement(center, List.of(center))), List.of(), List.of(74),
                RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
        var continuity = RoadPathCalculator.inspectConstructionContinuity(
                road, emptyLevel(), cacheWith(column -> 64), false);

        assertTrue(continuity.requiresRepair());
        assertFalse(continuity.unsafeSideFill());
        assertEquals(10, continuity.maxFillDepth());
        assertEquals(0, continuity.maxCutDepth());
        assertEquals(0, continuity.conflictSegment());
        assertEquals(1, continuity.sampledColumns());
        assertEquals(64, continuity.minimumTerrainBySegment()[0]);
    }

    @Test
    void detectsDeepShoulderBeforeConstructionEvenWhenTheCenterIsFlat() throws Exception {
        var center = new BlockPos(0, 70, 0);
        var segment = new RoadSegmentPlacement(center, List.of(center.north(), center, center.south()));
        var road = new RoadData(3, 0, List.of(), List.of(), List.of(segment), List.of(), List.of(70),
                RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
        for (int depth : List.of(10, 11)) {
            var scan = RoadPathCalculator.inspectConstructionContinuity(road, emptyLevel(),
                    cacheWith(column -> column.getZ() == 1 ? 70 + depth : 70), false);
            assertEquals(depth, scan.maxCutDepth());
            assertEquals(depth == 10, RoadPathCalculator.isBuildableContinuity(scan));
        }
    }

    private static TerrainSamplingCache cacheWith(java.util.function.ToIntFunction<BlockPos> height) throws Exception {
        TerrainSamplingCache cache = new TerrainSamplingCache();
        Field samplerField = TerrainSamplingCache.class.getDeclaredField("accurateSampler");
        samplerField.setAccessible(true);
        samplerField.set(cache, sampler(height));
        return cache;
    }

    private static AccurateHeightSampler sampler(java.util.function.ToIntFunction<BlockPos> height) throws Exception {
        var backend = new AccurateHeightBackend() {
            @Override
            public Map<Long, AccurateHeightChunk> sampleChunks(Collection<Long> keys) {
                throw new AssertionError("连续性检查应按实际列采样");
            }

            @Override
            public Map<Long, AccurateHeightSample> samplePositions(Collection<BlockPos> positions) {
                Map<Long, AccurateHeightSample> result = new HashMap<>();
                for (BlockPos position : positions) {
                    int y = height.applyAsInt(position);
                    result.put(AccurateHeightSample.key(position.getX(), position.getZ()),
                            new AccurateHeightSample(y, y, y));
                }
                return result;
            }

            @Override
            public String backendName() {
                return "continuity-inspector-test";
            }
        };
        var constructor = AccurateHeightSampler.class.getDeclaredConstructor(
                ServerLevel.class, AccurateHeightBackend.class);
        constructor.setAccessible(true);
        return constructor.newInstance(null, backend);
    }

    private static ServerLevel emptyLevel() throws Exception {
        Field unsafeField = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        return (ServerLevel) ((sun.misc.Unsafe) unsafeField.get(null)).allocateInstance(ServerLevel.class);
    }
}
