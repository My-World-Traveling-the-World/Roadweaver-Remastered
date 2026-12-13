/* 文件职责：按实际铺面列及定稿标高检查改接后能否走回原路两端。 */
package net.shiroha233.roadweaver.pathlogic.junction;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.core.model.CoordKeys;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;

/** 只索引本次改接涉及的道路。各层按完整高度存储，避免高世界中同列跨层相连。 */
public final class RoadPavementConnectivity {
    private final Long2ObjectOpenHashMap<Layer> columns = new Long2ObjectOpenHashMap<>();

    /** 端点裁到村界后，以独立原路的实际首尾为准，允许绕行主路。 */
    public static boolean retainsAccess(RoadData original, RoadData branch, RoadData donor) {
        if (original == null || original.hasProtectedGap()) return true;
        if (branch.hasProtectedGap()) return false;
        var pavement = new RoadPavementConnectivity();
        pavement.add(branch);
        if (donor != null) pavement.add(donor);
        if (pavement.connectsEndsOf(original)) return true;
        // 旧档允许间隔两格的稀疏站。原稿本身也缺铺面证据时，沿用原有接缝校验。
        var before = new RoadPavementConnectivity();
        before.add(original);
        if (donor != null) before.add(donor);
        return !before.connectsEndsOf(original);
    }

    public void add(RoadData road) {
        var masks = ConstructionSpanMasks.of(road, 0);
        if (masks.unmatchedCount() != 0) return;
        for (int i = 0; i < road.roadSegmentList().size(); i++) {
            // 借道站自己不落块，必须由真正施工的主路提供这部分铺面。
            if (masks.protectedGapAt(i) || masks.networkReuseAt(i)) continue;
            int height = height(road, i);
            for (var point : road.roadSegmentList().get(i).positions()) {
                addColumn(point.getX(), point.getZ(), height);
            }
        }
    }

    /** 规划端点的零标高表示未锁层。已定稿站即使恰好在零层也按真实层高核对。 */
    public boolean connects(BlockPos from, BlockPos to) {
        return connects(from, to, true);
    }

    public boolean connectsEndsOf(RoadData original) {
        int last = original.roadSegmentList().size() - 1;
        if (last < 1) return false;
        var firstStation = original.roadSegmentList().getFirst().middlePos().atY(height(original, 0));
        var lastStation = original.roadSegmentList().getLast().middlePos().atY(height(original, last));
        return connects(firstStation, lastStation, false);
    }

    private boolean connects(BlockPos from, BlockPos to, boolean planning) {
        var destination = columns.get(CoordKeys.blockXz(to));
        if (destination == null) return false;
        for (var a = columns.get(CoordKeys.blockXz(from)); a != null; a = a.next) {
            if (!(planning && from.getY() == 0) && !a.accessible(from.getY())) continue;
            for (var b = destination; b != null; b = b.next) {
                if ((planning && to.getY() == 0 || b.accessible(to.getY())) && a.root() == b.root()) return true;
            }
        }
        return false;
    }

    private static int height(RoadData road, int index) {
        return index < road.targetY().size() ? road.targetY().get(index)
                : road.roadSegmentList().get(index).middlePos().getY();
    }

    private void addColumn(int x, int z, int height) {
        long key = CoordKeys.blockXz(x, z);
        var previous = columns.get(key);
        for (var layer = previous; layer != null; layer = layer.next) {
            if (layer.height == height) return;
        }
        var added = new Layer(height, previous);
        // 只连可以迈步的相邻铺面，接入搜索半径和道路所有者都不能填补中间的空列。
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                var neighbor = columns.get(CoordKeys.blockXz(x + dx, z + dz));
                for (var layer = neighbor; layer != null; layer = layer.next) {
                    if (layer.accessible(height)) added.join(layer);
                }
            }
        }
        columns.put(key, added);
    }

    private static final class Layer {
        private final int height;
        private final Layer next;
        private Layer parent = this;
        private int size = 1;

        Layer(int height, Layer next) {
            this.height = height;
            this.next = next;
        }

        boolean accessible(int y) {
            return Math.abs((long) height - y) <= RoadConstants.MAX_HEIGHT_STEP;
        }

        Layer root() {
            var current = this;
            while (current.parent != current) {
                current.parent = current.parent.parent;
                current = current.parent;
            }
            return current;
        }

        void join(Layer other) {
            var a = root();
            var b = other.root();
            if (a == b) return;
            if (a.size < b.size) {
                a.parent = b;
                b.size += a.size;
            } else {
                b.parent = a;
                a.size += b.size;
            }
        }
    }
}
