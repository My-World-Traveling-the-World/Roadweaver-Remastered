/* 文件职责：用正式区块回放区分道路未铺成与受保护的计划缺口。 */
package net.shiroha233.roadweaver.pathlogic.construction;

import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.tags.BlockTags;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.decoration.types.DistanceSignDecoration;
import net.shiroha233.roadweaver.decoration.types.LamppostDecoration;
import net.shiroha233.roadweaver.worldgen.road.PathFeature;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.gametest.RoadWalkability;
import net.shiroha233.roadweaver.persistence.RoadConstructionLedger;
import net.shiroha233.roadweaver.gametest.RoadDiskReplay;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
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
    public void protectedCrossingColumnPersistsItsGapAndKeepsTheOtherColumns(GameTestHelper helper) {
        verifyProtectedStationGap(helper, false);
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void protectedTunnelStationPersistsItsGapAndBuildsTheSafeBore(GameTestHelper helper) {
        verifyProtectedStationGap(helper, true);
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void protectedGapCannotCompleteAnotherStationBlockedByLava(GameTestHelper helper) {
        verifyProtectedStationGap(helper, false, true);
    }

    private static void verifyProtectedStationGap(GameTestHelper helper, boolean tunnel) {
        verifyProtectedStationGap(helper, tunnel, false);
    }

    private static void verifyProtectedStationGap(GameTestHelper helper, boolean tunnel, boolean lava) {
        var level = helper.getLevel();
        var left = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(lava ? -60192 : tunnel ? -60128 : -60096, 0, 60416));
        var start = new BlockPos(left.getMaxBlockX() - 6, level.getSeaLevel() + 80, left.getMinBlockZ() + 8);
        for (int x = left.x - 1; x <= left.x + 2; x++) {
            for (int z = left.z - 1; z <= left.z + 1; z++) level.getChunk(x, z);
        }
        for (var pos : BlockPos.betweenClosed(start.offset(-4, -4, -6), start.offset(20, 15, 6))) {
            level.setBlock(pos, (pos.getY() < start.getY() || tunnel ? Blocks.STONE : Blocks.AIR).defaultBlockState(), 2);
        }
        var centers = IntStream.range(0, 16).mapToObj(start::east).toList();
        var stations = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p.north(), p, p.south()))).toList();
        var physical = new net.shiroha233.roadweaver.core.model.RoadSpan(centers.get(tunnel ? 0 : 2),
                centers.get(tunnel ? 15 : 13), tunnel ? net.shiroha233.roadweaver.core.model.SpanType.TUNNEL
                        : net.shiroha233.roadweaver.core.model.SpanType.ROAD_CROSSING);
        var road = new RoadData(3, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()), List.of(), stations,
                List.of(physical), Collections.nCopies(16, start.getY()), lava ? 30521 : tunnel ? 30511 : 30501,
                lava ? 30522 : tunnel ? 30512 : 30502);
        var blocked = centers.get(6).south();
        level.setBlock(blocked, Blocks.BEDROCK.defaultBlockState(), 2);
        var lavaBlock = centers.get(4).below();
        if (lava) level.setBlock(lavaBlock, Blocks.LAVA.defaultBlockState(), 2);
        long fingerprint = RoadShardStorage.computeFingerprint(road);
        boolean signs = ConfigService.get().roadAppearance().roadSignsEnabled();
        ConfigService.get().roadAppearance().setRoadSignsEnabled(false);
        try {
            var chunks = RoadShardStorage.addRoads(level, List.of(road));
            for (long key : chunks.stream().sorted().toList().reversed()) {
                var part = new ChunkPos(key);
                if (tunnel) {
                    for (var stored : RoadShardStorage.queryChunk(level, part)) {
                        if (RoadShardStorage.computeFingerprint(stored) == fingerprint) {
                            net.shiroha233.roadweaver.pathlogic.tunnel.TunnelStationRoles.prepare(level, stored, (x, z, roof) -> false);
                        }
                    }
                }
                PathFeature.replayLoadedChunk(level, part, 41);
            }
            var saved = RoadShardStorage.loadByFingerprint(level, fingerprint);
            helper.assertTrue(saved != null && saved.spans().contains(physical), "缺口不能删除原桥隧工段");
            var masks = ConstructionSpanMasks.of(saved, 0);
            for (int i = 0; i < centers.size(); i++) {
                helper.assertTrue(masks.protectedGapAt(i) == (i == 6 || lava && i == 4),
                        "保护和岩浆断口都须按真实施工站持久化 station=" + i);
                if (i == 6 || lava && i == 4) continue;
                for (var column : stations.get(i).positions()) {
                    helper.assertTrue(level.getBlockState(column.below()).is(Blocks.STONE_BRICKS),
                            "保护缺口两边的安全路幅必须继续落块 " + column);
                }
            }
            helper.assertTrue(level.getBlockState(blocked).is(Blocks.BEDROCK), "受保护方块必须原位保留");
            if (lava) helper.assertTrue(net.shiroha233.roadweaver.map.RoadMapGeometry.visiblePolylines(saved).size() == 2,
                    "地图须同时断开岩浆站和保护站，借道读取相同缺口掩码");
            if (!tunnel) {
                helper.assertTrue(level.getBlockState(centers.get(6).below()).is(Blocks.STONE_BRICKS)
                                && level.getBlockState(centers.get(6).north().below()).is(Blocks.STONE_BRICKS),
                        "短跨同站未受阻的列必须在返回拒建前铺完");
            }
            for (long key : chunks) {
                boolean remainsBlocked = lava && new ChunkPos(lavaBlock).toLong() == key;
                helper.assertTrue(RoadConstructionLedger.isComplete(level, new ChunkPos(key), fingerprint) != remainsBlocked,
                        "缺口落盘后仍按实际阻挡分别结案，岩浆拒建不能吞成完工");
                helper.assertTrue(RoadConstructionLedger.isSettled(level, new ChunkPos(key), fingerprint),
                        "保护缺口与岩浆拒建均需真实台账，避免无记录反复施工");
            }
            var reopened = RoadDiskReplay.reload(level, fingerprint);
            helper.assertTrue(reopened != null && reopened.equals(saved), "缺口必须经真实磁盘读回保持");
            for (long key : chunks) {
                var part = new ChunkPos(key);
                boolean remainsBlocked = lava && new ChunkPos(lavaBlock).toLong() == key;
                helper.assertTrue(RoadConstructionLedger.isComplete(level, part, fingerprint) != remainsBlocked,
                        "重读后保留完工与拒建的实际结案台账");
                PathFeature.replayLoadedChunk(level, part, 41);
            }
            helper.assertTrue(level.getBlockState(blocked).is(Blocks.BEDROCK), "重复施工不能碰已记账的保护缺口");
            if (lava) helper.assertTrue(level.getBlockState(lavaBlock).is(Blocks.LAVA), "岩浆拒建保留现场并保持未完工");
        } finally {
            ConfigService.get().roadAppearance().setRoadSignsEnabled(signs);
            RoadShardStorage.deleteRoad(level, fingerprint);
        }
        helper.succeed();
    }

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
        }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void crossingClearsOldRoadFurnitureButKeepsUnrelatedDetectors(GameTestHelper helper) {
        var level = helper.getLevel();
        var chunk = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(-60160, 0, 60160));
        var start = new BlockPos(chunk.getMinBlockX() + 3, level.getSeaLevel() + 90, chunk.getMinBlockZ() + 8);
        level.getChunk(chunk.x, chunk.z);
        for (var pos : BlockPos.betweenClosed(start.offset(-2, -2, -6), start.offset(11, 12, 6))) {
            level.setBlock(pos, (pos.getY() < start.getY() ? Blocks.STONE : Blocks.AIR).defaultBlockState(), 2);
        }
        // 复现 1056 第 827 站。旧路灯比新路高三格，探测器在新路面上方九格。
        var lamp = start.east(2).north().above(3);
        for (int i = 1; i <= 3; i++) level.setBlock(lamp.below(i), Blocks.STONE.defaultBlockState(), 2);
        var pillar = start.east(6).south();
        var sign = pillar.north().above(2);
        var direction = Direction.SOUTH.getNormal();
        new LamppostDecoration(lamp, direction, level).place();
        new DistanceSignDecoration(pillar, direction, level, true, "450").place();
        var playerDetector = start.east(4).north(4);
        level.setBlock(playerDetector, Blocks.DAYLIGHT_DETECTOR.defaultBlockState(), 2);
        helper.assertTrue(level.getBlockState(lamp.above(6)).is(Blocks.DAYLIGHT_DETECTOR)
                && level.getBlockState(sign).is(BlockTags.ALL_HANGING_SIGNS), "实际放置旧路灯和路牌");
        var centers = IntStream.range(0, 9).mapToObj(start::east).toList();
        var road = new RoadData(3, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()), PathPostProcessor.rasterizeStations(centers, 3),
                List.of(), Collections.nCopies(centers.size(), start.getY()), 28503, 28504);
        long fingerprint = RoadShardStorage.computeFingerprint(road);
        try {
            RoadShardStorage.addRoads(level, List.of(road));
            PathFeature.replayLoadedChunk(level, chunk, 41);
            var stored = RoadShardStorage.loadByFingerprint(level, fingerprint);
            helper.assertTrue(RoadConstructionLedger.isComplete(level, chunk, fingerprint)
                    && stored != null && !stored.hasProtectedGap(), "新路不得因旧路灯和路牌留下保护缺口");
            helper.assertTrue(level.getBlockState(lamp.above(6)).isAir() && level.getBlockState(sign).isAir()
                    && level.getBlockState(lamp.below(4)).is(Blocks.STONE_BRICKS)
                    && level.getBlockState(sign.below(3)).is(Blocks.STONE_BRICKS), "旧装饰须完整让路并铺出路面");
            helper.assertTrue(level.getBlockState(playerDetector).is(Blocks.DAYLIGHT_DETECTOR)
                    && RoadConstructionSafety.isProtectedPreparedBlock(level, playerDetector, road), "独立探测器仍受保护");
        } finally {
            RoadShardStorage.deleteRoad(level, fingerprint);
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
            helper.assertTrue(saved != null && saved.hasProtectedGap(), "现场新增水须以真实断口写入地图和借道视图");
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
            if (saved == null || !saved.hasProtectedGap()) helper.fail("超限填方须以真实断口写入道路");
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
