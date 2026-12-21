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
    private final Long2ObjectOpenHashMap<Layer[]> chunks = new Long2ObjectOpenHashMap<>();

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
            var positions = road.roadSegmentList().get(i).positions();
            for (int j = 0; j < positions.size(); j++) {
                var point = positions.get(j);
                addColumn(point.getX(), point.getZ(), height);
            }
        }
    }

    /** 规划端点的零标高表示未锁层。已定稿站即使恰好在零层也按真实层高核对。 */
    public boolean connects(BlockPos from, BlockPos to) {
        return connects(from, to, true);
    }

    /** 已知端点层时按实际高程检查，零层也不能当作未锁定。 */
    public boolean connectsAtHeight(BlockPos from, BlockPos to) {
        return connects(from, to, false);
    }

    public boolean connectsEndsOf(RoadData original) {
        int last = original.roadSegmentList().size() - 1;
        if (last < 1) return false;
        var firstStation = original.roadSegmentList().getFirst().middlePos().atY(height(original, 0));
        var lastStation = original.roadSegmentList().getLast().middlePos().atY(height(original, last));
        return connects(firstStation, lastStation, false);
    }

    private boolean connects(BlockPos from, BlockPos to, boolean planning) {
        var destination = column(to.getX(), to.getZ());
        if (destination == null) return false;
        for (var a = column(from.getX(), from.getZ()); a != null; a = a.next) {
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

    private Layer column(int x, int z) {
        var chunk = chunks.get(CoordKeys.blockXz(x >> 4, z >> 4));
        return chunk == null ? null : chunk[(z & 15) * 16 + (x & 15)];
    }

    private void addColumn(int x, int z, int height) {
        var chunk = chunks.computeIfAbsent(CoordKeys.blockXz(x >> 4, z >> 4), ignored -> new Layer[256]);
        int localX = x & 15, localZ = z & 15;
        int index = localZ * 16 + localX;
        var previous = chunk[index];
        for (var layer = previous; layer != null; layer = layer.next) {
            if (layer.height == height) return;
        }
        Layer joined = null;
        // 同区块的八邻域直接读列，只有跨过区块边界才另查索引。
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                int nx = localX + dx, nz = localZ + dz;
                var neighbor = nx >= 0 && nx < 16 && nz >= 0 && nz < 16
                        ? chunk[nz * 16 + nx] : column(x + dx, z + dz);
                for (var layer = neighbor; layer != null; layer = layer.next) {
                    if (layer == joined || !layer.accessible(height)) continue;
                    if (joined == null) joined = layer;
                    else joined.join(layer);
                }
            }
        }
        // 已相接的同高单层列可共享节点。上下叠层的链表只属于本列。
        if (previous == null && joined != null && joined.height == height && joined.next == null) {
            chunk[index] = joined;
        } else {
            var added = new Layer(height, previous);
            if (joined != null) added.join(joined);
            chunk[index] = added;
        }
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
