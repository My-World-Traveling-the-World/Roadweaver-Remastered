/* 文件职责：记录并复核村界和接坡的准确列，支持跨批整稿与候选复用。 */
package net.shiroha233.roadweaver.planning.terrain;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.solverbridge.InitialBandSolveReuse.VillageColumn;
import net.shiroha233.roadweaver.solverbridge.InitialBandSolveReuse.VillageInputs;
import net.shiroha233.roadweaver.util.TaskFailures;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 每批只确认实际用过的村界、接坡与沿岸列，本轮比较和搜索共用准确结果。 */
final class VillageLandingInputs implements VillageInputs {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final ThreadLocal<VillageLandingInputs> ACTIVE = new ThreadLocal<>();
    private final Function<BlockPos, CoarseVillageLanding.Column> source;
    private final Function<List<BlockPos>, Map<BlockPos, CoarseVillageLanding.Column>> batch;
    private final Map<BlockPos, CoarseVillageLanding.Column> columns = new LinkedHashMap<>();
    // 任一早先比较出现缺列，本批后续命中也不能反向证明那次比较完整。
    private boolean allQueriesKnown = true;

    VillageLandingInputs(Function<BlockPos, CoarseVillageLanding.Column> source) {
        this(source, null);
    }

    VillageLandingInputs(Function<BlockPos, CoarseVillageLanding.Column> source,
            Function<List<BlockPos>, Map<BlockPos, CoarseVillageLanding.Column>> batch) {
        this.source = source;
        this.batch = batch;
    }

    CoarseVillageLanding.Column sample(BlockPos point) {
        return sample(point, source);
    }

    boolean canSurvey() { return batch != null; }

    /** 评分只读本轮已知列，缺列时不发起新采样。 */
    static CoarseVillageLanding.Column knownColumn(BlockPos point) {
        var active = ACTIVE.get();
        return active == null || active.columns.isEmpty() ? null : active.columns.get(point.atY(0));
    }

    /** 只在完整道路的村口比较中复核粗水口，局部搜索不会触发额外采样。 */
    static Map<BlockPos, CoarseVillageLanding.Column> sampleBanks(List<BlockPos> points) {
        var active = ACTIVE.get();
        return active == null || active.batch == null ? Map.of() : active.survey(points);
    }

    /** 岸线按区块合批读取。搜索可绕开未知列，整稿复用和最终路幅比较仍需完整证据。 */
    Map<BlockPos, CoarseVillageLanding.Column> survey(List<BlockPos> points) {
        TaskFailures.throwIfInterrupted();
        var missing = points.stream().filter(point -> !columns.containsKey(point)).toList();
        if (!missing.isEmpty()) {
            try {
                columns.putAll(batch.apply(missing));
            } catch (RuntimeException failure) {
                TaskFailures.rethrowIfCancelledOrFatal(failure);
                LOGGER.debug("【沿岸列复核失败，沿用原稿】 columns={}", missing.size(), failure);
                allQueriesKnown = false;
                return Map.of();
            }
        }
        var result = new LinkedHashMap<BlockPos, CoarseVillageLanding.Column>();
        for (var point : points) {
            var column = columns.get(point);
            if (column == null) allQueriesKnown = false;
            else result.put(point, column);
        }
        return result;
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
        columns.forEach((point, column) -> saved.put(point, new VillageColumn(column.height(), column.depth())));
        return Map.copyOf(saved);
    }

    @Override public boolean unchanged(Map<BlockPos, VillageColumn> saved) {
        if (batch != null && saved.size() > 32 && survey(List.copyOf(saved.keySet())).size() != saved.size()) {
            return false;
        }
        for (var entry : saved.entrySet()) {
            var current = sample(entry.getKey());
            var previous = entry.getValue();
            if (current == null || current.height() != previous.height() || current.depth() != previous.depth())
                return false;
        }
        return true;
    }
}
