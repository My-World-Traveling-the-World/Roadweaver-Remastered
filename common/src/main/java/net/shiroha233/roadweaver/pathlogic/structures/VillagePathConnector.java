/* 文件职责：把村界外的普通路平接到同村模板中已确认的土径。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.function.IntBinaryOperator;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;

/** 沿村界法线只探一个区块。两端独立尝试，任一侧受阻都保留已经定稿的部分。 */
public final class VillagePathConnector {
    private static final int SEARCH_DISTANCE = 16;

    private VillagePathConnector() {}

    public static RoadData connect(RoadData road, StructureConnection connection, boolean fixedEnd,
                                   PlanningSnapshot snapshot, IntBinaryOperator surface, CulvertPlanner.Probe water,
                                   Predicate<RoadData> acceptable) {
        if (snapshot.endpointOwners().isEmpty()) return road;
        var terrain = new Approach(snapshot, surface, water);
        RoadData result = terrain.extend(road, connection, true, acceptable);
        return fixedEnd ? result : terrain.extend(result, connection, false, acceptable);
    }

    private record Approach(PlanningSnapshot snapshot, IntBinaryOperator surface, CulvertPlanner.Probe water) {
        RoadData extend(RoadData road, StructureConnection connection, boolean start, Predicate<RoadData> acceptable) {
            int index = start ? 0 : road.roadSegmentList().size() - 1;
            var entry = road.roadSegmentList().get(index).middlePos().atY(road.targetY().get(index));
            var village = snapshot.approachVillage(connection, entry, start);
            var bounds = PlanningSnapshot.aggregateStructureBox(village);
            if (bounds == null) return road;
            int dx = Math.clamp(entry.getX(), bounds.minX(), bounds.maxX()) - entry.getX();
            int dz = Math.clamp(entry.getZ(), bounds.minZ(), bounds.maxZ()) - entry.getZ();
            if (Math.abs(dx) + Math.abs(dz) != 1 || ConstructionSpanMasks.of(road, 0).fixedGradeAt(index)) return road;

            int radius = road.width() / 2;
            int distance = pathDistance(village, entry, dx, dz, radius);
            if (distance < 2) return road;
            var strips = new ArrayList<RoadSegmentPlacement>();
            for (int step = 1; step < distance; step++) {
                var center = entry.offset(dx * step, 0, dz * step);
                // 外肩遇障碍或干地高差时就地收边，中心三列必须连续，窄路保留原宽。
                if (blocked(center, false) || !dryAndLevel(center)) return road;
                var cells = new ArrayList<BlockPos>();
                cells.add(center.atY(0));
                for (int side = -1; side <= 1; side += 2) {
                    for (int offset = 1; offset <= radius; offset++) {
                        var cell = center.offset(-dz * offset * side, 0, dx * offset * side);
                        if (blocked(cell, false)) {
                            if (offset == 1) return road;
                            break;
                        }
                        if (!dry(cell)) return road;
                        if (!level(cell)) {
                            if (offset == 1) return road;
                            break;
                        }
                        cells.add(cell.atY(0));
                    }
                }
                strips.add(new RoadSegmentPlacement(center, cells));
            }
            // 村道可偏在路幅一侧。只有最后一排确实铺到了相邻列，才算接通。
            for (var cell : strips.getLast().positions()) {
                var target = cell.atY(entry.getY()).offset(dx, 0, dz);
                if (!isPath(village, target.below()) || blocked(target, true) || !dryAndLevel(target)) continue;
                RoadData candidate = splice(road, index, strips);
                return candidate != road && acceptable.test(candidate) ? candidate : road;
            }
            return road;
        }

        private boolean blocked(BlockPos station, boolean existingPath) {
            int x = station.getX(), z = station.getZ(), y = station.getY();
            // 站高是铺面上方第一格。只在目标土径处放行原有地板，接驳带连同地板逐列检查。
            return snapshot.findConstructionCollision(x, z, y - StructureAvoidanceService.CONSTRUCTION_BELOW,
                    y + StructureAvoidanceService.CONSTRUCTION_ABOVE, existingPath ? y : y - 1) != null;
        }

        private boolean dryAndLevel(BlockPos station) {
            return dry(station) && level(station);
        }

        private boolean dry(BlockPos station) {
            var column = water.at(station.getX(), station.getZ());
            return column.available() && !column.water();
        }

        private boolean level(BlockPos station) {
            return surface.applyAsInt(station.getX(), station.getZ()) == station.getY();
        }
    }

    private static int pathDistance(List<OwnedStructureBox> village, BlockPos entry, int dx, int dz, int radius) {
        for (int distance = 1; distance <= SEARCH_DISTANCE; distance++) {
            var floor = entry.offset(dx * distance, -1, dz * distance);
            for (int offset = -radius; offset <= radius; offset++) {
                if (isPath(village, floor.offset(-dz * offset, 0, dx * offset))) return distance;
            }
        }
        return 0;
    }

    private static boolean isPath(List<OwnedStructureBox> village, BlockPos floor) {
        for (var piece : village) {
            if (piece.box().isInside(floor) && piece.occupancy() != null
                    && piece.occupancy().isVillagePath(floor.getX(), floor.getY(), floor.getZ())) return true;
        }
        return false;
    }

    private static RoadData splice(RoadData road, int index, List<RoadSegmentPlacement> strips) {
        var added = new HashSet<BlockPos>();
        for (var strip : strips) added.addAll(strip.positions());
        var segments = new ArrayList<>(road.roadSegmentList());
        // 原端点圆头可能已覆盖前两排草地。把重合列交给新站，其他站占用时放弃接驳。
        for (int i = 0; i < segments.size(); i++) {
            var segment = segments.get(i);
            if (segment.positions().stream().noneMatch(pos -> added.contains(pos.atY(0)))) continue;
            if (i != index) return road;
            var remaining = segment.positions().stream().filter(pos -> !added.contains(pos.atY(0))).toList();
            segments.set(i, new RoadSegmentPlacement(segment.middlePos(), remaining,
                    segment.steepGrade(), segment.openTunnelSide()));
        }
        var heights = new ArrayList<>(road.targetY());
        int insertion = index == 0 ? 0 : segments.size();
        segments.addAll(insertion, index == 0 ? strips.reversed() : strips);
        heights.addAll(insertion, Collections.nCopies(strips.size(), heights.get(index)));
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                segments, road.spans(), heights, road.ownerA2dKey(), road.ownerB2dKey());
    }
}
