/* 文件职责：用实际存档的弯道断面复测石砖衬砌和洞内净空。 */
package net.shiroha233.roadweaver.pathlogic.tunnel;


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

import java.util.ArrayList;
import java.util.List;

public final class TunnelLiningGameTest implements FabricGameTest {
    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void descendingPortalCurveMeetsItsSealedBore(GameTestHelper helper) {
        int[][] offsets = {{0,0,5},{0,1,5},{1,1,4},{1,2,4},{2,2,3},{2,3,3},
                {2,4,2},{2,5,2},{2,6,1},{3,6,1},{3,7,0}};
        verifyTunnelCurve(helper, offsets, false, false, 2211);
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void ascendingPortalCurveKeepsItsLowTreads(GameTestHelper helper) {
        int[][] offsets = {{0,0,0},{1,1,1},{2,2,1},{2,3,2},{3,3,2},
                {3,4,3},{3,5,3},{4,5,4},{5,6,4},{6,7,5}};
        verifyTunnelCurve(helper, offsets, true, false, 2221);
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void scenicAscendingCurveKeepsItsSealedHalfStepFloor(GameTestHelper helper) {
        int[][] offsets = {{0,0,0},{1,1,1},{2,2,1},{2,3,2},{3,3,2},
                {3,4,3},{3,5,3},{4,5,4},{5,6,4},{6,7,5}};
        verifyTunnelCurve(helper, offsets, true, true, 2241);
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void markedMountainTunnelCurveKeepsEachWholeStepFloor(GameTestHelper helper) {
        // E17 第 53～61 站，折弯时相邻断面的侧向净空不能清掉中心脚下的一阶。
        int[][] offsets = {{0,0,8},{0,-1,7},{1,-1,6},{1,-2,5},{1,-3,4},
                {1,-4,3},{2,-4,2},{2,-5,1},{2,-6,0}};
        verifyTunnelCurve(helper, offsets, false, false, 2261, true);
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void neighboringBoreKeepsTheWholeStepRoadWidthAcrossChunkRebuilds(GameTestHelper helper) {
        verifyNeighboringPavement(helper, true, 2381);
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void neighboringBoreKeepsItsPlannedHalfSlabAcrossChunkRebuilds(GameTestHelper helper) {
        verifyNeighboringPavement(helper, false, 2391);
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void scenicNeighborDriesOnlyTheExactPlannedBottomSlab(GameTestHelper helper) {
        var level = helper.getLevel();
        var chunk = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(4096, 0, 4096));
        var origin = new BlockPos(chunk.getMinBlockX() + 7, level.getMinBuildHeight() + 48, chunk.getMinBlockZ() + 9);
        for (int x = chunk.x - 1; x <= chunk.x + 1; x++) {
            for (int z = chunk.z - 1; z <= chunk.z + 1; z++) level.getChunk(x, z);
        }
        for (var position : BlockPos.betweenClosed(origin.offset(-8, -16, -12), origin.offset(10, 18, 9))) {
            level.setBlock(position, Blocks.STONE.defaultBlockState(), 2);
        }
        var road = neighboringPavementRoad(origin, false, 2401);
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        TunnelStationRoles.prepare(level, road, (x, z, roof) -> true);
        paveTunnelStation(helper, road, centers, profile, 3);
        var pavement = origin.offset(-1, 0, -1);
        var dry = level.getBlockState(pavement);
        helper.assertTrue(dry.is(Blocks.STONE_BRICK_SLAB)
                        && dry.getValue(net.minecraft.world.level.block.SlabBlock.TYPE)
                                == net.minecraft.world.level.block.state.properties.SlabType.BOTTOM,
                "必须由真实铺路器产生底半砖");
        level.setBlock(pavement, dry.setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.WATERLOGGED, true), 2);
        RoadTunnelBuilder.processSegment(level, road, road.roadSegmentList().get(4), 4, centers, profile, plan -> {
            helper.assertTrue(plan.active() && !plan.blocked() && plan.scenic(), "含水半砖须经过观景封水入口");
            RoadTunnelBuilder.apply(level, plan);
            helper.assertTrue(level.getBlockState(pavement).equals(dry) && level.getFluidState(pavement).isEmpty(),
                    "准确计划底半砖只去水，不能被扩列清掉实体");
            var wrong = List.of(Blocks.ANDESITE_SLAB.defaultBlockState(),
                    dry.setValue(net.minecraft.world.level.block.SlabBlock.TYPE,
                            net.minecraft.world.level.block.state.properties.SlabType.TOP));
            for (var state : wrong) {
                level.setBlock(pavement, state, 2);
                RoadTunnelBuilder.apply(level, plan);
                helper.assertTrue(level.isEmptyBlock(pavement), "错材料或顶半砖不属于本次定稿铺面 " + state);
            }
            var unplanned = pavement.above(2);
            level.setBlock(unplanned, dry, 2);
            RoadTunnelBuilder.apply(level, plan);
            helper.assertTrue(level.isEmptyBlock(unplanned), "非计划净空里的同材质底半砖仍须清除");
        });
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void pavementUsesTheOriginalMaterialHeightAndRebuildsItsRampCache(GameTestHelper helper) {
        var level = helper.getLevel();
        var chunk = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(4160, 0, 4160));
        var origin = new BlockPos(chunk.getMinBlockX() + 7, level.getMinBuildHeight() + 48, chunk.getMinBlockZ() + 9);
        for (int x = chunk.x - 1; x <= chunk.x + 1; x++) {
            for (int z = chunk.z - 1; z <= chunk.z + 1; z++) level.getChunk(x, z);
        }
        for (var position : BlockPos.betweenClosed(origin.offset(-8, -16, -12), origin.offset(10, 18, 9))) {
            level.setBlock(position, Blocks.STONE.defaultBlockState(), 2);
        }
        var template = neighboringPavementRoad(origin, false, 2411);
        var road = new RoadData(template.width(), 0, template.materials(), List.of(Blocks.COBBLESTONE.defaultBlockState()),
                template.roadSegmentList(), template.spans(), template.targetY(), 2411, 2412);
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        TunnelStationRoles.prepare(level, road, (x, z, roof) -> true);
        var pavement = origin.offset(-1, 0, -1);
        paveTunnelStation(helper, road, centers, profile, 3);
        helper.assertTrue(level.getBlockState(pavement).is(Blocks.COBBLESTONE),
                "现有非半砖材料配置仍须经过实际上铺分支落块");
        paveTunnelStation(helper, road, centers, profile, 4);
        helper.assertTrue(level.getBlockState(pavement).is(Blocks.COBBLESTONE),
                "准确计划的非半砖上铺不能在相邻扩列里被删除");

        var natural = new RoadData(road.width(), 1, List.of(), List.of(), road.roadSegmentList(), road.spans(),
                road.targetY(), 2421, 2422);
        var masks = net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks.of(natural,
                net.shiroha233.roadweaver.config.ConfigService.get().bridgeRampSegments());
        var cell = net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver
                .plannedTunnelPavement(natural, 3, centers, profile, masks).stream()
                .filter(c -> c.position().getY() == c.materialY() - 1).findFirst().orElseThrow();
        var observed = new java.util.concurrent.atomic.AtomicReference<BlockPos>();
        var sampled = (net.minecraft.world.level.WorldGenLevel) java.lang.reflect.Proxy.newProxyInstance(
                TunnelLiningGameTest.class.getClassLoader(), new Class<?>[]{net.minecraft.world.level.WorldGenLevel.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("getBiome")) observed.compareAndSet(null, ((BlockPos) arguments[0]).immutable());
                    return method.invoke(level, arguments);
                });
        net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver.matchesPavementCell(
                sampled, natural, cell, Blocks.STONE_BRICKS.defaultBlockState());
        helper.assertTrue(cell.materialPosition().equals(observed.get()),
                "自然路必须按原铺装surfaceY选材，不能在底板下一格重选竖向群系");

        var cfg = net.shiroha233.roadweaver.config.ConfigService.get();
        int oldRamps = cfg.bridgeRampSegments();
        try {
            var before = TunnelBoreFootprint.of(road);
            cfg.bridge().setRampSegments(oldRamps + 1);
            var after = TunnelBoreFootprint.of(road);
            helper.assertTrue(before != after && after.rampSegments() == oldRamps + 1,
                    "热改桥头范围后须重建计划铺面，不能仅按洞高复用旧缓存");
        } finally {
            cfg.bridge().setRampSegments(oldRamps);
        }
        helper.succeed();
    }

    private static void verifyNeighboringPavement(GameTestHelper helper, boolean wholeSteps, int owner) {
        var level = helper.getLevel();
        var chunk = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(wholeSteps ? 3968 : 4032, 0, 3968));
        var origin = new BlockPos(chunk.getMaxBlockX() - 1, level.getMinBuildHeight() + 48, chunk.getMinBlockZ() + 9);
        for (int x = chunk.x - 1; x <= chunk.x + 1; x++) {
            for (int z = chunk.z - 1; z <= chunk.z + 1; z++) level.getChunk(x, z);
        }
        for (var position : BlockPos.betweenClosed(origin.offset(-8, -16, -12), origin.offset(10, 18, 9))) {
            level.setBlock(position, Blocks.STONE.defaultBlockState(), 2);
        }
        var road = neighboringPavementRoad(origin, wholeSteps, owner);
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        TunnelStationRoles.prepare(level, road, (x, z, roof) -> true);
        int source = wholeSteps ? 4 : 3;
        int expanded = wholeSteps ? 8 : 4;
        var pavement = wholeSteps ? origin.offset(2, -1, 0) : origin.offset(-1, 0, -1);
        var section = PlannedSectionBuilder.plannedSection(road.roadSegmentList().get(expanded), expanded, centers, profile, 0);
        helper.assertTrue(section.interior().stream().anyMatch(p -> p.getX() == pavement.getX()
                        && p.getZ() == pavement.getZ() && !section.isRoadColumn(p)
                        && p.getY() < pavement.getY()),
                "夹具必须由较低相邻站的扩列清空真实路面格");
        paveTunnelStation(helper, road, centers, profile, source);
        var expected = level.getBlockState(pavement);
        helper.assertTrue(wholeSteps ? expected.is(Blocks.STONE_BRICKS)
                        : expected.is(Blocks.STONE_BRICK_SLAB)
                        && expected.getValue(net.minecraft.world.level.block.SlabBlock.TYPE)
                                == net.minecraft.world.level.block.state.properties.SlabType.BOTTOM,
                "源站必须通过真实铺路器先铺出预期整砖或半砖");
        level.setBlock(pavement.above(3), Blocks.STONE_BRICKS.defaultBlockState(), 2);
        paveTunnelStation(helper, road, centers, profile, expanded);
        helper.assertTrue(level.getBlockState(pavement).equals(expected), "扩列不得清掉相邻站已铺路面 " + pavement);
        helper.assertTrue(level.isEmptyBlock(pavement.above(3)), "净空中的同材料方块仍须挖除");
        level.setBlock(pavement, Blocks.AIR.defaultBlockState(), 2);
        helper.assertTrue(!TunnelBoreFootprint.of(road).preservesPavement(level, road, pavement,
                level.getBlockState(pavement)), "尚未落块的计划路面不能被当作已有实体");
        paveTunnelStation(helper, road, centers, profile, expanded);
        helper.assertTrue(level.isEmptyBlock(pavement), "反序先挖侧向净空不得凭材料补写缺块");
        paveTunnelStation(helper, road, centers, profile, source);
        long fingerprint = net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage.computeFingerprint(road);
        try {
            net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage.addRoads(level, List.of(road));
            var parts = road.roadSegmentList().stream().flatMap(s -> s.positions().stream()).map(ChunkPos::new)
                    .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));
            helper.assertTrue(parts.size() > 1, "夹具必须跨越区块边界");
            for (int pass = 0; pass < 3; pass++) {
                if (pass > 0) {
                    var ids = new java.util.LinkedHashMap<Long, java.util.Set<Long>>();
                    for (var part : parts) ids.put(part.toLong(), java.util.Set.of(fingerprint));
                    var reopened = new java.util.LinkedHashSet<Long>();
                    helper.assertTrue(net.shiroha233.roadweaver.persistence.RoadConstructionLedger
                            .revokeForReplacement(level, ids, reopened), "复建必须实际撤销施工台账");
                    net.shiroha233.roadweaver.worldgen.road.RoadWorldgenPlanCache.invalidate(level, ids.keySet());
                    net.shiroha233.roadweaver.generation.DeferredInitialRoadConstructionService
                            .onRoadStorageChanged(level, ids.keySet(), ids.keySet());
                }
                var ordered = new ArrayList<>(parts);
                if ((pass & 1) != 0) java.util.Collections.reverse(ordered);
                for (var part : ordered) {
                    for (var stored : net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage.queryChunk(level, part)) {
                        if (net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage.computeFingerprint(stored) == fingerprint) {
                            TunnelStationRoles.prepare(level, stored, (x, z, roof) -> true);
                        }
                    }
                    net.shiroha233.roadweaver.worldgen.road.PathFeature.replayLoadedChunk(level, part, 31);
                }
                helper.assertTrue(level.getBlockState(pavement).equals(expected),
                        "跨区块正序、反序与复建均须保留计划路面 pass=" + pass);
                helper.assertTrue(level.isEmptyBlock(pavement.above()) && level.isEmptyBlock(pavement.above(2)),
                        "只保留铺面体素，不能把上方岩石一起保留");
            }
        } finally {
            net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage.deleteRoad(level, fingerprint);
        }
        helper.succeed();
    }

    private static void paveTunnelStation(GameTestHelper helper, RoadData road, List<BlockPos> centers,
            int[] profile, int index) {
        var segment = road.roadSegmentList().get(index);
        RoadTunnelBuilder.processSegment(helper.getLevel(), road, segment, index, centers, profile, plan -> {
            helper.assertTrue(plan.active() && !plan.blocked(), "必须经过有效隧道施工入口 station=" + index);
            var grade = net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver.planGrade(
                    helper.getLevel(), segment, index, centers, profile, true, false);
            var refusals = new java.util.HashMap<Integer, String>();
            helper.assertTrue(net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver.paveSegment(helper.getLevel(), new net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver.PaveRequest(road, segment, index,
                centers, profile, grade, road.roadType(), road.materials(),
                road.slabMaterials(), net.minecraft.util.RandomSource.create(31), new net.shiroha233.roadweaver.config.ModConfig(), refusals, plan.portal(), plan.portal(), null)),
                    "真实铺面分支必须成功 " + refusals);
            RoadTunnelBuilder.apply(helper.getLevel(), plan);
        });
    }

    private static RoadData neighboringPavementRoad(BlockPos origin, boolean wholeSteps, int owner) {
        // E17 的 51..65 站与原始横断面，保留扩列真实落在较高路面里的局部几何。
        int[][] offsets = {{-2,4,2},{-1,3,2},{-1,2,1},{-1,1,0},{0,0,0},{0,-1,-1},{0,-2,-2},
                {0,-3,-3},{1,-4,-3},{1,-5,-4},{1,-6,-5},{2,-7,-5},{2,-8,-6},{3,-9,-6},{3,-9,-7}};
        int[][] columns = {
                {-4,1,-3,0,-3,2,-2,1,-3,1,-2,3,-2,2,-1,3},
                {-1,2,-2,2,0,3,-1,4,1,2,-1,3,0,2,0,4,1,3},
                {-1,0,-2,1,-2,0,-3,1,0,1,-1,2,-1,1,1,1,0,2},
                {-3,0,-2,-1,-3,-1,-2,-2,-1,0,-2,0,-1,-1,0,0,-1,1},
                {0,-1,-1,0,1,0,0,1,0,0,2,1,1,2,1,1,2,0},
                {-1,-2,-2,-1,0,-1,0,-2,-1,-1,2,-1,1,-1},
                {-1,-2,-2,-2,1,-2,0,-1,0,-2,2,-2,1,-1},
                {-2,-3,-1,-4,-2,-4,-1,-5,0,-3,-1,-3,0,-4,1,-3,0,-2},
                {1,-4,0,-3,2,-3,1,-2,1,-3,3,-2,2,-1,2,-2,3,-3},
                {0,-5,-1,-4,1,-4,1,-5,0,-4,3,-4,2,-3,2,-4,1,-3},
                {0,-5,1,-6,-1,-5,0,-6,2,-5,1,-4,1,-5,-1,-6,0,-7},
                {2,-5,2,-6,1,-5,3,-4,3,-5,2,-4,4,-4,3,-3},
                {2,-7,1,-6,1,-7,3,-6,2,-5,2,-6,1,-8,0,-7},
                {3,-6,3,-7,2,-6,4,-5,5,-6,4,-6,3,-5,5,-5,4,-4},
                {3,-8,2,-7,2,-8,1,-7,4,-7,3,-7,5,-7}};
        var centers = java.util.Arrays.stream(offsets).map(p -> origin.offset(p[0],
                wholeSteps ? p[1] : Math.floorDiv(p[1], 2), p[2])).toList();
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int i = 0; i < centers.size(); i++) {
            var positions = new ArrayList<BlockPos>();
            for (int column = 0; column < columns[i].length; column += 2) {
                positions.add(origin.offset(columns[i][column], 0, columns[i][column + 1]).atY(0));
            }
            stations.add(new RoadSegmentPlacement(centers.get(i), positions, wholeSteps));
        }
        return new RoadData(5, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()), stations,
                List.of(new RoadSpan(centers.getFirst(), centers.getLast(), SpanType.TUNNEL)),
                centers.stream().map(BlockPos::getY).toList(), owner, owner + 1);
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void dryBoreBelowAnOverheadWaterPocketKeepsItsSealedRoof(GameTestHelper helper) {
        var level = helper.getLevel();
        var origin = helper.absolutePos(BlockPos.ZERO).offset(3456, 0, 3456)
                .atY(level.getMinBuildHeight() + 30);
        var chunk = new ChunkPos(origin);
        for (int x = chunk.x - 1; x <= chunk.x + 1; x++) for (int z = chunk.z - 1; z <= chunk.z + 1; z++) level.getChunk(x, z);
        var centers = java.util.stream.IntStream.rangeClosed(0, 12).mapToObj(origin::east).toList();
        for (var position : BlockPos.betweenClosed(origin.offset(-4,-3,-5), origin.offset(16,14,5))) {
            level.setBlock(position, Blocks.STONE.defaultBlockState(), 2);
        }
        var stations = net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor.rasterizeStations(centers, 5);
        var heights = java.util.Collections.nCopies(centers.size(), origin.getY());
        var road = new RoadData(5, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()), List.of(), stations,
                List.of(new RoadSpan(centers.getFirst(), centers.getLast(), SpanType.TUNNEL)), heights, 2321, 2322);
        int roof = RoadTunnelBuilder.roofOffset();
        for (int x = 0; x <= 12; x++) for (int z = -3; z <= 3; z++) for (int dy = 0; dy <= roof; dy++) {
            level.setBlock(origin.offset(x,dy,z), Blocks.AIR.defaultBlockState(), 2);
        }
        for (int x = 4; x <= 8; x++) for (int z = -3; z <= 3; z++) {
            level.setBlock(origin.offset(x,roof + 1,z), Blocks.WATER.defaultBlockState(), 2);
        }
        TunnelStationRoles.prepare(level, road, (x,z,y) -> true);
        RoadTunnelBuilder.processSegment(level, road, stations.get(6), 6, centers,
                heights.stream().mapToInt(Integer::intValue).toArray(), plan -> {
                    helper.assertTrue(plan.active() && !plan.blocked() && plan.scenic(),
                            "洞内已干而顶板外仍有水时，必须保留封水角色");
                    RoadTunnelBuilder.apply(level, plan);
                });
        helper.assertTrue(level.getBlockState(centers.get(6).above(roof)).getBlock()
                        instanceof net.minecraft.world.level.block.StainedGlassBlock,
                "顶板外水囊必须有实际封水玻璃承压");
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void ascendingScenicBoreSealsWaterBelowItsExpandedFloor(GameTestHelper helper) {
        // E18 的源头在第 636 站扩列底板下一格，回灌要经过多次流体 tick 才到较低路面。
        int[][] offsets = {{0,0,0},{0,1,1},{0,2,1},{1,2,2},{2,3,2},{3,4,3},{4,5,3},{4,6,4},
                {5,6,4},{5,7,5},{5,8,5},{6,8,6},{7,9,6},{8,10,7},{9,11,7},{9,12,8},
                {10,12,8},{10,13,9},{10,14,9},{11,14,10},{11,15,10},{11,16,11},{11,17,11},
                {12,17,12},{12,18,12},{12,19,13},{13,19,13},{13,20,13},{13,21,13},{14,21,14},{14,22,14}};
        // 保留旧分片的完整横断面，重栅格化会改变扩列边界，从而漏掉这个旧档回归。
        int[][] columns = {
                {0,-1,-1,0,2,0,1,0,0,0,1,-1},
                {-2,1,1,1,0,2,0,1,-1,2,1,0,-1,1,0,0},
                {0,4,1,2,0,3,0,2,-1,3,-1,2,0,1,-2,2},
                {1,2,2,1,1,1,2,0},
                {1,4,2,3,3,2,1,3,2,2,3,1},
                {2,4,1,5,3,4,2,5,4,3,3,3,4,2},
                {5,3,3,5,4,4,4,5,5,4,5,5,6,4},
                {2,6,3,5,3,6,4,5,4,6,3,7,4,7},
                {5,5,4,6,5,6,6,5,6,6,7,6},
                {3,7,4,7,5,6,5,7,4,8,6,6,6,7,5,8},
                {3,8,4,8,5,7,5,8,4,9,6,8,5,9,5,10},
                {6,7,7,6,6,8,7,7},
                {7,9,6,10,8,8,6,9,7,8,8,7},
                {7,10,8,9,6,11,9,8,8,10,7,11,9,9},
                {8,11,9,10,10,9,9,11,10,10,10,11,11,10},
                {7,12,8,11,8,12,9,11,9,12,8,13,9,13},
                {10,11,9,12,10,12,11,11,11,12,12,12},
                {8,13,9,13,10,12,10,13,9,14,11,12,11,13,10,14},
                {8,14,9,14,10,13,10,14,9,15,11,14,10,15},
                {9,14,11,13,10,14,11,14,12,13,12,14,13,14},
                {9,15,10,15,11,15,10,16,12,15,11,16,13,15},
                {9,16,10,16,11,15,11,16,12,15,12,16,13,16},
                {9,17,10,17,11,16,11,17,10,18,12,17,11,18},
                {12,16,11,17,12,17,13,16,13,17,14,17},
                {10,18,11,18,12,17,12,18,11,19,13,17,13,18},
                {13,19,12,20,10,19,11,19,12,18,12,19,11,20},
                {13,19,14,18,13,20,14,19,15,19,13,18,12,19},
                {12,20,13,19,13,20,12,21,14,19,14,20,13,21,15,20,11,20},
                {11,21,12,21,13,20,13,21,12,22,14,21,13,22},
                {14,20,13,21,14,21,15,20,14,22,15,21,16,21},
                {12,22,13,22,14,22,13,23,15,22,14,23,16,22}};
        var level = helper.getLevel();
        var chunk = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(3712, 0, 3712));
        var origin = new BlockPos(chunk.getMinBlockX() + 2, level.getMinBuildHeight() + 30, chunk.getMinBlockZ() + 2);
        var held = new java.util.LinkedHashSet<ChunkPos>();
        for (int x = chunk.x - 1; x <= chunk.x + 1; x++) for (int z = chunk.z - 1; z <= chunk.z + 1; z++) {
            level.getChunk(x, z);
            var part = new ChunkPos(x, z);
            if (!level.getForcedChunks().contains(part.toLong())) {
                level.setChunkForced(x, z, true);
                held.add(part);
            }
        }
        boolean delayed = false;
        try {
            for (var position : BlockPos.betweenClosed(origin.offset(-5,-3,-5), origin.offset(20,25,29))) {
                level.setBlock(position, Blocks.STONE.defaultBlockState(), 2);
            }
            var centers = java.util.Arrays.stream(offsets).map(p -> origin.offset(p[0], -35, p[1])).toList();
            var heights = java.util.Arrays.stream(offsets).map(p -> origin.getY() + p[2]).toList();
            var stations = new ArrayList<RoadSegmentPlacement>();
            for (int i = 0; i < centers.size(); i++) {
                var positions = new ArrayList<BlockPos>();
                for (int j = 0; j < columns[i].length; j += 2) {
                    positions.add(origin.offset(columns[i][j], 0, columns[i][j + 1]).atY(0));
                }
                stations.add(new RoadSegmentPlacement(centers.get(i), positions));
            }
            var road = new RoadData(5, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                    List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()), stations,
                    List.of(new RoadSpan(centers.getFirst(), centers.getLast(), SpanType.TUNNEL)), heights, 2351, 2352);
            int[] profile = heights.stream().mapToInt(Integer::intValue).toArray();
            for (int i = 0; i < centers.size(); i++) {
                level.setBlock(centers.get(i).atY(profile[i] + RoadTunnelBuilder.roofOffset()),
                        Blocks.LIGHT_BLUE_STAINED_GLASS.defaultBlockState(), 2);
            }
            var section = PlannedSectionBuilder.plannedSection(stations.get(26), 26, centers, profile, 0);
            var source = origin.offset(15,12,18);
            helper.assertTrue(section.interior().contains(source.above()) && !section.isRoadColumn(source.above()),
                    "水源必须位于旧档扩列底板下，普通铺路器不会处理该列");
            level.setBlock(source, Blocks.WATER.defaultBlockState(), 2);
            var fingerprint = net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage.computeFingerprint(road);
            net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage.addRoads(level, List.of(road));
            try {
                var parts = stations.stream().flatMap(s -> s.positions().stream()).map(ChunkPos::new)
                        .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));
                for (var part : parts) for (var stored : net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage.queryChunk(level, part)) {
                    if (net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage.computeFingerprint(stored) == fingerprint) {
                        TunnelStationRoles.prepare(level, stored, (x,z,roof) -> true);
                    }
                }
                for (var part : parts) net.shiroha233.roadweaver.worldgen.road.PathFeature.replayLoadedChunk(level, part, 31);
            } finally {
                net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage.deleteRoad(level, fingerprint);
            }
            helper.assertTrue(level.getFluidState(source).isEmpty(), "扩列底板下的水源必须被实际封护 " + source);
            helper.runAfterDelay(180, () -> {
                try {
                    assertDryCurve(helper, centers, heights);
                    helper.succeed();
                } finally { held.forEach(part -> level.setChunkForced(part.x, part.z, false)); }
            });
            delayed = true;
        } finally {
            if (!delayed) held.forEach(part -> level.setChunkForced(part.x, part.z, false));
        }
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void scenicMouthSealsWaterFromTheAdjacentProtectedGap(GameTestHelper helper) {
        var level = helper.getLevel();
        var origin = helper.absolutePos(BlockPos.ZERO).offset(3840, 0, 3840)
                .atY(level.getMinBuildHeight() + 30);
        var chunk = new ChunkPos(origin);
        for (int x = chunk.x - 1; x <= chunk.x + 1; x++) for (int z = chunk.z - 1; z <= chunk.z + 1; z++) level.getChunk(x, z);
        for (var position : BlockPos.betweenClosed(origin.offset(-4,-3,-6), origin.offset(16,14,6))) {
            level.setBlock(position, Blocks.STONE.defaultBlockState(), 2);
        }
        var centers = java.util.stream.IntStream.rangeClosed(0, 12).mapToObj(origin::east).toList();
        var stations = net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor.rasterizeStations(centers, 5);
        var heights = java.util.Collections.nCopies(centers.size(), origin.getY());
        var road = new RoadData(5, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()), List.of(), stations,
                List.of(new RoadSpan(centers.getFirst(), centers.getLast(), SpanType.TUNNEL),
                        new RoadSpan(centers.getFirst(), centers.get(2), SpanType.PROTECTED_GAP)), heights, 2361, 2362);
        int roof = RoadTunnelBuilder.roofOffset();
        for (int x = 0; x <= 12; x++) for (int z = -3; z <= 3; z++) for (int dy = 0; dy < roof; dy++) {
            level.setBlock(origin.offset(x,dy,z), Blocks.AIR.defaultBlockState(), 2);
        }
        level.setBlock(centers.get(3).above(roof), Blocks.LIGHT_BLUE_STAINED_GLASS.defaultBlockState(), 2);
        var source = centers.get(2).above(2);
        level.setBlock(source, Blocks.WATER.defaultBlockState(), 2);
        helper.assertTrue(!TunnelBoreFootprint.of(road).contains(source), "夹具水源须在缺口侧，位于实际洞体之外");
        TunnelStationRoles.prepare(level, road, (x,z,y) -> true);
        RoadTunnelBuilder.processSegment(level, road, stations.get(3), 3, centers,
                heights.stream().mapToInt(Integer::intValue).toArray(), plan -> {
                    helper.assertTrue(plan.active() && !plan.blocked() && plan.scenic() && plan.portal(),
                            "必须实际经过观景洞口施工入口");
                    RoadTunnelBuilder.apply(level, plan);
                });
        helper.assertTrue(level.getBlockState(source).getBlock() instanceof net.minecraft.world.level.block.StainedGlassBlock,
                "缺口侧水源须用观景玻璃封护，不能从相邻低处流入已验收洞体");
        helper.assertTrue(level.isEmptyBlock(centers.get(3).above(2)), "封护不得堵住有效洞身的通行净空");
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void driedScenicPortalKeepsItsGlassShellOnReplay(GameTestHelper helper) {
        var level = helper.getLevel();
        var origin = helper.absolutePos(BlockPos.ZERO).offset(3584, 0, 3584)
                .atY(level.getMinBuildHeight() + 30);
        var chunk = new ChunkPos(origin);
        for (int x = chunk.x - 1; x <= chunk.x + 1; x++) for (int z = chunk.z - 1; z <= chunk.z + 1; z++) level.getChunk(x, z);
        var centers = java.util.stream.IntStream.rangeClosed(0, 12).mapToObj(origin::east).toList();
        for (var position : BlockPos.betweenClosed(origin.offset(-4,-3,-8), origin.offset(16,14,8))) {
            level.setBlock(position, Blocks.STONE.defaultBlockState(), 2);
        }
        var stations = net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor.rasterizeStations(centers, 5);
        var heights = java.util.Collections.nCopies(centers.size(), origin.getY());
        var road = new RoadData(5, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()), List.of(), stations,
                List.of(new RoadSpan(centers.getFirst(), centers.getLast(), SpanType.TUNNEL)), heights, 2341, 2342);
        int roof = RoadTunnelBuilder.roofOffset();
        for (int x = 0; x <= 12; x++) for (int z = -3; z <= 3; z++) for (int dy = 0; dy <= roof; dy++) {
            level.setBlock(origin.offset(x,dy,z), Blocks.AIR.defaultBlockState(), 2);
        }
        for (int x = 4; x <= 8; x++) for (int z = -3; z <= 3; z++) {
            level.setBlock(origin.offset(x,roof + 1,z), Blocks.WATER.defaultBlockState(), 2);
        }
        TunnelStationRoles.prepare(level, road, (x,z,y) -> true);
        int[] profile = heights.stream().mapToInt(Integer::intValue).toArray();
        RoadTunnelBuilder.processSegment(level, road, stations.get(6), 6, centers, profile,
                plan -> RoadTunnelBuilder.apply(level, plan));
        for (var position : BlockPos.betweenClosed(origin.offset(-4,0,-8), origin.offset(16,14,8))) {
            if (level.getFluidState(position).is(net.minecraft.tags.FluidTags.WATER)) {
                level.setBlock(position, Blocks.AIR.defaultBlockState(), 2);
            }
        }
        var section = PlannedSectionBuilder.plannedSection(stations.get(6), 6, centers, profile, 0);
        helper.assertTrue(!ScenicDomeBuilder.containsWater(level, section.interior())
                        && !ScenicDomeBuilder.containsWater(level, section.walls()), "复建夹具应已无近处水");
        helper.assertTrue(level.getBlockState(centers.get(6).above(roof)).getBlock()
                instanceof net.minecraft.world.level.block.StainedGlassBlock, "首轮必须实际铺出封水顶板");
        RoadTunnelBuilder.processSegment(level, road, stations.get(6), 6, centers, profile, plan -> {
            helper.assertTrue(plan.active() && !plan.blocked() && plan.scenic(), "已排干的观景壳复建不能退成开放洞口");
            RoadTunnelBuilder.apply(level, plan);
        });
        helper.assertTrue(level.getBlockState(centers.get(6).above(roof)).getBlock()
                instanceof net.minecraft.world.level.block.StainedGlassBlock, "复建必须保留实际封水顶板");
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void scenicLateralClearanceLeavesNoFloorLevelWaterSource(GameTestHelper helper) {
        var level = helper.getLevel();
        var origin = helper.absolutePos(BlockPos.ZERO).offset(3520, 0, 3520)
                .atY(level.getMinBuildHeight() + 30);
        var chunk = new ChunkPos(origin);
        var held = new java.util.LinkedHashSet<ChunkPos>();
        for (int x = chunk.x - 1; x <= chunk.x + 1; x++) for (int z = chunk.z - 1; z <= chunk.z + 1; z++) {
            level.getChunk(x, z);
            var part = new ChunkPos(x, z);
            if (!level.getForcedChunks().contains(part.toLong())) {
                level.setChunkForced(x, z, true);
                held.add(part);
            }
        }
        boolean delayed = false;
        try {
            for (var position : BlockPos.betweenClosed(origin.offset(-4,-3,-6), origin.offset(16,14,6))) {
                level.setBlock(position, Blocks.STONE.defaultBlockState(), 2);
            }
            var centers = java.util.stream.IntStream.rangeClosed(0, 12).mapToObj(origin::east).toList();
            var stations = net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor.rasterizeStations(centers, 5);
            var heights = java.util.Collections.nCopies(centers.size(), origin.getY());
            var road = new RoadData(5, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()), List.of(), stations,
                    List.of(new RoadSpan(centers.getFirst(), centers.getLast(), SpanType.TUNNEL)), heights, 2331, 2332);
            int[] profile = heights.stream().mapToInt(Integer::intValue).toArray();
            var section = PlannedSectionBuilder.plannedSection(stations.get(6), 6, centers, profile, 0);
            var side = section.interior().stream().filter(p -> !section.isRoadColumn(p)).findFirst().orElseThrow();
            for (var station : stations) for (var column : station.positions()) {
                level.setBlock(column.atY(origin.getY()).below(), Blocks.STONE_BRICKS.defaultBlockState(), 2);
                for (int dy = 0; dy <= RoadTunnelBuilder.roofOffset(); dy++) level.setBlock(column.atY(origin.getY() + dy), Blocks.AIR.defaultBlockState(), 2);
            }
            level.setBlock(side, Blocks.WATER.defaultBlockState(), 2);
            var wetSlab = centers.get(6);
            level.setBlock(wetSlab, Blocks.STONE_BRICK_SLAB.defaultBlockState()
                    .setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.WATERLOGGED, true), 2);
            TunnelStationRoles.prepare(level, road, (x,z,y) -> true);
            RoadTunnelBuilder.processSegment(level, road, stations.get(6), 6, centers, profile, plan -> {
                helper.assertTrue(plan.scenic() && plan.active() && !plan.blocked(), "夹具必须实际进入封水施工");
                RoadTunnelBuilder.apply(level, plan);
            });
            helper.assertTrue(level.getFluidState(side).isEmpty(), "扩出的洞内底列残留水源 " + side);
            helper.assertTrue(level.getBlockState(wetSlab).is(Blocks.STONE_BRICK_SLAB)
                            && level.getFluidState(wetSlab).isEmpty(), "含水半砖排水后必须保留实际脚面");
            helper.runAfterDelay(80, () -> {
                try {
                    assertDryCurve(helper, centers, heights);
                    helper.succeed();
                } finally { held.forEach(part -> level.setChunkForced(part.x, part.z, false)); }
            });
            delayed = true;
        } finally {
            if (!delayed) held.forEach(part -> level.setChunkForced(part.x, part.z, false));
        }
    }

    private static void verifyTunnelCurve(GameTestHelper helper, int[][] offsets, boolean allPortals, boolean wet, int owner) {
        verifyTunnelCurve(helper, offsets, allPortals, wet, owner, false);
    }

    private static void verifyTunnelCurve(GameTestHelper helper, int[][] offsets, boolean allPortals, boolean wet,
                                          int owner, boolean wholeSteps) {
        var level = helper.getLevel();
        int distance = wholeSteps ? 3264 : wet ? 3200 : allPortals ? 3136 : 3072;
        var chunk = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(distance, 0, distance));
        var origin = new BlockPos(chunk.getMaxBlockX() - 3, level.getMinBuildHeight() + 30, chunk.getMinBlockZ() + 6);
        var centers = java.util.Arrays.stream(offsets).map(p -> origin.offset(p[0], -35, p[1])).toList();
        var heights = java.util.Arrays.stream(offsets).map(p -> origin.getY() + p[2]).toList();
        for (int x = chunk.x - 1; x <= chunk.x + 1; x++) {
            for (int z = chunk.z - 1; z <= chunk.z + 1; z++) level.getChunk(x,z);
        }
        for (int x = -7; x <= 11; x++) for (int z = -13; z <= 15; z++) {
            for (int y = -3; y <= 16; y++) level.setBlock(origin.offset(x,y,z),
                    (wet && y >= 0 && z >= 2 && z <= 5 ? Blocks.WATER : Blocks.STONE).defaultBlockState(), 2);
        }
        var stations = net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor.rasterizeStations(centers, 5).stream()
                .map(s -> new RoadSegmentPlacement(s.middlePos(), s.positions(), wholeSteps)).toList();
        var road = new RoadData(5, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()), stations,
                List.of(new RoadSpan(centers.getFirst(), centers.getLast(), SpanType.TUNNEL)), heights, owner, owner + 1);
        long fingerprint = net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage.computeFingerprint(road);
        var held = new java.util.LinkedHashSet<ChunkPos>();
        if (wet) for (int x = chunk.x - 1; x <= chunk.x + 1; x++) for (int z = chunk.z - 1; z <= chunk.z + 1; z++) {
            var part = new ChunkPos(x, z);
            if (!level.getForcedChunks().contains(part.toLong())) {
                level.setChunkForced(x, z, true);
                held.add(part);
            }
        }
        boolean delayed = false;
        try {
            net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage.addRoads(level, List.of(road));
            var chunks = stations.stream().flatMap(s -> s.positions().stream()).map(ChunkPos::new)
                    .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));
            for (var part : chunks) for (var stored : net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage.queryChunk(level, part)) {
                if (net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage.computeFingerprint(stored) == fingerprint) {
                    TunnelStationRoles.prepare(level, stored, (x,z,roof) -> allPortals || roof >= origin.getY() + 9);
                }
            }
            for (var part : chunks) net.shiroha233.roadweaver.worldgen.road.PathFeature.replayLoadedChunk(level, part, 31);
            if (wholeSteps) for (int i = 0; i < centers.size(); i++) {
                var surface = centers.get(i).atY(heights.get(i));
                helper.assertTrue(level.getBlockState(surface.below()).is(Blocks.STONE_BRICKS)
                                && level.isEmptyBlock(surface) && level.isEmptyBlock(surface.above())
                                && level.isEmptyBlock(surface.above(2)),
                        "整格坡中心必须保留定稿路底和跳跃净空 station=" + i + " pos=" + surface);
            }
            var result = net.shiroha233.roadweaver.gametest.RoadWalkability.walk(level, List.of(road),
                    centers.getFirst().atY(heights.getFirst()), centers.getLast().atY(heights.getLast()), wholeSteps);
            helper.assertTrue(result.reached(), "洞口弯道和洞身应按已定稿步高连续 " + result);
            assertDryCurve(helper, centers, heights);
            if (wet) {
                // 刚挖出的空气要经过流体 tick 后再验，才能抓住玻璃壳缺顶造成的回灌。
                helper.runAfterDelay(80, () -> {
                    try {
                        assertDryCurve(helper, centers, heights);
                        // 洞内排干后再次处理相邻断面，也必须识别顶板外的水压并保留封水壳。
                        RoadTunnelBuilder.processSegment(level, road, stations.get(5), 5, centers,
                                heights.stream().mapToInt(Integer::intValue).toArray(), plan ->
                                        helper.assertTrue(plan.scenic(), "排干的水下断面不能退成开放洞口"));
                        helper.succeed();
                    } finally { held.forEach(part -> level.setChunkForced(part.x, part.z, false)); }
                });
                delayed = true;
            } else {
                helper.succeed();
            }
        } finally {
            net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage.deleteRoad(level,fingerprint);
            if (!delayed) held.forEach(part -> level.setChunkForced(part.x, part.z, false));
        }
    }

    private static void assertDryCurve(GameTestHelper helper, List<BlockPos> centers, List<Integer> heights) {
        for (int i = 0; i < centers.size(); i++) for (int dy = 0; dy < 3; dy++) {
            var position = centers.get(i).atY(heights.get(i) + dy);
            helper.assertTrue(helper.getLevel().getFluidState(position).isEmpty(),
                    "封水断面经过流体 tick 后应保持干燥 station=" + i + " pos=" + position);
        }
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void sealedDryTunnelKeepsHalfStepTreadsAcrossChunks(GameTestHelper helper) {
        var level = helper.getLevel();
        var origin = helper.absolutePos(BlockPos.ZERO).offset(2816, 0, 2816)
                .atY(level.getMinBuildHeight() + 30);
        var centers = java.util.stream.IntStream.rangeClosed(0, 40)
                .mapToObj(i -> origin.offset(i, i / 2, Math.round(i * .4f))).toList();
        for (var chunk : java.util.stream.IntStream.rangeClosed(-1, 3)
                .mapToObj(i -> new ChunkPos(origin.east(i * 16))).toList()) {
            for (int z = chunk.z - 1; z <= chunk.z + 2; z++) level.getChunk(chunk.x, z);
        }
        for (int x = -6; x <= 46; x++) for (int z = -8; z <= 24; z++) {
            for (int y = -2; y <= 30; y++) {
                level.setBlock(origin.offset(x, y, z), Blocks.STONE.defaultBlockState(), 2);
            }
        }
        var stations = net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor.rasterizeStations(centers, 5);
        var road = new RoadData(5, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()), stations,
                List.of(new RoadSpan(stations.getFirst().middlePos(), stations.getLast().middlePos(), SpanType.TUNNEL)),
                stations.stream().map(s -> s.middlePos().getY()).toList(), 2191, 2192);
        long fingerprint = net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage.computeFingerprint(road);
        try {
            TunnelStationRoles.prepare(level, road, (x, z, roof) -> false);
            helper.assertTrue(!TunnelStationRoles.isPortal(level, road,
                    stations.stream().map(RoadSegmentPlacement::middlePos).toList(),
                    road.targetY().stream().mapToInt(Integer::intValue).toArray(), 20, 0, stations.size() - 1),
                    "夹具中段必须是封闭洞身");
            net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage.addRoads(level, List.of(road));
            var chunks = new java.util.LinkedHashSet<ChunkPos>();
            for (var station : stations) for (var p : station.positions()) chunks.add(new ChunkPos(p));
            // 存储冻结了 RoadData 实例，角色缓存要预热实际施工读取的那份道路。
            for (var chunk : chunks) {
                for (var stored : net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage.queryChunk(level, chunk)) {
                    if (net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage.computeFingerprint(stored) == fingerprint) {
                        TunnelStationRoles.prepare(level, stored, (x, z, roof) -> false);
                    }
                }
            }
            var reverse = new ArrayList<>(chunks);
            java.util.Collections.reverse(reverse);
            for (var chunk : reverse) net.shiroha233.roadweaver.worldgen.road.PathFeature.replayLoadedChunk(level, chunk, 31);
            var result = net.shiroha233.roadweaver.gametest.RoadWalkability.walk(level, List.of(road),
                    centers.getFirst(), centers.getLast());
            helper.assertTrue(result.reached(), "洞身必须半格连续通行 " + result);
        } finally {
            net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage.deleteRoad(level, fingerprint);
        }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 300)
    public void ordinaryCliffRoadCutsIntoTheMountainAndBuildsItsOpenGallery(GameTestHelper helper) {
        var level = helper.getLevel();
        var chunk = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(2496, 0, 2496));
        for (int x = chunk.x; x <= chunk.x + 4; x++) {
            for (int z = chunk.z - 1; z <= chunk.z + 1; z++) level.getChunk(x, z);
        }
        int y = level.getSeaLevel() + 48;
        var origin = new BlockPos(chunk.getMinBlockX() + 3, y, chunk.getMinBlockZ() + 8);
        var centers = java.util.stream.IntStream.range(0, 60).mapToObj(origin::east).toList();
        for (int i = 0; i < centers.size(); i++) for (int z = -10; z <= 6; z++) {
            int height = i < 20 || i > 40 ? 0 : z <= -3 ? 2 : z < 0 ? 0 : -9;
            for (int dy = -12; dy <= 14; dy++) {
                level.setBlock(centers.get(i).offset(0, dy, z),
                        (dy < height ? Blocks.STONE : Blocks.AIR).defaultBlockState(), 2);
            }
        }
        var placements = net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor.rasterizeStations(centers, 5);
        var road = new RoadData(5, 0, List.of(Blocks.POLISHED_ANDESITE.defaultBlockState()), List.of(), placements,
                List.of(), java.util.Collections.nCopies(60, y), 127L, 128L);
        var selected = DryRoadCutFinalizer.repairSideFill(road, 20, 40, 30, 4,
                columns -> column -> level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE,
                        column.getX(), column.getZ()), candidate -> true);
        helper.assertTrue(selected != road && selected.roadSegmentList().get(30).middlePos().getZ() == origin.getZ() - 3,
                "应从普通路向山内切三格，不能继续在崖外填九格");
        var moved = selected.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] profile = selected.targetY().stream().mapToInt(Integer::intValue).toArray();
        var cfg = new net.shiroha233.roadweaver.config.ModConfig();
        for (int i = 20; i <= 40; i++) {
            int station = i;
            var segment = selected.roadSegmentList().get(i);
            RoadTunnelBuilder.processSegment(level, selected, segment, i, moved, profile, plan -> {
                helper.assertTrue(plan.halfOpen() && !plan.blocked() && !plan.portal(), "挂壁站必须按已定稿断面施工");
                var grade = net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver.planGrade(
                        level, segment, station, moved, profile, true, false);
                var refusals = new java.util.HashMap<Integer, String>();
                helper.assertTrue(net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver.paveSegment(level, new net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver.PaveRequest(selected, segment, station,
                moved, profile, grade, 0, selected.materials(),
                List.of(), net.minecraft.util.RandomSource.create(5), cfg, refusals, false, false, null)), "路幅必须实际落块 " + refusals);
                RoadTunnelBuilder.apply(level, plan);
            });
            for (var column : segment.positions()) {
                var surface = column.atY(y);
                helper.assertTrue(level.getBlockState(surface.below()).is(Blocks.POLISHED_ANDESITE)
                        && level.getBlockState(surface.above(RoadTunnelBuilder.roofOffset())).is(Blocks.STONE_BRICKS),
                        "整幅路底和人工顶板必须连续");
                for (int dy = 0; dy < 3; dy++) helper.assertTrue(level.isEmptyBlock(surface.above(dy)), "路幅净空应通畅");
            }
        }
        var middle = moved.get(30);
        helper.assertTrue(level.getBlockState(middle.north(4)).is(Blocks.STONE_BRICKS)
                && level.isEmptyBlock(middle.south(4)), "靠山侧封壁，临崖侧敞开");
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void dryShelfKeepsOneSideOpenUnderTheRoof(GameTestHelper helper) {
        var level = helper.getLevel();
        var chunk = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(1664, 0, 1664));
        level.getChunk(chunk.x, chunk.z);
        var origin = new BlockPos(chunk.getMinBlockX() + 4, level.getMinBuildHeight() + 40, chunk.getMinBlockZ() + 7);
        int roof = RoadTunnelBuilder.roofOffset();
        var centers = new ArrayList<BlockPos>();
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int i = 0; i < 8; i++) {
            var center = origin.east(i);
            centers.add(center);
            stations.add(new RoadSegmentPlacement(center, List.of(center.north(), center, center.south())));
            // 山在北，临崖侧在南。整路幅在同一岩基上，只有山侧有足够的自然覆土。
            for (int z = -4; z <= 4; z++) {
                int top = z <= -2 ? roof + 3 : z <= 1 ? -1 : -4;
                for (int dy = -5; dy <= roof + 3; dy++) {
                    level.setBlock(center.south(z).above(dy),
                            (dy <= top ? Blocks.STONE : Blocks.AIR).defaultBlockState(), 2);
                }
            }
        }
        var heights = java.util.Collections.nCopies(centers.size(), origin.getY());
        var road = new RoadData(3, 0, List.of(Blocks.POLISHED_ANDESITE.defaultBlockState()), List.of(), stations,
                List.of(new RoadSpan(centers.getFirst(), centers.getLast(), SpanType.TUNNEL)), heights, 73L, 74L);
        var choice = DryRoadCutFinalizer.preferHalfOpen(road,
                column -> level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE,
                        column.getX(), column.getZ()), candidate -> null);
        int i = 3;
        var center = centers.get(i);
        var station = choice.roadSegmentList().get(i);
        if (choice == road || station.openTunnelSide() != 1
                || choice.roadSegmentList().getFirst().openTunnelSide() != 0) {
            helper.fail("只应定稿中间连续的北靠山南向敞开断面");
        }
        RoadTunnelBuilder.processSegment(level, choice, station, i, centers,
                heights.stream().mapToInt(Integer::intValue).toArray(), plan -> {
                    if (!plan.halfOpen() || plan.blocked() || plan.portal()) helper.fail("定稿应进入半开放施工");
                    RoadTunnelBuilder.apply(level, plan);
                });
        for (int z = -1; z <= 1; z++) {
            var column = center.south(z);
            if (!level.getBlockState(column.above(roof)).is(Blocks.STONE_BRICKS)
                    || !level.getBlockState(column.below()).is(Blocks.STONE)) helper.fail("整幅顶部和路基必须保留");
            for (int dy = 0; dy <= 3; dy++) {
                if (!level.isEmptyBlock(column.above(dy))) helper.fail("路幅净空被侧墙截断");
            }
        }
        if (!level.getBlockState(center.north(3)).is(Blocks.STONE_BRICKS)
                || !level.isEmptyBlock(center.south(3)) || !level.isEmptyBlock(center.south(3).above())) {
            helper.fail("靠山侧铺砖，临崖侧保持敞开");
        }
        helper.succeed();
    }

    // 从同种子 0.9.173 存档提取站 345..359，以第 349 站为坐标原点。
    private static final int[][] CENTERS = {
        {0, 2, -4}, {0, 1, -3}, {0, 1, -2}, {0, 0, -1}, {0, 0, 0}, {0, -1, 1},
        {0, -1, 2}, {0, -2, 3}, {1, -2, 3}, {1, -3, 4}, {3, -3, 4},
        {4, -4, 3}, {6, -4, 5}, {8, -5, 7}, {10, -5, 9}
    };
    private static final int[][] TURN_FOOTPRINTS = {
        {-2,0, -1,0, 0,-1, 0,0, 1,-1, 1,0, 2,0},
        {-2,0, -1,0, -2,1, 0,-1, 0,0, -1,1, 1,0, 0,1, -1,2},
        {0,-1, 1,-2, 0,0, 1,-1, 0,1, 1,0},
        {0,2, -2,1, -1,0, -1,1, 0,0, 0,1, 1,0, -1,2},
        {-1,1, 0,0, -1,2, 0,1, 0,2, 1,1, -1,-2, 0,-2, -1,-1, -1,0, 0,-1},
        {0,0, 1,-1, 0,1, 1,0, 2,-1, -1,-2, -1,-1, 0,-2, -1,0, 0,-1, 1,-2},
        {-1,-1, 0,-2, -2,0, -2,1, -1,0, 0,-1, 1,-2, -1,1, 0,0, 1,-1, -1,2, 0,1, 1,0, 2,-1},
        {-2,0, -1,-1, 0,-2, -1,0, 0,-1, -2,1, 1,-2, -1,1, 0,0, 1,-1, -1,2, 0,1, 1,0, 2,-1}
    };

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void turningLiningPreservesRealTunnelHeadroom(GameTestHelper helper) {
        var level = helper.getLevel();
        // 人工岩壳会改变区块高度图，需要与同批施工用例隔开。
        var chunk = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(512, 0, 512));
        int x = chunk.getMinBlockX() + 8;
        int z = chunk.getMinBlockZ() + 8;
        BlockPos origin = new BlockPos(x, level.getMinBuildHeight() + 40, z);
        var centers = new ArrayList<BlockPos>();
        var segments = new ArrayList<RoadSegmentPlacement>();
        for (int i = 0; i < CENTERS.length; i++) {
            var offset = CENTERS[i];
            BlockPos center = origin.offset(offset[0], offset[1], offset[2]);
            centers.add(center);
            var offsetPairs = i < 6 ? new int[]{-2,0, -1,0, 0,0, 1,0, 2,0}
                    : TURN_FOOTPRINTS[Math.min(i - 6, TURN_FOOTPRINTS.length - 1)];
            var columns = new ArrayList<BlockPos>();
            for (int j = 0; j < offsetPairs.length; j += 2) {
                columns.add(center.offset(offsetPairs[j], 0, offsetPairs[j + 1]));
            }
            segments.add(new RoadSegmentPlacement(center, columns));
        }
        var profile = centers.stream().map(BlockPos::getY).toList();
        var span = new RoadSpan(centers.getFirst(), centers.getLast(), SpanType.TUNNEL);
        var pavement = Blocks.POLISHED_ANDESITE.defaultBlockState();
        var road = new RoadData(5, 0, List.of(pavement), List.of(), segments, List.of(span), profile, 31L, 42L);
        int[] heights = profile.stream().mapToInt(Integer::intValue).toArray();

        for (boolean reverse : new boolean[]{false, true}) {
            // 超平坦的原始地面很低。在有效世界高度布置实档已确认的封闭断面和可开凿石壳。
            for (var block : BlockPos.betweenClosed(origin.offset(-6, -7, -7), origin.offset(15, 10, 14))) {
                level.setBlock(block, Blocks.STONE.defaultBlockState(), 2);
            }
            for (int i : List.of(4, 6, 8)) {
                // 铺路已把中心顶面清到地板，随后衬砌不得把已交付的净空和地板盖掉。
                level.setBlock(centers.get(i).below(), pavement, 2);
                level.setBlock(centers.get(i), Blocks.AIR.defaultBlockState(), 2);
            }
            for (int k = 1; k < CENTERS.length - 1; k++) {
                int index = reverse ? CENTERS.length - 1 - k : k;
                var section = PlannedSectionBuilder.plannedSection(segments.get(index), index, centers, heights, 0);
                RoadTunnelBuilder.apply(level, new TunnelPlan(section.interior(), section.walls(), null,
                        false, road, false, false, false, false, false));
            }
            for (int i : List.of(4, 6, 8)) {
                BlockPos center = centers.get(i);
                if (!level.getBlockState(center.below()).is(Blocks.POLISHED_ANDESITE)) {
                    helper.fail("弯道地板被改写，站 " + (345 + i));
                }
                for (int head = 0; head < 3; head++) {
                    if (!level.getBlockState(center.above(head)).isAir()) {
                        helper.fail("侧墙堵住通行净空，站 " + (345 + i) + " 高度偏移 " + head);
                    }
                }
            }
            if (!level.getBlockState(origin.west(4)).is(Blocks.STONE_BRICKS)
                    || !level.getBlockState(origin.above(RoadTunnelBuilder.roofOffset())).is(Blocks.STONE_BRICKS)) {
                helper.fail("直线段必须保留侧墙与洞顶");
            }
        }
        helper.succeed();
    }
}
