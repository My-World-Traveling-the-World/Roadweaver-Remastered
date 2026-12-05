/* 文件职责：规划一致性校验：区间与剖面是否自洽 —— 它也会重新提取物理区间，是「反复重算」的来源之一。 */
package net.shiroha233.roadweaver.pathlogic.validation;

// 日志保留原诊断标记与字段以兼容分析工具；中文主说明使用编译期常量，避免热路径翻译开销。

import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.pathfinding.SpanConflictResolver;
import net.shiroha233.roadweaver.pathfinding.FillBridgeExtender;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.RoadSpanStationIndex;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathfinding.PathSpanExtractor;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;

import java.util.ArrayList;
import java.util.List;
import net.shiroha233.roadweaver.pathlogic.tunnel.DryRoadCutFinalizer;
import net.shiroha233.roadweaver.pathlogic.tunnel.DryRoadCutFinalizer.Rejection;
import net.shiroha233.roadweaver.pathlogic.tunnel.TunnelStationRoles;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator;

/** 每次路口或修复改线后从最终几何和剖面重分类物理跨度，避免沿用旧桥隧坐标。
 *
 * Final consistency gate for a road plan. It reclassifies physical spans from
 * the final geometry and height profile after every junction/repair rewrite.
 */
public final class RoadPlanConsistencyService {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger("roadweaver");
    private RoadPlanConsistencyService() {
    }

    /** 最终合并后发布同一份桥隧数据供终验与施工。 */
    public static RoadData finalizeTunnelRoles(ServerLevel level, RoadData road, TerrainSamplingCache cache,
            StreamsReflowingCompat.SamplingSession streams, java.util.function.Predicate<RoadData> structureSafe) {
        return finalizeTunnelRoles(level, road, cache, streams, structureSafe, -1);
    }

    public static RoadData finalizeTunnelRoles(ServerLevel level, RoadData road, TerrainSamplingCache cache,
            StreamsReflowingCompat.SamplingSession streams, java.util.function.Predicate<RoadData> structureSafe,
            int ordinaryRisePerTwo) {
        if (level == null) return road;
        RoadData selected = road;
        if (structureSafe != null) {
            // 定稿以后才知道缩线和接驳留下了哪些短陡坡。变化后的路幅仍须通过全部原有施工终验。
            var softened = RoadDataValidator.softenOrdinaryGrade(road, ordinaryRisePerTwo);
            if (softened != road && RoadDataValidator.validateFinalRoad(softened).valid()
                    && RoadPathCalculator.hasBuildableConstructionHeight(softened, level, cache)
                    && FinalRoadWaterValidator.validate(level, softened, cache, streams).safe()
                    && structureSafe.test(softened)) {
                selected = softened;
                LOGGER.info("【最终普通路坡面已补足半砖平台】 owners={} -> {}", road.ownerA2dKey(), road.ownerB2dKey());
            }
            // 末次修坡与路口改写都已结束。用新路堑的施工体积复验，才允许改动发布的跨度。
            try {
                selected = DryRoadCutFinalizer.preferHalfOpen(level, selected, cache, candidate -> {
                    var geometry = RoadDataValidator.validateFinalRoad(candidate);
                    if (!geometry.valid()) return new Rejection(geometry.reason(), geometry.position());
                    var water = FinalRoadWaterValidator.validate(level, candidate, cache, streams);
                    if (!water.safe()) return new Rejection(water.reason(),
                            water.collision() == null ? null : water.collision().position());
                    return structureSafe.test(candidate) ? null : new Rejection("construction-protection", null);
                });
                RoadData beforeCut = selected;
                selected = DryRoadCutFinalizer.prefer(level, beforeCut, cache, candidate -> {
                    var geometry = RoadDataValidator.validateFinalRoad(candidate);
                    if (!geometry.valid()) return new Rejection(geometry.reason(), geometry.position());
                    var stamp = DryRoadCutStampSafety.rejection(level, beforeCut, candidate, cache, streams);
                    if (stamp != null) return stamp;
                    var water = FinalRoadWaterValidator.validate(level, candidate, cache, streams);
                    if (!water.safe()) return new Rejection(water.reason(),
                            water.collision() == null ? null : water.collision().position());
                    return structureSafe.test(candidate) ? null : new Rejection("construction-protection", null);
                });
            } catch (java.util.concurrent.CancellationException cancelled) {
                throw cancelled;
            } catch (RuntimeException failure) {
                // 新候选复验失败时，原先验收通过的施工仍可交付。
                LOGGER.warn("【明挖候选复验失败，保留已验收的施工】 owners={} -> {}",
                        road.ownerA2dKey(), road.ownerB2dKey(), failure);
            }
            try {
                selected = FinalOceanTunnelPlanner.prefer(level, selected, cache, streams, structureSafe);
            } catch (java.util.concurrent.CancellationException cancelled) {
                throw cancelled;
            } catch (RuntimeException failure) {
                // 海底候选的补采失败时，已通过终验的海桥仍可以交付施工。
                LOGGER.warn("【海底方案验收失败，保留已验收的海桥】 owners={} -> {}",
                        road.ownerA2dKey(), road.ownerB2dKey(), failure);
            }
        }
        if (cache == null) {
            TunnelStationRoles.prepare(level, selected);
        } else if (selected.spans().stream().anyMatch(span -> span.type() == SpanType.TUNNEL)) {
            var sampler = cache.getAccurateSampler(level);
            TunnelStationRoles.prepare(level, selected, TunnelStationRoles.withCachedSurface(
                    sampler::cachedWorldSurfaceWg, TunnelStationRoles.originalGround(level)));
        }
        return selected;
    }

    public static RoadData reconcile(ServerLevel level,
                                     RoadData road,
                                     TerrainSamplingCache cache,
                                     PathTerrainField terrain,
                                     StreamsReflowingCompat.SamplingSession streams,
                                     int bridgeMinWaterDepth) {
        if (level == null || road == null || cache == null
                || road.roadSegmentList() == null
                || road.targetY() == null
                || road.roadSegmentList().size() != road.targetY().size()) {
            return road;
        }
        if (!hasUsableSegmentFootprints(road)) {
            return null;
        }

        List<RoadSpan> physical = PathSpanExtractor.extractSpans(
                road.roadSegmentList(), level, cache, terrain, streams, bridgeMinWaterDepth);
        physical = PathSpanExtractor.refineTunnelSpans(
                physical, road.roadSegmentList(), road.targetY(), level, cache);
        physical = FillBridgeExtender.refineFinalFillBridgeSpans(
                physical, road.roadSegmentList(), road.targetY(), level, cache);
        return mergeRecomputedSpans(road, physical);
    }

    static RoadData mergeRecomputedSpans(RoadData road, List<RoadSpan> physical) {
        var centers = centersOf(road.roadSegmentList());
        physical = SpanConflictResolver.resolvePhysicalSpanOverlaps(physical, centers);
        List<RoadSpan> metadata = new ArrayList<>();
        var stationIndex = RoadSpanStationIndex.firstMatch(centers);
        if (road.spans() != null) {
            for (RoadSpan span : road.spans()) {
                if (span == null) continue;
                if (span.type() == SpanType.PROTECTED_GAP
                        || span.type() == SpanType.NETWORK_REUSE
                        || span.type() == SpanType.JUNCTION_ANCHOR
                        || span.type() == SpanType.TUNNEL_JUNCTION
                        || span.type() == SpanType.BRIDGE
                        || span.type() == SpanType.ROAD_CROSSING
                        || keepsHalfOpenSpan(road, span, stationIndex)) {
                    metadata.add(span);
                }
            }
        }
        int staleSpanCount = 0;
        ArrayList<RoadSpan> merged = new ArrayList<>(physical);
        // 路口合并后重算的桥只替代同层跨度，另一层的已定稿桥仍需交付。
        for (RoadSpan span : metadata) {
            // T-26: BRIDGE / ROAD_CROSSING in road.spans() are the *inputs* this
            // service just recomputed into `physical`. Re-adding one whose
            // endpoints merely differ from the merged result resurrects the very
            // duplicate the merge removed — two decks over one crossing, each
            // interpolated separately by RoadSpanProfileOps.applyCrossingProfiles, which shows
            // up in game as two parallel bridge decks with a step between them.
            //
            // Endpoints no longer have to match exactly: a recomputed span that
            // still overlaps a kept span of the same type carries no new
            // information, so it is dropped. Only a span lying wholly outside
            // every kept same-type span is a genuine addition.
            boolean physicalType = span.type() == SpanType.BRIDGE
                    || span.type() == SpanType.ROAD_CROSSING;
            if (physicalType) {
                // 0.9.039（R3）：端点已经不在站序列里的 BRIDGE/ROAD_CROSSING 是**陈旧跨度** ——
                // 合并/改道重建过 centerline 之后，旧 spans() 里的 start/end 再也对不上任何一站。
                // 下面那段 `overlaps()` 只要任一端点解析不到就直接 return false，于是这种跨度
                // 每一轮都被当成「真新增」追加回来，同一个过水点越积越多（真机实测同一条路
                // 2123..2249 与 2214..2317 并存）。而 normalizeTunnelSpans 对解析不到端点的
                // BRIDGE 也只做 passthrough、不参与合并 ⇒ 后续任何归一都清不掉它。
                // 正确做法是在追加这一步就丢弃：端点解析不到 ⇒ 该跨度描述的是已经不存在的站点。
                boolean startKnown = stationIndex.find(span.start()) != null;
                boolean endKnown = stationIndex.find(span.end()) != null;
                if (!startKnown || !endKnown) {
                    staleSpanCount++;
                    continue;
                }
            }
            boolean duplicate = false;
            for (RoadSpan existing : merged) {
                if (existing == null || existing.type() != span.type()
                        || existing.start() == null || existing.end() == null) {
                    continue;
                }
                if (sameStation(stationIndex, existing.start(), span.start())
                        && sameStation(stationIndex, existing.end(), span.end())) {
                    duplicate = true;
                    break;
                }
                if (physicalType && overlaps(existing, span, stationIndex)) {
                    duplicate = true;
                    break;
                }
            }
            if (!duplicate) merged.add(span);
        }
        // 0.9.039（R3）：上面这段追加循环的 `overlaps()` 只要**任一**端点解析不到站点就
        // `return false`（见本类 `overlaps`），于是陈旧跨度会被当成「真新增」放行 ——
        // 同一个过水点又留下第二段 BRIDGE。建造期 `RoadSpanProfileOps.applyCrossingProfiles` 按 ranges
        // 顺序逐段插值、后写覆盖前写，游戏里就是「甲板一块块错开的双层桥」。
        //
        // 追加之后再做最后一次 physical 归一。**实际行为**（勿按名字想象）：
        // ① 只把 TUNNEL 与 BRIDGE 拿去合并，ROAD_CROSSING 一律 passthrough（从不合并）；
        // ② 对已经是单条、且与隧道无重叠的跨度是恒等；
        // ③ 但会做三件注释里不再声称"恒等"的事 —— 相邻(1站)合并、
        //    把与 TUNNEL 重叠的 BRIDGE 裁短或整段丢弃、以及把 BRIDGE 挪到列表末尾
        //    （passthrough 先入、再 TUNNEL、再 BRIDGE），而顺序会影响
        //    RoadSpanProfileOps.applyCrossingProfiles 的"后写覆盖前写"。
        // 不动任何高度、不动选线。
        int spanCountBeforeFinalNormalize = merged.size();
        merged = new ArrayList<>(SpanConflictResolver.resolvePhysicalSpanOverlaps(merged, centers));
        if (merged.size() != spanCountBeforeFinalNormalize) {
            org.slf4j.LoggerFactory.getLogger("roadweaver").info(
                    "【道路跨度已规范化】 " + "RoadWeaver [ROAD-SPAN-NORMALIZE] owner={}->{} spans {} -> {}",
                    road.ownerA2dKey(), road.ownerB2dKey(),
                    spanCountBeforeFinalNormalize, merged.size());
        }
        if (staleSpanCount > 0) {
            org.slf4j.LoggerFactory.getLogger("roadweaver").info(
                    "【已删除失效桥梁或过路跨度】 " + "RoadWeaver [ROAD-SPAN-STALE] owner={}->{} dropped {} stale BRIDGE/ROAD_CROSSING spans",
                    road.ownerA2dKey(), road.ownerB2dKey(), staleSpanCount);
        }
        RoadData reconciled = new RoadData(
                road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                road.roadSegmentList(), merged, road.targetY(),
                road.ownerA2dKey(), road.ownerB2dKey());
        reconciled = RoadDataValidator.normalizeDuplicateJunctions(reconciled);
        return RoadDataValidator.repairFinalHeightSteps(reconciled);
    }

    private static boolean keepsHalfOpenSpan(RoadData road, RoadSpan span, RoadSpanStationIndex index) {
        if (span.type() != SpanType.TUNNEL) return false;
        var first = index.find(span.start());
        var last = index.find(span.end());
        if (first == null || last == null) return false;
        for (int i = Math.min(first, last); i <= Math.max(first, last); i++) {
            if (road.roadSegmentList().get(i).openTunnelSide() != 0) return true;
        }
        return false;
    }

    /** 端点与弯道少列本身有效；空列或畸形占地才拒绝，避免强制每站满宽。
 *
     * Endpoint and curved stations may contain fewer columns than the full
     * road width. The paver already handles those narrow footprints; only an
     * empty or malformed footprint is invalid here.
     */
    static boolean hasUsableSegmentFootprints(RoadData road) {
        if (road == null || road.roadSegmentList() == null) return false;
        int index = 0;
        for (RoadSegmentPlacement segment : road.roadSegmentList()) {
            if (segment == null || segment.middlePos() == null
                    || segment.positions() == null || segment.positions().isEmpty()) {
                org.slf4j.LoggerFactory.getLogger("roadweaver").warn(
                        "【道路站点占地为空，一致性校验拒绝该路线】 " + "RoadWeaver consistency rejected empty segment footprint index={} width={}",
                        index, road.width());
                return false;
            }
            index++;
        }
        return true;
    }

    private static java.util.List<net.minecraft.core.BlockPos> centersOf(
            java.util.List<net.shiroha233.roadweaver.core.model.RoadSegmentPlacement> segments) {
        java.util.List<net.minecraft.core.BlockPos> centers = new java.util.ArrayList<>();
        if (segments != null) {
            for (net.shiroha233.roadweaver.core.model.RoadSegmentPlacement segment : segments) {
                centers.add(segment == null ? null : segment.middlePos());
            }
        }
        return centers;
    }

    private static boolean sameStation(RoadSpanStationIndex index,
            net.minecraft.core.BlockPos a, net.minecraft.core.BlockPos b) {
        if (a == null || b == null) return false;
        if (a.equals(b)) return true;
        var station = index.find(a);
        return station != null && station.equals(index.find(b));
    }

    /** 同类跨度重叠按站序而非空间盒判断，避免折返路两个相近桥被误当同桥。
 *
     * T-26: true when two spans of the same physical type share at least one
     * station.
     *
     * <p>Compared in <em>station</em> space, not block space: a curved or
     * switchback route can bring two distant route positions close together in
     * x/z, and bounding-box testing would then drop a genuine second bridge.
     * {@code stationIndex} maps each center's full position to its position in the route,
     * the same lookup {@code PathSpanExtractor} uses for its own merges.</p>
     */
    private static boolean overlaps(RoadSpan a, RoadSpan b, RoadSpanStationIndex stationIndex) {
        Integer a0 = stationIndex.find(a.start());
        Integer a1 = stationIndex.find(a.end());
        Integer b0 = stationIndex.find(b.start());
        Integer b1 = stationIndex.find(b.end());
        if (a0 == null || a1 == null || b0 == null || b1 == null) return false;
        int aMin = Math.min(a0, a1);
        int aMax = Math.max(a0, a1);
        int bMin = Math.min(b0, b1);
        int bMax = Math.max(b0, b1);
        return aMax >= bMin && aMin <= bMax;
    }
}

