/* 文件职责：用正式区块回放区分道路未铺成与受保护的计划缺口。 */
package net.shiroha233.roadweaver.pathlogic.construction;

import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.tags.BlockTags;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.PathFeature;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.decoration.system.DecorationPlanner;
import net.shiroha233.roadweaver.gametest.RoadWalkability;
import net.shiroha233.roadweaver.persistence.RoadConstructionLedger;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.postprocess.PathPostProcessor;
import net.shiroha233.roadweaver.worldgen.road.RoadWorldgenPlanCache;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.stream.IntStream;

public final class RoadConstructionRefusalGameTest implements FabricGameTest {
    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void ownSignsAndLampsSurviveRepeatedRoadConstruction(GameTestHelper helper) {
        var level = helper.getLevel();
        var chunk = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(-60000, 0, 60000));
        var start = new BlockPos(chunk.getMinBlockX() + 3, level.getSeaLevel() + 90, chunk.getMinBlockZ() + 8);
        var min = start.offset(-8, -2, -9);
        var max = start.offset(87, 11, 9);
        for (var pos : BlockPos.betweenClosed(min, max)) {
            level.getChunk(pos.getX() >> 4, pos.getZ() >> 4);
            level.setBlock(pos, (pos.getY() < start.getY() ? Blocks.STONE : Blocks.AIR).defaultBlockState(), 2);
        }
        var centers = IntStream.range(0, 80).mapToObj(i -> start.east(i).below(8)).toList();
        var road = new RoadData(5, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()), PathPostProcessor.rasterizeStations(centers, 5),
                List.of(), Collections.nCopies(centers.size(), start.getY()), 28501, 28502);
        long fingerprint = RoadShardStorage.computeFingerprint(road);
        var appearance = ConfigService.get().roadAppearance();
        boolean previousSigns = appearance.roadSignsEnabled();
        int previousInterval = appearance.lampInterval();
        appearance.setRoadSignsEnabled(true);
        appearance.setLampInterval(32);
        try {
            var chunks = RoadShardStorage.addRoads(level, List.of(road));
            var firstSigns = new LinkedHashSet<BlockPos>();
            var firstLamps = new LinkedHashSet<BlockPos>();
            for (int round = 0; round < 3; round++) {
                if (round > 0) {
                    var ids = new LinkedHashMap<Long, Set<Long>>();
                    for (long key : chunks) ids.put(key, Set.of(fingerprint));
                    helper.assertTrue(RoadConstructionLedger.revokeForReplacement(level, ids, new LinkedHashSet<>()),
                            "重复补建前必须实际撤销施工结论");
                    RoadWorldgenPlanCache.invalidate(level, ids.keySet());
                    // 模拟停服后进程内去重丢失，验证现有实块仍能阻止重复选灯座。
                    DecorationPlanner.clearPlacedLamps();
                }
                for (long key : chunks.stream().sorted().toList()) {
                    var part = new ChunkPos(key);
                    PathFeature.replayLoadedChunk(level, part, 41);
                    helper.assertTrue(RoadConstructionLedger.isComplete(level, part, fingerprint), "装饰不得阻挡道路补建 " + part);
                }
                var stored = RoadShardStorage.loadByFingerprint(level, fingerprint);
                helper.assertTrue(stored != null && !stored.hasProtectedGap(), "自己的路牌路灯不得制造保护缺口 round=" + round);
                var signs = new LinkedHashSet<BlockPos>();
                var lamps = new LinkedHashSet<BlockPos>();
                for (var pos : BlockPos.betweenClosed(min, max)) {
                    var state = level.getBlockState(pos);
                    if (state.is(BlockTags.ALL_HANGING_SIGNS)) signs.add(pos.immutable());
                    if (state.is(Blocks.REDSTONE_LAMP)) lamps.add(pos.immutable());
                }
                helper.assertTrue(signs.size() == 2 && !lamps.isEmpty(), "必须实际放出两处路牌和路灯才能验补建 signs=" + signs + " lamps=" + lamps);
                if (round == 0) {
                    firstSigns.addAll(signs);
                    firstLamps.addAll(lamps);
                } else {
                    helper.assertTrue(firstSigns.equals(signs) && firstLamps.equals(lamps), "补建不得抬高路牌或增添重复灯柱");
                }
                var walk = RoadWalkability.walk(level, List.of(stored), start, start.east(79));
                helper.assertTrue(walk.reached(), "补建后完整路幅仍应支持半格连续通行 " + walk);
            }
        } finally {
            appearance.setRoadSignsEnabled(previousSigns);
            appearance.setLampInterval(previousInterval);
            RoadShardStorage.deleteRoad(level, fingerprint);
            DecorationPlanner.clearPlacedLamps();
        }
        helper.succeed();
    }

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
