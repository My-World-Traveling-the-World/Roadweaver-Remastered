/* 文件职责：用加载区块的真实岩浆验证定稿绕行。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.worldgen.road.PathFeature;
import net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.construction.RoadFluidClearance;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver;
import net.shiroha233.roadweaver.pathlogic.construction.LoadedRoadFluids;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.pathlogic.tunnel.RoadTunnelBuilder;
import net.shiroha233.roadweaver.pathlogic.tunnel.TunnelStationRoles;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadWaterValidator;
import net.shiroha233.roadweaver.persistence.RoadConstructionLedger;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;

public final class LoadedFluidRoadRepairGameTest implements FabricGameTest {
    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void serverSnapshotWaitPumpsTheTasksReturnedByItsWorker(GameTestHelper helper) {
        var server = helper.getLevel().getServer();
        var finished = new CompletableFuture<Void>().orTimeout(5, java.util.concurrent.TimeUnit.SECONDS);
        var worker = new Thread(() -> server.execute(() -> {
            if (server.isSameThread()) finished.complete(null);
            else finished.completeExceptionally(new AssertionError("快照回调须在服务端处理"));
        }), "roadweaver-snapshot-wait-test");
        worker.start();
        try {
            net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps.awaitPlanningSnapshot(finished, server);
        } catch (RuntimeException failure) {
            helper.fail("服务端等待快照时未处理后台回投任务 " + failure);
        }
        helper.assertTrue(finished.isDone() && !finished.isCompletedExceptionally(), "快照回投必须完成后才能继续终验");
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void coveredWaterNearTheRoadIsPlannedBeforePaving(GameTestHelper helper) {
        var level = helper.getLevel();
        var chunk = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(20000, 0, -20000));
        level.getChunk(chunk.x, chunk.z);
        level.getChunk(chunk.x + 1, chunk.z);
        // 后台会分多次向服务端取快照，夹具区块须保留到整次校验结束。
        level.setChunkForced(chunk.x, chunk.z, true);
        level.setChunkForced(chunk.x + 1, chunk.z, true);
        int y = level.getSeaLevel() + 48;
        var origin = new BlockPos(chunk.getMinBlockX() + 2, y, chunk.getMinBlockZ() + 7);
        var centers = IntStream.range(0, 26).mapToObj(origin::east).toList();
        var road = new RoadData(3, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()), List.of(),
                PathPostProcessor.rasterizeStations(centers, 3), List.of(), centers.stream().map(BlockPos::getY).toList(),
                2071L, 2072L);
        var column = centers.get(13).north();
        level.setBlock(column.below(2), Blocks.STONE.defaultBlockState(), 2);
        level.setBlock(column.below(), Blocks.WATER.defaultBlockState(), 2);
        level.setBlock(column, Blocks.STONE.defaultBlockState(), 2);
        for (var side : Direction.Plane.HORIZONTAL) level.setBlock(column.below().relative(side), Blocks.GLASS.defaultBlockState(), 2);
        var future = CompletableFuture.supplyAsync(() -> {
            var cache = new TerrainSamplingCache();
            var failure = FinalRoadWaterValidator.validate(level, road, cache, null);
            if (failure.safe() || !FinalRoadWaterValidator.LOADED_SURFACE_WATER.equals(failure.collision().source())) {
                throw new AssertionError("上方旧路面不能遮住脚下水柱 " + failure);
            }
            var probe = FinalRoadWaterValidator.loadedWaterProbe(level, road);
            var water = probe.at(column.getX(), y, column.getZ());
            if (!water.water() || water.surfaceY() != y) throw new AssertionError("须读取道路这一层的水 " + water);
            var candidate = CulvertPlanner.crossObserved(road, 6, 1, 4, probe);
            if (!candidate.changed() || candidate.road().targetY().get(13) != y + 2
                    || !FinalRoadWaterValidator.validate(level, candidate.road(), cache, null).safe()) {
                throw new AssertionError("被覆盖的水体也须先定稿跨越 " + candidate.runs());
            }
            return candidate.road();
        });
        helper.startSequence().thenWaitUntil(() -> helper.assertTrue(future.isDone(), "等待下层水规划"))
                .thenExecute(() -> {
                    try {
                        RoadData candidate;
                        try { candidate = future.join(); }
                        catch (java.util.concurrent.CompletionException failure) {
                            helper.fail("下层水规划失败 " + failure.getCause());
                            return;
                        }
                        var profile = candidate.targetY().stream().mapToInt(Integer::intValue).toArray();
                        var segment = candidate.roadSegmentList().get(13);
                        var grade = SegmentPaver.planGrade(level, segment, 13, centers, profile, false, true);
                        var refusals = new java.util.HashMap<Integer, String>();
                        helper.assertTrue(SegmentPaver.paveSegment(level, new SegmentPaver.PaveRequest(candidate, segment, 13,
                centers, profile, grade, 0, candidate.materials(),
                List.of(), net.minecraft.util.RandomSource.create(7), new ModConfig(), refusals, false, false, null)), "按新定稿铺装应成功 " + refusals);
                        helper.assertTrue(level.getBlockState(column.above()).is(Blocks.STONE_BRICKS)
                                && level.getBlockState(column.below()).is(Blocks.WATER), "路底保留过水净空且不填掉原水槽");
                    } finally {
                        level.setChunkForced(chunk.x, chunk.z, false);
                        level.setChunkForced(chunk.x + 1, chunk.z, false);
                    }
                }).thenSucceed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void oneColumnKeepsSeparateWaterBodiesForDifferentRoadHeights(GameTestHelper helper) {
        var level = helper.getLevel();
        var chunk = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(22048, 0, -22048));
        level.getChunk(chunk.x, chunk.z);
        var column = new BlockPos(chunk.getMinBlockX() + 7, level.getSeaLevel() + 48, chunk.getMinBlockZ() + 7);
        for (int dy : new int[]{-1, 27}) {
            var water = column.above(dy);
            level.setBlock(water.below(), Blocks.STONE.defaultBlockState(), 2);
            level.setBlock(water, Blocks.WATER.defaultBlockState(), 2);
            for (var side : Direction.Plane.HORIZONTAL) level.setBlock(water.relative(side), Blocks.GLASS.defaultBlockState(), 2);
        }
        level.setBlock(column, Blocks.STONE.defaultBlockState(), 2);
        var probes = List.of(column, column.above(28), column.above(14));
        var snapshot = LoadedRoadFluids.capture(level, probes, probes.stream().map(BlockPos::getY).toList(), 4, false, true, 4);
        // 水面统一取最高水格上方的首个空气格。
        var low = snapshot.surfaceWater(column.getX(), column.getY(), column.getZ());
        var high = snapshot.surfaceWater(column.getX(), column.getY() + 28, column.getZ());
        helper.assertTrue(low != null && low.surfaceY() == column.getY(), "下层读取被覆盖的局部水体");
        helper.assertTrue(high != null && high.surfaceY() == column.getY() + 28, "上层读取自己的水体");
        helper.assertTrue(snapshot.surfaceWater(column.getX(), column.getY() + 14, column.getZ()) == null,
                "有岩层隔开的上层水面不能压到中间旱路");
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 300)
    public void stackedTunnelLegsKeepBothDecksHeadroomAndTheRockBetween(GameTestHelper helper) {
        var level = helper.getLevel();
        var chunk = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(14624, 0, -14624));
        for (int x = chunk.x - 1; x <= chunk.x + 4; x++) {
            for (int z = chunk.z - 1; z <= chunk.z + 1; z++) level.getChunk(x, z);
        }
        var origin = new BlockPos(chunk.getMinBlockX() + 3, level.getSeaLevel() + 48, chunk.getMinBlockZ() + 4);
        var centers = new java.util.ArrayList<BlockPos>();
        for (int x = 0; x <= 50; x++) centers.add(origin.east(x).above(Math.max(0, x - 10) / 2));
        for (int z = 1; z <= 10; z++) centers.add(origin.offset(50, 20, z));
        for (int x = 49; x >= 0; x--) centers.add(origin.offset(x, 20, 10));
        for (int z = 9; z >= 0; z--) centers.add(origin.offset(0, 20, z));
        for (int x = -4; x <= 54; x++) for (int z = -4; z <= 14; z++) {
            for (int dy = -2; dy <= 35; dy++) level.setBlock(origin.offset(x, dy, z), Blocks.STONE.defaultBlockState(), 2);
        }
        var placements = PathPostProcessor.rasterizeStations(centers, 3);
        var heights = centers.stream().map(BlockPos::getY).toList();
        var spans = List.of(new RoadSpan(centers.getFirst(), centers.getLast(), SpanType.TUNNEL));
        var road = new RoadData(3, 0, List.of(Blocks.POLISHED_ANDESITE.defaultBlockState()), List.of(),
                placements, spans, heights, 2061L, 2062L);
        helper.assertTrue(RoadProfileRecovery.clashAtNewFootprint(List.of(placements.getFirst()),
                new RoadProfileRecovery.Profile(placements, spans, heights), 3) == null, "有足够岩层的全幅折返应能进入施工");
        TunnelStationRoles.prepare(level, road, (x, z, roofY) ->
                level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, x, z) <= roofY);
        int low = 1, high = placements.size() - 2;
        var common = placements.get(low).positions().stream().filter(a -> placements.get(high).positions().stream()
                .anyMatch(b -> a.getX() == b.getX() && a.getZ() == b.getZ())).findFirst().orElseThrow();
        int[] profile = heights.stream().mapToInt(Integer::intValue).toArray();
        for (int station : new int[]{high, low}) {
            var segment = placements.get(station);
            RoadTunnelBuilder.processSegment(level, road, segment, station, centers, profile, plan -> {
                helper.assertTrue(!plan.blocked() && !plan.portal(), "两层交错处应为可施工洞身");
                var grade = SegmentPaver.planGrade(level, segment, station, centers, profile, true, false);
                var refusals = new java.util.HashMap<Integer, String>();
                helper.assertTrue(SegmentPaver.paveSegment(level, new SegmentPaver.PaveRequest(road, segment, station,
                centers, profile, grade, 0, road.materials(),
                List.of(), net.minecraft.util.RandomSource.create(6), new ModConfig(), refusals, false, false, null)), "两层实际路面均需铺出 " + refusals);
                RoadTunnelBuilder.apply(level, plan);
            });
        }
        for (int floor : new int[]{origin.getY(), origin.getY() + 20}) {
            var surface = common.atY(floor);
            helper.assertTrue(level.getBlockState(surface.below()).is(Blocks.POLISHED_ANDESITE), "两层路面不能互相覆盖");
            for (int dy = 0; dy < 3; dy++) helper.assertTrue(level.isEmptyBlock(surface.above(dy)), "两层净空都须保留");
        }
        int rock = origin.getY() + RoadTunnelBuilder.roofOffset() + 1;
        helper.assertTrue(level.getBlockState(common.atY(rock)).is(Blocks.STONE)
                && level.getBlockState(common.atY(rock + 1)).is(Blocks.STONE), "层间至少两格原岩必须保留");
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void backgroundValidationSeesLavaInTheSideShellAcrossAChunkBorder(GameTestHelper helper) {
        var level = helper.getLevel();
        var chunk = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(10528, 0, -10528));
        level.getChunk(chunk.x, chunk.z);
        level.getChunk(chunk.x, chunk.z - 1);
        int y = level.getSeaLevel() + 48;
        var origin = new BlockPos(chunk.getMinBlockX() + 3, y, chunk.getMinBlockZ() + 2);
        var centers = IntStream.range(0, 10).mapToObj(origin::east).toList();
        var placements = PathPostProcessor.rasterizeStations(centers, 3);
        var road = new RoadData(3, 0, List.of(), List.of(), placements,
                List.of(new RoadSpan(centers.getFirst(), centers.getLast(), SpanType.TUNNEL)),
                centers.stream().map(BlockPos::getY).toList(), 2051L, 2052L);
        for (var center : centers) for (int z = -4; z <= 4; z++) {
            for (int dy = -1; dy <= RoadTunnelBuilder.roofOffset() + 8; dy++) {
                level.setBlock(center.offset(0, dy, z), Blocks.STONE.defaultBlockState(), 2);
            }
        }
        var lava = centers.get(5).north(3).above(2);
        level.setBlock(lava, Blocks.LAVA.defaultBlockState(), 2);
        // 人工山体的原始断面已知，先按同一地表记录封闭洞身，避免测试被平坦生成器判成明挖。
        TunnelStationRoles.prepare(level, road, (x, z, roofY) ->
                level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, x, z) <= roofY);
        var future = CompletableFuture.supplyAsync(() ->
                FinalRoadWaterValidator.validate(level, road, new TerrainSamplingCache(), null));
        helper.startSequence().thenWaitUntil(() -> helper.assertTrue(future.isDone(), "等待后台洞壁流体终验"))
                .thenExecute(() -> {
                    var result = future.join();
                    helper.assertTrue(!result.safe() && RoadFluidClearance.REFUSAL.equals(result.reason())
                            && "loaded_tunnel_shell_fluid".equals(result.collision().source())
                            && lava.equals(result.collision().position()), "不能漏掉路幅外跨块的洞壁岩浆 " + result);
                    helper.assertTrue(level.getBlockState(lava).is(Blocks.LAVA), "终验只读，不改原岩浆");
                    level.setBlock(lava, Blocks.STONE.defaultBlockState(), 2);
                }).thenSucceed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void unexpectedSurfaceWaterPreservesPublishedGradeAndRecordsRefusal(GameTestHelper helper) {
        var level = helper.getLevel();
        var chunk = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(6432, 0, -6432));
        level.getChunk(chunk.x, chunk.z);
        int y = level.getSeaLevel() + 48;
        var origin = new BlockPos(chunk.getMinBlockX() + 3, y, chunk.getMinBlockZ() + 7);
        var centers = IntStream.range(0, 9).mapToObj(origin::east).toList();
        var placements = PathPostProcessor.rasterizeStations(centers, 1);
        var road = new RoadData(1, 0, List.of(), List.of(), placements, List.of(),
                centers.stream().map(BlockPos::getY).toList(), 2041L, 2042L);
        var water = centers.get(4);
        level.setBlock(water.below(), Blocks.STONE.defaultBlockState(), 2);
        level.setBlock(water, Blocks.WATER.defaultBlockState(), 2);
        var profile = centers.stream().mapToInt(BlockPos::getY).toArray();
        var segment = placements.get(4);
        var grade = SegmentPaver.planGrade(level, segment, 4, centers, profile, false);
        helper.assertTrue(java.util.Arrays.stream(grade.heights()).allMatch(height -> height == y),
                "施工不能逐站抬高已发布剖面");
        var refusals = new java.util.HashMap<Integer, String>();
        var built = SegmentPaver.paveSegment(level, new SegmentPaver.PaveRequest(road, segment, 4,
                centers, profile, grade, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(), net.minecraft.util.RandomSource.create(4), new ModConfig(), refusals, false, false, null));
        helper.assertTrue(!built && RoadFluidClearance.WATER_REFUSAL.equals(refusals.get(4)),
                "现场新增水体须记录拒建原因");
        helper.assertTrue(level.getBlockState(water).is(Blocks.WATER)
                && level.getBlockState(water.below()).is(Blocks.STONE), "拒建前不能先改水体或地基");
        level.setBlock(water, Blocks.AIR.defaultBlockState(), 2);
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void backgroundFinalValidationPlansAcrossElevatedSurfaceWater(GameTestHelper helper) {
        var level = helper.getLevel();
        var left = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(2336, 0, -2336));
        level.getChunk(left.x, left.z);
        level.getChunk(left.x + 1, left.z);
        level.setChunkForced(left.x, left.z, true);
        level.setChunkForced(left.x + 1, left.z, true);
        int y = level.getSeaLevel() + 48;
        var origin = new BlockPos(left.getMinBlockX() + 2, y, left.getMinBlockZ() + 7);
        var centers = IntStream.range(0, 26).mapToObj(origin::east).toList();
        var placements = PathPostProcessor.rasterizeStations(centers, 3);
        var road = new RoadData(3, 0, List.of(), List.of(), placements, List.of(),
                centers.stream().map(BlockPos::getY).toList(), 2031L, 2032L);
        // 高山的水只压住外侧路肩，地形生成器和河道接口都没有这处现成水柱。
        var column = centers.get(13).north();
        level.setBlock(column.below(2), Blocks.STONE.defaultBlockState(), 2);
        for (int dy = -1; dy <= 1; dy++) {
            for (var side : Direction.Plane.HORIZONTAL) {
                level.setBlock(column.above(dy).relative(side), Blocks.GLASS.defaultBlockState(), 2);
            }
            level.setBlock(column.offset(0, dy, 0), Blocks.WATER.defaultBlockState(), 2);
        }
        var future = CompletableFuture.runAsync(() -> {
            var cache = new TerrainSamplingCache();
            var failure = FinalRoadWaterValidator.validate(level, road, cache, null);
            if (failure.safe() || !FinalRoadWaterValidator.LOADED_SURFACE_WATER.equals(failure.collision().source())
                    || failure.collision().waterSurfaceY() != y + 2) {
                throw new AssertionError("后台终验必须以实际路肩水位拒绝淹没路面 " + failure);
            }
            var probe = FinalRoadWaterValidator.loadedWaterProbe(level, road);
            var originalWater = probe.at(column.getX(), column.getZ());
            if (!originalWater.water()) throw new AssertionError("夹具的原水柱在快照间被覆盖 " + column + " " + originalWater);
            var candidate = CulvertPlanner.crossObserved(road, 6, 1, 4, probe);
            if (!candidate.changed() || candidate.road().targetY().get(13) != y + 4
                    || candidate.road().targetY().getFirst() != y || candidate.road().targetY().getLast() != y
                    || !FinalRoadWaterValidator.validate(level, candidate.road(), cache, null).safe()) {
                throw new AssertionError("短跨必须整幅出水、锁定两端并通过终验 " + candidate.runs());
            }
        });
        helper.startSequence().thenWaitUntil(() -> helper.assertTrue(future.isDone(), "等待后台地表水规划"))
                .thenExecute(() -> {
                    try {
                        try {
                            future.join();
                        } catch (java.util.concurrent.CompletionException failure) {
                            helper.fail("后台地表水规划失败 " + failure.getCause());
                        }
                        helper.assertTrue(level.getBlockState(column).is(Blocks.WATER), "规划应保留原水体");
                    } finally {
                        for (int dy = -2; dy <= 1; dy++) {
                            level.setBlock(column.offset(0, dy, 0), Blocks.AIR.defaultBlockState(), 2);
                            if (dy < -1) continue;
                            for (var side : Direction.Plane.HORIZONTAL) {
                                level.setBlock(column.above(dy).relative(side), Blocks.AIR.defaultBlockState(), 2);
                            }
                        }
                        level.setChunkForced(left.x, left.z, false);
                        level.setChunkForced(left.x + 1, left.z, false);
                    }
                }).thenSucceed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void backgroundFinalValidationSeesLoadedLavaAboveTunnelMouth(GameTestHelper helper) {
        var level = helper.getLevel();
        var chunk = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(2080, 0, -2080));
        level.getChunk(chunk.x, chunk.z);
        // 该用例检验已加载实块，后台快照返回前不能让 GameTest 外的区块被卸载。
        level.setChunkForced(chunk.x, chunk.z, true);
        level.setChunkForced(chunk.x + 1, chunk.z, true);
        int y = level.getMinBuildHeight() + 30;
        var start = new BlockPos(chunk.getMinBlockX() + 2, y, chunk.getMinBlockZ() + 7);
        var centers = IntStream.range(0, 12).mapToObj(start::east).toList();
        var sections = PathPostProcessor.rasterizeStations(centers, 3);
        var tunnel = new RoadSpan(centers.get(3), centers.get(9), SpanType.TUNNEL);
        var road = new RoadData(3, 0, List.of(), List.of(), sections, List.of(tunnel),
                centers.stream().map(BlockPos::getY).toList(), 2011L, 2012L);
        var lava = tunnel.start().above(RoadTunnelBuilder.clearHeight() + 2);
        level.setBlock(lava, Blocks.LAVA.defaultBlockState(), 2);
        var future = CompletableFuture.supplyAsync(() ->
                FinalRoadWaterValidator.validate(level, road, new TerrainSamplingCache(), null));
        // 服务端仍要跑 tick 才能响应快照请求，这里不能在服务端线程 join 未完成的终验。
        helper.startSequence().thenWaitUntil(() -> helper.assertTrue(future.isDone(), "等待后台流体终验"))
                .thenExecute(() -> {
                    try {
                        var result = future.join();
                        helper.assertTrue(RoadFluidClearance.REFUSAL.equals(result.reason()), "后台漏查已加载岩浆 " + result);
                        helper.assertTrue(result.collision().position().equals(lava)
                                && result.collision().segmentIndex() == 3
                                && result.collision().source().equals("loaded_portal_excavation_fluid"),
                                "必须定位到洞口开挖体积 " + result);
                        helper.assertTrue(level.getBlockState(lava).is(Blocks.LAVA), "终验必须保持流体实块");
                    } finally {
                        level.setBlock(lava, Blocks.AIR.defaultBlockState(), 2);
                        level.setChunkForced(chunk.x, chunk.z, false);
                        level.setChunkForced(chunk.x + 1, chunk.z, false);
                    }
                }).thenSucceed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void twoLavaGapsKeepTheOtherRoadColumnsBuildable(GameTestHelper helper) {
        var level = helper.getLevel();
        var left = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(2032, 0, -2032));
        var right = new ChunkPos(left.x + 1, left.z);
        level.getChunk(left.x, left.z);
        level.getChunk(right.x, right.z);
        int y = level.getMinBuildHeight() + 25;
        var start = new BlockPos(left.getMinBlockX() + 2, y, left.getMinBlockZ() + 7);
        var centers = IntStream.range(0, 26).mapToObj(start::east).toList();
        var sections = PathPostProcessor.rasterizeStations(centers, 3);
        var road = new RoadData(3, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()), List.of(), sections,
                List.of(), centers.stream().map(BlockPos::getY).toList(), 1991L, 1992L);
        for (var section : sections) {
            for (var column : section.positions()) {
                level.setBlock(column.atY(y - 1), Blocks.STONE.defaultBlockState(), 2);
                for (int dy = 0; dy <= 6; dy++) level.setBlock(column.atY(y + dy), Blocks.AIR.defaultBlockState(), 2);
            }
        }
        var lavaSources = IntStream.concat(IntStream.rangeClosed(4, 10), IntStream.rangeClosed(16, 22))
                .mapToObj(centers::get).toList();
        for (var source : lavaSources) level.setBlock(source, Blocks.LAVA.defaultBlockState(), 2);
        long fingerprint = RoadShardStorage.computeFingerprint(road);
        try {
            var cache = new TerrainSamplingCache();
            FinalRoadWaterValidator.WaterValidation verify = candidate ->
                    FinalRoadWaterValidator.validate(level, candidate, cache, null);
            var failure = verify.validate(road);
            if (!RoadFluidClearance.REFUSAL.equals(failure.reason())) helper.fail("夹具必须先看到真实岩浆");
            var collisions = FinalRoadWaterValidator.loadedHazardCollisions(level, road, cache);
            helper.assertTrue(collisions.size() == 18, "两段岩浆带应有 18 个受影响站 " + collisions.size());
            var rechecks = new java.util.concurrent.atomic.AtomicInteger();
            var gapped = LoadedFluidRoadRepair.retainHazardGaps(road, collisions, candidate -> {
                rechecks.incrementAndGet();
                return verify.validate(candidate);
            });
            helper.assertTrue(gapped != road && rechecks.get() == 1, "应合并两处缺口并只做一次整路复验");
            var masks = ConstructionSpanMasks.of(gapped, 0);
            for (int i = 0; i < centers.size(); i++) {
                boolean nearLava = i >= 3 && i <= 11 || i >= 15 && i <= 23;
                if (masks.protectedGapAt(i) != nearLava) helper.fail("岩浆缺口没有沿受影响的列保留 " + i);
            }
            RoadShardStorage.addRoads(level, List.of(gapped));
            PathFeature.replayLoadedChunk(level, right, 41);
            PathFeature.replayLoadedChunk(level, left, 41);
            if (!RoadConstructionLedger.isComplete(level, left, fingerprint)
                    || !RoadConstructionLedger.isComplete(level, right, fingerprint)) helper.fail("安全路段未落块完工");
            for (int i = 0; i < centers.size(); i++) {
                var floor = level.getBlockState(centers.get(i).below());
                if (!floor.is(masks.protectedGapAt(i) ? Blocks.STONE : Blocks.STONE_BRICKS)) {
                    helper.fail("缺口或安全路面被写错 " + i + " " + floor);
                }
            }
            for (var source : lavaSources) {
                if (!level.getBlockState(source).is(Blocks.LAVA)) helper.fail("原有岩浆方块被改动 " + source);
            }
        } finally {
            RoadShardStorage.deleteRoad(level, fingerprint);
            for (var source : lavaSources) level.setBlock(source, Blocks.AIR.defaultBlockState(), 2);
        }
        helper.succeed();
    }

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
    public void refitCanRouteAroundLavaFoundBeyondTheFirstDetour(GameTestHelper helper) {
        var level = helper.getLevel();
        var chunk = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(1856, 0, -1856));
        int length = 96;
        for (int i = 0; i <= length / 16; i++) level.getChunk(chunk.x + i, chunk.z);
        int y = level.getMinBuildHeight() + 25;
        var start = new BlockPos(chunk.getMinBlockX() + 1, y, chunk.getMinBlockZ() + 7);
        var centers = IntStream.range(0, length).mapToObj(start::east).toList();
        var sections = PathPostProcessor.rasterizeStations(centers, 3);
        var road = new RoadData(3, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()), List.of(),
                sections, List.of(), centers.stream().map(BlockPos::getY).toList(), 1951L, 1952L);
        int first = 28, second = 66;
        var firstLava = centers.get(first);
        var refitLava = centers.get(second).below(2);
        level.setBlock(firstLava, Blocks.LAVA.defaultBlockState(), 2);
        level.setBlock(refitLava, Blocks.LAVA.defaultBlockState(), 2);
        try {
            var cache = new TerrainSamplingCache();
            FinalRoadWaterValidator.WaterValidation verify = candidate ->
                    FinalRoadWaterValidator.validate(level, candidate, cache, null);
            var failure = verify.validate(road);
            if (failure.collision() == null || !firstLava.equals(failure.collision().position())) {
                helper.fail("原剖面应先撞到第一段岩浆");
            }
            var profile = IntStream.range(0, length)
                    .map(i -> y - Math.max(0, 2 - Math.abs(i - second) / 2)).boxed().toList();
            var detour = LoadedFluidRoadRepair.tryRepair(road, failure, 4, verify, (base, candidate) -> {
                // 第一段旁路的降坡延伸到后方引道，使原路面以下的岩浆进入施工净空。
                if (base != road) {
                    if (!base.targetY().equals(profile) || !candidate.targetY().equals(profile)) {
                        helper.fail("后续窗口应以上一段拟合后的剖面为基线");
                    }
                    return candidate;
                }
                var fitted = new RoadData(candidate.width(), candidate.roadType(), candidate.materials(),
                        candidate.slabMaterials(), candidate.roadSegmentList(), candidate.spans(), profile,
                        candidate.ownerA2dKey(), candidate.ownerB2dKey());
                var newFailure = verify.validate(fitted);
                if (newFailure.collision() == null || !refitLava.equals(newFailure.collision().position())) {
                    helper.fail("必须复现重拟合才暴露的远处岩浆");
                }
                return fitted;
            }, candidate -> true);
            if (detour == road || !detour.targetY().equals(profile) || !verify.validate(detour).safe()
                    || detour.roadSegmentList().get(first).middlePos().equals(firstLava)
                    || detour.roadSegmentList().get(second).middlePos().equals(centers.get(second))) {
                helper.fail("降坡后应保留已绕开的前段，再绕过新暴露的岩浆");
            }
        } finally {
            level.setBlock(firstLava, Blocks.AIR.defaultBlockState(), 2);
            level.setBlock(refitLava, Blocks.AIR.defaultBlockState(), 2);
        }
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
            var detour = LoadedFluidRoadRepair.tryRepair(road, failure, 4, verify, (base, candidate) -> {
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
