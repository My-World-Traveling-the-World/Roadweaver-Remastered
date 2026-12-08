/* 文件职责：检验施工连续性入口保留已经可施工的高山整格纵断面。 */
package net.shiroha233.roadweaver.pathfinding.sampling;

import java.util.ArrayList;
import java.util.List;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;

public final class FinalGradePreservationGameTest implements FabricGameTest {
    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void unchangedInvalidFootprintCannotPassHeightRepair(GameTestHelper helper) {
        var origin = helper.absolutePos(BlockPos.ZERO).offset(-4096, 100, 4096);
        var cache = new TerrainSamplingCache();
        var sampler = cache.getAccurateSampler(helper.getLevel());
        var segments = new ArrayList<RoadSegmentPlacement>();
        var heights = new ArrayList<Integer>();
        for (int chunkX = (origin.getX() - 16) >> 4; chunkX <= (origin.getX() + 32) >> 4; chunkX++) {
            for (int chunkZ = (origin.getZ() - 16) >> 4; chunkZ <= (origin.getZ() + 16) >> 4; chunkZ++) {
                var samples = new int[256];
                java.util.Arrays.fill(samples, origin.getY());
                sampler.putCached(ChunkPos.asLong(chunkX, chunkZ),
                        new AccurateHeightChunk(chunkX, chunkZ, samples, samples, samples));
            }
        }
        for (int i = 0; i < 8; i++) {
            var center = origin.offset(i, 0, 0);
            segments.add(new RoadSegmentPlacement(center, List.of()));
            heights.add(center.getY());
        }
        var road = new RoadData(1, 0, List.of(Blocks.STONE.defaultBlockState()), List.of(),
                segments, List.of(), heights, 4, 5);
        helper.assertTrue(!RoadDataValidator.validateFinalRoad(road).valid(), "夹具须包含无效铺面");
        var result = RoadPathCalculator.repairFinalHeightConflict(road, helper.getLevel(), cache,
                new StructureConnection(segments.getFirst().middlePos(), segments.getLast().middlePos()));
        helper.assertTrue(result == null || RoadDataValidator.validateFinalRoad(result).valid(),
                "高程未改变时不可重新交回缺铺面的原路");
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE)
    public void incompleteHeightProfileCannotBeReturnedAsRepaired(GameTestHelper helper) {
        var origin = helper.absolutePos(BlockPos.ZERO);
        var segments = new ArrayList<RoadSegmentPlacement>();
        for (int i = 0; i < 8; i++) {
            var center = origin.offset(i, 0, 0);
            segments.add(new RoadSegmentPlacement(center, List.of(center)));
        }
        var road = new RoadData(1, 0, List.of(Blocks.STONE.defaultBlockState()), List.of(),
                segments, List.of(), List.of(), 2, 3);
        var repaired = RoadPathCalculator.repairFinalHeightConflict(road, helper.getLevel(),
                new TerrainSamplingCache(), new StructureConnection(segments.getFirst().middlePos(),
                        segments.getLast().middlePos()));
        helper.assertTrue(repaired == null, "缺失目标高度的原路不能作为成功修复结果返回");
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void buildableFillKeepsTheApprovedSteepTunnelProfile(GameTestHelper helper) {
        var level = helper.getLevel();
        var origin = helper.absolutePos(BlockPos.ZERO).offset(-3072, 0, 3072);
        var cache = new TerrainSamplingCache();
        var accurate = cache.getAccurateSampler(level);
        // 通用修坡读取整块高度图，两种采样入口必须看到同一份坡地夹具。
        for (int chunkX = (origin.getX() - 16) >> 4; chunkX <= (origin.getX() + 95) >> 4; chunkX++) {
            for (int chunkZ = (origin.getZ() - 16) >> 4; chunkZ <= (origin.getZ() + 16) >> 4; chunkZ++) {
                int[] samples = new int[256];
                for (int local = 0; local < samples.length; local++) {
                    int index = (chunkX << 4) + (local & 15) - origin.getX();
                    int y = 100 + Math.max(0, Math.min(47, index - 32));
                    samples[local] = index >= 10 && index <= 13 ? y - 3 : y;
                }
                accurate.putCached(ChunkPos.asLong(chunkX, chunkZ),
                        new AccurateHeightChunk(chunkX, chunkZ, samples, samples, samples));
            }
        }
        var segments = new ArrayList<RoadSegmentPlacement>();
        var heights = new ArrayList<Integer>();
        for (int i = 0; i < 80; i++) {
            int y = 100 + Math.max(0, i - 32);
            var center = new BlockPos(origin.getX() + i, y, origin.getZ());
            var footprint = new ArrayList<BlockPos>();
            for (int across = -2; across <= 2; across++) {
                var column = center.offset(0, 0, across);
                footprint.add(column);
                int ground = i >= 10 && i <= 13 ? y - 3 : y;
                accurate.putColumnCached(AccurateHeightSample.key(column.getX(), column.getZ()),
                        new AccurateHeightSample(ground, ground, ground));
            }
            segments.add(new RoadSegmentPlacement(center, footprint, i >= 32));
            heights.add(y);
        }
        var road = new RoadData(5, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()), segments,
                List.of(new RoadSpan(segments.get(40).middlePos(), segments.getLast().middlePos(), SpanType.TUNNEL)),
                heights, 0, 1);
        helper.assertTrue(RoadDataValidator.validateFinalRoad(road).valid(), "夹具必须先通过道路数据终验");
        helper.assertTrue(RoadPathCalculator.hasBuildableConstructionHeight(road, level, cache),
                "三格普通填方和整格坡必须满足施工硬限");
        var repaired = RoadPathCalculator.repairFinalHeightConflict(road, level, cache,
                new StructureConnection(segments.getFirst().middlePos(), segments.getLast().middlePos()));
        helper.assertTrue(repaired == road, "可施工的定稿整格坡被全路普通半格修复改坏");
        helper.succeed();
    }
}
