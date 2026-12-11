/* 文件职责：用同一地形坡度代价后验评分不同寻路器导出的原始路线。 */
package net.shiroha233.roadweaver.tuning;

import net.minecraft.core.BlockPos;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.world.level.block.Blocks;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.metric.FinslerMetric;
import net.shiroha233.roadweaver.metric.ObstacleField;
import net.shiroha233.roadweaver.metric.TerrainField;
import net.shiroha233.roadweaver.pathlogic.construction.RoadConstructionVolumePlanner;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathWidthRasterizer;

import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** 对已导出的路线计算共用的地形坡度边代价，不代表来源寻路器使用了该目标。 */
public final class SharedRouteObjectiveReplay {
    private SharedRouteObjectiveReplay() {}

    public static void main(String[] args) throws IOException {
        long seed = 0;
        double gradeWeight = 1.0;
        Path pathFile = null;
        Path roadFile = null;
        Path terrainFile = null;
        Path obstacleFile = null;
        Path configFile = null;
        int width = 5;
        for (int index = 0; index < args.length; index++) {
            switch (args[index]) {
                case "--seed" -> seed = Long.parseLong(args[++index]);
                case "--grade-weight" -> gradeWeight = Double.parseDouble(args[++index]);
                case "--path-file" -> pathFile = Path.of(args[++index]);
                case "--road-file" -> roadFile = Path.of(args[++index]);
                case "--terrain-file" -> terrainFile = Path.of(args[++index]);
                case "--obstacle-file" -> obstacleFile = Path.of(args[++index]);
                case "--config-file" -> configFile = Path.of(args[++index]);
                case "--width" -> width = Integer.parseInt(args[++index]);
                default -> throw new IllegalArgumentException("未知参数：" + args[index]);
            }
        }
        if ((pathFile == null) == (roadFile == null)) {
            throw new IllegalArgumentException("必须选择 --path-file 或 --road-file 之一");
        }
        if (roadFile != null && terrainFile == null) {
            throw new IllegalArgumentException("持久道路对照必须提供匹配的 --terrain-file");
        }
        if (width < 1) throw new IllegalArgumentException("路宽必须为正数");
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        ModConfig config = new ModConfig();
        if (configFile != null) {
            try (var reader = Files.newBufferedReader(configFile)) {
                config = new com.google.gson.Gson().fromJson(reader, ModConfig.class);
            }
            if (config == null) throw new IOException("配置文件为空");
        }
        config.sanitize();

        SyntheticTerrain terrain = new SyntheticTerrain(seed);
        RealTerrain real = terrainFile == null ? null : RealTerrain.load(terrainFile.toString());
        TerrainField heightField = new TerrainField() {
            @Override public int height(int x, int z) {
                requireSample(real, x, z);
                return real == null ? terrain.surfaceY(x, z) : real.surfaceY(x, z);
            }
            @Override public int minX() { return real == null ? SyntheticTerrain.WORLD_MIN_X : real.minX(); }
            @Override public int maxX() { return real == null ? SyntheticTerrain.WORLD_MAX_X : real.maxX(); }
            @Override public int minZ() { return real == null ? SyntheticTerrain.WORLD_MIN_Z : real.minZ(); }
            @Override public int maxZ() { return real == null ? SyntheticTerrain.WORLD_MAX_Z : real.maxZ(); }
        };
        FinslerMetric metric = new FinslerMetric(heightField, ObstacleField.NONE, gradeWeight, 0.0);
        List<BlockPos> path = pathFile == null ? List.of() : readPath(pathFile, seed);
        RoadData road = roadFile == null ? rawRoad(path, width) : readRoad(roadFile);
        if (roadFile != null) {
            var centers = road.roadSegmentList();
            if (road.targetY().size() != centers.size()) throw new IllegalArgumentException("道路缺少对应的定稿高程");
            path = java.util.stream.IntStream.range(0, centers.size())
                    .mapToObj(i -> centers.get(i).middlePos().atY(road.targetY().get(i))).toList();
        }
        double objectiveCost = 0.0;
        for (int index = 1; index < path.size(); index++) {
            BlockPos from = path.get(index - 1);
            BlockPos to = path.get(index);
            objectiveCost += metric.edgeCost(from.getX(), from.getZ(), to.getX(), to.getZ());
        }

        RouteQualityMetrics.WaterProbe water = real == null ? terrain : real;
        RouteQualityMetrics quality = RouteQualityMetrics.of(path, water);
        System.out.printf(java.util.Locale.ROOT,
                "seed=%d nodes=%d gradeWeight=%.2f terrainFinslerCost=%.3f length=%.3f "
                        + "straightness=%.3f absYDelta=%.3f maxGrade=%.3f waterNodes=%d%n",
                seed, path.size(), gradeWeight, objectiveCost, quality.pathLength, quality.straightness,
                quality.totalClimb, quality.maxGrade, quality.waterNodeCount);
        var context = new RoadConstructionVolumePlanner.Context(config, heightField::height,
                (x, z) -> {
                    requireSample(real, x, z);
                    return real == null ? terrain.floorY(x, z) : real.floorY(x, z);
                }, water::isWater, null);
        var engineering = ConstructionReplayMetrics.measure(road, context, readObstacles(obstacleFile));
        System.out.printf(java.util.Locale.ROOT,
                "stage=%s width=%d stations=%d volumesComplete=%s columns=%d possibleBlocks=%d "
                        + "solidInVolume=%d waterInVolume=%d airInVolume=%d obstacleBlocks=%d fallingCapScanBlocks=%d%n",
                roadFile == null ? "raw-ground-projection" : "persisted-profile", road.width(),
                road.roadSegmentList().size(), engineering.complete(), engineering.columns(), engineering.blocks(),
                engineering.solidBlocks(), engineering.waterBlocks(), engineering.airBlocks(), engineering.obstacleBlocks(),
                engineering.fallingCapScanBlocks());
        System.out.printf("terrainModel=column-heights templateMode=procedural-fallback blockLookup=solid-default "
                        + "config=%s clearHeight=%d tunnelClearHeight=%d bridgeClearHeight=%d%n",
                configFile == null ? "defaults" : configFile, config.roadClearHeight(),
                config.tunnelClearHeight(), config.bridge().clearHeight());
    }

    /** 原始中心线只按原高程补成单位站，物理跨度留空。输出阶段明确标记这一投影。 */
    static RoadData rawRoad(List<BlockPos> path, int width) {
        var stations = PathPostProcessor.densifyStationGaps(path, 1);
        return new RoadData(width, 0, List.of(Blocks.STONE.defaultBlockState()), List.of(),
                PathWidthRasterizer.rasterizeStations(stations, width), List.of(),
                stations.stream().map(BlockPos::getY).toList(), RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
    }

    /** 使用正式道路编解码器保留跨度、逐列铺面标记和最终高程。 */
    static RoadData readRoad(Path file) throws IOException {
        try (var input = new DataInputStream(Files.newInputStream(file))) {
            var root = NbtIo.read(input);
            if (root == null || !root.contains("road")) throw new IOException("道路文件缺少 road 聚合根");
            return RoadData.CODEC.parse(NbtOps.INSTANCE, root.get("road")).getOrThrow(IOException::new);
        }
    }

    private static void requireSample(RealTerrain real, int x, int z) {
        if (real != null && !real.contains(x, z)) {
            throw new IllegalArgumentException("地形文件缺少路幅或梯度样本，坐标 " + x + "," + z);
        }
    }

    /** 每个非空行给出闭区间盒的 x0 y0 z0 x1 y1 z1，可用空白或逗号分隔。 */
    private static List<ConstructionReplayMetrics.Obstacle> readObstacles(Path file) throws IOException {
        if (file == null) return List.of();
        var obstacles = new ArrayList<ConstructionReplayMetrics.Obstacle>();
        for (String line : Files.readAllLines(file)) {
            if (line.isBlank() || line.stripLeading().startsWith("#")) continue;
            var coordinates = line.trim().split("[\\s,]+");
            if (coordinates.length != 6) throw new IllegalArgumentException("障碍行必须有六个坐标，内容 " + line);
            int[] values = java.util.Arrays.stream(coordinates).mapToInt(Integer::parseInt).toArray();
            obstacles.add(new ConstructionReplayMetrics.Obstacle(values[0], values[1], values[2],
                    values[3], values[4], values[5]));
        }
        return List.copyOf(obstacles);
    }

    private static List<BlockPos> readPath(Path file, long seed) throws IOException {
        Pattern point = Pattern.compile("^" + Pattern.quote(Long.toString(seed))
                + "\\s+(-?\\d+)\\s+(-?\\d+)\\s+(-?\\d+)(?:\\s+W)?$");
        List<BlockPos> path = new ArrayList<>();
        for (String line : Files.readAllLines(file)) {
            var match = point.matcher(line.trim());
            if (match.matches()) {
                int x = Integer.parseInt(match.group(1));
                int z = Integer.parseInt(match.group(2));
                int y = Integer.parseInt(match.group(3));
                path.add(new BlockPos(x, y, z));
            }
        }
        if (path.isEmpty()) throw new IllegalArgumentException("文件中没有该种子的站点：" + file);
        return path;
    }
}
