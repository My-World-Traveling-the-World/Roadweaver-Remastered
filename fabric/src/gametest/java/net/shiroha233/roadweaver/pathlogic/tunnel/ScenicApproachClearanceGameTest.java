/* 文件职责：用 E17 原接入段与观景断面验证侧壳避让和必需封水冲突拒建。 */
package net.shiroha233.roadweaver.pathlogic.tunnel;

import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.worldgen.road.PathFeature;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver;
import net.shiroha233.roadweaver.persistence.RoadConstructionLedger;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;

import java.util.ArrayList;
import java.util.List;

public final class ScenicApproachClearanceGameTest implements FabricGameTest {
    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void originalE17DomeLeavesTheOrdinaryApproachOpen(GameTestHelper helper) {
        var origin = prepare(helper, 4480);
        var road = originalApproach(origin, false);
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        var level = helper.getLevel();
        var outer = List.of(origin.offset(-2, 0, -2), origin.offset(-2, 0, -3));
        var wall = origin.offset(-2, 1, -5);
        TunnelStationRoles.prepare(level, road, (x, z, roof) -> true);
        for (int round = 0; round < 2; round++) {
            var approach = road.roadSegmentList().get(2);
            var grade = SegmentPaver.planGrade(level, approach, 2, centers, profile, false, false);
            helper.assertTrue(SegmentPaver.paveSegment(level, new SegmentPaver.PaveRequest(road, approach, 2,
                centers, profile, grade, 0, road.materials(),
                road.slabMaterials(), RandomSource.create(305), ConfigService.get(), null, false, false, null)),
                    "第238站普通接入段必须实际铺成");
            level.setBlock(wall.above(), Blocks.WATER.defaultBlockState(), 2);
            RoadTunnelBuilder.processSegment(level, road, road.roadSegmentList().get(10), 10, centers, profile, plan -> {
                helper.assertTrue(plan.active() && plan.scenic() && !plan.blocked(), "第246站须经过真实观景封水入口");
                RoadTunnelBuilder.apply(level, plan);
            });
            for (var column : outer) {
                helper.assertTrue(level.getBlockState(column.below()).is(Blocks.STONE_BRICKS), "接入段原铺面必须保留");
                for (int dy = 0; dy < 2; dy++) helper.assertTrue(level.isEmptyBlock(column.above(dy)),
                        "可选外扩侧壳不能填进普通接入段净空 " + column.above(dy));
            }
            helper.assertTrue(level.getBlockState(wall.above()).getBlock()
                            instanceof net.minecraft.world.level.block.StainedGlassBlock,
                    "避让可选外扩玻璃时，承压侧墙仍须实际封水");
        }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void requiredScenicWallConflictSettlesAsUnbuilt(GameTestHelper helper) {
        var origin = prepare(helper, 4544);
        var road = originalApproach(origin, true);
        var level = helper.getLevel();
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        var masks = net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks.of(road,
                ConfigService.get().bridgeRampSegments());
        var pavement = SegmentPaver.plannedOrdinaryPavement(road, 2, centers,
                road.targetY().stream().mapToInt(Integer::intValue).toArray(), masks);
        var originalPavement = new java.util.LinkedHashMap<BlockPos, net.minecraft.world.level.block.state.BlockState>();
        for (var cell : pavement) {
            level.setBlock(cell.position(), Blocks.STONE_BRICKS.defaultBlockState(), 2);
            originalPavement.put(cell.position(), level.getBlockState(cell.position()));
        }
        helper.assertTrue(originalPavement.containsKey(origin.offset(-2, -2, -5)),
                "冲突扩列的正式普通取高比中心低一格，夹具必须按实际铺面格预铺");
        // 水格落在实际顶板外两格范围内，触发当前断面的观景封水规则。
        var overheadWater = origin.offset(-1, RoadTunnelBuilder.roofOffset() + RoadTunnelBuilder.ROCKS_ABOVE_ROOF, -9);
        level.setBlock(overheadWater, Blocks.WATER.defaultBlockState(), 2);
        var fingerprint = RoadShardStorage.computeFingerprint(road);
        boolean signs = ConfigService.get().roadAppearance().roadSignsEnabled();
        ConfigService.get().roadAppearance().setRoadSignsEnabled(false);
        try {
            var chunks = RoadShardStorage.addRoads(level, List.of(road));
            for (long key : chunks.stream().sorted().toList().reversed()) {
                var part = new ChunkPos(key);
                for (var stored : RoadShardStorage.queryChunk(level, part)) {
                    if (RoadShardStorage.computeFingerprint(stored) == fingerprint) {
                        TunnelStationRoles.prepare(level, stored, (x, z, roof) -> true);
                    }
                }
                PathFeature.replayLoadedChunk(level, part, 41);
            }
            var saved = RoadShardStorage.loadByFingerprint(level, fingerprint);
            helper.assertTrue(saved != null && saved.hasProtectedGap(), "必需封水冲突须写入真实缺口，结案仍保持未施工");
            var owner = new ChunkPos(road.roadSegmentList().get(10).middlePos());
            helper.assertTrue(!RoadConstructionLedger.isComplete(level, owner, fingerprint)
                            && RoadConstructionLedger.isSettled(level, owner, fingerprint),
                    "必需封水冲突必须经正式原因通道落为未建台账");
            for (var entry : originalPavement.entrySet()) helper.assertTrue(level.getBlockState(entry.getKey()).equals(entry.getValue()),
                    "拒建不得改掉既定普通铺面的任何实际方块 " + entry.getKey());
            helper.assertTrue(level.getBlockState(overheadWater).is(Blocks.WATER), "拒建前不能排水或默默开口");
        } finally {
            ConfigService.get().roadAppearance().setRoadSignsEnabled(signs);
            RoadShardStorage.deleteRoad(level, fingerprint);
        }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void wetLongitudinalSealCannotFillTheNextOrdinaryStation(GameTestHelper helper) {
        var origin = prepare(helper, 4608);
        var centers = List.of(origin.west(2), origin.west(), origin, origin.east(), origin.east(2));
        var stations = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
        var road = new RoadData(1, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()), List.of(), stations,
                List.of(new RoadSpan(centers.getFirst(), centers.get(2), SpanType.TUNNEL)),
                centers.stream().map(BlockPos::getY).toList(), 30571, 30572);
        var water = origin.east().above();
        helper.getLevel().setBlock(water, Blocks.WATER.defaultBlockState(), 2);
        helper.getLevel().setBlock(origin.above(RoadTunnelBuilder.roofOffset() + 1), Blocks.WATER.defaultBlockState(), 2);
        TunnelStationRoles.prepare(helper.getLevel(), road, (x, z, roof) -> true);
        RoadTunnelBuilder.processSegment(helper.getLevel(), road, stations.get(2), 2, centers,
                road.targetY().stream().mapToInt(Integer::intValue).toArray(), plan -> {
                    helper.assertTrue(plan.blocked() && "scenic-seal-conflicts-planned-road".equals(plan.refusalReason()),
                            "纵向端缘的必需四邻封水也须在落块前拒建");
                });
        helper.assertTrue(helper.getLevel().getBlockState(water).is(Blocks.WATER), "预检拒建不能写玻璃或排水");
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void wetRaisedBoreFloorCannotFillALowerOrdinaryApproach(GameTestHelper helper) {
        var origin = prepare(helper, 4672);
        var centers = List.of(origin.west(2).above(3), origin.west().above(3), origin.above(3),
                origin.east(), origin.east(2));
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int i = 0; i < centers.size(); i++) stations.add(new RoadSegmentPlacement(centers.get(i),
                i == 3 ? List.of(centers.get(i), origin) : List.of(centers.get(i))));
        var road = new RoadData(1, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()), List.of(), stations,
                List.of(new RoadSpan(centers.getFirst(), centers.get(2), SpanType.TUNNEL)),
                centers.stream().map(BlockPos::getY).toList(), 30581, 30582);
        var floor = origin.above(2);
        helper.getLevel().setBlock(floor, Blocks.WATER.defaultBlockState(), 2);
        helper.getLevel().setBlock(centers.get(2).above(RoadTunnelBuilder.roofOffset() + 1), Blocks.WATER.defaultBlockState(), 2);
        TunnelStationRoles.prepare(helper.getLevel(), road, (x, z, roof) -> true);
        RoadTunnelBuilder.processSegment(helper.getLevel(), road, stations.get(2), 2, centers,
                road.targetY().stream().mapToInt(Integer::intValue).toArray(), plan -> {
                    helper.assertTrue(plan.blocked() && "scenic-seal-conflicts-planned-road".equals(plan.refusalReason()),
                            "扩列湿底板属于必需封水，不能填进下层普通路净空");
                });
        helper.assertTrue(helper.getLevel().getBlockState(floor).is(Blocks.WATER), "拒建前不能把湿底板填成实体");
        helper.succeed();
    }

    private static BlockPos prepare(GameTestHelper helper, int offset) {
        var level = helper.getLevel();
        var chunk = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(offset, 0, offset));
        var origin = new BlockPos(chunk.getMinBlockX() + 7, level.getMinBuildHeight() + 48, chunk.getMinBlockZ() + 14);
        for (int x = chunk.x - 1; x <= chunk.x + 1; x++) for (int z = chunk.z - 1; z <= chunk.z + 1; z++) level.getChunk(x, z);
        for (var position : BlockPos.betweenClosed(origin.offset(-10, -4, -22), origin.offset(12, 18, 6))) {
            level.setBlock(position, position.getY() < origin.getY() ? Blocks.STONE.defaultBlockState()
                    : Blocks.AIR.defaultBlockState(), 2);
        }
        return origin;
    }

    private static RoadData originalApproach(BlockPos origin, boolean requiredConflict) {
        // E17 原236..249站，保留 targetY 与 middleY 不同的旧式断面提示。
        int[][] centers = {{0,0,0},{0,0,-1},{0,0,-2},{1,0,-2},{1,0,-3},{1,0,-4},{1,-1,-5},
                {1,-1,-6},{1,0,-7},{0,1,-8},{-1,1,-9},{-2,0,-10},{-3,0,-11},{-4,0,-12}};
        int[][] columns = {{2,0,0,0,1,0,-1,-1,-2,0,0,-1,-1,0},
                {1,-1,0,0,2,-1,1,0,-1,-1,0,-1,-2,-1},
                {0,-2,1,-2,0,-1,-2,-2,-1,-3,-1,-2,0,-3,-2,-3,-1,-4},
                {3,-1,2,0,2,-2,1,-1,2,-1,3,-2,1,-3,0,-2,1,-2},
                {3,-3,1,-3,2,-3,0,-4,-1,-3,1,-4,0,-3}, {2,-4,3,-4,0,-4,1,-4,-1,-4},
                {3,-5,1,-5,2,-5,-1,-5,0,-5}, { -1,-6,2,-6,3,-7,3,-6,0,-6,1,-7,1,-6,2,-7},
                {0,-7,3,-7,1,-7,2,-8,2,-7,3,-8}, {-1,-7,0,-8,1,-9,0,-7,1,-8,2,-9,-2,-7,-1,-8,0,-9,1,-10,2,-8},
                {-2,-8,-1,-9,0,-10,-1,-8,0,-9,-2,-7,1,-10},
                {-2,-8,-1,-9,0,-10,-3,-9,-2,-10,-1,-11,-2,-9,-1,-10,-3,-8,0,-11,-4,-9,-3,-10,-2,-11,-1,-12},
                {-4,-10,-3,-11,-2,-12,-3,-10,-2,-11,-4,-9,-1,-12},
                {-4,-10,-3,-11,-2,-12,-5,-11,-4,-12,-3,-13,-4,-11,-3,-12,-5,-10,-2,-13,-6,-11,-5,-12,-4,-13,-3,-14}};
        var stations = new ArrayList<RoadSegmentPlacement>();
        var profile = new ArrayList<Integer>();
        for (int i = 0; i < centers.length; i++) {
            var middle = origin.offset(centers[i][0], centers[i][1], centers[i][2]);
            var positions = new ArrayList<BlockPos>();
            for (int column = 0; column < columns[i].length; column += 2) {
                positions.add(origin.offset(columns[i][column], 0, columns[i][column + 1]).atY(0));
            }
            if (requiredConflict && i == 2) positions.add(origin.offset(-2, 0, -5).atY(0));
            stations.add(new RoadSegmentPlacement(middle, positions));
            profile.add(origin.getY() + (i == 6 || i == 13 ? -1 : i == 9 ? 1 : 0));
        }
        return new RoadData(5, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()), List.of(), stations,
                List.of(new RoadSpan(stations.get(10).middlePos(), stations.get(13).middlePos(), SpanType.TUNNEL)),
                profile, requiredConflict ? 30561 : 30551, requiredConflict ? 30562 : 30552);
    }
}
