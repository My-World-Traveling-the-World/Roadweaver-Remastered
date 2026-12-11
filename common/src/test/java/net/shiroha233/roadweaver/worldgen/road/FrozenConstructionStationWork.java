/* 文件职责：以提交3e2af6a的PathFeature站循环为来源，比较新执行器的站点次序和动作事件。 */
/* 可执行参照于1b6433a6改接ConstructionStationAccess，后续仅适配桥梁结果、显式区块和领域请求签名。 */
/* 对拍复用当前访问接口和下游施工构件，只验证循环分支与事件顺序，不作为旧仓兼容基准。 */
package net.shiroha233.roadweaver.worldgen.road;
import net.shiroha233.roadweaver.pathlogic.construction.*;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.util.RandomSource;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegment;
import net.shiroha233.roadweaver.decoration.base.Decoration;
import net.shiroha233.roadweaver.decoration.system.DecorationPlanner;
import net.shiroha233.roadweaver.pathlogic.construction.BuildFrame;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegmentPlanner;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegmentPlannerNew.PlacementRequest;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver;
import net.shiroha233.roadweaver.worldgen.road.RoadChunkSlice;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.*;

import java.util.function.IntPredicate;

final class FrozenConstructionStationWork {
    private static final Logger LOGGER=LoggerFactory.getLogger("roadweaver");
    static boolean run(ConstructionStationWork.Inputs inputs,ConstructionSliceState state,
            ConstructionStationAccess access,IntPredicate claim,Set<Decoration> decorations,
            RandomSource random,Map<Integer,String> refusals) {
        RoadData data=inputs.data();
        long roadFingerprint=inputs.roadFingerprint();
        ChunkPos currentChunk=inputs.currentChunk();
        RoadChunkSlice slice=inputs.slice();
        ModConfig cfg=inputs.cfg();
        boolean bridgeEnabled=inputs.bridgeEnabled();
        int roadType=inputs.roadType();
        int roadWidth=inputs.roadWidth();
        List<BlockState> materials=inputs.materials();
        List<BlockState> slabMaterials=inputs.slabMaterials();
        List<RoadSegmentPlacement> segments=inputs.segments();
        List<BlockPos> middlePositions=inputs.middlePositions();
        boolean[] isBridge=inputs.isBridge();
        List<int[]> bridgeRanges=inputs.bridgeRanges();
        boolean[] skipSegments=inputs.skipSegments();
        ConstructionSpanMasks.Masks spanMasks=inputs.spanMasks();
        boolean useBuoysInstead=inputs.useBuoysInstead();
        boolean useBuoysWhenSkipped=inputs.useBuoysWhenSkipped();
        boolean[] buoyMarkersForBridge=inputs.buoyMarkersForBridge();
        boolean[] buoyMarkersForSkipped=inputs.buoyMarkersForSkipped();
        BridgeSegment bridgeSegment=inputs.bridgeSegment();
        BridgeSegmentPlanner.Context bridgeCtx=inputs.bridgeCtx();
        BuildFrame.Frames buildFrame=inputs.buildFrame();
        int[] baseYArr=state.profile();
        boolean[] completed={true};
        boolean[] constructionRefused=new boolean[segments.size()];
        for (int localIndex = 0; localIndex < slice.segmentCount(); localIndex++) {
            int i = slice.segmentIndexAt(localIndex);
            // 共用站在后路中只保留导航信息，铺面、清理、桥墩、隧道及装饰均由所有者道路施工。

            if (spanMasks.networkReuseAt(i) || spanMasks.protectedGapAt(i)) continue;
            BlockPos middle = middlePositions.get(i);
            int segmentIndex = Math.max(0, Math.min(segments.size() - 2, i));
            boolean centerOwned = contains(currentChunk, middle);
            boolean templateBridgeCandidate = bridgeEnabled && isBridge[i];
            if (!centerOwned && !templateBridgeCandidate)
                continue;
            if (!claim.test(i))
                continue;

            BlockPos prev = middlePositions.get(Math.max(0, i - 2));
            BlockPos next = middlePositions.get(Math.min(middlePositions.size() - 1, i + 2));

            BlockPos averaged = null;
            int baseYForThis = baseYArr != null ? baseYArr[i] : middle.getY();
            if (centerOwned) {
                int sea = access.seaLevel();
                int motion = access.height(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, middle.getX(), middle.getZ());
                int surface = access.height(Heightmap.Types.WORLD_SURFACE_WG, middle.getX(), middle.getZ());
                int topYCenter = (motion > sea + 2) ? motion : surface;
                averaged = new BlockPos(middle.getX(), topYCenter, middle.getZ());
                if (baseYArr == null) {
                    baseYForThis = topYCenter;
                }
            }

            RoadSegmentPlacement seg = segments.get(i);
            if (skipSegments != null && i >= 0 && i < skipSegments.length && skipSegments[i]) {
                if (!centerOwned) {
                    continue;
                }
                if (useBuoysWhenSkipped && buoyMarkersForSkipped != null && i < buoyMarkersForSkipped.length
                        && buoyMarkersForSkipped[i]) {
                    access.buoy( middle, access.seaLevel(), random, cfg);
                }
                continue;
            }

            if (useBuoysInstead && isBridge != null && i >= 0 && i < isBridge.length && isBridge[i]) {
                if (!centerOwned) {
                    continue;
                }
                if (buoyMarkersForBridge != null && i < buoyMarkersForBridge.length && buoyMarkersForBridge[i]) {
                    access.buoy( middle, access.seaLevel(), random, cfg);
                }
                continue;
            }

            if (bridgeEnabled && isBridge[i]) {
                var line = bridgeSegment.getLine(i);
                int actualDeckY = baseYForThis;
                boolean placedTemplate = line != null && access.templateBridge(new PlacementRequest(currentChunk,
                                data, line, seg, middle, prev, actualDeckY, bridgeSegment.isLanding(i)))
                                == net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegmentPlannerNew.PlacementResult.PLACED;
                if (!placedTemplate) {
                    if (!centerOwned) {
                        continue;
                    }
                    boolean placedFallback = access.proceduralBridge(new BridgeSegmentPlanner.SegmentRequest(
                            data, seg, middle, prev, next, actualDeckY, segmentIndex, cfg, bridgeRanges, i, bridgeCtx, line));
                    if (!placedFallback) {
                        completed[0] = false;
                        LOGGER.warn("【桥梁站点施工失败】 " + "RoadWeaver bridge segment construction failed road={} segment={} pos={}",
                                data.hasOwnerPair() ? data.ownerA2dKey() + "->" + data.ownerB2dKey() : "unknown",
                                i, middle);
                    }
                }
            } else {
                access.tunnel( data, seg, i, middlePositions, baseYArr,
                        slice.isTunnelJunction(i), tunnel -> {
                    if (tunnel.blocked()) {
                        if (tunnel.protectedGap()) {
                            // 确证的结构方块、基岩、方块实体、保留主干或保护区只阻止当前站开挖，记录保护缺口后继续其它洞段，避免对同一缺口反复补建。

                            LOGGER.warn("【隧道站点按保护缺口跳过，跨度仍保持隧道类型】 " + "RoadWeaver tunnel station skipped as PROTECTED_GAP road={} segment={} pos={} action=skip_station span_stays_tunnel",
                                    data != null && data.hasOwnerPair()
                                            ? data.ownerA2dKey() + "->" + data.ownerB2dKey() : "unknown",
                                    i, middle);
                            return;
                        }
                        // 洞段拒建后回落到地表普通路施工。地表方案也失败时保留区块未完成状态，后续补建继续重试，台账不能记录半截隧道完工。

                        BlockPos blockedCenter = seg.middlePos();
                        if (blockedCenter != null) {
                            int surfaceY = access.terrain( blockedCenter.getX(), blockedCenter.getZ());
                            int[] fallbackY = baseYArr != null ? baseYArr : new int[middlePositions.size()];
                            fallbackY[i] = surfaceY;
                            LOGGER.warn("【隧道施工被拒，本段按既有规则转为地表切坡】 " + "RoadWeaver tunnel rejected; falling back to surface-cut build road={} segment={} pos={} y={} reason=see_blocked_tunnel_section",
                                    data != null && data.hasOwnerPair()
                                            ? data.ownerA2dKey() + "->" + data.ownerB2dKey() : "unknown",
                                    i, blockedCenter, surfaceY);
                            SegmentPaver.SegmentGrade fallbackGrade = access.grade( seg, i, middlePositions, fallbackY, false,
                                    spanMasks.preserveGradeAt(i), null);
                            boolean paved = access.pave(new SegmentPaver.PaveRequest(data, seg, i, middlePositions,
                                    fallbackY, fallbackGrade, roadType, materials, slabMaterials, random, cfg,
                                    refusals, false, false, null));
                            if (!paved) {
                                // T-24: 记录拒绝,缺口轮次会把连续失败站落为
                                // PROTECTED_GAP 并停止该 chunk 的重试循环。
                                if (refusals.containsKey(i)) constructionRefused[i] = true;
                                completed[0] = false;
                            }
                            return;
                        }
                        completed[0] = false;
                        return;
                    }
                    SegmentPaver.SegmentGrade grade = access.grade( seg, i, middlePositions, baseYArr, tunnel.active(),
                            spanMasks.preserveGradeAt(i), null);
                    boolean paved = access.pave(new SegmentPaver.PaveRequest(data, seg, i, middlePositions, baseYArr, grade,
                            roadType, materials, slabMaterials, random, cfg, refusals,
                            tunnel.portal(), tunnel.portal() && !tunnel.scenic(), null));
                    if (!paved) {
                        if (refusals.containsKey(i)) constructionRefused[i] = true;
                        completed[0] = false;
                        // 铺面或净空预检失败时跳过洞壳，避免孤立洞口、平台和断路。

                        return;
                    }
                    access.apply(tunnel, null);
                }, null);

                if (cfg.roadAppearance().roadSignsEnabled()) {
                    access.bankSign(
                            decorations,
                            averaged,
                            next,
                            prev,
                            roadWidth,
                            skipSegments,
                            i);
                }
            }

            // 桥段使用专属护栏灯笼，避免普通路灯重复生成或落到水下。

            // T-24: 施工拒绝站不放路灯 —— 失败站没有任何路面,路灯会插进
            // 村庄/地形里(用户观察点 -523,144,-263 的密集路灯即来源于此)。
            if (centerOwned && !spanMasks.directCrossingAt(i) && !isBridge[i]
                    && !spanMasks.tunnelAt(i)
                    && !(constructionRefused != null && i < constructionRefused.length && constructionRefused[i])) {
                // 里程按全路站序共享；仍只给本站读取当前配置，以保持装饰和拒绝分支的顺序。
                int lampInterval = Math.max(1, cfg.lampInterval());
                access.decorate(new DecorationPlanner.PlacementRequest(
                        decorations,
                        averaged,
                        segmentIndex,
                        next,
                        prev,
                        middlePositions,
                        roadWidth,
                        random,
                        buildFrame.stationSpacing().nearestToMultiple(segmentIndex, lampInterval),
                        lampInterval,
                        (roadType == 0 ? DecorationPlanner.Mode.ARTIFICIAL : DecorationPlanner.Mode.NATURAL)));
            }
        }
        for(int i=0;i<constructionRefused.length;i++)if(constructionRefused[i])state.refuse(i);
        if(!completed[0])state.fail();
        return completed[0];
    }
    private static boolean contains(ChunkPos chunk,BlockPos pos){
        return pos.getX()>=chunk.getMinBlockX() && pos.getX()<=chunk.getMaxBlockX()
                && pos.getZ()>=chunk.getMinBlockZ() && pos.getZ()<=chunk.getMaxBlockZ();
    }
}
