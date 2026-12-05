/* 文件职责：用加载区块的真实岩浆验证定稿绕行。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.List;
import java.util.stream.IntStream;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathlogic.construction.RoadFluidClearance;
import net.shiroha233.roadweaver.pathlogic.tunnel.RoadTunnelBuilder;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadWaterValidator;
import net.shiroha233.roadweaver.postprocess.PathPostProcessor;

public final class LoadedFluidRoadRepairGameTest implements FabricGameTest {
    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void detourMovesPortalWithoutChangingRoadGrade(GameTestHelper helper) {
        var level = helper.getLevel();
        var chunk = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(1104, 0, -1104));
        for (int i = 0; i < 3; i++) level.getChunk(chunk.x + i, chunk.z);
        int y = level.getMinBuildHeight() + 20;
        var start = new BlockPos(chunk.getMinBlockX() + 1, y, chunk.getMinBlockZ() + 7);
        var centers = IntStream.range(0, 40).mapToObj(start::east).toList();
        var sections = PathPostProcessor.rasterizeStations(centers, 3);
        var tunnel = new RoadSpan(centers.get(20), centers.get(32), SpanType.TUNNEL);
        var road = new RoadData(3, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()), List.of(), sections,
                List.of(tunnel), centers.stream().map(BlockPos::getY).toList(), 1921L, 1922L);
        var lava = tunnel.start().above(RoadTunnelBuilder.clearHeight() + 2);
        level.setBlock(lava, Blocks.LAVA.defaultBlockState(), 2);
        try {
            var cache = new TerrainSamplingCache();
            var failure = FinalRoadWaterValidator.validate(level, road, cache, null);
            // 岩浆高于一般净空，只有洞口明挖截面会看见它。
            if (!RoadFluidClearance.REFUSAL.equals(failure.reason()) || !lava.equals(failure.collision().position())) {
                helper.fail("原洞口必须先证实撞岩浆 " + failure);
            }
            var detour = LoadedFluidRoadRepair.tryRepair(road, failure, 4,
                    candidate -> FinalRoadWaterValidator.validate(level, candidate, cache, null), candidate -> true);
            if (detour == road || detour.spans().size() != 1 || detour.spans().getFirst().start().equals(tunnel.start())) {
                helper.fail("岩浆仍占洞口，没有选出真实旁路");
            }
            if (!detour.targetY().equals(road.targetY())
                    || detour.roadSegmentList().getFirst() != sections.getFirst()
                    || detour.roadSegmentList().getLast() != sections.getLast()) {
                helper.fail("横移改动了窗外接点或路面高度");
            }
            if (!level.getFluidState(lava).is(net.minecraft.tags.FluidTags.LAVA)
                    || !FinalRoadWaterValidator.validate(level, detour, cache, null).safe()) {
                helper.fail("旁路应保留岩浆并通过真实流体终验");
            }
        } finally {
            level.setBlock(lava, Blocks.AIR.defaultBlockState(), 2);
        }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void detourExtendsToSecondLoadedHazard(GameTestHelper helper) {
        verifyDetourAcrossLoadedHazards(helper, 1280, 20, 44);
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void detourComposesSeparateLoadedHazardWindows(GameTestHelper helper) {
        verifyDetourAcrossLoadedHazards(helper, 1488, 20, 44, 88);
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void regradedDetourCannotPublishIntoNewlyIntersectedLava(GameTestHelper helper) {
        var level = helper.getLevel();
        var chunk = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(1664, 0, -1664));
        for (int i = 0; i < 4; i++) {
            for (int z = -1; z <= 1; z++) level.getChunk(chunk.x + i, chunk.z + z);
        }
        int y = level.getMinBuildHeight() + 25;
        var start = new BlockPos(chunk.getMinBlockX() + 1, y, chunk.getMinBlockZ() + 7);
        var centers = IntStream.range(0, 52).mapToObj(start::east).toList();
        var road = new RoadData(3, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()), List.of(),
                PathPostProcessor.rasterizeStations(centers, 3), List.of(),
                centers.stream().map(BlockPos::getY).toList(), 1941L, 1942L);
        var hit = centers.get(24);
        var hazards = List.of(hit, hit.south(4).below(3), hit.north(4).below(3),
                hit.south(8).below(3), hit.north(8).below(3));
        for (var hazard : hazards) level.setBlock(hazard, Blocks.LAVA.defaultBlockState(), 2);
        try {
            var cache = new TerrainSamplingCache();
            FinalRoadWaterValidator.WaterValidation verify = candidate ->
                    FinalRoadWaterValidator.validate(level, candidate, cache, null);
            var failure = verify.validate(road);
            if (!RoadFluidClearance.REFUSAL.equals(failure.reason())) helper.fail("原线必须触及岩浆");
            var refits = new java.util.concurrent.atomic.AtomicInteger();
            var detour = LoadedFluidRoadRepair.tryRepair(road, failure, 4, verify, candidate -> {
                refits.incrementAndGet();
                // 模拟降坡三格后撞到原路基以下的流体。局部仍按两站一格接回原高程。
                var profile = IntStream.range(0, 52).map(i -> y - Math.max(0, 3 - Math.abs(i - 24) / 2)).boxed().toList();
                return new RoadData(candidate.width(), candidate.roadType(), candidate.materials(), candidate.slabMaterials(),
                        candidate.roadSegmentList(), candidate.spans(), profile, candidate.ownerA2dKey(), candidate.ownerB2dKey());
            }, candidate -> true);
            if (refits.get() == 0 || detour != road) helper.fail("旁路降低后仍需重新查净空流体");
        } finally {
            for (var hazard : hazards) level.setBlock(hazard, Blocks.AIR.defaultBlockState(), 2);
        }
        helper.succeed();
    }

    private static void verifyDetourAcrossLoadedHazards(GameTestHelper helper, int fixtureOffset, int... hazardStations) {
        var level = helper.getLevel();
        var chunk = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(fixtureOffset, 0, -fixtureOffset));
        int length = hazardStations[hazardStations.length - 1] + 20;
        for (int i = 0; i <= length / 16; i++) level.getChunk(chunk.x + i, chunk.z);
        int y = level.getMinBuildHeight() + 20;
        var start = new BlockPos(chunk.getMinBlockX() + 1, y, chunk.getMinBlockZ() + 7);
        var centers = IntStream.range(0, length).mapToObj(start::east).toList();
        var sections = PathPostProcessor.rasterizeStations(centers, 3);
        var road = new RoadData(3, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()), List.of(), sections,
                List.of(), centers.stream().map(BlockPos::getY).toList(), 1931L, 1932L);
        var hazards = IntStream.of(hazardStations).mapToObj(centers::get).toList();
        for (var hazard : hazards) level.setBlock(hazard, Blocks.LAVA.defaultBlockState(), 2);
        try {
            var cache = new TerrainSamplingCache();
            FinalRoadWaterValidator.WaterValidation verify = candidate ->
                    FinalRoadWaterValidator.validate(level, candidate, cache, null);
            var failure = verify.validate(road);
            if (!RoadFluidClearance.REFUSAL.equals(failure.reason())
                    || !hazards.getFirst().equals(failure.collision().position())) {
                helper.fail("必须先看到前段岩浆 " + failure);
            }
            var detour = LoadedFluidRoadRepair.tryRepair(road, failure, 4, verify, candidate -> true);
            if (detour == road || !verify.validate(detour).safe()
                    || !detour.targetY().equals(road.targetY())
                    || detour.roadSegmentList().getFirst() != sections.getFirst()
                    || detour.roadSegmentList().getLast() != sections.getLast()) {
                helper.fail("候选未绕过全部岩浆并接回原路");
            }
            if (hazards.stream().anyMatch(hazard -> !level.getBlockState(hazard).is(Blocks.LAVA))) {
                helper.fail("绕行不应改动既有流体");
            }
        } finally {
            for (var hazard : hazards) level.setBlock(hazard, Blocks.AIR.defaultBlockState(), 2);
        }
    }
}
