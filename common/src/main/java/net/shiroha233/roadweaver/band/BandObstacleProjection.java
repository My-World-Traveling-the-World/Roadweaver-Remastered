/* 文件职责：在保持端点与站数的条件下，把弹性带的内点和受阻线段移出障碍。 */
package net.shiroha233.roadweaver.band;

import java.util.ArrayList;
import java.util.List;

/** 有界投影找不到可行位置时保留原几何，交由上层完整走廊检查决定是否接受。 */
final class BandObstacleProjection {
    record Result(List<BandResult.Point> points, int projected) {}

    static Result project(List<BandResult.Point> input, ElasticBandSolver.BlockedCheck blocked, int radius) {
        int size = input.size();
        int[] xs = new int[size], zs = new int[size];
        for (int i = 0; i < size; i++) {
            xs[i] = input.get(i).x();
            zs[i] = input.get(i).z();
        }
        int projected = 0;
        for (int i = 1; i < size - 1; i++) {
            if (!blocked.blocked(xs[i], zs[i])) continue;
            var free = nearestFree(xs[i], zs[i], blocked, radius);
            if (free == null) continue;
            xs[i] = free.x();
            zs[i] = free.z();
            projected++;
        }
        for (int i = 0; i < size - 1; i++) {
            if (clear(xs[i], zs[i], xs[i + 1], zs[i + 1], blocked)) continue;
            if (moveSegment(xs, zs, i, blocked, radius)) projected++;
        }
        var points = new ArrayList<BandResult.Point>(size);
        for (int i = 0; i < size; i++) points.add(new BandResult.Point(xs[i], zs[i]));
        return new Result(List.copyOf(points), projected);
    }

    /** 两端均可动时平移该段，固定一个端点时只移动内点。已经处理的前段也须保持可通行。 */
    private static boolean moveSegment(int[] xs, int[] zs, int index,
            ElasticBandSolver.BlockedCheck blocked, int radius) {
        boolean firstFixed = index == 0;
        boolean lastFixed = index + 1 == xs.length - 1;
        int scale = firstFixed || lastFixed ? 2 : 1;
        for (int r = 1; r <= radius; r++) {
            net.shiroha233.roadweaver.util.TaskFailures.throwIfInterrupted();
            for (int dx = -r; dx <= r; dx++) for (int dz = -r; dz <= r; dz++) {
                if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                int ax = xs[index] + (firstFixed ? 0 : dx * scale);
                int az = zs[index] + (firstFixed ? 0 : dz * scale);
                int bx = xs[index + 1] + (lastFixed ? 0 : dx * scale);
                int bz = zs[index + 1] + (lastFixed ? 0 : dz * scale);
                if (!clear(ax, az, bx, bz, blocked)) continue;
                if (index > 0 && !clear(xs[index - 1], zs[index - 1], ax, az, blocked)) continue;
                xs[index] = ax;
                zs[index] = az;
                xs[index + 1] = bx;
                zs[index + 1] = bz;
                return true;
            }
        }
        return false;
    }

    private static boolean clear(int ax, int az, int bx, int bz, ElasticBandSolver.BlockedCheck blocked) {
        int steps = Math.max(Math.abs(bx - ax), Math.abs(bz - az));
        if (steps == 0) return !blocked.blocked(ax, az);
        for (int i = 0; i <= steps; i++) {
            double t = i / (double) steps;
            if (blocked.blocked((int) Math.round(ax + (bx - ax) * t),
                    (int) Math.round(az + (bz - az) * t))) return false;
        }
        return true;
    }

    private static BandResult.Point nearestFree(int x, int z, ElasticBandSolver.BlockedCheck blocked, int radius) {
        for (int r = 1; r <= radius; r++) {
            BandResult.Point best = null;
            int bestDistance = Integer.MAX_VALUE;
            for (int dx = -r; dx <= r; dx++) for (int dz = -r; dz <= r; dz++) {
                if (Math.max(Math.abs(dx), Math.abs(dz)) != r || blocked.blocked(x + dx, z + dz)) continue;
                int distance = dx * dx + dz * dz;
                if (distance < bestDistance) {
                    bestDistance = distance;
                    best = new BandResult.Point(x + dx, z + dz);
                }
            }
            if (best != null) return best;
        }
        return null;
    }
}
