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
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.PathFeature;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegment;
import net.shiroha233.roadweaver.persistence.RoadConstructionLedger;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.postprocess.PathPostProcessor;

public final class BridgeGradeGameTest implements FabricGameTest {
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
