/* 文件职责：用正式区块回放区分道路未铺成与受保护的计划缺口。 */
package net.shiroha233.roadweaver.pathlogic.construction;

import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.PathFeature;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.persistence.RoadConstructionLedger;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class RoadConstructionRefusalGameTest implements FabricGameTest {
    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void newSurfaceWaterSettlesAsUnbuilt(GameTestHelper helper) {
        var level = helper.getLevel();
        var chunk = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(-544, 0, 544));
        level.getChunk(chunk.x, chunk.z);
        var start = new BlockPos(chunk.getMinBlockX() + 4, level.getMinBuildHeight() + 12, chunk.getMinBlockZ() + 8);
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int i = 0; i < 7; i++) {
            var center = start.east(i);
            level.setBlock(center.below(2), Blocks.STONE.defaultBlockState(), 2);
            level.setBlock(center.below(), Blocks.WATER.defaultBlockState(), 2);
            for (int dy = 0; dy < 6; dy++) level.setBlock(center.above(dy), Blocks.AIR.defaultBlockState(), 2);
            stations.add(new RoadSegmentPlacement(center, List.of(center)));
        }
        var road = new RoadData(1, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()), List.of(),
                stations, List.of(), Collections.nCopies(stations.size(), start.getY()), 1109, 1110);
        long fingerprint = RoadShardStorage.computeFingerprint(road);
        try {
            RoadShardStorage.addRoads(level, List.of(road));
            var placement = PathFeature.replayLoadedChunk(level, chunk, 41);
            var saved = RoadShardStorage.loadByFingerprint(level, fingerprint);
            helper.assertTrue(placement == PathFeature.LoadedPlacement.NO_PLACEMENT
                    && !RoadConstructionLedger.isComplete(level, chunk, fingerprint)
                    && RoadConstructionLedger.isSettled(level, chunk, fingerprint),
                    "现场新增水拒建必须保留未施工台账");
            helper.assertTrue(saved != null && !saved.hasProtectedGap(), "新增水不能改写定稿再以跳站冒充完工");
            helper.assertTrue(level.getBlockState(start.below()).is(Blocks.WATER), "拒建应保留现场水列");
        } finally { RoadShardStorage.deleteRoad(level, fingerprint); }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void unsupportedFillIsNotACompletedProtectedGap(GameTestHelper helper) {
        var level = helper.getLevel();
        var chunk = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(-512, 0, 512));
        int x = chunk.getMinBlockX() + 4;
        int z = chunk.getMinBlockZ() + 8;
        level.getChunk(chunk.x, chunk.z);
        int floor = level.getMinBuildHeight() + 8;
        var stations = new ArrayList<RoadSegmentPlacement>();
        // 平纵断面没有相邻高差。人为造出落块时缺乏支撑的地面，单独检验施工拒建。
        for (int i = 0; i < 7; i++) {
            var ground = new BlockPos(x + i, floor, z);
            level.setBlock(ground, Blocks.STONE.defaultBlockState(), 3);
            for (int y = floor + 1; y <= floor + 34; y++) {
                level.setBlock(new BlockPos(x + i, y, z), Blocks.AIR.defaultBlockState(), 3);
            }
            var center = ground.above(31);
            if (RoadConstructionSafety.terrainHeight(level, x + i, z) != floor + 1) {
                helper.fail("目标道路下方必须需要填实 30 格");
            }
            stations.add(new RoadSegmentPlacement(center, List.of(center)));
        }
        var road = new RoadData(1, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()), List.of(),
                stations, List.of(), Collections.nCopies(stations.size(), floor + 31), 1107L, 1108L);
        long fingerprint = RoadShardStorage.computeFingerprint(road);
        try {
            RoadShardStorage.addRoads(level, List.of(road));
            if (RoadShardStorage.loadByFingerprint(level, fingerprint) == null) helper.fail("夹具道路必须已写入存档");
            var placement = PathFeature.replayLoadedChunk(level, chunk, 41);
            var saved = RoadShardStorage.loadByFingerprint(level, fingerprint);
            if (saved == null || !saved.spans().isEmpty()) helper.fail("填方拒建不能写成保护缺口");
            if (placement != PathFeature.LoadedPlacement.NO_PLACEMENT
                    || RoadConstructionLedger.isComplete(level, chunk, fingerprint)
                    || !RoadConstructionLedger.isSettled(level, chunk, fingerprint)) {
                helper.fail("超限地形必须以拒建结案，不能记成落块成功或无限重试");
            }
        } finally {
            RoadShardStorage.deleteRoad(level, fingerprint);
        }
        helper.succeed();
    }
}
