/* 文件职责：从实际区块清单提取沿线局部方向、两侧村庄和河流采样位置。 */
package net.shiroha233.roadweaver.planning;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.shiroha233.roadweaver.core.model.StructureConnection;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;

final class CorridorSurvey {
    private CorridorSurvey() {}

    /** 优先预热村口，再按 64 格间距取弦线。共用端点和正反向重复的列只取一次。 */
    static List<BlockPos> connectionSamples(List<StructureConnection> connections) {
        var points = new LinkedHashSet<BlockPos>();
        for (var edge : connections) {
            points.add(edge.from().atY(0));
            points.add(edge.to().atY(0));
        }
        for (var edge : connections) {
            var a = edge.from();
            long dx = (long) edge.to().getX() - a.getX();
            long dz = (long) edge.to().getZ() - a.getZ();
            // 超长手绘边也只占一片提示预算。正式走廊按实际站点全部检查。
            int steps = Math.min(1024, (int) Math.ceil(Math.hypot(dx, dz) / 64));
            for (int i = 1; i < steps; i++) {
                int x = (int) Math.floorDiv(a.getX() * (long) steps + dx * i, steps);
                int z = (int) Math.floorDiv(a.getZ() * (long) steps + dz * i, steps);
                points.add(new BlockPos(x, 0, z));
            }
        }
        return List.copyOf(points);
    }

    /** 每个命中的 2×2 区块格只取一个中心。到任一区块中心最多 √128 格，64 格覆盖所需的 48 格邻域。 */
    static List<BlockPos> riverSamples(long[] chunks) {
        var visited = new LongOpenHashSet();
        var points = new ArrayList<BlockPos>();
        for (long chunk : chunks) {
            int x = ChunkPos.getX(chunk) >> 1;
            int z = ChunkPos.getZ(chunk) >> 1;
            if (visited.add(ChunkPos.asLong(x, z))) points.add(new BlockPos(x * 32 + 16, 0, z * 32 + 16));
        }
        return points;
    }

    /** 长城按弯折处的局部走向分侧。首尾、负坐标和斜线共用实际选区，无需知道下单时的玩家位置。 */
    static List<Section> sections(long[] chunks) {
        var cells = new LinkedHashMap<Long, Moments>();
        for (long chunk : chunks) {
            int x = ChunkPos.getX(chunk), z = ChunkPos.getZ(chunk);
            long cell = ChunkPos.asLong(x >> 5, z >> 5);
            cells.computeIfAbsent(cell, ignored -> new Moments()).add(x * 16 + 8, z * 16 + 8);
        }
        var sections = new ArrayList<Section>(cells.size());
        cells.forEach((cell, center) -> {
            var nearby = new Moments();
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    var other = cells.get(ChunkPos.asLong(ChunkPos.getX(cell) + dx, ChunkPos.getZ(cell) + dz));
                    if (other != null) nearby.merge(other);
                }
            }
            double angle = nearby.angle();
            sections.add(new Section((int) Math.round(center.x), (int) Math.round(center.z),
                    Math.cos(angle), Math.sin(angle)));
        });
        return sections;
    }

    record Section(int x, int z, double dx, double dz) {
        double side(BlockPos point) {
            return (point.getZ() - z) * dx - (point.getX() - x) * dz;
        }

        /** 每段选两侧各自最近的村庄，沿线窗口交叠以覆盖斜向穿越和边界。 */
        BlockPos nearest(List<BlockPos> villages, boolean left) {
            BlockPos best = null;
            double distance = Double.POSITIVE_INFINITY;
            for (var point : villages) {
                double across = side(point);
                double along = (point.getX() - x) * dx + (point.getZ() - z) * dz;
                if ((across >= 0) != left || Math.abs(along) > 384 || Math.abs(across) > 1024) continue;
                double score = across * across + along * along;
                if (score < distance || score == distance && point.compareTo(best) < 0) {
                    best = point;
                    distance = score;
                }
            }
            return best;
        }
    }

    /** 在线合并二阶中心矩，避免世界边缘大坐标相减导致方向漂移。 */
    private static final class Moments {
        int count;
        double x, z, xx, xz, zz;

        void add(double px, double pz) {
            double dx = px - x, dz = pz - z;
            count++;
            x += dx / count;
            z += dz / count;
            xx += dx * (px - x);
            xz += dx * (pz - z);
            zz += dz * (pz - z);
        }

        void merge(Moments other) {
            double dx = other.x - x, dz = other.z - z;
            double ratio = (double) other.count / (count + other.count);
            xx += other.xx + dx * dx * count * ratio;
            xz += other.xz + dx * dz * count * ratio;
            zz += other.zz + dz * dz * count * ratio;
            x += dx * ratio;
            z += dz * ratio;
            count += other.count;
        }

        double angle() {
            return 0.5 * Math.atan2(2 * xz, xx - zz);
        }
    }
}
