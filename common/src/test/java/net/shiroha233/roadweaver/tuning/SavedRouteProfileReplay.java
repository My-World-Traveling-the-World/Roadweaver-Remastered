/* 文件职责：将同一存档的原始路线接到正式精采修坡、求高、跨度重建和离线定稿检查。 */
package net.shiroha233.roadweaver.tuning;

import com.google.gson.GsonBuilder;
import java.io.DataOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.constants.GradeCap;
import net.shiroha233.roadweaver.config.sub.RoadGenerationConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathfinding.PathSpanExtractor;
import net.shiroha233.roadweaver.pathlogic.core.TargetYComputation;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathFinalizeOps;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator;
import net.shiroha233.roadweaver.pathlogic.structures.BenchmarkPlanningScope;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadPlanConsistencyService;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadWaterValidator;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadStructureValidator;
import net.shiroha233.roadweaver.planning.PlanningUtils;

/** 仅输出列高模型下的离线候选，世界发布、真实建筑保护和实际施工仍由实机验证。 */
public final class SavedRouteProfileReplay {
    private SavedRouteProfileReplay() {}

    public static void main(String[] args) throws Exception {
        if (args.length < 3) throw new IllegalArgumentException("参数为地形 CSV、输出目录及一个或多个原始路线文件");
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var terrainFile = Path.of(args[0]);
        var output = Path.of(args[1]);
        Files.createDirectories(output);
        var terrain = RealTerrain.load(terrainFile.toString());
        var results = new ArrayList<Map<String, Object>>();
        try {
            for (int index = 2; index < args.length; index++) {
                var input = Path.of(args[index]);
                try (var access = new SavedTerrainAccess(terrain);
                     var ignored = BenchmarkPlanningScope.openWithoutStructures()) {
                    results.add(replay(input, output, terrainFile, access));
                }
            }
        } finally {
            try (var writer = Files.newBufferedWriter(output.resolve("summary.json"))) {
                new GsonBuilder().setPrettyPrinting().create().toJson(results, writer);
            }
        }
    }

    private static Map<String, Object> replay(Path input, Path output, Path terrainFile,
                                            SavedTerrainAccess access) throws Exception {
        var report = new LinkedHashMap<String, Object>();
        report.put("input", input.toString());
        report.put("inputSha256", digest(input));
        report.put("terrainSha256", digest(terrainFile));
        report.put("model", "saved-column-heights-empty-structures-unbound-endpoints");
        report.put("profileMode", System.getProperty("roadweaver.profileSolver", "LEGACY"));
        report.put("gradeCap", GradeCap.label(GradeCap.current()));
        report.put("postprocessSource", PathFinalizeOps.class.getProtectionDomain().getCodeSource().getLocation().toString());
        report.put("config", ConfigService.get().snapshot());
        var stages = new ArrayList<Map<String, Object>>();
        report.put("stages", stages);
        var raw = SharedRouteObjectiveReplay.readPath(input, 0);
        var config = RoadGenerationConfig.from(ConfigService.get()).snapshot();
        var field = new RealTerrainField(access.terrain, 1);
        int width = 5;
        report.put("rawQuality", RouteQualityMetrics.of(raw, access.terrain));
        report.put("rawStart", raw.getFirst().toShortString());
        report.put("rawEnd", raw.getLast().toShortString());
        stage(stages, "raw-unit-projection", SharedRouteObjectiveReplay.rawRoad(raw, width));
        var finalized = PathFinalizeOps.finalizePath(raw, width, access.level, access.cache,
                field, config.pathfinding().snapshot(), null);
        var segments = finalized.segments();
        if (segments == null || segments.isEmpty()) {
            report.put("result", "path-finalization-rejected");
            return report;
        }
        segments = unitStations(segments, width);
        var streams = StreamsReflowingCompat.openSession(null);
        var spans = PathSpanExtractor.extractSpans(segments, access.level, access.cache, field, streams, 2);
        var heights = TargetYComputation.computeTargetY(access.level, segments, spans, access.cache,
                field, config, streams, null, 2, null, null, null);
        RoadData road = new RoadData(width, 0, List.of(Blocks.STONE.defaultBlockState()), List.of(),
                segments, spans, heights, PlanningUtils.pos2dKey(raw.getFirst()), PlanningUtils.pos2dKey(raw.getLast()));
        stage(stages, "target-profile", road);
        road = RoadPlanConsistencyService.reconcile(access.level, road, access.cache, field, streams, 2);
        if (road == null) {
            report.put("result", "span-reconciliation-rejected");
            return report;
        }
        stage(stages, "reconciled", road);
        road = RoadDataValidator.repairFinalHeightSteps(RoadDataValidator.normalizeDuplicateJunctions(road),
                access.level, access.cache);
        try (var ignored = BenchmarkPlanningScope.bindWithoutStructures(access.level, road)) {
            road = RoadPlanConsistencyService.finalizeTunnelRoles(access.level, road, access.cache, streams,
                    candidate -> FinalRoadStructureValidator.validate(access.level, candidate, access.cache, streams).safe()
                            && RoadDataValidator.findFootprintClash(candidate, List.of(), i -> false) == null,
                    config.maxSlopeStepPerTwoSegments());
            var water = FinalRoadWaterValidator.validate(access.level, road, access.cache, streams);
            var structure = FinalRoadStructureValidator.validate(access.level, road, access.cache, streams);
            report.put("waterValid", water.safe());
            report.put("waterReason", water.reason());
            report.put("structureValid", structure.safe());
            report.put("structureReason", structure.reason());
        }
        stage(stages, "offline-final-candidate", road);
        var validation = RoadDataValidator.validateForPublication(road);
        var clash = RoadDataValidator.findFootprintClash(road, List.of(), i -> false);
        boolean buildable = RoadPathCalculator.hasBuildableConstructionHeight(road, access.level, access.cache);
        report.put("geometryValid", validation.valid());
        report.put("geometryReason", validation.reason());
        report.put("constructionHeightValid", buildable);
        report.put("footprintClash", clash == null ? null : clash.toString());
        report.put("result", validation.valid() && buildable && clash == null
                && Boolean.TRUE.equals(report.get("waterValid")) && Boolean.TRUE.equals(report.get("structureValid"))
                ? "offline-candidate-valid" : "offline-candidate-rejected");
        var file = output.resolve(input.getFileName().toString().replace(".txt", "") + ".nbt");
        var root = new CompoundTag();
        root.put("road", RoadData.CODEC.encodeStart(NbtOps.INSTANCE, road).getOrThrow());
        try (var stream = new DataOutputStream(Files.newOutputStream(file))) { NbtIo.write(root, stream); }
        report.put("roadFile", file.toString());
        report.put("roadSha256", digest(file));
        System.out.println(new GsonBuilder().create().toJson(report));
        return report;
    }

    private static void stage(List<Map<String, Object>> stages, String name, RoadData road) {
        var profile = java.util.stream.IntStream.range(0, road.targetY().size())
                .mapToObj(i -> road.roadSegmentList().get(i).middlePos().atY(road.targetY().get(i))).toList();
        var quality = RouteQualityMetrics.of(profile, (x, z) -> false);
        var result = new LinkedHashMap<String, Object>();
        result.put("stage", name);
        result.put("stations", profile.size());
        result.put("start", profile.getFirst().toShortString());
        result.put("end", profile.getLast().toShortString());
        result.put("length", quality.pathLength);
        result.put("maxGrade", quality.maxGrade);
        result.put("absYDelta", quality.totalClimb);
        result.put("spans", road.spans().stream().map(span -> span.type() + " " + span.start() + " -> " + span.end()).toList());
        stages.add(result);
    }

    private static String digest(Path file) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
    }

    /** 调用正式单位站入口，包内可见性保持由生产协调器拥有。 */
    @SuppressWarnings("unchecked")
    private static List<RoadSegmentPlacement> unitStations(List<RoadSegmentPlacement> segments, int width) throws Exception {
        var method = Class.forName("net.shiroha233.roadweaver.pathlogic.core.RoadUnitStations")
                .getDeclaredMethod("normalize", List.class, int.class);
        method.setAccessible(true);
        return (List<RoadSegmentPlacement>) method.invoke(null, segments, width);
    }
}
