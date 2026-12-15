/* 文件职责：按平面坐标批量合入扫描结果，保留旧档的结构顺序与手动来源。 */
package net.shiroha233.roadweaver.persistence.files;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.core.model.StructureLocationData;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage.StateData;

import static net.shiroha233.roadweaver.core.model.CoordKeys.blockXz;
import static net.shiroha233.roadweaver.persistence.files.StructureFileStorage.SOURCE_MANUAL;
import static net.shiroha233.roadweaver.persistence.files.StructureFileStorage.SOURCE_PREDICTED;

final class StoredStructureLocations {
    private StoredStructureLocations() {}

    /** 同列以旧表首条判断能否覆盖，实际接纳的最后一次写入决定该列在表尾的位置。 */
    static boolean merge(StateData state, List<StructureInfo> incoming, int source) {
        if (incoming == null || incoming.isEmpty()) return false;
        var infos = state.structureLocations.structureInfos();
        var positions = state.structureLocations.structureLocations();
        var first = new Long2ObjectOpenHashMap<StructureInfo>(infos.size());
        for (var info : infos) {
            if (info != null && info.pos() != null) first.putIfAbsent(blockXz(info.pos()), info);
        }

        var replacements = new Long2ObjectLinkedOpenHashMap<StructureInfo>(incoming.size());
        boolean sourceChanged = false;
        for (var info : incoming) {
            if (info == null || info.pos() == null) continue;
            long key = blockXz(info.pos());
            var previous = replacements.getOrDefault(key, first.get(key));
            boolean known = previous != null && StructureInfo.isKnownId(previous.structureId());
            boolean identified = StructureInfo.isKnownId(info.structureId());
            boolean manual = Integer.valueOf(SOURCE_MANUAL).equals(state.structureSources.get(key));
            // 预测只能补全手动位置缺失的类型。手动标记已识别位置时，保留原类型和顺序。
            boolean keepManual = manual && source == SOURCE_PREDICTED;
            if (keepManual && (known || !identified)) continue;
            if (known && !identified) {
                if (source == SOURCE_MANUAL && !manual) {
                    state.structureSources.put(key, SOURCE_MANUAL);
                    sourceChanged = true;
                }
                continue;
            }
            replacements.putAndMoveToLast(key, info);
            state.structureSources.put(key, keepManual || source == SOURCE_MANUAL ? SOURCE_MANUAL : SOURCE_PREDICTED);
        }
        if (replacements.isEmpty()) return sourceChanged;
        // 两张旧表可能顺序不同，也可能保留重复记录。只删被覆盖的列，其余记录原位保留。
        infos.removeIf(info -> info != null && info.pos() != null && replacements.containsKey(blockXz(info.pos())));
        positions.removeIf(pos -> pos != null && replacements.containsKey(blockXz(pos)));
        for (var info : replacements.values()) {
            infos.add(info);
            positions.add(info.pos());
        }
        return true;
    }

    /** 策略切换保留每个手动位置的首条记录，只有坐标的旧档补为未知类型。 */
    static void retainManual(StateData state) {
        var retained = new StructureLocationData(List.of(), List.of());
        var seen = new LongOpenHashSet();
        for (var info : state.structureLocations.structureInfos()) {
            if (info == null || info.pos() == null) continue;
            long key = blockXz(info.pos());
            if (state.structureSources.getOrDefault(key, SOURCE_PREDICTED) == SOURCE_MANUAL && seen.add(key)) {
                retained.structureInfos().add(info);
                retained.structureLocations().add(info.pos());
            }
        }
        for (var pos : state.structureLocations.structureLocations()) {
            if (pos == null) continue;
            long key = blockXz(pos);
            if (state.structureSources.getOrDefault(key, SOURCE_PREDICTED) == SOURCE_MANUAL && seen.add(key)) {
                retained.structureInfos().add(new StructureInfo(pos, "unknown"));
                retained.structureLocations().add(pos);
            }
        }
        state.structureLocations = retained;
        state.structureSources.keySet().retainAll(seen);
    }

    /** 先清理未知类型，再按已识别列筛坐标，出生点可只有位置记录。 */
    static LongOpenHashSet pruneUnknown(StructureLocationData locations, BlockPos spawn) {
        long spawnKey = spawn == null ? Long.MIN_VALUE : blockXz(spawn);
        var known = new LongOpenHashSet(locations.structureInfos().size());
        var removed = new LongOpenHashSet();
        locations.structureInfos().removeIf(info -> {
            if (info == null || info.pos() == null) return false;
            long key = blockXz(info.pos());
            if (StructureInfo.isKnownId(info.structureId())) {
                known.add(key);
                return false;
            }
            if (key == spawnKey) return false;
            removed.add(key);
            return true;
        });
        locations.structureLocations().removeIf(pos -> {
            if (pos == null) return false;
            long key = blockXz(pos);
            if (key == spawnKey || known.contains(key)) return false;
            removed.add(key);
            return true;
        });
        return removed;
    }
}
