/* 文件职责：验证实档洞口与地表之间的半格落块及跨区块通行。 */
package net.shiroha233.roadweaver.pathlogic.construction;

import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.shiroha233.roadweaver.config.PresetService;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.worldgen.road.PathFeature;
import net.shiroha233.roadweaver.pathlogic.junction.AttachmentSeamProfile;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.persistence.RoadConstructionLedger;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;

import java.util.List;
import java.util.stream.IntStream;

public final class DiagonalPavementGameTest implements FabricGameTest {
    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void sealedTunnelSparseCornerKeepsHalfStepsAcrossChunks(GameTestHelper helper) {
        // 冷档1056线1105～1125站。原剖面侧列互侵净空，完整原稿另存离线拒绝回归。
        // 正式半格DP保持两端及全部路幅，只将11、13、15站各降一格，仍检查原斜弯落脚。
        int[][] samples = {
                {0,0,0,-64},{1,0,1,-64},{2,0,1,-64},{2,1,2,-64},{3,1,2,-64},
                {4,1,3,-64},{5,1,3,-64},{6,1,4,-63},{6,2,4,-63},{7,2,5,-63},
                {8,3,5,-63},{9,1,5,-61},{10,-1,6,-58},{10,-3,6,-56},{11,-5,7,-54},
                {12,-7,7,-51},{13,-9,8,-49},{14,-11,8,-47},{14,-13,7,-44},
                {15,-15,7,-42},{16,-17,6,-40}};
        int[][] columns = {
                {0,1,1,0,-1,1,0,0,-1,0,0,-1,0,2},
                {1,0,2,-1,0,1,1,-1,0,0,1,-2,1,1,2,0},
                {2,-1,1,0,2,-2,2,1,3,0,2,0,3,-1},
                {2,3,2,2,1,2,2,1,1,1,2,0},
                {3,2,4,1,3,1,4,0,3,0,3,-1,3,3},
                {4,1,4,0,4,-1,4,3,4,2},
                {5,0,4,1,5,-1,5,3,5,2,5,1,4,2},
                {6,-1,7,1,8,0,6,1,7,0,6,0,5,1},
                {6,4,6,3,5,3,6,2,5,2,6,1},
                {7,3,8,2,7,2,8,1,7,1,8,0},
                {8,4,7,5,8,3,7,4,7,3,8,2},
                {11,2,11,1,10,2,10,1,9,2,9,1,9,0,8,1,8,0,7,1,7,0},
                {12,0,11,0,12,-1,11,-1,12,-2,10,0,10,-1,11,-2,9,-1,10,-2,9,-2,8,-1,8,-2},
                {9,-4,8,-3,8,-4,12,-3,11,-3,10,-3,10,-4,9,-3},
                {11,-6,10,-5,10,-6,9,-5,9,-6,13,-4,13,-5,12,-4,12,-5,11,-4,11,-5},
                {12,-7,12,-8,11,-7,11,-8,10,-7,10,-8,14,-6,14,-7,13,-6,13,-7,12,-6},
                {11,-10,14,-9,13,-8,13,-9,13,-10,12,-9,12,-10,11,-9,15,-8,15,-9,14,-8},
                {13,-12,12,-11,12,-12,15,-10,16,-11,15,-11,16,-12,14,-10,14,-11,15,-12,13,-11,14,-12,16,-10},
                {14,-13,14,-14,13,-13,13,-14,12,-13,12,-14,16,-13,15,-13},
                {13,-16,16,-15,15,-14,15,-15,15,-16,14,-15,14,-16,13,-15,17,-14,17,-15,16,-14},
                {15,-18,14,-17,14,-18,18,-17,17,-16,17,-17,16,-16,16,-17,16,-18,15,-17,18,-16}};
        var level = helper.getLevel();
        var origin = helper.absolutePos(BlockPos.ZERO).offset(-45056, 0, 45056).atY(level.getSeaLevel() + 80);
        for (var pos : BlockPos.betweenClosed(origin.offset(-7,-5,-25), origin.offset(25,25,10))) {
            level.setBlock(pos, Blocks.STONE.defaultBlockState(), 2);
        }
        var centers = java.util.Arrays.stream(samples).map(p -> origin.offset(p[0],p[3],p[1])).toList();
        var heights = java.util.Arrays.stream(samples).map(p -> origin.getY() + p[2]).toList();
        var stations = new java.util.ArrayList<RoadSegmentPlacement>();
        for (int i = 0; i < samples.length; i++) {
            var positions = new java.util.ArrayList<BlockPos>();
            for (int j = 0; j < columns[i].length; j += 2) {
                positions.add(origin.offset(columns[i][j],0,columns[i][j + 1]).atY(0));
            }
            stations.add(new RoadSegmentPlacement(centers.get(i), positions));
        }
        var road = new RoadData(5, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()), stations,
                List.of(new RoadSpan(centers.getFirst(), centers.getLast(), SpanType.TUNNEL)), heights, 28011, 28012);
        helper.assertTrue(RoadDataValidator.validateForPublication(road).valid(), "施工夹具须先通过整幅发布终验");
        long fingerprint = RoadShardStorage.computeFingerprint(road);
        try {
            var chunks = RoadShardStorage.addRoads(level, List.of(road));
            var stored = RoadShardStorage.loadByFingerprint(level, fingerprint);
            // 固定夹具已在整条路顶上铺出足够岩体，角色读取同一份原岩证据。
            net.shiroha233.roadweaver.pathlogic.tunnel.TunnelStationRoles.prepare(level, stored, (x,z,roof) -> false);
            for (long key : chunks.stream().sorted().toList().reversed()) {
                var chunk = new ChunkPos(key);
                level.getChunk(chunk.x, chunk.z);
                PathFeature.replayLoadedChunk(level, chunk, 41);
                if (centers.stream().anyMatch(p -> p.getX() >> 4 == chunk.x && p.getZ() >> 4 == chunk.z)) {
                    helper.assertTrue(RoadConstructionLedger.isComplete(level, chunk, fingerprint), "洞内斜弯拥有站点的区块须完工");
                }
            }
            var knee = origin.offset(9,5,2);
            var slab = level.getBlockState(knee);
            helper.assertTrue(slab.is(Blocks.STONE_BRICK_SLAB) && slab.getValue(SlabBlock.TYPE) == SlabType.BOTTOM,
                    "洞内斜弯应保留中间半砖 " + knee + " " + slab);
            var result = net.shiroha233.roadweaver.gametest.RoadWalkability.walk(level, List.of(road),
                    centers.getFirst().atY(heights.getFirst()), centers.getLast().atY(heights.getLast()));
            helper.assertTrue(result.reached(), "洞内稀疏斜弯必须按普通半格连续通行 " + result);
        } finally { RoadShardStorage.deleteRoad(level, fingerprint); }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 300)
    public void descendingVillageCurveKeepsHalfStepsAcrossTheCorner(GameTestHelper helper) {
        int[][] offsets = {{0,0,3},{1,0,2},{2,0,2},{2,1,2},{2,2,1},{3,2,1},{4,2,0}};
        verifyVillageCurve(helper, offsets, 2201);
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 300)
    public void ascendingMountainCurveKeepsHalfStepsAcrossSharedColumns(GameTestHelper helper) {
        int[][] offsets = {{0,0,0},{1,1,1},{2,2,1},{2,3,2},{3,3,2},
                {3,4,3},{3,5,3},{4,5,4},{5,6,4},{6,7,5}};
        verifyVillageCurve(helper, offsets, 2231);
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 300)
    public void descendingWideMountainSwitchbackKeepsHalfStepConnectivity(GameTestHelper helper) {
        var level = helper.getLevel();
        // E17 第 246～257 站，稀疏斜线的同一铺面列可能由相隔三站以上的路幅持有。
        int[][] offsets = {{0,0,0},{-2,-2,0},{-4,-4,-1},{-2,-6,-1},{0,-8,-2},{2,-10,-3},
                {4,-12,-4},{6,-14,-5},{8,-16,-7},{6,-18,-8},{4,-20,-8},{2,-22,-9}};
        var origin = helper.absolutePos(BlockPos.ZERO).offset(-3648, 0, 3648).atY(level.getSeaLevel() + 48);
        var centers = java.util.Arrays.stream(offsets).map(p -> origin.offset(p[0],p[2],p[1])).toList();
        for (int x = -10; x <= 14; x++) for (int z = -28; z <= 6; z++) {
            var column = origin.offset(x,0,z);
            var closest = centers.stream().min(java.util.Comparator.comparingLong(p -> {
                long dx = p.getX() - column.getX(), dz = p.getZ() - column.getZ();
                return dx * dx + dz * dz;
            })).orElseThrow();
            level.getChunk(column.getX() >> 4, column.getZ() >> 4);
            for (int y = origin.getY() - 14; y <= origin.getY() + 5; y++) level.setBlock(column.atY(y),
                    (y < closest.getY() ? Blocks.STONE : Blocks.AIR).defaultBlockState(), 2);
        }
        var stations = PathPostProcessor.rasterizeStations(centers, 5);
        var road = new RoadData(5, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()), stations, List.of(),
                centers.stream().map(BlockPos::getY).toList(), 2341, 2342);
        long fingerprint = RoadShardStorage.computeFingerprint(road);
        try {
            RoadShardStorage.addRoads(level, List.of(road));
            var chunks = stations.stream().flatMap(s -> s.positions().stream()).map(ChunkPos::new)
                    .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));
            for (var part : chunks.stream().toList().reversed()) PathFeature.replayLoadedChunk(level, part, 41);
            var result = net.shiroha233.roadweaver.gametest.RoadWalkability.walk(level, List.of(road),
                    centers.getFirst(), centers.getLast());
            helper.assertTrue(result.reached(), "宽路幅折返应保留连续半格脚面 " + result);
        } finally { RoadShardStorage.deleteRoad(level, fingerprint); }
        helper.succeed();
    }

    private static void verifyVillageCurve(GameTestHelper helper, int[][] offsets, int owner) {
        var level = helper.getLevel();
        int distance = owner == 2201 ? 3328 : 3392;
        var chunk = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(-distance, 0, distance));
        for (int x = chunk.x - 1; x <= chunk.x + 1; x++) {
            for (int z = chunk.z - 1; z <= chunk.z + 1; z++) level.getChunk(x, z);
        }
        var origin = new BlockPos(chunk.getMaxBlockX() - 2, level.getMinBuildHeight() + 20, chunk.getMinBlockZ() + 8);
        var centers = java.util.Arrays.stream(offsets).map(p -> origin.offset(p[0], p[2], p[1])).toList();
        for (int x = -5; x <= 11; x++) for (int z = -5; z <= 12; z++) {
            for (int y = -2; y <= 8; y++) level.setBlock(origin.offset(x,y,z),
                    (y < 5 ? Blocks.STONE : Blocks.AIR).defaultBlockState(), 2);
        }
        var stations = PathPostProcessor.rasterizeStations(centers, 5);
        var road = new RoadData(5, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()), stations, List.of(),
                stations.stream().map(s -> s.middlePos().getY()).toList(), owner, owner + 1);
        long fingerprint = RoadShardStorage.computeFingerprint(road);
        try {
            RoadShardStorage.addRoads(level, List.of(road));
            PathFeature.replayLoadedChunk(level, new ChunkPos(chunk.x + 1, chunk.z), 41);
            PathFeature.replayLoadedChunk(level, chunk, 41);
            var result = net.shiroha233.roadweaver.gametest.RoadWalkability.walk(level, List.of(road),
                    centers.getFirst(), centers.getLast());
            helper.assertTrue(result.reached(), "自然档转弯低侧缺少半格接缝 " + result);
        } finally { RoadShardStorage.deleteRoad(level, fingerprint); }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void finalizedSteepGradeUsesWholeBlocksAcrossChunks(GameTestHelper helper) {
        var level = helper.getLevel();
        var left = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(1152, 0, -1152));
        var right = new ChunkPos(left.x + 1, left.z);
        level.getChunk(left.x, left.z);
        level.getChunk(right.x, right.z);
        var start = new BlockPos(left.getMaxBlockX() - 4, level.getMinBuildHeight() + 10, left.getMinBlockZ() + 7);
        int[] offsets = {0, 0, 1, 1, 2, 3, 4, 4, 5, 5};
        var heights = IntStream.of(offsets).map(i -> start.getY() + i).boxed().toList();
        var stations = IntStream.range(0, heights.size()).mapToObj(i -> {
            var center = start.east(i);
            return new RoadSegmentPlacement(center, List.of(center.north(), center, center.south()), i >= 4 && i <= 6);
        }).toList();
        for (int i = 0; i < stations.size(); i++) {
            for (var column : stations.get(i).positions()) {
                int y = heights.get(i);
                level.setBlock(column.atY(y - 1), Blocks.STONE.defaultBlockState(), 2);
                for (int dy = 0; dy < 5; dy++) level.setBlock(column.atY(y + dy), Blocks.AIR.defaultBlockState(), 2);
            }
        }
        var road = new RoadData(3, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()), stations, List.of(), heights, 1981L, 1982L);
        long fingerprint = RoadShardStorage.computeFingerprint(road);
        try {
            RoadShardStorage.addRoads(level, List.of(road));
            PathFeature.replayLoadedChunk(level, right, 41);
            PathFeature.replayLoadedChunk(level, left, 41);
            if (!RoadConstructionLedger.isComplete(level, left, fingerprint)
                    || !RoadConstructionLedger.isComplete(level, right, fingerprint)) helper.fail("整格接坡没有跨区块完工");
            for (int side = -1; side <= 1; side++) {
                for (int i = 0; i < stations.size(); i++) {
                    var tread = start.east(i).south(side).atY(heights.get(i));
                    boolean halfStep = i == 1 || i == 3 || i == 7;
                    var state = level.getBlockState(tread);
                    if (!level.getBlockState(tread.below()).is(Blocks.STONE_BRICKS)
                            || (halfStep ? !state.is(Blocks.STONE_BRICK_SLAB) || state.getValue(SlabBlock.TYPE) != SlabType.BOTTOM
                                    : !state.isAir())
                            || !level.isEmptyBlock(tread.above()) || !level.isEmptyBlock(tread.above(2))) {
                        helper.fail("整格接坡或普通路半砖铺错 " + tread + " station=" + i + " block=" + state);
                    }
                }
            }
        } finally {
            RoadShardStorage.deleteRoad(level, fingerprint);
        }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void risingShortCrossingDeckMeetsHigherBankAcrossChunkBoundary(GameTestHelper helper) {
        var level = helper.getLevel();
        var left = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(1056, 0, -1056));
        var right = new ChunkPos(left.x + 1, left.z);
        level.getChunk(left.x, left.z);
        level.getChunk(right.x, right.z);
        var start = new BlockPos(left.getMaxBlockX() - 4, level.getMinBuildHeight() + 10, left.getMinBlockZ() + 7);
        var centers = IntStream.range(0, 8).mapToObj(start::east).toList();
        var stations = centers.stream()
                .map(center -> new RoadSegmentPlacement(center, List.of(center.north(), center, center.south()))).toList();
        var heights = IntStream.of(0, 0, 0, 1, 1, 2, 2, 2).map(i -> start.getY() + i).boxed().toList();
        for (int i = 0; i < stations.size(); i++) {
            for (var column : stations.get(i).positions()) {
                for (int dy = -4; dy <= 4; dy++) level.setBlock(column.above(dy), Blocks.AIR.defaultBlockState(), 2);
                level.setBlock(column.atY(heights.get(i) - (i == 2 ? 4 : 1)),
                        Blocks.STONE.defaultBlockState(), 2);
            }
        }
        var road = new RoadData(3, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()), stations,
                List.of(new RoadSpan(centers.get(1), centers.get(4), SpanType.ROAD_CROSSING)),
                heights, 1971L, 1972L);
        long fingerprint = RoadShardStorage.computeFingerprint(road);
        try {
            RoadShardStorage.addRoads(level, List.of(road));
            PathFeature.replayLoadedChunk(level, right, 41);
            PathFeature.replayLoadedChunk(level, left, 41);
            if (!RoadConstructionLedger.isComplete(level, left, fingerprint)
                    || !RoadConstructionLedger.isComplete(level, right, fingerprint)) helper.fail("两岸没有施工完成");
            for (int z = -1; z <= 1; z++) {
                for (int station : new int[]{2, 4}) {
                    var low = centers.get(station).south(z).atY(heights.get(station));
                    var slab = level.getBlockState(low);
                    if (!slab.is(Blocks.STONE_BRICK_SLAB) || slab.getValue(SlabBlock.TYPE) != SlabType.BOTTOM
                            || !level.getBlockState(low.below()).is(Blocks.STONE_BRICKS)
                            || !level.getBlockState(low.east()).is(Blocks.STONE_BRICKS)
                            || !level.isEmptyBlock(low.east().above()) || !level.isEmptyBlock(low.above())) {
                        helper.fail("短跨第 " + station + " 站未形成全宽半格接坡 " + low);
                    }
                }
                if (!level.isEmptyBlock(centers.get(2).south(z).below(2))) helper.fail("短跨填塞了沟底净空");
            }
        } finally {
            RoadShardStorage.deleteRoad(level, fingerprint);
        }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void repairedBranchPavesAHalfBlockApproachOntoTheDonor(GameTestHelper helper) {
        var origin = helper.absolutePos(BlockPos.ZERO);
        verifyRepairedApproach(helper, new ChunkPos(origin.offset(960, 0, -960)), true);
        verifyRepairedApproach(helper, new ChunkPos(origin.offset(992, 0, -960)), false);
        helper.succeed();
    }

    private static void verifyRepairedApproach(GameTestHelper helper, ChunkPos chunk, boolean donorFirst) {
        var level = helper.getLevel();
        level.getChunk(chunk.x, chunk.z);
        var anchor = new BlockPos(chunk.getMinBlockX() + 7, level.getMinBuildHeight() + 10, chunk.getMinBlockZ() + 4);
        var donorStations = IntStream.rangeClosed(-5, 5).mapToObj(anchor::east)
                .map(center -> new RoadSegmentPlacement(center, List.of(center.north(), center, center.south()))).toList();
        var branchStations = IntStream.rangeClosed(0, 8).mapToObj(anchor::south)
                .map(center -> new RoadSegmentPlacement(center, List.of(center.west(), center, center.east()))).toList();
        var materials = List.of(Blocks.STONE_BRICKS.defaultBlockState());
        var slabs = List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState());
        int y = anchor.getY();
        var donor = new RoadData(3, 0, materials, slabs, donorStations, List.of(),
                java.util.Collections.nCopies(donorStations.size(), y), 1951L, 1952L);
        var draft = new RoadData(3, 0, materials, slabs, branchStations, List.of(),
                IntStream.rangeClosed(0, 8).map(i -> y + Math.min(2, (i + 1) / 2)).boxed().toList(), 1953L, 1954L);
        var repaired = AttachmentSeamProfile.repair(draft, donor, 5, anchor, 1);
        if (repaired == null) {
            helper.fail("接点正确但共列标高不平的支路未能修坡");
            return;
        }
        for (var station : java.util.stream.Stream.concat(donorStations.stream(), branchStations.stream()).toList()) {
            for (var column : station.positions()) {
                level.setBlock(column.below(), Blocks.STONE.defaultBlockState(), 2);
                for (int dy = 0; dy < 5; dy++) level.setBlock(column.above(dy), Blocks.AIR.defaultBlockState(), 2);
            }
        }
        long main = RoadShardStorage.computeFingerprint(donor);
        long spur = RoadShardStorage.computeFingerprint(repaired);
        try {
            RoadShardStorage.addRoads(level, List.of(donorFirst ? donor : repaired));
            PathFeature.replayLoadedChunk(level, chunk, 41);
            if (!RoadConstructionLedger.isComplete(level, chunk, donorFirst ? main : spur)) {
                helper.fail("先发布的道路未完成施工");
            }
            RoadShardStorage.addRoads(level, List.of(donorFirst ? repaired : donor));
            PathFeature.replayLoadedChunk(level, chunk, 41);
            if (!RoadConstructionLedger.isComplete(level, chunk, main)
                    || !RoadConstructionLedger.isComplete(level, chunk, spur)) helper.fail("接坡区块未结案");
            var walk = new java.util.ArrayList<BlockPos>();
            for (int z = 8; z >= 0; z--) walk.add(anchor.south(z));
            for (int x = 1; x <= 4; x++) walk.add(anchor.east(x));
            int previous = Integer.MIN_VALUE;
            for (var column : walk) {
                int top = Integer.MIN_VALUE;
                for (int dy = 2; dy >= -1; dy--) {
                    var surface = column.above(dy);
                    var state = level.getBlockState(surface);
                    if (state.is(Blocks.STONE_BRICKS)) top = (y + dy + 1) * 2;
                    if (state.is(Blocks.STONE_BRICK_SLAB) && state.getValue(SlabBlock.TYPE) == SlabType.BOTTOM) {
                        top = (y + dy) * 2 + 1;
                    }
                    if (top == Integer.MIN_VALUE) continue;
                    if (!level.isEmptyBlock(surface.above()) || !level.isEmptyBlock(surface.above(2))) {
                        helper.fail("接坡净空不足 " + surface);
                    }
                    break;
                }
                if (top == Integer.MIN_VALUE || previous != Integer.MIN_VALUE && Math.abs(top - previous) > 1) {
                    helper.fail("支路到主路出现超过半格的台阶 " + column + " previous=" + previous
                            + " top=" + top + " donorFirst=" + donorFirst);
                }
                previous = top;
            }
        } finally {
            RoadShardStorage.deleteRoad(level, spur);
            RoadShardStorage.deleteRoad(level, main);
        }
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void loadedPortalExcavationRejectsLavaAboveTheWalkingClearance(GameTestHelper helper) {
        var level = helper.getLevel();
        var chunk = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(624, 0, -624));
        level.getChunk(chunk.x, chunk.z);
        var start = new BlockPos(chunk.getMinBlockX() + 4, level.getMinBuildHeight() + 20, chunk.getMinBlockZ() + 7);
        var centers = IntStream.range(0, 5).mapToObj(start::east).toList();
        var road = new RoadData(3, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()), List.of(),
                PathPostProcessor.rasterizeStations(centers, 3),
                List.of(new RoadSpan(centers.getFirst(), centers.getLast(), SpanType.TUNNEL)),
                centers.stream().map(BlockPos::getY).toList(), 1901L, 1902L);
        int walkingClearance = net.shiroha233.roadweaver.pathlogic.tunnel.RoadTunnelBuilder.clearHeight();
        var lava = start.above(walkingClearance + 2);
        // 岩浆位于平常可通行净空以外，但在洞口削到地表之前必须经过这一格。
        level.setBlock(lava, Blocks.LAVA.defaultBlockState(), 2);
        try {
            if (RoadFluidClearance.firstHazard(level, start, walkingClearance) != null) {
                helper.fail("夹具要求岩浆高于普通净空");
            }
            var sampled = new net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache();
            var result = net.shiroha233.roadweaver.pathlogic.validation.FinalRoadWaterValidator.validate(level, road, sampled, null);
            if (result.safe() || !RoadFluidClearance.REFUSAL.equals(result.reason())
                    || !lava.equals(result.collision().position()) || result.collision().segmentIndex() != 0) {
                helper.fail("规划遗漏洞口明挖区域内的岩浆 " + result);
            }
        } finally {
            level.setBlock(lava, Blocks.AIR.defaultBlockState(), 2);
        }
        if (net.shiroha233.roadweaver.pathlogic.tunnel.TunnelStationRoles.firstLoadedPortalFluid(level, road) != null) {
            helper.fail("岩浆移除后不能继续拒绝洞口");
        }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void lavaBesideOrdinaryCutCannotLeaveASignedOffRoad(GameTestHelper helper) {
        var level = helper.getLevel();
        var chunk = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(896, 0, -896));
        level.getChunk(chunk.x, chunk.z);
        var start = new BlockPos(chunk.getMinBlockX() + 4, level.getMinBuildHeight() + 10, chunk.getMinBlockZ() + 8);
        var centers = IntStream.range(0, 7).mapToObj(start::east).toList();
        var segments = PathPostProcessor.rasterizeStations(centers, 3);
        var road = new RoadData(3, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()), List.of(), segments,
                List.of(), centers.stream().map(BlockPos::getY).toList(), 1861L, 1862L);
        for (var station : segments) {
            for (var column : station.positions()) {
                // 栅格只给出水平占地，铺面基层和岩浆口要布置在计划标高。
                var surface = column.atY(start.getY());
                level.setBlock(surface.below(), Blocks.STONE.defaultBlockState(), 2);
                level.setBlock(surface, Blocks.AIR.defaultBlockState(), 2);
            }
        }
        var edge = segments.get(3).positions().stream().max(java.util.Comparator.comparingInt(BlockPos::getZ))
                .orElseThrow().atY(start.getY());
        var inlet = edge.south();
        // 岩浆先放在路幅外，切去净空后它可直接流入同高的边缘列。
        level.setBlock(inlet, Blocks.LAVA.defaultBlockState(), 2);
        long fingerprint = RoadShardStorage.computeFingerprint(road);
        try {
            var validation = net.shiroha233.roadweaver.pathlogic.validation.FinalRoadWaterValidator.validate(
                    level, road, new net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache(), null);
            if (validation.safe() || !RoadFluidClearance.REFUSAL.equals(validation.reason())
                    || !inlet.equals(validation.collision().position())) {
                helper.fail("定稿没有识别路幅外的岩浆入口 " + inlet + " " + validation
                        + " fluid=" + level.getFluidState(inlet)
                        + " chunkNow=" + (level.getChunkSource().getChunkNow(chunk.x, chunk.z) != null));
            }
            RoadShardStorage.addRoads(level, List.of(road));
            PathFeature.replayLoadedChunk(level, chunk, 41);
            if (RoadConstructionLedger.isComplete(level, chunk, fingerprint)) {
                helper.fail("岩浆旁的未施工站不得结案为完工");
            }
            if (!level.getBlockState(edge.below()).is(Blocks.STONE)) helper.fail("岩浆旁的拒建站不应覆盖基层");
            if (!level.getBlockState(inlet).is(Blocks.LAVA)) helper.fail("铺路不应擅自移除路幅外的岩浆");
        } finally {
            RoadShardStorage.deleteRoad(level, fingerprint);
        }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void consecutiveDryPortalStationsBuildHalfBlockGrades(GameTestHelper helper) {
        var level = helper.getLevel();
        var chunk = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(512, 0, -512));
        level.getChunk(chunk.x, chunk.z);
        var start = new BlockPos(chunk.getMinBlockX() + 4, level.getMinBuildHeight() + 10, chunk.getMinBlockZ() + 7);
        var centers = IntStream.range(0, 8).mapToObj(i -> start.east(i).above(i / 2)).toList();
        var segments = PathPostProcessor.rasterizeStations(centers, 5);
        // 保留实底并留出明挖净空，整段走实际洞口施工和后续清障路径。
        for (var station : segments) {
            for (var column : station.positions()) {
                for (int y = start.getY() - 1; y < start.getY() + 3; y++) {
                    level.setBlock(new BlockPos(column.getX(), y, column.getZ()), Blocks.STONE.defaultBlockState(), 3);
                }
            }
        }
        var road = new RoadData(5, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()), segments,
                List.of(new RoadSpan(centers.getFirst(), centers.getLast(), SpanType.TUNNEL)),
                centers.stream().map(BlockPos::getY).toList(), 1651L, 1652L);
        long fingerprint = RoadShardStorage.computeFingerprint(road);
        try {
            RoadShardStorage.addRoads(level, List.of(road));
            PathFeature.replayLoadedChunk(level, chunk, 41);
            if (!RoadConstructionLedger.isComplete(level, chunk, fingerprint)) helper.fail("干洞口未完成施工");
            // 三次完整抬升都必须经过低侧底半砖，高侧仍落整块，不削薄支撑。
            for (int i = 0; i < centers.size(); i++) {
                var center = centers.get(i);
                boolean half = i % 2 == 1 && i + 1 < centers.size();
                for (int z = -1; z <= 1; z++) {
                    var pos = center.south(z);
                    var surface = level.getBlockState(pos);
                    if (!level.getBlockState(pos.below()).is(Blocks.STONE_BRICKS)
                            || (half ? !surface.is(Blocks.STONE_BRICK_SLAB)
                                || surface.getValue(SlabBlock.TYPE) != SlabType.BOTTOM : !surface.isAir())
                            || !level.isEmptyBlock(pos.above()) || !level.isEmptyBlock(pos.above(2))) {
                        helper.fail("干洞口第 " + i + " 站未按半格铺平 " + pos + " " + surface);
                    }
                }
            }
        } finally {
            RoadShardStorage.deleteRoad(level, fingerprint);
        }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void unitDiagonalInDryPortalHasAnOrthogonalHalfStep(GameTestHelper helper) {
        var level = helper.getLevel();
        var chunk = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(640, 0, -640));
        level.getChunk(chunk.x, chunk.z);
        var low = new BlockPos(chunk.getMinBlockX() + 7, level.getMinBuildHeight() + 12, chunk.getMinBlockZ() + 7);
        // 保留实机第 929..932 站的折线与坡度，复现拐角处两条投影边争用侧列。
        var centers = List.of(low.offset(-3, -1, 1), low.offset(-2, -1, 2), low.offset(-1, 0, 1), low,
                low.offset(1, 1, 1), low.offset(2, 1, 0), low.offset(3, 2, -1), low.offset(4, 2, 0));
        var segments = PathPostProcessor.rasterizeStations(centers, 5);
        for (var station : segments) {
            for (var column : station.positions()) {
                for (int y = low.getY() - 2; y < low.getY() + 2; y++) {
                    level.setBlock(new BlockPos(column.getX(), y, column.getZ()), Blocks.STONE.defaultBlockState(), 3);
                }
            }
        }
        var road = new RoadData(5, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()), segments,
                List.of(new RoadSpan(centers.getFirst(), centers.getLast(), SpanType.TUNNEL)),
                centers.stream().map(BlockPos::getY).toList(), 1661L, 1662L);
        long fingerprint = RoadShardStorage.computeFingerprint(road);
        try {
            // 完整洞壳含侧向封护列，先由夹具加载依赖，再单独验证当前块半格铺面。
            var dependencies = new java.util.LinkedHashSet<Long>();
            net.shiroha233.roadweaver.pathlogic.tunnel.TunnelConstructionFootprint.of(road)
                    .visitColumns(column -> dependencies.add(ChunkPos.asLong(column.getX() >> 4, column.getZ() >> 4)));
            for (long key : dependencies) {
                var dependency = new ChunkPos(key);
                level.getChunk(dependency.x, dependency.z);
            }
            RoadShardStorage.addRoads(level, List.of(road));
            PathFeature.replayLoadedChunk(level, chunk, 41);
            if (!RoadConstructionLedger.isComplete(level, chunk, fingerprint)) helper.fail("斜坡干洞口未完成施工");
            var knee = low.east();
            var slab = level.getBlockState(knee);
            if (!slab.is(Blocks.STONE_BRICK_SLAB) || slab.getValue(SlabBlock.TYPE) != SlabType.BOTTOM
                    || !level.isEmptyBlock(knee.above()) || !level.isEmptyBlock(knee.above(2))) {
                helper.fail("斜升一格的正交拐点缺少半砖或净空 " + knee + " " + slab);
            }
        } finally {
            RoadShardStorage.deleteRoad(level, fingerprint);
        }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void mixedDiagonalRisePavesTheIntermediateHeightAcrossChunks(GameTestHelper helper) {
        var level = helper.getLevel();
        var north = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(2176, 0, -2176));
        var south = new ChunkPos(north.x, north.z + 1);
        level.getChunk(north.x, north.z);
        level.getChunk(south.x, south.z);
        int height = level.getMinBuildHeight() + 16;
        var low = new BlockPos(north.getMinBlockX() + 8, height, south.getMinBlockZ());
        var high = low.offset(-1, 2, -2);
        // 历史 E17 的 243、244 站之间每个中间列分别由前后站持有。
        var centers = List.of(low.south(2), low.south(), low, high, high.offset(-2, -1, -2),
                high.offset(-4, -1, -4));
        var sections = new java.util.ArrayList<>(PathPostProcessor.rasterizeStations(centers, 5));
        sections.set(2, new RoadSegmentPlacement(low, List.of(low, low.east(), low.west(), low.north(), low.north().east())));
        sections.set(3, new RoadSegmentPlacement(high,
                List.of(high, high.east(), high.west(), high.south(), high.south().west())));
        for (var section : sections) {
            for (var column : section.positions()) {
                for (int y = height - 3; y <= height + 7; y++) level.setBlock(column.atY(y),
                        (y < height ? Blocks.STONE : Blocks.AIR).defaultBlockState(), 2);
            }
        }
        var road = new RoadData(5, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()), sections, List.of(),
                centers.stream().map(BlockPos::getY).toList(), 2011L, 2012L);
        long fingerprint = RoadShardStorage.computeFingerprint(road);
        try {
            RoadShardStorage.addRoads(level, List.of(road));
            PathFeature.replayLoadedChunk(level, south, 41);
            PathFeature.replayLoadedChunk(level, north, 41);
            if (!RoadConstructionLedger.isComplete(level, north, fingerprint)
                    || !RoadConstructionLedger.isComplete(level, south, fingerprint)) helper.fail("斜坡两侧区块应完工");
            var walk = List.of(low, low.north().above(), high.south().below(), high);
            for (var surface : walk) {
                if (!level.getBlockState(surface.below()).is(Blocks.STONE_BRICKS)
                        || !level.isEmptyBlock(surface) || !level.isEmptyBlock(surface.above())) {
                    helper.fail("一乘二斜坡缺少中间铺面或净空 " + surface);
                }
            }
        } finally {
            RoadShardStorage.deleteRoad(level, fingerprint);
        }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void twoDiagonalDropsFromTheMouthHaveContinuousHalfSteps(GameTestHelper helper) {
        var level = helper.getLevel();
        var east = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(768, 0, 768));
        var west = new ChunkPos(east.x - 1, east.z);
        int y = level.getMinBuildHeight() + 10;
        var mouth = new BlockPos(east.getMinBlockX() + 2, y, east.getMinBlockZ() + 5);
        var centers = List.of(mouth.offset(6, 0, -4), mouth.offset(4, 0, -3), mouth.offset(2, 0, -2),
                mouth, mouth.offset(-2, -2, 2), mouth.offset(-4, -4, 4),
                mouth.offset(-2, -4, 6), mouth.offset(0, -5, 8));
        var segments = PathPostProcessor.rasterizeStations(centers, 5);
        var chunks = new java.util.LinkedHashSet<ChunkPos>();
        for (var segment : segments) {
            for (var pos : segment.positions()) chunks.add(new ChunkPos(pos));
        }
        chunks.forEach(pos -> level.getChunk(pos.x, pos.z));
        // 起坡处铺实底，保留天然露天洞口。用斜向实档的平面关系，避免只验证手写的站点落列。
        for (var segment : segments) {
            for (var column : segment.positions()) {
                for (int h = y - 7; h < y; h++) {
                    level.setBlock(new BlockPos(column.getX(), h, column.getZ()), Blocks.STONE.defaultBlockState(), 3);
                }
            }
        }
        var road = new RoadData(5, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()), segments,
                List.of(new RoadSpan(centers.getFirst(), mouth, SpanType.TUNNEL)),
                centers.stream().map(BlockPos::getY).toList(), 1401L, 1402L);
        long fingerprint = RoadShardStorage.computeFingerprint(road);
        try {
            RoadShardStorage.addRoads(level, List.of(road));
            if (!chunks.contains(west) || !chunks.contains(east)) helper.fail("坡面夹具须跨东西区块边界");
            for (var chunk : chunks) {
                PathFeature.replayLoadedChunk(level, chunk, 41);
            }
            for (var chunk : List.of(east, west)) {
                if (!RoadConstructionLedger.isComplete(level, chunk, fingerprint)) {
                    helper.fail("跨区块洞口与坡面必须完成施工 " + chunk);
                }
            }
            int[][] walk = {{0, 0}, {-1, 0}, {-2, 0}, {-3, 0}, {-3, 1}, {-4, 1}, {-4, 2}, {-4, 3}, {-4, 4}};
            for (int i = 0; i < walk.length; i++) {
                int halfY = 2 * y - i;
                int topCell = Math.floorDiv(halfY + 1, 2) - 1;
                var pos = new BlockPos(mouth.getX() + walk[i][0], topCell, mouth.getZ() + walk[i][1]);
                var state = level.getBlockState(pos);
                boolean correct = (i & 1) == 0 ? state.is(Blocks.STONE_BRICKS)
                        : state.is(Blocks.STONE_BRICK_SLAB) && state.getValue(SlabBlock.TYPE) == SlabType.BOTTOM;
                if (!correct || IntStream.rangeClosed(1, 2).anyMatch(dy -> !level.isEmptyBlock(pos.above(dy)))) {
                    helper.fail("第 " + i + " 列的铺面或净空不满足半格步行，期望顶面 " + halfY / 2.0 + " 实际 " + state);
                }
            }
        } finally {
            RoadShardStorage.deleteRoad(level, fingerprint);
        }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void naturalRoadUsesBiomeSlabsWithoutGlobalMaterials(GameTestHelper helper) {
        var level = helper.getLevel();
        var chunk = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(-768, 0, -768));
        level.getChunk(chunk.x, chunk.z);
        var start = new BlockPos(chunk.getMinBlockX() + 4, level.getMinBuildHeight() + 8, chunk.getMinBlockZ() + 7);
        var centers = IntStream.range(0, 8).mapToObj(i -> start.east(i).above(i < 4 ? 0 : 1)).toList();
        var low = centers.get(3);
        var biome = level.getBiome(low).unwrapKey().orElseThrow().location();
        var naturalPreset = PresetService.findNaturalPresetForBiome(biome);
        if (naturalPreset == null || naturalPreset.slabMaterials().isEmpty()) helper.fail("群系夹具应有自然路半砖 " + biome);
        var segments = PathPostProcessor.rasterizeStations(centers, 3);
        for (var station : segments) {
            for (var column : station.positions()) {
                level.setBlock(new BlockPos(column.getX(), start.getY() - 1, column.getZ()), Blocks.STONE.defaultBlockState(), 3);
            }
        }
        // 只提供群系材料，正式铺路必须在存档的全局半砖列表为空时照样生成低侧半砖。
        var road = new RoadData(3, 1, List.of(), List.of(), segments, List.of(),
                centers.stream().map(BlockPos::getY).toList(), 1501L, 1502L);
        long fingerprint = RoadShardStorage.computeFingerprint(road);
        try {
            RoadShardStorage.addRoads(level, List.of(road));
            PathFeature.replayLoadedChunk(level, chunk, 41);
            var actual = level.getBlockState(low);
            if (!RoadConstructionLedger.isComplete(level, chunk, fingerprint)
                    || !(actual.getBlock() instanceof SlabBlock) || actual.getValue(SlabBlock.TYPE) != SlabType.BOTTOM
                    || !PresetService.toBlockStatesFromIdsAllowEmpty(naturalPreset.slabMaterials()).stream()
                    .anyMatch(state -> state.is(actual.getBlock()))) helper.fail("低侧应铺群系指定的底半砖，实际 " + actual);
        } finally {
            RoadShardStorage.deleteRoad(level, fingerprint);
        }
        helper.succeed();
    }
}
