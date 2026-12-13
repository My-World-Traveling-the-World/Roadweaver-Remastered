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
import net.shiroha233.roadweaver.tuning.SavedRouteProfileReplay.Input;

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
        boolean check = args.length == 3 && args[2].equals("--check-defaults");
        boolean repair = check || args.length == 3 && args[2].equals("--repair");
        if (args.length != 2 && !repair) throw new IllegalArgumentException(
                "需要存档 CSV 目录、结果目录，可选 --repair 或 --check-defaults");
        SavedRouteProfileReplay.prepareOutput(Path.of(args[1]), args);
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
                var result = replayDefault(csv, terrain, output, endpoints);
                if (!"offline-candidate-valid".equals(result.get("result"))
                        || check && !matchesBaseline(sample, result)) failed.add(sample.name());
                continue;
            }
            var paths = new ArrayList<Input>();
            for (int step : new int[]{8, 4, 2}) {
                var field = new RealTerrainField(terrain, step);
                for (int grade : new int[]{1, 0, 2, 4, 16}) {
                    paths.add(search(field, start, end, grade, 36, output));
                }
                // 默认群系权重为 2，水陆差价 0、12、36、108 分别对应倍率 1、1.25、1.5、1.75。
                for (int water : new int[]{0, 12, 108}) {
                    paths.add(search(field, start, end, 1, water, output));
                }
            }
            var results = SavedRouteProfileReplay.run(csv, terrain, output, endpoints, 5, paths);
            for (var result : results) summarize(result, terrain);
            if (!completeScan(results, 24)) failed.add(sample.name());
        }
        if (!failed.isEmpty()) throw new IllegalStateException("搜索、默认定稿或质量回归失败：" + failed);
    }

    /** 探索不同权重允许求坡拒绝，但每个参数键必须有且只有一个搜索结果。 */
    static boolean completeScan(List<Map<String, Object>> results, int expected) {
        var counts = results.stream().collect(java.util.stream.Collectors.groupingBy(
                row -> row.get("result"), java.util.stream.Collectors.counting()));
        System.out.println("WEIGHT totals " + counts);
        return results.size() == expected && results.stream().map(r -> r.get("input")).distinct().count() == expected
                && !counts.containsKey("search-failed") && !counts.containsKey("replay-error")
                && !counts.containsKey("recovery-input-incomplete");
    }

    /** 单独保留首轮和局修的复算输入，避免修复后的结果覆盖原始拒绝见证。 */
    private static Map<String, Object> replayDefault(Path csv, RealTerrain terrain, Path output,
                                         ProfileReplayMetrics.Endpoints endpoints) throws Exception {
        var raw = search(new RealTerrainField(terrain, 8), endpoints.start(), endpoints.end(), 1, 36, output);
        var first = SavedRouteProfileReplay.run(csv, terrain, output, endpoints, 5, List.of(raw)).getFirst();
        summarize(first, terrain);
        if (!(first.get("profileConflict") instanceof ProfileConflict conflict) || conflict.repairCenter() == null) {
            return first;
        }
        var window = new SavedRepairWindow(new RealTerrainField(terrain, 2), conflict.repairCenter(), 100);
        var original = SharedRouteObjectiveReplay.readPath(raw.file(), 0);
        var splice = SavedRouteSplice.firstAvailable(original, window);
        if (splice.isEmpty()) return first;
        var candidate = splice.get();
        Path local = Files.createDirectories(output.resolve("repair"));
        Path input = local.resolve("slice-" + candidate.start() + "-" + candidate.end() + ".txt");
        writePath(input, candidate.merged());
        var repaired = SavedRouteProfileReplay.run(csv, terrain, local, endpoints, 5,
                List.of(new Input(input, false))).getFirst();
        summarize(repaired, terrain);
        return repaired;
    }

    /** 只对这批冻结的五格宽默认路线复核起伏和整路窗口，绕行长度仅用于观察。 */
    private static boolean matchesBaseline(Sample sample, Map<String, Object> report) throws IOException {
        String hash = switch (sample.terrain()) {
            case "saved-west-recovery-region" -> "b7dac14a4e2c1535872fc63e556349f6a3e6f0b8b3ae8c0db6ea385cb8fa137e";
            case "saved-east-recovery-region" -> "850a6fa597fc0d707078113d2ebe457a91bbef15cfeee2aef76c39fcc0d6f209";
            case "snow" -> "f42cc121498019d866bb90adf22f630032331ab04ac60393704d5776135fb55c";
            case "lake-29" -> "a65004f2028502951d2ef1b1c452a3cdc95be074394d839b12a9e3dcd7a18732";
            default -> throw new IllegalArgumentException(sample.terrain());
        };
        if (!hash.equals(report.get("terrainSha256")) || !"loose".equals(report.get("gradeCap"))
                || !"LEGACY".equalsIgnoreCase(report.get("profileMode").toString())
                || !Integer.valueOf(1).equals(report.get("bridgeMinWaterDepth"))) {
            throw new IllegalArgumentException("地形或配置与默认基线不符：" + sample.name());
        }
        var road = SharedRouteObjectiveReplay.readRoad(Path.of(report.get("roadFile").toString()));
        var pavement = (Map<?, ?>) report.get("pavement");
        return Integer.valueOf(0).equals(pavement.get("centerColumnsMissing"))
                && (double) pavement.get("maxCenterStep") <= 1.0
                && smoothAndContinuous(ProfileReplayMetrics.profile(road), switch (sample.name()) {
                    case "west" -> 18;
                    case "east" -> 12;
                    case "snow" -> 34;
                    case "lake" -> 7;
                    case "oblique" -> 33;
                    default -> throw new IllegalArgumentException(sample.name());
                });
    }

    static boolean smoothAndContinuous(List<BlockPos> profile, int maxClimb) {
        if (profile.size() < 2) return false;
        for (int i = 1; i < profile.size(); i++) {
            double step = ProfileReplayMetrics.horizontal(profile.get(i - 1), profile.get(i));
            if (step == 0 || step > Math.sqrt(2)) return false;
        }
        return RouteQualityMetrics.of(profile, (x, z) -> false).totalClimb <= maxClimb
                && ProfileReplayMetrics.maxWindowGrade(profile) <= 1.0 / 7 + 1e-9;
    }

    private static BlockPos point(RealTerrain terrain, int x, int z) {
        if (!terrain.contains(x, z)) throw new IllegalArgumentException("端点超出采样范围");
        return new BlockPos(x, terrain.surfaceY(x, z), z);
    }

    private static Input search(RealTerrainField field, BlockPos start, BlockPos end, int grade, int water,
                               Path output) throws Exception {
        var config = new PathfindingCostConfig();
        config.setPathGridStep(field.step());
        config.setFinslerGradeWeight(grade);
        config.setBiomeCostWater(water);
        var finder = PathfinderFactory.create(PathfindingCostConfig.PathfindingAlgorithm.BAND);
        Path input = output.resolve("s" + field.step() + "-g" + grade + "-w" + water + ".txt");
        try (var ignored = BenchmarkPlanningScope.openWithoutStructures()) {
            var result = finder.findRawPath(start, end, null, null, field, config);
            if (!result.hasRawPath()) return new Input(input, true);
            writePath(input, result.rawPath());
            return new Input(input, false);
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
