/* 文件职责：在服务端线程截取规划走廊已加载的有害流体，供后台终验读取。 */
package net.shiroha233.roadweaver.pathlogic.construction;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
import net.shiroha233.roadweaver.util.RoadPlanningTimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class LoadedRoadFluids {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final int CHUNKS_PER_TASK = 8;
    private static final long WAIT_SECONDS = 15;

    private final Map<Long, HazardChunk> chunks;
    private final boolean hasHazards;
    private final int waterClearance;

    private LoadedRoadFluids(Map<Long, HazardChunk> chunks, int waterClearance) {
        this.chunks = Map.copyOf(chunks);
        this.hasHazards = chunks.values().stream().anyMatch(chunk -> !chunk.sections().isEmpty());
        this.waterClearance = waterClearance;
    }

    /** 服务端线程只复制已加载区块的候选流体段。后台读副本，不能触发区块生成或地形精采。 */
    public static LoadedRoadFluids capture(ServerLevel level, Iterable<BlockPos> roadColumns,
                                          List<Integer> profile, int clearance, boolean portalGround) {
        return capture(level, roadColumns, profile, clearance, portalGround, false);
    }

    public static LoadedRoadFluids capture(ServerLevel level, Iterable<BlockPos> roadColumns,
                                          List<Integer> profile, int clearance, boolean portalGround, boolean surfaceWater) {
        return capture(level, roadColumns, profile, clearance, portalGround, surfaceWater, clearance);
    }

    /** 局部水体围绕定稿路面查找，洞口流体快照的高程范围独立保留。 */
    public static LoadedRoadFluids capture(ServerLevel level, Iterable<BlockPos> roadColumns,
            List<Integer> profile, int clearance, boolean portalGround, boolean surfaceWater, int waterClearance) {
        return capture(level, roadColumns, profile, clearance, portalGround, surfaceWater, waterClearance, false);
    }

    /** 同一分批读取入口取得实际地表，供隧道选段、明挖比较和施工角色共同使用。 */
    public static LoadedRoadFluids captureGround(ServerLevel level, Iterable<BlockPos> columns, List<Integer> profile) {
        return capture(level, columns, profile, 1, true, false, 1, true);
    }

    private static LoadedRoadFluids capture(ServerLevel level, Iterable<BlockPos> roadColumns,
            List<Integer> profile, int clearance, boolean portalGround, boolean surfaceWater,
            int waterClearance, boolean allGround) {
        if (profile.isEmpty()) return new LoadedRoadFluids(Map.of(), waterClearance);
        // 隧道横断面的插值可能取附近站高，整个剖面的高程范围覆盖这些实际读列。
        int minY = Math.max(level.getMinBuildHeight(), java.util.Collections.min(profile) - 1);
        // 洞身还会写入净空上方一格的顶板。净空达十六格时顶板可落在下一节，不能漏采该节岩浆。
        int topOffset = portalGround ? clearance + 1 : clearance;
        int maxY = Math.min(level.getMaxBuildHeight() - 1, java.util.Collections.max(profile) + topOffset);
        var requested = new Long2ObjectLinkedOpenHashMap<BitSet>();
        var waterProbes = new HashMap<Long, Set<BlockPos>>();
        for (var column : roadColumns) {
            int x = column.getX(), z = column.getZ();
            if (surfaceWater) waterProbes.computeIfAbsent(ChunkPos.asLong(x >> 4, z >> 4),
                    ignored -> new HashSet<>()).add(column.immutable());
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
        var readSettings = new ReadSettings(minY, maxY, portalGround, surfaceWater, waterClearance, allGround);
        long startedAt = System.nanoTime(), deadline = startedAt + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        var server = level.getServer();
        boolean worker = !server.isSameThread();
        long serverQueueNanos = 0L, chunkReadNanos = 0L;
        if (!worker) {
            long readStartedAt = System.nanoTime();
            found.putAll(readChunks(level, requests, waterProbes, readSettings));
            chunkReadNanos = System.nanoTime() - readStartedAt;
        } else {
            for (int first = 0; first < requests.size(); first += CHUNKS_PER_TASK) {
                if (Thread.currentThread().isInterrupted()) throw new CancellationException("已加载流体快照等待中断");
                if (System.nanoTime() >= deadline) throw new RoadPlanningTimeoutException("已加载流体快照超时");
                var batch = requests.subList(first, Math.min(first + CHUNKS_PER_TASK, requests.size()));
                long queuedAt = System.nanoTime();
                var future = new CompletableFuture<ReadBatch>();
                server.execute(() -> {
                    if (future.isCancelled()) return;
                    long readStartedAt = System.nanoTime();
                    try {
                        var result = readChunks(level, batch, waterProbes, readSettings);
                        future.complete(new ReadBatch(result, readStartedAt, System.nanoTime()));
                    } catch (RuntimeException failure) {
                        future.completeExceptionally(failure);
                    }
                });
                try {
                    var read = future.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                    serverQueueNanos += Math.max(0L, read.startedAt() - queuedAt);
                    chunkReadNanos += Math.max(0L, read.completedAt() - read.startedAt());
                    found.putAll(read.chunks());
                } catch (InterruptedException interrupted) {
                    future.cancel(false);
                    Thread.currentThread().interrupt();
                    throw new CancellationException("已加载流体快照等待中断");
                } catch (TimeoutException timeout) {
                    future.cancel(false);
                    throw new RoadPlanningTimeoutException("已加载流体快照超时");
                } catch (ExecutionException failure) {
                    throw new IllegalStateException("读取已加载道路流体失败", failure.getCause());
                }
            }
        }
        if (allGround) {
            var missing = requests.stream().map(Map.Entry::getKey).filter(key -> !found.containsKey(key)).toList();
            var saved = SavedRoadChunks.readGround(level, missing);
            for (var request : requests) {
                var chunk = saved.get(request.getKey());
                if (chunk == null) continue;
                int[] ground = new int[256];
                Arrays.fill(ground, Integer.MIN_VALUE);
                var pos = new ChunkPos(request.getKey());
                for (int index = request.getValue().nextSetBit(0); index >= 0;
                        index = request.getValue().nextSetBit(index + 1)) {
                    ground[index] = chunk.ground(pos.getMinBlockX() + (index & 15),
                            pos.getMinBlockZ() + (index >> 4));
                }
                found.put(request.getKey(), new HazardChunk(Map.of(), ground, Map.of(), Map.of()));
            }
        }
        long elapsed = (System.nanoTime() - startedAt) / 1_000_000L;
        if (!found.isEmpty() || elapsed >= 500) {
            LOGGER.debug("【规划已加载流体快照】 [ROAD-FLUID-SNAPSHOT] requestedChunks={} fluidChunks={} worker={} elapsedMs={} serverQueueMs={} chunkReadMs={}",
                    requests.size(), found.size(), worker, elapsed, serverQueueNanos / 1_000_000L,
                    chunkReadNanos / 1_000_000L);
        }
        long coveredWater = found.values().stream().mapToLong(chunk -> chunk.roadWater().entrySet().stream()
                .filter(entry -> !entry.getValue().equals(chunk.water().get(localIndex(
                        BlockPos.getX(entry.getKey()), BlockPos.getZ(entry.getKey()))))).count()).sum();
        if (coveredWater > 0) LOGGER.info("【规划已读取定稿路面附近的下层水】 [ROAD-LOCAL-WATER] columns={} chunks={} elapsedMs={} serverQueueMs={} chunkReadMs={}",
                coveredWater, found.size(), elapsed, serverQueueNanos / 1_000_000L, chunkReadNanos / 1_000_000L);
        return new LoadedRoadFluids(found, waterClearance);
    }

    private static void addColumn(Long2ObjectLinkedOpenHashMap<BitSet> requests, int x, int z) {
        requests.computeIfAbsent(ChunkPos.asLong(x >> 4, z >> 4), ignored -> new BitSet(256))
                .set(localIndex(x, z));
    }

    private record ReadSettings(int minY, int maxY, boolean portalGround, boolean surfaceWater,
                                int waterClearance, boolean allGround) {}

    private record ReadBatch(Map<Long, HazardChunk> chunks, long startedAt, long completedAt) {}

    private static Map<Long, HazardChunk> readChunks(ServerLevel level, List<Map.Entry<Long, BitSet>> requests,
            Map<Long, Set<BlockPos>> waterProbes, ReadSettings settings) {
        var result = new HashMap<Long, HazardChunk>();
        for (var request : requests) {
            long key = request.getKey();
            LevelChunk chunk = level.getChunkSource().getChunkNow(ChunkPos.getX(key), ChunkPos.getZ(key));
            if (chunk == null) continue;
            var sections = new HashMap<Integer, PalettedContainer<BlockState>>();
            var sectionArray = chunk.getSections();
            if (sectionArray.length > 0) {
                // 高维世界只检查与道路剖面相交的区段，负高程仍按向下取整映射。
                int firstSectionY = chunk.getSectionYFromSectionIndex(0);
                long first = (long) Math.floorDiv(settings.minY(), 16) - firstSectionY;
                long end = (long) Math.floorDiv(settings.maxY(), 16) - firstSectionY + 1;
                int firstIndex = (int) Math.max(0L, Math.min(sectionArray.length, first));
                int endIndex = (int) Math.max(0L, Math.min(sectionArray.length, end));
                for (int index = firstIndex; index < endIndex; index++) {
                    int sectionY = firstSectionY + index;
                    var section = sectionArray[index];
                    if (section.maybeHas(state -> RoadFluidClearance.isHazard(state.getFluidState()))) {
                        sections.put(sectionY, section.getStates().copy());
                    }
                }
            }
            var water = settings.surfaceWater() ? surfaceWater(chunk, request.getValue()) : Map.<Integer, SurfaceWater>of();
            var roadWater = settings.surfaceWater() ? roadWater(chunk,
                    waterProbes.getOrDefault(key, Set.of()), settings.waterClearance())
                    : Map.<Long, SurfaceWater>of();
            if (!settings.allGround() && sections.isEmpty() && water.isEmpty() && roadWater.isEmpty()) continue;
            int[] ground = settings.allGround() || settings.portalGround() && !sections.isEmpty()
                    ? portalGround(chunk, request.getValue()) : null;
            result.put(key, new HazardChunk(Map.copyOf(sections), ground, water, roadWater));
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
            water.put(index, new SurfaceWater(top + 1, Math.min(top, bed)));
        }
        return Map.copyOf(water);
    }

    private static Map<Long, SurfaceWater> roadWater(LevelChunk chunk, Set<BlockPos> probes, int clearance) {
        var water = new HashMap<Long, SurfaceWater>();
        var cursor = new BlockPos.MutableBlockPos();
        for (var probe : probes) {
            int high = Math.min(chunk.getMaxBuildHeight() - 1, probe.getY() + clearance);
            int low = Math.max(chunk.getMinBuildHeight(), probe.getY() - 2);
            cursor.set(probe.getX(), high, probe.getZ());
            for (int y = high; y >= low; y--) {
                if (!openWater(chunk.getBlockState(cursor.setY(y)))) continue;
                int top = y, bed = y;
                // 只沿命中的同一水体求上下界，不把上层岩体或另一层水面混进来。
                while (top + 1 < chunk.getMaxBuildHeight() && openWater(chunk.getBlockState(cursor.setY(top + 1)))) top++;
                while (bed > chunk.getMinBuildHeight() && openWater(chunk.getBlockState(cursor.setY(bed - 1)))) bed--;
                water.put(probe.asLong(), new SurfaceWater(top + 1, bed));
                break;
            }
        }
        return Map.copyOf(water);
    }

    private static boolean openWater(BlockState state) {
        return state.getFluidState().is(FluidTags.WATER) && !state.blocksMotion();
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

    /** 同列上下两条路读取各自附近的水体，远处有岩层隔开的上层水不会压到下层道路。 */
    public SurfaceWater surfaceWater(int x, int y, int z) {
        if (y == Integer.MIN_VALUE) return surfaceWater(x, z);
        var chunk = chunks.get(ChunkPos.asLong(x >> 4, z >> 4));
        if (chunk == null) return null;
        var nearby = chunk.roadWater().get(BlockPos.asLong(x, y, z));
        if (nearby != null) return nearby;
        var top = chunk.water().get(localIndex(x, z));
        return top == null || top.bedY() > (long) y + waterClearance ? null : top;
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
                               Map<Integer, SurfaceWater> water, Map<Long, SurfaceWater> roadWater) {}
}
