/* 文件职责：结构避让内部的各类缓存键与中间记录（包内可见，就近存放）。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.core.Holder;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

record PredictedCandidateKey(long chunkKey, Holder<StructureSet> structureSet) {
    static int identityHash(long chunkKey, Holder<StructureSet> set) {
        int position = (int) it.unimi.dsi.fastutil.HashCommon.murmurHash3(chunkKey);
        return 31 * position + java.util.Objects.hashCode(set);
    }

    @Override public int hashCode() {
        return identityHash(chunkKey, structureSet);
    }
}

record ChunkRequestKey(String dimension, long seed, long chunkKey, ChunkStatus status) {
}

record RuntimePreloadKey(String dimension, long seed, long chunkKey) {
}

record ManualStartReference(Structure structure, long chunkKey) {
}

record ManualStartBatch(
        List<ManualStartReference> references,
        List<CompletableFuture<net.minecraft.server.level.ChunkResult<ChunkAccess>>> futures) {
}

record ObstacleTileKey(String dimension, long seed, int tileX, int tileZ) {
}

record RoutePredictionBounds(StructureConnection connection,
                                     int minChunkX,
                                     int maxChunkX,
                                     int minChunkZ,
                                     int maxChunkZ,
                                     int minTileX,
                                     int maxTileX,
                                     int minTileZ,
                                     int maxTileZ,
                                     long reachSquared) {
}

record RouteStartPlan(StructureConnection connection,
                              Set<PreparedStartKey> starts,
                              Set<Long> coveredCandidateChunks,
                              PlanningSnapshot previousSnapshot) {
    RouteStartPlan(StructureConnection connection, Set<PreparedStartKey> starts, Set<Long> coveredCandidateChunks) {
        this(connection, starts, coveredCandidateChunks, null);
    }

    /** 本轮扣除过的旧证据必须随任务保留，异步解析期间缓存淘汰不能让保护盒消失。 */
    PlanningSnapshot retainPreviousSnapshot(PlanningSnapshot current) {
        if (previousSnapshot == null || current == previousSnapshot) return current;
        if (current == null) return previousSnapshot;
        PlanningSnapshot combined = PlanningSnapshot.merge(connection, current, previousSnapshot.boxes(),
                previousSnapshot.resolvedStarts(), previousSnapshot.coveredCandidateChunks());
        var forcedOwners = new java.util.HashSet<>(combined.forcedVerticalOwners());
        forcedOwners.addAll(previousSnapshot.forcedVerticalOwners());
        return combined.withForcedVerticalOwners(forcedOwners);
    }
}

record PathCorridorPlan(StructureConnection connection,
                                List<BlockPos> path,
                                Set<Long> pathChunks,
                                LongSet candidateChunks,
                                PlanningSnapshot previousSnapshot) {
}

record SnapshotPreparation(Map<RouteKey, RouteStartPlan> routePlans,
                                   List<PreparedStartKey> uniqueStarts,
                                   Map<StructureConnection, Set<OwnedStructureBox>> waystones) {
    SnapshotPreparation(Map<RouteKey, RouteStartPlan> routePlans, List<PreparedStartKey> uniqueStarts) {
        this(routePlans, uniqueStarts, Map.of());
    }
}
