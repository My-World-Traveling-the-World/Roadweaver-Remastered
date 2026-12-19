/* 文件职责：从施工铺面和桥头踏步导出地图使用的半格中心线。 */
package net.shiroha233.roadweaver.map;

import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.SlabBlock;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.map.snapshot.MapRoadSurface;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegment;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver;

/** 只读冻结道路，不加载区块。自然路的群系用材尚未落块时显示计划半砖形状。 */
final class RoadMapSurfaceGeometry {
    record Point(BlockPos position, MapRoadSurface surface) {}
    private final RoadData road;
    private final ConstructionSpanMasks.Masks masks;
    private final List<BlockPos> centers;
    private final int[] profile;
    private final SegmentPaver.PavementMode mode;
    private final BridgeSegment bridges;
    private final boolean hasSlabs;

    RoadMapSurfaceGeometry(RoadData road) {
        this.road = road;
        masks = RoadMapGeometry.constructionMasks(road);
        centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        profile = new int[centers.size()];
        boolean[] bridge = new boolean[centers.size()];
        boolean hasBridge = false;
        for (int i = 0; i < centers.size(); i++) {
            profile[i] = i < road.targetY().size() ? road.targetY().get(i) : centers.get(i).getY();
            bridge[i] = masks.preserveGradeAt(i) && !masks.directCrossingAt(i);
            hasBridge |= bridge[i];
        }
        mode = SegmentPaver.pavementMode(road);
        hasSlabs = road.roadType() == 1 || road.slabMaterials().stream().anyMatch(s -> s.getBlock() instanceof SlabBlock);
        bridges = hasBridge ? new BridgeSegment(bridge, road.roadSegmentList(), profile) : null;
    }

    Point point(int station) {
        BlockPos center = centers.get(station);
        MapRoadSurface.Kind kind = masks.tunnelAt(station) ? MapRoadSurface.Kind.TUNNEL
                : masks.preserveGradeAt(station) ? MapRoadSurface.Kind.BRIDGE : MapRoadSurface.Kind.ROAD;
        int halfY = profile[station] * 2;
        var line = bridges == null ? null : bridges.getLine(station);
        if (line != null) {
            center = line.mapRoadPosition(center);
            halfY = line.roadDeckHeight(center.getX(), center.getZ(), profile[station]) * 2;
            for (var tread : bridges.gradePavements(station)) {
                if (sameColumn(tread.deck(), center)) {
                    halfY = tread.deck().getY() * 2 + (tread.halfStep() ? 1 : 2);
                    break;
                }
            }
        } else {
            long closest = Long.MAX_VALUE;
            int top = Integer.MIN_VALUE;
            // 直接复用斜列、洞内接坡与普通路的铺面枚举，地图不另猜一遍半砖站号。
            for (var cell : SegmentPaver.plannedPavementGeometry(road, station, centers, profile, masks,
                    masks.tunnelAt(station), mode)) {
                if (cell.material() == SegmentPaver.PavementMaterial.BASE_FALLBACK && hasSlabs
                        || cell.material() == SegmentPaver.PavementMaterial.BOTTOM_SLAB && !hasSlabs) continue;
                long dx = (long) cell.position().getX() - center.getX();
                long dz = (long) cell.position().getZ() - center.getZ();
                long distance = dx * dx + dz * dz;
                int feet = cell.position().getY() * 2
                        + (cell.material() == SegmentPaver.PavementMaterial.BOTTOM_SLAB
                        || cell.material() == SegmentPaver.PavementMaterial.SLAB_CHOICE && hasSlabs ? 1 : 2);
                if (distance < closest) { closest = distance; top = feet; }
                else if (distance == closest) top = Math.max(top, feet);
            }
            if (top != Integer.MIN_VALUE) halfY = top;
        }
        return new Point(new BlockPos(center.getX(), Math.floorDiv(halfY, 2), center.getZ()),
                MapRoadSurface.of(kind, (halfY & 1) != 0));
    }

    private static boolean sameColumn(BlockPos a, BlockPos b) {
        return a.getX() == b.getX() && a.getZ() == b.getZ();
    }
}
