/* 文件职责：验收连续升降的长弯桥在跨区块模板施工后仍按半格走通。 */
package net.shiroha233.roadweaver.gametest;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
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
import net.shiroha233.roadweaver.map.RoadMapGeometry;
import net.shiroha233.roadweaver.worldgen.road.PathFeature;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegment;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegmentPlannerNew;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.persistence.RoadConstructionLedger;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;

public final class BridgeGradeGameTest implements FabricGameTest {
    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void aWideProceduralPierIsCompletedByEachOwningChunk(GameTestHelper helper) {
        var level = helper.getLevel();
        var origin = helper.absolutePos(BlockPos.ZERO).offset(42000, 0, -42000);
        var firstChunk = new ChunkPos(origin);
        var secondChunk = new ChunkPos(firstChunk.x + 1, firstChunk.z);
        level.getChunk(firstChunk.x, firstChunk.z);
        level.getChunk(secondChunk.x, secondChunk.z);
        var middle = new BlockPos(firstChunk.getMaxBlockX(), level.getSeaLevel() + 80, firstChunk.getMinBlockZ() + 8);
        var station = new RoadSegmentPlacement(middle, List.of(middle));
        var road = new RoadData(1, 0, List.of(), List.of(), List.of(station), List.of(), List.of(middle.getY()), 93201, 93202);
        var config = new net.shiroha233.roadweaver.config.ModConfig();
        config.bridge().setPierWidth(2);
        config.bridge().setPierMaxHeight(3);
        var geometry = new BridgeSegment(new boolean[]{false}, List.of(station), new int[]{middle.getY()});
        for (var position : BlockPos.betweenClosed(middle.offset(-1, -5, -1), middle.offset(1, 5, 1)))
            level.setBlock(position, Blocks.AIR.defaultBlockState(), 2);
        for (var chunk : List.of(firstChunk, secondChunk)) {
            var context = net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegmentPlanner.newContext(
                    chunk, List.of(station), geometry, 1, i -> 0);
            helper.assertTrue(net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegmentPlanner.processSegment(level,
                    new net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegmentPlanner.SegmentRequest(
                            road, station, middle, middle.north(), middle.south(), middle.getY(), 0,
                            config, List.of(), 0, context, null)), "本区块程序桥施工应完成");
            if (chunk.equals(firstChunk)) helper.assertTrue(level.getBlockState(middle.offset(1, -2, 0)).isAir(),
                    "中心区块不得提前写入邻块桥墩");
        }
        for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++)
            helper.assertTrue(!level.getBlockState(middle.offset(x, -2, z)).isAir(), "两块分别施工后应补齐宽墩每一列");
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void protectedProceduralBridgePersistsItsGapAcrossChunksAndRestart(GameTestHelper helper) {
        var level = helper.getLevel();
        var origin = helper.absolutePos(BlockPos.ZERO).offset(36800, 0, -36800);
        var chunk = new ChunkPos(origin);
        var start = new BlockPos(chunk.getMinBlockX() + 3, level.getSeaLevel() + 90, chunk.getMinBlockZ() + 8);
        var centers = IntStream.rangeClosed(0, 112)
                .mapToObj(i -> start.offset(i, 0, Math.round(i * 0.4F))).toList();
        var stations = PathPostProcessor.rasterizeStations(centers, 5);
        int[] heights = java.util.Collections.nCopies(centers.size(), start.getY()).stream().mapToInt(Integer::intValue).toArray();
        boolean[] covered = new boolean[centers.size()];
        java.util.Arrays.fill(covered, true);
        var bridge = new BridgeSegment(covered, stations, heights);
        // 弯桥取整接缝需要完整程序桥板，实际入口会在此站跳过模板。
        int blockedStation = IntStream.range(24, 88).filter(i -> {
            var line = bridge.getLine(i);
            var owner = new ChunkPos(line.mapRoadPosition(centers.get(i)));
            return line.roadDeckJoins(stations.get(i).positions()).stream()
                    .anyMatch(column -> new ChunkPos(column).equals(owner));
        }).findFirst().orElseThrow(() -> new AssertionError("夹具须包含程序桥负责的弯桥接缝"));
        var span = new RoadSpan(centers.getFirst(), centers.getLast(), SpanType.BRIDGE);
        var road = new RoadData(5, 0, List.of(), List.of(), stations, List.of(span),
                java.util.Arrays.stream(heights).boxed().toList(), 2391, 2392);
        var line = bridge.getLine(blockedStation);
        var middle = centers.get(blockedStation);
        var obstacle = line.mapRoadPosition(middle).below();
        var blockedChunk = new ChunkPos(obstacle);
        long fingerprint = RoadShardStorage.computeFingerprint(road);
        try {
            var chunks = RoadShardStorage.addRoads(level, List.of(road));
            for (long key : chunks) {
                var part = new ChunkPos(key);
                level.getChunk(part.x, part.z);
            }
            level.setBlock(obstacle, Blocks.BEDROCK.defaultBlockState(), 2);
            PathFeature.replayLoadedChunk(level, blockedChunk, 41);
            var saved = RoadShardStorage.loadByFingerprint(level, fingerprint);
            helper.assertTrue(saved != null && ConstructionSpanMasks.of(saved, 0).protectedGapAt(blockedStation),
                    "程序桥受阻须把真实断口写入本道路");
            helper.assertTrue(saved.spans().contains(span), "缺口保留原桥梁工段");
            helper.assertTrue(RoadMapGeometry.visiblePolylines(saved).size() == 2, "地图须在程序桥缺口断开");
            for (long key : chunks.stream().sorted().toList().reversed()) {
                PathFeature.replayLoadedChunk(level, new ChunkPos(key), 41);
                helper.assertTrue(RoadConstructionLedger.isSettled(level, new ChunkPos(key), fingerprint),
                        "跨块施工须完成或以真实断口结案");
            }
            RoadShardStorage.flushAll(level);
            RoadConstructionLedger.flush(level);
            RoadShardStorage.closeConnection(level);
            RoadConstructionLedger.clearAll();
            var reopened = RoadShardStorage.loadByFingerprint(level, fingerprint);
            helper.assertTrue(saved.equals(reopened), "程序桥缺口须经磁盘重读保持");
            PathFeature.replayLoadedChunk(level, blockedChunk, 41);
            helper.assertTrue(level.getBlockState(obstacle).is(Blocks.BEDROCK), "重进补建保留实际保护方块");
            helper.assertTrue(RoadConstructionLedger.isSettled(level, blockedChunk, fingerprint), "重进后须保留拒建结案");
            var mapped = IntStream.range(0, stations.size()).mapToObj(i -> new RoadSegmentPlacement(
                    bridge.getLine(i).mapRoadPosition(centers.get(i)),
                    bridge.getLine(i).mapRoadPositions(stations.get(i).positions()))).toList();
            var physical = new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                    mapped, List.of(), road.targetY(), road.ownerA2dKey(), road.ownerB2dKey());
            helper.assertTrue(RoadWalkability.walk(level, List.of(physical),
                            mapped.get(5).middlePos(), mapped.get(12).middlePos()).reached()
                            && RoadWalkability.walk(level, List.of(physical),
                            mapped.get(100).middlePos(), mapped.get(107).middlePos()).reached(),
                    "跨块回填及重进之后，程序桥缺口两侧仍须按实际弯桥列通行");
        } finally {
            RoadShardStorage.deleteRoad(level, fingerprint);
        }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void protectedTemplateDeckPersistsTheBlockedStation(GameTestHelper helper) {
        var level = helper.getLevel();
        var origin = helper.absolutePos(BlockPos.ZERO).offset(34400, 0, -34400);
        var firstChunk = new ChunkPos(origin);
        var start = new BlockPos(firstChunk.getMinBlockX() + 3, level.getSeaLevel() + 90, firstChunk.getMinBlockZ() + 8);
        var centers = IntStream.rangeClosed(0, 48).mapToObj(start::east).toList();
        var stations = PathPostProcessor.rasterizeStations(centers, 5);
        var span = new RoadSpan(start, centers.getLast(), SpanType.BRIDGE);
        var road = new RoadData(5, 0, List.of(), List.of(), stations, List.of(span),
                java.util.Collections.nCopies(centers.size(), start.getY()), 2381, 2382);
        long fingerprint = RoadShardStorage.computeFingerprint(road);
        boolean[] bridgeStations = new boolean[centers.size()];
        java.util.Arrays.fill(bridgeStations, true);
        var bridge = new BridgeSegment(bridgeStations, stations, centers.stream().mapToInt(BlockPos::getY).toArray());
        int blockedStation = 24;
        var middle = centers.get(blockedStation);
        var blockedChunk = new ChunkPos(middle);
        var template = BridgeSegmentPlannerNew.plannedBridge(level, bridge.getLine(blockedStation),
                stations.get(blockedStation), middle, centers.get(blockedStation - 2), middle.getY(),
                bridge.isLanding(blockedStation), ignored -> false);
        var obstacle = middle.below();
        helper.assertTrue(template.handles(blockedChunk) && template.blocks().contains(obstacle),
                "夹具必须阻挡模板实际使用的必要桥面");
        level.setBlock(obstacle, Blocks.BEDROCK.defaultBlockState(), 2);
        try {
            var chunks = RoadShardStorage.addRoads(level, List.of(road));
            PathFeature.replayLoadedChunk(level, blockedChunk, 41);
            var saved = RoadShardStorage.loadByFingerprint(level, fingerprint);
            helper.assertTrue(saved != null && saved.spans().contains(span)
                            && ConstructionSpanMasks.of(saved, 0).protectedGapAt(blockedStation),
                    "受保护的模板桥面必须按站附加施工缺口，原桥跨度继续保留");
            helper.assertTrue(RoadMapGeometry.visiblePolylines(saved).size() == 2, "地图必须在受阻桥面处断开");
            helper.assertTrue(RoadConstructionLedger.isSettled(level, blockedChunk, fingerprint), "受阻区块应结案");
            for (long key : chunks) {
                var chunk = new ChunkPos(key);
                level.getChunk(chunk.x, chunk.z);
                PathFeature.replayLoadedChunk(level, chunk, 41);
            }
            helper.assertTrue(level.getBlockState(obstacle).is(Blocks.BEDROCK), "重复回填须保留受保护的桥面方块");
            helper.assertTrue(RoadWalkability.walk(level, List.of(saved), centers.get(5), centers.get(12)).reached()
                            && RoadWalkability.walk(level, List.of(saved), centers.get(36), centers.get(43)).reached(),
                    "缺口两侧的安全桥段须按实块可走");
        } finally {
            RoadShardStorage.deleteRoad(level, fingerprint);
        }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void shortBridgeTemplatePreservesTheOrdinaryApproach(GameTestHelper helper) {
        verifyTemplateApproach(helper, false);
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void shortBridgeTemplatePreservesTheApproachWhenBridgeBuildsFirst(GameTestHelper helper) {
        verifyTemplateApproach(helper, true);
    }

    private static void verifyTemplateApproach(GameTestHelper helper, boolean bridgeFirst) {
        // 原冷档762～788站，桥从778起，775普通站曾被桥台木板挡住头部。
        int[][] samples = {{0,0,0},{1,0,0},{1,-1,0},{2,-1,1},{3,-1,1},{4,-1,2},
                {5,-1,2},{5,-2,1},{6,-2,2},{7,-2,2},{8,-2,3},{9,-2,3},{9,-3,2},
                {10,-3,3},{11,-3,3},{12,-3,4},{13,-3,4},{13,-4,5},{14,-4,5},
                {15,-4,6},{16,-4,6},{17,-4,7},{17,-5,6},{18,-5,7},{19,-5,7},
                {20,-5,8},{21,-5,8}};
        int[][] columns = {
                {0,2,0,1,0,-2,-1,-1,0,0,0,-1,-1,0},
                {1,1,2,0,1,0,2,2,3,1,1,2,2,1,1,-1,0,0},
                {2,-1,1,0,0,-2,1,-3,0,-3,-1,-2,1,-1,1,-2,0,-1},
                {3,-1,2,0,2,-1,3,0,2,1,2,-2,2,-3},
                {3,-1,3,-2,3,1,3,0,3,-3},
                {4,1,4,-2,3,-1,4,-3,3,-2,4,0,4,-1},
                {5,1,6,0,5,0,6,-1,6,1,7,0,5,-1,5,-2,4,-1},
                {5,-3,4,-2,4,-3,5,-4,6,-2,5,-1,5,-2,4,-4,3,-3},
                {7,-1,6,0,7,-2,6,-1,6,-4,6,-2,6,-3},
                {7,-1,7,-2,7,0,7,-3,7,-4},
                {8,-2,8,-3,7,-2,8,0,8,-1,8,-4,7,-3},
                {10,0,11,-1,9,0,10,-1,9,-3,8,-2,9,-1,10,-2,9,-2},
                {9,-3,9,-4,8,-3,10,-3,9,-2,8,-4,9,-5,8,-5,7,-4},
                {11,-2,10,-1,10,-4,10,-5,11,-3,10,-2,10,-3},
                {11,-1,11,-2,11,-5,11,-3,11,-4},
                {12,-2,12,-3,12,-1,12,-4,11,-3,12,-5,11,-4},
                {13,-3,13,-4,12,-3,13,-1,14,-2,13,-2,14,-3,14,-1,15,-2},
                {14,-4,13,-3,13,-4,12,-6,11,-5,13,-5,12,-4,12,-5,13,-6},
                {14,-4,14,-5,15,-3,14,-2,15,-4,14,-3,14,-6},
                {15,-5,15,-6,15,-3,15,-4,15,-2},
                {16,-6,15,-5,16,-4,16,-5,15,-4,16,-2,16,-3},
                {17,-5,16,-4,17,-3,18,-4,17,-4,18,-2,19,-3,17,-2,18,-3},
                {16,-6,17,-7,16,-7,15,-6,17,-5,17,-6,16,-5,18,-5,17,-4},
                {18,-6,18,-7,19,-5,18,-4,18,-5,19,-4,18,-3},
                {19,-7,19,-5,19,-6,19,-3,19,-4},
                {20,-3,20,-6,19,-5,20,-7,19,-6,20,-4,20,-5},
                {21,-3,22,-4,21,-4,22,-5,22,-3,23,-4,21,-5,21,-6,20,-5}};
        var level = helper.getLevel();
        var chunk = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(bridgeFirst ? 47104 : 48128, 0, -47104));
        var origin = new BlockPos(chunk.getMaxBlockX() - 12, level.getSeaLevel() + 64, chunk.getMinBlockZ() + 8);
        for (var pos : BlockPos.betweenClosed(origin.offset(-8,-5,-14), origin.offset(32,22,12))) {
            level.setBlock(pos, (pos.getY() < origin.getY() ? net.minecraft.world.level.block.Blocks.STONE
                    : net.minecraft.world.level.block.Blocks.AIR).defaultBlockState(), 2);
        }
        var centers = java.util.Arrays.stream(samples).map(p -> origin.offset(p[0],p[2],p[1])).toList();
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int i = 0; i < centers.size(); i++) {
            var positions = new ArrayList<BlockPos>();
            for (int j = 0; j < columns[i].length; j += 2) {
                positions.add(origin.offset(columns[i][j],0,columns[i][j + 1]).atY(0));
            }
            stations.add(new RoadSegmentPlacement(centers.get(i), positions));
        }
        var road = new RoadData(5, 0, List.of(net.minecraft.world.level.block.Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(net.minecraft.world.level.block.Blocks.STONE_BRICK_SLAB.defaultBlockState()), stations,
                List.of(new RoadSpan(centers.get(4),centers.get(6),SpanType.ROAD_CROSSING),
                        new RoadSpan(centers.get(16),centers.get(17),SpanType.BRIDGE),
                        new RoadSpan(centers.get(18),centers.getLast(),SpanType.TUNNEL)),
                centers.stream().map(BlockPos::getY).toList(), bridgeFirst ? 28413 : 28411, 28412);
        long fingerprint = RoadShardStorage.computeFingerprint(road);
        try {
            var chunks = RoadShardStorage.addRoads(level, List.of(road)).stream().sorted().toList();
            for (long key : bridgeFirst ? chunks.reversed() : chunks) {
                var part = new ChunkPos(key);
                level.getChunk(part.x, part.z);
                PathFeature.replayLoadedChunk(level, part, 41);
            }
            var approach = centers.get(13);
            helper.assertTrue(level.noCollision(new net.minecraft.world.phys.AABB(approach.getX() + 0.2,
                    approach.getY() + 0.01, approach.getZ() + 0.2, approach.getX() + 0.8,
                    approach.getY() + 1.8, approach.getZ() + 0.8)), "短桥模板不得挡住原普通接坡 " + approach);
            var result = RoadWalkability.walk(level, List.of(road), centers.getFirst(), centers.getLast());
            helper.assertTrue(result.reached(), "短桥模板与相邻普通路须按半格连续 " + result);
        } finally { RoadShardStorage.deleteRoad(level, fingerprint); }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void descendingTunnelExitMeetsTheFirstBridgePlatform(GameTestHelper helper) {
        // 原西路 239～261，洞在 241 结束，桥从 246 起，两站同高平台仍须接回前方半格坡。
        int[][] offsets = {
                {0,0,0},
                {-1,0,0},
                {-2,0,-1},
                {-3,0,-1},
                {-3,-1,-2},
                {-4,-1,-2},
                {-5,-1,-3},
                {-5,-2,-3},
                {-5,-3,-4},
                {-6,-3,-4},
                {-7,-3,-5},
                {-7,-4,-5},
                {-8,-4,-5},
                {-9,-4,-5},
                {-10,-4,-5},
                {-11,-4,-5},
                {-11,-5,-5},
                {-12,-5,-5},
                {-13,-5,-5},
                {-13,-6,-5},
                {-14,-6,-5},
                {-15,-6,-5},
                {-15,-7,-5}};
        int[][] columns = {
                {0,1,1,0,0,-1,1,-2,0,0,1,-1,0,-2},
                {-1,2,-1,0,-1,1,-1,-2,-1,-1},
                {-2,1,-1,0,-2,2,-2,-1,-2,0,-1,-1,-2,-2},
                {-3,2,-3,0,-4,1,-3,1,-4,2,-2,0,-3,-1,-4,0,-5,1},
                {-3,-3,-2,-1,-1,-2,-3,0,-4,-1,-3,-2,-2,-3,-3,-1,-2,-2},
                {-4,-3,-5,-1,-4,-2,-4,1,-5,0,-4,-1,-3,-2,-4,0,-3,-1},
                {-5,-2,-6,-1,-7,0,-5,-1,-6,0,-7,-1,-5,0,-6,1,-4,-1,-5,1},
                {-5,-2,-4,-3,-6,-1,-4,-2,-5,-1,-7,-2,-6,-2,-5,-3,-3,-2},
                {-4,-3,-3,-4,-5,-2,-3,-3,-6,-3,-5,-4,-4,-5,-5,-3,-4,-4,-5,-5},
                {-6,-1,-7,-2,-6,-3,-5,-4,-6,-2,-5,-3,-6,-5,-7,-3,-6,-4},
                {-7,-2,-8,-1,-6,-3,-7,-1,-7,-4,-8,-3,-9,-2,-7,-3,-8,-2},
                {-7,-4,-6,-5,-6,-4,-5,-5,-7,-3,-7,-6,-8,-4,-7,-5,-6,-6},
                {-8,-3,-8,-2,-9,-4,-8,-5,-9,-3,-8,-4,-8,-6},
                {-9,-2,-9,-4,-9,-3,-9,-6,-9,-5},
                {-10,-3,-9,-4,-10,-2,-10,-5,-10,-4,-9,-5,-10,-6},
                {-11,-2,-11,-4,-12,-3,-11,-3,-12,-2,-10,-4,-11,-5,-12,-4,-13,-3},
                {-10,-5,-9,-6,-11,-4,-12,-5,-11,-6,-10,-7,-11,-5,-10,-6,-11,-7},
                {-12,-3,-13,-4,-12,-5,-11,-6,-12,-4,-11,-5,-12,-7,-13,-5,-12,-6},
                {-13,-4,-14,-3,-12,-5,-13,-3,-13,-6,-14,-5,-15,-4,-13,-5,-14,-4},
                {-13,-6,-12,-7,-12,-6,-11,-7,-13,-5,-13,-8,-14,-6,-13,-7,-12,-8},
                {-14,-8,-14,-5,-13,-6,-14,-4,-15,-6,-14,-7,-15,-5,-14,-6,-13,-7},
                {-15,-7,-16,-6,-17,-5,-15,-4,-15,-6,-16,-5,-15,-5,-16,-4,-14,-6},
                {-16,-7,-15,-8,-14,-9,-15,-7,-14,-8,-14,-7,-13,-8,-15,-6}};
        var level = helper.getLevel();
        var origin = helper.absolutePos(BlockPos.ZERO).offset(34560, 0, -34560).atY(level.getSeaLevel() + 48);
        for (var position : BlockPos.betweenClosed(origin.offset(-24,-10,-15), origin.offset(7,14,8))) {
            level.setBlock(position, (position.getY() < origin.getY() - 6
                    ? net.minecraft.world.level.block.Blocks.STONE : net.minecraft.world.level.block.Blocks.AIR).defaultBlockState(), 2);
        }
        var centers = java.util.Arrays.stream(offsets).map(p -> origin.offset(p[0],p[2],p[1])).toList();
        var heights = centers.stream().map(BlockPos::getY).toList();
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int i = 0; i < centers.size(); i++) {
            var positions = new ArrayList<BlockPos>();
            for (int j = 0; j < columns[i].length; j += 2) {
                positions.add(origin.offset(columns[i][j],0,columns[i][j + 1]).atY(0));
            }
            stations.add(new RoadSegmentPlacement(centers.get(i), positions));
        }
        var road = new RoadData(5, 0, List.of(net.minecraft.world.level.block.Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(net.minecraft.world.level.block.Blocks.STONE_BRICK_SLAB.defaultBlockState()), stations,
                List.of(new RoadSpan(centers.get(0), centers.get(2), SpanType.TUNNEL),
                        new RoadSpan(centers.get(7), centers.getLast(), SpanType.BRIDGE)), heights, 2381, 2382);
        long fingerprint = RoadShardStorage.computeFingerprint(road);
        try {
            var chunks = RoadShardStorage.addRoads(level, List.of(road));
            for (long key : chunks) {
                var part = new ChunkPos(key);
                level.getChunk(part.x, part.z);
            }
            for (long key : chunks.stream().sorted().toList().reversed()) {
                PathFeature.replayLoadedChunk(level, new ChunkPos(key), 41);
            }
            var result = RoadWalkability.walk(level, List.of(road), centers.getFirst(), centers.getLast());
            helper.assertTrue(result.reached(), "洞口半格接坡必须连续接到桥口平台 " + result);
        } finally {
            RoadShardStorage.deleteRoad(level, fingerprint);
        }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void legacyShortBridgeKeepsItsDiagonalOrdinaryApproaches(GameTestHelper helper) {
        // 原西路第 104～133 站，桥从 110 起；固定旧横断面才能覆盖进桥前被模板重铺的列。
        int[][] offsets = {
                {0,0,0},
                {-1,-1,-1},
                {-2,-2,-1},
                {-3,-2,-1},
                {-3,-3,-1},
                {-4,-3,-1},
                {-4,-4,-1},
                {-5,-4,0},
                {-6,-4,0},
                {-6,-5,0},
                {-7,-5,0},
                {-7,-6,0},
                {-8,-7,0},
                {-9,-8,0},
                {-10,-9,0},
                {-11,-10,0},
                {-11,-11,0},
                {-12,-11,0},
                {-12,-12,0},
                {-13,-12,0},
                {-13,-13,0},
                {-13,-14,0},
                {-14,-14,0},
                {-14,-15,-1},
                {-15,-15,-1},
                {-16,-16,0},
                {-17,-17,0},
                {-18,-18,0},
                {-19,-19,0},
                {-20,-19,0}};
        int[][] columns = {
                {-1,1,0,0,0,1,1,0,-1,2,2,-1,1,-1},
                {-2,0,-1,0,-2,1,0,-1,1,-2,-1,-1,0,-2},
                {-2,-2,-1,-3,-2,-3,-1,-4,-2,-1,-1,-2,0,-3},
                {-3,-1,-3,0,-2,-2,-3,-2,-4,-1,-4,-2,-5,-1,-4,0},
                {-2,-3,-1,-4,-3,-2,-3,-3,-2,-4,-4,-3,-3,-4,-2,-5},
                {-5,-1,-4,-2,-3,-3,-5,-2,-4,-3,-5,-3,-4,-4,-6,-2},
                {-3,-4,-2,-5,-4,-3,-4,-4,-3,-5,-5,-4,-4,-5,-3,-6,-4,-6},
                {-5,-2,-5,-3,-4,-4,-6,-3,-5,-4,-4,-5,-6,-4,-5,-5,-5,-6},
                {-6,-2,-6,-3,-7,-2,-5,-4,-6,-4,-7,-3,-6,-5,-7,-4,-8,-3},
                {-5,-5,-4,-6,-6,-4,-6,-5,-5,-6,-7,-5,-6,-6,-5,-7},
                {-8,-3,-7,-4,-8,-4,-7,-5,-8,-5,-7,-6,-9,-4,-9,-5},
                {-6,-6,-5,-7,-7,-6,-6,-7,-8,-6,-7,-7},
                {-8,-6,-7,-7,-6,-8,-9,-6,-8,-7,-7,-8},
                {-9,-7,-8,-8,-10,-6,-7,-9,-10,-7,-9,-8,-8,-9},
                {-10,-8,-9,-9,-11,-7,-8,-10,-11,-8,-10,-9,-9,-10},
                {-11,-9,-10,-10,-12,-8,-12,-9,-11,-10,-12,-10,-13,-9},
                {-9,-11,-10,-11,-9,-12,-11,-10,-11,-11,-10,-12,-11,-12,-10,-13},
                {-13,-9,-12,-10,-11,-11,-13,-10,-12,-11,-13,-11,-12,-12,-14,-10},
                {-11,-12,-10,-13,-12,-11,-12,-12,-11,-13,-13,-12,-12,-13,-11,-14},
                {-14,-10,-13,-11,-12,-12,-14,-11,-13,-12,-14,-12,-13,-13,-15,-11,-15,-12},
                {-11,-13,-12,-13,-13,-12,-13,-13,-12,-14,-14,-12,-14,-13,-13,-14,-15,-13},
                {-11,-14,-12,-14,-11,-15,-13,-13,-13,-14,-12,-15,-14,-14,-13,-15,-12,-16},
                {-15,-12,-14,-13,-13,-14,-15,-13,-14,-14,-15,-14,-14,-15,-16,-13},
                {-13,-15,-12,-16,-14,-15,-13,-16,-15,-15,-14,-16,-13,-17,-14,-17},
                {-16,-13,-15,-14,-16,-14,-15,-15,-16,-15,-15,-16},
                {-16,-15,-15,-16,-17,-14,-16,-16,-15,-17,-17,-15},
                {-17,-16,-16,-17,-18,-15,-15,-18,-18,-16,-17,-17,-16,-18},
                {-19,-17,-18,-18,-17,-19,-18,-17,-17,-18,-19,-16,-16,-19},
                {-19,-18,-18,-19,-17,-20,-19,-19,-18,-20,-19,-20,-18,-21},
                {-20,-17,-20,-18,-21,-17,-19,-19,-20,-19,-21,-18,-21,-19,-22,-18}};
        var level = helper.getLevel();
        var origin = helper.absolutePos(BlockPos.ZERO).offset(32512, 0, -32512).atY(level.getSeaLevel() + 48);
        for (var position : BlockPos.betweenClosed(origin.offset(-27,-5,-27), origin.offset(7,14,7))) {
            level.setBlock(position, (position.getY() < origin.getY() - 1
                    ? net.minecraft.world.level.block.Blocks.STONE : net.minecraft.world.level.block.Blocks.AIR).defaultBlockState(), 2);
        }
        var centers = java.util.Arrays.stream(offsets).map(p -> origin.offset(p[0],p[2],p[1])).toList();
        var heights = centers.stream().map(BlockPos::getY).toList();
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int i = 0; i < centers.size(); i++) {
            var positions = new ArrayList<BlockPos>();
            for (int j = 0; j < columns[i].length; j += 2) {
                positions.add(origin.offset(columns[i][j],0,columns[i][j + 1]).atY(0));
            }
            stations.add(new RoadSegmentPlacement(centers.get(i), positions));
        }
        var road = new RoadData(5, 0, List.of(net.minecraft.world.level.block.Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(net.minecraft.world.level.block.Blocks.STONE_BRICK_SLAB.defaultBlockState()), stations,
                List.of(new RoadSpan(centers.get(6), centers.get(25), SpanType.BRIDGE)), heights, 2371, 2372);
        long fingerprint = RoadShardStorage.computeFingerprint(road);
        try {
            var chunks = RoadShardStorage.addRoads(level, List.of(road));
            for (long key : chunks) {
                var part = new ChunkPos(key);
                level.getChunk(part.x, part.z);
            }
            for (long key : chunks.stream().sorted().toList().reversed()) {
                PathFeature.replayLoadedChunk(level, new ChunkPos(key), 41);
            }
            var result = RoadWalkability.walk(level, List.of(road), centers.getFirst(), centers.getLast());
            helper.assertTrue(result.reached(), "旧档短桥与两端普通斜向接坡须按半格连续 " + result);
        } finally {
            RoadShardStorage.deleteRoad(level, fingerprint);
        }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void risingAndFallingTemplateBridgeKeepsHalfBlockGradesAcrossChunks(GameTestHelper helper) {
        verifyBridge(helper, false);
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void diagonalTemplateBridgeKeepsHalfBlockGradesAcrossChunks(GameTestHelper helper) {
        verifyBridge(helper, true);
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void bridgeTreadsFinishWhenNearbyOrdinaryStationIsRefused(GameTestHelper helper) {
        verifyBridge(helper, true, true);
        helper.succeed();
    }

    private static void verifyBridge(GameTestHelper helper, boolean diagonal) {
        verifyBridge(helper, diagonal, false);
    }

    private static void verifyBridge(GameTestHelper helper, boolean diagonal, boolean partial) {
        var level = helper.getLevel();
        int offset = partial ? 30256 : diagonal ? 28208 : 26144;
        var origin = helper.absolutePos(BlockPos.ZERO).offset(offset, 0, -offset).atY(level.getSeaLevel() + 48);
        var start = partial ? new BlockPos(new ChunkPos(origin).getMinBlockX() + 1, origin.getY(),
                new ChunkPos(origin).getMinBlockZ() + 3) : origin;
        int length = 112;
        var centers = IntStream.rangeClosed(0, length)
                .mapToObj(i -> start.offset(i, 0, diagonal ? Math.round(i * 0.4F) : 0)).toList();
        var heights = IntStream.rangeClosed(0, length)
                .map(i -> start.getY() + Math.min(i, length - i) / 2).boxed().toList();
        int first = partial ? 5 : 0;
        var road = new RoadData(5, 0, List.of(), List.of(), PathPostProcessor.rasterizeStations(centers, 5),
                List.of(new RoadSpan(centers.get(first), centers.getLast(), SpanType.BRIDGE)), heights,
                partial ? 2251 : 2091, partial ? 2252 : 2092);
        long fingerprint = RoadShardStorage.computeFingerprint(road);
        boolean[] mask = new boolean[centers.size()];
        java.util.Arrays.fill(mask, first, mask.length, true);
        var bridge = new BridgeSegment(mask, road.roadSegmentList(), heights.stream().mapToInt(Integer::intValue).toArray());
        var mapped = new ArrayList<RoadSegmentPlacement>();
        for (int i = 0; i < centers.size(); i++) {
            var line = bridge.getLine(i);
            mapped.add(new RoadSegmentPlacement(line == null ? centers.get(i).atY(heights.get(i))
                    : line.mapRoadPosition(centers.get(i).atY(heights.get(i))),
                    line == null ? road.roadSegmentList().get(i).positions()
                            : line.mapRoadPositions(road.roadSegmentList().get(i).positions())));
        }
        var actualFootprint = new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                mapped, List.of(), heights, road.ownerA2dKey(), road.ownerB2dKey());
        try {
            var chunks = RoadShardStorage.addRoads(level, List.of(road));
            for (long key : chunks) {
                var chunk = new ChunkPos(key);
                level.getChunk(chunk.x, chunk.z);
            }
            if (partial) {
                level.setBlock(start.above(), net.minecraft.world.level.block.Blocks.BEDROCK.defaultBlockState(), 2);
            }
            // 从远岸倒序建，再验证中段的每次升降，覆盖施工顺序和模板重复投影。
            for (long key : chunks.stream().sorted().toList().reversed()) {
                var chunk = new ChunkPos(key);
                PathFeature.replayLoadedChunk(level, chunk, 41);
                if (!partial) helper.assertTrue(RoadConstructionLedger.isComplete(level, chunk, fingerprint), "坡桥区块未完工 " + chunk);
            }
            var walk = RoadWalkability.walk(level, List.of(actualFootprint), mapped.get(first).middlePos(), mapped.getLast().middlePos());
            if (partial) helper.assertTrue(RoadShardStorage.loadByFingerprint(level, fingerprint).hasProtectedGap(),
                    "夹具必须确实产生临近普通站的保护拒建");
            if (!walk.reached()) {
                for (int i = 0; i < mapped.size(); i++) {
                    var center = mapped.get(i).middlePos();
                    if (Math.abs(center.getX() - walk.nearest().getX()) + Math.abs(center.getZ() - walk.nearest().getZ()) > 5) continue;
                    System.out.println("BRIDGE-WALK-PLAN station=" + i + " center=" + center + " target=" + heights.get(i)
                            + " treads=" + bridge.gradePavements(i) + " columns=" + mapped.get(i).positions());
                }
                int floor = Math.floorDiv(walk.top2(), 2);
                for (var column : BlockPos.betweenClosed(walk.nearest().offset(-1, 0, -1), walk.nearest().offset(2, 0, 2))) {
                    var states = IntStream.rangeClosed(floor - 2, floor + 3)
                            .mapToObj(y -> y + "=" + level.getBlockState(column.atY(y))).toList();
                    System.out.println("BRIDGE-WALK-BLOCKED " + column + " " + states);
                }
            }
            helper.assertTrue(walk.reached(), "连续升降长弯桥须按实块半格走到对岸 " + walk);
        } finally {
            RoadShardStorage.deleteRoad(level, fingerprint);
        }
    }
}
