package net.shiroha233.roadweaver.gametest;

import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.block.StainedGlassBlock;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.decoration.system.AboveColumnClearer;
import net.shiroha233.roadweaver.generation.DeferredInitialRoadConstructionService;
import net.shiroha233.roadweaver.pathfinding.PathSpanExtractor;
import net.shiroha233.roadweaver.pathfinding.sampling.AccuratePathHeightResolver;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.worldgen.road.PathFeature;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegment;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeBuilder;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeConstructionWater;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegmentPlanner;
import net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner;
import net.shiroha233.roadweaver.pathlogic.construction.BuildFrame;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSliceState;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionStationAccess;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionStationWork;
import net.shiroha233.roadweaver.pathlogic.construction.WorldConstructionStationAccess;
import net.shiroha233.roadweaver.pathlogic.metrics.RoadQualityMetrics;
import net.shiroha233.roadweaver.persistence.RoadConstructionLedger;
import net.shiroha233.roadweaver.persistence.chunk.RoadFootprint;
import net.shiroha233.roadweaver.persistence.chunk.RoadSnapshot;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.worldgen.road.RoadChunkPlanCompiler;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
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
    public void ordinaryRoadUsesGroundBelowAnIsolatedSkyLayer(GameTestHelper helper) {
        var level = helper.getLevel();
        var origin = helper.absolutePos(new BlockPos(1, 8, 1));
        var roadbed = new BlockPos((origin.getX() & ~15) + 8, origin.getY(), (origin.getZ() & ~15) + 8);
        var contiguousHill = roadbed.south(4);
        var cliffTop = contiguousHill.above(72);
        // 路面与高处薄岩层之间有足够净空；连续山体保持原挖方拒绝。
        var sky = roadbed.above(72);
        for (int y = roadbed.getY(); y < sky.getY(); y++) {
            // 清理测试结构自身的边界，避免屏障成为夹具里没有设计的地表。
            level.setBlock(roadbed.atY(y), Blocks.AIR.defaultBlockState(), 3);
        }
        level.setBlock(sky, Blocks.DEEPSLATE.defaultBlockState(), 3);
        for (int y = contiguousHill.getY() - 1; y <= cliffTop.getY(); y++) {
            level.setBlock(contiguousHill.atY(y), Blocks.STONE.defaultBlockState(), 3);
        }
        // 夹具列可落在模板范围外，先排除自然地形或其他测试在山顶上方留下的实块。
        for (int y = cliffTop.getY() + 1; y < level.getMaxBuildHeight(); y++) {
            level.setBlock(contiguousHill.atY(y), Blocks.AIR.defaultBlockState(), 3);
        }
        level.setBlock(roadbed.below(), Blocks.STONE.defaultBlockState(), 3);
        var centers = List.of(roadbed, roadbed.east());
        var station = new RoadSegmentPlacement(roadbed, List.of(roadbed));
        var grade = SegmentPaver.planGrade(level, station, 0, centers,
                new int[]{roadbed.getY(), roadbed.getY()}, false, true);
        if (grade.terrain()[0] != roadbed.getY()) {
            helper.fail("悬空岩层不应替代脚下地面。实际采样 " + grade.terrain()[0] + "，地面 " + roadbed.getY());
        }
        var hill = new RoadSegmentPlacement(contiguousHill, List.of(contiguousHill));
        var hillGrade = SegmentPaver.planGrade(level, hill, 0, List.of(contiguousHill, contiguousHill.east()),
                new int[]{roadbed.getY(), roadbed.getY()}, false, true);
        if (hillGrade.terrain()[0] != cliffTop.getY() + 1) {
            helper.fail("连续山体仍应认山顶，实际=" + hillGrade.terrain()[0]
                    + " 预期=" + (cliffTop.getY() + 1) + " 位置=" + contiguousHill);
        }
        var paved = SegmentPaver.paveSegment(level, new SegmentPaver.PaveRequest(null, station, 0,
                centers, new int[]{roadbed.getY(), roadbed.getY()}, grade, 0, List.of(Blocks.POLISHED_ANDESITE.defaultBlockState()),
                List.of(), RandomSource.create(1), new ModConfig(), null, false, false, null));
        if (!paved || !level.getBlockState(roadbed.below()).is(Blocks.POLISHED_ANDESITE)
                || !level.getBlockState(sky).is(Blocks.DEEPSLATE)) helper.fail("下方应实际铺路并保留悬空岩层");
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void templateLandingUsesThePlannedHalfBlockStep(GameTestHelper helper) {
        var level = helper.getLevel();
        BlockPos origin = helper.absolutePos(new BlockPos(2, 6, 2));
        var low = new BlockPos((origin.getX() & ~15) + 6, origin.getY(), origin.getZ());
        var high = low.east();
        // 土方栅格保留粗高度，实际列所属站不能误用它与定稿桥高比较。
        var bridge = new ArrayList<RoadSegmentPlacement>();
        for (int i = 0; i < 5; i++) {
            var station = low.east(i);
            bridge.add(new RoadSegmentPlacement(station, List.of(station.below(8))));
        }
        var geometry = new BridgeSegment(new boolean[]{true, true, true, true, true}, bridge,
                new int[]{low.getY(), low.getY() + 1, low.getY() + 1, low.getY() + 1, low.getY() + 1});
        // 复现模板把高侧也铺在低层，但后一个铺面本来应当高一格。
        level.setBlock(low, Blocks.AIR.defaultBlockState(), 3);
        level.setBlock(high, Blocks.AIR.defaultBlockState(), 3);
        level.setBlock(high.east(2), Blocks.AIR.defaultBlockState(), 3);
        level.setBlock(low.below(), Blocks.BIRCH_PLANKS.defaultBlockState(), 3);
        level.setBlock(high.below(), Blocks.BIRCH_PLANKS.defaultBlockState(), 3);
        var built = new BitSet();
        built.set(0, 5);
        var config = new ModConfig();
        level.setBlock(high.above(), Blocks.BEDROCK.defaultBlockState(), 3);
        if (BridgeBuilder.finishLandingPavement(level, new ChunkPos(low), null, config, geometry, built)
                || !level.getBlockState(low).isAir() || !level.getBlockState(high.above()).is(Blocks.BEDROCK)) {
            helper.fail("桥口净空受保护时须保留原甲板，不得先写低侧半砖");
        }
        level.setBlock(high.above(), Blocks.AIR.defaultBlockState(), 3);
        if (!BridgeBuilder.finishLandingPavement(level, new ChunkPos(low), null, config, geometry, built)) {
            helper.fail("净空开放后桥口应能接上定稿高程");
        }
        var step = level.getBlockState(low);
        if (!step.hasProperty(SlabBlock.TYPE) || step.getValue(SlabBlock.TYPE) != SlabType.BOTTOM
                || !level.getBlockState(high).is(Blocks.BIRCH_PLANKS)
                || !level.getBlockState(high.east(2)).is(Blocks.BIRCH_PLANKS)
                || !level.getBlockState(low.below()).is(Blocks.BIRCH_PLANKS)) {
            helper.fail("桥口铺面未形成半格过渡 " + step + " / " + level.getBlockState(high)
                    + " / " + level.getBlockState(high.east(2)) + " / " + level.getBlockState(low.below())
                    + " / 定稿 " + geometry.landingPavement(0) + " " + geometry.landingPavement(3));
        }
        helper.succeed();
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
        config.roadAppearance().setBumpCutEnabled(false);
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
        // 额外清障关闭时仍可通行，削平选项只在开启额外清障后处理净空以上的自然凸起。
        config.roadAppearance().setBumpCutEnabled(true);
        if (!AboveColumnClearer.clearTemplateBridgeHeadroom(level, List.of(natural), null, config)
                || !level.getBlockState(natural.above(4)).is(Blocks.STONE)) {
            helper.fail("关闭额外清障时只能清理必需净空");
        }
        config.roadAppearance().setForcedClearProtected(true);
        if (!AboveColumnClearer.clearTemplateBridgeHeadroom(level, List.of(natural), null, config)
                || !level.isEmptyBlock(natural.above(4))
                || !level.getBlockState(protectedColumn.above(2)).is(Blocks.BEDROCK)) {
            helper.fail("削平应遵守独立配置并保留保护块");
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
    public void longCurvedBridgeKeepsAWalkableDeckAcrossChunks(GameTestHelper helper) {
        var level = helper.getLevel();
        var anchor = helper.absolutePos(new BlockPos(1, 76, 1));
        var firstChunk = new ChunkPos(anchor);
        // 弦线贴着区块侧边，满幅侧弯会经过另一排区块。每隔 16 格的方块接缝也必须能走。
        var start = new BlockPos(firstChunk.getMinBlockX() + 2, anchor.getY(), firstChunk.getMaxBlockZ() - 1);
        int length = 112;
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int i = 0; i <= length; i++) {
            var p = start.east(i);
            stations.add(new RoadSegmentPlacement(p, List.of(p.north(2), p.north(), p, p.south(), p.south(2))));
        }
        var road = new RoadData(5, 0, List.of(), List.of(), stations,
                List.of(new RoadSpan(start, start.east(length), SpanType.BRIDGE)),
                Collections.nCopies(stations.size(), start.getY()), RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
        var config = new ModConfig();
        config.bridge().setPierMaxHeight(0);
        var snapshot = RoadSnapshot.from(List.of(road));
        var chunks = new ArrayList<ChunkPos>();
        int lastChunkX = new ChunkPos(start.east(length)).x;
        for (int cx = firstChunk.x; cx <= lastChunkX; cx++) {
            for (int cz = firstChunk.z - 1; cz <= firstChunk.z + 1; cz++) {
                level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, true);
                var chunk = new ChunkPos(cx, cz);
                if (!snapshot.queryChunk(cx, cz).isEmpty()) chunks.add(chunk);
            }
        }
        // 先从远岸往回做。检查使用真实路面，不使用同一套曲线投影来生成预期列。
        if (chunks.size() < 8) helper.fail("长桥夹具没有横跨足够多的区块");
        for (int i = 0; i <= length; i++) {
            for (int z = -7; z <= 7; z++) {
                var p = start.east(i).offset(0, -1, z);
                // 清空检测范围，旧地形或上一个测试留下的木板不能充当结果。
                for (int dy = 0; dy <= 2; dy++) {
                    var at = p.above(dy);
                    if (!level.isEmptyBlock(at)) level.setBlock(at, Blocks.AIR.defaultBlockState(), 2);
                }
            }
        }
        for (var chunk : chunks.reversed()) buildProgramSlice(helper, road, chunk, config);
        var previous = List.<BlockPos>of();
        int bend = 0;
        for (int i = 0; i <= length; i++) {
            var at = start.east(i);
            var open = new ArrayList<BlockPos>();
            var deck = new ArrayList<BlockPos>();
            for (int z = -7; z <= 7; z++) {
                var p = at.offset(0, 0, z);
                var floor = level.getBlockState(p.below());
                if ((floor.is(Blocks.BIRCH_PLANKS) || floor.is(Blocks.CHERRY_PLANKS)
                        || floor.is(Blocks.CHERRY_SLAB) || floor.is(Blocks.SEA_LANTERN))) {
                    deck.add(p);
                    if (level.isEmptyBlock(p) && level.isEmptyBlock(p.above())) open.add(p);
                }
            }
            if (open.size() < 3) helper.fail("长桥这一列没有连续、可走的甲板 " + at + " open=" + open);
            // 真实楼梯或桥栏不应让两列可走的截面只在对角相接。
            var previousSection = previous;
            if (i > 0 && open.stream().noneMatch(p -> previousSection.contains(p.west()))) {
                helper.fail("长桥相邻横断面没有正面相通，接缝 " + at);
            }
            // 曲线振幅在跨中达到最大值。由铺板测量，避免一侧栏杆改变净空中点。
            if (i == length / 2) {
                int firstOffset = deck.getFirst().getZ() - start.getZ();
                int lastOffset = deck.getLast().getZ() - start.getZ();
                bend = Math.abs((firstOffset + lastOffset) / 2);
            }
            if (i == 0 || i == length) {
                if (!open.contains(at)) helper.fail("桥头没有接回原中线 " + at);
            }
            previous = open;
        }
        if (bend != 5) helper.fail("长桥的真实甲板偏移应为五格，实际 " + bend);
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void narrowCutsKeepTheirBankGradeAndLeaveTheBedOpen(GameTestHelper helper) {
        var level = helper.getLevel();
        var anchor = helper.absolutePos(new BlockPos(1, 52, 1));
        var chunk = new ChunkPos(anchor);
        var east = new ChunkPos(chunk.x + 1, chunk.z);
        level.getChunkSource().getChunk(east.x, east.z, ChunkStatus.FULL, true);
        for (boolean wet : new boolean[]{false, true}) {
            var start = new BlockPos(chunk.getMinBlockX() + 5, anchor.getY(), chunk.getMinBlockZ() + (wet ? 10 : 4));
            int bedY = start.getY() - 12;
            int waterY = start.getY() - 3;
            var path = new ArrayList<BlockPos>();
            for (int i = 0; i < 24; i++) {
                var at = start.east(i);
                boolean inCut = i >= 8 && i <= 13;
                for (var p : List.of(at.north(), at, at.south())) {
                    // 清掉测试世界原始起伏，保证高度图只观测我们放入的沟床、岸面和水。
                    int top = level.getHeight(Heightmap.Types.WORLD_SURFACE, p.getX(), p.getZ());
                    for (int y = bedY + 1; y <= top; y++) {
                        var cell = p.atY(y);
                        if (!level.isEmptyBlock(cell)) level.setBlock(cell, Blocks.AIR.defaultBlockState(), 2);
                    }
                    level.setBlock(p.atY(inCut ? bedY : start.getY() - 1), Blocks.STONE.defaultBlockState(), 2);
                    if (wet && inCut) {
                        for (int y = bedY + 1; y <= waterY; y++) {
                            level.setBlock(p.atY(y), Blocks.WATER.defaultBlockState(), 2);
                        }
                    }
                }
                path.add(at);
            }
            // 精采读取同一组实际方块的水面和河床。洞底超过填方上限，误进普通铺路分支会拒绝。
            PathTerrainField terrain = new PathTerrainField() {
                public int seaLevel() { return level.getSeaLevel(); }
                public int height(int x, int z) { return level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z); }
                public int oceanFloor(int x, int z) { return level.getHeight(Heightmap.Types.OCEAN_FLOOR, x, z); }
                public boolean isColumnWater(int x, int z) { return height(x, z) > oceanFloor(x, z); }
                public boolean isNearWater(int x, int z, int distance) { return isColumnWater(x, z); }
                public Holder<Biome> biome(int x, int z) { return null; }
                public boolean contains(int x, int z) { return true; }
                public int step() { return 1; }
                public boolean hasAccurateSample(int x, int z) { return true; }
            };
            var middle = start.east(10);
            if (terrain.oceanFloor(middle.getX(), middle.getZ()) != bedY + 1
                    || terrain.isColumnWater(middle.getX(), middle.getZ()) != wet) {
                helper.fail("干湿夹具没有呈现预期的深沟 " + middle);
            }
            var exact = AccuratePathHeightResolver.resolve(path, terrain, null);
            var stations = exact.stream().map(p -> new RoadSegmentPlacement(p, List.of(p.north(), p, p.south()))).toList();
            var cache = new TerrainSamplingCache();
            List<RoadSpan> spans;
            try {
                spans = PathSpanExtractor.extractSpans(stations, level, cache, terrain, 2);
            } finally {
                cache.clear();
            }
            if (spans.size() != 1 || spans.getFirst().type() != SpanType.ROAD_CROSSING) {
                helper.fail("窄深沟应选择短跨，是否有水=" + wet + "，跨度=" + spans);
            }
            var road = new RoadData(3, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()), List.of(), stations,
                    spans, exact.stream().map(BlockPos::getY).toList(), RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
            var config = new ModConfig();
            config.roadAppearance().setRoadSignsEnabled(false);
            buildProgramSlice(helper, road, east, config);
            buildProgramSlice(helper, road, chunk, config);
            for (int i = 7; i <= 14; i++) {
                var p = start.east(i);
                for (var column : List.of(p.north(), p, p.south())) {
                    if (!level.getBlockState(column.below()).is(Blocks.STONE_BRICKS) || !level.isEmptyBlock(column)) {
                        helper.fail("短跨或岸边没有形成平顺实路 " + column + "，是否有水=" + wet);
                    }
                    if (i >= 8 && i <= 13 && (!level.getBlockState(column.atY(bedY)).is(Blocks.STONE)
                            || !level.getBlockState(column.atY(waterY)).is(wet ? Blocks.WATER : Blocks.AIR)
                            || !level.isEmptyBlock(column.below(2)))) {
                        helper.fail("短跨不应堵塞原河床或填平干沟 " + column + "，是否有水=" + wet);
                    }
                }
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

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void changedRoadHeightReplaysOnlyTheReplacedRoad(GameTestHelper helper) {
        var level = helper.getLevel();
        var anchor = helper.absolutePos(new BlockPos(1, 76, 1));
        var chunk = new ChunkPos(anchor);
        var firstStart = new BlockPos(chunk.getMinBlockX() + 4, anchor.getY(), chunk.getMinBlockZ() + 4);
        var otherStart = firstStart.south(7);
        var firstRoad = savedSurfaceRoad(firstStart, firstStart.getY());
        var otherRoad = savedSurfaceRoad(otherStart, otherStart.getY());
        var replacement = savedSurfaceRoad(firstStart, firstStart.getY() + 1);
        long firstId = RoadShardStorage.computeFingerprint(firstRoad);
        long otherId = RoadShardStorage.computeFingerprint(otherRoad);
        if (firstId == otherId || firstId != RoadShardStorage.computeFingerprint(replacement)) {
            helper.fail("夹具必须是两条不同道路，且替换路线只调高程、保留原指纹");
        }
        // 铺路会查看相邻列有无水，因此两条路共用一块干燥平地，旧路等高，新路只填一格。
        for (int x = -1; x <= 7; x++) {
            for (int z = -2; z <= 9; z++) {
                var column = firstStart.offset(x, 0, z);
                int top = level.getHeight(Heightmap.Types.WORLD_SURFACE, column.getX(), column.getZ());
                for (int y = column.getY(); y < top; y++) {
                    level.setBlock(column.atY(y), Blocks.AIR.defaultBlockState(), 2);
                }
                level.setBlock(column.below(), Blocks.STONE.defaultBlockState(), 2);
                level.setBlock(column.below(2), Blocks.STONE.defaultBlockState(), 2);
            }
        }

        try {
            RoadShardStorage.addRoads(level, List.of(firstRoad, otherRoad));
            var firstPavement = firstStart.east(3).below();
            var otherPavement = otherStart.east(3).below();
            var raisedPavement = firstPavement.above();
            if (PathFeature.replayLoadedChunk(level, chunk, 17) != PathFeature.LoadedPlacement.PLACED
                    || !RoadConstructionLedger.isComplete(level, chunk, firstId)
                    || !RoadConstructionLedger.isComplete(level, chunk, otherId)
                    || !level.getBlockState(firstPavement).is(Blocks.STONE_BRICKS)
                    || !level.getBlockState(otherPavement).is(Blocks.STONE_BRICKS)
                    || !level.isEmptyBlock(raisedPavement)) {
                helper.fail("两条旧路必须实际落块并结案，且新高程尚未有路面");
            }

            // 安山岩是普通可覆盖方块。误清另一条路的完工记录会把这个哨兵重新铺成石砖。
            level.setBlock(otherPavement, Blocks.POLISHED_ANDESITE.defaultBlockState(), 2);
            if (!level.getBlockState(otherPavement).is(Blocks.POLISHED_ANDESITE)) {
                helper.fail("同区块独立道路的路面哨兵没有放置成功");
            }
            RoadShardStorage.replaceRoad(level, firstId, replacement);
            if (RoadConstructionLedger.isSettled(level, chunk, firstId)
                    || !RoadConstructionLedger.isComplete(level, chunk, otherId)) {
                helper.fail("换高后必须只撤销被替换道路的完工记录");
            }
            if (PathFeature.replayLoadedChunk(level, chunk, 19) != PathFeature.LoadedPlacement.PLACED
                    || !level.getBlockState(raisedPavement).is(Blocks.STONE_BRICKS)
                    || !RoadConstructionLedger.isComplete(level, chunk, firstId)) {
                helper.fail("回填必须按新的高程实际铺路，再次记为完工");
            }
            if (!level.getBlockState(otherPavement).is(Blocks.POLISHED_ANDESITE)
                    || !RoadConstructionLedger.isComplete(level, chunk, otherId)) {
                helper.fail("回填不应重铺同区块另一条已完工的道路");
            }
        } finally {
            // 清理测试存档中的路线，避免背景回填影响同组其它真实方块夹具。
            RoadShardStorage.deleteRoad(level, firstId);
            RoadShardStorage.deleteRoad(level, otherId);
        }
        helper.succeed();
    }

    private static RoadData savedSurfaceRoad(BlockPos start, int feetY) {
        return savedSurfaceRoad(start, feetY, 7, Blocks.STONE_BRICKS);
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void movedRoadStationsScheduleReplayAcrossLoadedChunks(GameTestHelper helper) {
        var level = helper.getLevel();
        // 本用例跨三块并在后续刻验收，独立于共享模板区，避免邻近用例清空同列路基。
        var anchor = helper.absolutePos(new BlockPos(12289, 84, -4095));
        var firstChunk = new ChunkPos(anchor);
        var middleChunk = new ChunkPos(firstChunk.x + 1, firstChunk.z);
        var addedChunk = new ChunkPos(firstChunk.x + 2, firstChunk.z);
        var chunks = List.of(firstChunk, middleChunk, addedChunk);
        int feetY = anchor.getY();
        var start = new BlockPos(firstChunk.getMinBlockX() + 4, feetY, firstChunk.getMinBlockZ() + 4);
        var otherStart = start.east(16).south(7);
        var before = savedSurfaceRoad(start, feetY, 24, Blocks.STONE_BRICKS);
        var after = savedSurfaceRoad(start.below(), feetY - 1, 40, Blocks.COBBLESTONE);
        var other = savedSurfaceRoad(otherStart, feetY);
        long oldId = RoadShardStorage.computeFingerprint(before);
        long newId = RoadShardStorage.computeFingerprint(after);
        long otherId = RoadShardStorage.computeFingerprint(other);
        if (oldId == newId || otherId == newId || otherId == oldId) helper.fail("夹具必须实际换道路指纹");
        for (var chunk : chunks) {
            level.getChunk(chunk.x, chunk.z);
            level.setChunkForced(chunk.x, chunk.z, true);
        }
        // 测试区之外还有开局路网等待轮询，夹具从已排空的队列开始验证替换事件。
        DeferredInitialRoadConstructionService.clear(level);

        // 降低后的路面仍有石质地基，第三块只有新路线覆盖，不能靠撤销旧台账发现。
        for (int x = -1; x <= 40; x++) {
            for (int z = -2; z <= 9; z++) {
                var column = start.offset(x, 0, z);
                int top = level.getHeight(Heightmap.Types.WORLD_SURFACE, column.getX(), column.getZ());
                for (int y = feetY; y < top; y++) level.setBlock(column.atY(y), Blocks.AIR.defaultBlockState(), 2);
                for (int depth = 1; depth <= 3; depth++) {
                    level.setBlock(column.below(depth), Blocks.STONE.defaultBlockState(), 2);
                }
            }
        }
        Runnable cleanup = () -> {
            RoadShardStorage.deleteRoad(level, oldId);
            RoadShardStorage.deleteRoad(level, newId);
            RoadShardStorage.deleteRoad(level, otherId);
            DeferredInitialRoadConstructionService.recover(level);
            for (var chunk : chunks) level.setChunkForced(chunk.x, chunk.z, false);
        };
        var otherPavement = otherStart.east(3).below();
        try {
            RoadShardStorage.addRoads(level, List.of(before, other));
            var originalChunks = List.of(firstChunk, middleChunk);
            for (var chunk : originalChunks) {
                if (PathFeature.replayLoadedChunk(level, chunk, 41) != PathFeature.LoadedPlacement.PLACED
                        || !RoadConstructionLedger.isComplete(level, chunk, oldId)
                        || !level.getBlockState(start.east(chunk.getMinBlockX() - firstChunk.getMinBlockX() + 3)
                                .below()).is(Blocks.STONE_BRICKS)) helper.fail("旧道路在两块都应真实铺好");
            }
            if (!RoadConstructionLedger.isComplete(level, middleChunk, otherId)
                    || !RoadShardStorage.queryChunk(level, addedChunk).isEmpty()) helper.fail("旁路应结案且第三块原本无路");
            level.setBlock(otherPavement, Blocks.POLISHED_ANDESITE.defaultBlockState(), 2);

            // 早期版本删路会留下旧指纹台账。即使当前索引没有新键，也可能读到旧结案。
            RoadConstructionLedger.markAbandoned(level, firstChunk, newId);
            if (!RoadConstructionLedger.isSettled(level, firstChunk, newId)) helper.fail("旧存档台账夹具未写入");
            RoadShardStorage.replaceRoad(level, oldId, after);
        } catch (RuntimeException | Error failure) {
            cleanup.run();
            throw failure;
        }
        // 真实服务端刻推进共享额度和延迟队列，不能在同一刻反复调用调度器模拟时间。
        helper.runAfterDelay(60, () -> {
            try {
                for (int index = 0; index < chunks.size(); index++) {
                    var chunk = chunks.get(index);
                    var originalSurface = start.east(index * 16 + 3).below();
                    if (!RoadConstructionLedger.isComplete(level, chunk, newId)
                            || !level.getBlockState(originalSurface.below()).is(Blocks.COBBLESTONE)
                            || !level.isEmptyBlock(originalSurface)) helper.fail("正常 tick 必须降低路面并铺好区块 " + chunk);
                    if (RoadConstructionLedger.isSettled(level, chunk, oldId)) helper.fail("旧道路台账必须撤销 " + chunk);
                }
                if (!level.getBlockState(otherPavement).is(Blocks.POLISHED_ANDESITE)
                        || !RoadConstructionLedger.isComplete(level, middleChunk, otherId)) {
                    helper.fail("旁路完工记录和路面不得重写");
                }
            } finally {
                cleanup.run();
            }
            helper.succeed();
        });
    }

    private static RoadData savedSurfaceRoad(BlockPos start, int feetY, int count, Block pavement) {
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int i = 0; i < count; i++) {
            var center = start.east(i);
            stations.add(new RoadSegmentPlacement(center, List.of(center.north(), center, center.south())));
        }
        // 中线坐标与施工脚面分别保存，便于区分只改剖面和重新布站。
        return new RoadData(3, 0, List.of(pavement.defaultBlockState()), List.of(), stations, List.of(),
                Collections.nCopies(stations.size(), feetY), RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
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
        // 普通落块也使用同一个施工端口，材料建立在各自的定稿夹具上。
        var inputs = new ConstructionStationWork.Inputs(road, 1, chunk, slice, config, true, road.roadType(),
                road.width(), road.materials(), road.slabMaterials(), stations, frame.middlePositions(), ranges.isBridge(),
                ranges.mergedRanges(), ranges.skipSegments(), ConstructionSpanMasks.of(road, config.bridgeRampSegments()),
                false, false, null, null, geometry, context, frame);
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
        if (!BridgeSegmentPlanner.processSegment(helper.getLevel(), new BridgeSegmentPlanner.SegmentRequest(
                road, station, station.middlePos(), stations.get(index - 1).middlePos(),
                stations.get(index + 1).middlePos(), feet, index, cfg,
                List.of(new int[]{0, 4}), index, context, geometry.getLine(index)))) {
            throw new AssertionError("程序桥未进入真实施工，站点 " + index + "，区块 " + chunk);
        }
    }
}
