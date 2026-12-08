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
import net.shiroha233.roadweaver.util.TaskFailures;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * 完整连接失败后，尝试把远离既有道路的一端接到半径内的有效站点，生成较短接入段。与共享端点复用互补。
 */
public final class ExistingRoadAttachment {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    /** 端点已经落在路上（横向距离不超过这个值）就不需要为它生成接入段。 */
    private static final int ON_ROAD_EPSILON = RoadConstants.ROAD_SNAP_THRESHOLD;
    /** 接入段短于这个长度时视为「已经连通」，不再生成以免产生碎路。 */
    private static final int MIN_ATTACH_LENGTH = 32;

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

        List<RoadData> roads;
        try {
            roads = RoadShardStorage.queryRect(level, minX, minZ, maxX, maxZ);
        } catch (Throwable couldNotQuery) {
            TaskFailures.rethrowIfCancelledOrFatal(couldNotQuery);
            LOGGER.debug("【既有道路挂接查询失败】 " + "RoadWeaver attachment query failed", couldNotQuery);
            return null;
        }
        return find(original, maxRadius, roads);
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
                if (mask.protectedGapAt(i) || mask.networkReuseAt(i)) continue;
                RoadSegmentPlacement segment = segments.get(i);
                if (segment == null) continue;
                BlockPos station = segment.middlePos();
                if (station == null) continue;
                int distFrom = horizontalDistance(station, from);
                if (distFrom <= maxRadius && distFrom < bestFromDist) {
                    bestFromDist = distFrom;
                    bestFrom = station;
                }
                int distTo = horizontalDistance(station, to);
                if (distTo <= maxRadius && distTo < bestToDist) {
                    bestToDist = distTo;
                    bestTo = station;
                }
            }
        }

        int originalLength = horizontalDistance(from, to);
        StructureConnection attached = null;
        if (bestFrom != null && bestFromDist > ON_ROAD_EPSILON
                && shouldAttach(bestFromDist, bestToDist, bestFromDist, originalLength)) {
            attached = new StructureConnection(from, bestFrom, ConnectionStatus.PLANNED);
        }
        if (bestTo != null && bestToDist > ON_ROAD_EPSILON
                && shouldAttach(bestFromDist, bestToDist, bestToDist, originalLength)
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

    /**
     * 改接是否值得的纯决策（不碰世界状态，便于逐条钉住边界）。
     *
     * @param fromDist     起点到最近道路站点的横向距离；{@code Integer.MAX_VALUE} 表示搜索半径内没有
     * @param toDist       终点到最近道路站点的横向距离
     * @param attachLength 改接后两端之间的横向距离
     * @param originalLength 改接前两端之间的横向距离
     */
    static boolean shouldAttach(int fromDist, int toDist, int attachLength, int originalLength) {
        boolean fromOnRoad = fromDist <= ON_ROAD_EPSILON;
        boolean toOnRoad = toDist <= ON_ROAD_EPSILON;
        // 两端都已在路上 = 这条连接本质已连通，生成 0 长度碎路没有意义
        if (fromOnRoad && toOnRoad) return false;
        // 一个接入点都没有
        if (fromDist == Integer.MAX_VALUE && toDist == Integer.MAX_VALUE) return false;
        // 太短的接入段会变成碎路
        if (attachLength < MIN_ATTACH_LENGTH) return false;
        // 改接后反而更长：等于拿两个更远的点去绕，得不偿失
        if (attachLength >= originalLength) return false;
        return true;
    }

    private static int horizontalDistance(BlockPos a, BlockPos b) {
        if (a == null || b == null) return Integer.MAX_VALUE;
        return Math.max(Math.abs(a.getX() - b.getX()), Math.abs(a.getZ() - b.getZ()));
    }
}
