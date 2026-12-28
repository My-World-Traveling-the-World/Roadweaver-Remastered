/* 文件职责：枚举桥站的模板、程序桥、支撑、桥墩和水下玻璃壳层，沿用施工顺序。 */
package net.shiroha233.roadweaver.pathlogic.construction;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.decoration.system.AboveColumnClearer;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeConstructionWater;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeCrossSection;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeRangeCalculator;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegment;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegmentPlannerNew;
import net.shiroha233.roadweaver.pathlogic.bridge.ScenicBridgeShell;
import net.shiroha233.roadweaver.pathlogic.structures.PlanningSnapshot;
import net.shiroha233.roadweaver.util.Line;

import static net.shiroha233.roadweaver.pathlogic.construction.RoadConstructionVolumePlanner.*;

/** 一次整路枚举共享几何和配置，访问者返回 false 时立即停止后续施工体积及墩探测。 */
final class BridgeConstructionVolumes {
    private static final int BRIDGE_BODY_PERIOD = 7;
    private static final int BRIDGE_SUPPORT_PHASE = 3;

    /** 与普通路和隧道枚举共用同一份站序及定稿高程，不重新推导桥范围。 */
    record Geometry(List<RoadSegmentPlacement> segments, List<BlockPos> centers, int[] profile,
                    BridgeRangeCalculator.RangeResult ranges, BridgeSegment bridge) {}

    /** 横断面映射完成后供支撑、路缘和侧净空共用，投影方向与真实施工一致。 */
    private record CrossSection(List<BlockPos> positions, BlockPos previous, BlockPos next, int[] range) {
        int projection(BlockPos position) {
            return BridgeCrossSection.projection(position, previous, next);
        }
    }

    private final Geometry geometry;
    private final Context context;
    private final VolumeVisitor visitor;
    private final TemplatePierSweeps pierSweeps;
    private final BridgeConstructionWater bridgeWater;

    BridgeConstructionVolumes(Geometry geometry, Context context, VolumeVisitor visitor,
                              Consumer<ColumnVolume> templatePierAudit, BridgeConstructionWater bridgeWater) {
        this.geometry = geometry;
        this.context = context;
        this.visitor = visitor;
        this.pierSweeps = templatePierAudit == null ? null : new TemplatePierSweeps(context, templatePierAudit);
        this.bridgeWater = bridgeWater;
    }

    boolean visit(int index, PlanningSnapshot snapshot) {
        var segment = geometry.segments().get(index);
        var middle = geometry.centers().get(index);
        var previous = geometry.centers().get(Math.max(0, index - 2));
        var line = geometry.bridge().getLine(index);
        // 只验建筑时先查平面范围。远离结构的桥站无需取生成器原始列来区分水廊和干桥。
        if (snapshot != null && pierSweeps == null && context.templateBridgeProvider() instanceof ProjectedTemplates
                && !nearStructure(snapshot, index, line, previous, middle, segment)) return true;
        int deckY = geometry.profile()[index];
        if (bridgeWater != null && BridgeSegment.submerged(segment, line, deckY, bridgeWater)) {
            // 确认淹没时施工走完整水廊，保护终验也检查外侧玻璃，并跳过模板和桥墩。
            return visitScenicBridge(index, segment, line, previous);
        }
        if (!visitLandingPavement(index)) return false;
        TemplateBridgePlan templatePlan = line == null ? TemplateBridgePlan.none()
                : context.templateBridgeProvider().plan(new BridgeStation(
                        line, segment, middle, previous, deckY, geometry.bridge().isLanding(index)));
        LongOpenHashSet templateChunks = null;
        if (templatePlan != null && !templatePlan.blocks().isEmpty()
                && geometry.bridge().drySpan(index, geometry.segments(), bridgeWater)) {
            templateChunks = new LongOpenHashSet();
            for (BlockPos block : templatePlan.blocks()) {
                if (!visitor.visit(new ColumnVolume(index, Kind.BRIDGE_TEMPLATE,
                        block.getX(), block.getZ(), block.getY(), block.getY()))) return false;
                templateChunks.add(ChunkPos.asLong(block));
            }
            if (!visitTemplateHeadroom(index, line, segment, templateChunks)) return false;
            if (pierSweeps != null) pierSweeps.visit(line, templateChunks, deckY, index);
        }
        // 模板跨站由中心区块持有时，网络入口仍按站遍历，不能跳过非中心区块的程序桥/保护体积。
        var positions = line == null ? segment.positions() : line.mapRoadPositions(segment.positions());
        if (positions == null || positions.isEmpty()) return true;
        int deckBlockY = deckY - 1;
        if (!visitDeck(index, positions, deckBlockY, templateChunks)) return false;
        var next = geometry.centers().get(Math.min(geometry.centers().size() - 1, index + 2));
        if (line != null && line.isCurved()) {
            previous = line.mapRoadPosition(previous);
            next = line.mapRoadPosition(next);
        }
        var section = new CrossSection(positions, previous, next, BridgeCrossSection.projectionRange(
                new RoadSegmentPlacement(segment.middlePos(), positions), previous, next));
        // 桥外侧削坡可在保护前截停，不纳入决定整路能否施工的必要体积。
        return visitSupports(index, section, templateChunks)
                && visitEdges(index, section, templateChunks)
                && (coveredByTemplate(templateChunks, middle) || visitPier(index, line, middle));
    }

    /** 模板沿原弦投影。程序桥、玻璃外壳及桥墩随弯线偏移，桥口补板还有自己的落脚列。 */
    private boolean nearStructure(PlanningSnapshot snapshot, int index, Line line, BlockPos previous,
                                  BlockPos middle, RoadSegmentPlacement segment) {
        var sanctuaries = context.sanctuaries();
        if (snapshot.boxesByChunk().isEmpty() && !sanctuaries.hasBounds()) return false;
        var bounds = BridgeSegmentPlannerNew.ProjectionBounds.around(previous, middle);
        // 长弯桥的模板按原弦投影，甲板和玻璃按弯线展开。二者间的空地不属于桥站。
        if (sanctuaries.intersects(bounds.minX(), bounds.minZ(), bounds.maxX(), bounds.maxZ())) return true;
        if (snapshot.mayIntersectConstruction(bounds.minX(), bounds.minZ(), bounds.maxX(), bounds.maxZ(),
                Integer.MIN_VALUE, Integer.MAX_VALUE)) return true;
        var pier = line == null ? middle : line.mapRoadPosition(middle);
        int reach = Math.max(0, context.config().bridgePierWidth() - 1);
        int minX = pier.getX() - reach, minZ = pier.getZ() - reach;
        int maxX = pier.getX() + reach, maxZ = pier.getZ() + reach;
        var deck = line == null ? segment.positions() : line.mapRoadPositions(segment.positions());
        for (var column : deck) {
            minX = Math.min(minX, column.getX() - ScenicBridgeShell.SIDE_REACH);
            minZ = Math.min(minZ, column.getZ() - ScenicBridgeShell.SIDE_REACH);
            maxX = Math.max(maxX, column.getX() + ScenicBridgeShell.SIDE_REACH);
            maxZ = Math.max(maxZ, column.getZ() + ScenicBridgeShell.SIDE_REACH);
        }
        if (sanctuaries.intersects(minX, minZ, maxX, maxZ)
                || snapshot.mayIntersectConstruction(minX, minZ, maxX, maxZ, Integer.MIN_VALUE, Integer.MAX_VALUE)) return true;
        for (var pavement : geometry.bridge().gradePavements(index)) {
            if (context.mayIntersect(snapshot, pavement.deck(), Integer.MIN_VALUE, Integer.MAX_VALUE)) return true;
        }
        return false;
    }

    private boolean visitLandingPavement(int index) {
        int headroom = AboveColumnClearer.bridgeHeadroom(context.config());
        for (var pavement : geometry.bridge().gradePavements(index)) {
            var deck = pavement.deck();
            int bottom = deck.getY() - (pavement.halfStep() ? 1 : 0);
            // 桥口最后写的半砖和支撑也进入结构校验，即使模板已经覆盖本区块。
            if (!visitor.visit(new ColumnVolume(index, Kind.BRIDGE_DECK, deck.getX(), deck.getZ(),
                    bottom, deck.getY() + headroom))
                    || !visitFallingCap(visitor, index, Kind.BRIDGE_FALLING_CAP,
                            deck.getX(), deck.getZ(), deck.getY() + 1, headroom)) return false;
        }
        return true;
    }

    private boolean visitTemplateHeadroom(int index, Line line, RoadSegmentPlacement segment, LongOpenHashSet chunks) {
        // 只检查模板实际接受区块的路幅，不把原弦或拒建区块算入模板净空。
        var columns = line.mapRoadPositions(segment.positions());
        if (columns == null) return true;
        int headroom = AboveColumnClearer.bridgeHeadroom(context.config());
        for (BlockPos column : columns) {
            if (column == null || !chunks.contains(ChunkPos.asLong(column))) continue;
            int x = column.getX(), z = column.getZ();
            int deckY = line.roadDeckHeight(x, z, geometry.profile()[index]);
            if (!visitor.visit(new ColumnVolume(index, Kind.BRIDGE_HEADROOM, x, z, deckY, deckY + headroom - 1))
                    || !visitFallingCap(visitor, index, Kind.BRIDGE_FALLING_CAP, x, z, deckY, headroom)) return false;
        }
        return true;
    }

    private boolean visitDeck(int index, List<BlockPos> positions, int deckBlockY, LongOpenHashSet templateChunks) {
        int clearHeight = AboveColumnClearer.bridgeHeadroom(context.config());
        for (BlockPos position : positions) {
            if (position == null || coveredByTemplate(templateChunks, position)) continue;
            if (!visitor.visit(new ColumnVolume(index, Kind.BRIDGE_DECK,
                    position.getX(), position.getZ(), deckBlockY, deckBlockY + clearHeight))
                    || !visitFallingCap(visitor, index, Kind.BRIDGE_FALLING_CAP,
                            position.getX(), position.getZ(), deckBlockY + 1, clearHeight)) return false;
        }
        return true;
    }

    private boolean visitSupports(int index, CrossSection section, LongOpenHashSet templateChunks) {
        if (Math.floorMod(index, BRIDGE_BODY_PERIOD) != BRIDGE_SUPPORT_PHASE) return true;
        int deckBlockY = geometry.profile()[index] - 1;
        for (BlockPos position : section.positions()) {
            if (coveredByTemplate(templateChunks, position)) continue;
            int slot = BridgeCrossSection.widthSlot(section.projection(position), section.range());
            if (slot != 1 && slot != 4) continue;
            int terrain = context.foundation().sample(position.getX(), position.getZ());
            for (int depth = 1; depth <= 3; depth++) {
                int y = deckBlockY - depth;
                if (y < terrain) break;
                if (!visitor.visit(new ColumnVolume(index, Kind.BRIDGE_SUPPORT,
                        position.getX(), position.getZ(), y, y))) return false;
            }
        }
        return true;
    }

    private boolean visitEdges(int index, CrossSection section, LongOpenHashSet templateChunks) {
        for (int[] range : geometry.ranges().mergedRanges()) {
            if (range != null && range.length >= 2 && index >= range[0] && index <= range[1]) {
                if (index == range[0] || index == range[1]) return true;
                break;
            }
        }
        if (section.range()[0] == section.range()[1]) return true;
        for (BlockPos position : section.positions()) {
            if (coveredByTemplate(templateChunks, position)) continue;
            int projection = section.projection(position);
            if (projection != section.range()[0] && projection != section.range()[1]) continue;
            int y = geometry.profile()[index];
            if (!visitor.visit(new ColumnVolume(index, Kind.BRIDGE_DECK, position.getX(), position.getZ(), y, y))) return false;
        }
        return true;
    }

    private boolean visitPier(int index, Line line, BlockPos middle) {
        int maxHeight = Math.max(0, context.config().bridgePierMaxHeight());
        int interval = Math.max(3, context.config().bridgePierInterval());
        int segmentIndex = Math.max(0, Math.min(geometry.segments().size() - 2, index));
        if (maxHeight <= 0 || segmentIndex % interval != 0) return true;
        var center = line == null ? middle : line.mapRoadPosition(middle);
        int width = context.watercourse().isWatercourse(center.getX(), center.getZ())
                ? 1 : Math.max(1, context.config().bridgePierWidth());
        int half = Math.max(0, width - 1);
        for (int dx = -half; dx <= half; dx++) {
            for (int dz = -half; dz <= half; dz++) {
                int x = center.getX() + dx, z = center.getZ() + dz;
                int top = geometry.profile()[index] - 2;
                int bottom = Math.max(context.foundation().sample(x, z), top - maxHeight + 1);
                if (bottom <= top && !visitor.visit(new ColumnVolume(index, Kind.BRIDGE_PIER, x, z, bottom, top))) return false;
            }
        }
        return true;
    }

    private boolean visitScenicBridge(int index, RoadSegmentPlacement segment, Line line, BlockPos previous) {
        boolean curved = line != null && line.isCurved();
        var deck = curved ? line.mapRoadPositions(segment.positions()) : segment.positions();
        int deckY = geometry.profile()[index] - 1;
        int clearHeight = AboveColumnClearer.bridgeHeadroom(context.config());
        // 水廊不跳过任何模板区块，甲板和玻璃壳层均属于本次真实施工。
        if (!visitDeck(index, deck, deckY, null)) return false;
        var next = geometry.centers().get(Math.min(geometry.centers().size() - 1, index + 2));
        return ScenicBridgeShell.visit(deck, curved ? line.mapRoadPosition(previous) : previous,
                curved ? line.mapRoadPosition(next) : next, deckY, clearHeight,
                (column, bottom, top) -> visitor.visit(new ColumnVolume(index, Kind.BRIDGE_GLASS,
                        column.getX(), column.getZ(), bottom, top)));
    }

    private static boolean coveredByTemplate(LongOpenHashSet chunks, BlockPos position) {
        return chunks != null && chunks.contains(ChunkPos.asLong(position));
    }

    private record PierSweep(Line line, long chunk, int deckY) {}

    /** 同一跨度、区块和桥面高度只观察一次可选模板墩，不把探测结果当作固定墩长。 */
    private static final class TemplatePierSweeps {
        private final Set<PierSweep> visited = new HashSet<>();
        private final Consumer<ColumnVolume> audit;
        private final int interval;
        private final int depth;
        private final int minBuildY;

        TemplatePierSweeps(Context context, Consumer<ColumnVolume> audit) {
            this.audit = audit;
            interval = context.config().bridge().pierInterval();
            depth = context.config().bridge().pierMaxHeight();
            minBuildY = context.level() == null ? Integer.MIN_VALUE : context.level().getMinBuildHeight();
        }

        void visit(Line line, LongOpenHashSet chunks, int deckY, int index) {
            int bottom = BridgeSegmentPlannerNew.templatePierBottomY(deckY, depth, minBuildY);
            int top = deckY - 2;
            if (bottom > top) return;
            for (long chunk : chunks) {
                if (!visited.add(new PierSweep(line, chunk, deckY))) continue;
                BridgeSegmentPlannerNew.visitTemplatePierColumns(line, new ChunkPos(chunk), interval,
                        (x, z) -> audit.accept(new ColumnVolume(index, Kind.BRIDGE_PIER, x, z, bottom, top)));
            }
        }
    }
}
