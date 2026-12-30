/* 文件职责：结构避让的规划快照 —— 哪些结构盒会挡路、哪些端点归属者要豁免。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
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
import java.util.Comparator;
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
import static net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService.endpointStructureFamily;

/**
 * 结构避让的规划快照。
 *
 * <h2>它是什么</h2>
 * <p>一条路在规划前先把周围已验证建筑及端点归属固化下来。端点村庄仍保护站高以上的实块，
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
        var byChunk = indexBoxes(immutableBoxes, roadRadius, reuse);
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

    private static int indexedRadius(int roadRadius) {
        // 结构局修会查询十格前方净空，范围内扩宽道路只需改变精查半径。
        return Math.max(10, roadRadius);
    }

    private static Map<Long, List<OwnedStructureBox>> indexBoxes(Set<OwnedStructureBox> boxes, int roadRadius,
                                                                 PlanningSnapshot reuse) {
        int indexedRadius = indexedRadius(roadRadius);
        // 端点归属不参与建桶。首个碰撞有含义，复用时须保留桶内顺序。
        if (reuse != null && indexedRadius == indexedRadius(reuse.roadRadius())
                && sameBoxOrder(boxes, reuse.boxes())) return reuse.boxesByChunk();
        // 区块坐标的高低位沿斜路高度相关，按完整的 64 位键散列。桶内仍保留首次碰撞顺序。
        var mutable = new Long2ObjectOpenHashMap<List<OwnedStructureBox>>();
        for (OwnedStructureBox owned : boxes) {
            if (owned == null || owned.box() == null) continue;
            BoundingBox box = owned.box();
            for (int cx = (box.minX() - indexedRadius) >> 4;
                 cx <= (box.maxX() + indexedRadius) >> 4; cx++) {
                for (int cz = (box.minZ() - indexedRadius) >> 4;
                     cz <= (box.maxZ() + indexedRadius) >> 4; cz++) {
                    long key = ChunkPos.asLong(cx, cz);
                    var bucket = mutable.get(key);
                    if (bucket == null) {
                        bucket = new ArrayList<>();
                        mutable.put(key, bucket);
                    }
                    bucket.add(owned);
                }
            }
        }
        for (var entry : mutable.long2ObjectEntrySet()) {
            entry.setValue(List.copyOf(entry.getValue()));
        }
        return java.util.Collections.unmodifiableMap(mutable);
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
        int maxY = planningClearanceTop(pos.getY());
        OwnedStructureBox owned = findCollision(pos.getX(), pos.getZ(), minY, maxY, 0);
        return owned != null && "fallback-box".equals(owned.occupancyKind());
    }

    boolean blocks(BlockPos pos, int horizontalRadius) {
        if (pos == null) return false;
        int minY = pos.getY() - CONSTRUCTION_BELOW;
        int maxY = planningClearanceTop(pos.getY());
        return findBuildingCollision(pos.getX(), pos.getZ(), minY, maxY, horizontalRadius) != null;
    }

    /** 村庄群聚合盒判定（端点结构豁免）。 */
    boolean blocksCluster(int x, int z, int minY, int maxY, int horizontalRadius) {
        RoutingObstacleArea.include(x, z, horizontalRadius);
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

    /** 直接体积查询使用原始高度带，逐体素调用不能再推断站高或缩短为规划净空。 */
    public OwnedStructureBox findCollision(int x, int z, int minY, int maxY) {
        return findConstructionCollision(x, z, minY, maxY, minY);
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
            if (!insideXZ(box, x, z)) continue;
            if (owned.occupancy() != null && owned.occupancy().hasTerrainProjection())
                box = owned.occupancy().collisionBounds();
            if (box == null || minY > box.maxY() || maxY < box.minY()) continue;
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
        return findCollision(x, z, minY, maxY, horizontalRadius, false, minY + CONSTRUCTION_BELOW);
    }

    /** 定稿和施工均保护端点村庄建筑。普通路接上已有路面，桥隧按完整工程体积查询。 */
    public OwnedStructureBox findConstructionCollision(int x, int z, int minY, int maxY, int villageMinY) {
        return findCollision(x, z, minY, maxY, 0, true, villageMinY);
    }

    private OwnedStructureBox findCollision(int x, int z, int minY, int maxY, int horizontalRadius,
                                            boolean construction, int villageMinY) {
        RoutingObstacleArea.include(x, z, horizontalRadius);
        if (boxesByChunk.isEmpty()) return null;
        List<OwnedStructureBox> candidates = boxesByChunk.get(ChunkPos.asLong(x >> 4, z >> 4));
        if (candidates == null || candidates.isEmpty()) return null;
        for (OwnedStructureBox owned : candidates) {
            if (owned == null) continue;
            if (ownsEndpoint(owned.owner())) {
                int top = construction ? maxY : Math.min(maxY, villageClearanceTop(villageMinY));
                if (villageMinY <= maxY && isVillageStructure(owned.owner().structureId())
                        && owned.intersectsSolid(x, z, villageMinY, top, horizontalRadius)) return owned;
                continue;
            }
            // 竖向投影只供重搜避让。施工已给出实际写入高度，投影不能把楼上其他层算作碰撞。
            if (!construction && forcedVerticalOwners.contains(owned.owner())) {
                BoundingBox box = owned.occupancy() != null && owned.occupancy().hasTerrainProjection()
                        ? owned.collisionBox() : owned.box();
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
        RoutingObstacleArea.include(x, z, horizontalRadius);
        if (boxesByChunk.isEmpty()) return null;
        List<OwnedStructureBox> candidates = boxesByChunk.get(ChunkPos.asLong(x >> 4, z >> 4));
        if (candidates == null || candidates.isEmpty()) return null;
        for (OwnedStructureBox owned : candidates) {
            if (owned == null) continue;
            if (ownsEndpoint(owned.owner())) {
                // 站高为第一格空气，既有村道地板可以接入，墙、围栏和檐口仍按整幅避让。
                int surfaceY = minY + CONSTRUCTION_BELOW;
                if (isVillageStructure(owned.owner().structureId())
                        && owned.intersectsSolid(x, z, surfaceY,
                                Math.min(maxY, villageClearanceTop(surfaceY)), horizontalRadius)) return owned;
                continue;
            }
            if (forcedVerticalOwners.contains(owned.owner())) {
                // 与碰撞查询一致，建筑下方的隧道按高度带重叠判定。

                BoundingBox box = owned.occupancy() != null && owned.occupancy().hasTerrainProjection()
                        ? owned.collisionBox() : owned.box();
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
        RoutingObstacleArea.include(x, z, 0);
        if (boxesByChunk.isEmpty()) return null;
        List<OwnedStructureBox> candidates = boxesByChunk.get(ChunkPos.asLong(x >> 4, z >> 4));
        if (candidates == null || candidates.isEmpty()) return null;
        for (OwnedStructureBox owned : candidates) {
            // 包围盒不相交时，没必要触发真实模板占用的惰性解码。
            if (!ownsEndpoint(owned.owner())) continue;
            // 站高是第一格空气，墙脚可能就在这一格。村道路面位于下一格。
            if (isVillageStructure(owned.owner().structureId())) {
                if (owned.intersectsSolid(x, z, surfaceY, villageClearanceTop(surfaceY))) return owned;
            } else if (intersectsPlanningBand(owned, x, z, surfaceY - CONSTRUCTION_BELOW, surfaceY + CONSTRUCTION_ABOVE, 0)
                    && WorldgenAvoidance.isVerifiedBuilding(owned)) return owned;
        }
        return null;
    }

    /** 普通村口使用本条路线的清障配置，终验的深挖、桥隧另按实际工程体积查询。 */
    static int villageClearanceTop(int surfaceY) {
        return surfaceY + Math.max(1, ConfigService.routeSettings().roadAppearance().roadClearHeight()) - 1;
    }

    /** 高净空配置超过通用规划带时扩到真实清障顶，端点村庄在查询内再按自身净空裁切。 */
    static int planningClearanceTop(int surfaceY) {
        return Math.max(surfaceY + CONSTRUCTION_ABOVE, villageClearanceTop(surfaceY));
    }

    boolean ownsEndpoint(StructureOwnerKey owner) {
        return owner != null && endpointOwners.contains(owner);
    }

    /**
     * XZ 是否落在任意结构（含建筑片）的水平范围内。
     * 规划据此过滤端点；结构终验可排除完全不碰建筑的施工列，其余列继续按真实高程核对。
     */
    public boolean insideAnyStructureBox(int x, int z) {
        return insideAnyStructureBox(x, z, Integer.MIN_VALUE, Integer.MAX_VALUE);
    }

    public boolean mayIntersectConstruction(BlockPos column, int minY, int maxY) {
        return mayIntersectConstruction(column.getX(), column.getZ(), column.getX(), column.getZ(), minY, maxY);
    }

    /** 施工碰撞和落块保护都需要具体构件。仅用于归属的聚合盒和扩展到相邻块的索引不能单独触发桥隧精查。 */
    public boolean mayIntersectConstruction(int minX, int minZ, int maxX, int maxZ, int minY, int maxY) {
        if (boxesByChunk.isEmpty()) return false;
        for (int cx = minX >> 4; cx <= maxX >> 4; cx++) {
            for (int cz = minZ >> 4; cz <= maxZ >> 4; cz++) {
                var candidates = boxesByChunk.get(ChunkPos.asLong(cx, cz));
                if (candidates == null) continue;
                for (var owned : candidates) {
                    if (owned == null || owned.occupancy() == null || owned.box() == null) continue;
                    var box = owned.box();
                    if (box.minX() > maxX || box.maxX() < minX || box.minZ() > maxZ || box.maxZ() < minZ) continue;
                    // 随地形投影的模板可能越过原始高度带，只有需要按 Y 排除时才解析投影。
                    if (minY == Integer.MIN_VALUE && maxY == Integer.MAX_VALUE) return true;
                    if (owned.occupancy().hasTerrainProjection()) box = owned.occupancy().collisionBounds();
                    if (box != null && box.maxY() >= minY && box.minY() <= maxY) return true;
                }
            }
        }
        return false;
    }

    /** 仅作包围盒排除，不解析模板，也不把端点豁免误当成没有实物。 */
    public boolean insideAnyStructureBox(int x, int z, int minY, int maxY) {
        RoutingObstacleArea.include(x, z, 0);
        if (boxesByChunk.isEmpty()) return false;
        List<OwnedStructureBox> candidates = boxesByChunk.get(ChunkPos.asLong(x >> 4, z >> 4));
        if (candidates == null || candidates.isEmpty()) return false;
        for (OwnedStructureBox owned : candidates) {
            if (owned == null || owned.box() == null) continue;
            if (!insideXZ(owned.box(), x, z)) continue;
            var box = owned.occupancy() != null && owned.occupancy().hasTerrainProjection()
                    ? owned.occupancy().collisionBounds() : owned.box();
            if (box != null && box.maxY() >= minY && box.minY() <= maxY) return true;
        }
        return false;
    }

    /**
     * 端点 XZ 所属的村庄 owner（聚合该村庄全部建筑片盒后判定 XZ 包含）。
     * 同一点落在多个村庄聚合盒内时返回 null（歧义，不参与过滤）。
     */
    StructureOwnerKey villageOwnerAt(int x, int z) {
        RoutingObstacleArea.include(x, z, 0);
        // 村庄广场可能没有建筑片盒，归属判断使用同村全部片盒的聚合范围。
        var aggregate = aggregateByOwner(boxes, owner -> isVillageStructure(owner.structureId()));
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
        int maxY = planningClearanceTop(pos.getY());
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
            int maxY = planningClearanceTop(sample.getY());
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

        // 离开端点附近的实际村庄片区即停裁，凹角空地不属于整村外接盒里的实体建筑。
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

    // 补查走廊会重建无序的结构片集合。等距村口按实物边界决胜，避免无关片段改变入口。
    private static final Comparator<BoundingBox> VILLAGE_BOUNDARY_ORDER = Comparator
            .comparingInt(BoundingBox::minX).thenComparingInt(BoundingBox::minZ)
            .thenComparingInt(BoundingBox::maxX).thenComparingInt(BoundingBox::maxZ)
            .thenComparingInt(BoundingBox::minY).thenComparingInt(BoundingBox::maxY);

    BoundingBox villageApproachBox(StructureConnection connection, BlockPos position, boolean fromStart) {
        var village = approachVillage(connection, position, fromStart);
        var aggregate = aggregateStructureBox(village);
        // 村界外仍沿整体边界法线接入，避免旁侧一间屋檐改变原有村道方向。
        if (position == null || !insideXZ(aggregate, position.getX(), position.getZ())) return aggregate;
        BoundingBox nearest = null;
        long distance = Long.MAX_VALUE;
        boolean precise = false;
        for (var piece : village) {
            if (piece.occupancy() == null) continue;
            precise = true;
            if (StructureAvoidanceService.horizontalDistanceSquared(piece.box(), position) > distance) continue;
            var bounds = piece.occupancy().collisionBounds();
            if (bounds == null || (position.getY() != 0
                    && (bounds.maxY() < position.getY() - CONSTRUCTION_BELOW
                    || bounds.minY() > position.getY() + CONSTRUCTION_ABOVE))) continue;
            long candidate = StructureAvoidanceService.horizontalDistanceSquared(bounds, position);
            if (nearest == null || candidate < distance
                    || candidate == distance && VILLAGE_BOUNDARY_ORDER.compare(bounds, nearest) < 0) {
                nearest = bounds;
                distance = candidate;
            }
        }
        return precise ? nearest : aggregate;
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
        if (fromStart) {
            for (int i = 0; i < segments.size(); i++) {
                BlockPos pos = segments.get(i).middlePos();
                if (pos != null && !insideVillagePieces(village, pos)) return i;
            }
        } else {
            for (int i = segments.size() - 1; i >= 0; i--) {
                BlockPos pos = segments.get(i).middlePos();
                if (pos != null && !insideVillagePieces(village, pos)) return i;
            }
        }
        return -1;
    }

    /** 只有元数据时沿用已知村界，已有实物片时使用局部三维包络，归属聚合范围保持独立。 */
    private static boolean insideVillagePieces(List<OwnedStructureBox> village, BlockPos point) {
        boolean precise = false;
        for (var piece : village) {
            if (piece.occupancy() == null) continue;
            precise = true;
            if (insideVillagePiece(piece, point)) return true;
        }
        return !precise && insideXZ(aggregateStructureBox(village), point.getX(), point.getZ());
    }

    private static boolean insideVillagePiece(OwnedStructureBox piece, BlockPos point) {
        if (piece.occupancy() == null || !insideXZ(piece.box(), point.getX(), point.getZ())) return false;
        var bounds = piece.occupancy().collisionBounds();
        return insideXZ(bounds, point.getX(), point.getZ())
                && bounds.maxY() >= point.getY() - CONSTRUCTION_BELOW
                && bounds.minY() <= point.getY() + CONSTRUCTION_ABOVE;
    }

    static boolean insideXZ(BoundingBox box, int x, int z) {
        return box != null && x >= box.minX() && x <= box.maxX()
                && z >= box.minZ() && z <= box.maxZ();
    }

    /** 途经村庄按附近实际构件的三维片区停铺，空白凹角与上下错层继续保留道路。 */
    boolean[] passThroughVillageGapMask(List<BlockPos> points) {
        boolean[] mask = new boolean[points == null ? 0 : points.size()];
        try {
            if (!ConfigService.routeSettings().planning().passThroughVillageClipping()) return mask;
        } catch (Throwable ignored) {
            return mask;
        }
        int clipped = 0;
        for (int i = 0; i < mask.length; i++) {
            BlockPos point = points.get(i);
            if (point == null) continue;
            for (var piece : boxesByChunk.getOrDefault(ChunkPos.asLong(point), List.of())) {
                if (!ownsEndpoint(piece.owner()) && isVillageStructure(piece.owner().structureId())
                        && insideVillagePiece(piece, point)) {
                    mask[i] = true;
                    clipped++;
                    break;
                }
            }
        }
        if (clipped > 0) {
            LOGGER.info("【途经村庄按实际构件裁切的站点数】 " + "RoadWeaver pass-through village clip: stations={}/{}",
                    clipped, mask.length);
        }
        return mask;
    }

    Map<StructureOwnerKey, BoundingBox> passThroughVillageBoxes() {
        return aggregateByOwner(boxes, owner -> !endpointOwners.contains(owner) && isVillageStructure(owner.structureId()));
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
        var aggregate = aggregateByOwner(boxes, owner -> endpointOwners.contains(owner) && isVillageStructure(owner.structureId()));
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
            int maxY = villageClearanceTop(segment.middlePos().getY());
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
        return new PlanningSnapshot(boxes, indexBoxes(boxes, expandedRadius, this), endpointOwners,
                forcedVerticalOwners, resolvedStarts, coveredCandidateChunks, expandedRadius);
    }

    static Map<StructureOwnerKey, BoundingBox> aggregateByOwner(Collection<OwnedStructureBox> boxes,
            java.util.function.Predicate<StructureOwnerKey> include) {
        Map<StructureOwnerKey, BoundingBox> aggregate = new HashMap<>();
        for (OwnedStructureBox owned : boxes) {
            if (owned == null || owned.owner() == null || owned.box() == null || !include.test(owned.owner())) continue;
            aggregate.merge(owned.owner(), owned.box(), StructureAvoidanceService::encapsulate);
        }
        return aggregate;
    }

    static Set<StructureOwnerKey> findEndpointOwners(
            StructureConnection connection, Collection<OwnedStructureBox> boxes) {
        if (connection == null || boxes == null || boxes.isEmpty()) return Set.of();
        var aggregate = aggregateByOwner(boxes, owner -> true);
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
                    || expanded.contains(owned.owner()) || !isVillageStructure(owned.owner().structureId())) continue;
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
