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
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.shiroha233.roadweaver.config.ModConfig;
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
        var legacyRows = objects(legacy);
        var nextRows = objects(next);
        var legacyHashes = new HashSet<String>();
        var nextHashes = new HashSet<String>();
        for (JsonObject row : legacyRows) {
            String hash = string(row, "inputSha256");
            if (hash.isBlank() || !legacyHashes.add(hash)) errors.add("旧版摘要缺少或重复 inputSha256：" + hash);
        }
        for (JsonObject row : nextRows) {
            String hash = string(row, "inputSha256");
            if (hash.isBlank() || !nextHashes.add(hash)) errors.add("新版摘要缺少或重复 inputSha256：" + hash);
        }
        if (!legacyHashes.equals(nextHashes)) errors.add("两版输入键集合不一致");
        for (JsonObject row : legacyRows) {
            verifyFileDigest(row, "input", "inputSha256", errors);
            verifyFileDigest(row, "terrainFile", "terrainSha256", errors);
            verifyFileDigest(row, "roadFile", "roadSha256", errors);
        }
        for (JsonObject row : nextRows) {
            verifyFileDigest(row, "input", "inputSha256", errors);
            verifyFileDigest(row, "terrainFile", "terrainSha256", errors);
            verifyFileDigest(row, "roadFile", "roadSha256", errors);
        }
        for (JsonObject left : legacyRows) {
            String inputHash = string(left, "inputSha256");
            JsonObject right = find(next, inputHash);
            if (right == null) {
                errors.add("新版缺少相同输入：" + inputHash);
                continue;
            }
            if (!samePair(left, right)) {
                errors.add("同输入配对字段不一致：" + inputHash);
                continue;
            }
            if (!string(left, "terrainFile").equals(string(right, "terrainFile"))) {
                errors.add("两版地形输入路径不一致：" + inputHash);
                continue;
            }
            var row = new LinkedHashMap<String, Object>();
            row.put("input", string(left, "input"));
            row.put("inputSha256", inputHash);
            row.put("terrainSha256", string(left, "terrainSha256"));
            row.put("width", intValue(left, "replayWidth"));
            row.put("legacyResult", string(left, "result"));
            row.put("nextResult", string(right, "result"));
            String terrainFile = string(left, "terrainFile");
            if (terrainFile.isEmpty() || !terrainFile.equals(string(right, "terrainFile"))) {
                errors.add("两版缺少同一地形输入路径：" + inputHash);
                continue;
            }
            RealTerrain terrain = RealTerrain.load(terrainFile);
            Map<String, Object> legacyMetrics = metrics(left, terrain);
            Map<String, Object> nextMetrics = metrics(right, terrain);
            row.put("legacyMetrics", legacyMetrics);
            row.put("nextMetrics", nextMetrics);
            boolean bothValid = Boolean.TRUE.equals(legacyMetrics.get("volumesComplete"))
                    && Boolean.TRUE.equals(nextMetrics.get("volumesComplete"))
                    && !string(left, "result").contains("rejected")
                    && !string(right, "result").contains("rejected");
            row.put("deltaComparable", bothValid);
            row.put("delta", bothValid ? delta(legacyMetrics, nextMetrics) : Map.of());
            pairs.add(row);
        }
        var report = new LinkedHashMap<String, Object>();
        report.put("model", "column-heights-empty-structures-preplanned-profile-endpoints");
        report.put("scope", "两版完整离线后处理；不含真实建筑、发布写块、客户端/R7实机");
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
        if (!row.has(fileKey) || !row.has(hashKey)) return;
        Path file = Path.of(string(row, fileKey));
        if (!Files.isRegularFile(file)) { errors.add("缺少文件 " + file); return; }
        try {
            String actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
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

    private static List<JsonObject> objects(JsonArray array) {
        List<JsonObject> rows = new ArrayList<>();
        for (JsonElement value : array) {
            if (!value.isJsonObject()) throw new IllegalArgumentException("回放摘要含非对象行");
            rows.add(value.getAsJsonObject());
        }
        return rows;
    }

    private static JsonObject find(JsonArray rows, String inputHash) {
        for (JsonObject row : objects(rows)) if (inputHash.equals(string(row, "inputSha256"))) return row;
        return null;
    }

    private static boolean samePair(JsonObject legacy, JsonObject next) {
        for (String key : List.of("inputSha256", "terrainSha256", "replayWidth", "requestedStart",
                "requestedEnd", "gradeCap", "buildRange")) {
            if (!Objects.equals(legacy.get(key), next.get(key))) return false;
        }
        return true;
    }

    private static Map<String, Object> metrics(JsonObject report, RealTerrain terrain) throws Exception {
        String result = string(report, "result");
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("result", result);
        if (!report.has("roadFile")) return row;
        RoadData road = SharedRouteObjectiveReplay.readRoad(Path.of(string(report, "roadFile")));
        var profile = ProfileReplayMetrics.profile(road);
        var quality = RouteQualityMetrics.of(profile, terrain);
        if (!terrain.contains(profile.getFirst().getX(), profile.getFirst().getZ())) {
            throw new IllegalArgumentException("地形文件缺少路线端点列");
        }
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
        var masks = ConstructionSpanMasks.of(road, ConfigService.routeSettings().bridgeRampSegments());
        var config = new ModConfig();
        var missing = new boolean[]{false};
        var context = new RoadConstructionVolumePlanner.Context(config,
                (x, z) -> {
                    if (!terrain.contains(x, z)) { missing[0] = true; return 64; }
                    return terrain.surfaceY(x, z);
                },
                (x, z) -> {
                    if (!terrain.contains(x, z)) { missing[0] = true; return 64; }
                    return terrain.floorY(x, z);
                },
                (x, z) -> !terrain.contains(x, z) || terrain.isWater(x, z), null);
        var volumes = ConstructionReplayMetrics.measure(road, context, List.of());
        if (missing[0]) volumes = new ConstructionReplayMetrics.Result(false, 0, 0, 0, 0, 0, 0, 0);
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
                int depth = terrain.surfaceY(columns.get(j).getX(), columns.get(j).getZ()) - surfaceY[j];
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
        row.put("maxWindowGrade", ProfileReplayMetrics.maxWindowGrade(profile));
        row.put("windowPeakSevenths", Math.round(ProfileReplayMetrics.maxWindowGrade(profile) * 7.0));
        row.put("spanCount", spans.size());
        row.put("tunnelSpans", spans.stream().filter(s -> s.type() == net.shiroha233.roadweaver.core.model.SpanType.TUNNEL).count());
        row.put("bridgeSpans", spans.stream().filter(s -> s.type() == net.shiroha233.roadweaver.core.model.SpanType.BRIDGE).count());
        row.put("protectedGaps", spans.stream().filter(s -> s.type() == net.shiroha233.roadweaver.core.model.SpanType.PROTECTED_GAP).count());
        row.put("maxCut", maxCut);
        row.put("maxDryFill", maxDryFill);
        row.put("deepStations", deep);
        row.put("deepWithoutTunnel", deepWithoutTunnel);
        row.put("maxCenterStep", maxCenterStep);
        row.put("geometryValid", RoadDataValidator.validateFinalRoad(road).valid());
        row.put("waterNodes", riverValidation(road, terrain));
        row.put("volumesComplete", volumes.complete());
        row.put("volumeColumns", volumes.columns());
        row.put("possibleBlocks", volumes.blocks());
        row.put("solidInVolume", volumes.solidBlocks());
        row.put("waterInVolume", volumes.waterBlocks());
        row.put("airInVolume", volumes.airBlocks());
        row.put("roadSha256", string(report, "roadSha256"));
        return row;
    }

    private static Map<String, Object> delta(Map<String, Object> legacy, Map<String, Object> next) {
        Map<String, Object> delta = new LinkedHashMap<>();
        for (String key : List.of("stations", "length", "totalClimb", "maxGrade", "maxWindowGrade", "terrainCost",
                "maxCenterStep", "maxCut", "maxDryFill", "deepStations", "tunnelSpans", "bridgeSpans", "protectedGaps",
                "volumeColumns", "possibleBlocks", "solidInVolume", "waterInVolume", "airInVolume")) {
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
