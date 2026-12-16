/* 文件职责：把新旧两版完整后处理产物按同一输入配对，用同一地形和公式计算最终道路指标。 */
package net.shiroha233.roadweaver.tuning;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.TreeMap;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.constants.GradeCap;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.metric.FinslerMetric;
import net.shiroha233.roadweaver.metric.ObstacleField;
import net.shiroha233.roadweaver.metric.TerrainField;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadHeightInterpolator;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.construction.RoadConstructionVolumePlanner;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;

/** 只读汇总两版回放结果。实际世界保护、写块和玩家通行不在这份离线证据内。 */
public final class RouteParityReplay {
    private RouteParityReplay() {}

    public static void main(String[] args) throws Exception {
        if (args.length < 4 || !args[0].equals("--legacy-summary") || !args[2].equals("--next-summary")) {
            throw new IllegalArgumentException("需要 --legacy-summary 旧版summary.json --next-summary 新版summary.json [--out 对照结果.json]");
        }
        Path output = null;
        for (int i = 4; i < args.length; i++) {
            if ("--out".equals(args[i]) && i + 1 < args.length) output = Path.of(args[++i]);
            else throw new IllegalArgumentException("未知参数：" + args[i]);
        }
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        JsonArray legacy = readArray(Path.of(args[1]));
        JsonArray next = readArray(Path.of(args[3]));
        var pairs = new ArrayList<Map<String, Object>>();
        var errors = new ArrayList<String>();
        var terrains = new LinkedHashMap<Path, TerrainSource>();
        var legacyRows = index(legacy, terrains, errors);
        var nextRows = index(next, terrains, errors);
        if (legacyRows.isEmpty() || !legacyRows.keySet().equals(nextRows.keySet())) errors.add("两版输入为空或键集合不一致");
        if (!errors.isEmpty()) throw new IllegalStateException("配对失败：" + errors);
        String loadedTerrain = null;
        RealTerrain terrain = null;
        for (JsonObject left : legacyRows.values()) {
            String inputHash = string(left, "inputSha256");
            JsonObject right = nextRows.get(inputHash);
            if (!samePair(left, right)) {
                errors.add("同输入配对字段不一致：" + inputHash);
                continue;
            }
            var row = new LinkedHashMap<String, Object>();
            row.put("input", string(left, "input"));
            row.put("inputSha256", inputHash);
            row.put("terrainSha256", string(left, "terrainSha256"));
            row.put("buildRange", left.get("buildRange"));
            row.put("gradeCap", left.get("gradeCap"));
            row.put("requestedStart", left.get("requestedStart"));
            row.put("requestedEnd", left.get("requestedEnd"));
            row.put("width", intValue(left, "replayWidth"));
            row.put("legacyResult", string(left, "result"));
            row.put("nextResult", string(right, "result"));
            String terrainFile = string(left, "terrainFile");
            if (terrainFile.isEmpty() || !terrainFile.equals(string(right, "terrainFile"))) {
                errors.add("两版缺少同一地形输入路径：" + inputHash);
                continue;
            }
            if (!terrainFile.equals(loadedTerrain)) {
                terrain = RealTerrain.load(terrainFile);
                loadedTerrain = terrainFile;
            }
            Map<String, Object> legacyMetrics = metrics(left, terrain);
            Map<String, Object> nextMetrics = metrics(right, terrain);
            row.put("legacyMetrics", legacyMetrics);
            row.put("nextMetrics", nextMetrics);
            boolean bothValid = Boolean.TRUE.equals(legacyMetrics.get("volumesComplete"))
                    && Boolean.TRUE.equals(nextMetrics.get("volumesComplete"))
                    && Boolean.TRUE.equals(legacyMetrics.get("endpointValid"))
                    && Boolean.TRUE.equals(nextMetrics.get("endpointValid"))
                    && string(left, "result").equals("legacy-column-valid")
                    && string(right, "result").equals("offline-candidate-valid");
            row.put("deltaComparable", bothValid);
            row.put("delta", bothValid ? delta(legacyMetrics, nextMetrics) : Map.of());
            pairs.add(row);
        }
        var report = new LinkedHashMap<String, Object>();
        report.put("model", "column-heights-empty-structures-preplanned-profile-endpoints");
        report.put("scope", "按各自摘要配置计算，内置桥模板，石、水、空气列模型。普通路挖填单列，桥墩扫描单列。实际写块和通行待实机核对。");
        report.put("pairs", pairs);
        report.put("errors", errors);
        var json = new GsonBuilder().setPrettyPrinting().create().toJson(report);
        if (!errors.isEmpty()) throw new IllegalStateException("配对失败：" + errors);
        if (output != null) {
            Path parent = output.toAbsolutePath().getParent();
            if (parent != null) Files.createDirectories(parent);
            Files.writeString(output, json, StandardOpenOption.CREATE_NEW);
        }
        System.out.println(json);
    }

    private static void verifyFileDigest(JsonObject row, String fileKey, String hashKey, List<String> errors) {
        if (string(row, fileKey).isBlank() || string(row, hashKey).isBlank()) {
            errors.add("缺少文件或摘要 " + fileKey);
            return;
        }
        Path file = Path.of(string(row, fileKey));
        if (!Files.isRegularFile(file)) { errors.add("缺少文件 " + file); return; }
        try {
            String actual = ProfileReplayMetrics.digest(file);
            if (!actual.equalsIgnoreCase(string(row, hashKey))) errors.add("文件摘要不符 " + file);
        } catch (Exception failure) {
            errors.add("无法校验文件 " + file + "：" + failure);
        }
    }

    private static JsonArray readArray(Path file) throws IOException {
        JsonElement parsed = JsonParser.parseString(Files.readString(file));
        if (!parsed.isJsonArray()) throw new IllegalArgumentException("回放摘要须为数组：" + file);
        return parsed.getAsJsonArray();
    }

    private record TerrainSource(String digest, SavedTerrainExport.BuildRange range) {
        static TerrainSource read(Path csv) throws Exception {
            String digest = ProfileReplayMetrics.digest(csv);
            return new TerrainSource(digest, SavedTerrainExport.BuildRange.read(csv, digest));
        }
    }

    private static Map<String, JsonObject> index(JsonArray array, Map<Path, TerrainSource> terrains, List<String> errors) {
        var gson = new com.google.gson.Gson();
        var rows = new TreeMap<String, JsonObject>();
        for (JsonElement value : array) {
            if (!value.isJsonObject()) throw new IllegalArgumentException("回放摘要含非对象行");
            var row = value.getAsJsonObject();
            String hash = string(row, "inputSha256");
            if (hash.isBlank() || rows.put(hash, row) != null) errors.add("缺少或重复输入摘要 " + hash);
            verifyFileDigest(row, "input", "inputSha256", errors);
            // 两版的多条路线常共用一份大 CSV，每次汇总只读取一次文件指纹。
            Path csv = Path.of(string(row, "terrainFile"));
            try {
                var source = terrains.get(csv);
                if (source == null) {
                    source = TerrainSource.read(csv);
                    terrains.put(csv, source);
                }
                if (!source.digest().equalsIgnoreCase(string(row, "terrainSha256"))) errors.add("地形摘要不符 " + csv);
                var range = gson.fromJson(row.get("buildRange"), SavedTerrainExport.BuildRange.class);
                if (!source.range().equals(range)) errors.add("地形建造范围不符 " + csv);
            } catch (Exception failure) {
                errors.add("无法校验地形 " + csv + "：" + failure);
            }
            if (row.has("roadFile") || row.has("roadSha256") || string(row, "result").endsWith("-valid")) {
                verifyFileDigest(row, "roadFile", "roadSha256", errors);
            }
        }
        return rows;
    }

    private static boolean samePair(JsonObject legacy, JsonObject next) {
        for (String key : List.of("inputSha256", "terrainSha256", "replayWidth", "requestedStart",
                "requestedEnd", "gradeCap", "buildRange")) {
            if (!legacy.has(key) || !Objects.equals(legacy.get(key), next.get(key))) return false;
        }
        return true;
    }

    private static Map<String, Object> metrics(JsonObject report, RealTerrain terrain) throws Exception {
        if (!report.has("roadFile")) {
            var failure = new LinkedHashMap<String, Object>();
            failure.put("result", string(report, "result"));
            if (report.has("profileConflict")) failure.put("profileConflict", report.get("profileConflict"));
            return failure;
        }
        if (!report.has("config") || !report.get("config").isJsonObject()) {
            throw new IllegalArgumentException("道路摘要缺少配置快照 " + string(report, "input"));
        }
        var config = new com.google.gson.Gson().fromJson(report.get("config"), ModConfig.class);
        config.sanitize();
        try (var ignored = ConfigService.useRouteSettings(config)) {
            return measure(report, terrain, config);
        }
    }

    private static Map<String, Object> measure(JsonObject report, RealTerrain terrain, ModConfig config) throws Exception {
        String result = string(report, "result");
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("result", result);
        RoadData road = SharedRouteObjectiveReplay.readRoad(Path.of(string(report, "roadFile")));
        var profile = ProfileReplayMetrics.profile(road);
        var endpoints = new ProfileReplayMetrics.Endpoints(
                ProfileReplayMetrics.position(string(report, "requestedStart")),
                ProfileReplayMetrics.position(string(report, "requestedEnd")));
        row.put("endpointValid", profile.getFirst().equals(endpoints.start()) && profile.getLast().equals(endpoints.end()));
        row.put("endpointDeltas", ProfileReplayMetrics.endpointDeltas(profile, endpoints));
        for (var point : profile) {
            if (!terrain.contains(point.getX(), point.getZ())) throw new IllegalArgumentException("地形缺少中心列 " + point);
        }
        var quality = RouteQualityMetrics.of(profile, terrain);
        TerrainField heightField = new TerrainField() {
            @Override public int height(int x, int z) {
                if (!terrain.contains(x, z)) throw new IllegalArgumentException("地形文件缺少路幅列 " + x + "," + z);
                return terrain.surfaceY(x, z);
            }
            @Override public int minX() { return terrain.minX(); }
            @Override public int maxX() { return terrain.maxX(); }
            @Override public int minZ() { return terrain.minZ(); }
            @Override public int maxZ() { return terrain.maxZ(); }
        };
        var metric = new FinslerMetric(heightField, ObstacleField.NONE, 1.0, 0.0);
        double terrainCost = 0.0;
        for (int i = 1; i < profile.size(); i++) {
            terrainCost += metric.edgeCost(profile.get(i - 1).getX(), profile.get(i - 1).getZ(),
                    profile.get(i).getX(), profile.get(i).getZ());
        }
        var spans = road.spans();
        var masks = ConstructionSpanMasks.of(road, config.bridgeRampSegments());
        var context = ConstructionReplayMetrics.columns(config,
                (x, z) -> requireColumn(terrain, x, z).surfaceY(x, z),
                (x, z) -> requireColumn(terrain, x, z).floorY(x, z),
                (x, z) -> requireColumn(terrain, x, z).isWater(x, z));
        ConstructionReplayMetrics.Result volumes;
        try {
            volumes = ConstructionReplayMetrics.measure(road, context, List.of());
        } catch (MissingColumn missing) {
            row.put("missingColumn", missing.getMessage());
            volumes = ConstructionReplayMetrics.Result.incomplete();
        }
        int maxCenterStep = 0;
        for (int i = 1; i < profile.size(); i++) {
            maxCenterStep = Math.max(maxCenterStep, Math.abs(profile.get(i).getY() - profile.get(i - 1).getY()));
        }
        int maxCut = 0, maxDryFill = 0, deep = 0, deepWithoutTunnel = 0;
        var segments = road.roadSegmentList();
        var centers = segments.stream().map(net.shiroha233.roadweaver.core.model.RoadSegmentPlacement::middlePos).toList();
        int[] heights = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        for (int i = 0; i < centers.size(); i++) {
            int cut = 0;
            var columns = segments.get(i).positions();
            int[] surfaceY = masks.tunnelAt(i)
                    ? RoadHeightInterpolator.batchInterpolate(columns, i, centers, heights)
                    : RoadConstructionVolumePlanner.ordinaryRoadHeights(centers, heights, masks, segments.get(i), i);
            for (int j = 0; j < columns.size(); j++) {
                var column = columns.get(j);
                if (!terrain.contains(column.getX(), column.getZ())) {
                    row.putIfAbsent("missingColumn", column.toShortString());
                    volumes = ConstructionReplayMetrics.Result.incomplete();
                    continue;
                }
                int depth = terrain.surfaceY(column.getX(), column.getZ()) - surfaceY[j];
                cut = Math.max(cut, depth);
                if (!masks.fixedGradeAt(i) && !terrain.isWater(columns.get(j).getX(), columns.get(j).getZ())) {
                    maxDryFill = Math.max(maxDryFill, -depth);
                }
            }
            maxCut = Math.max(maxCut, cut);
            if (cut > RoadConstructionSafety.MAX_OPEN_CROSS_SECTION_CUT_DEPTH) {
                deep++;
                if (!masks.tunnelAt(i)) deepWithoutTunnel++;
            }
        }
        row.put("stations", profile.size());
        row.put("length", quality.pathLength);
        row.put("totalClimb", quality.totalClimb);
        row.put("maxGrade", quality.maxGrade);
        row.put("terrainCost", terrainCost);
        var mode = GradeCap.resolve(string(report, "gradeCap"));
        double grade = ProfileReplayMetrics.maxWindowGrade(profile, mode);
        double seven = mode == GradeCap.Mode.LOOSE ? grade : ProfileReplayMetrics.maxWindowGrade(profile, GradeCap.Mode.LOOSE);
        row.put("gradeWindowBlocks", GradeCap.riseStations(mode) * GradeCap.stationSpacing(mode));
        row.put("maxWindowGrade", grade);
        row.put("windowPeakSevenths", Math.round(seven * 7.0));
        row.put("spanCount", spans.size());
        row.put("tunnelSpans", spans.stream().filter(s -> s.type() == SpanType.TUNNEL).count());
        row.put("bridgeSpans", spans.stream().filter(s -> s.type() == SpanType.BRIDGE).count());
        row.put("protectedGaps", spans.stream().filter(s -> s.type() == SpanType.PROTECTED_GAP).count());
        if (volumes.complete()) {
            row.put("maxCut", maxCut);
            row.put("maxDryFill", maxDryFill);
            row.put("deepStations", deep);
            row.put("deepWithoutTunnel", deepWithoutTunnel);
        }
        row.put("maxCenterStep", maxCenterStep);
        row.put("geometryValid", RoadDataValidator.validateFinalRoad(road).valid());
        row.put("waterNodes", riverValidation(road, terrain));
        row.put("volumesComplete", volumes.complete());
        row.put("volumeColumns", volumes.columns());
        row.put("possibleBlocks", volumes.blocks());
        row.put("solidInVolume", volumes.solidBlocks());
        row.put("waterInVolume", volumes.waterBlocks());
        row.put("airInVolume", volumes.airBlocks());
        row.put("ordinaryCut", volumes.ordinaryCut());
        row.put("ordinaryFill", volumes.ordinaryFill());
        row.put("ordinaryAirClearance", volumes.ordinaryAirClearance());
        row.put("templatePierScan", volumes.templatePierScan());
        row.put("roadSha256", string(report, "roadSha256"));
        return row;
    }

    private static final class MissingColumn extends RuntimeException {
        MissingColumn(int x, int z) { super(x + "," + z); }
    }

    private static RealTerrain requireColumn(RealTerrain terrain, int x, int z) {
        if (!terrain.contains(x, z)) throw new MissingColumn(x, z);
        return terrain;
    }

    private static Map<String, Object> delta(Map<String, Object> legacy, Map<String, Object> next) {
        Map<String, Object> delta = new LinkedHashMap<>();
        for (String key : List.of("stations", "length", "totalClimb", "maxGrade", "maxWindowGrade", "terrainCost",
                "maxCenterStep", "maxCut", "maxDryFill", "deepStations", "tunnelSpans", "bridgeSpans", "protectedGaps",
                "volumeColumns", "possibleBlocks", "solidInVolume", "waterInVolume", "airInVolume",
                "ordinaryCut", "ordinaryFill", "ordinaryAirClearance", "templatePierScan")) {
            if (legacy.get(key) instanceof Number a && next.get(key) instanceof Number b) {
                delta.put(key, b.doubleValue() - a.doubleValue());
            }
        }
        return delta;
    }

    private static int riverValidation(RoadData road, RealTerrain terrain) {
        int wet = 0;
        for (var station : road.roadSegmentList()) {
            if (terrain.isWater(station.middlePos().getX(), station.middlePos().getZ())) wet++;
        }
        return wet;
    }

    private static int intValue(JsonObject o, String k) {
        return o.has(k) ? o.get(k).getAsInt() : 0;
    }
    private static String string(JsonObject o, String k) {
        return o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsString() : "";
    }
}
