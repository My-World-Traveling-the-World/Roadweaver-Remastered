/* 文件职责：用同一地形坡度代价后验评分不同寻路器导出的原始路线。 */
package net.shiroha233.roadweaver.tuning;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.metric.FinslerMetric;
import net.shiroha233.roadweaver.metric.ObstacleField;
import net.shiroha233.roadweaver.metric.TerrainField;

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
        for (int index = 0; index < args.length; index++) {
            switch (args[index]) {
                case "--seed" -> seed = Long.parseLong(args[++index]);
                case "--grade-weight" -> gradeWeight = Double.parseDouble(args[++index]);
                case "--path-file" -> pathFile = Path.of(args[++index]);
                default -> throw new IllegalArgumentException("未知参数：" + args[index]);
            }
        }
        if (pathFile == null) throw new IllegalArgumentException("必须提供 --path-file");

        SyntheticTerrain terrain = new SyntheticTerrain(seed);
        TerrainField heightField = new TerrainField() {
            @Override public int height(int x, int z) { return terrain.surfaceY(x, z); }
            @Override public int minX() { return SyntheticTerrain.WORLD_MIN_X; }
            @Override public int maxX() { return SyntheticTerrain.WORLD_MAX_X; }
            @Override public int minZ() { return SyntheticTerrain.WORLD_MIN_Z; }
            @Override public int maxZ() { return SyntheticTerrain.WORLD_MAX_Z; }
        };
        FinslerMetric metric = new FinslerMetric(heightField, ObstacleField.NONE, gradeWeight, 0.0);
        List<BlockPos> path = readPath(pathFile, seed);
        double objectiveCost = 0.0;
        for (int index = 1; index < path.size(); index++) {
            BlockPos from = path.get(index - 1);
            BlockPos to = path.get(index);
            objectiveCost += metric.edgeCost(from.getX(), from.getZ(), to.getX(), to.getZ());
        }

        RouteQualityMetrics quality = RouteQualityMetrics.of(path, terrain);
        System.out.printf(java.util.Locale.ROOT,
                "seed=%d nodes=%d gradeWeight=%.2f terrainFinslerCost=%.3f length=%.3f "
                        + "straightness=%.3f absYDelta=%.3f maxGrade=%.3f waterNodes=%d%n",
                seed, path.size(), gradeWeight, objectiveCost, quality.pathLength, quality.straightness,
                quality.totalClimb, quality.maxGrade, quality.waterNodeCount);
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
