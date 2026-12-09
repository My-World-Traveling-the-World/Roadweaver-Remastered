/* 文件职责：持有运行期补桥范围，按道路身份合并跨区块探测结果并响应世界清理。 */
package net.shiroha233.roadweaver.pathlogic.grade;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.WorldGenLevel;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeRangeCalculator;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import static net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety.hasWatercourseAcrossRoad;
import static net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety.isShallowCulvertCrossing;
import static net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety.waterSurfaceY;

/** 独占跨区块补桥范围。已定桥隧、借道和保护缺口不进入普通水段扩桥，停服释放全部登记。 */
public final class RuntimeBridgeRegistry {
    private RuntimeBridgeRegistry() {}
    private static final int RUNTIME_BRIDGE_CHUNK_RADIUS = 5;
    private static final ConcurrentHashMap<RuntimeBridgeKey, List<RuntimeRange>> RUNTIME_BRIDGES = new ConcurrentHashMap<>();
    public static BridgeRangeCalculator.RangeResult promoteRuntimeBridges(WorldGenLevel world,
            ChunkPos processingChunk, RoadData road, List<BlockPos> centers,
            BridgeRangeCalculator.RangeResult original) {
        if (world == null || processingChunk == null || road == null
                || centers == null || centers.isEmpty() || original == null) {
            return original;
        }
        // Streams完整河流计划已在装饰前参与跨度落盘，避免按首个生成区块重新扩桥造成端点和模板坐标漂移。

        if (StreamsReflowingCompat.isAvailable()) return original;
        boolean[] bridge = copyMask(original.isBridge(), centers.size());
        boolean[] skip = copyMask(original.skipSegments(), centers.size());
        List<int[]> ranges = copyRanges(original.mergedRanges());
        var planned = ConstructionSpanMasks.of(road, 0);
        RuntimeBridgeKey key = runtimeBridgeKey(world, road, centers);
        List<RuntimeRange> detectedNow = new ArrayList<>();
        for (int i = 0; i < centers.size(); ) {
            // 规划桥段保持固定，防止模板选择与桥长随区块生成顺序变化。

            if (original.isBridge()[i] || planned.directCrossingAt(i)
                    || planned.tunnelAt(i) || planned.networkReuseAt(i) || planned.protectedGapAt(i)) {
                i++;
                continue;
            }
            if (!inWindow(processingChunk, centers.get(i)) || !hasWatercourseAcrossRoad(world, centers, i)) {
                i++;
                continue;
            }
            int start = i;
            while (i + 1 < centers.size() && inWindow(processingChunk, centers.get(i + 1))
                    && !planned.directCrossingAt(i + 1) && !original.isBridge()[i + 1]
                    && !planned.tunnelAt(i + 1) && !planned.networkReuseAt(i + 1) && !planned.protectedGapAt(i + 1)
                    && hasWatercourseAcrossRoad(world, centers, i + 1)) i++;
            int end = i;
            if (isShallowCulvertCrossing(world, centers, start, end)) {
                // 窄浅溪流从短抬高路面下通过，保留原河床。

                i++;
                continue;
            }
            int waterY = waterSurfaceY(world, centers.get((start + end) / 2));
            RuntimeRange stable = expandRuntimeBridgeRange(centers, start, end, waterY);
            // 没有 Streams 时仅允许把漏判的水段补成桥。落脚点扩张不能覆盖已有短跨。
            int lo = stable.start(), hi = stable.end();
            for (int index = lo; index < start; index++) if (planned.directCrossingAt(index) || planned.tunnelAt(index)
                    || planned.networkReuseAt(index) || planned.protectedGapAt(index)) lo = index + 1;
            for (int index = end + 1; index <= hi; index++) if (planned.directCrossingAt(index) || planned.tunnelAt(index)
                    || planned.networkReuseAt(index) || planned.protectedGapAt(index)) { hi = index - 1; break; }
            detectedNow.add(new RuntimeRange(lo, hi));
            i++;
        }
        List<RuntimeRange> stableRanges = RUNTIME_BRIDGES.compute(key, (ignored, existing) -> {
            List<RuntimeRange> combined = new ArrayList<>(existing == null ? List.of() : existing);
            combined.addAll(detectedNow);
            List<RuntimeRange> merged = mergeRuntimeRanges(combined);
            return merged.isEmpty() ? null : merged;
        });
        // 原版中没有新增跨度时仍用同一份定稿，桥站才能按实际落列分派给相邻区块。
        if (stableRanges == null) return original;
        for (RuntimeRange range : stableRanges) ranges = mergeRange(ranges, range.start(), range.end());
        for (int[] range : ranges) {
            for (int i = Math.max(0, range[0]); i <= Math.min(centers.size() - 1, range[1]); i++) {
                bridge[i] = true;
                skip[i] = false;
            }
        }
        return new BridgeRangeCalculator.RangeResult(bridge, ranges, skip);
    }

    static int[] expandRuntimeBridgeRangeForTest(List<BlockPos> centers, int start, int end, int waterY) {
        RuntimeRange range = expandRuntimeBridgeRange(centers, start, end, waterY);
        return new int[]{range.start(), range.end()};
    }

    private static RuntimeRange expandRuntimeBridgeRange(List<BlockPos> centers, int start, int end, int waterY) {
        int safeStart = Math.max(0, Math.min(start, centers.size() - 1));
        int safeEnd = Math.max(safeStart, Math.min(end, centers.size() - 1));
        int[] terrain = centers.stream().mapToInt(BlockPos::getY).toArray();
        int minimumBankY = waterY < Integer.MIN_VALUE / 2 ? Integer.MIN_VALUE : waterY + 1;
        int[] stable = net.shiroha233.roadweaver.pathlogic.bridge.BridgeDeckProfile
                .findStableBankRange(terrain, safeStart, safeEnd, minimumBankY);
        return new RuntimeRange(stable[0], stable[1]);
    }

    private static List<RuntimeRange> mergeRuntimeRanges(List<RuntimeRange> source) {
        if (source == null || source.isEmpty()) return List.of();
        List<RuntimeRange> sorted = new ArrayList<>(source);
        sorted.sort(Comparator.comparingInt(RuntimeRange::start));
        List<RuntimeRange> merged = new ArrayList<>();
        for (RuntimeRange range : sorted) {
            if (merged.isEmpty() || range.start() > merged.getLast().end() + 1) merged.add(range);
            else {
                RuntimeRange previous = merged.removeLast();
                merged.add(new RuntimeRange(previous.start(), Math.max(previous.end(), range.end())));
            }
        }
        return List.copyOf(merged);
    }

    private static RuntimeBridgeKey runtimeBridgeKey(WorldGenLevel world, RoadData road, List<BlockPos> centers) {
        long first = road.hasOwnerPair() ? road.ownerA2dKey() : centers.getFirst().asLong();
        long second = road.hasOwnerPair() ? road.ownerB2dKey() : centers.getLast().asLong();
        if (first > second) { long swap = first; first = second; second = swap; }
        return new RuntimeBridgeKey(world.getLevel().dimension().location().toString(), first, second,
                centers.getFirst().asLong(), centers.getLast().asLong(), centers.size());
    }

    public static void clearRuntimeBridges() {
        RUNTIME_BRIDGES.clear();
    }

    private static boolean inWindow(ChunkPos current, BlockPos pos) {
        return pos != null && Math.abs((pos.getX() >> 4) - current.x) <= RUNTIME_BRIDGE_CHUNK_RADIUS
                && Math.abs((pos.getZ() >> 4) - current.z) <= RUNTIME_BRIDGE_CHUNK_RADIUS;
    }

    private static boolean[] copyMask(boolean[] source, int size) {
        boolean[] result = new boolean[size];
        if (source != null) System.arraycopy(source, 0, result, 0, Math.min(source.length, size));
        return result;
    }

    private static List<int[]> copyRanges(List<int[]> source) {
        List<int[]> result = new ArrayList<>();
        if (source != null) for (int[] range : source) if (range != null && range.length >= 2) result.add(new int[]{range[0], range[1]});
        return result;
    }

    private static List<int[]> mergeRange(List<int[]> ranges, int start, int end) {
        List<int[]> all = copyRanges(ranges);
        all.add(new int[]{start, end});
        all.sort(Comparator.comparingInt(range -> range[0]));
        List<int[]> result = new ArrayList<>();
        for (int[] range : all) {
            if (result.isEmpty() || range[0] > result.getLast()[1] + 1) result.add(range);
            else result.getLast()[1] = Math.max(result.getLast()[1], range[1]);
        }
        return result;
    }

    private record RuntimeBridgeKey(String dimension, long first, long second,
                                    long routeStart, long routeEnd, int routeSize) { }

    private record RuntimeRange(int start, int end) { }
}
