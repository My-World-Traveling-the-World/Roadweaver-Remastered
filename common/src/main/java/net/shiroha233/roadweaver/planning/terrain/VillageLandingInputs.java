/* 文件职责：记录并复核村界和接坡的准确列，支持跨批整稿与候选复用。 */
package net.shiroha233.roadweaver.planning.terrain;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.solverbridge.InitialBandSolveReuse.VillageColumn;
import net.shiroha233.roadweaver.solverbridge.InitialBandSolveReuse.VillageInputs;
import net.shiroha233.roadweaver.util.TaskFailures;

/** 每批只确认实际用过的村界与接坡列，本轮比较和搜索共用准确结果。 */
final class VillageLandingInputs implements VillageInputs {
    private static final ThreadLocal<VillageLandingInputs> ACTIVE = new ThreadLocal<>();
    private final Function<BlockPos, CoarseVillageLanding.Column> source;
    private final Map<BlockPos, CoarseVillageLanding.Column> columns = new LinkedHashMap<>();
    // 任一早先比较出现缺列，本批后续命中也不能反向证明那次比较完整。
    private boolean allQueriesKnown = true;

    VillageLandingInputs(Function<BlockPos, CoarseVillageLanding.Column> source) {
        this.source = source;
    }

    CoarseVillageLanding.Column sample(BlockPos point) {
        return sample(point, source);
    }

    /** 接坡内外圈与村口枚举消费同一种准确列，统一登记到当前整稿。 */
    static CoarseVillageLanding.Column sampleClimb(BlockPos point,
            Function<BlockPos, CoarseVillageLanding.Column> source) {
        var active = ACTIVE.get();
        return active == null ? source.apply(point) : active.sample(point, source);
    }

    <T> T inScope(Supplier<T> search) {
        var previous = ACTIVE.get();
        ACTIVE.set(this);
        try {
            return search.get();
        } finally {
            if (previous == null) ACTIVE.remove();
            else ACTIVE.set(previous);
        }
    }

    private CoarseVillageLanding.Column sample(BlockPos point,
            Function<BlockPos, CoarseVillageLanding.Column> source) {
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
        return allQueriesKnown ? knownColumns() : null;
    }

    @Override public Map<BlockPos, VillageColumn> knownColumns() {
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
