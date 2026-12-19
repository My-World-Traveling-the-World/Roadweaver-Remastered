/* 文件职责：按已采断面比较部分明挖、连续挂壁和完整洞身，交回整路施工验收。 */
package net.shiroha233.roadweaver.pathlogic.tunnel;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.RoadSpanStationIndex;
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
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.function.Function;
import java.util.function.ToIntFunction;
import java.util.function.Predicate;

public final class DryRoadCutFinalizer {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final int UNKNOWN_OR_WET = Integer.MIN_VALUE;

    private DryRoadCutFinalizer() {}

    /** 只补原隧道的实际断面列，方案生成不读取或申请世界区块。 */
    public static List<RoadData> sectionCandidates(ServerLevel level, RoadData road, TerrainSamplingCache cache) {
        if (!PlannedSectionBuilder.hasTunnel(road) || road.targetY().size() != road.roadSegmentList().size()) return List.of();
        return sectionCandidates(road, sampleSections(level, road, tunnelStations(road), cache));
    }

    /** 每份方案都保留原高度。连续覆土段与元数据仍由原跨度承担。 */
    static List<RoadData> sectionCandidates(RoadData road, ToIntFunction<BlockPos> ground) {
        if (road.targetY().size() != road.roadSegmentList().size()) return List.of();
        var stations = road.roadSegmentList();
        var centers = stations.stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] heights = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        var locked = immutableStations(road);
        var cuts = new BitSet(stations.size());
        var open = new ArrayList<>(stations);
        var index = RoadSpanStationIndex.firstMatch(centers);
        for (var item : road.spans()) {
            if (item.type() != SpanType.TUNNEL) continue;
            Integer a = index.findExact(item.start()), b = index.findExact(item.end());
            if (a == null || b == null) continue;
            int first = Math.min(a, b), last = Math.max(a, b);
            int[] sides = new int[last - first + 1];
            for (int i = first; i <= last; i++) {
                if (locked.get(i) || stations.get(i).openTunnelSide() != 0) continue;
                var section = PlannedSectionBuilder.plannedSection(stations.get(i), i, centers, heights, first);
                if (section == null) continue;
                if (drySection(section, ground) && TunnelStationRoles.isPortal(section,
                        (x, z, roof) -> ground.applyAsInt(new BlockPos(x, 0, z)) <= roof)
                        && fitsDryRoad(stations, centers, heights, new Span(i, i), ground)) cuts.set(i);
                if (i > first && i < last) sides[i - first] = openSide(section,
                        centers.get(i - 1), centers.get(i), centers.get(i + 1), ground);
            }
            retainTunnelRemnants(cuts, first, last);
            for (int start = 1; start + 1 < sides.length;) {
                int side = sides[start], end = start + 1;
                while (end < sides.length && sides[end] == side) end++;
                if (side != 0 && end - start >= 3) for (int j = start; j < end; j++) {
                    int station = first + j;
                    var previous = stations.get(station);
                    open.set(station, new RoadSegmentPlacement(previous.middlePos(), previous.positions(), previous.steepGrade(), side));
                }
                start = end;
            }
        }
        var openRoad = new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(), open,
                road.spans(), road.targetY(), road.ownerA2dKey(), road.ownerB2dKey());
        var cutRoad = withCuts(road, cuts);
        var combined = withCuts(openRoad, cuts);
        var choices = new LinkedHashSet<RoadData>();
        if (!combined.equals(road)) choices.add(combined);
        if (!cutRoad.equals(road)) choices.add(cutRoad);
        if (!openRoad.equals(road)) choices.add(openRoad);
        return List.copyOf(choices);
    }

    /** 重算后的高程仍需满足已选明挖与挂壁条件，不能复用旧高度下的施工授权。 */
    public static boolean selectionFits(ServerLevel level, RoadData before, RoadData selected, TerrainSamplingCache cache) {
        var changed = tunnelStations(before);
        changed.andNot(tunnelStations(selected));
        for (int i = 0; i < selected.roadSegmentList().size(); i++) {
            if (selected.roadSegmentList().get(i).openTunnelSide() != 0) changed.set(i);
        }
        return selectionFits(before, selected, sampleSections(level, selected, changed, cache));
    }

    private static ToIntFunction<BlockPos> sampleSections(ServerLevel level, RoadData road, BitSet selected,
                                                         TerrainSamplingCache cache) {
        var columns = new ArrayList<BlockPos>();
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] heights = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        for (int i = selected.nextSetBit(0); i >= 0; i = selected.nextSetBit(i + 1)) {
            var station = road.roadSegmentList().get(i);
            var closed = new RoadSegmentPlacement(station.middlePos(), station.positions(), station.steepGrade(), 0);
            var section = PlannedSectionBuilder.plannedSection(closed, i, centers, heights, i);
            if (section != null) columns.addAll(section.shell());
        }
        var sampler = cache.getAccurateSampler(level);
        // 开壁会省去一侧墙。复验仍补齐原闭合壳的列，才能证实敞开侧确有干地与承托。
        var samples = sampler.samplePositions(columns);
        var loaded = net.shiroha233.roadweaver.pathlogic.construction.LoadedRoadFluids
                .captureGround(level, columns, road.targetY());
        return column -> {
            var sample = samples.get(AccurateHeightSample.key(column.getX(), column.getZ()));
            return sample == null || sample.worldSurfaceWg() > sample.oceanFloorWg()
                    ? UNKNOWN_OR_WET : Math.max(sampler.surfaceHeight(sample),
                            loaded.ground(column.getX(), column.getZ()));
        };
    }

    static boolean selectionFits(RoadData before, RoadData selected, ToIntFunction<BlockPos> ground) {
        var stations = selected.roadSegmentList();
        if (stations.size() != before.roadSegmentList().size() || selected.targetY().size() != stations.size()) return false;
        var centers = stations.stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] heights = selected.targetY().stream().mapToInt(Integer::intValue).toArray();
        var removed = tunnelStations(before);
        removed.andNot(tunnelStations(selected));
        for (int i = 0; i < stations.size(); i++) {
            var station = stations.get(i);
            var previous = before.roadSegmentList().get(i).middlePos();
            if (station.middlePos().getX() != previous.getX() || station.middlePos().getZ() != previous.getZ()) return false;
            if (!removed.get(i) && station.openTunnelSide() == 0) continue;
            var closed = new RoadSegmentPlacement(station.middlePos(), station.positions(), station.steepGrade(), 0);
            var section = PlannedSectionBuilder.plannedSection(closed, i, centers, heights, i);
            if (section == null || !drySection(section, ground)) return false;
            if (removed.get(i) && (!TunnelStationRoles.isPortal(section,
                    (x, z, roof) -> ground.applyAsInt(new BlockPos(x, 0, z)) <= roof)
                    || !fitsDryRoad(stations, centers, heights, new Span(i, i), ground))) return false;
            if (station.openTunnelSide() != 0 && (i == 0 || i + 1 == stations.size()
                    || openSide(section, centers.get(i - 1), centers.get(i), centers.get(i + 1), ground)
                    != station.openTunnelSide())) return false;
        }
        return true;
    }

    private static boolean drySection(PlannedSection section, ToIntFunction<BlockPos> ground) {
        for (var column : section.shell()) if (ground.applyAsInt(column) == UNKNOWN_OR_WET) return false;
        return true;
    }

    private static BitSet immutableStations(RoadData road) {
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        var index = RoadSpanStationIndex.firstMatch(centers);
        var locked = new BitSet(centers.size());
        for (var span : road.spans()) {
            if (span.type() == SpanType.TUNNEL) continue;
            Integer first = index.findExact(span.start()), last = index.findExact(span.end());
            if (first == null || last == null) { locked.set(0, centers.size()); break; }
            locked.set(Math.min(first, last), Math.max(first, last) + 1);
        }
        return locked;
    }

    private static BitSet tunnelStations(RoadData road) {
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        var index = RoadSpanStationIndex.firstMatch(centers);
        var mask = new BitSet(centers.size());
        for (var span : road.spans()) {
            if (span.type() != SpanType.TUNNEL) continue;
            Integer first = index.findExact(span.start()), last = index.findExact(span.end());
            if (first != null && last != null) mask.set(Math.min(first, last), Math.max(first, last) + 1);
        }
        return mask;
    }

    private static void retainTunnelRemnants(BitSet cuts, int first, int last) {
        for (int i = first; i <= last;) {
            if (cuts.get(i)) { i++; continue; }
            int end = i + 1;
            while (end <= last && !cuts.get(end)) end++;
            // schema 不接受单站隧道，保留相邻一站作洞口，不把孤立岩柱静默当成明挖。
            if (end - i == 1) cuts.clear(i > first ? i - 1 : Math.min(last, i + 1));
            i = end;
        }
    }

    private static RoadData withCuts(RoadData road, BitSet cuts) {
        if (cuts.isEmpty()) return road;
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        var spans = subtractCuts(road.spans(), centers, cuts);
        var stations = new ArrayList<>(road.roadSegmentList());
        for (int i = cuts.nextSetBit(0); i >= 0; i = cuts.nextSetBit(i + 1)) {
            var before = stations.get(i);
            if (before.openTunnelSide() != 0) stations.set(i, new RoadSegmentPlacement(before.middlePos(),
                    before.positions(), before.steepGrade(), 0));
        }
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(), stations,
                spans, road.targetY(), road.ownerA2dKey(), road.ownerB2dKey());
    }

    /** 正式求坡和后续细分都消费同一份已选明挖区间，不能在回调里复活旧洞身。 */
    public static List<RoadSpan> retainSelectedSections(RoadData before, RoadData selected, List<RoadSpan> refined) {
        if (before == selected) return refined;
        var original = tunnelStations(before);
        var cuts = (BitSet) original.clone();
        cuts.andNot(tunnelStations(selected));
        var spans = new ArrayList<>(refined);
        var centers = selected.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        var index = RoadSpanStationIndex.firstMatch(centers);
        for (var span : selected.spans()) {
            if (span.type() != SpanType.TUNNEL) continue;
            Integer a = index.findExact(span.start()), b = index.findExact(span.end());
            if (a == null || b == null) continue;
            boolean explicit = false;
            for (int i = Math.min(a, b); i <= Math.max(a, b); i++) {
                explicit |= !original.get(i) || selected.roadSegmentList().get(i).openTunnelSide() != 0;
            }
            // 海底转换已显式换掉桥面，陆上包络重分类不能把它删成水下普通路。
            if (explicit && !spans.contains(span)) spans.add(span);
        }
        // 多个半开放子段与重新识别的洞身可能相叠，先规整，再按显式明挖区间裁开。
        var normalized = net.shiroha233.roadweaver.pathfinding.SpanConflictResolver.normalizeTunnelSpans(spans, centers);
        return subtractCuts(normalized, centers, cuts);
    }

    private static List<RoadSpan> subtractCuts(List<RoadSpan> spans, List<BlockPos> centers, BitSet cuts) {
        var result = new LinkedHashSet<RoadSpan>();
        var index = RoadSpanStationIndex.firstMatch(centers);
        for (var span : spans) {
            if (span.type() != SpanType.TUNNEL) { result.add(span); continue; }
            Integer a = index.findExact(span.start()), b = index.findExact(span.end());
            if (a == null || b == null || cuts.nextSetBit(Math.min(a, b)) < 0
                    || cuts.nextSetBit(Math.min(a, b)) > Math.max(a, b)) { result.add(span); continue; }
            int last = Math.max(a, b);
            for (int first = Math.min(a, b); first <= last;) {
                if (cuts.get(first)) { first++; continue; }
                int end = first + 1;
                while (end <= last && !cuts.get(end)) end++;
                if (end - first < 2) throw new IllegalArgumentException("选定明挖区间留下孤立隧道站");
                result.add(new RoadSpan(centers.get(first), centers.get(end - 1), SpanType.TUNNEL));
                first = end;
            }
        }
        return List.copyOf(result);
    }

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
        // 靠山移线会新增带顶板的挂壁洞。禁洞时把原线交回地表修复与绕行。
        if (!ConfigService.routeSettings().roadAppearance().landTunnelEnabled()) return road;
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
                // 挂壁路保留隧道顶板。深埋站只需核对支承，浅站仍可能成为明挖洞口。
                boolean widthFits = fitsSection(candidate.roadSegmentList(), moved, heights,
                        new Span(start, end), dryGround, true);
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
        return fitsSection(segments, centers, profile, span, terrain, false);
    }

    private static boolean fitsSection(List<RoadSegmentPlacement> segments, List<BlockPos> centers,
                                       int[] profile, Span span, ToIntFunction<BlockPos> terrain, boolean keepTunnel) {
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
            if (keepTunnel && maxY - target > RoadConstructionSafety.MAX_OPEN_CROSS_SECTION_CUT_DEPTH) {
                if (target - minY > RoadConstructionSafety.MAX_LOCAL_CENTER_GRADE_DEPTH) return false;
            } else if (!RoadConstructionSafety.openRoadGradeFits(target, centerY, minY, maxY)) return false;
        }
        return true;
    }
}
