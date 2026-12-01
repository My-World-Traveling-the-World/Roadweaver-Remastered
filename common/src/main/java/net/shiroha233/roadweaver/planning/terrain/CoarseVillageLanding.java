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
import java.util.function.Supplier;

final class CoarseVillageLanding {
    private static final int STEEP_APPROACH_HEIGHT = 24;

    private CoarseVillageLanding() {}

    // 首选沿海入口只确认一列。首选失败后才展开其余面，避免每条沿海路都补采。
    record Candidates(BlockPos preferred, Supplier<List<BlockPos>> options) {}

    static Integer confirmedDryHeight(BlockPos point, AccurateHeightSampler accurate,
            StreamsReflowingCompat.SamplingSession streams) {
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
    }

    static Candidates candidates(BoundingBox box, BlockPos original, BlockPos other, int step,
            PathTerrainField terrain, Function<BlockPos, Integer> dryHeight) {
        if (box == null) return new Candidates(original, () -> List.of(original));
        var faces = faces(box, original, other, step);
        var direct = faces.getFirst();
        boolean covered = terrain.contains(direct.getX(), direct.getZ());
        BlockPos evidence = covered ? direct : original;
        int ground = terrain.height(evidence.getX(), evidence.getZ());
        boolean coastal = terrain.isColumnWater(evidence.getX(), evidence.getZ()) || ground <= terrain.seaLevel() + 3;
        // 从谷地上山和从高处下到村庄需要同样的坡长。缓坡旱地沿用原入口。
        if (!coastal && Math.abs((long) ground - other.getY()) < STEEP_APPROACH_HEIGHT) {
            return new Candidates(original, () -> List.of(original));
        }
        Integer directHeight = covered ? dryHeight.apply(direct) : null;
        BlockPos directLanding = directHeight == null ? null : direct.atY(directHeight);
        if (coastal && directLanding != null) {
            return new Candidates(directLanding, () ->
                    confirmedOptions(original, directLanding, faces, terrain, dryHeight));
        }
        var options = confirmedOptions(original, directLanding, faces, terrain, dryHeight);
        // 旧入口留给实测对照，不用粗列高程给它抢占首选旱岸。
        var best = options.stream().skip(directLanding != null && directLanding.equals(original) ? 0 : 1)
                .min(Comparator.comparingDouble(landing -> cost(landing, other))).orElse(original);
        return new Candidates(best, () -> options);
    }

    private static List<BlockPos> confirmedOptions(BlockPos original, BlockPos directLanding,
            List<BlockPos> faces, PathTerrainField terrain, Function<BlockPos, Integer> dryHeight) {
        var options = new ArrayList<BlockPos>();
        options.add(original);
        if (directLanding != null && !original.equals(directLanding)) options.add(directLanding);
        for (BlockPos face : faces.subList(1, faces.size())) {
            if (!terrain.contains(face.getX(), face.getZ())) continue;
            Integer height = dryHeight.apply(face);
            if (height != null) {
                BlockPos landing = face.atY(height);
                if (!original.equals(landing)) options.add(landing);
            }
        }
        return options;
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
