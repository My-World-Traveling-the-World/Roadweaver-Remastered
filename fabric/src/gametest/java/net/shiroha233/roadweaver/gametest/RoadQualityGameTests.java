package net.shiroha233.roadweaver.gametest;

import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.level.block.StainedGlassBlock;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.decoration.system.AboveColumnClearer;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegment;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeConstructionWater;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegmentPlanner;
import net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner;
import net.shiroha233.roadweaver.pathlogic.construction.BuildFrame;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSliceState;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionStationAccess;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionStationWork;
import net.shiroha233.roadweaver.pathlogic.construction.WorldConstructionStationAccess;
import net.shiroha233.roadweaver.pathlogic.metrics.RoadQualityMetrics;
import net.shiroha233.roadweaver.persistence.chunk.RoadFootprint;
import net.shiroha233.roadweaver.persistence.chunk.RoadSnapshot;
import net.shiroha233.roadweaver.worldgen.road.RoadChunkPlanCompiler;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;

/**
 * D1 的 GameTest 半边：在**真实服务器进程**里跑路面质量断言。
 *
 * <p>纯 JUnit 已经覆盖了同样的函数（{@code RoadQualityMetricsTest} / {@code CulvertPlannerTest}），
 * 这里多出来的价值只有一个但很关键：这些类在**打了 Fabric 补丁、重映射过的 Minecraft 类**下运行。
 * 一旦哪天指标或涵洞逻辑用到了只在开发环境存在的东西，单测仍然全绿而游戏里直接崩 —— 这个测试
 * 就是那道闸。
 *
 * <p>桥头净空使用真实方块更新，因为离线夹具不会模拟悬挂方块失去支撑后脱落。
 */
public final class RoadQualityGameTests implements FabricGameTest {

    private static RoadData straightRoad(int stations, int height) {
        List<RoadSegmentPlacement> segments = new ArrayList<>();
        List<Integer> targetY = new ArrayList<>();
        for (int i = 0; i < stations; i++) {
            BlockPos middle = new BlockPos(i, height, 0);
            segments.add(new RoadSegmentPlacement(middle, List.of(
                    middle.offset(0, 0, -1), middle, middle.offset(0, 0, 1))));
            targetY.add(height);
        }
        return new RoadData(3, 0, List.of(), List.of(), segments, List.of(), targetY,
                RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void aCleanRoadMeasuresZero(GameTestHelper helper) {
        RoadQualityMetrics.Report report = RoadQualityMetrics.evaluate(straightRoad(24, 64));

        if (report.stations() != 24) throw new AssertionError("stations=" + report.stations());
        if (report.holes() != 0) throw new AssertionError("holes=" + report.holes());
        if (report.continuityBreaks() != 0) throw new AssertionError("breaks=" + report.continuityBreaks());
        if (report.gradeP95() != 0.0D) throw new AssertionError("gradeP95=" + report.gradeP95());
        if (report.directionGradeBias() != 0.0D) throw new AssertionError("dirBias=" + report.directionGradeBias());
        if (report.culvertRuns() != 0) throw new AssertionError("culverts=" + report.culvertRuns());
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void aStepAndAHoleAreBothReported(GameTestHelper helper) {
        List<RoadSegmentPlacement> segments = new ArrayList<>();
        List<Integer> targetY = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            BlockPos middle = new BlockPos(i, i == 6 ? 68 : 64, 0);
            segments.add(new RoadSegmentPlacement(middle, i == 3 ? List.of() : List.of(middle)));
            targetY.add(middle.getY());
        }
        RoadData road = new RoadData(3, 0, List.of(), List.of(), segments, List.of(), targetY,
                RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);

        RoadQualityMetrics.Report report = RoadQualityMetrics.evaluate(road);

        if (report.holes() != 1) throw new AssertionError("holes=" + report.holes());
        if (report.continuityBreaks() < 2) throw new AssertionError("breaks=" + report.continuityBreaks());
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void aNarrowStreamIsCarriedOnACulvertSpan(GameTestHelper helper) {
        RoadData road = straightRoad(20, 63);
        CulvertPlanner.Probe water = (x, z) -> x >= 8 && x <= 10
                ? CulvertPlanner.Water.wet(64, 63)
                : CulvertPlanner.Water.dry();

        CulvertPlanner.Result result = CulvertPlanner.cross(road, 6, 2, water);

        if (!result.changed()) throw new AssertionError("a 3-station stream must be culverted");
        if (result.runs() != 1) throw new AssertionError("runs=" + result.runs());
        int deck = result.road().targetY().get(9);
        if (deck != 64 + CulvertPlanner.DECK_ABOVE_WATER) throw new AssertionError("deck=" + deck);
        boolean hasCulvertSpan = false;
        for (RoadSpan span : result.road().spans()) {
            if (span.type() == SpanType.CULVERT) hasCulvertSpan = true;
        }
        if (!hasCulvertSpan) throw new AssertionError("no CULVERT span was recorded");
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void aBridgeBumpKeepsTheSupportOfAProtectedSign(GameTestHelper helper) {
        var level = helper.getLevel();
        var protectedColumn = helper.absolutePos(new BlockPos(1, 4, 1));
        var naturalColumn = protectedColumn.east(2);
        var hanger = protectedColumn.above(5);
        var support = hanger.above();
        level.setBlockAndUpdate(protectedColumn, Blocks.STONE.defaultBlockState());
        level.setBlockAndUpdate(support, Blocks.STONE.defaultBlockState());
        level.setBlockAndUpdate(hanger, Blocks.OAK_HANGING_SIGN.defaultBlockState());
        level.setBlockAndUpdate(naturalColumn, Blocks.STONE.defaultBlockState());
        level.setBlockAndUpdate(naturalColumn.above(4), Blocks.STONE.defaultBlockState());
        level.setBlockAndUpdate(naturalColumn.above(5), Blocks.GRAVEL.defaultBlockState());
        // 同一测试先造真实支撑，再检查保护列及普通凸起都进入了各自的施工路径。
        if (level.getBlockEntity(hanger) == null) throw new AssertionError("夹具未生成悬挂告示牌");

        AboveColumnClearer.clearForcedHeadroom(level, protectedColumn, null, 4);
        AboveColumnClearer.clearForcedHeadroom(level, naturalColumn, null, 4);

        helper.runAfterDelay(4, () -> {
            if (!level.isEmptyBlock(protectedColumn)) throw new AssertionError("未清出保护牌下的桥面净空");
            if (!level.getBlockState(support).is(Blocks.STONE)
                    || !level.getBlockState(hanger).is(Blocks.OAK_HANGING_SIGN)) {
                throw new AssertionError("额外削平拆除了保护牌的支撑");
            }
            if (!level.isEmptyBlock(naturalColumn) || !level.isEmptyBlock(naturalColumn.above(4))
                    || !level.isEmptyBlock(naturalColumn.above(5))) {
                throw new AssertionError("可安全削平的自然凸起未清理");
            }
            helper.succeed();
        });
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void templateBridgeStillNeedsHeadroomWithExtraClearingOff(GameTestHelper helper) {
        var level = helper.getLevel();
        var floor = helper.absolutePos(new BlockPos(1, 15, 1));
        var natural = floor.east(2);
        var protectedColumn = floor.east(4);
        var config = new ModConfig();
        config.bridge().setClearHeight(4);
        config.roadAppearance().setForcedClearProtected(false);
        level.setBlockAndUpdate(floor, Blocks.STONE.defaultBlockState());
        level.setBlockAndUpdate(natural, Blocks.STONE.defaultBlockState());
        level.setBlockAndUpdate(natural.above(4), Blocks.STONE.defaultBlockState());
        level.setBlockAndUpdate(protectedColumn.above(2), Blocks.BEDROCK.defaultBlockState());
        // 先核对必需净空受阻时整站不写，再核对普通障碍和额外土方的边界。
        if (AboveColumnClearer.clearTemplateBridgeHeadroom(level, List.of(floor, protectedColumn), null, config)
                || !level.getBlockState(floor).is(Blocks.STONE)) {
            helper.fail("关闭额外清障后遗漏模板桥必需净空的保护");
        }
        if (!AboveColumnClearer.clearTemplateBridgeHeadroom(level, List.of(natural), null, config)
                || !level.isEmptyBlock(natural) || !level.getBlockState(natural.above(4)).is(Blocks.STONE)) {
            helper.fail("必需净空应清除，净空之外的土方应保留");
        }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void proceduralBridgeSideClearancePreservesDeckAndStaysWithinItsChunk(GameTestHelper helper) {
        var level = helper.getLevel();
        var anchor = helper.absolutePos(new BlockPos(1, 12, 1));
        var chunk = new ChunkPos(anchor);
        var start = new BlockPos(chunk.getMaxBlockX() - 1, anchor.getY(), chunk.getMinBlockZ() + 6);
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int i = 0; i < 5; i++) {
            var center = start.south(i);
            stations.add(new RoadSegmentPlacement(center, List.of(center.west(), center, center.east())));
        }
        int feet = start.getY();
        var road = new RoadData(3, 0, List.of(), List.of(), stations, List.of(),
                java.util.Collections.nCopies(stations.size(), feet), RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
        var geometry = new BridgeSegment(new boolean[]{true, true, true, true, true}, stations);
        var config = new ModConfig();
        config.bridge().setSideClear(1);
        var ownSide = start.south(2).west(2).below();
        var otherSide = start.south(2).east(2).below();
        level.setBlockAndUpdate(ownSide, Blocks.STONE.defaultBlockState());
        level.setBlockAndUpdate(otherSide, Blocks.STONE.defaultBlockState());
        // 连着铺两站，才能抓到原来的侧清误删本站或前一站桥体。
        placeProceduralStation(helper, road, geometry, config, chunk, 1);
        placeProceduralStation(helper, road, geometry, config, chunk, 2);
        for (int index : new int[]{1, 2}) {
            var center = stations.get(index).middlePos();
            if (!level.getBlockState(center.below()).is(Blocks.CHERRY_PLANKS)
                    || !level.getBlockState(center.west().below()).is(Blocks.CHERRY_SLAB)
                    || !level.getBlockState(center.east().below()).is(Blocks.CHERRY_SLAB)) {
                throw new AssertionError("程序桥侧清擦掉甲板，站点 " + index);
            }
            if (!level.getBlockState(center.west()).is(Blocks.CHERRY_FENCE)
                    || !level.getBlockState(center.east()).is(Blocks.CHERRY_FENCE)) {
                throw new AssertionError("程序桥侧清擦掉前一站栏杆，站点 " + index);
            }
        }
        if (!level.isEmptyBlock(ownSide)) throw new AssertionError("本块仍有未清的桥侧凸起");
        if (!level.getBlockState(otherSide).is(Blocks.STONE)) throw new AssertionError("侧清写入了邻块");
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void eitherChunkCanBuildItsShareOfAProceduralBridgeFirst(GameTestHelper helper) {
        var level = helper.getLevel();
        var anchor = helper.absolutePos(new BlockPos(1, 16, 1));
        var west = new ChunkPos(anchor);
        var east = new ChunkPos(west.x + 1, west.z);
        var config = new ModConfig();
        config.bridge().setPierMaxHeight(0);
        for (boolean westFirst : new boolean[]{true, false}) {
            int offset = westFirst ? 3 : 10;
            var center = new BlockPos(west.getMaxBlockX(), anchor.getY(), west.getMinBlockZ() + offset);
            var stations = new ArrayList<RoadSegmentPlacement>();
            for (int i = 0; i < 5; i++) {
                var at = center.south(i);
                stations.add(new RoadSegmentPlacement(at, List.of(at.west(), at, at.east())));
            }
            var spans = List.of(new RoadSpan(center, center.south(4), SpanType.BRIDGE));
            var road = new RoadData(3, 0, List.of(), List.of(), stations, spans,
                    java.util.Collections.nCopies(stations.size(), center.getY()),
                    RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
            var westDeck = center.south(2).below();
            var eastDeck = westDeck.east();
            level.setBlockAndUpdate(westDeck, Blocks.STONE.defaultBlockState());
            level.setBlockAndUpdate(eastDeck, Blocks.STONE.defaultBlockState());
            // 用真实编译切片和编排，只模拟资源包没有适用模板。分两次观察才能抓住抢写。
            buildProgramSlice(helper, road, westFirst ? west : east, config);
            var stay = westFirst ? eastDeck : westDeck;
            if (!level.getBlockState(stay).is(Blocks.STONE)) {
                throw new AssertionError("先施工的区块覆盖了邻块甲板哨兵");
            }
            var built = westFirst ? westDeck : eastDeck;
            if (!level.getBlockState(built).is(westFirst ? Blocks.CHERRY_PLANKS : Blocks.CHERRY_SLAB)) {
                throw new AssertionError("当前区块缺少本应施工的实际甲板");
            }
            buildProgramSlice(helper, road, westFirst ? east : west, config);
            if (!level.getBlockState(westDeck).is(Blocks.CHERRY_PLANKS)
                    || !level.getBlockState(eastDeck).is(Blocks.CHERRY_SLAB)
                    || !level.getBlockState(eastDeck.above()).is(Blocks.CHERRY_FENCE)
                    || !level.isEmptyBlock(westDeck.above())) {
                throw new AssertionError("并拢后的桥面与栏杆不连续，西块先施工=" + westFirst);
            }
        }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void shallowWaterCorridorKeepsTheRoofAcrossChunks(GameTestHelper helper) {
        var level = helper.getLevel();
        var anchor = helper.absolutePos(new BlockPos(1, 16, 1));
        var west = new ChunkPos(anchor);
        var east = new ChunkPos(west.x + 1, west.z);
        var config = new ModConfig();
        config.bridge().setClearHeight(4);
        int headroom = AboveColumnClearer.bridgeHeadroom(config);
        var lamps = new ArrayList<BlockPos>();
        for (boolean westFirst : new boolean[]{true, false}) {
            var start = new BlockPos(west.getMaxBlockX(), anchor.getY(), west.getMinBlockZ() + (westFirst ? 3 : 10));
            var stations = new ArrayList<RoadSegmentPlacement>();
            for (int i = 0; i < 5; i++) {
                var at = start.south(i);
                stations.add(new RoadSegmentPlacement(at, List.of(at.west(), at, at.east())));
                // 水只在净空内部，按旧顺序清掉后就无法把这站识别成观景廊。
                for (var column : stations.getLast().positions()) {
                    level.setBlock(column, Blocks.WATER.defaultBlockState(), 2);
                }
            }
            var spans = List.of(new RoadSpan(start, start.south(4), SpanType.BRIDGE));
            var road = new RoadData(3, 0, List.of(), List.of(), stations, spans,
                    java.util.Collections.nCopies(stations.size(), start.getY()),
                    RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
            var seam = start.south(2);
            var sentinel = (westFirst ? seam.east() : seam).above(headroom + 1);
            level.setBlock(sentinel, Blocks.STONE.defaultBlockState(), 2);
            buildProgramSlice(helper, road, westFirst ? west : east, config);
            if (!level.getBlockState(sentinel).is(Blocks.STONE)) {
                throw new AssertionError("水廊先施工的区块抢写了邻块顶板");
            }
            buildProgramSlice(helper, road, westFirst ? east : west, config);
            for (var station : stations) {
                var center = station.middlePos();
                for (var column : station.positions()) {
                    if (!(level.getBlockState(column.above(headroom + 1)).getBlock() instanceof StainedGlassBlock)) {
                        throw new AssertionError("浅水清障后失去水廊顶板，位置 " + column + "，西块先施工=" + westFirst);
                    }
                    if (!level.isEmptyBlock(column.above(headroom - 1))) {
                        throw new AssertionError("水廊顶板或灯侵占桥的净空 " + column);
                    }
                }
                for (var wall : List.of(center.west(2), center.east(2))) {
                    if (!(level.getBlockState(wall.above(headroom)).getBlock() instanceof StainedGlassBlock)) {
                        throw new AssertionError("侧墙与顶板之间留了横缝 " + wall);
                    }
                }
            }
            lamps.add(start.above(headroom));
        }
        // 给真实方块更新留一拍，确认悬灯由玻璃下表面支撑，不会脱落。
        helper.runAfterDelay(2, () -> {
            for (var lamp : lamps) {
                var state = level.getBlockState(lamp);
                if (!state.is(Blocks.LANTERN) || !state.getValue(LanternBlock.HANGING)
                        || !(level.getBlockState(lamp.above()).getBlock() instanceof StainedGlassBlock)) {
                    throw new AssertionError("没有挂在玻璃下方的水廊灯 " + lamp);
                }
            }
            helper.succeed();
        });
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void waterCorridorDispatchesItsGlassOnlyChunk(GameTestHelper helper) {
        var level = helper.getLevel();
        var anchor = helper.absolutePos(new BlockPos(1, 16, 1));
        var deckChunk = new ChunkPos(anchor);
        var glassChunk = new ChunkPos(deckChunk.x + 1, deckChunk.z);
        var config = new ModConfig();
        config.bridge().setPierMaxHeight(0);
        for (int trial = 0; trial < 4; trial++) {
            boolean wet = trial < 3;
            boolean shellFirst = trial == 1;
            boolean protectedWall = trial == 2;
            var start = new BlockPos(deckChunk.getMaxBlockX() - 3, anchor.getY() + (trial / 2) * 12,
                    deckChunk.getMinBlockZ() + 3 + (trial % 2) * 7);
            var stations = new ArrayList<RoadSegmentPlacement>();
            for (int i = 0; i < 5; i++) {
                var at = start.south(i);
                stations.add(new RoadSegmentPlacement(at, List.of(at.west(), at, at.east())));
            }
            var road = new RoadData(3, 0, List.of(), List.of(), stations,
                    List.of(new RoadSpan(start, start.south(4), SpanType.BRIDGE)),
                    java.util.Collections.nCopies(stations.size(), start.getY()),
                    RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
            var snapshot = RoadSnapshot.from(List.of(road));
            // 邻块没有原始路幅。施工倒排索引必须能单独把侧墙送进编译器。
            if (RoadFootprint.from(road).touchesChunk(glassChunk.x, glassChunk.z)) {
                helper.fail("夹具的原始甲板越过了区块边界");
            }
            var candidates = snapshot.queryChunk(glassChunk.x, glassChunk.z);
            if (candidates.size() != 1) helper.fail("玻璃侧墙所在区块没有拿到道路");
            // 原始水只在中心列。测试时不在已生成世界放水，确保只有共享证据能派发侧墙。
            BridgeConstructionWater water = (column, y) -> wet && column.getX() == start.getX() && y == start.getY() - 1;
            var seam = start.south(2).east(4);
            var deck = start.south(2).below();
            var obstacle = start.south(2).east(4).above(2);
            level.setBlock(seam, Blocks.STONE.defaultBlockState(), 2);
            level.setBlock(deck, Blocks.STONE.defaultBlockState(), 2);
            if (protectedWall) {
                level.setBlock(obstacle, Blocks.BEDROCK.defaultBlockState(), 2);
                boolean completed = buildProgramSlice(helper, candidates.getFirst(), glassChunk, config, water);
                if (completed || !level.getBlockState(seam).is(Blocks.STONE)
                        || !level.getBlockState(obstacle).is(Blocks.BEDROCK)) {
                    helper.fail("外侧玻璃遇保护时应保留本站并返回未完工");
                }
                continue;
            }
            if (shellFirst) {
                if (!buildProgramSlice(helper, candidates.getFirst(), glassChunk, config, water)
                        || !level.getBlockState(deck).is(Blocks.STONE)) {
                    helper.fail("先落外壁的区块改动了邻块甲板");
                }
            }
            if (!buildProgramSlice(helper, road, deckChunk, config, water)) helper.fail("甲板区块未完工");
            if (!shellFirst) {
                if (!level.getBlockState(seam).is(Blocks.STONE)) helper.fail("甲板区块抢写邻块外墙");
                if (!buildProgramSlice(helper, candidates.getFirst(), glassChunk, config, water)) {
                    helper.fail("玻璃侧墙区块未完工");
                }
            }
            if (wet) {
                if (!(level.getBlockState(seam).getBlock() instanceof StainedGlassBlock)
                        || !(level.getBlockState(seam.west()).getBlock() instanceof StainedGlassBlock)) {
                    helper.fail("两个区块之间的玻璃侧墙不连续");
                }
            } else if (!level.getBlockState(seam).is(Blocks.STONE)) {
                helper.fail("干桥外侧的区块不应写玻璃");
            }
        }
        helper.succeed();
    }

    private static void buildProgramSlice(GameTestHelper helper, RoadData road, ChunkPos chunk, ModConfig config) {
        if (!buildProgramSlice(helper, road, chunk, config, null)) {
            throw new AssertionError("定稿桥片段施工失败 " + chunk);
        }
    }

    private static boolean buildProgramSlice(GameTestHelper helper, RoadData road, ChunkPos chunk, ModConfig config,
                                             BridgeConstructionWater water) {
        var plan = RoadChunkPlanCompiler.compile(chunk, List.of(road), false, config.roadClearHeight(), 1);
        if (plan.slices().size() != 1) throw new AssertionError("当前区块未收到定稿桥站 " + chunk);
        var slice = plan.slices().getFirst();
        var stations = road.roadSegmentList();
        int[] profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        var frame = BuildFrame.of(1, stations, road.spans(), config);
        var ranges = frame.copyForUser();
        var geometry = new BridgeSegment(ranges.isBridge(), stations, profile);
        var context = BridgeSegmentPlanner.newContext(chunk, stations, geometry,
                slice.segmentCount(), slice::segmentIndexAt, true, water);
        var state = new ConstructionSliceState(stations.size(), slice.segmentCount(), slice::segmentIndexAt);
        state.profile(profile);
        var inputs = new ConstructionStationWork.Inputs(road, 1, chunk, slice, config, true, 0,
                road.width(), List.of(), List.of(), stations, frame.middlePositions(), ranges.isBridge(),
                ranges.mergedRanges(), ranges.skipSegments(), ConstructionSpanMasks.of(road, config.bridgeRampSegments()),
                false, false, null, null, geometry, profile[0], context, frame);
        var world = new WorldConstructionStationAccess(helper.getLevel(), helper.getLevel());
        var access = (ConstructionStationAccess) Proxy.newProxyInstance(ConstructionStationAccess.class.getClassLoader(),
                new Class<?>[]{ConstructionStationAccess.class}, (proxy, method, args) ->
                        method.getName().equals("templateBridge")
                                ? net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegmentPlannerNew.PlacementResult.NO_DECK
                                : method.invoke(world, args));
        var work = new ConstructionStationWork(inputs, state, access, i -> true,
                new HashSet<>(), RandomSource.create(1), new HashMap<>());
        state.cursor().runAll(work);
        return state.completed();
    }

    private static void placeProceduralStation(GameTestHelper helper, RoadData road, BridgeSegment geometry,
                                               ModConfig cfg, ChunkPos chunk, int index) {
        var stations = road.roadSegmentList();
        var station = stations.get(index);
        int feet = station.middlePos().getY();
        var context = BridgeSegmentPlanner.newContext(chunk, stations, geometry, stations.size(), i -> i);
        if (!BridgeSegmentPlanner.processSegment(helper.getLevel(), road, station, station.middlePos(),
                stations.get(index - 1).middlePos(), stations.get(index + 1).middlePos(), 3, feet, feet, index,
                RandomSource.create(1), cfg, List.of(new int[]{0, 4}), null,
                index, context, geometry.getLine(index))) {
            throw new AssertionError("程序桥未进入真实施工，站点 " + index + "，区块 " + chunk);
        }
    }
}
