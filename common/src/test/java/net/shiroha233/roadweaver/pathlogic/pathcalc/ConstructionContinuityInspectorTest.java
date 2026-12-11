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
    void reportsCenterFillAndKeepsItsTerrainSample() throws Exception {
        BlockPos center = new BlockPos(12, 74, -8);
        RoadData road = new RoadData(1, 0, List.of(), List.of(),
                List.of(new RoadSegmentPlacement(center, List.of(center))), List.of(), List.of(74),
                RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
        var continuity = RoadPathCalculator.inspectConstructionContinuity(
                road, emptyLevel(), cacheWith(64), false);

        assertTrue(continuity.requiresRepair());
        assertFalse(continuity.unsafeSideFill());
        assertEquals(10, continuity.maxFillDepth());
        assertEquals(0, continuity.maxCutDepth());
        assertEquals(0, continuity.conflictSegment());
        assertEquals(1, continuity.sampledColumns());
        assertEquals(64, continuity.minimumTerrainBySegment()[0]);
    }

    private static TerrainSamplingCache cacheWith(int height) throws Exception {
        TerrainSamplingCache cache = new TerrainSamplingCache();
        Field samplerField = TerrainSamplingCache.class.getDeclaredField("accurateSampler");
        samplerField.setAccessible(true);
        samplerField.set(cache, sampler(height));
        return cache;
    }

    private static AccurateHeightSampler sampler(int height) throws Exception {
        var backend = new AccurateHeightBackend() {
            @Override
            public Map<Long, AccurateHeightChunk> sampleChunks(Collection<Long> keys) {
                throw new AssertionError("连续性检查应按实际列采样");
            }

            @Override
            public Map<Long, AccurateHeightSample> samplePositions(Collection<BlockPos> positions) {
                Map<Long, AccurateHeightSample> result = new HashMap<>();
                for (BlockPos position : positions) {
                    result.put(AccurateHeightSample.key(position.getX(), position.getZ()),
                            new AccurateHeightSample(height, height, height));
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
