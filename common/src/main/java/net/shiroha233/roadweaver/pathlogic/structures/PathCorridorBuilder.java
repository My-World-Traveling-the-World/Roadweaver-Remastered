/* 文件职责：枚举弦线和实际路线覆盖的结构起点，供避让快照解析。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSets;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.core.Holder;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.generation.DetailedRoadGenerationStats;
import net.shiroha233.roadweaver.runtime.progress.SamplingTelemetry;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.search.StructurePredictor;
import net.shiroha233.roadweaver.search.StructurePredictor.AvoidanceStructureCandidate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;

/**
 * 弦线用于首次规划，实际路线按折线覆盖的区块扩展走廊，补齐绕行段的结构候选。
 * 两者共用预测瓦片，按结构起始区块和结构集去重，定位点偏移不会改变起点身份。
 */
public final class PathCorridorBuilder {
    static Map<RouteKey, PathCorridorPlan> buildPathCorridors(
            ServerLevel level,
            Map<StructureConnection, List<BlockPos>> paths,
            boolean onlyUncoveredChunks) {
        Map<RouteKey, PathCorridorPlan> result = new LinkedHashMap<>();
        int reachChunks = StructureAvoidanceService.STRUCTURE_START_REACH_CHUNKS + StructureAvoidanceService.PATH_CORRIDOR_MARGIN_CHUNKS;
        int reachSquared = reachChunks * reachChunks;
        for (Map.Entry<StructureConnection, List<BlockPos>> entry : paths.entrySet()) {
            StructureConnection connection = entry.getKey();
            List<BlockPos> path = entry.getValue();
            if (connection == null || path == null || path.isEmpty()) continue;

            Set<Long> pathChunks = new LinkedHashSet<>();
            BlockPos previous = null;
            for (BlockPos point : path) {
                if (point == null) continue;
                int chunkX = point.getX() >> 4;
                int chunkZ = point.getZ() >> 4;
                if (previous == null) {
                    pathChunks.add(ChunkPos.asLong(chunkX, chunkZ));
                } else {
                    addChunkLine(pathChunks,
                            previous.getX() >> 4, previous.getZ() >> 4, chunkX, chunkZ);
                }
                previous = point;
            }
            if (pathChunks.isEmpty()) continue;

            RouteKey routeKey = StructureAvoidanceService.routeKey(level, connection);
            PlanningSnapshot previousSnapshot = onlyUncoveredChunks
                    ? StructureAvoidanceCache.PLANNING_SNAPSHOTS.get(routeKey)
                    : null;
            LongSet coveredChunks = previousSnapshot == null
                    ? LongSets.emptySet()
                    : previousSnapshot.coveredCandidateChunks();
            LongSet candidateChunks = new LongOpenHashSet();
            for (long pathChunkKey : pathChunks) {
                ChunkPos pathChunk = new ChunkPos(pathChunkKey);
                for (int dx = -reachChunks; dx <= reachChunks; dx++) {
                    for (int dz = -reachChunks; dz <= reachChunks; dz++) {
                        if (dx * dx + dz * dz > reachSquared) continue;
                        long candidateChunk = ChunkPos.asLong(pathChunk.x + dx, pathChunk.z + dz);
                        if (!coveredChunks.contains(candidateChunk)) candidateChunks.add(candidateChunk);
                    }
                }
            }
            boolean skipped = candidateChunks.isEmpty();
            DetailedRoadGenerationStats.recordCorridorRefresh(candidateChunks.size(), 0, skipped);
            if (!skipped) {
                result.put(routeKey, new PathCorridorPlan(
                        connection, List.copyOf(path), Set.copyOf(pathChunks),
                        LongSets.unmodifiable(candidateChunks)));
            }
        }
        return result;
    }

    static void addChunkLine(Set<Long> chunks, int x0, int z0, int x1, int z1) {
        int dx = Math.abs(x1 - x0);
        int dz = Math.abs(z1 - z0);
        int sx = x0 < x1 ? 1 : -1;
        int sz = z0 < z1 ? 1 : -1;
        int error = dx - dz;
        int x = x0;
        int z = z0;
        while (true) {
            chunks.add(ChunkPos.asLong(x, z));
            if (x == x1 && z == z1) return;
            int doubled = error * 2;
            if (doubled > -dz) {
                error -= dz;
                x += sx;
            }
            if (doubled < dx) {
                error += dx;
                z += sz;
            }
        }
    }

    static Map<RouteKey, List<AvoidanceStructureCandidate>> predictObstacleCandidatesForCorridors(
            ServerLevel level, Map<RouteKey, PathCorridorPlan> corridors, boolean trackInitialProgress) {
        Map<RouteKey, Set<ObstacleTileKey>> tilesByRoute = new LinkedHashMap<>();
        Set<ObstacleTileKey> requiredTiles = new LinkedHashSet<>();
        for (var entry : corridors.entrySet()) {
            var tiles = corridorTiles(level, entry.getValue().candidateChunks());
            tilesByRoute.put(entry.getKey(), tiles);
            requiredTiles.addAll(tiles);
        }
        var batchTiles = loadTiles(level, requiredTiles, trackInitialProgress, "predicting_road_corridor_structure_tiles");
        Map<RouteKey, List<AvoidanceStructureCandidate>> result = new HashMap<>();
        for (var entry : tilesByRoute.entrySet()) {
            var chunks = corridors.get(entry.getKey()).candidateChunks();
            var candidates = corridorCandidates(chunks, entry.getValue(), batchTiles);
            StructureAvoidanceDiagnostics.OBSTACLE_CORRIDOR_CANDIDATES.addAndGet(candidates.size());
            result.put(entry.getKey(), candidates);
        }
        logCorridorScope(corridors, requiredTiles.size(), result);
        return result;
    }

    /** 保留瓦片首次出现的顺序，负区块坐标向下取整。 */
    private static Set<ObstacleTileKey> corridorTiles(ServerLevel level, LongSet chunks) {
        int size = StructureAvoidanceService.AVOIDANCE_PREDICTION_TILE_CHUNKS;
        Set<ObstacleTileKey> tiles = new LinkedHashSet<>();
        for (long chunkKey : chunks) {
            ChunkPos chunk = new ChunkPos(chunkKey);
            tiles.add(new ObstacleTileKey(level.dimension().location().toString(), level.getSeed(),
                    Math.floorDiv(chunk.x, size), Math.floorDiv(chunk.z, size)));
        }
        return tiles;
    }

    private static List<AvoidanceStructureCandidate> corridorCandidates(LongSet chunks, Set<ObstacleTileKey> tiles,
            Map<ObstacleTileKey, List<AvoidanceStructureCandidate>> batchTiles) {
        Set<PredictedCandidateKey> seen = new HashSet<>();
        List<AvoidanceStructureCandidate> candidates = new ArrayList<>();
        for (ObstacleTileKey tile : tiles) {
            for (var candidate : batchTiles.get(tile)) {
                if (predictedStartInCorridor(candidate, chunks) && seen.add(predictedIdentity(candidate))) {
                    candidates.add(candidate);
                }
            }
        }
        return List.copyOf(candidates);
    }

    /** 批次持有全部瓦片，避免全局缓存淘汰早期结果后漏掉保护候选。 */
    private static Map<ObstacleTileKey, List<AvoidanceStructureCandidate>> loadTiles(ServerLevel level,
            Set<ObstacleTileKey> requiredTiles, boolean trackInitialProgress, String progressStage) {
        if (trackInitialProgress) SamplingTelemetry.setPlanningTilePlan(requiredTiles.size(), progressStage);
        Map<ObstacleTileKey, List<AvoidanceStructureCandidate>> batchTiles = new HashMap<>();
        for (ObstacleTileKey tile : requiredTiles) {
            batchTiles.put(tile, loadTile(level, tile));
            if (trackInitialProgress) SamplingTelemetry.recordPlanningTileDone();
        }
        return batchTiles;
    }

    /** 并发填充同一瓦片时采用已入缓存的候选，只有首次写入者累计预测工作量。 */
    private static List<AvoidanceStructureCandidate> loadTile(ServerLevel level, ObstacleTileKey tile) {
        var cached = StructureAvoidanceCache.OBSTACLE_TILE_CANDIDATES.get(tile);
        if (cached == null) {
            int size = StructureAvoidanceService.AVOIDANCE_PREDICTION_TILE_CHUNKS;
            int minX = tile.tileX() * size;
            int minZ = tile.tileZ() * size;
            var predicted = List.copyOf(StructurePredictor.predictAvoidanceStructuresInRect(
                    level, minX, minZ, minX + size - 1, minZ + size - 1));
            cached = StructureAvoidanceService.putIfAbsentBounded(StructureAvoidanceCache.OBSTACLE_TILE_CANDIDATES,
                    StructureAvoidanceCache.OBSTACLE_TILE_ORDER, tile, predicted, StructureAvoidanceService.OBSTACLE_TILE_CACHE_CAPACITY);
            if (cached == null) {
                StructureAvoidanceDiagnostics.OBSTACLE_PREDICTION_TILES.incrementAndGet();
                StructureAvoidanceDiagnostics.OBSTACLE_PREDICTION_CHUNKS.addAndGet((long) size * size);
                StructureAvoidanceDiagnostics.OBSTACLE_CANDIDATES.addAndGet(predicted.size());
                return predicted;
            }
        }
        StructureAvoidanceDiagnostics.OBSTACLE_TILE_CACHE_HITS.incrementAndGet();
        return cached;
    }

    private static void logCorridorScope(Map<RouteKey, PathCorridorPlan> corridors, int predictionTiles,
            Map<RouteKey, List<AvoidanceStructureCandidate>> result) {
        long pathChunks = corridors.values().stream().mapToLong(corridor -> corridor.pathChunks().size()).sum();
        long candidateChunks = corridors.values().stream()
                .mapToLong(corridor -> corridor.candidateChunks().size()).sum();
        long predictedCandidates = result.values().stream().mapToLong(List::size).sum();
        Map<String, Integer> candidatesBySet = new HashMap<>();
        for (List<AvoidanceStructureCandidate> candidates : result.values()) {
            for (AvoidanceStructureCandidate candidate : candidates) {
                String id = candidate.structureSet().unwrapKey()
                        .map(key -> key.location().toString())
                        .orElse(candidate.structureSet().value().getClass().getName());
                candidatesBySet.merge(id, 1, Integer::sum);
            }
        }
        String topSets = candidatesBySet.entrySet().stream()
                .sorted((left, right) -> Integer.compare(right.getValue(), left.getValue()))
                .limit(8)
                .map(entry -> entry.getKey() + "=" + entry.getValue())
                .reduce((left, right) -> left + "," + right)
                .orElse("none");
        StructureAvoidanceService.LOGGER.info("【路径结构走廊预测范围】 RoadWeaver corridor prediction scope: routes={} pathChunks={} candidateChunks={} predictionTiles={} predictedCandidates={} topSets={}",
                corridors.size(), pathChunks, candidateChunks, predictionTiles, predictedCandidates, topSets);
    }

    static Set<PreparedStartKey> collectCorridorStartKeys(
            ServerLevel level,
            StructureFileStorage.StructureSnapshot storageSnapshot,
            Set<Long> candidateChunks,
            List<BlockPos> corridorPath,
            List<AvoidanceStructureCandidate> obstacleCandidates) {
        Set<PreparedStartKey> starts = new LinkedHashSet<>();
        List<StructureInfo> known = storageSnapshot.locations().structureInfos();
        if (known != null) {
            for (StructureInfo info : known) {
                if (info == null || info.pos() == null) continue;
                long chunkKey = ChunkPos.asLong(info.pos().getX() >> 4, info.pos().getZ() >> 4);
                // 绕行时村庄锚点可能落在区块圆盘外，按实际折线距离补入沿途村庄。
                boolean reachable = candidateChunks.contains(chunkKey)
                        || withinCorridorPath(info.pos(), corridorPath);
                if (!reachable) continue;
                collectCandidateStartKey(level, info, storageSnapshot.sourceAt(info.pos()), starts);
            }
        }
        collectPredictedStarts(level, obstacleCandidates, starts);
        return Set.copyOf(starts);
    }

    /** 按走廊折线段距离判定覆盖，避免仅查离散节点漏掉边中区域。 */
    static boolean withinCorridorPath(BlockPos pos, List<BlockPos> corridorPath) {
        if (pos == null || corridorPath == null || corridorPath.isEmpty()) return false;
        long reachSquared = (long) StructureAvoidanceService.PLANNING_CORRIDOR_RADIUS * StructureAvoidanceService.PLANNING_CORRIDOR_RADIUS;
        BlockPos previous = null;
        for (BlockPos point : corridorPath) {
            if (point == null) continue;
            if (previous == null) {
                previous = point;
                continue;
            }
            if (StructureAvoidanceService.distanceSquaredToSegment(pos.getX(), pos.getZ(), previous, point) <= reachSquared) {
                return true;
            }
            previous = point;
        }
        return false;
    }

    static Map<RouteKey, List<AvoidanceStructureCandidate>> predictObstacleCandidates(
            ServerLevel level, Collection<StructureConnection> connections, boolean trackInitialProgress) {
        Map<RouteKey, List<AvoidanceStructureCandidate>> result = new HashMap<>();
        int reachBlocks = StructureAvoidanceService.PLANNING_CORRIDOR_RADIUS + StructureAvoidanceService.STRUCTURE_START_REACH_CHUNKS * 16;
        long reachSquared = (long) reachBlocks * reachBlocks;
        Map<RouteKey, RoutePredictionBounds> routeBounds = new LinkedHashMap<>();
        Set<ObstacleTileKey> requiredTiles = new LinkedHashSet<>();
        for (StructureConnection connection : connections) {
            if (connection == null) continue;
            RouteKey routeKey = StructureAvoidanceService.routeKey(level, connection);
            if (StructureAvoidanceCache.PLANNING_SNAPSHOTS.containsKey(routeKey)) continue;
            int minChunkX = Math.floorDiv(Math.min(connection.from().getX(), connection.to().getX()) - reachBlocks, 16);
            int maxChunkX = Math.floorDiv(Math.max(connection.from().getX(), connection.to().getX()) + reachBlocks, 16);
            int minChunkZ = Math.floorDiv(Math.min(connection.from().getZ(), connection.to().getZ()) - reachBlocks, 16);
            int maxChunkZ = Math.floorDiv(Math.max(connection.from().getZ(), connection.to().getZ()) + reachBlocks, 16);
            int minTileX = Math.floorDiv(minChunkX, StructureAvoidanceService.AVOIDANCE_PREDICTION_TILE_CHUNKS);
            int maxTileX = Math.floorDiv(maxChunkX, StructureAvoidanceService.AVOIDANCE_PREDICTION_TILE_CHUNKS);
            int minTileZ = Math.floorDiv(minChunkZ, StructureAvoidanceService.AVOIDANCE_PREDICTION_TILE_CHUNKS);
            int maxTileZ = Math.floorDiv(maxChunkZ, StructureAvoidanceService.AVOIDANCE_PREDICTION_TILE_CHUNKS);

            RoutePredictionBounds bounds = new RoutePredictionBounds(
                    connection, minChunkX, maxChunkX, minChunkZ, maxChunkZ,
                    minTileX, maxTileX, minTileZ, maxTileZ, reachSquared);
            routeBounds.put(routeKey, bounds);
            for (int tileX = minTileX; tileX <= maxTileX; tileX++) {
                for (int tileZ = minTileZ; tileZ <= maxTileZ; tileZ++) {
                    requiredTiles.add(new ObstacleTileKey(
                            level.dimension().location().toString(), level.getSeed(), tileX, tileZ));
                }
            }
        }

        var batchTiles = loadTiles(level, requiredTiles, trackInitialProgress, "predicting_structure_obstacle_tiles");
        for (Map.Entry<RouteKey, RoutePredictionBounds> routeEntry : routeBounds.entrySet()) {
            RoutePredictionBounds bounds = routeEntry.getValue();
            Set<PredictedCandidateKey> seenStarts = new HashSet<>();
            List<AvoidanceStructureCandidate> routeCandidates = new ArrayList<>();
            for (int tileX = bounds.minTileX(); tileX <= bounds.maxTileX(); tileX++) {
                for (int tileZ = bounds.minTileZ(); tileZ <= bounds.maxTileZ(); tileZ++) {
                    ObstacleTileKey tileKey = new ObstacleTileKey(
                            level.dimension().location().toString(), level.getSeed(), tileX, tileZ);
                    List<AvoidanceStructureCandidate> tileCandidates =
                            batchTiles.get(tileKey);
                    if (tileCandidates == null) continue;
                    for (AvoidanceStructureCandidate candidate : tileCandidates) {
                        if (!predictedStartInLineScope(candidate, bounds)) continue;
                        PredictedCandidateKey candidateKey = predictedIdentity(candidate);
                        if (seenStarts.add(candidateKey)) routeCandidates.add(candidate);
                    }
                }
            }
            result.put(routeEntry.getKey(), List.copyOf(routeCandidates));
        }
        return result;
    }

    static Set<PreparedStartKey> collectPlanningStartKeys(ServerLevel level,
                                                                  StructureConnection connection,
                                                                  StructureFileStorage.StructureSnapshot storageSnapshot,
                                                                  List<AvoidanceStructureCandidate> obstacleCandidates) {
        int minX = Math.min(connection.from().getX(), connection.to().getX()) - StructureAvoidanceService.PLANNING_CORRIDOR_RADIUS;
        int maxX = Math.max(connection.from().getX(), connection.to().getX()) + StructureAvoidanceService.PLANNING_CORRIDOR_RADIUS;
        int minZ = Math.min(connection.from().getZ(), connection.to().getZ()) - StructureAvoidanceService.PLANNING_CORRIDOR_RADIUS;
        int maxZ = Math.max(connection.from().getZ(), connection.to().getZ()) + StructureAvoidanceService.PLANNING_CORRIDOR_RADIUS;
        List<StructureInfo> known = storageSnapshot.locations().structureInfos();

        Set<PreparedStartKey> starts = new LinkedHashSet<>();
        if (known != null) {
            for (StructureInfo info : known) {
                if (info == null || info.pos() == null) continue;
                BlockPos pos = info.pos();
                if (pos.getX() < minX || pos.getX() > maxX || pos.getZ() < minZ || pos.getZ() > maxZ) continue;
                if (StructureAvoidanceService.distanceSquaredToSegment(pos.getX(), pos.getZ(), connection.from(), connection.to())
                        > (long) StructureAvoidanceService.PLANNING_CORRIDOR_RADIUS * StructureAvoidanceService.PLANNING_CORRIDOR_RADIUS) continue;
                collectCandidateStartKey(level, info, storageSnapshot.sourceAt(pos), starts);
            }
        }
        collectPredictedStarts(level, obstacleCandidates, starts);
        return Set.copyOf(starts);
    }

    static boolean predictedStartInCorridor(AvoidanceStructureCandidate candidate, LongSet chunks) {
        return chunks.contains(candidate.startChunk().toLong());
    }

    static boolean predictedStartInLineScope(AvoidanceStructureCandidate candidate, RoutePredictionBounds bounds) {
        ChunkPos start = candidate.startChunk();
        if (start.x < bounds.minChunkX() || start.x > bounds.maxChunkX()
                || start.z < bounds.minChunkZ() || start.z > bounds.maxChunkZ()) return false;
        BlockPos from = bounds.connection().from();
        BlockPos to = bounds.connection().to();
        BlockPos locate = candidate.pos();
        if (StructureAvoidanceService.distanceSquaredToSegment(locate.getX(), locate.getZ(), from, to) <= bounds.reachSquared()) return true;
        if (ChunkPos.asLong(locate) == start.toLong()) return false;
        // 定位点跨到了邻块时，检查原区块的覆盖。加半个区块对角线做宽筛，具体占地由结构盒判定。
        double reach = Math.sqrt(bounds.reachSquared()) + 12.0;
        return StructureAvoidanceService.distanceSquaredToSegment(start.getMiddleBlockX(), start.getMiddleBlockZ(), from, to) <= reach * reach;
    }

    static PredictedCandidateKey predictedIdentity(AvoidanceStructureCandidate candidate) {
        return new PredictedCandidateKey(candidate.startChunk().toLong(), candidate.structureSet());
    }

    private static void collectPredictedStarts(ServerLevel level, List<AvoidanceStructureCandidate> candidates,
                                               Set<PreparedStartKey> starts) {
        if (candidates == null || candidates.isEmpty()) return;
        // 预测时已按起始区块检查原版放置规则，多条路线共享同一候选。
        collectPredictedStarts(level.dimension().location().toString(), level.getSeed(), candidates,
                (set, start) -> true, starts);
    }

    static void collectPredictedStarts(String dimension, long seed, List<AvoidanceStructureCandidate> candidates,
                                       BiPredicate<Holder<StructureSet>, ChunkPos> potential, Set<PreparedStartKey> starts) {
        for (AvoidanceStructureCandidate candidate : candidates) {
            ChunkPos start = candidate.startChunk();
            // 预筛和精确解析必须用同一个原始区块；定位点即便在走廊中也不能拿来请求区块。
            if (!potential.test(candidate.structureSet(), start)) {
                StructureAvoidanceService.PREFILTERED_CANDIDATES.incrementAndGet();
                continue;
            }
            StructureAvoidanceService.PREFILTER_KEPT_CANDIDATES.incrementAndGet();
            var key = predictedIdentity(candidate);
            starts.add(new PreparedStartKey(dimension, seed, key.chunkKey(),
                    StructureFileStorage.SOURCE_PREDICTED, key.structureSet()));
        }
    }

    static void collectCandidateStartKey(ServerLevel level,
                                                 StructureInfo info,
                                                 int source,
                                                 Set<PreparedStartKey> starts) {
        if (info == null || info.pos() == null) return;
        int cx = info.pos().getX() >> 4;
        int cz = info.pos().getZ() >> 4;
        starts.add(StructureAvoidanceService.preparedStartKey(level, cx, cz, source, null));
    }
}
