/* 文件职责：将同一存档的原始路线接到正式精采修坡、求高、跨度重建和离线定稿检查。 */
package net.shiroha233.roadweaver.tuning;

import com.google.gson.GsonBuilder;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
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
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.construction.RoadConstructionVolumePlanner;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver;
import net.shiroha233.roadweaver.pathlogic.core.Road;
import net.shiroha233.roadweaver.pathlogic.core.SavedRoadProfileStages;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.pathlogic.grade.UnknownEndpointHeightRegistry;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathFinalizeOps;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadHeightInterpolator;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator;
import net.shiroha233.roadweaver.pathlogic.structures.BenchmarkPlanningScope;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadPlanConsistencyService;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadWaterValidator;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadStructureValidator;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import static net.shiroha233.roadweaver.tuning.ProfileReplayMetrics.*;

/** 仅输出列高模型下的离线候选，世界发布、真实建筑保护和实际施工仍由实机验证。 */
public final class SavedRouteProfileReplay {
    private SavedRouteProfileReplay() {}

    /** 搜索未产出路线也保留参数键。外部传入的缺失文件仍按输入异常处理。 */
    record Input(Path file, boolean searchFailed) {}

    static void prepareOutput(Path output, String[] args) throws IOException {
        Files.createDirectories(output);
        try (var entries = Files.list(output)) {
            if (entries.findAny().isPresent()) throw new java.nio.file.FileAlreadyExistsException(
                    output.toString(), null, "回放需要空目录，避免混入旧路线及局修结果");
        }
        // 即使两次启动同时看到空目录，也只有一次能创建清单。
        Files.writeString(output.resolve("run.json"), new GsonBuilder().create().toJson(args),
                java.nio.file.StandardOpenOption.CREATE_NEW);
    }

    /** 恢复失败仍保留原候选供诊断，完成标记与失败终态一起返回。 */
    record FootprintRecovery(RoadData road, String failureResult) {
        boolean complete() { return failureResult == null; }
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 3) throw new IllegalArgumentException("参数为地形 CSV、输出目录、可选 --strict-endpoints 起点x,y,z 终点x,y,z、可选 --width 路宽及原始路线文件");
        Endpoints endpoints = null;
        int firstPath = 2;
        if (args[2].equals("--strict-endpoints")) {
            if (args.length < 6) throw new IllegalArgumentException("严格端点后须提供两个三维坐标及至少一个路线文件");
            endpoints = new Endpoints(position(args[3]), position(args[4]));
            firstPath = 5;
        }
        int width = 5;
        if (args[firstPath].equals("--width")) {
            if (args.length < firstPath + 3) throw new IllegalArgumentException("路宽后须指定至少一条路线");
            width = Integer.parseInt(args[firstPath + 1]);
            if (width < 1 || width > net.shiroha233.roadweaver.core.constants.RoadConstants.ROAD_WIDTH_MAX) {
                throw new IllegalArgumentException("回放路宽超出允许范围");
            }
            firstPath += 2;
        }
        var output = Path.of(args[1]);
        prepareOutput(output, args);
        memory("start");
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        memory("bootstrap");
        var terrainFile = Path.of(args[0]);
        var terrain = RealTerrain.load(terrainFile.toString());
        var paths = new ArrayList<Input>();
        for (int i = firstPath; i < args.length; i++) paths.add(new Input(Path.of(args[i]), false));
        run(terrainFile, terrain, output, endpoints, width, paths);
    }

    /** 参数扫描与命令行回放共用同一批定稿阶段，每条候选仍独占地形缓存和端点注册。 */
    static List<Map<String, Object>> run(Path terrainFile, RealTerrain terrain, Path output,
                                         Endpoints endpoints, int width, List<Input> paths) throws Exception {
        Files.createDirectories(output);
        String terrainHash = digest(terrainFile);
        var buildRange = SavedTerrainExport.BuildRange.read(terrainFile, terrainHash);
        memory("terrain");
        var results = new ArrayList<Map<String, Object>>();
        try (var scope = bindSettings(width)) {
            for (var input : paths) {
                if (input.searchFailed()) {
                    results.add(Map.of("input", input.file().toString(), "terrainSha256", terrainHash,
                            "result", "search-failed"));
                    continue;
                }
                memory("route-start");
                try (var access = new SavedTerrainAccess(terrain, buildRange, false, output);
                     var ignored = BenchmarkPlanningScope.openWithoutStructures()) {
                    memory("access");
                    results.add(replay(input.file(), output, terrainFile, terrainHash, access, endpoints, width));
                } catch (Exception failure) {
                    results.add(Map.of("input", input.file().toString(), "result", "replay-error",
                            "error", failure.toString()));
                    throw failure;
                }
                memory("route-end");
            }
        } finally {
            try (var writer = Files.newBufferedWriter(output.resolve("summary.json"))) {
                new GsonBuilder().setPrettyPrinting().create().toJson(results, writer);
            }
        }
        memory("summary");
        return results;
    }

    private static Map<String, Object> replay(Path input, Path output, Path terrainFile, String terrainHash,
                                            SavedTerrainAccess access, Endpoints endpoints, int width) throws Exception {
        var report = new LinkedHashMap<String, Object>();
        report.put("input", input.toString());
        report.put("inputSha256", digest(input));
        report.put("terrainSha256", terrainHash);
        report.put("terrainFile", terrainFile.toString());
        report.put("buildRange", new SavedTerrainExport.BuildRange(
                access.level.getMinBuildHeight(), access.level.getMaxBuildHeight()));
        report.put("model", endpoints == null ? "saved-column-heights-empty-structures-unbound-endpoints"
                : "saved-column-heights-empty-structures-preplanned-profile-endpoints");
        report.put("endpointMode", endpoints == null ? "unbound" : "strict-preplanned-profile");
        report.put("recoveryModel", endpoints == null
                ? "production-physical-selection-unbound-profile-reconcile-improve-footprint"
                : "production-initial-profile-reconcile-height-repair-improve-footprint");
        report.put("omittedProductionStages", List.of("prepareRoadForStructureFinalization",
                "RoadStructureFinalizer", "publication", "chunk-construction"));
        report.put("profileMode", System.getProperty("roadweaver.profileSolver", "LEGACY"));
        report.put("gradeCap", GradeCap.label(GradeCap.current()));
        report.put("postprocessSource", PathFinalizeOps.class.getProtectionDomain().getCodeSource().getLocation().toString());
        var settings = ConfigService.routeSettings();
        report.put("config", settings);
        var stages = new ArrayList<Map<String, Object>>();
        report.put("stages", stages);
        var original = SharedRouteObjectiveReplay.readPath(input, 0);
        var raw = endpoints == null ? original : bindEndpoints(original, endpoints);
        var config = RoadGenerationConfig.from(settings).snapshot();
        var field = new RealTerrainField(access.terrain, 1);
        report.put("replayWidth", width);
        report.put("rawQuality", RouteQualityMetrics.of(original, access.terrain));
        report.put("rawStart", original.getFirst().toShortString());
        report.put("rawEnd", original.getLast().toShortString());
        if (endpoints != null) {
            report.put("requestedStart", endpoints.start().toShortString());
            report.put("requestedEnd", endpoints.end().toShortString());
            report.put("rawEndpointDeltas", endpointDeltas(original, endpoints));
            report.put("boundRawQuality", RouteQualityMetrics.of(raw, access.terrain));
        }
        stage(stages, "raw-unit-projection", SharedRouteObjectiveReplay.rawRoad(original, width), endpoints);
        if (endpoints != null) stage(stages, "bound-unit-projection", SharedRouteObjectiveReplay.rawRoad(raw, width), endpoints);
        // 此入口仍以空建筑列高模型修平面，显式端点只接入下方正式纵断面锁高协议。
        var preferred = SavedRoadProfileStages.shorten(raw, width, access.level, config.pathfinding().corridorBan());
        report.put("loopRemovedStations", raw.size() - preferred.size());
        var finalized = PathFinalizeOps.finalizePath(preferred, width, access.level, access.cache,
                field, config.pathfinding().snapshot(), null);
        var segments = finalized.segments();
        if (segments == null || segments.isEmpty()) {
            report.put("result", "path-finalization-rejected");
            return report;
        }
        segments = unitStations(segments, width);
        stage(stages, "finalized-unit-profile", new RoadData(width, 0,
                List.of(Blocks.STONE.defaultBlockState()), List.of(), segments, List.of(),
                segments.stream().map(segment -> segment.middlePos().getY()).toList(),
                PlanningUtils.pos2dKey(raw.getFirst()), PlanningUtils.pos2dKey(raw.getLast())), endpoints);
        var streams = StreamsReflowingCompat.openSession(null);
        var connection = new StructureConnection(raw.getFirst(), raw.getLast());
        if (endpoints != null) {
            connection = new StructureConnection(endpoints.start(), endpoints.end());
            var registry = UnknownEndpointHeightRegistry.forLevel(access.level);
            registry.preplan(PlanningUtils.pos2dKey(endpoints.start()), endpoints.start().getY());
            registry.preplan(PlanningUtils.pos2dKey(endpoints.end()), endpoints.end().getY());
        }
        RoadData road = new RoadData(width, 0, List.of(Blocks.STONE.defaultBlockState()), List.of(),
                segments, List.of(), segments.stream().map(station -> station.middlePos().getY()).toList(),
                PlanningUtils.pos2dKey(raw.getFirst()), PlanningUtils.pos2dKey(raw.getLast()));
        var owner = new Road(access.level, endpoints == null ? null : connection, null, config);
        report.put("bridgeMinWaterDepth", SavedRoadProfileStages.bridgeDepth(owner));
        try (var ignored = BenchmarkPlanningScope.bindWithoutStructures(access.level, road)) {
            if (endpoints == null) {
                // 自由端点对照保留原来的中值漂移，物理选洞仍由同一个道路求高入口提供。
                road = SavedRoadProfileStages.unbound(owner, road, access.level, access.cache, field, streams);
            } else {
                road = SavedRoadProfileStages.initial(owner, road, access.cache, field, streams);
            }
        } catch (ProfileConflict.Rejected failure) {
            // 单路真实无解仍保留输入和拒绝见证，其余同输入候选继续完成回放。
            report.put("result", "profile-rejected");
            report.put("profileConflict", failure.conflict());
            System.out.println(new GsonBuilder().create().toJson(report));
            return report;
        }
        if (road == null) {
            report.put("result", "initial-profile-unavailable");
            return report;
        }
        stage(stages, "target-profile", road, endpoints);
        road = SavedRoadProfileStages.reconcile(owner, road, access.cache, field, streams);
        if (road == null) {
            report.put("result", "span-reconciliation-rejected");
            return report;
        }
        stage(stages, "reconciled", road, endpoints);
        road = RoadDataValidator.repairFinalHeightSteps(road, access.level, access.cache);
        // 接坡后普通路肩可能超出填方上限。与正式生成一样，先尝试施工修复再评价整路。
        if (endpoints != null && !RoadPathCalculator.hasBuildableConstructionHeight(road, access.level, access.cache)) {
            try (var ignored = BenchmarkPlanningScope.bindWithoutStructures(access.level, road)) {
                var repaired = RoadPathCalculator.repairFinalHeightConflict(road, access.level, access.cache, connection);
                if (repaired == null || !RoadPathCalculator.hasBuildableConstructionHeight(repaired, access.level, access.cache)) {
                    report.put("result", "construction-height-rejected");
                    report.put("constructionHeightValid", false);
                    report.put("earthwork", earthwork(road, access));
                    return report;
                }
                road = repaired;
                stage(stages, "construction-height-repaired", road, endpoints);
            } finally {
                RoadPathCalculator.consumeConstructionConflictHint(connection);
            }
        }
        FootprintRecovery recovery;
        try (var ignored = BenchmarkPlanningScope.bindWithoutStructures(access.level, road)) {
            road = SavedRoadProfileStages.improve(owner, road, access.cache, streams);
            stage(stages, "automatic-improvement", road, endpoints);
            report.put("footprintBeforeRecovery", clash(road));
            RoadData recoveryInput = road;
            recovery = recoverFootprint(road, () -> SavedRoadProfileStages.recoverFootprint(owner,
                    recoveryInput, access.cache, field, streams), report);
        }
        road = recovery.road();
        if (recovery.complete()) stage(stages, "footprint-recovered", road, endpoints);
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
        stage(stages, "offline-final-candidate", road, endpoints);
        var validation = RoadDataValidator.validateForPublication(road);
        var clash = RoadDataValidator.findFootprintClash(road, List.of(), i -> false);
        boolean buildable = RoadPathCalculator.hasBuildableConstructionHeight(road, access.level, access.cache);
        report.put("geometryValid", validation.valid());
        report.put("geometryReason", validation.reason());
        report.put("constructionHeightValid", buildable);
        report.put("footprintClash", clash == null ? null : clash.toString());
        var finalProfile = profile(road);
        boolean endpointValid = endpoints == null || finalProfile.getFirst().equals(endpoints.start())
                && finalProfile.getLast().equals(endpoints.end());
        report.put("endpointValid", endpointValid);
        report.put("pavement", pavement(road));
        report.put("earthwork", earthwork(road, access));
        report.put("result", !recovery.complete() ? recovery.failureResult()
                : validation.valid() && buildable && clash == null
                && endpointValid
                && Boolean.TRUE.equals(report.get("waterValid")) && Boolean.TRUE.equals(report.get("structureValid"))
                ? "offline-candidate-valid" : "offline-candidate-rejected");
        var file = output.resolve(input.getFileName().toString().replace(".txt", "") + ".nbt");
        memory("validation");
        var root = new CompoundTag();
        root.put("road", RoadData.CODEC.encodeStart(NbtOps.INSTANCE, road).getOrThrow());
        try (var stream = new DataOutputStream(Files.newOutputStream(file, java.nio.file.StandardOpenOption.CREATE_NEW))) {
            NbtIo.write(root, stream);
        }
        report.put("roadFile", file.toString());
        report.put("roadSha256", digest(file));
        System.out.println(new GsonBuilder().create().toJson(report));
        return report;
    }

    /** 缺列是输入范围不足；取消和非输入异常继续传播给调用者。 */
    static FootprintRecovery recoverFootprint(RoadData road, Supplier<RoadData> recover,
            Map<String, Object> report) {
        try {
            RoadData repaired = recover.get();
            if (repaired == null) throw new IllegalStateException("正式全幅恢复返回空候选");
            report.put("footprintRecoveryComplete", true);
            return new FootprintRecovery(repaired, null);
        } catch (ProfileConflict.Rejected failure) {
            report.put("recoveryResult", "profile-rejected");
            report.put("recoveryConflict", failure.conflict());
            report.put("footprintRecoveryComplete", false);
            return new FootprintRecovery(road, "profile-rejected");
        } catch (IllegalArgumentException incomplete) {
            if (incomplete.getMessage() == null || !incomplete.getMessage().startsWith("存档缺少")) throw incomplete;
            report.put("recoveryResult", "recovery-input-incomplete");
            report.put("recoveryInputFailure", incomplete.getMessage());
            report.put("recoveryInputStage", "production-final-footprint");
            report.put("footprintRecoveryComplete", false);
            return new FootprintRecovery(road, "recovery-input-incomplete");
        }
    }

    private static String clash(RoadData road) {
        var clash = RoadDataValidator.findFootprintClash(road, List.of(), i -> false);
        return clash == null ? null : clash.toString();
    }

    /** 列高回放提供空结构快照。局修、跨度提取和铺面测量使用同一档路宽与调用方挖填设置。 */
    static ConfigService.RouteScope bindSettings(int width) {
        var settings = ConfigService.routeSettings().snapshot();
        settings.roadAppearance().setRoadWidth(width);
        settings.structurePrediction().setStructureAvoidanceEnabled(false);
        return ConfigService.useRouteSettings(settings);
    }

    /** 按施工断面逐列量取挖深。普通路填方只统计未锁高的旱地，排除桥下谷底和河床。 */
    private static Map<String, Integer> earthwork(RoadData road, SavedTerrainAccess access) {
        var segments = road.roadSegmentList();
        var centers = segments.stream().map(RoadSegmentPlacement::middlePos).toList();
        var heights = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        var masks = ConstructionSpanMasks.of(road, ConfigService.routeSettings().bridgeRampSegments());
        int maxCut = 0, maxFill = 0, deepStations = 0, deepWithoutTunnel = 0;
        for (int i = 0; i < centers.size(); i++) {
            int cut = 0;
            var columns = segments.get(i).positions();
            int[] surface = masks.tunnelAt(i)
                    ? RoadHeightInterpolator.batchInterpolate(columns, i, centers, heights)
                    : RoadConstructionVolumePlanner.ordinaryRoadHeights(centers, heights, masks, segments.get(i), i);
            for (int j = 0; j < columns.size(); j++) {
                int x = columns.get(j).getX(), z = columns.get(j).getZ();
                int depth = access.surface(x, z) - surface[j];
                cut = Math.max(cut, depth);
                if (!masks.fixedGradeAt(i) && !access.terrain.isWater(x, z)) {
                    maxFill = Math.max(maxFill, -depth);
                }
            }
            maxCut = Math.max(maxCut, cut);
            if (cut > RoadConstructionSafety.MAX_OPEN_CROSS_SECTION_CUT_DEPTH) {
                deepStations++;
                if (!masks.tunnelAt(i)) deepWithoutTunnel++;
            }
        }
        return Map.of("maxCut", maxCut, "maxDryFill", maxFill, "deepStations", deepStations,
                "deepWithoutTunnel", deepWithoutTunnel);
    }

    /** 使用正式铺面几何；没有半砖材料的人工路仍按整砖顶面计算。 */
    static Map<String, Object> pavement(RoadData road) {
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] heights = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        var masks = ConstructionSpanMasks.of(road, 0);
        var mode = SegmentPaver.pavementMode(road);
        var surfaces = new ArrayList<Double>();
        for (int station = 0; station < centers.size(); station++) {
            var center = centers.get(station);
            double surface = Double.NEGATIVE_INFINITY;
            for (var cell : SegmentPaver.plannedPavementGeometry(road, station, centers, heights, masks,
                    masks.tunnelAt(station), mode)) {
                if (cell.position().getX() != center.getX() || cell.position().getZ() != center.getZ()) continue;
                double thickness = cell.material() == SegmentPaver.PavementMaterial.BOTTOM_SLAB
                        || cell.material() == SegmentPaver.PavementMaterial.SLAB_CHOICE ? 0.5 : 1.0;
                surface = Math.max(surface, cell.position().getY() + thickness);
            }
            surfaces.add(surface);
        }
        double maximumStep = 0, maximumGrade = 0;
        int missingCenters = 0;
        for (int station = 0; station < surfaces.size(); station++) {
            if (!Double.isFinite(surfaces.get(station))) { missingCenters++; continue; }
            if (station == 0 || !Double.isFinite(surfaces.get(station - 1))) continue;
            double rise = Math.abs(surfaces.get(station) - surfaces.get(station - 1));
            maximumStep = Math.max(maximumStep, rise);
            double run = horizontal(centers.get(station - 1), centers.get(station));
            if (run > 0) maximumGrade = Math.max(maximumGrade, rise / run);
        }
        return Map.of("halfSteps", mode.halfSteps(), "centerColumnsMissing", missingCenters,
                "maxCenterStep", maximumStep, "maxCenterGrade", maximumGrade);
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
