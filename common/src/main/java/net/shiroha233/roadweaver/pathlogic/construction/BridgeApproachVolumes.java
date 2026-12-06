/* 文件职责：让桥模板避开同一路非桥段已定稿的路基和净空。 */
package net.shiroha233.roadweaver.pathlogic.construction;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadHeightInterpolator;

public final class BridgeApproachVolumes {
    private static final Map<BuildFrame.Frames, Volumes> CACHE = new WeakHashMap<>();

    private BridgeApproachVolumes() {}

    private record HeightBand(int bottom, int top) {}

    private record Volumes(List<RoadSegmentPlacement> placements, int[] profile, boolean[] bridges,
                           int roadClear, int tunnelClear, int ramps,
                           Long2ObjectOpenHashMap<List<HeightBand>> columns) implements Predicate<BlockPos> {
        @Override public boolean test(BlockPos pos) {
            var bands = columns.get(BlockPos.asLong(pos.getX(), 0, pos.getZ()));
            if (bands == null) return false;
            for (var band : bands) {
                if (pos.getY() >= band.bottom() && pos.getY() <= band.top()) return true;
            }
            return false;
        }
    }

    public static Predicate<BlockPos> forRoad(RoadData road, boolean[] bridges, int[] profile, ModConfig config,
            BuildFrame.Frames frame) {
        if (road == null || profile == null || profile.length != road.roadSegmentList().size()
                || bridges.length != profile.length) return pos -> false;
        boolean hasBridge = false;
        for (boolean bridge : bridges) {
            if (bridge) { hasBridge = true; break; }
        }
        if (!hasBridge) return pos -> false;
        int roadClear = Math.max(2, config.roadClearHeight());
        int tunnelClear = Math.max(2, config.tunnelClearHeight());
        int ramps = config.bridgeRampSegments();
        Volumes cached;
        synchronized (CACHE) { cached = CACHE.get(frame); }
        if (cached != null && cached.roadClear() == roadClear && cached.tunnelClear() == tunnelClear
                && cached.ramps() == ramps && Arrays.equals(cached.profile(), profile)
                && Arrays.equals(cached.bridges(), bridges)
                && cached.placements().equals(road.roadSegmentList())) return cached;

        var segments = road.roadSegmentList();
        var centers = segments.stream().map(s -> s.middlePos()).toList();
        var masks = ConstructionSpanMasks.of(road, ramps);
        var columns = new Long2ObjectOpenHashMap<List<HeightBand>>();
        for (int i = 0; i < segments.size(); i++) {
            if (bridges[i]) continue;
            var segment = segments.get(i);
            int[] heights = masks.tunnelAt(i)
                    ? RoadHeightInterpolator.batchInterpolate(segment.positions(), i, centers, profile)
                    : RoadConstructionVolumePlanner.ordinaryRoadHeights(centers, profile, masks, segment, i);
            int clear = masks.tunnelAt(i) ? tunnelClear : roadClear;
            for (int j = 0; j < heights.length; j++) {
                var column = segment.positions().get(j);
                long key = BlockPos.asLong(column.getX(), 0, column.getZ());
                // 每个独立高度带分别保留，上下层同列时不能把两层之间的空隙也封成禁区。
                columns.computeIfAbsent(key, (long ignored) -> new ArrayList<>())
                        .add(new HeightBand(heights[j] - 1, heights[j] + clear));
            }
        }
        // 建造帧已有弱缓存，值不反向持有帧；坡面、配置或横断面变化后重新核对。
        var result = new Volumes(segments, profile.clone(), bridges.clone(), roadClear, tunnelClear, ramps, columns);
        synchronized (CACHE) {
            if (CACHE.size() >= 128 && !CACHE.containsKey(frame)) CACHE.clear();
            CACHE.put(frame, result);
        }
        return result;
    }
}
