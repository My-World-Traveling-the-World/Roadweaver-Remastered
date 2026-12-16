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
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.solverbridge.PathfinderFactory;
import net.shiroha233.roadweaver.pathlogic.structures.BenchmarkPlanningScope;
import net.shiroha233.roadweaver.planning.SavedRouteSplice;
import net.shiroha233.roadweaver.planning.terrain.SavedRepairWindow;
import net.shiroha233.roadweaver.tuning.SavedRouteProfileReplay.Input;

/** 扫描平面代价、回放局修或对比填方配置，保留每次定稿的独立输入。 */
public final class SavedTerrainWeightReplay {
    private SavedTerrainWeightReplay() {}

    private record Sample(String name, String terrain, int x, int z, int endX, int endZ) {}

    /** 从旧档主世界单独截取两块 128×128 地表。高山样本保留首轮及局修锁高冲突。 */
    private record RegionSample(Sample sample, int minX, int minZ) {
        Sample export(Path region, Path output) throws Exception {
            var directory = Files.createDirectories(output.resolve(sample.name()));
            SavedTerrainExport.main(new String[]{region.resolve(sample.terrain()).toString(),
                    directory.resolve("terrain.csv").toString(), Integer.toString(minX), Integer.toString(minZ),
                    "128", "128"});
            return sample;
        }
    }

    private static final List<RegionSample> EXTRA = List.of(
            new RegionSample(new Sample("peak", "r.2.0.mca", 1040, 352, 1120, 336), 1024, 256),
            new RegionSample(new Sample("river", "r.-4.2.mca", -2016, 1304, -2000, 1376), -2032, 1296));

    private static final List<Sample> SAMPLES = List.of(
            new Sample("west", "range-west", -14688, 8864, -14496, 9056),
            new Sample("east", "range-east", -12128, 8864, -11936, 9056),
            new Sample("snow", "snow", 876, 324, 908, 268),
            new Sample("lake", "lake-29", -14624, 8256, -14624, 8512),
            new Sample("oblique", "lake-29", -14752, 8272, -14496, 8368));

    public static void main(String[] args) throws Exception {
        boolean allWidths = args.length == 7 && args[2].equals("--all-widths");
        boolean both = allWidths || args.length == 7 && args[2].equals("--both-directions");
        boolean extra = args.length == 3 && args[2].equals("--extra-terrain");
        boolean check = args.length == 3 && args[2].equals("--check-defaults");
        boolean repair = check || args.length == 3 && args[2].equals("--repair");
        boolean compareFill = args.length == 3 && args[2].equals("--compare-fill");
        if (args.length != 2 && !repair && !compareFill && !extra && !both) throw new IllegalArgumentException(
                "需要存档 CSV 目录、结果目录，可选 --repair、--check-defaults 或 --compare-fill。"
                        + "--extra-terrain 首参数为主世界 region 目录。单份 CSV 可用 --both-directions 或 --all-widths，后接 x z endX endZ");
        SavedRouteProfileReplay.prepareOutput(Path.of(args[1]), args);
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        if (both) {
            var terrain = RealTerrain.load(args[0]);
            var start = point(terrain, Integer.parseInt(args[3]), Integer.parseInt(args[4]));
            var end = point(terrain, Integer.parseInt(args[5]), Integer.parseInt(args[6]));
            compareDirections(Path.of(args[0]), terrain, Path.of(args[1]), start, end, allWidths);
            return;
        }
        var failed = new ArrayList<String>();
        var samples = new ArrayList<Sample>();
        if (extra) {
            for (var area : EXTRA) samples.add(area.export(Path.of(args[0]), Path.of(args[1])));
        } else {
            samples.addAll(SAMPLES);
        }
        for (Sample sample : samples) {
            Path output = Path.of(args[1], sample.name());
            Files.createDirectories(output);
            Path csv = extra ? output.resolve("terrain.csv") : Path.of(args[0], "j8-" + sample.terrain() + ".csv");
            if (sample.terrain().startsWith("range-") && Files.notExists(csv)) {
                csv = Path.of(args[0], "j8-saved-" + sample.name() + "-recovery-region.csv");
            }
            var terrain = RealTerrain.load(csv.toString());
            BlockPos start = point(terrain, sample.x(), sample.z());
            BlockPos end = point(terrain, sample.endX(), sample.endZ());
            var endpoints = new ProfileReplayMetrics.Endpoints(start, end);
            if (compareFill || repair || extra) {
                var raw = search(new RealTerrainField(terrain, 8), start, end, 1, 36, output);
                if (compareFill) {
                    if (!compareFill(csv, terrain, output, endpoints, raw)) failed.add(sample.name());
                    continue;
                }
                var result = replayDefault(csv, terrain, output, endpoints, raw, 5);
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

    /** 三档对照沿用同一方向的粗稿。全宽对照从粗搜起绑定实际路宽，路肩代价随之变化。 */
    private static void compareDirections(Path csv, RealTerrain terrain, Path output,
                                          BlockPos a, BlockPos b, boolean allWidths) throws Exception {
        int[] widths = allWidths ? new int[]{1, 3, 5, 7, 9, 11, 13, 15} : new int[]{3, 5, 7};
        var failures = new ArrayList<String>();
        for (var endpoints : List.of(new ProfileReplayMetrics.Endpoints(a, b), new ProfileReplayMetrics.Endpoints(b, a))) {
            String direction = endpoints.start().equals(a) ? "forward" : "reverse";
            var group = Files.createDirectories(output.resolve(direction));
            var field = new RealTerrainField(terrain, 8);
            var shared = allWidths ? null : search(field, endpoints.start(), endpoints.end(), 1, 36, group);
            for (int width : widths) {
                var outputForWidth = Files.createDirectories(group.resolve("width-" + width));
                Map<String, Object> result;
                try (var scope = SavedRouteProfileReplay.bindSettings(width)) {
                    var raw = allWidths
                            ? search(field, endpoints.start(), endpoints.end(), 1, 36, outputForWidth)
                            : shared;
                    result = replayWithRepairs(csv, terrain, outputForWidth, endpoints, raw, width);
                }
                if (!"offline-candidate-valid".equals(result.get("result"))) {
                    failures.add(direction + "/" + width + " " + result.get("result"));
                    continue;
                }
                var road = SharedRouteObjectiveReplay.readRoad(Path.of(result.get("roadFile").toString()));
                var path = ProfileReplayMetrics.profile(road);
                var pavement = (Map<?, ?>) result.get("pavement");
                if (!path.getFirst().equals(endpoints.start()) || !path.getLast().equals(endpoints.end())
                        || !Integer.valueOf(0).equals(pavement.get("centerColumnsMissing"))
                        || (double) pavement.get("maxCenterStep") > 1.0) {
                    failures.add(direction + "/" + width + " 接坡或铺面不连续");
                }
            }
        }
        if (!failures.isEmpty()) throw new IllegalStateException("双向回放失败：" + failures);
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

    /** 各宽度复用同一折线与锁高端点。默认预算允许局修，加填组只比较首轮。 */
    private static boolean compareFill(Path csv, RealTerrain terrain, Path output,
                                    ProfileReplayMetrics.Endpoints endpoints, Input raw) throws Exception {
        boolean passed = true;
        for (int width : new int[]{3, 5, 7}) {
            Path group = output.resolve("width-" + width);
            var baseline = replayDefault(csv, terrain, group.resolve("default"), endpoints, raw, width);
            passed &= "offline-candidate-valid".equals(baseline.get("result"));
            if (raw.searchFailed()) return false;
            for (int fill : new int[]{3, 4, 5}) {
                var settings = ConfigService.routeSettings().snapshot();
                settings.terrainProfile().setPlainSurfaceFillMaxBlocks(fill);
                try (var scope = ConfigService.useRouteSettings(settings)) {
                    var row = SavedRouteProfileReplay.run(csv, terrain, group.resolve("fill-" + fill),
                            endpoints, width, List.of(raw)).getFirst();
                    summarize(row, terrain);
                    passed &= "offline-candidate-valid".equals(row.get("result"))
                            || "profile-rejected".equals(row.get("result"));
                }
            }
        }
        return passed;
    }

    /** 单独保留首轮和局修的复算输入，避免修复后的结果覆盖原始拒绝见证。 */
    private static Map<String, Object> replayDefault(Path csv, RealTerrain terrain, Path output,
                                         ProfileReplayMetrics.Endpoints endpoints, Input raw, int width) throws Exception {
        try (var scope = SavedRouteProfileReplay.bindSettings(width)) {
            return replayWithRepairs(csv, terrain, output, endpoints, raw, width);
        }
    }

    private static Map<String, Object> replayWithRepairs(Path csv, RealTerrain terrain, Path output,
                                         ProfileReplayMetrics.Endpoints endpoints, Input raw, int width) throws Exception {
        var first = SavedRouteProfileReplay.run(csv, terrain, output, endpoints, width, List.of(raw)).getFirst();
        summarize(first, terrain);
        if (!(first.getOrDefault("profileConflict", first.get("recoveryConflict")) instanceof ProfileConflict conflict)
                || conflict.repairCenter() == null) {
            return first;
        }
        var path = SharedRouteObjectiveReplay.readPath(raw.file(), 0);
        var result = first;
        for (int step : new int[]{2, 1}) {
            var window = new SavedRepairWindow(new RealTerrainField(terrain, step), conflict, 100);
            var splice = SavedRouteSplice.firstAvailable(path, window);
            // 两格网格可能跨过唯一通道。搜空时沿用原稿和同一冲突中心，逐格再搜一次。
            if (splice.isEmpty()) {
                if (step > 1 && conflict.allowsUnitRepair()) continue;
                break;
            }
            var candidate = splice.get();
            path = candidate.merged();
            Path local = Files.createDirectories(output.resolve(step == 2 ? "repair" : "unit-repair"));
            Path input = local.resolve("slice-" + candidate.start() + "-" + candidate.end() + ".txt");
            writePath(input, path);
            result = SavedRouteProfileReplay.run(csv, terrain, local, endpoints, width,
                    List.of(new Input(input, false))).getFirst();
            summarize(result, terrain);
            if (!(result.getOrDefault("profileConflict", result.get("recoveryConflict")) instanceof ProfileConflict next)
                    || !next.allowsUnitRepair()) break;
            conflict = next;
        }
        return result;
    }

    /** 只对这批冻结的五格宽默认路线复核起伏和整路窗口，绕行长度仅用于观察。 */
    private static boolean matchesBaseline(Sample sample, Map<String, Object> report) throws IOException {
        String hash = switch (sample.terrain()) {
            case "range-west" -> "b7dac14a4e2c1535872fc63e556349f6a3e6f0b8b3ae8c0db6ea385cb8fa137e";
            case "range-east" -> "850a6fa597fc0d707078113d2ebe457a91bbef15cfeee2aef76c39fcc0d6f209";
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
                    case "oblique" -> 9;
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
