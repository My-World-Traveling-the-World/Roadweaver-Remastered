/* 文件职责：在冻结旧仓的独立进程中回放列高、整路精修、纵断面和施工高度修复。 */
package net.shiroha233.roadweaver.tuning;

import com.google.gson.GsonBuilder;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderOwner;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BiomeTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.config.sub.RoadGenerationConfig;
import net.shiroha233.roadweaver.core.constants.GradeCap;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathfinding.PathSpanExtractor;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathlogic.core.Road;
import net.shiroha233.roadweaver.pathlogic.grade.UnknownEndpointHeightRegistry;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadWaterValidator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadPlanConsistencyService;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import static net.shiroha233.roadweaver.tuning.ProfileReplayMetrics.*;

/** 使用旧版原始站距和跨度规则，统一输入及后验评价。每条路独占端点锁和地形缓存。 */
public final class LegacyProfileReplay {
    private final SavedTerrainAccess access;
    private final Endpoints endpoints;
    private final StructureConnection connection;
    private final RealTerrainField field;
    private final RoadGenerationConfig config = RoadGenerationConfig.from(ConfigService.get()).snapshot();
    private final StreamsReflowingCompat.SamplingSession streams = StreamsReflowingCompat.openSession(null);
    private final Road owner;
    private final Method compute;
    private final int width;
    private final int depth;
    private final List<Map<String, Object>> stages = new ArrayList<>();

    private LegacyProfileReplay(SavedTerrainAccess access, Endpoints endpoints, int width) throws Exception {
        this.access = access;
        this.endpoints = endpoints;
        this.width = width;
        field = new RealTerrainField(access.terrain, 1);
        connection = new StructureConnection(endpoints.start(), endpoints.end());
        owner = new Road(access.level, connection, null, config);
        var minDepth = Road.class.getDeclaredMethod("routeBridgeMinWaterDepth");
        minDepth.setAccessible(true);
        depth = (int) minDepth.invoke(owner);
        compute = Road.class.getDeclaredMethod("computeTargetY", ServerLevel.class, List.class, List.class,
                TerrainSamplingCache.class, PathTerrainField.class, RoadGenerationConfig.class,
                StreamsReflowingCompat.SamplingSession.class);
        compute.setAccessible(true);
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 8 || !args[2].equals("--strict-endpoints") || !args[5].equals("--width")) {
            throw new IllegalArgumentException("需要地形CSV、输出目录、--strict-endpoints 起点 终点、--width 路宽和路径文件");
        }
        memory("start");
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        memory("bootstrap");
        Path csv = Path.of(args[0]), output = Path.of(args[1]);
        var endpoints = new Endpoints(position(args[3]), position(args[4]));
        int width = Integer.parseInt(args[6]);
        if (width < 1 || width > net.shiroha233.roadweaver.core.constants.RoadConstants.ROAD_WIDTH_MAX) {
            throw new IllegalArgumentException("回放路宽超出允许范围");
        }
        var hash = digest(csv);
        var range = SavedTerrainExport.BuildRange.read(csv, hash);
        var terrain = RealTerrain.load(csv.toString());
        memory("terrain");
        var biomes = biomeTags(csv);
        memory("biomes");
        var cacheField = TerrainSamplingCache.class.getDeclaredField("biomeCache");
        cacheField.setAccessible(true);
        ConfigService.get().structurePrediction().setStructureAvoidanceEnabled(false);
        Files.createDirectories(output);
        var results = new ArrayList<Map<String, Object>>();
        for (int i = 7; i < args.length; i++) {
            Path input = Path.of(args[i]);
            memory("route-start");
            try (var access = new SavedTerrainAccess(terrain, range, true)) {
                @SuppressWarnings("unchecked")
                var cache = (Map<Long, Holder<Biome>>) cacheField.get(access.cache);
                cache.putAll(biomes);
                var replay = new LegacyProfileReplay(access, endpoints, width);
                memory("access");
                var report = new LinkedHashMap<String, Object>();
                report.put("input", input.toString());
                report.put("inputSha256", digest(input));
                report.put("terrainSha256", hash);
                report.put("terrainFile", csv.toString());
                report.put("buildRange", range);
                report.put("replayWidth", width);
                report.put("requestedStart", endpoints.start().toShortString());
                report.put("requestedEnd", endpoints.end().toShortString());
                report.put("gradeCap", GradeCap.label(GradeCap.current()));
                report.put("config", ConfigService.get().snapshot());
                report.put("postprocessSource", Road.class.getProtectionDomain().getCodeSource().getLocation().toString());
                report.put("model", "legacy-column-heights-empty-structures-preplanned-profile-endpoints");
                report.put("stages", replay.stages);
                var outcome = replay.runOutput(bindEndpoints(readPath(input, 0), endpoints), report);
                report.put("result", outcome.result());
                if (outcome.road() != null) {
                    var file = output.resolve(input.getFileName().toString().replace(".txt", "") + ".nbt");
                    var root = new CompoundTag();
                    root.put("road", RoadData.CODEC.encodeStart(NbtOps.INSTANCE, outcome.road()).getOrThrow());
                    try (var stream = new DataOutputStream(Files.newOutputStream(file, java.nio.file.StandardOpenOption.CREATE_NEW))) {
                        NbtIo.write(root, stream);
                    }
                    report.put("roadFile", file.toString());
                    report.put("roadSha256", digest(file));
                }
                results.add(report);
            }
            memory("route-end");
        }
        try (var writer = Files.newBufferedWriter(output.resolve("summary.json"))) {
            new GsonBuilder().setPrettyPrinting().create().toJson(results, writer);
        }
        memory("summary");
    }

    /** 旧版选洞查询四格单元的海洋标签。只还原导出群系键和水域标签，模组数据包附加标签留给实机。 */
    private static Map<Long, Holder<Biome>> biomeTags(Path csv) throws Exception {
        var cells = new HashMap<Long, Holder<Biome>>();
        var holders = new HashMap<String, Holder<Biome>>();
        var bind = Holder.Reference.class.getDeclaredMethod("bindTags", Collection.class);
        bind.setAccessible(true);
        var owner = new HolderOwner<Biome>() {};
        try (var reader = Files.newBufferedReader(csv)) {
            reader.readLine();
            for (String line; (line = reader.readLine()) != null;) {
                String[] row = line.split(",", 7);
                int x = Integer.parseInt(row[0]), z = Integer.parseInt(row[1]);
                if ((x & 3) != 0 || (z & 3) != 0) continue;
                String id = row[6].trim();
                if (!holders.containsKey(id)) {
                    var key = ResourceKey.create(Registries.BIOME, ResourceLocation.parse(id));
                    var holder = Holder.Reference.createStandAlone(owner, key);
                    var tags = new ArrayList<TagKey<Biome>>();
                    String name = key.location().getPath();
                    if (name.endsWith("ocean")) tags.add(BiomeTags.IS_OCEAN);
                    if (name.startsWith("deep_") && name.endsWith("ocean")) tags.add(BiomeTags.IS_DEEP_OCEAN);
                    if (name.endsWith("river")) tags.add(BiomeTags.IS_RIVER);
                    bind.invoke(holder, tags);
                    holders.put(id, holder);
                }
                cells.put(AccurateHeightSample.key(x >> 2, z >> 2), holders.get(id));
            }
        }
        return cells;
    }

    record Output(String result, RoadData road) {}

    private String run(List<BlockPos> raw, Map<String, Object> report) throws Exception {
        return runOutput(raw, report).result();
    }

    private Output runOutput(List<BlockPos> raw, Map<String, Object> report) throws Exception {
        // 和新版一样先做无建筑的平面精修，再交给正式端点协议锁高。
        var finalizePath = RoadPathCalculator.class.getDeclaredMethod("finalizePath", List.class, int.class,
                ServerLevel.class, TerrainSamplingCache.class, PathTerrainField.class, PathfindingCostConfig.class,
                StructureConnection.class);
        finalizePath.setAccessible(true);
        var finalized = (RoadPathCalculator.PathCalculationResult) finalizePath.invoke(null, raw, width, access.level,
                access.cache, field, config.pathfinding().snapshot(), null);
        var segments = finalized.segments();
        if (segments == null || segments.isEmpty()) return new Output("path-finalization-rejected", null);
        stage(stages, "finalized-profile", road(segments, List.of(),
                segments.stream().map(s -> s.middlePos().getY()).toList()), endpoints);
        for (var anchor : List.of(endpoints.start(), endpoints.end())) {
            UnknownEndpointHeightRegistry.preplan(PlanningUtils.pos2dKey(anchor), anchor.getY());
        }
        RoadData initial = initialProfile(segments);
        stage(stages, "target-profile", initial, endpoints);
        RoadData repaired = RoadPathCalculator.repairFinalHeightConflict(initial, access.level, access.cache, connection);
        if (repaired == null) return new Output("construction-repair-rejected", null);
        if (repaired != initial) {
            // 单路空结构回放没有借道、路口和保护缺口，改线只重算物理跨度。
            segments = repaired.roadSegmentList();
            repaired = solve(segments, extract(segments));
        }
        stage(stages, "construction-repaired", repaired, endpoints);
        var result = RoadPlanConsistencyService.reconcile(access.level, repaired, access.cache, field, streams, depth);
        if (result == null) return new Output("span-reconciliation-rejected", null);
        stage(stages, "reconciled", result, endpoints);
        result = RoadDataValidator.repairFinalHeightSteps(result);
        stage(stages, "offline-final-candidate", result, endpoints);
        var validation = RoadDataValidator.validateFinalRoad(result);
        var water = FinalRoadWaterValidator.validate(access.level, result, access.cache, streams);
        var stations = result.roadSegmentList();
        boolean anchored = stations.getFirst().middlePos().atY(result.targetY().getFirst()).equals(endpoints.start())
                && stations.getLast().middlePos().atY(result.targetY().getLast()).equals(endpoints.end());
        report.put("endpointValid", anchored);
        report.put("waterValid", water.safe());
        report.put("waterReason", water.reason());
        report.put("validation", validation.reason());
        return new Output(validation.valid() && water.safe() && anchored ? "legacy-column-valid" : "legacy-column-rejected", result);
    }

    /** 按旧仓 Road.generateRoad 的次序处理深隧道消桥和至多三次桥头回座。 */
    private RoadData initialProfile(List<RoadSegmentPlacement> segments) throws Exception {
        var spans = extract(segments);
        if (spans.stream().anyMatch(s -> s.type() == SpanType.BRIDGE || s.type() == SpanType.ROAD_CROSSING)) {
            var trial = solve(segments, List.of());
            spans = PathSpanExtractor.retainVerticallyRelevantCrossings(spans, trial.spans(), segments, trial.targetY(),
                    access.level, access.cache, field, streams, config.tunnelClearHeight(), depth);
        }
        var road = solve(segments, spans);
        for (int pass = 0; pass < 3; pass++) {
            var refined = PathSpanExtractor.refineFinalFillBridgeSpans(road.spans(), segments, road.targetY(),
                    access.level, access.cache);
            refined = PathSpanExtractor.extendExistingStreamsBridgeApproaches(refined, segments, streams);
            if (refined.equals(road.spans())) break;
            road = solve(segments, refined);
        }
        return road;
    }

    private List<RoadSpan> extract(List<RoadSegmentPlacement> segments) {
        return PathSpanExtractor.extractSpans(segments, access.level, access.cache, field, streams, depth);
    }

    private RoadData solve(List<RoadSegmentPlacement> segments, List<RoadSpan> source) throws Exception {
        var spans = new ArrayList<>(source);
        @SuppressWarnings("unchecked")
        var heights = (List<Integer>) compute.invoke(owner, access.level, segments, spans, access.cache, field, config, streams);
        return road(segments, PathSpanExtractor.refineTunnelSpans(spans, segments, heights, access.level, access.cache), heights);
    }

    private RoadData road(List<RoadSegmentPlacement> segments, List<RoadSpan> spans, List<Integer> heights) {
        return new RoadData(width, 0, List.of(Blocks.STONE.defaultBlockState()), List.of(), segments, spans, heights,
                PlanningUtils.pos2dKey(connection.from()), PlanningUtils.pos2dKey(connection.to()));
    }
}
