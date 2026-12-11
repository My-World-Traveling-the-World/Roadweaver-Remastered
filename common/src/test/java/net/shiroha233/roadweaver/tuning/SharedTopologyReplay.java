/* 文件职责：用同一份点位文件调用冻结旧仓六种主拓扑和新版正式测地选边入口。 */
package net.shiroha233.roadweaver.tuning;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.StructureConnection;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 固定平坦地形和点位，分别回放主拓扑及无既有道路时的生产补连阶段。 */
public final class SharedTopologyReplay {
    private SharedTopologyReplay() {}

    public static void main(String[] args) throws Exception {
        String mode = "pipeline";
        String stage = "primary";
        Path casesFile = null, output = null;
        boolean export = false;
        int count = 12, span = 2048, minimumPoints = 16, maxEdge = 2048, step = 8;
        int joinMaxEdge = 1536, joinDegreeCap = 3;
        double joinMinAngle = 35.0;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--mode" -> mode = args[++i];
                case "--stage" -> stage = args[++i];
                case "--join-max-edge" -> joinMaxEdge = Integer.parseInt(args[++i]);
                case "--join-min-angle" -> joinMinAngle = Double.parseDouble(args[++i]);
                case "--join-degree-cap" -> joinDegreeCap = Integer.parseInt(args[++i]);
                case "--cases-file" -> casesFile = Path.of(args[++i]);
                case "--out" -> output = Path.of(args[++i]);
                case "--export-cases" -> export = true;
                case "--case-count" -> count = Integer.parseInt(args[++i]);
                case "--span" -> span = Integer.parseInt(args[++i]);
                case "--min-points" -> minimumPoints = Integer.parseInt(args[++i]);
                case "--max-edge" -> maxEdge = Integer.parseInt(args[++i]);
                case "--step" -> step = Integer.parseInt(args[++i]);
                default -> throw new IllegalArgumentException("未知参数 " + args[i]);
            }
        }
        if (casesFile == null || output == null) throw new IllegalArgumentException("必须提供点位文件和输出文件");
        if (!stage.equals("primary") && !stage.equals("supplemented")) {
            throw new IllegalArgumentException("未知拓扑阶段 " + stage);
        }
        if (export) exportLegacyCases(casesFile, count, span, minimumPoints);
        byte[] source = Files.readAllBytes(casesFile);
        List<TopologyCase> cases = readCases(source);
        if (cases.isEmpty()) throw new IllegalArgumentException("点位文件没有可回放的样本");
        List<Planner> planners = switch (mode) {
            case "legacy" -> legacyPlanners();
            case "pipeline" -> List.of(pipelinePlanner(step));
            default -> throw new IllegalArgumentException("未知运行模式 " + mode);
        };
        var limits = new JoinLimits(joinMaxEdge, joinMinAngle, joinDegreeCap);
        var supplement = stage.equals("supplemented") ? supplement(mode) : null;
        System.out.printf(Locale.ROOT,
                "[TOPOLOGY-REPLAY] inputSha256=%s cases=%d stage=%s terrain=flat-y0 maxEdge=%d step=%d "
                        + "joinMaxEdge=%d joinMinAngle=%.1f joinDegreeCap=%d existingEdges=0%n",
                TopologyReplayMetrics.hash(source), cases.size(), stage, maxEdge, step,
                limits.maxLength(), limits.minAngle(), limits.degreeCap());
        var csv = new StringBuilder("case,planner,inputPoints,vertices,edges,components,isolatedInput,maxDegree,"
                + "cycles,duplicateEdges,overlongEdges,totalLength,edgeHash,stage,primaryEdges,primaryComponents,"
                + "primaryOverlongEdges,supplementalEdges,supplementalOverlongEdges,joinMaxEdge,joinMinAngle,joinDegreeCap\n");
        for (Planner planner : planners) {
            System.out.println("[TOPOLOGY-SOURCE] planner=" + planner.name() + " source=" + planner.source());
            for (TopologyCase sample : cases) {
                var primary = planner.search().plan(sample.points(), maxEdge);
                // 与无既有道路的正式入口一致，空主拓扑直接结束本轮规划。
                var added = supplement == null || primary.isEmpty() ? List.<StructureConnection>of()
                        : supplement.connect(sample.points(), primary, limits);
                var edges = new ArrayList<>(primary);
                edges.addAll(added);
                var metrics = TopologyReplayMetrics.measure(sample.points(), edges, 0);
                var primaryMetrics = TopologyReplayMetrics.measure(sample.points(), primary, maxEdge);
                var addedMetrics = TopologyReplayMetrics.measure(List.of(), added, limits.maxLength());
                // 主边与补连边分别按各自限长计数，避免把合法补边按主边上限误报。
                int overlong = primaryMetrics.overlongEdges() + addedMetrics.overlongEdges();
                csv.append(String.format(Locale.ROOT, "%s,%s,%d,%d,%d,%d,%d,%d,%d,%d,%d,%.6f,%s,"
                                + "%s,%d,%d,%d,%d,%d,%d,%.1f,%d%n",
                        csvCell(sample.name()), planner.name(), metrics.inputPoints(), metrics.vertices(), metrics.edges(),
                        metrics.components(), metrics.isolatedInput(), metrics.maxDegree(), metrics.cycles(),
                        metrics.duplicateEdges(), overlong, metrics.totalLength(), metrics.edgeHash(), stage,
                        primaryMetrics.edges(), primaryMetrics.components(), primaryMetrics.overlongEdges(),
                        addedMetrics.edges(), addedMetrics.overlongEdges(), limits.maxLength(), limits.minAngle(),
                        limits.degreeCap()));
            }
        }
        write(output, csv.toString());
        System.out.printf(Locale.ROOT, "[TOPOLOGY-REPLAY] PASS cases=%d planners=%d rows=%d output=%s%n",
                cases.size(), planners.size(), cases.size() * planners.size(), output.toAbsolutePath());
    }

    /** 从冻结旧测量台导出原始点位，保留其固定随机种子及三种点场生成算法。 */
    private static void exportLegacyCases(Path target, int count, int span, int minimumPoints) throws Exception {
        Class<?> harness = Class.forName("net.shiroha233.roadweaver.tuning.TopologyHarness");
        Method generator = harness.getDeclaredMethod("synthetic", int.class, int.class, int.class);
        generator.setAccessible(true);
        List<?> cases = (List<?>) generator.invoke(null, count, span, minimumPoints);
        JsonObject root = new JsonObject();
        root.addProperty("format", 1);
        root.addProperty("terrain", "flat-y0");
        root.addProperty("generator", "TopologyHarness.synthetic");
        root.addProperty("seed", 20261015);
        root.addProperty("span", span);
        root.addProperty("minimumPoints", minimumPoints);
        JsonArray samples = new JsonArray();
        for (Object sample : cases) {
            Method name = sample.getClass().getDeclaredMethod("name");
            Method points = sample.getClass().getDeclaredMethod("points");
            name.setAccessible(true);
            points.setAccessible(true);
            JsonObject entry = new JsonObject();
            entry.addProperty("name", (String) name.invoke(sample));
            JsonArray positions = new JsonArray();
            for (Object point : (List<?>) points.invoke(sample)) {
                BlockPos pos = (BlockPos) point;
                JsonArray pair = new JsonArray();
                pair.add(pos.getX());
                pair.add(pos.getZ());
                positions.add(pair);
            }
            entry.add("points", positions);
            samples.add(entry);
        }
        root.add("cases", samples);
        write(target, new GsonBuilder().setPrettyPrinting().create().toJson(root) + "\n");
        System.out.println("[TOPOLOGY-CASES] generatorSource=" + harness.getProtectionDomain().getCodeSource().getLocation());
    }

    private static List<TopologyCase> readCases(byte[] bytes) {
        var root = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
        if (root.get("format").getAsInt() != 1 || !root.get("terrain").getAsString().equals("flat-y0")) {
            throw new IllegalArgumentException("点位格式必须为第一版平坦零高地形");
        }
        List<TopologyCase> cases = new ArrayList<>();
        for (var sample : root.getAsJsonArray("cases")) {
            JsonObject entry = sample.getAsJsonObject();
            List<BlockPos> points = new ArrayList<>();
            for (var pair : entry.getAsJsonArray("points")) {
                var values = pair.getAsJsonArray();
                points.add(new BlockPos(values.get(0).getAsInt(), 0, values.get(1).getAsInt()));
            }
            cases.add(new TopologyCase(entry.get("name").getAsString(), points));
        }
        return cases;
    }

    /** 反射只适配跨仓类型，实际选边调用旧仓工厂和NetworkPlanner接口。 */
    private static List<Planner> legacyPlanners() throws Exception {
        Class<?> algorithm = Class.forName("net.shiroha233.roadweaver.config.sub.PlanningConfig$PlanningAlgorithm");
        Class<?> factory = Class.forName("net.shiroha233.roadweaver.planning.NetworkPlannerFactory");
        Method create = factory.getMethod("create", algorithm);
        Method plan = Class.forName("net.shiroha233.roadweaver.planning.NetworkPlanner")
                .getMethod("plan", List.class, int.class);
        List<Planner> planners = new ArrayList<>();
        for (Object value : algorithm.getEnumConstants()) {
            Object delegate = create.invoke(null, value);
            planners.add(new Planner(((Enum<?>) value).name(),
                    delegate.getClass().getProtectionDomain().getCodeSource().getLocation().toString(),
                    (points, limit) -> connections(plan.invoke(delegate, points, limit))));
        }
        return planners;
    }

    private static Planner pipelinePlanner(int step) throws Exception {
        Class<?> adapter = Class.forName("net.shiroha233.roadweaver.planning.impl.PipelineTopologyReplay");
        Method plan = adapter.getMethod("plan", List.class, int.class, int.class);
        String source = (String) adapter.getMethod("source").invoke(null);
        return new Planner("PIPELINE", source, (points, limit) -> connections(plan.invoke(null, points, limit, step)));
    }

    /** 点位补全和补边均调用对应仓库的正式实现，保留旧主拓扑插入的中间节点。 */
    private static Supplement supplement(String mode) throws Exception {
        String collectorClass = mode.equals("legacy") ? "RoadPlanningService" : "PlanningBoundsOps";
        String connectorClass = mode.equals("legacy") ? "impl.KNNPlanner" : "ComponentConnector";
        Class<?> collector = Class.forName("net.shiroha233.roadweaver.planning." + collectorClass);
        Class<?> connector = Class.forName("net.shiroha233.roadweaver.planning." + connectorClass);
        Method collect = collector.getDeclaredMethod("collectComponentPoints", List.class, List.class, List.class);
        collect.setAccessible(true);
        Method connect = connector.getMethod("connectComponents", List.class, List.class,
                int.class, double.class, int.class);
        System.out.println("[TOPOLOGY-SUPPLEMENT-SOURCE] collector="
                + collector.getProtectionDomain().getCodeSource().getLocation() + " connector="
                + connector.getProtectionDomain().getCodeSource().getLocation());
        return (points, primary, limits) -> connections(connect.invoke(null,
                collect.invoke(null, points, List.of(), primary), primary,
                limits.maxLength(), limits.minAngle(), limits.degreeCap()));
    }

    @SuppressWarnings("unchecked")
    private static List<StructureConnection> connections(Object value) {
        return (List<StructureConnection>) value;
    }

    private static void write(Path path, String text) throws Exception {
        Files.createDirectories(path.toAbsolutePath().getParent());
        Files.writeString(path, text, StandardCharsets.UTF_8);
    }

    private static String csvCell(String value) {
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }

    private record TopologyCase(String name, List<BlockPos> points) {}
    private record Planner(String name, String source, Search search) {}
    private record JoinLimits(int maxLength, double minAngle, int degreeCap) {}
    @FunctionalInterface
    private interface Supplement {
        List<StructureConnection> connect(List<BlockPos> points, List<StructureConnection> primary,
                                          JoinLimits limits) throws Exception;
    }
    @FunctionalInterface
    private interface Search {
        List<StructureConnection> plan(List<BlockPos> points, int limit) throws Exception;
    }
}
