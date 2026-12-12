/* 文件职责：在同一存档和锁高端点上独立改变寻路权重，再用统一的修坡与施工条件比较候选。 */
package net.shiroha233.roadweaver.tuning;

import java.io.IOException;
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
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.pathfinding.PathfinderFactory;
import net.shiroha233.roadweaver.pathlogic.structures.BenchmarkPlanningScope;
import net.shiroha233.roadweaver.planning.SavedRouteSplice;
import net.shiroha233.roadweaver.planning.terrain.SavedRepairWindow;

/** 扫描平面代价或重放默认路线的单次局修。两种模式均使用相同的定稿配置。 */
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
        boolean repair = args.length == 3 && args[2].equals("--repair");
        if (args.length != 2 && !repair) throw new IllegalArgumentException("需要存档 CSV 目录、结果目录，可选 --repair");
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var failed = new ArrayList<String>();
        for (Sample sample : SAMPLES) {
            Path csv = Path.of(args[0], "j8-" + sample.terrain() + ".csv");
            Path output = Path.of(args[1], sample.name());
            Files.createDirectories(output);
            var terrain = RealTerrain.load(csv.toString());
            BlockPos start = point(terrain, sample.x(), sample.z());
            BlockPos end = point(terrain, sample.endX(), sample.endZ());
            var endpoints = new ProfileReplayMetrics.Endpoints(start, end);
            if (repair) {
                if (!replayDefault(csv, terrain, output, endpoints)) failed.add(sample.name());
                continue;
            }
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
            var results = SavedRouteProfileReplay.run(csv, terrain, output, endpoints, 5, paths);
            for (var result : results) summarize(result, terrain);
        }
        if (!failed.isEmpty()) throw new IllegalStateException("仍有路线未通过离线定稿：" + failed);
    }

    /** 单独保留首轮和局修的复算输入，避免修复后的结果覆盖原始拒绝见证。 */
    private static boolean replayDefault(Path csv, RealTerrain terrain, Path output,
                                         ProfileReplayMetrics.Endpoints endpoints) throws Exception {
        var paths = new ArrayList<Path>();
        search(new RealTerrainField(terrain, 8), endpoints.start(), endpoints.end(), 1, 36, output, paths);
        if (paths.isEmpty()) return false;
        var first = SavedRouteProfileReplay.run(csv, terrain, output, endpoints, 5, paths).getFirst();
        summarize(first, terrain);
        if (!(first.get("profileConflict") instanceof ProfileConflict conflict) || conflict.repairCenter() == null) {
            return "offline-candidate-valid".equals(first.get("result"));
        }
        var window = new SavedRepairWindow(new RealTerrainField(terrain, 2), conflict.repairCenter(), 100);
        var original = SharedRouteObjectiveReplay.readPath(paths.getFirst(), 0);
        var splice = SavedRouteSplice.firstAvailable(original, window);
        if (splice.isEmpty()) return false;
        var candidate = splice.get();
        Path local = Files.createDirectories(output.resolve("repair"));
        Path input = local.resolve("slice-" + candidate.start() + "-" + candidate.end() + ".txt");
        writePath(input, candidate.merged());
        var repaired = SavedRouteProfileReplay.run(csv, terrain, local, endpoints, 5, List.of(input)).getFirst();
        summarize(repaired, terrain);
        return "offline-candidate-valid".equals(repaired.get("result"));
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
            writePath(input, result.rawPath());
            paths.add(input);
        }
    }

    private static void writePath(Path input, List<BlockPos> path) throws IOException {
        try (var writer = Files.newBufferedWriter(input)) {
            for (BlockPos p : path) {
                writer.write("0 " + p.getX() + " " + p.getZ() + " " + p.getY());
                writer.newLine();
            }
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
