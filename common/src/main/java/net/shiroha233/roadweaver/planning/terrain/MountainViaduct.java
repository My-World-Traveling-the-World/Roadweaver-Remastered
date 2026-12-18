/* 文件职责：山尖没有连续路肩时，沿山环绕或两侧折返，用干谷桥补足锁高端点之间的坡长。 */
package net.shiroha233.roadweaver.planning.terrain;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;

final class MountainViaduct {
    private MountainViaduct() {}

    /** 从高端向低端排弯。按实际站数定坡，反向连接只翻转交付顺序。 */
    static boolean search(BlockPos high, BlockPos low, int run, PinnedMountainDetour.Terrain terrain,
                          Predicate<List<BlockPos>> accept) {
        int dx = low.getX() - high.getX(), dz = low.getZ() - high.getZ();
        int distance = Math.max(Math.abs(dx), Math.abs(dz));
        int rise = high.getY() - low.getY();
        int pitch = Math.max(terrain.width() + 3, run);
        int reach = terrain.radius() - terrain.width();
        if (distance < pitch || distance > reach || rise <= 0) return false;
        int needed = rise * run;
        // 八邻接下半径 r 的一周约有 4√2 r 站，绕山时平均半径为终点半径的一半。
        double radius = Math.hypot(dx, dz);
        int laps = (int) Math.ceil(needed / (2 * Math.sqrt(2) * radius));
        // 两圈之间还需给内外路肩各留一格，窄山尖上的宽路直接尝试两侧折返。
        if (laps > 1 && radius <= reach && laps * (terrain.width() + 2) <= radius) {
            for (int side : new int[]{1, -1}) {
                var controls = spiral(high, low, radius, side * laps);
                if (tryGrade(controls, needed, accept)) return true;
            }
        }
        int turns = Math.min(distance / pitch, Math.ceilDiv(needed, 2 * pitch));
        // 每次折返有两道斜切。给弯内侧多留一站，同一铺面不会同时分到两个台阶。
        for (; turns >= 1; turns--) {
            int bevel = Math.min(pitch / 2, terrain.width() / 2 + 1);
            int extent = Math.ceilDiv(needed - distance, 2 * turns) + bevel + 1;
            if (extent > reach) break;
            if (extent <= bevel) continue;
            for (int side : new int[]{1, -1}) {
                var controls = fold(high, low, turns, side * extent, bevel);
                if (tryGrade(controls, needed, accept)) return true;
            }
        }
        return false;
    }

    /** 从山脚反推旋向和圈距，内圈预留一幅路宽再直通山尖，避免相邻路肩互相侵占。 */
    private static List<BlockPos> spiral(BlockPos high, BlockPos low, double radius, int laps) {
        double axis = Math.atan2(low.getZ() - high.getZ(), low.getX() - high.getX());
        var controls = new ArrayList<BlockPos>();
        controls.add(low);
        double limit = (Math.abs(laps) - 1) * Math.TAU;
        double angle = 0;
        while (angle < limit) {
            double r = radius * (1 - angle / (Math.abs(laps) * Math.TAU));
            angle = Math.min(limit, angle + Math.min(Math.PI / 4, 3.0 / r));
            double next = radius * (1 - angle / (Math.abs(laps) * Math.TAU));
            double theta = axis + Math.copySign(angle, laps);
            controls.add(high.offset((int) Math.round(next * Math.cos(theta)), 0,
                    (int) Math.round(next * Math.sin(theta))));
        }
        controls.add(high);
        return controls.reversed();
    }

    /** 折返按两点连线的法向错开。每过一次中轴就有一次沿山坡重新落地的机会。 */
    private static List<BlockPos> fold(BlockPos high, BlockPos low, int turns, int extent, int bevel) {
        int dx = low.getX() - high.getX(), dz = low.getZ() - high.getZ();
        int distance = Math.max(Math.abs(dx), Math.abs(dz));
        var controls = new ArrayList<BlockPos>();
        controls.add(high);
        for (int i = 0; i < turns; i++) {
            int from = Math.round((float) i * distance / turns);
            int to = Math.round((float) (i + 1) * distance / turns);
            int inner = extent - Integer.signum(extent) * bevel;
            controls.add(offset(high, dx, dz, from, inner));
            controls.add(offset(high, dx, dz, from + bevel, extent));
            if (to - from > 2 * bevel) controls.add(offset(high, dx, dz, to - bevel, extent));
            controls.add(offset(high, dx, dz, to, inner));
            extent = -extent;
        }
        controls.add(low);
        return controls;
    }

    private static boolean tryGrade(List<BlockPos> controls, int needed, Predicate<List<BlockPos>> accept) {
        var line = PathPostProcessor.densifyStationGaps(controls, 1);
        if (line.size() <= needed) return false;
        var high = line.getFirst();
        var low = line.getLast();
        for (int i = 1; i + 1 < line.size(); i++) {
            int drop = (int) Math.round((high.getY() - low.getY()) * (double) i / (line.size() - 1));
            line.set(i, line.get(i).atY(high.getY() - drop));
        }
        return accept.test(List.copyOf(line));
    }

    private static BlockPos offset(BlockPos high, int dx, int dz, int along, int across) {
        double scale = Math.max(Math.abs(dx), Math.abs(dz));
        return high.offset((int) Math.round((along * dx - across * dz) / scale), 0,
                (int) Math.round((along * dz + across * dx) / scale));
    }
}
