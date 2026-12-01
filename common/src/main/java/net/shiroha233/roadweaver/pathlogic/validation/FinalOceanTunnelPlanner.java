/* 文件职责：在几何定稿后比较长海桥和可施工的海底隧道。 */
package net.shiroha233.roadweaver.pathlogic.validation;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BiomeTags;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathfinding.PathSpanExtractor;
import net.shiroha233.roadweaver.pathfinding.UnderseaTunnelPlanner;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileFeasibility;
import net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder;
import net.shiroha233.roadweaver.pathlogic.tunnel.TunnelStationRoles;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.function.Predicate;

/** 用实际洞身截面校验海床覆土，只有能接坡且安全的方案才参与定稿。 */
public final class FinalOceanTunnelPlanner {
    private FinalOceanTunnelPlanner() {}

    static RoadData prefer(ServerLevel level, RoadData road, TerrainSamplingCache cache,
            StreamsReflowingCompat.SamplingSession streams, Predicate<RoadData> structureSafe) {
        if (level == null || ConfigService.get().terrainProfile().oceanUnderseaChance() <= 0
                || road.spans().stream().noneMatch(span -> span.type() == SpanType.BRIDGE)) return road;
        var appearance = ConfigService.get().roadAppearance();
        int perTwo = appearance.slopeLimitEnabled() ? appearance.maxSlopeStepPerTwoSegments() : -1;
        var probe = FinalRoadWaterValidator.probe(level, cache, streams);
        var ground = TunnelStationRoles.originalGround(level);
        return choose(road, probe, pos -> cache.getBiome(level, pos.getX(), pos.getZ()).is(BiomeTags.IS_OCEAN),
                ground, level.getMinBuildHeight() + 1, perTwo,
                candidate -> RoadDataValidator.isValidFinalRoad(candidate)
                        && FinalRoadWaterValidator.validate(level, candidate, cache, streams).safe()
                        && structureSafe.test(candidate));
    }

    public static RoadData choose(RoadData road, CulvertPlanner.Probe probe, Predicate<BlockPos> ocean,
            TunnelStationRoles.Ground ground, int minimumY, int perTwo, Predicate<RoadData> valid) {
        var segments = road.roadSegmentList();
        var centers = segments.stream().map(segment -> segment.middlePos()).toList();
        var columns = new HashMap<Long, CulvertPlanner.Water>();
        CulvertPlanner.Probe water = (x, z) -> columns.computeIfAbsent(BlockPos.asLong(x, 0, z),
                key -> probe.at(x, z));
        RoadData selected = road;
        for (var bridge : road.spans()) {
            if (bridge.type() != SpanType.BRIDGE) continue;
            int start = PlannedSectionBuilder.indexOf(centers, bridge.start());
            int end = PlannedSectionBuilder.indexOf(centers, bridge.end());
            int first = Math.min(start, end), last = Math.max(start, end);
            if (first < 1 || last >= centers.size() - 1
                    || PathSpanExtractor.crossingWidthBlocks(centers, first, last) < PathSpanExtractor.UNDERSEA_TUNNEL_MIN_LENGTH_BLOCKS
                    || !UnderseaTunnelPlanner.chooseUnderseaTunnel(bridge, centers)) continue;
            int oceanStations = 0, maxDepth = 0;
            for (int i = first; i <= last; i++) {
                var center = centers.get(i);
                var sample = water.at(center.getX(), center.getZ());
                if (sample.water() && ocean.test(center)) {
                    oceanStations++;
                    maxDepth = Math.max(maxDepth, sample.surfaceY() - sample.bedY() + 1);
                }
            }
            if (oceanStations < Math.ceilDiv((last - first + 1) * 3, 4)
                    || maxDepth < PathSpanExtractor.UNDERSEA_TUNNEL_MIN_DEPTH_BLOCKS) continue;
            var candidate = plan(selected, bridge, centers, water, ground, minimumY, perTwo, first, last);
            if (candidate != null && valid.test(candidate)) selected = candidate;
        }
        return selected;
    }

    private static RoadData plan(RoadData road, RoadSpan bridge, List<BlockPos> centers, CulvertPlanner.Probe water,
            TunnelStationRoles.Ground ground, int minimumY, int perTwo, int first, int last) {
        int start = UnderseaTunnelPlanner.extendIndexByDistance(centers, first, -1, PathSpanExtractor.UNDERSEA_APPROACH_TUNNEL_BLOCKS);
        int end = UnderseaTunnelPlanner.extendIndexByDistance(centers, last, 1, PathSpanExtractor.UNDERSEA_APPROACH_TUNNEL_BLOCKS);
        // 保留路口、其他跨越和保护缺口已有的高程及施工类别。
        for (var span : road.spans()) {
            if (span.equals(bridge)) continue;
            int a = PlannedSectionBuilder.indexOf(centers, span.start());
            int b = PlannedSectionBuilder.indexOf(centers, span.end());
            if (Math.min(a, b) <= end && Math.max(a, b) >= start) return null;
        }
        var profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        int[] preferred = java.util.Arrays.copyOfRange(profile, start, end + 1);
        int[] lower = new int[preferred.length], upper = preferred.clone();
        for (int i = start; i <= end; i++) {
            int slot = i - start;
            var section = PlannedSectionBuilder.plannedSection(road.roadSegmentList().get(i), i, centers, profile, start);
            if (section == null) return null;
            // 两端各锁两站，保证窗口与保留路段之间的隔站坡限仍成立。
            boolean pinned = slot < 2 || end - i < 2;
            lower[slot] = pinned ? preferred[slot] : minimumY;
            for (var pos : section.shell()) {
                var column = water.at(pos.getX(), pos.getZ());
                if (!column.available() || pinned && column.water()) return null;
                if (column.water()) upper[slot] = Math.min(upper[slot], UnderseaTunnelPlanner.underseaRoadY(column.bedY()));
            }
        }
        var fixed = ProfileFeasibility.project(preferred, lower, upper, 1, perTwo);
        if (fixed.isEmpty()) return null;
        System.arraycopy(fixed.get(), 0, profile, start, preferred.length);
        for (int i = start + 1; i < end; i++) {
            var section = PlannedSectionBuilder.plannedSection(road.roadSegmentList().get(i), i, centers, profile, start);
            if (section == null) return null;
            boolean portal = TunnelStationRoles.isPortal(section, ground);
            for (var pos : section.shell()) {
                var column = water.at(pos.getX(), pos.getZ());
                // 斜向截面会插值。美化、换洞口或剖面修复后也不能让一侧露进海水。
                if (column.water() && (portal || pos.getY() > UnderseaTunnelPlanner.underseaRoadY(column.bedY()))) return null;
            }
        }
        var spans = new ArrayList<>(road.spans());
        spans.set(spans.indexOf(bridge), new RoadSpan(centers.get(start), centers.get(end), SpanType.TUNNEL));
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                road.roadSegmentList(), spans, java.util.Arrays.stream(profile).boxed().toList(),
                road.ownerA2dKey(), road.ownerB2dKey());
    }
}
