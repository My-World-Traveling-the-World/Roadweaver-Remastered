/* 文件职责：把村界外的普通路平接到同村模板中已确认的土径。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.function.IntBinaryOperator;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.shiroha233.roadweaver.core.constants.GradeCap;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;

/** 沿村界法线只探一个区块。两端独立尝试，任一侧受阻都保留已经定稿的部分。 */
public final class VillagePathConnector {
    private static final int SEARCH_DISTANCE = 16;

    private VillagePathConnector() {}

    /** 随地形投影的村道有时比模板记录高一格。施工只认端点村庄在原标高的实块。 */
    public static boolean hasVillageFoundation(ServerLevel level, RoadData road, BlockPos floor) {
        if (level == null || road == null || !road.hasOwnerPair()) return false;
        long chunk = ChunkPos.asLong(floor);
        var owners = EndpointOwnerResolver.endpointOwnersForRoad(level, road);
        if (owners.isEmpty()) return false;
        var entry = StructureAvoidanceCache.CHUNK_BBOX_CACHE.get(chunk);
        var snapshot = StructureAvoidanceCache.PLANNING_SNAPSHOTS.get(StructureAvoidanceService.routeKey(level, road));
        var prepared = entry != null && entry.ready ? entry.boxes : List.<OwnedStructureBox>of();
        var planned = snapshot == null ? List.<OwnedStructureBox>of() : snapshot.boxesByChunk().getOrDefault(chunk, List.of());
        // 施工块和规划快照可能各持有一部分结构。任一方确认同格有建筑，都不能把它当作村道。
        boolean found = false;
        for (var pieces : List.of(prepared, planned)) {
            for (var piece : pieces) {
                if (piece.occupancy() == null || !piece.intersectsSolid(
                        floor.getX(), floor.getZ(), floor.getY(), floor.getY())) continue;
                if (piece.owner() == null || !owners.contains(piece.owner())
                        || !StructureAvoidanceService.isVillageStructure(piece.owner().structureId())
                        || !piece.occupancy().isVillagePaving(floor)) return false;
                found = true;
            }
        }
        return found;
    }

    public static RoadData connect(RoadData road, StructureConnection connection, boolean fixedEnd,
                                   PlanningSnapshot snapshot, IntBinaryOperator surface, CulvertPlanner.Probe water,
                                   Predicate<RoadData> acceptable) {
        if (snapshot.endpointOwners().isEmpty()) return road;
        var terrain = new Approach(snapshot, surface, water);
        RoadData result = terrain.connectEnd(road, connection, true, acceptable);
        return fixedEnd ? result : terrain.connectEnd(result, connection, false, acceptable);
    }

    private record Approach(PlanningSnapshot snapshot, IntBinaryOperator surface, CulvertPlanner.Probe water) {
        RoadData connectEnd(RoadData road, StructureConnection connection, boolean start, Predicate<RoadData> acceptable) {
            // 短路两村可能相邻。先用原端点确定村庄归属，再从安全边界测距，不能在退站时换村。
            int index = start ? 0 : road.roadSegmentList().size() - 1;
            var original = road.roadSegmentList().get(index).middlePos().atY(road.targetY().get(index));
            var village = snapshot.approachVillage(connection, original, start);
            if (village.isEmpty()) return road;
            var base = road.withoutTerminalGap(start, "building-protection", SEARCH_DISTANCE);
            var candidate = extend(base, village, start, base != road, acceptable);
            // 缩短的试接底稿不能单独交付。必须实际接上模板土径并通过整路验收。
            return candidate == base ? road : candidate;
        }

        RoadData extend(RoadData road, List<OwnedStructureBox> village, boolean start,
                boolean replacingGap, Predicate<RoadData> acceptable) {
            int index = start ? 0 : road.roadSegmentList().size() - 1;
            var entry = road.roadSegmentList().get(index).middlePos().atY(road.targetY().get(index));
            var bounds = PlanningSnapshot.villageApproachBox(village, entry);
            if (bounds == null) return road;
            int dx = Math.clamp(entry.getX(), bounds.minX(), bounds.maxX()) - entry.getX();
            int dz = Math.clamp(entry.getZ(), bounds.minZ(), bounds.maxZ()) - entry.getZ();
            int distance = Math.abs(dx) + Math.abs(dz);
            if (distance < 1 || distance > SEARCH_DISTANCE || (dx != 0 && dz != 0)
                    || ConstructionSpanMasks.of(road, 0).fixedGradeAt(index)) return road;
            dx = Integer.signum(dx);
            dz = Integer.signum(dz);

            int radius = road.width() / 2;
            VillagePath path = villagePath(village, entry, dx, dz, radius);
            if (path == null || path.distance() < 2) return road;
            var strips = new ArrayList<RoadSegmentPlacement>();
            var terrainHeights = new ArrayList<Integer>();
            for (int step = 1; step < path.distance(); step++) {
                var center = entry.offset(dx * step, 0, dz * step);
                int terrainY = surface.applyAsInt(center.getX(), center.getZ());
                if (terrainY == Integer.MIN_VALUE || blocked(center.atY(terrainY), false) || !dry(center)) return road;
                var cells = new ArrayList<BlockPos>();
                cells.add(center.atY(0));
                for (int side = -1; side <= 1; side += 2) {
                    for (int offset = 1; offset <= radius; offset++) {
                        var cell = center.offset(-dz * offset * side, 0, dx * offset * side);
                        int shoulderY = surface.applyAsInt(cell.getX(), cell.getZ());
                        if (shoulderY == Integer.MIN_VALUE) return road;
                        if (blocked(cell.atY(shoulderY), false)) {
                            if (offset == 1) return road;
                            break;
                        }
                        if (!dry(cell)) return road;
                        if (shoulderY != terrainY) {
                            if (offset == 1) return road;
                            break;
                        }
                        cells.add(cell.atY(0));
                    }
                }
                strips.add(new RoadSegmentPlacement(center, cells));
                terrainHeights.add(terrainY);
            }
            if (replacingGap && ProtectedGapEvaluator.approachHitsWall(strips, path.floor())) return road;
            // 村道可偏在路幅一侧。只有最后一排确实铺到了相邻列，才算接通。
            for (var cell : strips.getLast().positions()) {
                var target = cell.atY(path.targetY()).offset(dx, 0, dz);
                if (!path.floor().equals(target.below()) || blocked(target, true) || !dry(target)) continue;
                var surfaceProfile = new ArrayList<>(terrainHeights);
                surfaceProfile.set(surfaceProfile.size() - 1, path.targetY());
                RoadData candidate = accepted(road, index, strips, surfaceProfile, acceptable);
                if (candidate != road) return candidate;
                var rampProfile = rampProfile(entry.getY(), path.targetY(), strips.size());
                if (!rampProfile.equals(surfaceProfile)) {
                    candidate = accepted(road, index, strips, rampProfile, acceptable);
                    if (candidate != road) return candidate;
                }
            }
            return road;
        }

        private boolean blocked(BlockPos station, boolean existingPath) {
            int x = station.getX(), z = station.getZ(), y = station.getY();
            // 站高是铺面上方第一格。只在目标土径处放行原有地板，接驳带连同地板逐列检查。
            return snapshot.findConstructionCollision(x, z, y - StructureAvoidanceService.CONSTRUCTION_BELOW,
                    PlanningSnapshot.villageClearanceTop(y), existingPath ? y : y - 1) != null;
        }

        private boolean dry(BlockPos station) {
            var column = water.at(station.getX(), station.getZ());
            return column.available() && !column.water();
        }

        private RoadData accepted(RoadData road, int index, List<RoadSegmentPlacement> strips,
                                  List<Integer> heights, Predicate<RoadData> acceptable) {
            RoadData candidate = splice(road, index, strips, heights);
            return candidate != road && acceptable.test(candidate) ? candidate : road;
        }
    }

    private record VillagePath(int distance, int targetY, BlockPos floor) {}

    private static VillagePath villagePath(List<OwnedStructureBox> village, BlockPos entry,
                                           int dx, int dz, int radius) {
        var mode = GradeCap.current();
        for (int distance = 1; distance <= SEARCH_DISTANCE; distance++) {
            int maxRise = GradeCap.maxRise(distance - 1, mode);
            for (int offset = -radius; offset <= radius; offset++) {
                for (int rise = 0; rise <= maxRise; rise++) {
                    int[] heights = rise == 0
                            ? new int[]{entry.getY() - 1}
                            : new int[]{entry.getY() - 1 + rise, entry.getY() - 1 - rise};
                    for (int floorY : heights) {
                        var floor = entry.offset(dx * distance, floorY - entry.getY(), dz * distance)
                                .offset(-dz * offset, 0, dx * offset);
                        if (isPath(village, floor)) return new VillagePath(distance, floorY + 1, floor);
                    }
                }
            }
        }
        return null;
    }

    private static List<Integer> rampProfile(int startY, int endY, int stations) {
        int difference = endY - startY;
        int distance = Math.max(1, stations);
        var profile = new ArrayList<Integer>(stations);
        for (int station = 1; station <= stations; station++) {
            int rise = (int) ((long) Math.abs(difference) * station / distance);
            profile.add(startY + Integer.signum(difference) * rise);
        }
        return profile;
    }

    private static boolean isPath(List<OwnedStructureBox> village, BlockPos floor) {
        for (var piece : village) {
            if (PlanningSnapshot.insideXZ(piece.box(), floor.getX(), floor.getZ()) && piece.occupancy() != null
                    && piece.occupancy().isVillagePath(floor.getX(), floor.getY(), floor.getZ())) return true;
        }
        return false;
    }

    private static RoadData splice(RoadData road, int index, List<RoadSegmentPlacement> strips,
                                   List<Integer> stripHeights) {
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
        if (index == 0) {
            segments.addAll(insertion, strips.reversed());
            heights.addAll(insertion, stripHeights.reversed());
        } else {
            segments.addAll(insertion, strips);
            heights.addAll(insertion, stripHeights);
        }
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                segments, road.spans(), heights, road.ownerA2dKey(), road.ownerB2dKey());
    }
}
