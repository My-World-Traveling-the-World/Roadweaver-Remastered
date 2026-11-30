package net.shiroha233.roadweaver.gametest;

import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.block.Blocks;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.decoration.system.AboveColumnClearer;
import net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner;
import net.shiroha233.roadweaver.pathlogic.metrics.RoadQualityMetrics;

import java.util.ArrayList;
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
}
