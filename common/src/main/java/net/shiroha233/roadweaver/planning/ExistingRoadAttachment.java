/* 文件职责：把「通向村庄的失败连接」改接到「附近已有的道路上」。 */
package net.shiroha233.roadweaver.planning;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * 完整连接失败后，尝试把远离既有道路的一端接到半径内的有效站点，生成接入段。与共享端点复用互补。
 */
public final class ExistingRoadAttachment {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");

    private ExistingRoadAttachment() {
    }

    /**
     * 在给定半径内寻找可接入的已有道路站点。
     *
     * @return 改接后的连接；{@code null} 表示没有可用的接入点（保持原失败状态）
     */
    public static StructureConnection find(ServerLevel level, StructureConnection original, int maxRadius) {
        if (level == null || original == null || maxRadius <= 0) return null;
        BlockPos from = original.from();
        BlockPos to = original.to();
        if (from == null || to == null) return null;

        int minX = Math.min(from.getX(), to.getX()) - maxRadius;
        int minZ = Math.min(from.getZ(), to.getZ()) - maxRadius;
        int maxX = Math.max(from.getX(), to.getX()) + maxRadius;
        int maxZ = Math.max(from.getZ(), to.getZ()) + maxRadius;

        return find(original, maxRadius, RoadShardStorage.queryRect(level, minX, minZ, maxX, maxZ));
    }

    /** 保留尚未接入的原端点，双端均可接入时选择较短的一段；方向沿用原连接。 */
    static StructureConnection find(StructureConnection original, int maxRadius, List<RoadData> roads) {
        if (roads == null || roads.isEmpty()) return null;
        BlockPos from = original.from();
        BlockPos to = original.to();

        BlockPos bestFrom = null;
        int bestFromDist = Integer.MAX_VALUE;
        BlockPos bestTo = null;
        int bestToDist = Integer.MAX_VALUE;

        for (RoadData road : roads) {
            if (road == null) continue;
            List<RoadSegmentPlacement> segments = road.roadSegmentList();
            if (segments == null) continue;
            var mask = ConstructionSpanMasks.of(road, 0);
            for (int i = 0; i < segments.size(); i++) {
                // 桥身、洞身与涵洞没有普通路侧向接坡面，继续找岸上或洞口外的可接站。
                if (mask.protectedGapAt(i) || mask.networkReuseAt(i) || mask.preserveGradeAt(i)
                        || mask.tunnelAt(i) && !mask.junctionAt(i)) continue;
                RoadSegmentPlacement segment = segments.get(i);
                if (segment == null) continue;
                BlockPos station = segment.middlePos();
                if (station == null) continue;
                if (i < road.targetY().size()) station = station.atY(road.targetY().get(i));
                int distFrom = accessDistance(segment, station, from);
                if (distFrom <= maxRadius && distFrom < bestFromDist) {
                    bestFromDist = distFrom;
                    bestFrom = station;
                }
                int distTo = accessDistance(segment, station, to);
                if (distTo <= maxRadius && distTo < bestToDist) {
                    bestToDist = distTo;
                    bestTo = station;
                }
            }
        }

        // 直连已经失败，只对可接入的候选比远近。避免把原连接原样送回生成器。
        StructureConnection attached = null;
        if (bestFrom != null && bestFromDist > 0 && horizontalDistance(bestFrom, to) != 0) {
            attached = new StructureConnection(from, bestFrom, ConnectionStatus.PLANNED);
        }
        if (bestTo != null && bestToDist > 0 && horizontalDistance(bestTo, from) != 0
                && (attached == null || bestToDist < bestFromDist)) {
            attached = new StructureConnection(bestTo, to, ConnectionStatus.PLANNED);
        }
        if (attached == null) return null;
        int attachLength = horizontalDistance(attached.from(), attached.to());
        LOGGER.info("【失败连接尝试挂接既有道路】 " + "RoadWeaver attaching failed connection to existing road: {} -> {} becomes {} -> {} "
                        + "(fromDistance={} toDistance={} attachLength={})",
                from, to, attached.from(), attached.to(), bestFromDist, bestToDist, attachLength);
        return attached;
    }

    /** 吸附半径只用于找邻路。实际占地覆盖端点才视为已接通，平面锚点的 Y=0 不提供层高。 */
    private static int accessDistance(RoadSegmentPlacement segment, BlockPos station, BlockPos endpoint) {
        if (endpoint.getY() == 0 || Math.abs(station.getY() - endpoint.getY()) <= RoadConstants.MAX_HEIGHT_STEP) {
            for (var cell : segment.positions()) {
                if (cell.getX() == endpoint.getX() && cell.getZ() == endpoint.getZ()) return 0;
            }
        }
        int distance = horizontalDistance(station, endpoint);
        return distance < RoadConstants.MIN_ROAD_STATIONS - 1 ? Integer.MAX_VALUE : distance;
    }

    private static int horizontalDistance(BlockPos a, BlockPos b) {
        return Math.max(Math.abs(a.getX() - b.getX()), Math.abs(a.getZ() - b.getZ()));
    }
}
