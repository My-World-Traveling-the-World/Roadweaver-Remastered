/* 文件职责：在几何定稿后比较长海桥和可施工的海底隧道。 */
package net.shiroha233.roadweaver.pathlogic.validation;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BiomeTags;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.constants.GradeCap;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathfinding.PathSpanExtractor;
import net.shiroha233.roadweaver.pathfinding.UnderseaTunnelPlanner;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileFeasibility;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileGradeWindow;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileSlopeLimits;
import net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder;
import net.shiroha233.roadweaver.pathlogic.tunnel.TunnelShellGeometry;
import net.shiroha233.roadweaver.pathlogic.tunnel.TunnelStationRoles;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

/** 用实际洞身截面校验海床覆土，只有能接坡且安全的方案才参与定稿。 */
public final class FinalOceanTunnelPlanner {
    private final List<BlockPos> centers;
    private final CulvertPlanner.Probe water;
    private final TunnelStationRoles.Ground ground;
    private final int minimumY;
    private final int perTwo;
    private final int clearHeight;
    private final double chance;

    /** 同一路线只变更跨度与剖面，所有候选共用原中心线、逐列水样与选洞参数。 */
    private FinalOceanTunnelPlanner(RoadData road, CulvertPlanner.Probe probe, TunnelStationRoles.Ground ground,
                                    int minimumY, int perTwo, int clearHeight, double chance) {
        centers = road.roadSegmentList().stream().map(segment -> segment.middlePos()).toList();
        var columns = new HashMap<Long, CulvertPlanner.Water>();
        water = (x, z) -> columns.computeIfAbsent(BlockPos.asLong(x, 0, z), key -> probe.at(x, z));
        this.ground = ground;
        this.minimumY = minimumY;
        this.perTwo = perTwo;
        this.clearHeight = Math.max(1, clearHeight);
        this.chance = chance;
    }

    static RoadData prefer(ServerLevel level, RoadData road, TerrainSamplingCache cache,
            StreamsReflowingCompat.SamplingSession streams, Predicate<RoadData> structureSafe) {
        if (level == null) return road;
        var config = ConfigService.routeSettings();
        double chance = UnderseaTunnelPlanner.conversionChance();
        if (chance <= 0
                || road.spans().stream().noneMatch(span -> span.type() == SpanType.BRIDGE)) return road;
        var appearance = config.roadAppearance();
        int perTwo = appearance.slopeLimitEnabled() ? appearance.maxSlopeStepPerTwoSegments() : -1;
        int clearHeight = config.tunnelClearHeight();
        var probe = FinalRoadWaterValidator.probe(level, cache, streams);
        var ground = TunnelStationRoles.originalGround(level);
        var planner = new FinalOceanTunnelPlanner(road, probe, ground, level.getMinBuildHeight() + 1,
                perTwo, clearHeight, chance);
        return planner.choose(road, pos -> cache.getBiome(level, pos.getX(), pos.getZ()).is(BiomeTags.IS_OCEAN),
                candidate -> RoadDataValidator.isValidFinalRoad(candidate)
                        && FinalRoadWaterValidator.validate(level, candidate, cache, streams).safe()
                        && structureSafe.test(candidate));
    }

    public static RoadData choose(RoadData road, CulvertPlanner.Probe probe, Predicate<BlockPos> ocean,
            TunnelStationRoles.Ground ground, int minimumY, int perTwo, Predicate<RoadData> valid) {
        var config = ConfigService.routeSettings();
        double chance = UnderseaTunnelPlanner.conversionChance();
        if (chance <= 0) return road;
        return new FinalOceanTunnelPlanner(road, probe, ground, minimumY, perTwo,
                config.tunnelClearHeight(), chance)
                .choose(road, ocean, valid);
    }

    private RoadData choose(RoadData road, Predicate<BlockPos> ocean, Predicate<RoadData> valid) {
        RoadData selected = road;
        for (var bridge : road.spans()) {
            if (bridge.type() != SpanType.BRIDGE) continue;
            int start = PlannedSectionBuilder.indexOf(centers, bridge.start());
            int end = PlannedSectionBuilder.indexOf(centers, bridge.end());
            int first = Math.min(start, end), last = Math.max(start, end);
            if (first < 1 || last >= centers.size() - 1
                    || PathSpanExtractor.crossingWidthBlocks(centers, first, last) < PathSpanExtractor.UNDERSEA_TUNNEL_MIN_LENGTH_BLOCKS
                    || !UnderseaTunnelPlanner.chooseUnderseaTunnel(bridge, centers, chance)) continue;
            int oceanStations = 0, maxDepth = 0;
            for (int i = first; i <= last; i++) {
                var center = centers.get(i);
                var sample = water.at(center.getX(), center.getZ());
                if (sample.water() && ocean.test(center)) {
                    oceanStations++;
                    maxDepth = Math.max(maxDepth, sample.depth());
                }
            }
            if (oceanStations < Math.ceilDiv((last - first + 1) * 3, 4)
                    || maxDepth < PathSpanExtractor.UNDERSEA_TUNNEL_MIN_DEPTH_BLOCKS) continue;
            // 后一座桥以已通过终验的剖面和跨度为基础，拒绝时保留前面已经接纳的隧道。
            var candidate = plan(selected, bridge, first, last);
            if (candidate != null && valid.test(candidate)) selected = candidate;
        }
        return selected;
    }

    private RoadData plan(RoadData road, RoadSpan bridge, int first, int last) {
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
        int[] preferred = Arrays.copyOfRange(profile, start, end + 1);
        int[] lower = new int[preferred.length], upper = preferred.clone();
        for (int i = start; i <= end; i++) {
            int slot = i - start;
            var shell = TunnelShellGeometry.projectedShell(road.roadSegmentList().get(i), i, centers);
            if (shell.isEmpty()) return null;
            // 两端各锁两站，保证窗口与保留路段之间的隔站坡限仍成立。
            boolean pinned = slot < 2 || end - i < 2;
            lower[slot] = pinned ? preferred[slot] : minimumY;
            for (var support : shell) {
                var pos = support.position();
                var column = water.at(pos.getX(), pos.getZ());
                if (!column.available() || pinned && column.water()) return null;
                if (!column.water()) continue;
                int limit = UnderseaTunnelPlanner.underseaRoadY(column.bedY(), clearHeight);
                for (int station = support.firstStation(); station <= support.lastStation(); station++) {
                    if (station >= start && station <= end) {
                        upper[station - start] = Math.min(upper[station - start], limit);
                    }
                }
            }
        }
        var fixed = project(start, preferred, lower, upper);
        if (fixed.isEmpty()) return null;
        System.arraycopy(fixed.get(), 0, profile, start, preferred.length);
        for (int i = start + 1; i < end; i++) {
            var section = PlannedSectionBuilder.plannedSection(road.roadSegmentList().get(i), i, centers, profile, start);
            if (section == null) return null;
            boolean portal = TunnelStationRoles.isPortal(section, ground, clearHeight + 1);
            for (var pos : section.shell()) {
                var column = water.at(pos.getX(), pos.getZ());
                // 斜向截面会插值。美化、换洞口或剖面修复后也不能让一侧露进海水。
                if (column.water() && (portal || pos.getY() > UnderseaTunnelPlanner.underseaRoadY(column.bedY(), clearHeight))) return null;
            }
        }
        var spans = new ArrayList<>(road.spans());
        spans.set(spans.indexOf(bridge), new RoadSpan(centers.get(start), centers.get(end), SpanType.TUNNEL));
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                road.roadSegmentList(), spans, Arrays.stream(profile).boxed().toList(),
                road.ownerA2dKey(), road.ownerB2dKey());
    }

    /** 海桥转洞后优先沿实际里程缓降。深海引道不足时沿用原隔站接坡能力。 */
    private Optional<int[]> project(int start, int[] preferred, int[] lower, int[] upper) {
        if (perTwo >= 0) {
            var stations = centers.subList(start, start + preferred.length);
            var window = ProfileGradeWindow.from(stations, null, null, GradeCap.current());
            var limits = new ProfileSlopeLimits(preferred.length, 1, perTwo, null, window);
            var gentle = limits.project(preferred, lower, upper);
            if (gentle.isPresent()) return gentle;
        }
        return ProfileFeasibility.project(preferred, lower, upper, 1, perTwo);
    }
}
