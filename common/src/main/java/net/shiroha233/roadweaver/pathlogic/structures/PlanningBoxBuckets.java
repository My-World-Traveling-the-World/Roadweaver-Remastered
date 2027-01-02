/* 文件职责：依照道路净空半径组织区块内的结构盒，保留首个碰撞的判定顺序。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

/** 公开的 Map 视图及其条目只读，逐列查询直接传入 long，避免为每个候选位置装箱。 */
final class PlanningBoxBuckets extends AbstractMap<Long, List<OwnedStructureBox>> {
    private final Long2ObjectOpenHashMap<List<OwnedStructureBox>> buckets;
    private final Map<Long, List<OwnedStructureBox>> view;

    private PlanningBoxBuckets(Long2ObjectOpenHashMap<List<OwnedStructureBox>> buckets) {
        this.buckets = buckets;
        view = Collections.unmodifiableMap(buckets);
    }

    @Override public int size() { return buckets.size(); }
    @Override public List<OwnedStructureBox> get(Object key) { return view.get(key); }
    @Override public boolean containsKey(Object key) { return view.containsKey(key); }
    @Override public Set<Entry<Long, List<OwnedStructureBox>>> entrySet() { return view.entrySet(); }

    static List<OwnedStructureBox> candidates(Map<Long, List<OwnedStructureBox>> byChunk, long key) {
        // 直接构造的快照也允许传入普通 Map，保持原有公开构造器与桶顺序。
        return byChunk instanceof PlanningBoxBuckets index ? index.buckets.get(key) : byChunk.get(key);
    }

    private static boolean sameBoxOrder(Set<OwnedStructureBox> a, Set<OwnedStructureBox> b) {
        if (a == b) return true;
        if (a.size() != b.size()) return false;
        var previous = b.iterator();
        for (OwnedStructureBox box : a) if (box != previous.next()) return false;
        return true;
    }

    private static int indexedRadius(int roadRadius) {
        // 结构局修会查询十格前方净空，范围内扩宽道路只需改变精查半径。
        return Math.max(10, roadRadius);
    }

    static Map<Long, List<OwnedStructureBox>> indexBoxes(Set<OwnedStructureBox> boxes, int roadRadius,
                                                          PlanningSnapshot reuse) {
        int indexedRadius = indexedRadius(roadRadius);
        // 端点归属不参与建桶。首个碰撞有含义，复用时须保留桶内顺序。
        if (reuse != null && indexedRadius == indexedRadius(reuse.roadRadius())
                && sameBoxOrder(boxes, reuse.boxes())) return reuse.boxesByChunk();
        // 区块坐标的高低位沿斜路高度相关，按完整的 64 位键散列。桶内仍保留首次碰撞顺序。
        var mutable = new Long2ObjectOpenHashMap<List<OwnedStructureBox>>();
        for (OwnedStructureBox owned : boxes) {
            if (owned == null || owned.box() == null) continue;
            BoundingBox box = owned.box();
            for (int cx = (box.minX() - indexedRadius) >> 4;
                 cx <= (box.maxX() + indexedRadius) >> 4; cx++) {
                for (int cz = (box.minZ() - indexedRadius) >> 4;
                     cz <= (box.maxZ() + indexedRadius) >> 4; cz++) {
                    long key = ChunkPos.asLong(cx, cz);
                    var bucket = mutable.get(key);
                    if (bucket == null) {
                        bucket = new ArrayList<>();
                        mutable.put(key, bucket);
                    }
                    bucket.add(owned);
                }
            }
        }
        for (var entry : mutable.long2ObjectEntrySet()) {
            entry.setValue(List.copyOf(entry.getValue()));
        }
        return new PlanningBoxBuckets(mutable);
    }
}
