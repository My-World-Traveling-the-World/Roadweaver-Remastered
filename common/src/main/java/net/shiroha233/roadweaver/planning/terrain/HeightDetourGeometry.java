/* 文件职责：验证施工高度绕行能形成连续的隧道断面和立体净空。 */
package net.shiroha233.roadweaver.planning.terrain;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import net.minecraft.core.BlockPos;

import java.util.ArrayList;
import java.util.List;

final class HeightDetourGeometry {
    private HeightDetourGeometry() {}

    record Conflict(int earlier, int later, String reason) {}

    static List<BlockPos> splice(List<BlockPos> path, int start, int end, List<BlockPos> candidate, int clearance) {
        var combined = new ArrayList<BlockPos>(path.size() - (end - start + 1) + candidate.size());
        combined.addAll(path.subList(0, start));
        combined.addAll(candidate);
        combined.addAll(path.subList(end + 1, path.size()));
        return conflict(combined, clearance) == null ? List.copyOf(combined) : null;
    }

    static Conflict conflict(List<BlockPos> path, int clearance) {
        var lastVisit = new Long2IntOpenHashMap();
        lastVisit.defaultReturnValue(-1);
        int[] previous = new int[path.size()];
        for (int i = 0; i < path.size(); i++) {
            BlockPos station = path.get(i);
            long key = column(station);
            // 施工用前后站确定断面朝向。折返到同一列会使中间站没有法线。
            if (i >= 2 && key == column(path.get(i - 2))) {
                return new Conflict(i - 2, i, "reversed-section");
            }
            int earlier = lastVisit.put(key, i);
            if (earlier == i - 1 && i > 0) return new Conflict(earlier, i, "vertical-section");
            previous[i] = earlier;
            for (int j = earlier; j >= 0; j = previous[j]) {
                int dy = Math.abs(station.getY() - path.get(j).getY());
                // 路面方块在目标站高下一格。相同高度可汇入，立体交叉必须给下层留足净空。
                if (dy > 0 && dy <= clearance) return new Conflict(j, i, "overlapping-decks");
            }
        }
        return null;
    }

    private static long column(BlockPos p) {
        return BlockPos.asLong(p.getX(), 0, p.getZ());
    }
}
