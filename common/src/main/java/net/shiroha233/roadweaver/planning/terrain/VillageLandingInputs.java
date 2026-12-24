/* 文件职责：记录并复核村界准确高程与干湿证据，支持跨批整稿复用。 */
package net.shiroha233.roadweaver.planning.terrain;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.solverbridge.InitialBandSolveReuse.VillageColumn;
import net.shiroha233.roadweaver.solverbridge.InitialBandSolveReuse.VillageInputs;
import net.shiroha233.roadweaver.util.TaskFailures;

/** 每批只确认实际用过的村界列，整稿保存不可变证据，本轮比较和搜索共用准确结果。 */
final class VillageLandingInputs implements VillageInputs {
    private final Function<BlockPos, CoarseVillageLanding.Column> source;
    private final Map<BlockPos, CoarseVillageLanding.Column> columns = new LinkedHashMap<>();
    // 任一早先比较出现缺列，本批后续命中也不能反向证明那次比较完整。
    private boolean allQueriesKnown = true;

    VillageLandingInputs(Function<BlockPos, CoarseVillageLanding.Column> source) {
        this.source = source;
    }

    CoarseVillageLanding.Column sample(BlockPos point) {
        TaskFailures.throwIfInterrupted();
        var key = new BlockPos(point.getX(), 0, point.getZ());
        var column = columns.get(key);
        if (column != null) return column;
        column = source.apply(key);
        if (column == null) allQueriesKnown = false;
        else columns.put(key, column);
        return column;
    }

    @Override public Map<BlockPos, VillageColumn> capture() {
        if (!allQueriesKnown) return null;
        var saved = new LinkedHashMap<BlockPos, VillageColumn>();
        columns.forEach((point, column) -> saved.put(point, new VillageColumn(column.height(), column.dry())));
        return Map.copyOf(saved);
    }

    @Override public boolean unchanged(Map<BlockPos, VillageColumn> saved) {
        for (var entry : saved.entrySet()) {
            var current = sample(entry.getKey());
            var previous = entry.getValue();
            if (current == null || current.height() != previous.height() || current.dry() != previous.dry())
                return false;
        }
        return true;
    }
}
