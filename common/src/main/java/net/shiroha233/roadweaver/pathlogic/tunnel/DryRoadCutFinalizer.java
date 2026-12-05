/* 文件职责：把全段露天且可按普通路施工的自动隧道候选定稿为路堑。 */
package net.shiroha233.roadweaver.pathlogic.tunnel;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadHeightInterpolator;
import net.shiroha233.roadweaver.pathlogic.core.LoadedFluidRoadRepair;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.function.Function;
import java.util.function.ToIntFunction;
import java.util.function.Predicate;

public final class DryRoadCutFinalizer {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final int UNKNOWN_OR_WET = Integer.MIN_VALUE;

    private DryRoadCutFinalizer() {}

    /** 普通路临崖侧填不下时，先比较向山内短移的全宽断面，再交回原有整路终验。 */
    public static RoadData repairSideFill(ServerLevel level, RoadData road, TerrainSamplingCache cache,
            int first, int last, int conflict, int bridgeRamp, Predicate<RoadData> accept) {
        var sampler = cache.getAccurateSampler(level);
        return repairSideFill(road, first, last, conflict, bridgeRamp, columns -> {
            var samples = sampler.samplePositions(columns);
            return column -> {
                var sample = samples.get(AccurateHeightSample.key(column.getX(), column.getZ()));
                return sample == null || sample.worldSurfaceWg() > sample.oceanFloorWg()
                        ? UNKNOWN_OR_WET : sampler.surfaceHeight(sample);
            };
        }, accept);
    }

    static RoadData repairSideFill(RoadData road, int first, int last, int conflict, int bridgeRamp,
            Function<List<BlockPos>, ToIntFunction<BlockPos>> loadDryTerrain, Predicate<RoadData> accept) {
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        if (first < 1 || last >= centers.size() - 1 || conflict < first || conflict > last) return road;
        int start = Math.max(1, first - 4), end = Math.min(centers.size() - 2, last + 4);
        var before = centers.get(first - 1);
        var after = centers.get(last + 1);
        boolean shiftZ = Math.abs(after.getX() - before.getX()) >= Math.abs(after.getZ() - before.getZ());
        long startedAt = System.nanoTime();
        for (int distance = 1; distance <= Math.max(3, road.width() + 2); distance++) {
            for (int side : new int[]{-1, 1}) {
                int offset = side * distance;
                var shifted = LoadedFluidRoadRepair.shift(road, centers, start, end, shiftZ, offset, bridgeRamp);
                if (shifted == null) {
                    LOGGER.info("【靠山切入候选受既有跨度或路幅交叠阻挡】 [ROAD-SHELF] owners={}->{} window={}..{} offset={}",
                            road.ownerA2dKey(), road.ownerB2dKey(), start, end, offset);
                    continue;
                }
                var moved = shifted.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
                var spans = new ArrayList<>(shifted.spans());
                spans.add(new RoadSpan(moved.get(start), moved.get(end), SpanType.TUNNEL));
                var candidate = new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                        shifted.roadSegmentList(), spans, shifted.targetY(), road.ownerA2dKey(), road.ownerB2dKey());
                int[] heights = candidate.targetY().stream().mapToInt(Integer::intValue).toArray();
                var columns = new ArrayList<BlockPos>();
                for (int i = start; i <= end; i++) {
                    var section = PlannedSectionBuilder.plannedSection(candidate.roadSegmentList().get(i),
                            i, moved, heights, start);
                    if (section != null) columns.addAll(section.shell());
                }
                // 仅补这个靠山候选的路幅、侧壁与顶部列，复用已有精采缓存。
                var dryGround = loadDryTerrain.apply(columns);
                candidate = preferHalfOpen(candidate, dryGround, ignored -> null);
                if (candidate.roadSegmentList().get(conflict).openTunnelSide() == 0) {
                    LOGGER.info("【靠山切入尚无连续承托的敞开断面】 [ROAD-SHELF] window={}..{} offset={} columns={}",
                            start, end, offset, columns.size());
                    continue;
                }
                // 端部和未敞开的站也必须能挖填。不能仅靠加隧道标签绕过普通路的侧填预算。
                boolean widthFits = fitsDryRoad(candidate.roadSegmentList(), moved, heights, new Span(start, end), dryGround);
                var geometry = RoadDataValidator.validateFinalRoad(candidate);
                boolean accepted = widthFits && geometry.valid() && accept.test(candidate);
                if (!accepted) {
                    LOGGER.info("【靠山切入未通过全幅或整路复验】 [ROAD-SHELF] window={}..{} offset={} widthFits={} geometry={} routeAccepted={}",
                            start, end, offset, widthFits, geometry.reason(), accepted);
                    continue;
                }
                LOGGER.info("【普通山腰已向山内切入并定稿敞开侧】 [ROAD-SHELF] owners={}->{} window={}..{} offset={} columns={} elapsedMs={}",
                        road.ownerA2dKey(), road.ownerB2dKey(), start, end, offset, columns.size(),
                        (System.nanoTime() - startedAt) / 1_000_000L);
                return candidate;
            }
        }
        return road;
    }

    /** 在已精采的干地隧道候选中，识别由山侧岩体承托的连续临崖断面。 */
    public static RoadData preferHalfOpen(ServerLevel level, RoadData road, TerrainSamplingCache cache,
                                           Function<RoadData, Rejection> check) {
        if (!PlannedSectionBuilder.hasTunnel(road)) return road;
        var sampler = cache.getAccurateSampler(level);
        return preferHalfOpen(road, column -> {
            var sample = sampler.cachedSample(column.getX(), column.getZ());
            return sample == null || sample.worldSurfaceWg() > sample.oceanFloorWg()
                    ? UNKNOWN_OR_WET : sampler.surfaceHeight(sample);
        }, check);
    }

    static RoadData preferHalfOpen(RoadData road, ToIntFunction<BlockPos> dryGround, Function<RoadData, Rejection> check) {
        var stations = road.roadSegmentList();
        var centers = stations.stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] heights = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        var revised = new ArrayList<>(stations);
        int marked = 0;
        for (var tunnel : road.spans()) {
            var span = PlannedSectionBuilder.tunnelRange(centers, tunnel);
            if (span == null || span.end() - span.start() < 4) continue;
            int[] sides = new int[span.end() - span.start() + 1];
            for (int i = span.start() + 1; i < span.end(); i++) {
                var section = PlannedSectionBuilder.plannedSection(stations.get(i), i, centers, heights, span.start());
                if (section == null) continue;
                sides[i - span.start()] = openSide(section, centers.get(i - 1), centers.get(i), centers.get(i + 1),
                        dryGround);
            }
            for (int first = 1; first + 1 < sides.length;) {
                int side = sides[first];
                if (side == 0) { first++; continue; }
                int end = first + 1;
                while (end < sides.length && sides[end] == side) end++;
                // 保留连续三站以上的断面，避免单列噪声令侧墙反复开合。
                if (end - first >= 3) for (int j = first; j < end; j++) {
                    int station = span.start() + j;
                    var base = stations.get(station);
                    revised.set(station, new RoadSegmentPlacement(base.middlePos(), base.positions(), base.steepGrade(), side));
                    marked++;
                }
                first = end;
            }
        }
        if (marked == 0) return road;
        var candidate = new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(), revised,
                road.spans(), road.targetY(), road.ownerA2dKey(), road.ownerB2dKey());
        var rejection = check.apply(candidate);
        LOGGER.info("【半开放山腰断面复验】 [ROAD-HALF-OPEN] road={}->{} stations={} result={} at={}",
                road.ownerA2dKey(), road.ownerB2dKey(), marked,
                rejection == null ? "accepted" : rejection.reason(), rejection == null ? null : rejection.position());
        return rejection == null ? candidate : road;
    }

    private static int openSide(PlannedSection section, BlockPos before, BlockPos center, BlockPos after,
                                ToIntFunction<BlockPos> dryGround) {
        // 路面不能挂空。侧列只检查是否有采样且是干地，免得用一侧看不见的数据授权开壁。
        for (var column : section.road()) {
            if (dryGround.applyAsInt(column) < column.getY()) return 0;
        }
        for (var column : section.interior()) {
            if (dryGround.applyAsInt(column) == UNKNOWN_OR_WET) return 0;
        }
        int nx = Integer.compare(before.getZ(), after.getZ()), nz = Integer.compare(after.getX(), before.getX());
        int negative = 0, positive = 0;
        for (var wall : section.walls()) {
            int ground = dryGround.applyAsInt(wall);
            if (ground == UNKNOWN_OR_WET) return 0;
            // 顶板可以人工铺设，山侧只须有切入和立墙的原岩，不能继续要求天然岩顶。
            int role = ground <= wall.getY() - 2 ? 1 : ground >= wall.getY() + 1 ? -1 : 0;
            if (role == 0) return 0;
            int slopeSide = (wall.getX() - center.getX()) * nx + (wall.getZ() - center.getZ()) * nz;
            if (slopeSide < 0) {
                if (negative != 0 && negative != role) return 0;
                negative = role;
            } else if (slopeSide > 0) {
                if (positive != 0 && positive != role) return 0;
                positive = role;
            }
        }
        return negative != 0 && positive == -negative ? -negative : 0;
    }

    /** 只复用精采缓存。规划和保护终验尚未证实的地形，不授权改变施工方式。 */
    public static RoadData prefer(ServerLevel level, RoadData road, TerrainSamplingCache cache,
                                  Function<RoadData, Rejection> check) {
        if (!PlannedSectionBuilder.hasTunnel(road)) return road;
        var sampler = cache.getAccurateSampler(level);
        var ground = TunnelStationRoles.withCachedSurface(sampler::cachedWorldSurfaceWg,
                TunnelStationRoles.originalGround(level));
        return prefer(road,
                (centers, profile, span) -> TunnelStationRoles.isOpenCutOnly(level, road, centers, profile, span, ground),
                columns -> {
                    var samples = sampler.cachedSamples(columns);
                    return column -> {
                        var sample = samples.get(AccurateHeightSample.key(column.getX(), column.getZ()));
                        return sample == null || sample.worldSurfaceWg() > sample.oceanFloorWg()
                                ? UNKNOWN_OR_WET : sampler.surfaceHeight(sample);
                    };
                },
                check);
    }

    /** 记录具体拦住切换的判据，避免把已采到水域和未采到数据混为一类。 */
    public record Rejection(String reason, BlockPos position) {}

    @FunctionalInterface
    interface OpenCut {
        boolean test(List<BlockPos> centers, int[] profile, Span span);
    }

    /** 新路堑和旧洞口切填体积不同，整条候选通过水域和保护终验后才可写入。 */
    static RoadData prefer(RoadData road, OpenCut openCut,
                           Function<List<BlockPos>, ToIntFunction<BlockPos>> loadDryTerrain,
                           Function<RoadData, Rejection> check) {
        var segments = road.roadSegmentList();
        var centers = segments.stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        var junctions = new ArrayList<Span>();
        for (var item : road.spans()) {
            if (item.type() != SpanType.TUNNEL_JUNCTION) continue;
            int a = PlannedSectionBuilder.indexOf(centers, item.start());
            int b = PlannedSectionBuilder.indexOf(centers, item.end());
            if (a >= 0 && b >= 0) junctions.add(new Span(Math.min(a, b), Math.max(a, b)));
        }
        var possible = new HashMap<RoadSpan, Span>();
        var columns = new ArrayList<BlockPos>();
        for (var item : road.spans()) {
            var span = PlannedSectionBuilder.tunnelRange(centers, item);
            if (span != null
                    && junctions.stream().noneMatch(j -> j.start() <= span.end() && j.end() >= span.start())
                    && openCut.test(centers, profile, span)) {
                possible.put(item, span);
                for (int i = span.start(); i <= span.end(); i++) columns.addAll(segments.get(i).positions());
            }
        }
        if (possible.isEmpty()) return road;
        // 仅对露天候选批量查精采缓存，避免长线被逐列未命中拖进多次磁盘读取。
        var dryTerrain = loadDryTerrain.apply(columns);
        var cuts = new ArrayList<RoadSpan>(possible.size());
        for (var item : road.spans()) {
            var span = possible.get(item);
            if (span != null && fitsDryRoad(segments, centers, profile, span, dryTerrain)) {
                cuts.add(item);
            }
        }
        if (cuts.isEmpty()) return road;
        var selected = tryCuts(road, cuts, check);
        if (selected != road) {
            LOGGER.info("【自动隧道无洞身，已按地表路堑定稿】 road={}->{} spans={} retained={}",
                    road.ownerA2dKey(), road.ownerB2dKey(),
                    road.spans().size() - selected.spans().size(),
                    cuts.size() - (road.spans().size() - selected.spans().size()));
        }
        return selected;
    }

    private static RoadData tryCuts(RoadData current, List<RoadSpan> cuts, Function<RoadData, Rejection> check) {
        var removed = new HashSet<>(cuts);
        var kept = current.spans().stream().filter(span -> !removed.contains(span)).toList();
        var candidate = new RoadData(current.width(), current.roadType(), current.materials(), current.slabMaterials(),
                current.roadSegmentList(), kept, current.targetY(), current.ownerA2dKey(), current.ownerB2dKey());
        var rejection = check.apply(candidate);
        if (rejection == null) return candidate;
        if (cuts.size() == 1) {
            var span = cuts.getFirst();
            LOGGER.info("【一段明挖未通过终验，沿用已验收的洞口施工】 road={}->{} span={}->{} reason={} at={}",
                    current.ownerA2dKey(), current.ownerB2dKey(), span.start(), span.end(),
                    rejection.reason(), rejection.position());
            return current;
        }
        // 一次全过只做一次终验。失败时逐组缩小范围，后组必须跟已接受的改动一起验收。
        int middle = cuts.size() / 2;
        var accepted = tryCuts(current, cuts.subList(0, middle), check);
        return tryCuts(accepted, cuts.subList(middle, cuts.size()), check);
    }

    private static boolean fitsDryRoad(List<RoadSegmentPlacement> segments, List<BlockPos> centers,
                                       int[] profile, Span span, ToIntFunction<BlockPos> terrain) {
        for (int index = span.start(); index <= span.end(); index++) {
            var segment = segments.get(index);
            var columns = segment.positions();
            int centerIndex = RoadConstructionSafety.nearestColumnIndex(columns, segment.middlePos());
            if (centerIndex < 0) return false;
            var center = columns.get(centerIndex);
            // 普通铺路取离中心最近的铺装列后压平，不能直接用隧道各列的标高。
            int target = RoadHeightInterpolator.getInterpolatedYNear(center.getX(), center.getZ(),
                    centers, profile, index, 2);
            int centerY = 0, minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;
            for (int i = 0; i < columns.size(); i++) {
                int y = terrain.applyAsInt(columns.get(i));
                if (y == UNKNOWN_OR_WET) return false;
                if (i == centerIndex) centerY = y;
                minY = Math.min(minY, y);
                maxY = Math.max(maxY, y);
            }
            if (!RoadConstructionSafety.openRoadGradeFits(target, centerY, minY, maxY)) return false;
        }
        return true;
    }
}
