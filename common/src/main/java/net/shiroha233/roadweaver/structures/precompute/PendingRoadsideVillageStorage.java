/* 文件职责：路边村庄待注入存储。 */
package net.shiroha233.roadweaver.structures.precompute;

import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.persistence.files.PendingRoadsideContentFileStorage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 路边村庄待注入存储
 */
public final class PendingRoadsideVillageStorage {
    private PendingRoadsideVillageStorage() {}

    private static final int MAX_INJECTED = 2048;
    private static final Map<ServerLevel, WorldState> WORLDS = new java.util.WeakHashMap<>();

    /** 内存去重和注入记录只属于对应世界，所有字段在实例锁内访问。 */
    private static final class WorldState {
        final Map<Long, List<PendingRoadsideVillage>> pending = new java.util.HashMap<>();
        final Set<Long> loaded = new java.util.HashSet<>();
        final Set<Long> injected = createLimitedChunkSet();
        final Set<ResourceLocation> placed = new java.util.HashSet<>();
    }

    private static WorldState state(ServerLevel level) {
        synchronized (WORLDS) {
            return WORLDS.computeIfAbsent(level, ignored -> new WorldState());
        }
    }

    private static Set<Long> createLimitedChunkSet() {
        return Collections.newSetFromMap(
            Collections.synchronizedMap(
                new java.util.LinkedHashMap<Long, Boolean>(256, 0.75f, true) {
                    @Override
                    protected boolean removeEldestEntry(java.util.Map.Entry<Long, Boolean> eldest) {
                        return size() > MAX_INJECTED;
                    }
                }
            )
        );
    }

    public static boolean addPendingVillage(ServerLevel level, PendingRoadsideVillage village) {
        if (!isOverworld(level) || village == null || village.placementId() == null) return false;
        long chunkKey = village.chunkKey();
        WorldState state = state(level);
        synchronized (state) {
            if (state.injected.contains(chunkKey)) return false;
            if (!ensureLoaded(level, chunkKey, state)) return false;
            if (state.placed.contains(village.placementId())) return false;
            var villages = new ArrayList<>(state.pending.getOrDefault(chunkKey, List.of()));
            villages.add(village);
            PendingRoadsideContentFileStorage.saveVillages(level, chunkKey, List.copyOf(villages));
            state.pending.put(chunkKey, villages);
            state.placed.add(village.placementId());
            return true;
        }
    }

    public static List<PendingRoadsideVillage> getPendingVillages(ServerLevel level, ChunkPos chunkPos) {
        if (!isOverworld(level) || chunkPos == null) return Collections.emptyList();
        long chunkKey = chunkPos.toLong();

        WorldState state = state(level);
        synchronized (state) {
            if (state.injected.contains(chunkKey)) return Collections.emptyList();
            if (!ensureLoaded(level, chunkKey, state)) return Collections.emptyList();
            List<PendingRoadsideVillage> villages = state.pending.get(chunkKey);
            return villages == null ? Collections.emptyList() : new ArrayList<>(villages);
        }
    }

    /** 只消费本次实际注入的条目，并保留同块失败项及并发追加项。 */
    public static void consume(ServerLevel level, ChunkPos chunkPos, List<PendingRoadsideVillage> consumed) {
        if (!isOverworld(level) || chunkPos == null || consumed.isEmpty()) return;
        long chunkKey = chunkPos.toLong();
        WorldState state = state(level);
        synchronized (state) {
            if (!ensureLoaded(level, chunkKey, state)) return;
            var remaining = new ArrayList<>(state.pending.getOrDefault(chunkKey, List.of()));
            remaining.removeAll(consumed);
            PendingRoadsideContentFileStorage.saveVillages(level, chunkKey, List.copyOf(remaining));
            if (remaining.isEmpty()) {
                state.pending.remove(chunkKey);
                state.injected.add(chunkKey);
            } else {
                state.pending.put(chunkKey, remaining);
            }
            for (var item : consumed) state.placed.remove(item.placementId());
        }
    }

    public static void markAsInjected(ServerLevel level, ChunkPos chunkPos) {
        if (!isOverworld(level) || chunkPos == null) return;
        long chunkKey = chunkPos.toLong();
        WorldState state = state(level);
        synchronized (state) {
            PendingRoadsideContentFileStorage.saveVillages(level, chunkKey, List.of());
            state.injected.add(chunkKey);
            List<PendingRoadsideVillage> removed = state.pending.remove(chunkKey);
            if (removed != null) {
                for (PendingRoadsideVillage village : removed) state.placed.remove(village.placementId());
            }
            state.loaded.add(chunkKey);
        }
    }

    public static void clear(ServerLevel level) {
        synchronized (WORLDS) { WORLDS.remove(level); }
    }

    public static void clearAll() {
        synchronized (WORLDS) { WORLDS.clear(); }
    }

    private static boolean isOverworld(ServerLevel level) {
        return level != null && Level.OVERWORLD.equals(level.dimension());
    }

    private static boolean ensureLoaded(ServerLevel level, long chunkKey, WorldState state) {
        if (state.loaded.contains(chunkKey)) return true;
        List<PendingRoadsideVillage> persisted;
        try {
            persisted = PendingRoadsideContentFileStorage.loadVillages(level, chunkKey);
        } catch (java.io.UncheckedIOException failure) {
            org.slf4j.LoggerFactory.getLogger("roadweaver").warn("【路边村庄待办读取失败，稍后重试】 chunk={}", chunkKey, failure);
            return false;
        }
        List<PendingRoadsideVillage> villages =
                state.pending.computeIfAbsent(chunkKey, ignored -> new ArrayList<>());
        for (PendingRoadsideVillage village : persisted) {
            if (state.placed.add(village.placementId())) villages.add(village);
        }
        state.loaded.add(chunkKey);
        return true;
    }
}
