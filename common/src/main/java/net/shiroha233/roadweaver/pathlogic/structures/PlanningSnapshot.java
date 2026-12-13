/* 文件职责：结构避让的规划快照 —— 哪些结构盒会挡路、哪些端点归属者要豁免。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSets;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService.CONSTRUCTION_ABOVE;
import static net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService.CONSTRUCTION_BELOW;
import static net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService.ENDPOINT_REPLACEMENT_MATCH_BLOCKS;
import static net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService.ENDPOINT_VILLAGE_GROUP_RADIUS_BLOCKS;
import static net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService.containsHorizontal;
import static net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService.intersectsPlanningBand;
import static net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService.isVillageStructure;
import static net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService.horizontalDistanceSquared;
import static net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService.endpointStructureFamily;

/**
 * 结构避让的规划快照。
 *
 * <h2>它是什么</h2>
 * <p>一条路在规划前先把「周围有哪些已验证建筑、哪些属于端点因此要豁免」固化下来，
 * 之后的每次判定都只读这份不可变快照 —— 这样同一条路在整段规划里看到的
 * 结构集合是<b>一致的</b>，不会因为中途区块加载状态变化而前后矛盾。</p>
 *
 * <h2>为什么它必须不可变</h2>
 * <p>规划会跨多个 worker 线程，快照按路线缓存、被多个线程共享。
 * 任何可变字段都会变成数据竞争。</p>
 *
 */
public record PlanningSnapshot(Set<OwnedStructureBox> boxes,
                                 Map<Long, List<OwnedStructureBox>> boxesByChunk,
                                 Set<StructureOwnerKey> endpointOwners,
                                 Set<StructureOwnerKey> forcedVerticalOwners,
                                 Set<PreparedStartKey> resolvedStarts,
                                 LongSet coveredCandidateChunks,
                                 int roadRadius) {
    /** 快照诊断使用道路统一日志分类。 */
    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("roadweaver");

    public static final PlanningSnapshot EMPTY = new PlanningSnapshot(
            Set.of(), Map.of(), Set.of(), Set.of(), Set.of(), LongSets.emptySet(), 0);

    /** 补查覆盖范围而没有新增占地时，BAND 看见的硬障碍与软势没有变化。 */
    public boolean sameRoutingObstacles(PlanningSnapshot other) {
        return this == other || (other != null && roadRadius == other.roadRadius
                && boxes.equals(other.boxes) && endpointOwners.equals(other.endpointOwners)
                && forcedVerticalOwners.equals(other.forcedVerticalOwners));
    }

    static PlanningSnapshot forRoute(StructureConnection connection, Collection<OwnedStructureBox> boxes) {
        return forRoute(connection, boxes, Set.of());
    }

    static PlanningSnapshot forRoute(StructureConnection connection,
                                     Collection<OwnedStructureBox> boxes,
                                     Collection<PreparedStartKey> resolvedStarts) {
        return forRoute(connection, boxes, resolvedStarts, Set.of());
    }

    static PlanningSnapshot forRoute(StructureConnection connection,
                                     Collection<OwnedStructureBox> boxes,
                                     Collection<PreparedStartKey> resolvedStarts,
                                     Collection<Long> coveredCandidateChunks) {
        return forRoute(connection, boxes, resolvedStarts, coveredCandidateChunks, null);
    }

    static PlanningSnapshot forRoute(StructureConnection connection,
                                     Collection<OwnedStructureBox> boxes,
                                     Collection<PreparedStartKey> resolvedStarts,
                                     Collection<Long> coveredCandidateChunks,
                                     Collection<StructureOwnerKey> explicitEndpointOwners) {
        return build(connection, boxes, resolvedStarts, coveredCandidateChunks,
                explicitEndpointOwners, configuredRoadRadius(), null);
    }

    private static int configuredRoadRadius() {
        int width = Math.max(1, ConfigService.routeSettings().roadAppearance().roadWidth());
        // 栅格足迹包含偶数宽度道路的外侧列，桶半径必须与施工口径一致。
        return (int) Math.ceil(width / 2.0D);
    }

    private static PlanningSnapshot build(StructureConnection connection,
                                          Collection<OwnedStructureBox> boxes,
                                          Collection<PreparedStartKey> resolvedStarts,
                                          Collection<Long> coveredCandidateChunks,
                                          Collection<StructureOwnerKey> explicitEndpointOwners,
                                          int roadRadius, PlanningSnapshot reuse) {
        Set<PreparedStartKey> immutableStarts = resolvedStarts == null || resolvedStarts.isEmpty()
                ? Set.of()
                : Set.copyOf(resolvedStarts);
        LongSet immutableCoveredChunks;
        if (coveredCandidateChunks == null || coveredCandidateChunks.isEmpty()) {
            immutableCoveredChunks = LongSets.emptySet();
        } else {
            immutableCoveredChunks = LongSets.unmodifiable(new LongOpenHashSet(coveredCandidateChunks));
        }
        Set<StructureOwnerKey> immutableEndpointOwners = explicitEndpointOwners == null
                ? null
                : explicitEndpointOwners.isEmpty() ? Set.of() : Set.copyOf(explicitEndpointOwners);
        if (boxes == null || boxes.isEmpty()) {
            return new PlanningSnapshot(
                    Set.of(), Map.of(), immutableEndpointOwners == null ? Set.of() : immutableEndpointOwners,
                    Set.of(), immutableStarts, immutableCoveredChunks, roadRadius);
        }
        Set<OwnedStructureBox> immutableBoxes = Set.copyOf(boxes);
        Set<StructureOwnerKey> endpointOwners = immutableEndpointOwners == null
                ? findEndpointOwners(connection, immutableBoxes)
                : immutableEndpointOwners;
        endpointOwners = expandEndpointVillageOwners(connection, immutableBoxes, endpointOwners);
        // 同一批盒可改变端点归属，但归属不参与建桶；首个碰撞有含义，桶内顺序也需相同。
        Map<Long, List<OwnedStructureBox>> byChunk = reuse != null && reuse.roadRadius() == roadRadius
                && sameBoxOrder(immutableBoxes, reuse.boxes())
                ? reuse.boxesByChunk() : indexBoxes(immutableBoxes, roadRadius);
        return new PlanningSnapshot(immutableBoxes, byChunk, endpointOwners, Set.of(),
                immutableStarts, immutableCoveredChunks, roadRadius);
    }

    private static boolean sameBoxOrder(Set<OwnedStructureBox> a, Set<OwnedStructureBox> b) {
        if (a == b) return true;
        if (a.size() != b.size()) return false;
        var previous = b.iterator();
        for (OwnedStructureBox box : a) if (box != previous.next()) return false;
        return true;
    }

    private static Map<Long, List<OwnedStructureBox>> indexBoxes(Set<OwnedStructureBox> boxes, int roadRadius) {
        // 结构局修会查询十格前方净空，建桶须覆盖该实际查询半径。
        int indexedRadius = Math.max(10, roadRadius);
        Map<Long, List<OwnedStructureBox>> mutable = new HashMap<>();
        for (OwnedStructureBox owned : boxes) {
            if (owned == null || owned.box() == null) continue;
            BoundingBox box = owned.box();
            for (int cx = (box.minX() - indexedRadius) >> 4;
                 cx <= (box.maxX() + indexedRadius) >> 4; cx++) {
                for (int cz = (box.minZ() - indexedRadius) >> 4;
                     cz <= (box.maxZ() + indexedRadius) >> 4; cz++) {
                    mutable.computeIfAbsent(ChunkPos.asLong(cx, cz), ignored -> new ArrayList<>()).add(owned);
                }
            }
        }
        Map<Long, List<OwnedStructureBox>> immutable = new HashMap<>();
        for (Map.Entry<Long, List<OwnedStructureBox>> entry : mutable.entrySet()) {
            immutable.put(entry.getKey(), List.copyOf(entry.getValue()));
        }
        return Map.copyOf(immutable);
    }

    static PlanningSnapshot merge(StructureConnection connection,
                                   PlanningSnapshot previous,
                                   Collection<OwnedStructureBox> added,
                                   Collection<PreparedStartKey> addedStarts,
                                   Collection<Long> addedCoveredChunks) {
        return merge(connection, previous, added, addedStarts, addedCoveredChunks, null);
    }

    static PlanningSnapshot merge(StructureConnection connection,
                                   PlanningSnapshot previous,
                                   Collection<OwnedStructureBox> added,
                                   Collection<PreparedStartKey> addedStarts,
                                   Collection<Long> addedCoveredChunks,
                                   Collection<StructureOwnerKey> explicitEndpointOwners) {
        if (previous == null || previous == EMPTY || previous.boxes().isEmpty()) {
            Set<PreparedStartKey> starts = new HashSet<>();
            if (previous != null) starts.addAll(previous.resolvedStarts());
            if (addedStarts != null) starts.addAll(addedStarts);
            LongSet coveredChunks = new LongOpenHashSet();
            if (previous != null) coveredChunks.addAll(previous.coveredCandidateChunks());
            if (addedCoveredChunks != null) {
                for (long chunk : addedCoveredChunks) coveredChunks.add(chunk);
            }
            PlanningSnapshot created = forRoute(
                    connection, added, starts, coveredChunks, explicitEndpointOwners);
            if (previous != null && !previous.forcedVerticalOwners().isEmpty()) {
                return created.withForcedVerticalOwners(previous.forcedVerticalOwners());
            }
            return created;
        }
        boolean boxesUnchanged = added == null || added.isEmpty() || previous.boxes().containsAll(added);
        boolean startsUnchanged = addedStarts == null || addedStarts.isEmpty()
                || previous.resolvedStarts().containsAll(addedStarts);
        boolean coveredChunksUnchanged = addedCoveredChunks == null || addedCoveredChunks.isEmpty()
                || previous.coveredCandidateChunks().containsAll(addedCoveredChunks);
        boolean endpointOwnersUnchanged = explicitEndpointOwners == null
                || previous.endpointOwners().equals(Set.copyOf(explicitEndpointOwners));
        int roadRadius = configuredRoadRadius();
        // 配置路宽变化即使没解析出新结构，也会改变哪些近邻列必须参与保护。
        if (boxesUnchanged && startsUnchanged && coveredChunksUnchanged && endpointOwnersUnchanged
                && previous.roadRadius() == roadRadius) {
            return previous;
        }
        Set<OwnedStructureBox> merged = new HashSet<>(previous.boxes());
        if (added != null) merged.addAll(added);
        Set<PreparedStartKey> mergedStarts = new HashSet<>(previous.resolvedStarts());
        if (addedStarts != null) mergedStarts.addAll(addedStarts);
        LongSet mergedCoveredChunks = new LongOpenHashSet(previous.coveredCandidateChunks());
        if (addedCoveredChunks != null) {
            for (long chunk : addedCoveredChunks) mergedCoveredChunks.add(chunk);
        }
        PlanningSnapshot result = build(connection, merged, mergedStarts, mergedCoveredChunks,
                explicitEndpointOwners, roadRadius, boxesUnchanged ? previous : null);
        return result.withForcedVerticalOwners(previous.forcedVerticalOwners());
    }

    boolean blocks(BlockPos pos) {
        return blocks(pos, roadRadius);
    }

    boolean blocksFootprint(BlockPos pos) {
        return blocks(pos, 0);
    }

    /** 仅确认端点实物建筑的平面占用。 */
    boolean blocksEndpointBuildingFootprint(BlockPos pos) {
        if (pos == null) return false;
        return endpointObstacle(pos.getX(), pos.getZ(), pos.getY()) != null;
    }

    boolean blocksSegmentFootprint(RoadSegmentPlacement segment) {
        if (segment == null) return false;
        BlockPos center = segment.middlePos();
        if (segment.positions() != null && !segment.positions().isEmpty()) {
            for (BlockPos footprint : segment.positions()) {
                if (footprint == null) continue;
                BlockPos constructionPos = center == null
                        ? footprint
                        : new BlockPos(footprint.getX(), center.getY(), footprint.getZ());
                if (blocksFootprint(constructionPos)) return true;
            }
            return false;
        }
        return center != null && blocks(center);
    }

    boolean blocksEndpointBuildingSegmentFootprint(RoadSegmentPlacement segment) {
        if (segment == null) return false;
        BlockPos center = segment.middlePos();
        if (segment.positions() != null && !segment.positions().isEmpty()) {
            for (BlockPos footprint : segment.positions()) {
                if (footprint == null) continue;
                int y = center == null ? footprint.getY() : center.getY();
                if (endpointObstacle(footprint.getX(), footprint.getZ(), y) != null) return true;
            }
            return false;
        }
        return center != null && blocksEndpointBuildingFootprint(center);
    }

    boolean hasUnresolvedSegmentFootprint(RoadSegmentPlacement segment) {
        if (segment == null) return false;
        BlockPos center = segment.middlePos();
        if (segment.positions() != null && !segment.positions().isEmpty()) {
            for (BlockPos footprint : segment.positions()) {
                if (footprint == null) continue;
                BlockPos constructionPos = center == null
                        ? footprint
                        : new BlockPos(footprint.getX(), center.getY(), footprint.getZ());
                if (hasUnresolvedBlock(constructionPos)) return true;
            }
            return false;
        }
        return center != null && hasUnresolvedBlock(center);
    }

    boolean hasUnresolvedBlock(BlockPos pos) {
        if (pos == null) return false;
        int minY = pos.getY() - CONSTRUCTION_BELOW;
        int maxY = pos.getY() + CONSTRUCTION_ABOVE;
        OwnedStructureBox owned = findCollision(pos.getX(), pos.getZ(), minY, maxY, 0);
        return owned != null && "fallback-box".equals(owned.occupancyKind());
    }

    boolean blocks(BlockPos pos, int horizontalRadius) {
        if (pos == null) return false;
        int minY = pos.getY() - CONSTRUCTION_BELOW;
        int maxY = pos.getY() + CONSTRUCTION_ABOVE;
        return findBuildingCollision(pos.getX(), pos.getZ(), minY, maxY, horizontalRadius) != null;
    }

    /** 村庄群聚合盒判定（端点结构豁免）。 */
    boolean blocksCluster(int x, int z, int minY, int maxY, int horizontalRadius) {
        Map<StructureOwnerKey, BoundingBox> clusters = ObstacleJudge.clusterBoxes(this);
        if (clusters.isEmpty()) return false;
        int radius = Math.max(0, horizontalRadius);
        for (BoundingBox box : clusters.values()) {
            if (box.maxX() < x - radius || box.minX() > x + radius) continue;
            if (box.maxZ() < z - radius || box.minZ() > z + radius) continue;
            if (box.maxY() < minY || box.minY() > maxY) continue;
            return true;
        }
        return false;
    }

    public OwnedStructureBox findCollision(int x, int z, int minY, int maxY) {
        return findCollision(x, z, minY, maxY, 0);
    }

    public OwnedStructureBox findFallingCapCollision(int x, int z, int minY, int maxY) {
        if (boxesByChunk.isEmpty() || minY > maxY) return null;
        List<OwnedStructureBox> candidates = boxesByChunk.get(ChunkPos.asLong(x >> 4, z >> 4));
        if (candidates == null || candidates.isEmpty()) return null;
        // 只扫与本列相交的结构高度。端点的实心块也会停止清理，因此仍算进区间。
        int first = 0, last = 0;
        boolean overlaps = false;
        for (OwnedStructureBox owned : candidates) {
            BoundingBox box = owned == null ? null : owned.box();
            if (box == null || x < box.minX() || x > box.maxX()
                    || z < box.minZ() || z > box.maxZ() || minY > box.maxY() || maxY < box.minY()) continue;
            int from = Math.max(minY, box.minY()), to = Math.min(maxY, box.maxY());
            first = overlaps ? Math.min(first, from) : from;
            last = overlaps ? Math.max(last, to) : to;
            overlaps = true;
        }
        if (!overlaps) return null;
        for (int y = first; y <= last; y++) {
            boolean solidStop = false;
            for (OwnedStructureBox owned : candidates) {
                if (owned == null) continue;
                FallingCapOccupancy occupancy = owned.fallingCapOccupancyAt(x, y, z);
                if (ownsEndpoint(owned.owner())) {
                    // 端点结构虽允许修改，未挖除实块仍会阻挡运行期落柱扫描。

                    solidStop |= occupancy == FallingCapOccupancy.SOLID;
                    continue;
                }
                if (occupancy == FallingCapOccupancy.REMOVABLE) return owned;
                solidStop |= occupancy == FallingCapOccupancy.SOLID;
            }
            if (solidStop) return null;
            if (y == Integer.MAX_VALUE) break;
        }
        return null;
    }

    OwnedStructureBox findCollision(int x, int z, int minY, int maxY, int horizontalRadius) {
        return findCollision(x, z, minY, maxY, horizontalRadius, false, minY);
    }

    /** 定稿和施工均保护端点村庄建筑。普通路接上已有路面，桥隧按完整工程体积查询。 */
    public OwnedStructureBox findConstructionCollision(int x, int z, int minY, int maxY, int villageMinY) {
        return findCollision(x, z, minY, maxY, 0, true, villageMinY);
    }

    private OwnedStructureBox findCollision(int x, int z, int minY, int maxY, int horizontalRadius,
                                            boolean construction, int villageMinY) {
        if (boxesByChunk.isEmpty()) return null;
        List<OwnedStructureBox> candidates = boxesByChunk.get(ChunkPos.asLong(x >> 4, z >> 4));
        if (candidates == null || candidates.isEmpty()) return null;
        for (OwnedStructureBox owned : candidates) {
            if (owned == null) continue;
            if (ownsEndpoint(owned.owner())) {
                if (construction && villageMinY <= maxY && isVillageStructure(owned.owner().structureId())
                        && owned.intersectsSolid(x, z, villageMinY, maxY)) return owned;
                continue;
            }
            if (forcedVerticalOwners.contains(owned.owner())) {
                // 强制竖向障碍阻挡与建筑盒相交的高度带；完全从基础下方通过的隧道仍按普通高度重叠判定。

                BoundingBox box = owned.box();
                if (box != null && maxY >= box.minY()
                        && owned.intersects(x, z, box.minY(), box.maxY(), horizontalRadius)) {
                    return owned;
                }
            } else if (intersectsPlanningBand(owned, x, z, minY, maxY, horizontalRadius)) {
                return owned;
            }
        }
        return null;
    }

    OwnedStructureBox findBuildingCollision(int x, int z, int minY, int maxY,
                                                     int horizontalRadius) {
        if (boxesByChunk.isEmpty()) return null;
        List<OwnedStructureBox> candidates = boxesByChunk.get(ChunkPos.asLong(x >> 4, z >> 4));
        if (candidates == null || candidates.isEmpty()) return null;
        for (OwnedStructureBox owned : candidates) {
            if (ownsEndpoint(owned.owner())) continue;
            if (forcedVerticalOwners.contains(owned.owner())) {
                // 与碰撞查询一致，建筑下方的隧道按高度带重叠判定。

                BoundingBox box = owned.box();
                if (box != null && maxY >= box.minY()
                        && owned.intersects(x, z, box.minY(), box.maxY(), horizontalRadius)
                        && WorldgenAvoidance.isVerifiedBuilding(owned)) return owned;
            } else if (intersectsPlanningBand(owned, x, z, minY, maxY, horizontalRadius)
                    && WorldgenAvoidance.isVerifiedBuilding(owned)) {
                return owned;
            }
        }
        return null;
    }

    private OwnedStructureBox endpointObstacle(int x, int z, int surfaceY) {
        if (boxesByChunk.isEmpty()) return null;
        List<OwnedStructureBox> candidates = boxesByChunk.get(ChunkPos.asLong(x >> 4, z >> 4));
        if (candidates == null || candidates.isEmpty()) return null;
        for (OwnedStructureBox owned : candidates) {
            // 包围盒不相交时，没必要触发真实模板占用的惰性解码。
            if (!ownsEndpoint(owned.owner())) continue;
            // 站高是第一格空气，墙脚可能就在这一格。村道路面位于下一格。
            if (isVillageStructure(owned.owner().structureId())) {
                if (owned.intersectsSolid(x, z, surfaceY, surfaceY + CONSTRUCTION_ABOVE)) return owned;
            } else if (intersectsPlanningBand(owned, x, z, surfaceY - CONSTRUCTION_BELOW, surfaceY + CONSTRUCTION_ABOVE, 0)
                    && WorldgenAvoidance.isVerifiedBuilding(owned)) return owned;
        }
        return null;
    }

    boolean ownsEndpoint(StructureOwnerKey owner) {
        return owner != null && endpointOwners.contains(owner);
    }

    /**
     * 端点 XZ 是否落在快照里任意结构（含建筑片）盒的 XZ 范围内。
     * 供规划前过滤使用：不涉及 Y 与施工高度带，只回答"这个坐标是不是
     * 处在某个已解析结构的水平范围里"。
     */
    boolean insideAnyStructureBox(int x, int z) {
        if (boxesByChunk.isEmpty()) return false;
        List<OwnedStructureBox> candidates = boxesByChunk.get(ChunkPos.asLong(x >> 4, z >> 4));
        if (candidates == null || candidates.isEmpty()) return false;
        for (OwnedStructureBox owned : candidates) {
            if (owned == null || owned.box() == null) continue;
            if (insideXZ(owned.box(), x, z)) return true;
        }
        return false;
    }

    /**
     * 端点 XZ 所属的村庄 owner（聚合该村庄全部建筑片盒后判定 XZ 包含）。
     * 同一点落在多个村庄聚合盒内时返回 null（歧义，不参与过滤）。
     */
    StructureOwnerKey villageOwnerAt(int x, int z) {
        Map<StructureOwnerKey, BoundingBox> aggregate = new HashMap<>();
        // 村庄广场可能没有建筑片盒，归属判断使用同村全部片盒的聚合范围。
        for (OwnedStructureBox owned : boxes) {
            if (owned == null || owned.owner() == null || owned.box() == null) continue;
            if (!isVillageStructure(owned.owner().structureId())) continue;
            aggregate.merge(owned.owner(), owned.box(), StructureAvoidanceService::encapsulate);
        }
        StructureOwnerKey unique = null;
        for (Map.Entry<StructureOwnerKey, BoundingBox> entry : aggregate.entrySet()) {
            if (!insideXZ(entry.getValue(), x, z)) continue;
            if (unique != null && !unique.equals(entry.getKey())) return null;
            unique = entry.getKey();
        }
        return unique;
    }

    String describeCollision(BlockPos pos) {
        if (pos == null) return "position=null";
        int minY = pos.getY() - CONSTRUCTION_BELOW;
        int maxY = pos.getY() + CONSTRUCTION_ABOVE;
        OwnedStructureBox owned = findCollision(pos.getX(), pos.getZ(), minY, maxY, roadRadius);
        if (owned == null) {
            return "position=" + pos + " collision=none endpointOwners=" + endpointOwners.size();
        }
        BoundingBox box = owned.box();
        String boxText = box == null ? "null" : "["
                + box.minX() + "," + box.minY() + "," + box.minZ() + " -> "
                + box.maxX() + "," + box.maxY() + "," + box.maxZ() + "]";
        return "position=" + pos + " band=" + minY + ".." + maxY
                + " owner=" + owned.owner() + " box=" + boxText
                + " occupancy=" + owned.occupancyKind()
                + " endpointOwner=" + ownsEndpoint(owned.owner());
    }

    String describeCollision(BlockPos from, BlockPos to) {
        if (from == null || to == null) return "edge=" + from + " -> " + to;
        double distance = Math.hypot(to.getX() - from.getX(), to.getZ() - from.getZ());
        int samples = Math.max(1, (int) Math.ceil(distance));
        for (int i = 0; i <= samples; i++) {
            double t = i / (double) samples;
            BlockPos sample = new BlockPos(
                    (int) Math.round(from.getX() + (to.getX() - from.getX()) * t),
                    (int) Math.round(from.getY() + (to.getY() - from.getY()) * t),
                    (int) Math.round(from.getZ() + (to.getZ() - from.getZ()) * t));
            int minY = sample.getY() - CONSTRUCTION_BELOW;
            int maxY = sample.getY() + CONSTRUCTION_ABOVE;
            if (findCollision(sample.getX(), sample.getZ(), minY, maxY, roadRadius) != null) {
                return "edge=" + from + " -> " + to + " " + describeCollision(sample);
            }
        }
        return "edge=" + from + " -> " + to + " collision=none endpointOwners=" + endpointOwners.size();
    }

    List<RoadSegmentPlacement> stopAtVillageBuilding(StructureConnection connection,
                                                     List<RoadSegmentPlacement> segments) {
        if (connection == null || segments == null || segments.size() < 3
                || endpointOwners.isEmpty() || boxes.isEmpty()) return segments;
        BlockPos firstCenter = segments.getFirst().middlePos();
        BlockPos lastCenter = segments.getLast().middlePos();
        List<OwnedStructureBox> firstVillage = approachVillage(connection, firstCenter, true);
        List<OwnedStructureBox> lastVillage = approachVillage(connection, lastCenter, false);

        // 两端落在离开结构整体包围盒的首站，避免道路深入村庄中心形成穿山洞或大面积整地。

        int first = firstOutsideVillageBox(segments, firstVillage, true);
        int last = firstOutsideVillageBox(segments, lastVillage, false);
        VillageBuildingCollision firstCollision = null;
        VillageBuildingCollision lastCollision = null;
        // 优先在结构边界接路，仅在路径始终未离开包围盒时回退到首个实物建筑。

        if (first < 0) {
            firstCollision = firstVillageBuildingCollision(
                    segments, 0, 1, firstVillage);
            first = firstCollision == null ? 0 : firstCollision.segmentIndex() + 1;
        }
        if (last < 0) {
            lastCollision = firstVillageBuildingCollision(
                    segments, segments.size() - 1, -1, lastVillage);
            last = lastCollision == null
                    ? segments.size() - 1 : lastCollision.segmentIndex() - 1;
        }

        if (first == 0 && last == segments.size() - 1) return trimVillageShoulders(segments);
        if (first < 0 || last >= segments.size() || last - first + 1 < 2) {
            LOGGER.warn("【村庄接近段裁切后无安全道路】 " + "RoadWeaver village building approach left no safe road connection={}->{} "
                            + "firstCollision={} lastCollision={}",
                    connection.from(), connection.to(), firstCollision, lastCollision);
            return null;
        }
        List<RoadSegmentPlacement> clipped = List.copyOf(segments.subList(first, last + 1));
        LOGGER.info("【道路已落在建筑边界并裁除侵入段】 " + "RoadWeaver landed at structure boundary connection={}->{} segments={} -> {} "
                        + "first={} last={} firstBuildingCollision={} lastBuildingCollision={}",
                connection.from(), connection.to(), segments.size(), clipped.size(),
                first, last, firstCollision, lastCollision);
        return trimVillageShoulders(clipped);
    }

    /** 村界外的圆头和斜向路肩仍会伸入建筑。只收窄触楼列，中心受阻时交给端点裁站。 */
    private List<RoadSegmentPlacement> trimVillageShoulders(List<RoadSegmentPlacement> segments) {
        if (endpointOwners.stream().noneMatch(owner -> isVillageStructure(owner.structureId()))) return segments;
        List<RoadSegmentPlacement> result = null;
        for (int i = 0; i < segments.size(); i++) {
            var station = segments.get(i);
            var center = station.middlePos();
            if (center == null || station.positions() == null || station.positions().size() < 2) continue;
            if (!boxesByChunk.containsKey(ChunkPos.asLong(center))) continue;
            if (!blocksEndpointBuildingSegmentFootprint(station) || blocksEndpointBuildingFootprint(center)) continue;
            var kept = station.positions().stream().filter(column -> {
                if (column == null) return true;
                var hit = endpointObstacle(column.getX(), column.getZ(), center.getY());
                return hit == null || !isVillageStructure(hit.owner().structureId());
            }).toList();
            if (kept.isEmpty() || kept.size() == station.positions().size()) continue;
            if (result == null) result = new ArrayList<>(segments);
            result.set(i, new RoadSegmentPlacement(center, kept, station.steepGrade(), station.openTunnelSide()));
        }
        return result == null ? segments : List.copyOf(result);
    }

    BoundingBox villageApproachBox(StructureConnection connection, BlockPos position, boolean fromStart) {
        return aggregateStructureBox(approachVillage(connection, position, fromStart));
    }

    /** 短连接的村口可能更靠近对端。优先匹配紧邻的村界，重叠或离界时沿用原锚点距离。 */
    List<OwnedStructureBox> approachVillage(StructureConnection connection, BlockPos position, boolean fromStart) {
        var nearest = closestEndpoint(connection, position, fromStart);
        if (nearest == null) return List.of();
        var primary = endpointVillageBoxes(nearest);
        if (horizontalDistanceSquared(nearest, position) == 0) return primary;
        var other = nearest.equals(connection.from()) ? connection.to() : connection.from();
        var alternate = endpointVillageBoxes(other);
        var alternativeBox = aggregateStructureBox(alternate);
        long distance = StructureAvoidanceService.horizontalDistanceSquared(alternativeBox, position);
        if (distance <= 2 && distance < StructureAvoidanceService.horizontalDistanceSquared(
                aggregateStructureBox(primary), position)) return alternate;
        return primary;
    }

    BoundingBox villageBoundaryAt(BlockPos endpoint) {
        var village = endpointVillageBoxes(endpoint);
        return village.isEmpty() ? null : aggregateStructureBox(village);
    }

    int firstOutsideVillageBox(List<RoadSegmentPlacement> segments,
                                       List<OwnedStructureBox> village,
                                       boolean fromStart) {
        if (segments == null || village == null || village.isEmpty()) return -1;
        BoundingBox box = aggregateStructureBox(village);
        if (box == null) return -1;
        if (fromStart) {
            for (int i = 0; i < segments.size(); i++) {
                BlockPos pos = segments.get(i).middlePos();
                if (pos != null && !insideXZ(box, pos.getX(), pos.getZ())) return i;
            }
        } else {
            for (int i = segments.size() - 1; i >= 0; i--) {
                BlockPos pos = segments.get(i).middlePos();
                if (pos != null && !insideXZ(box, pos.getX(), pos.getZ())) return i;
            }
        }
        return -1;
    }

    static boolean insideXZ(BoundingBox box, int x, int z) {
        return box != null && x >= box.minX() && x <= box.maxX()
                && z >= box.minZ() && z <= box.maxZ();
    }

    /** 途经村庄按中心线的水平位置裁切，端点村庄由村界接入处理。 */
    boolean[] passThroughVillageGapMask(List<BlockPos> points) {
        boolean[] mask = new boolean[points == null ? 0 : points.size()];
        try {
            if (!ConfigService.routeSettings().planning().passThroughVillageClipping()) return mask;
        } catch (Throwable ignored) {
            return mask;
        }
        Map<StructureOwnerKey, BoundingBox> passThrough = passThroughVillageBoxes();
        if (passThrough.isEmpty()) return mask;
        // 求坡和洞口调整仍会改变高度，此处只使用稳定的水平坐标。
        int clipped = 0;
        for (int i = 0; i < mask.length; i++) {
            BlockPos point = points.get(i);
            if (point == null) continue;
            for (BoundingBox box : passThrough.values()) {
                if (insideXZ(box, point.getX(), point.getZ())) {
                    mask[i] = true;
                    clipped++;
                    break;
                }
            }
        }
        if (clipped > 0) {
            LOGGER.info("【途经村庄按包围盒裁切的站点数】 " + "RoadWeaver pass-through village clip: stations={}/{} villageBoxes={}",
                    clipped, mask.length, passThrough.size());
        }
        return mask;
    }

    Map<StructureOwnerKey, BoundingBox> passThroughVillageBoxes() {
        Map<StructureOwnerKey, BoundingBox> aggregate = new HashMap<>();
        for (OwnedStructureBox owned : boxes) {
            if (owned == null || owned.owner() == null || owned.box() == null
                    || endpointOwners.contains(owned.owner())
                    || !isVillageStructure(owned.owner().structureId())) continue;
            aggregate.merge(owned.owner(), owned.box(), StructureAvoidanceService::encapsulate);
        }
        return aggregate;
    }

    static BoundingBox aggregateStructureBox(List<OwnedStructureBox> village) {
        if (village == null || village.isEmpty()) return null;
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        for (OwnedStructureBox owned : village) {
            if (owned == null || owned.box() == null) continue;
            BoundingBox b = owned.box();
            minX = Math.min(minX, b.minX()); minY = Math.min(minY, b.minY()); minZ = Math.min(minZ, b.minZ());
            maxX = Math.max(maxX, b.maxX()); maxY = Math.max(maxY, b.maxY()); maxZ = Math.max(maxZ, b.maxZ());
        }
        if (minX == Integer.MAX_VALUE) return null;
        return new BoundingBox(minX, minY, minZ, maxX, maxY, maxZ);
    }

    List<OwnedStructureBox> endpointVillageBoxes(BlockPos endpoint) {
        if (endpoint == null) return List.of();
        Map<StructureOwnerKey, BoundingBox> aggregate = new HashMap<>();
        for (OwnedStructureBox owned : boxes) {
            if (owned == null || owned.owner() == null || owned.box() == null
                    || !endpointOwners.contains(owned.owner())
                    || !isVillageStructure(owned.owner().structureId())) continue;
            aggregate.merge(owned.owner(), owned.box(), StructureAvoidanceService::encapsulate);
        }
        long maximumDistanceSquared = (long) ENDPOINT_REPLACEMENT_MATCH_BLOCKS
                * ENDPOINT_REPLACEMENT_MATCH_BLOCKS;
        long nearestDistance = Long.MAX_VALUE;
        Set<StructureOwnerKey> nearestOwners = new HashSet<>();
        for (Map.Entry<StructureOwnerKey, BoundingBox> entry : aggregate.entrySet()) {
            long distance = StructureAvoidanceService.horizontalDistanceSquared(entry.getValue(), endpoint);
            if (distance > maximumDistanceSquared) continue;
            if (distance < nearestDistance) {
                nearestDistance = distance;
                nearestOwners.clear();
                nearestOwners.add(entry.getKey());
            } else if (distance == nearestDistance) {
                nearestOwners.add(entry.getKey());
            }
        }
        if (nearestOwners.isEmpty()) return List.of();
        List<OwnedStructureBox> selected = new ArrayList<>();
        for (OwnedStructureBox owned : boxes) {
            if (owned != null && nearestOwners.contains(owned.owner())) selected.add(owned);
        }
        return List.copyOf(selected);
    }

    static BlockPos closestEndpoint(StructureConnection connection,
                                            BlockPos position,
                                            boolean preferFrom) {
        if (connection == null || position == null) return null;
        long fromDistance = horizontalDistanceSquared(connection.from(), position);
        long toDistance = horizontalDistanceSquared(connection.to(), position);
        if (fromDistance == toDistance) return preferFrom ? connection.from() : connection.to();
        return fromDistance < toDistance ? connection.from() : connection.to();
    }

    static long horizontalDistanceSquared(BlockPos left, BlockPos right) {
        if (left == null || right == null) return Long.MAX_VALUE;
        long dx = (long) left.getX() - right.getX();
        long dz = (long) left.getZ() - right.getZ();
        return dx * dx + dz * dz;
    }

    static VillageBuildingCollision firstVillageBuildingCollision(
            List<RoadSegmentPlacement> segments,
            int start,
            int step,
            List<OwnedStructureBox> village) {
        if (segments == null || village == null || village.isEmpty() || step == 0) return null;
        for (int index = start; index >= 0 && index < segments.size(); index += step) {
            RoadSegmentPlacement segment = segments.get(index);
            if (segment == null || segment.middlePos() == null || segment.positions() == null) continue;
            int minY = segment.middlePos().getY();
            int maxY = segment.middlePos().getY() + CONSTRUCTION_ABOVE;
            for (BlockPos position : segment.positions()) {
                if (position == null) continue;
                for (OwnedStructureBox owned : village) {
                    if (owned != null && owned.intersectsSolid(
                            position.getX(), position.getZ(), minY, maxY)) {
                        return new VillageBuildingCollision(index, position, owned.owner(), owned.box());
                    }
                }
            }
        }
        return null;
    }

    record VillageBuildingCollision(int segmentIndex,
                                            BlockPos position,
                                            StructureOwnerKey owner,
                                            BoundingBox box) {
    }

    PlanningSnapshot forceVerticalOwner(StructureOwnerKey owner) {
        if (owner == null || ownsEndpoint(owner) || forcedVerticalOwners.contains(owner)) return this;
        Set<StructureOwnerKey> forced = new HashSet<>(forcedVerticalOwners);
        forced.add(owner);
        return withForcedVerticalOwners(forced);
    }

    PlanningSnapshot withForcedVerticalOwners(Collection<StructureOwnerKey> owners) {
        Set<StructureOwnerKey> forced = owners == null || owners.isEmpty() ? Set.of() : Set.copyOf(owners);
        return new PlanningSnapshot(boxes, boxesByChunk, endpointOwners, forced,
                resolvedStarts, coveredCandidateChunks, roadRadius);
    }

    PlanningSnapshot withAdditionalRoadRadius(int additionalRoadRadius) {
        if (additionalRoadRadius <= 0 || this == EMPTY) return this;
        int expandedRadius = roadRadius + additionalRoadRadius;
        if (expandedRadius == roadRadius) return this;
        // 扩路宽使用同一建桶口径，因为扩大半径后原桶边缘已不可复用。
        return new PlanningSnapshot(boxes, indexBoxes(boxes, expandedRadius), endpointOwners,
                forcedVerticalOwners, resolvedStarts, coveredCandidateChunks, expandedRadius);
    }

    static Set<StructureOwnerKey> findEndpointOwners(
            StructureConnection connection, Collection<OwnedStructureBox> boxes) {
        if (connection == null || boxes == null || boxes.isEmpty()) return Set.of();
        Map<StructureOwnerKey, BoundingBox> aggregate = new HashMap<>();
        for (OwnedStructureBox owned : boxes) {
            if (owned == null || owned.owner() == null || owned.box() == null) continue;
            aggregate.merge(owned.owner(), owned.box(), StructureAvoidanceService::encapsulate);
        }
        Set<StructureOwnerKey> owners = new HashSet<>();
        for (Map.Entry<StructureOwnerKey, BoundingBox> entry : aggregate.entrySet()) {
            if (containsHorizontal(entry.getValue(), connection.from())
                    || containsHorizontal(entry.getValue(), connection.to())) {
                owners.add(entry.getKey());
            }
        }
        return Set.copyOf(owners);
    }

    static Set<StructureOwnerKey> expandEndpointVillageOwners(
            StructureConnection connection,
            Collection<OwnedStructureBox> boxes,
            Collection<StructureOwnerKey> current) {
        Set<StructureOwnerKey> expanded = new HashSet<>();
        if (current != null) expanded.addAll(current);
        if (connection == null || boxes == null || boxes.isEmpty() || expanded.isEmpty()) {
            return Set.copyOf(expanded);
        }
        // 端点村庄的家族名集合。Lithostitched 替换会把同一村庄拆成多个
        // owner(如 ctov:medium/village_dark_forest -> ctov:small/village_dark_forest),
        // 但这些拆分片的 family 相同;必须只聚合同 family 的村庄建筑片。
        // 旧实现按"距任一端点 <= 96 格"无条件聚合,会把两个相距 73 格但
        // 完全独立的村庄(如 biomeswevegone:village/salem 与
        // ctov:medium/village_dark_forest)误当成同一端点村庄群,导致过路村庄
        // 被豁免、道路整片切穿(T-35)。
        Set<String> endpointVillageFamilies = new HashSet<>();
        for (StructureOwnerKey owner : expanded) {
            if (owner != null && isVillageStructure(owner.structureId())) {
                endpointVillageFamilies.add(endpointStructureFamily(owner.structureId()));
            }
        }
        if (endpointVillageFamilies.isEmpty()) return Set.copyOf(expanded);
        long radiusSquared = (long) ENDPOINT_VILLAGE_GROUP_RADIUS_BLOCKS
                * ENDPOINT_VILLAGE_GROUP_RADIUS_BLOCKS;
        for (OwnedStructureBox owned : boxes) {
            if (owned == null || owned.owner() == null || owned.box() == null
                    || !isVillageStructure(owned.owner().structureId())) continue;
            // 只聚合与端点村庄同 family 的建筑片,相邻独立村庄保持为过路障碍。
            if (!endpointVillageFamilies.contains(
                    endpointStructureFamily(owned.owner().structureId()))) continue;
            long fromDistance = StructureAvoidanceService.horizontalDistanceSquared(
                    owned.box(), connection.from());
            long toDistance = StructureAvoidanceService.horizontalDistanceSquared(
                    owned.box(), connection.to());
            // 路线边上的其他村庄不影响端点归属，无需解码其模板。
            if (Math.min(fromDistance, toDistance) <= radiusSquared && WorldgenAvoidance.isVerifiedBuilding(owned)) {
                expanded.add(owned.owner());
            }
        }
        return Set.copyOf(expanded);
    }
}
