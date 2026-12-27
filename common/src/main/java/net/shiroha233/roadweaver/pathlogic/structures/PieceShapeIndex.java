/* 文件职责：把大型模板的实体碰撞盒按水平位置分桶，保留每个碰撞盒的真实三维范围。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import java.util.List;
import net.minecraft.world.phys.AABB;

/** 仅作候选筛选。跨桶的形状登记到所有覆盖桶，最终仍调用原版相交判定。 */
final class PieceShapeIndex {
    private static final int CELL = 4;
    private final int x0, z0, width, depth;
    private final AABB[][] cells;

    private PieceShapeIndex(int x0, int z0, int width, int depth) {
        this.x0 = x0;
        this.z0 = z0;
        this.width = width;
        this.depth = depth;
        cells = new AABB[width * depth][];
    }

    private static int first(double min) {
        return (int) Math.floor(min / CELL);
    }

    private static int last(double max) {
        // AABB 的上端开区间在负坐标和恰好贴边时也要落回前一个桶。
        return (int) Math.ceil(max / CELL) - 1;
    }

    static PieceShapeIndex build(List<AABB> shapes, AABB bounds) {
        if (bounds == null || shapes.size() < 128) return null;
        int x0 = first(bounds.minX), z0 = first(bounds.minZ);
        int width = last(bounds.maxX) - x0 + 1;
        int depth = last(bounds.maxZ) - z0 + 1;
        // 稀疏、细长或巨型碰撞盒继续逐个检查，限制索引附加内存。
        if (width <= 0 || depth <= 0 || (long) width * depth > Math.min(4096, shapes.size())) return null;
        int[] counts = new int[width * depth];
        int entries = 0;
        for (var box : shapes) {
            if (box.minX >= box.maxX || box.minZ >= box.maxZ) return null;
            for (int z = first(box.minZ); z <= last(box.maxZ); z++) {
                for (int x = first(box.minX); x <= last(box.maxX); x++) {
                    if (++entries > 4L * shapes.size()) return null;
                    counts[(z - z0) * width + x - x0]++;
                }
            }
        }
        var index = new PieceShapeIndex(x0, z0, width, depth);
        for (int i = 0; i < counts.length; i++) {
            if (counts[i] > 0) index.cells[i] = new AABB[counts[i]];
        }
        for (var box : shapes) {
            for (int z = first(box.minZ); z <= last(box.maxZ); z++) {
                for (int x = first(box.minX); x <= last(box.maxX); x++) {
                    int cell = (z - z0) * width + x - x0;
                    index.cells[cell][--counts[cell]] = box;
                }
            }
        }
        return index;
    }

    boolean intersects(AABB road) {
        int right = Math.min(last(road.maxX), x0 + width - 1);
        int back = Math.min(last(road.maxZ), z0 + depth - 1);
        for (int z = Math.max(first(road.minZ), z0); z <= back; z++) {
            for (int x = Math.max(first(road.minX), x0); x <= right; x++) {
                var bucket = cells[(z - z0) * width + x - x0];
                if (bucket == null) continue;
                for (var box : bucket) if (box.intersects(road)) return true;
            }
        }
        return false;
    }
}
