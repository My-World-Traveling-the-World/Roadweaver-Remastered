/* 文件职责：在同一存档和锁高端点上独立改变寻路权重，再用统一的修坡与施工条件比较候选。 */
package net.shiroha233.roadweaver.tuning;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.pathfinding.PathfinderFactory;
import net.shiroha233.roadweaver.pathlogic.structures.BenchmarkPlanningScope;

/** 仅扫描平面代价。定稿统一走默认配置，避免改变评价标准后再比较分数。 */
public final class SavedTerrainWeightReplay {
    private SavedTerrainWeightReplay() {}

    private record Sample(String name, String terrain, int x, int z, int endX, int endZ) {}

    private static final List<Sample> SAMPLES = List.of(
            new Sample("west", "saved-west-recovery-region", -14688, 8864, -14496, 9056),
            new Sample("east", "saved-east-recovery-region", -12128, 8864, -11936, 9056),
            new Sample("snow", "snow", 876, 324, 908, 268),
            new Sample("lake", "lake-29", -14624, 8256, -14624, 8512),
            new Sample("oblique", "lake-29", -14752, 8272, -14496, 8368));

    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("需要存档 CSV 目录和结果目录");
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        for (Sample sample : SAMPLES) {
            Path csv = Path.of(args[0], "j8-" + sample.terrain() + ".csv");
            Path output = Path.of(args[1], sample.name());
            Files.createDirectories(output);
            var terrain = RealTerrain.load(csv.toString());
            BlockPos start = point(terrain, sample.x(), sample.z());
            BlockPos end = point(terrain, sample.endX(), sample.endZ());
            var paths = new ArrayList<Path>();
            for (int step : new int[]{8, 4, 2}) {
                var field = new RealTerrainField(terrain, step);
                for (int grade : new int[]{1, 0, 2, 4, 16}) {
                    search(field, start, end, grade, 36, output, paths);
                }
                // 默认群系权重为 2，水陆差价 0、12、36、108 分别对应倍率 1、1.25、1.5、1.75。
                for (int water : new int[]{0, 12, 108}) {
                    search(field, start, end, 1, water, output, paths);
                }
            }
            var endpoints = new ProfileReplayMetrics.Endpoints(start, end);
            var results = SavedRouteProfileReplay.run(csv, terrain, output, endpoints, 5, paths);
            for (var result : results) summarize(result, terrain);
        }
    }

    private static BlockPos point(RealTerrain terrain, int x, int z) {
        if (!terrain.contains(x, z)) throw new IllegalArgumentException("端点超出采样范围");
        return new BlockPos(x, terrain.surfaceY(x, z), z);
    }

    private static void search(RealTerrainField field, BlockPos start, BlockPos end, int grade, int water,
                               Path output, List<Path> paths) throws Exception {
        var config = new PathfindingCostConfig();
        config.setPathGridStep(field.step());
        config.setFinslerGradeWeight(grade);
        config.setBiomeCostWater(water);
        var finder = PathfinderFactory.create(PathfindingCostConfig.PathfindingAlgorithm.BAND);
        Path input = output.resolve("s" + field.step() + "-g" + grade + "-w" + water + ".txt");
        try (var ignored = BenchmarkPlanningScope.openWithoutStructures()) {
            var result = finder.findRawPath(start, end, null, null, field, config);
            if (!result.hasRawPath()) {
                System.out.println("WEIGHT " + input + " search-failed");
                return;
            }
            try (var writer = Files.newBufferedWriter(input)) {
                for (BlockPos p : result.rawPath()) {
                    writer.write("0 " + p.getX() + " " + p.getZ() + " " + p.getY());
                    writer.newLine();
                }
            }
            paths.add(input);
        }
    }

    private static void summarize(Map<String, Object> report, RealTerrain terrain) throws Exception {
        if (!(report.get("roadFile") instanceof String file)) {
            System.out.println("WEIGHT " + report.get("input") + " " + report.get("result"));
            return;
        }
        var road = SharedRouteObjectiveReplay.readRoad(Path.of(file));
        var path = ProfileReplayMetrics.profile(road);
        var quality = RouteQualityMetrics.of(path, terrain);
        System.out.printf(Locale.ROOT, "WEIGHT %s %s %.3f %.0f %.3f %.4f%n", report.get("input"),
                report.get("result"), quality.pathLength, quality.totalClimb, waterDistance(path, terrain),
                ProfileReplayMetrics.maxWindowGrade(path));
    }

    /** 按定稿单位站的水平边长计算，岸边一湿一干各占半条边。 */
    private static double waterDistance(List<BlockPos> path, RealTerrain terrain) {
        double distance = 0;
        for (int i = 1; i < path.size(); i++) {
            var a = path.get(i - 1);
            var b = path.get(i);
            double half = ProfileReplayMetrics.horizontal(a, b) / 2;
            if (terrain.isWater(a.getX(), a.getZ())) distance += half;
            if (terrain.isWater(b.getX(), b.getZ())) distance += half;
        }
        return distance;
    }
}
