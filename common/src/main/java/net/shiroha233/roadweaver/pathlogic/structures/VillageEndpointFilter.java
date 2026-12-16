/* 文件职责：过滤村庄包围盒内的未知端点连接，并保留整轮撤销安全阀。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.BiPredicate;
import static net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService.LOGGER;
import static net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService.UNKNOWN_ENDPOINT_FILTER_MAX_PER_ROUND;

/** 世界快照由调用方提供，使过滤结果和安全阀可以脱离区块加载独立验证。 */
final class VillageEndpointFilter {
    private VillageEndpointFilter() {}

    /** 仅核对已验证位点；从村庄建筑推断到的归属不能冒充已知端点。 */
    static EndpointFilterOutcome filter(List<StructureConnection> connections,
                                       List<StructureInfo> knownInfos,
                                       Function<StructureConnection, PlanningSnapshot> snapshots) {
        return filter(connections, knownInfos, snapshots, (endpoint, owner) ->
                new ChunkPos(endpoint).toLong() == owner.startChunkKey());
    }

    static EndpointFilterOutcome filter(List<StructureConnection> connections, List<StructureInfo> knownInfos,
                                       Function<StructureConnection, PlanningSnapshot> snapshots,
                                       BiPredicate<BlockPos, StructureOwnerKey> matchesStart) {
        List<StructureConnection> kept = new ArrayList<>(connections.size());
        List<StructureConnection> filtered = new ArrayList<>();
        // 村内连接不能作为该村唯一的对外通路。
        Set<StructureConnection> villageInternal = new HashSet<>();
        // 无可用快照时不建索引；首次需要判端点时才扫一次结构表，之后只查 X/Z 键。
        VerifiedEndpoints verified = null;
        for (StructureConnection connection : connections) {
            if (connection == null) continue;
            PlanningSnapshot snapshot = snapshots.apply(connection);
            if (snapshot == null || snapshot == PlanningSnapshot.EMPTY) {
                kept.add(connection);
                continue;
            }
            if (verified == null) verified = new VerifiedEndpoints(knownInfos, matchesStart);
            boolean fromUnknown = verified.isUnknown(connection.from());
            boolean toUnknown = verified.isUnknown(connection.to());
            if (fromUnknown == toUnknown) {
                kept.add(connection);
                continue;
            }
            // 大村庄可能横跨多个区块。须单独核验另一端的归属，避免误删邻村来路。
            var unknown = fromUnknown ? connection.from() : connection.to();
            var known = fromUnknown ? connection.to() : connection.from();
            var village = snapshot.villageOwnerAt(unknown.getX(), unknown.getZ());
            if (village == null || !verified.matches(known, village)) {
                kept.add(connection);
                continue;
            }
            filtered.add(connection);
            logFilteredVillageEndpoint(village, unknown, known, connection);
            if (village.equals(snapshot.villageOwnerAt(known.getX(), known.getZ()))) villageInternal.add(connection);
        }
        if (filtered.isEmpty()) {
            return new EndpointFilterOutcome(kept, List.of(), false, "");
        }
        // 安全阀一：一轮过滤太多就整体放弃。
        if (filtered.size() > UNKNOWN_ENDPOINT_FILTER_MAX_PER_ROUND) {
            LOGGER.warn("【本轮过滤比例超限，暂不执行路线过滤】 " + "RoadWeaver route filter held back: threshold exceeded filtered={} kept={} reason=too_many_per_round",
                    filtered.size(), kept.size());
            return new EndpointFilterOutcome(connections, List.of(), true, "too_many_per_round");
        }
        // 安全阀二：过滤后某端点变成 0 连接就整体放弃。村内连接（两端同一村庄盒）
        // 不参与该判定 —— 它本来就不是"这个村庄通往别处的路"。
        if (leavesEndpointWithoutConnection(kept, filtered, villageInternal)) {
            LOGGER.warn("【过滤后端点将失联，暂不执行路线过滤】 " + "RoadWeaver route filter held back: threshold exceeded filtered={} kept={} reason=endpoint_left_without_connection",
                    filtered.size(), kept.size());
            return new EndpointFilterOutcome(connections, List.of(), true, "endpoint_left_without_connection");
        }
        return new EndpointFilterOutcome(kept, List.copyOf(filtered), false, "");
    }

    static void logFilteredVillageEndpoint(StructureOwnerKey village,
                                                   BlockPos unknown,
                                                   BlockPos villageEndpoint,
                                                   StructureConnection connection) {
        LOGGER.info("【未知端点落入所属村庄包围盒，过滤重复连接】 " + "RoadWeaver route filtered: village {} owns endpoint, unknown endpoint inside its box "
                        + "village={} unknown={} connection={}->{}",
                village.structureId(), villageEndpoint, unknown, connection.from(), connection.to());
    }

    /** 每轮独占的位点索引；只存第一条已核验 ID，保持旧线性扫描遇首个匹配即返回的语义。 */
    static final class VerifiedEndpoints {
        private final Map<Long, String> firstIdByPosition = new HashMap<>();
        private final BiPredicate<BlockPos, StructureOwnerKey> matchesStart;

        VerifiedEndpoints(List<StructureInfo> infos) {
            this(infos, (endpoint, owner) -> new ChunkPos(endpoint).toLong() == owner.startChunkKey());
        }

        VerifiedEndpoints(List<StructureInfo> infos, BiPredicate<BlockPos, StructureOwnerKey> matchesStart) {
            this.matchesStart = matchesStart;
            if (infos == null) return;
            for (StructureInfo info : infos) {
                if (info == null || info.pos() == null || !StructureInfo.isKnownId(info.structureId())) continue;
                firstIdByPosition.putIfAbsent(PlanningUtils.pos2dKey(info.pos()), info.structureId());
            }
        }

        boolean isUnknown(BlockPos endpoint) {
            return endpoint != null && !firstIdByPosition.containsKey(PlanningUtils.pos2dKey(endpoint));
        }

        boolean matches(BlockPos endpoint, StructureOwnerKey owner) {
            if (endpoint == null || owner == null) return false;
            return owner.structureId().equals(firstIdByPosition.get(PlanningUtils.pos2dKey(endpoint)))
                    && matchesStart.test(endpoint, owner);
        }
    }

    /** 过滤后是否有端点从"有连接"变成"0 连接"。 */
    static boolean leavesEndpointWithoutConnection(List<StructureConnection> kept,
                                                           List<StructureConnection> filtered,
                                                           Set<StructureConnection> exempt) {
        Map<Long, Integer> keptCounts = new HashMap<>();
        for (StructureConnection connection : kept) {
            if (connection == null) continue;
            keptCounts.merge(PlanningUtils.pos2dKey(connection.from()), 1, Integer::sum);
            keptCounts.merge(PlanningUtils.pos2dKey(connection.to()), 1, Integer::sum);
        }
        for (StructureConnection connection : filtered) {
            if (connection == null) continue;
            if (exempt != null && exempt.contains(connection)) continue;
            for (BlockPos endpoint : List.of(connection.from(), connection.to())) {
                if (endpoint == null) continue;
                if (keptCounts.getOrDefault(PlanningUtils.pos2dKey(endpoint), 0) == 0) return true;
            }
        }
        return false;
    }

}
