/* 文件职责：结构端点的归属推断 —— 判断哪个结构「属于」这条路的两端。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import net.minecraft.world.level.ChunkPos;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.core.registries.Registries;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import java.util.Collection;
import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;


/**
 * 依据端点登记身份识别可接入的结构，并保留其他结构的避让。
 * <p>登记坐标按二维匹配，先保留其所有者，再查实际建筑盒中的同标识归属、
 * 同族替代和附近已验证村庄。缺少登记身份时仅使用最后一项推断，等距歧义不予选中。
 */
public final class EndpointOwnerResolver {
    /** 未找到登记身份且附近建筑推断失败的端点累计次数。已登记身份始终保留其所有者键。 */
    private static final java.util.concurrent.atomic.AtomicLong UNRESOLVED_ENDPOINT_OWNERS =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicBoolean UNRESOLVED_WARNED =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    static Set<StructureOwnerKey> endpointOwnersForRoad(ServerLevel level, RoadData road) {
        if (level == null || road == null || !road.hasOwnerPair()) return Set.of();
        RouteKey key = StructureAvoidanceService.routeKey(level, road);
        PlanningSnapshot snapshot = StructureAvoidanceCache.PLANNING_SNAPSHOTS.get(key);
        if (snapshot != null && snapshot != PlanningSnapshot.EMPTY) {
            StructureAvoidanceCache.ROUTE_ENDPOINT_OWNERS.put(key, snapshot.endpointOwners());
            return snapshot.endpointOwners();
        }
        return StructureAvoidanceCache.ROUTE_ENDPOINT_OWNERS.computeIfAbsent(key, ignored -> {
            BlockPos from = PlanningUtils.posFrom2dKey(road.ownerA2dKey());
            BlockPos to = PlanningUtils.posFrom2dKey(road.ownerB2dKey());
            StructureConnection connection = new StructureConnection(from, to);
            return resolveEndpointOwners(
                    connection, StructureFileStorage.getStructureSnapshot(level), Set.of());
        });
    }

    static Set<StructureOwnerKey> resolveEndpointOwners(
            StructureConnection connection,
            StructureFileStorage.StructureSnapshot storageSnapshot,
            Collection<OwnedStructureBox> boxes) {
        if (connection == null) return Set.of();
        List<StructureInfo> infos = storageSnapshot == null || storageSnapshot.locations() == null
                ? List.of()
                : storageSnapshot.locations().structureInfos();
        return resolveEndpointOwnersFromInfos(connection, infos, boxes);
    }

    /** 已知命名结构/村庄端点由身份判定，不因当前快照尚未就绪而变成未知端点。 */
    public static boolean isKnownStructureEndpoint(ServerLevel level, StructureConnection connection, boolean from) {
        if (level == null || connection == null) return false;
        BlockPos endpoint = from ? connection.from() : connection.to();
        if (endpoint == null) return false;
        StructureFileStorage.StructureSnapshot snapshot = StructureFileStorage.getStructureSnapshot(level);
        if (snapshot == null || snapshot.locations() == null) return false;
        for (StructureInfo info : snapshot.locations().structureInfos()) {
            if (info == null || info.pos() == null || !StructureInfo.isKnownId(info.structureId())) continue;
            if (info.pos().getX() == endpoint.getX() && info.pos().getZ() == endpoint.getZ()) return true;
        }
        return false;
    }

    public static boolean isVillageEndpoint(ServerLevel level, StructureConnection connection, boolean from) {
        if (level == null || connection == null) return false;
        BlockPos endpoint = from ? connection.from() : connection.to();
        if (endpoint == null) return false;
        BlockPos spawn = level.getSharedSpawnPos();
        if (spawn != null && spawn.getX() == endpoint.getX() && spawn.getZ() == endpoint.getZ()) {
            return false;
        }
        PlanningSnapshot snapshot = StructureAvoidanceCache.PLANNING_SNAPSHOTS.get(StructureAvoidanceService.routeKey(level, connection));
        if (snapshot == null || snapshot == PlanningSnapshot.EMPTY
                || snapshot.boxes() == null || snapshot.boxes().isEmpty()) return false;
        long maxDistanceSquared = (long) StructureAvoidanceService.ENDPOINT_OWNER_INFERENCE_MATCH_BLOCKS
    * StructureAvoidanceService.ENDPOINT_OWNER_INFERENCE_MATCH_BLOCKS;
        // 先按区块桶取覆盖端点邻域的候选，再以真实盒距离确认村庄归属。
        int reach = StructureAvoidanceService.ENDPOINT_OWNER_INFERENCE_MATCH_BLOCKS;
        List<OwnedStructureBox> candidates = StructureBoxIndex
                .fromChunkBuckets(snapshot.boxesByChunk())
                .query(endpoint.getX() - reach, endpoint.getZ() - reach,
                        endpoint.getX() + reach, endpoint.getZ() + reach);
        for (OwnedStructureBox owned : candidates) {
            if (owned == null || owned.box() == null || owned.owner() == null) continue;
            if (!StructureAvoidanceService.isVillageStructure(owned.owner().structureId())) continue;
            if (StructureAvoidanceService.horizontalDistanceSquared(owned.box(), endpoint) <= maxDistanceSquared) return true;
        }
        return false;
    }

    static Set<StructureOwnerKey> resolveEndpointOwnersFromInfos(
            StructureConnection connection,
            List<StructureInfo> infos,
            Collection<OwnedStructureBox> boxes) {
        if (connection == null) return Set.of();
        Set<StructureOwnerKey> result = new HashSet<>();
        if (infos == null) infos = List.of();
        resolveEndpointOwner(connection.from(), infos, boxes, result);
        resolveEndpointOwner(connection.to(), infos, boxes, result);
        return result.isEmpty() ? Set.of() : Set.copyOf(result);
    }

    static void resolveEndpointOwner(BlockPos endpoint,
                                             List<StructureInfo> infos,
                                             Collection<OwnedStructureBox> boxes,
                                             Set<StructureOwnerKey> result) {
        if (endpoint == null) return;
        StructureInfo identity = null;
        for (StructureInfo info : infos) {
            if (info == null || info.pos() == null || !StructureInfo.isKnownId(info.structureId())) continue;
            if (info.pos().getX() == endpoint.getX() && info.pos().getZ() == endpoint.getZ()) {
                identity = info;
                break;
            }
        }
        if (identity == null) {
            InferredEndpointOwner inferred = inferNearbyEndpointOwner(endpoint, boxes);
            if (inferred != null) {
                result.add(inferred.owner());
                StructureAvoidanceService.LOGGER.info("【从附近已确认建筑推断端点归属】 " + "RoadWeaver inferred endpoint owner from nearby verified building endpoint={} owner={} distance={}",
                        endpoint, inferred.owner(), Math.sqrt(inferred.distanceSquared()));
                return;
            }
            // 未登记且附近推断失败的端点不取得结构豁免，计数供归属诊断使用。
            noteUnresolvedEndpointOwner(endpoint);
            return;
        }
        StructureOwnerKey expected = new StructureOwnerKey(
                ChunkPos.asLong(identity.pos().getX() >> 4, identity.pos().getZ() >> 4),
                identity.structureId());
        // 选中端点允许接入自己的道路；所有者仍按起始区块与注册标识精确区分，邻近同类建筑继续受保护。

        result.add(expected);
        if (boxes == null || boxes.isEmpty()) {
            return;
        }
        for (OwnedStructureBox owned : boxes) {
            if (owned != null && expected.equals(owned.owner())) return;
        }
        var matching = PlanningSnapshot.aggregateByOwner(boxes, owner -> true);
        StructureOwnerKey unique = null;
        for (Map.Entry<StructureOwnerKey, BoundingBox> entry : matching.entrySet()) {
            if (!identity.structureId().equals(entry.getKey().structureId())) continue;
            if (!StructureAvoidanceService.containsHorizontal(entry.getValue(), endpoint)) continue;
            if (unique != null && !unique.equals(entry.getKey())) return;
            unique = entry.getKey();
        }
        if (unique != null) {
            result.add(unique);
            return;
        }

        // 地形包可能以命名空间变体替换原版预测村庄，仅在附近同末级族名候选唯一时匹配端点。

        String family = StructureAvoidanceService.endpointStructureFamily(identity.structureId());
        if (family.isEmpty()) return;
        StructureOwnerKey replacement = null;
        long replacementDistance = Long.MAX_VALUE;
        boolean ambiguous = false;
        long maximumDistanceSquared = (long) StructureAvoidanceService.ENDPOINT_REPLACEMENT_MATCH_BLOCKS
    * StructureAvoidanceService.ENDPOINT_REPLACEMENT_MATCH_BLOCKS;
        for (Map.Entry<StructureOwnerKey, BoundingBox> entry : matching.entrySet()) {
            StructureOwnerKey owner = entry.getKey();
            if (owner == null || !family.equals(StructureAvoidanceService.endpointStructureFamily(owner.structureId()))) continue;
            long distance = StructureAvoidanceService.horizontalDistanceSquared(entry.getValue(), endpoint);
            if (distance > maximumDistanceSquared) continue;
            if (distance < replacementDistance) {
                replacement = owner;
                replacementDistance = distance;
                ambiguous = false;
            } else if (distance == replacementDistance && replacement != null && !replacement.equals(owner)) {
                ambiguous = true;
            }
        }
        if (replacement != null && !ambiguous) {
            result.add(replacement);
            if (StructureAvoidanceService.ENDPOINT_OWNER_LOGGED.add(endpoint.toString())) {
                StructureAvoidanceService.LOGGER.info("【端点登记归属与实际建筑不一致，已重新映射】 " + "RoadWeaver remapped selected endpoint owner endpoint={} registered={} actual={} distance={}",
                        endpoint, identity.structureId(), replacement.structureId(), Math.sqrt(replacementDistance));
            }
            return;
        }

        // 结构模板被改名时，仅将紧邻端点且唯一已确认的建筑视为出口，保留远处和歧义候选的保护。

        InferredEndpointOwner inferred = inferNearbyEndpointOwner(endpoint, boxes, matching);
        if (inferred != null) {
            result.add(inferred.owner());
            if (StructureAvoidanceService.ENDPOINT_OWNER_LOGGED.add(endpoint.toString())) {
                StructureAvoidanceService.LOGGER.info("【已推断端点出口所属建筑】 " + "RoadWeaver inferred endpoint exit owner endpoint={} registered={} actual={} distance={}",
                        endpoint, identity.structureId(), inferred.owner().structureId(),
                        Math.sqrt(inferred.distanceSquared()));
            }
            return;
        }
    }

    /** 累计未解析端点，仅首次告警，避免每条路线的重复推断持续刷日志。 */
    private static void noteUnresolvedEndpointOwner(BlockPos endpoint) {
        long n = UNRESOLVED_ENDPOINT_OWNERS.incrementAndGet();
        if (UNRESOLVED_WARNED.compareAndSet(false, true)) {
            StructureAvoidanceService.LOGGER.warn("【端点归属无法解析，目的建筑不再豁免避让；优先检查归属登记】 " + "RoadWeaver could not resolve any owner for endpoint {}"
                            + " — this endpoint's structure loses its exemption, so the road may be"
                            + " blocked by its own destination building. First of possibly many (count={})",
                    endpoint, n);
        }
    }

    /** 读取未登记且附近推断失败的端点累计次数。 */
    public static long unresolvedEndpointOwnerCount() {
        return UNRESOLVED_ENDPOINT_OWNERS.get();
    }

    /** 重置取证计数（测试用）。 */
    static void resetUnresolvedEndpointOwnerCount() {
        UNRESOLVED_ENDPOINT_OWNERS.set(0);
        UNRESOLVED_WARNED.set(false);
    }

    static InferredEndpointOwner inferNearbyEndpointOwner(
            BlockPos endpoint, Collection<OwnedStructureBox> boxes) {
        if (endpoint == null || boxes == null || boxes.isEmpty()) return null;
        return inferNearbyEndpointOwner(endpoint, boxes, PlanningSnapshot.aggregateByOwner(boxes,
                owner -> StructureAvoidanceService.isVillageStructure(owner.structureId())));
    }

    private static InferredEndpointOwner inferNearbyEndpointOwner(BlockPos endpoint,
            Collection<OwnedStructureBox> boxes, Map<StructureOwnerKey, BoundingBox> outerBounds) {
        long maximumDistanceSquared = (long) StructureAvoidanceService.ENDPOINT_OWNER_INFERENCE_MATCH_BLOCKS
                * StructureAvoidanceService.ENDPOINT_OWNER_INFERENCE_MATCH_BLOCKS;
        // 确认实物后的村庄范围只会缩小。先用整座村庄的外包盒排除远处归属，
        // 不能逐片按距离排除，端点可能恰好在两座远房之间。
        Set<StructureOwnerKey> nearby = new HashSet<>();
        for (var entry : outerBounds.entrySet()) {
            if (StructureAvoidanceService.isVillageStructure(entry.getKey().structureId())
                    && StructureAvoidanceService.horizontalDistanceSquared(entry.getValue(), endpoint)
                    <= maximumDistanceSquared) nearby.add(entry.getKey());
        }
        if (nearby.isEmpty()) return null;
        Map<StructureOwnerKey, BoundingBox> merged = new HashMap<>();
        for (OwnedStructureBox owned : boxes) {
            if (owned == null || owned.box() == null || !nearby.contains(owned.owner())) continue;
            if (!WorldgenAvoidance.isVerifiedBuilding(owned)) continue;
            var verified = merged.merge(owned.owner(), owned.box(), StructureAvoidanceService::encapsulate);
            // 已确认部分达到整座村庄外包盒的距离下界后，余下构件不会改变距离。其他村庄仍需核对并列归属。
            if (StructureAvoidanceService.horizontalDistanceSquared(verified, endpoint)
                    == StructureAvoidanceService.horizontalDistanceSquared(outerBounds.get(owned.owner()), endpoint)) {
                nearby.remove(owned.owner());
                if (nearby.isEmpty()) break;
            }
        }
        StructureOwnerKey nearest = null;
        long nearestDistance = Long.MAX_VALUE;
        boolean ambiguous = false;
        for (Map.Entry<StructureOwnerKey, BoundingBox> entry : merged.entrySet()) {
            long distance = StructureAvoidanceService.horizontalDistanceSquared(entry.getValue(), endpoint);
            if (distance > maximumDistanceSquared) continue;
            if (distance < nearestDistance) {
                nearest = entry.getKey();
                nearestDistance = distance;
                ambiguous = false;
            } else if (distance == nearestDistance && nearest != null
                    && !nearest.equals(entry.getKey())) {
                ambiguous = true;
            }
        }
        return nearest == null || ambiguous
                ? null
                : new InferredEndpointOwner(nearest, nearestDistance);
    }

    record InferredEndpointOwner(StructureOwnerKey owner, long distanceSquared) {
    }

    static StructureOwnerKey levelOwner(ServerLevel level, Structure structure, long startChunkKey) {
        String structureId = "unknown";
        if (level != null && structure != null) {
            var registry = level.registryAccess().registryOrThrow(Registries.STRUCTURE);
            var key = registry.getKey(structure);
            if (key != null) structureId = key.toString();
        }
        return new StructureOwnerKey(startChunkKey, structureId);
    }
}
