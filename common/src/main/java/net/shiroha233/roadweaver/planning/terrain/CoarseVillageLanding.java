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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

final class CoarseVillageLanding {
    private CoarseVillageLanding() {}

    // 首选只确认一列。首选失败后才展开其余面，避免普通连接重复精采。
    record Candidates(BlockPos preferred, Supplier<List<BlockPos>> options, boolean wetBoundary) {
        boolean isWet(BlockPos point) { return wetBoundary && preferred.equals(point); }
    }

    record Column(int height, int depth) {
        Column(int height, boolean dry) { this(height, dry ? 0 : 1); }
        boolean dry() { return depth == 0; }
    }

    static Column sampleBoundary(BlockPos point, AccurateHeightSampler accurate,
            StreamsReflowingCompat.SamplingSession streams) {
        long key = AccurateHeightSample.key(point.getX(), point.getZ());
        // 村口只请求当前列，即使日后把多个候选合批也不能提升为整块精采。
        var sample = accurate.samplePositions(List.of(point)).get(key);
        return column(point, accurate, sample, streams);
    }

    /** 只补采两套岸线控制点和路肩，复用本轮已查过的世界生成列。 */
    static Map<BlockPos, Column> sampleShore(List<BlockPos> positions, AccurateHeightSampler accurate,
            StreamsReflowingCompat.SamplingSession streams) {
        var samples = accurate.surveyColumns(positions);
        var result = new LinkedHashMap<BlockPos, Column>();
        for (var point : positions) {
            var sample = samples.get(AccurateHeightSample.key(point.getX(), point.getZ()));
            var value = column(point, accurate, sample, streams);
            if (streams.isFailed()) return Map.of();
            if (value != null) result.put(point, value);
        }
        return result;
    }

    private static Column column(BlockPos point, AccurateHeightSampler accurate, AccurateHeightSample sample,
            StreamsReflowingCompat.SamplingSession streams) {
        if (sample == null) return null;
        boolean wet = false;
        if (streams.isAvailable()) {
            var river = streams.sample(point.getX(), point.getZ());
            var lake = streams.sampleLake(point.getX(), point.getZ());
            if (!lake.isUnknown() && lake.present()) return new Column(lake.surfaceY() + 1, Math.max(1, lake.depth()));
            if (river.isConfirmedChannel()) return new Column(river.waterSurfaceY() + 1, Math.max(1, river.depth()));
            // 扩展数据缺失时使用下面的原版精采确认干湿，已确认的水域仍参与判定。
            wet = !river.isUnknown() && river.inChannel();
        }
        return new Column(accurate.surfaceHeight(sample),
                Math.max(wet ? 1 : 0, sample.worldSurfaceWg() - sample.oceanFloorWg()));
    }

    static Candidates candidates(BoundingBox box, BlockPos original, BlockPos other,
            PathTerrainField terrain, Function<BlockPos, Column> sample) {
        if (box == null) return new Candidates(original, () -> List.of(original), false);
        var faces = faces(box, original, other);
        var direct = faces.getFirst();
        Column directColumn = terrain.contains(direct.getX(), direct.getZ()) ? sample.apply(direct) : null;
        BlockPos directLanding = directColumn != null && directColumn.dry() ? direct.atY(directColumn.height()) : null;
        // 先验证真正交点的坡面。只在该交点不可建时，打开村界上的其他候选。
        if (directLanding != null) {
            return new Candidates(directLanding, () ->
                    confirmedOptions(directLanding, faces, terrain, sample), false);
        }
        var options = confirmedOptions(directLanding, faces, terrain, sample);
        var best = options.stream().min(Comparator.comparingDouble(landing -> cost(landing, other)));
        if (best.isPresent()) return new Candidates(best.get(), () -> options, false);
        // 确证的湿交点仍可给近岸引道精修。没有可靠高程时，本次不发布村口草稿。
        if (directColumn == null) return new Candidates(null, List::of, false);
        var wetBoundary = direct.atY(directColumn.height());
        return new Candidates(wetBoundary, () -> List.of(wetBoundary), true);
    }

    private static List<BlockPos> confirmedOptions(BlockPos directLanding, List<BlockPos> faces,
            PathTerrainField terrain, Function<BlockPos, Column> sample) {
        var options = new ArrayList<BlockPos>();
        if (directLanding != null) options.add(directLanding);
        for (BlockPos face : faces.subList(1, faces.size())) {
            if (!terrain.contains(face.getX(), face.getZ())) continue;
            var column = sample.apply(face);
            if (column != null && column.dry()) options.add(face.atY(column.height()));
        }
        return options;
    }

    private static List<BlockPos> faces(BoundingBox box, BlockPos center, BlockPos other) {
        int west = box.minX() - 1, east = box.maxX() + 1, north = box.minZ() - 1, south = box.maxZ() + 1;
        int x = Math.clamp(other.getX(), box.minX(), box.maxX());
        int z = Math.clamp(other.getZ(), box.minZ(), box.maxZ());
        var rows = new ArrayList<>(List.of(new BlockPos(west, 0, z), new BlockPos(east, 0, z),
                new BlockPos(x, 0, north), new BlockPos(x, 0, south)));
        rows.sort(Comparator.comparingDouble(p -> horizontal(p, other)));
        var intersection = outwardIntersection(box, center, other, west, east, north, south);
        if (intersection != null) {
            // 对角连线的出盒点通常既不在正中也不等于另一结构的投影。
            rows.remove(intersection);
            rows.addFirst(intersection);
        }
        int centerX = Math.clamp(center.getX(), box.minX(), box.maxX());
        int centerZ = Math.clamp(center.getZ(), box.minZ(), box.maxZ());
        // 每面还试中部，避免朝对端的投影恰好落在同一条海湾边上。
        for (BlockPos middle : List.of(new BlockPos(west, 0, centerZ), new BlockPos(east, 0, centerZ),
                new BlockPos(centerX, 0, north), new BlockPos(centerX, 0, south))) {
            if (!rows.contains(middle)) rows.add(middle);
        }
        return rows;
    }

    private static BlockPos outwardIntersection(BoundingBox box, BlockPos center, BlockPos other,
            int west, int east, int north, int south) {
        if (center.getX() < box.minX() || center.getX() > box.maxX()
                || center.getZ() < box.minZ() || center.getZ() > box.maxZ()) return null;
        double dx = (double) other.getX() - center.getX(), dz = (double) other.getZ() - center.getZ();
        double tx = dx == 0 ? Double.POSITIVE_INFINITY : ((dx > 0 ? box.maxX() : box.minX()) - center.getX()) / dx;
        double tz = dz == 0 ? Double.POSITIVE_INFINITY : ((dz > 0 ? box.maxZ() : box.minZ()) - center.getZ()) / dz;
        if (Math.min(tx, tz) >= 1.0D) return null;
        if (tx <= tz) {
            int z = Math.clamp((int) Math.round(center.getZ() + tx * dz), box.minZ(), box.maxZ());
            return new BlockPos(dx < 0 ? west : east, 0, z);
        }
        int x = Math.clamp((int) Math.round(center.getX() + tz * dx), box.minX(), box.maxX());
        return new BlockPos(x, 0, dz < 0 ? north : south);
    }

    private static double cost(BlockPos landing, BlockPos other) {
        return horizontal(landing, other) + 3.0 * Math.abs(landing.getY() - other.getY());
    }

    private static double horizontal(BlockPos a, BlockPos b) {
        return Math.hypot((double) a.getX() - b.getX(), (double) a.getZ() - b.getZ());
    }

}
