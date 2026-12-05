/* 文件职责：在服务端线程截取规划走廊已加载的有害流体，供后台终验读取。 */
package net.shiroha233.roadweaver.pathlogic.construction;

import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.levelgen.Heightmap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class LoadedRoadFluids {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final int CHUNKS_PER_TASK = 8;
    private static final long WAIT_SECONDS = 15;

    private final Map<Long, HazardChunk> chunks;
    private final boolean hasHazards;

    private LoadedRoadFluids(Map<Long, HazardChunk> chunks) {
        this.chunks = Map.copyOf(chunks);
        this.hasHazards = chunks.values().stream().anyMatch(chunk -> !chunk.sections().isEmpty());
    }

    /** 服务端线程只复制已加载区块的候选流体段。后台读副本，不能触发区块生成或地形精采。 */
    public static LoadedRoadFluids capture(ServerLevel level, Iterable<BlockPos> roadColumns,
                                          List<Integer> profile, int clearance, boolean portalGround) {
        return capture(level, roadColumns, profile, clearance, portalGround, false);
    }

    public static LoadedRoadFluids capture(ServerLevel level, Iterable<BlockPos> roadColumns,
                                          List<Integer> profile, int clearance, boolean portalGround, boolean surfaceWater) {
        if (profile.isEmpty()) return new LoadedRoadFluids(Map.of());
        // 隧道横断面的插值可能取附近站高，整个剖面的高程范围覆盖这些实际读列。
        int minY = Math.max(level.getMinBuildHeight(), java.util.Collections.min(profile) - 1);
        int maxY = Math.min(level.getMaxBuildHeight() - 1, java.util.Collections.max(profile) + clearance);
        var requested = new LinkedHashMap<Long, BitSet>();
        for (var column : roadColumns) {
            int x = column.getX(), z = column.getZ();
            addColumn(requested, x, z);
            addColumn(requested, x - 1, z);
            addColumn(requested, x + 1, z);
            addColumn(requested, x, z - 1);
            addColumn(requested, x, z + 1);
            if (portalGround) {
                // 隧道侧壁在路幅外两格，跨块的衬砌列也须进入同一份只读快照。
                addColumn(requested, x - 2, z);
                addColumn(requested, x + 2, z);
                addColumn(requested, x, z - 2);
                addColumn(requested, x, z + 2);
            }
        }
        var requests = List.copyOf(requested.entrySet());
        var found = new HashMap<Long, HazardChunk>();
        long startedAt = System.nanoTime(), deadline = startedAt + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        var server = level.getServer();
        if (server.isSameThread()) {
            found.putAll(readChunks(level, requests, minY, maxY, portalGround, surfaceWater));
        } else {
            for (int first = 0; first < requests.size(); first += CHUNKS_PER_TASK) {
                if (Thread.currentThread().isInterrupted()) throw new CancellationException("已加载流体快照等待中断");
                if (System.nanoTime() >= deadline) throw new CancellationException("已加载流体快照超时");
                var batch = requests.subList(first, Math.min(first + CHUNKS_PER_TASK, requests.size()));
                var future = new CompletableFuture<Map<Long, HazardChunk>>();
                server.execute(() -> {
                    if (future.isCancelled()) return;
                    try {
                        future.complete(readChunks(level, batch, minY, maxY, portalGround, surfaceWater));
                    } catch (RuntimeException failure) {
                        future.completeExceptionally(failure);
                    }
                });
                try {
                    found.putAll(future.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS));
                } catch (InterruptedException interrupted) {
                    future.cancel(false);
                    Thread.currentThread().interrupt();
                    throw new CancellationException("已加载流体快照等待中断");
                } catch (TimeoutException timeout) {
                    future.cancel(false);
                    throw new CancellationException("已加载流体快照超时");
                } catch (ExecutionException failure) {
                    throw new IllegalStateException("读取已加载道路流体失败", failure.getCause());
                }
            }
        }
        long elapsed = (System.nanoTime() - startedAt) / 1_000_000L;
        if (!found.isEmpty() || elapsed >= 500) {
            LOGGER.debug("【规划已加载流体快照】 [ROAD-FLUID-SNAPSHOT] requestedChunks={} fluidChunks={} worker={} elapsedMs={}",
                    requests.size(), found.size(), !server.isSameThread(), elapsed);
        }
        return new LoadedRoadFluids(found);
    }

    private static void addColumn(Map<Long, BitSet> requests, int x, int z) {
        requests.computeIfAbsent(ChunkPos.asLong(x >> 4, z >> 4), ignored -> new BitSet(256))
                .set(localIndex(x, z));
    }

    private static Map<Long, HazardChunk> readChunks(ServerLevel level, List<Map.Entry<Long, BitSet>> requests,
                                                    int minY, int maxY, boolean portalGround, boolean surfaceWater) {
        var result = new HashMap<Long, HazardChunk>();
        for (var request : requests) {
            long key = request.getKey();
            LevelChunk chunk = level.getChunkSource().getChunkNow(ChunkPos.getX(key), ChunkPos.getZ(key));
            if (chunk == null) continue;
            var sections = new HashMap<Integer, PalettedContainer<BlockState>>();
            var sectionArray = chunk.getSections();
            for (int index = 0; index < sectionArray.length; index++) {
                int sectionY = chunk.getSectionYFromSectionIndex(index);
                if ((sectionY << 4) > maxY || (sectionY << 4) + 15 < minY) continue;
                var section = sectionArray[index];
                if (section.maybeHas(state -> RoadFluidClearance.isHazard(state.getFluidState()))) {
                    sections.put(sectionY, section.getStates().copy());
                }
            }
            var water = surfaceWater ? surfaceWater(chunk, request.getValue()) : Map.<Integer, SurfaceWater>of();
            if (sections.isEmpty() && water.isEmpty()) continue;
            int[] ground = portalGround && !sections.isEmpty() ? portalGround(chunk, request.getValue()) : null;
            result.put(key, new HazardChunk(Map.copyOf(sections), ground, water));
        }
        return result;
    }

    private static int[] portalGround(LevelChunk chunk, BitSet columns) {
        int[] ground = new int[256];
        Arrays.fill(ground, Integer.MIN_VALUE);
        var pos = chunk.getPos();
        for (int index = columns.nextSetBit(0); index >= 0; index = columns.nextSetBit(index + 1)) {
            ground[index] = ConstructionGround.loadedHeight(chunk,
                    pos.getMinBlockX() + (index & 15), pos.getMinBlockZ() + (index >> 4));
        }
        return ground;
    }

    private static Map<Integer, SurfaceWater> surfaceWater(LevelChunk chunk, BitSet columns) {
        var water = new HashMap<Integer, SurfaceWater>();
        var pos = chunk.getPos();
        var cursor = new BlockPos.MutableBlockPos();
        for (int index = columns.nextSetBit(0); index >= 0; index = columns.nextSetBit(index + 1)) {
            int x = pos.getMinBlockX() + (index & 15), z = pos.getMinBlockZ() + (index >> 4);
            int top = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
            if (top < chunk.getMinBuildHeight()) continue;
            var state = chunk.getBlockState(cursor.set(x, top, z));
            // 露天水柱的最高含水方块由实块确认，避免把水下隧道的山体当成开放水面。
            if (!state.getFluidState().is(FluidTags.WATER) || state.blocksMotion()) continue;
            int bed = chunk.getHeight(Heightmap.Types.OCEAN_FLOOR, x, z) + 1;
            water.put(index, new SurfaceWater(top, Math.min(top, bed)));
        }
        return Map.copyOf(water);
    }

    public boolean mayContainHazard(int chunkX, int chunkZ) {
        var chunk = chunks.get(ChunkPos.asLong(chunkX, chunkZ));
        return chunk != null && !chunk.sections().isEmpty();
    }

    public boolean isEmpty() {
        return !hasHazards;
    }

    public SurfaceWater surfaceWater(int x, int z) {
        var chunk = chunks.get(ChunkPos.asLong(x >> 4, z >> 4));
        return chunk == null ? null : chunk.water().get(localIndex(x, z));
    }

    public int ground(int x, int z) {
        var chunk = chunks.get(ChunkPos.asLong(x >> 4, z >> 4));
        return chunk == null || chunk.ground() == null ? Integer.MIN_VALUE : chunk.ground()[localIndex(x, z)];
    }

    BlockPos firstHazard(BlockPos.MutableBlockPos pos, int low, int high) {
        var chunk = chunks.get(ChunkPos.asLong(pos.getX() >> 4, pos.getZ() >> 4));
        if (chunk == null) return null;
        int x = pos.getX() & 15, z = pos.getZ() & 15;
        for (int y = low; y <= high; y++) {
            var section = chunk.sections().get(y >> 4);
            if (section != null && RoadFluidClearance.isHazard(section.get(x, y & 15, z).getFluidState())) {
                return pos.setY(y).immutable();
            }
        }
        return null;
    }

    public BlockPos firstHazard(BlockPos column, int low, int high) {
        return firstHazard(column.mutable(), low, high);
    }

    private static int localIndex(int x, int z) {
        return (x & 15) + ((z & 15) << 4);
    }

    public record SurfaceWater(int surfaceY, int bedY) {}

    private record HazardChunk(Map<Integer, PalettedContainer<BlockState>> sections, int[] ground,
                               Map<Integer, SurfaceWater> water) {}
}
