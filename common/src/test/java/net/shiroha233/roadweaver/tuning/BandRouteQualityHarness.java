/* 文件职责：用冻结的合成地形与统一质量指标测量新版 BAND 路线。 */
package net.shiroha233.roadweaver.tuning;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig.PathfindingAlgorithm;
import net.shiroha233.roadweaver.pathfinding.PathResult;
import net.shiroha233.roadweaver.solverbridge.PathfinderFactory;
import net.shiroha233.roadweaver.pathlogic.structures.BenchmarkPlanningScope;

/** 新旧算法对照入口使用相同种子、端点、网格间距与路线质量指标。 */
public final class BandRouteQualityHarness {
    private static final int GRID_STEP = 4;
    private static final int START_X = 64;
    private static final int START_Z = 64;
    private static final int END_X = 960;
    private static final int END_Z = 960;

    private BandRouteQualityHarness() {}

    public static void main(String[] args) {
        long seedFrom = 0;
        long seedTo = 3;
        long dumpSeed = -1;
        double gradeWeight = 1.0D;
        for (int index = 0; index < args.length; index++) {
            switch (args[index]) {
                case "--seed-from" -> seedFrom = Long.parseLong(args[++index]);
                case "--seed-to" -> seedTo = Long.parseLong(args[++index]);
                case "--dump-seed" -> dumpSeed = Long.parseLong(args[++index]);
                case "--grade-weight" -> gradeWeight = Double.parseDouble(args[++index]);
                default -> throw new IllegalArgumentException("未知参数：" + args[index]);
            }
        }
        if (seedTo < seedFrom) throw new IllegalArgumentException("种子范围倒置");

        System.err.printf("BAND step=%d gradeWeight=%.2f seeds=%d..%d dumpSeed=%d%n",
                GRID_STEP, gradeWeight, seedFrom, seedTo, dumpSeed);
        System.out.println(RouteQualityMetrics.csvHeader());
        for (long seed = seedFrom; seed <= seedTo; seed++) printSeed(seed, gradeWeight, seed == dumpSeed);
    }

    private static void printSeed(long seed, double gradeWeight, boolean dump) {
        var terrain = new SyntheticTerrain(seed);
        var field = new SyntheticTerrainField(terrain, GRID_STEP);
        var start = new BlockPos(START_X, terrain.surfaceY(START_X, START_Z), START_Z);
        var end = new BlockPos(END_X, terrain.surfaceY(END_X, END_Z), END_Z);
        var config = new PathfindingCostConfig();
        config.setPathGridStep(GRID_STEP);
        config.setFinslerGradeWeight(gradeWeight);

        PathResult result;
        try (var ignored = BenchmarkPlanningScope.openWithoutStructures()) {
            result = PathfinderFactory.create(PathfindingAlgorithm.BAND)
                    .findRawPath(start, end, null, null, field, config);
        }
        if (!result.hasRawPath()) {
            System.out.println(seed + ",false" + ",".repeat(12));
            return;
        }
        if (dump) {
            for (BlockPos position : result.rawPath()) {
                System.err.println(seed + " " + position.getX() + " " + position.getZ() + " " + position.getY()
                        + (terrain.isWater(position.getX(), position.getZ()) ? " W" : ""));
            }
        }
        System.out.println(RouteQualityMetrics.of(result.rawPath(), terrain).toCsv(seed));
    }
}
