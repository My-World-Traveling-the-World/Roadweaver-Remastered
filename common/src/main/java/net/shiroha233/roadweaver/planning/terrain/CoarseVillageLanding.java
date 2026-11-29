/* 文件职责：从村庄包围盒外选可通行的候选入口，先验证岸线再定粗走廊。 */
package net.shiroha233.roadweaver.planning.terrain;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Function;

final class CoarseVillageLanding {
    private CoarseVillageLanding() {}

    static BlockPos choose(BoundingBox box, BlockPos original, BlockPos other, int step,
            PathTerrainField terrain, AccurateHeightSampler accurate, StreamsReflowingCompat.SamplingSession streams) {
        if (box == null) return original;
        return choose(box, original, other, step, terrain, point -> {
            if (streams.isFailed()) return null;
            if (streams.isAvailable()) {
                var river = streams.sample(point.getX(), point.getZ());
                var lake = streams.sampleLake(point.getX(), point.getZ());
                if (river.isUnknown() || lake.isUnknown() || river.inChannel() || lake.present()) return null;
            }
            long key = AccurateHeightSample.key(point.getX(), point.getZ());
            var sample = accurate.cachedSample(point.getX(), point.getZ());
            if (sample == null) sample = accurate.sampleByChunk(List.of(point)).get(key);
            // 海滩的粗高度可能来自海床。只在候选入口读取精采确认干湿。
            return sample == null || sample.worldSurfaceWg() > sample.oceanFloorWg()
                    ? null : accurate.surfaceHeight(sample);
        });
    }

    static BlockPos choose(BoundingBox box, BlockPos original, BlockPos other, int step,
            PathTerrainField terrain, Function<BlockPos, Integer> dryHeight) {
        var faces = faces(box, original, other, step);
        var direct = faces.getFirst();
        if (!terrain.contains(direct.getX(), direct.getZ())) return original;
        int ground = terrain.height(direct.getX(), direct.getZ());
        // 旱地低坡保持原来的进村方向，只在沿海或高差明显时比较多个面。
        boolean coastal = terrain.isColumnWater(direct.getX(), direct.getZ()) || ground <= terrain.seaLevel() + 3;
        if (!coastal && ground - other.getY() < 24) return original;
        Integer directHeight = dryHeight.apply(direct);
        if (coastal && directHeight != null) return direct.atY(directHeight);
        BlockPos best = directHeight == null ? original : direct.atY(directHeight);
        double score = directHeight == null ? Double.POSITIVE_INFINITY : cost(best, other);
        for (BlockPos candidate : faces.subList(1, faces.size())) {
            if (!terrain.contains(candidate.getX(), candidate.getZ())) continue;
            Integer height = dryHeight.apply(candidate);
            if (height == null) continue;
            BlockPos landing = candidate.atY(height);
            double next = cost(landing, other);
            if (next < score) {
                score = next;
                best = landing;
            }
        }
        return best;
    }

    private static List<BlockPos> faces(BoundingBox box, BlockPos center, BlockPos other, int step) {
        int west = Math.floorDiv(box.minX() - 1, step) * step;
        int east = (Math.floorDiv(box.maxX(), step) + 1) * step;
        int north = Math.floorDiv(box.minZ() - 1, step) * step;
        int south = (Math.floorDiv(box.maxZ(), step) + 1) * step;
        int x = gridInside(other.getX(), box.minX(), box.maxX(), step);
        int z = gridInside(other.getZ(), box.minZ(), box.maxZ(), step);
        var rows = new ArrayList<>(List.of(new BlockPos(west, 0, z), new BlockPos(east, 0, z),
                new BlockPos(x, 0, north), new BlockPos(x, 0, south)));
        rows.sort(Comparator.comparingDouble(p -> horizontal(p, other)));
        int centerX = gridInside(center.getX(), box.minX(), box.maxX(), step);
        int centerZ = gridInside(center.getZ(), box.minZ(), box.maxZ(), step);
        // 每面还试中部，避免朝对端的投影恰好落在同一条海湾边上。
        for (BlockPos middle : List.of(new BlockPos(west, 0, centerZ), new BlockPos(east, 0, centerZ),
                new BlockPos(centerX, 0, north), new BlockPos(centerX, 0, south))) {
            if (!rows.contains(middle)) rows.add(middle);
        }
        return rows;
    }

    private static int gridInside(int at, int min, int max, int step) {
        int least = -Math.floorDiv(-min, step) * step;
        int greatest = Math.floorDiv(max, step) * step;
        if (least > greatest) return Math.floorDiv(min, step) * step;
        return Math.clamp(Math.floorDiv(at, step) * step, least, greatest);
    }

    private static double cost(BlockPos landing, BlockPos other) {
        return horizontal(landing, other) + 3.0 * Math.abs(landing.getY() - other.getY());
    }

    private static double horizontal(BlockPos a, BlockPos b) {
        return Math.hypot((double) a.getX() - b.getX(), (double) a.getZ() - b.getZ());
    }

}
