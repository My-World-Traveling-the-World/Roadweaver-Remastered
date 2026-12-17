/* 文件职责：按实际铺装列索引共享站，统一反复施工时的半砖归属。 */
package net.shiroha233.roadweaver.pathlogic.construction;

import java.util.ArrayList;
import java.util.List;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMaps;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.util.WeakIdentityCache;

final class SharedPavementStations {
    private static final WeakIdentityCache<RoadData, Long2ObjectMap<List<Integer>>> CACHE = new WeakIdentityCache<>(128);

    private SharedPavementStations() {}

    /** 只索引实际路幅，不把靠近中心线但未覆盖该列的另一条路腿算入归属。 */
    static List<Integer> at(RoadData road, BlockPos column) {
        var index = CACHE.get(road);
        if (index == null) {
            var stations = new Long2ObjectOpenHashMap<List<Integer>>();
            var segments = road.roadSegmentList();
            for (int i = 0; i < segments.size(); i++) {
                for (var position : segments.get(i).positions()) {
                    long key = BlockPos.asLong(position.getX(), 0, position.getZ());
                    stations.computeIfAbsent(key, ignored -> new ArrayList<>()).add(i);
                }
            }
            stations.replaceAll((key, value) -> List.copyOf(value));
            index = Long2ObjectMaps.unmodifiable(stations);
            CACHE.put(road, index);
        }
        return index.getOrDefault(BlockPos.asLong(column.getX(), 0, column.getZ()), List.of());
    }
}
