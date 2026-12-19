/* 文件职责：预计算结构存储服务。 */
package net.shiroha233.roadweaver.structures.precompute;

import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.persistence.files.PendingRoadsideContentFileStorage;

import java.util.*;

/**
 * 预计算结构存储服务
 */
public final class PendingStructureStorage {
    private PendingStructureStorage() {}

    private static final int MAX_INJECTED = 4096;
    private static final Map<ServerLevel, WorldState> WORLDS = new java.util.WeakHashMap<>();

    /** 内存去重和注入记录只属于对应世界，所有字段在实例锁内访问。 */
    private static final class WorldState {
        final Map<Long, List<PendingRoadsideStructure>> pending = new java.util.HashMap<>();
        final Set<Long> loaded = new java.util.HashSet<>();
        final Set<Long> injected = createLimitedSet();
    }

    private static WorldState state(ServerLevel level) {
        synchronized (WORLDS) {
            return WORLDS.computeIfAbsent(level, ignored -> new WorldState());
        }
    }

    private static Set<Long> createLimitedSet() {
        return java.util.Collections.newSetFromMap(
            java.util.Collections.synchronizedMap(
                new java.util.LinkedHashMap<Long, Boolean>(256, 0.75f, true) {
                    @Override
                    protected boolean removeEldestEntry(java.util.Map.Entry<Long, Boolean> eldest) {
                        return size() > MAX_INJECTED;
                    }
                }
            )
        );
    }

    public static void addPendingStructure(ServerLevel level, 
                                           ResourceLocation structureId,
                                           BlockPos anchor, 
                                           Rotation rotation,
                                           int sizeX, int sizeY, int sizeZ) {
        if (!isOverworld(level) || structureId == null || anchor == null || rotation == null) return;
        PendingRoadsideStructure pending = new PendingRoadsideStructure(
            structureId, anchor, rotation, sizeX, sizeY, sizeZ
        );
        long chunkKey = pending.chunkKey();
        WorldState state = state(level);
        synchronized (state) {
            if (state.injected.contains(chunkKey)) return;
            if (!ensureLoaded(level, chunkKey, state)) return;
            var structures = new ArrayList<>(state.pending.getOrDefault(chunkKey, List.of()));
            if (!structures.contains(pending)) structures.add(pending);
            PendingRoadsideContentFileStorage.saveStructures(level, chunkKey, List.copyOf(structures));
            state.pending.put(chunkKey, structures);
        }
    }

    public static List<PendingRoadsideStructure> getPendingStructures(ServerLevel level, ChunkPos chunkPos) {
        if (!isOverworld(level) || chunkPos == null) return Collections.emptyList();
        long chunkKey = chunkPos.toLong();
        WorldState state = state(level);
        synchronized (state) {
            if (state.injected.contains(chunkKey)) return Collections.emptyList();
            if (!ensureLoaded(level, chunkKey, state)) return Collections.emptyList();
            List<PendingRoadsideStructure> structures = state.pending.get(chunkKey);
            return structures != null ? new ArrayList<>(structures) : Collections.emptyList();
        }
    }

    /** 只消费本次实际注入的条目，并保留同块失败项及并发追加项。 */
    public static void consume(ServerLevel level, ChunkPos chunkPos, List<PendingRoadsideStructure> consumed) {
        if (!isOverworld(level) || chunkPos == null || consumed.isEmpty()) return;
        long chunkKey = chunkPos.toLong();
        WorldState state = state(level);
        synchronized (state) {
            if (!ensureLoaded(level, chunkKey, state)) return;
            var remaining = new ArrayList<>(state.pending.getOrDefault(chunkKey, List.of()));
            remaining.removeAll(consumed);
            PendingRoadsideContentFileStorage.saveStructures(level, chunkKey, List.copyOf(remaining));
            if (remaining.isEmpty()) {
                state.pending.remove(chunkKey);
                state.injected.add(chunkKey);
            } else {
                state.pending.put(chunkKey, remaining);
            }
        }
    }

    public static void markAsInjected(ServerLevel level, ChunkPos chunkPos) {
        if (!isOverworld(level) || chunkPos == null) return;
        long chunkKey = chunkPos.toLong();

        WorldState state = state(level);
        synchronized (state) {
            PendingRoadsideContentFileStorage.saveStructures(level, chunkKey, List.of());
            state.injected.add(chunkKey);
            state.pending.remove(chunkKey);
            state.loaded.add(chunkKey);
        }
    }

    public static boolean hasPendingStructures(ServerLevel level, ChunkPos chunkPos) {
        if (!isOverworld(level) || chunkPos == null) return false;
        long chunkKey = chunkPos.toLong();

        WorldState state = state(level);
        synchronized (state) {
            if (state.injected.contains(chunkKey)) return false;
            if (!ensureLoaded(level, chunkKey, state)) return false;
            List<PendingRoadsideStructure> structures = state.pending.get(chunkKey);
            return structures != null && !structures.isEmpty();
        }
    }

    public static void clear(ServerLevel level) {
        synchronized (WORLDS) { WORLDS.remove(level); }
    }

    public static void clearAll() {
        synchronized (WORLDS) { WORLDS.clear(); }
    }

    public static int getPendingCount(ServerLevel level) {
        if (!isOverworld(level)) return 0;
        WorldState state = state(level);
        synchronized (state) {
            return state.pending.values().stream().mapToInt(List::size).sum();
        }
    }

    private static boolean isOverworld(ServerLevel level) {
        return level != null && Level.OVERWORLD.equals(level.dimension());
    }

    private static boolean ensureLoaded(ServerLevel level, long chunkKey, WorldState state) {
        if (state.loaded.contains(chunkKey)) return true;
        List<PendingRoadsideStructure> persisted;
        try {
            persisted = PendingRoadsideContentFileStorage.loadStructures(level, chunkKey);
        } catch (java.io.UncheckedIOException failure) {
            org.slf4j.LoggerFactory.getLogger("roadweaver").warn("【路边结构待办读取失败，稍后重试】 chunk={}", chunkKey, failure);
            return false;
        }
        if (!persisted.isEmpty()) {
            state.pending.computeIfAbsent(chunkKey, ignored -> new ArrayList<>())
                    .addAll(persisted);
        }
        state.loaded.add(chunkKey);
        return true;
    }
}
