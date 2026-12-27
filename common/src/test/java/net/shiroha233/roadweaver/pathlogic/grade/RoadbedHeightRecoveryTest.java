package net.shiroha233.roadweaver.pathlogic.grade;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RoadbedHeightRecoveryTest {
    @BeforeAll static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test void loadedWaterObservationUsesExistingChunkAndPreservesHeightmapZeroPoint() throws Exception {
        var level = waterLevel();
        var chunk = level.chunks.chunk;
        var position = new BlockPos(-17, 64, 31);
        for (int y = 68; y <= 71; y++) chunk.blocks.put(position.atY(y), Blocks.STONE.defaultBlockState());
        for (int y = 64; y <= 66; y++) chunk.blocks.put(position.atY(y), Blocks.WATER.defaultBlockState());
        var registry = net.minecraft.core.registries.BuiltInRegistries.FLUID;
        var original = registry.getTags().collect(java.util.stream.Collectors.toMap(
                pair -> pair.getFirst(), pair -> pair.getSecond().stream().toList()));
        original.putIfAbsent(net.minecraft.tags.FluidTags.WATER, List.of());
        var tags = new java.util.HashMap<>(original);
        tags.put(net.minecraft.tags.FluidTags.WATER, List.of(registry.wrapAsHolder(
                net.minecraft.world.level.material.Fluids.WATER)));
        try {
            registry.bindTags(tags);
            var observed = ConstructionWaterObservation.observe(level, position);
            assertEquals(new ConstructionWaterObservation(66, 3, 71), observed,
                    "直接读区块时不能把实块顶高再减一格，覆顶水层仍须识别");
            assertEquals(1, level.chunks.existingReads);
        } finally {
            registry.resetTags();
            registry.bindTags(original);
        }
    }

    @Test void missingWaterObservationDefersWithoutSynchronousChunkRequest() throws Exception {
        var level = waterLevel();
        level.chunks.chunk = null;
        assertThrows(net.shiroha233.roadweaver.worldgen.road.RoadChunkPlan.Deferred.class,
                () -> ConstructionWaterObservation.observe(level, new BlockPos(-17, 64, 31)));
        assertEquals(1, level.chunks.existingReads);
    }

    private static WaterLevel waterLevel() throws Exception {
        var level = allocate(WaterLevel.class);
        level.chunks = allocate(WaterChunks.class);
        level.chunks.chunk = allocate(WaterChunk.class);
        level.chunks.chunk.blocks = new java.util.HashMap<>();
        return level;
    }

    private static <T> T allocate(Class<T> type) throws Exception {
        var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return type.cast(((sun.misc.Unsafe) field.get(null)).allocateInstance(type));
    }

    private static final class WaterLevel extends net.minecraft.server.level.ServerLevel {
        WaterChunks chunks;
        private WaterLevel() { super(null, null, null, null, null, null, null, false, 0, List.of(), false, null); }
        @Override public WaterChunks getChunkSource() { return chunks; }
        @Override public int getMinBuildHeight() { return -64; }
        @Override public int getHeight() { return 384; }
        @Override public net.minecraft.world.level.block.state.BlockState getBlockState(BlockPos position) {
            throw new AssertionError("观水应直接读取已持有的区块");
        }
    }

    private static final class WaterChunks extends net.minecraft.server.level.ServerChunkCache {
        WaterChunk chunk;
        int existingReads;
        private WaterChunks() { super(null, null, null, null, null, null, 0, 0, false, null, null, null); }
        @Override public WaterChunk getChunkNow(int x, int z) { existingReads++; return chunk; }
        @Override public net.minecraft.world.level.chunk.ChunkAccess getChunk(int x, int z,
                net.minecraft.world.level.chunk.status.ChunkStatus status, boolean create) {
            throw new AssertionError("观水不得同步取块或生成区块");
        }
    }

    private static final class WaterChunk extends net.minecraft.world.level.chunk.LevelChunk {
        java.util.Map<BlockPos, net.minecraft.world.level.block.state.BlockState> blocks;
        private WaterChunk() { super(null, new net.minecraft.world.level.ChunkPos(-2, 1)); }
        @Override public int getHeight(net.minecraft.world.level.levelgen.Heightmap.Types type, int x, int z) {
            return 71;
        }
        @Override public net.minecraft.world.level.block.state.BlockState getBlockState(BlockPos position) {
            return blocks.getOrDefault(position, Blocks.AIR.defaultBlockState());
        }
    }

    @Test void savedHighWorldChunkKeepsTheActualTowerRoofAndFoundationWithoutLoadingIt() {
        int x = 1928, z = -885;
        var sectionStates = new java.util.HashMap<Integer,
                net.minecraft.world.level.chunk.PalettedContainer<net.minecraft.world.level.block.state.BlockState>>();
        for (int y = 190; y <= 212; y++) {
            savedState(sectionStates, x, y, z, Blocks.CALCITE.defaultBlockState());
        }
        savedState(sectionStates, x, 251, z, Blocks.WARPED_STAIRS.defaultBlockState());
        var tag = new net.minecraft.nbt.CompoundTag();
        var sections = new net.minecraft.nbt.ListTag();
        var codec = net.minecraft.world.level.chunk.PalettedContainer.codecRW(
                net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY,
                net.minecraft.world.level.block.state.BlockState.CODEC,
                net.minecraft.world.level.chunk.PalettedContainer.Strategy.SECTION_STATES,
                Blocks.AIR.defaultBlockState());
        sectionStates.forEach((y, states) -> {
            var section = new net.minecraft.nbt.CompoundTag();
            section.putByte("Y", y.byteValue());
            section.put("block_states", codec.encodeStart(net.minecraft.nbt.NbtOps.INSTANCE, states).getOrThrow());
            sections.add(section);
        });
        tag.put("sections", sections);
        var bits = new net.minecraft.util.SimpleBitStorage(net.minecraft.util.Mth.ceillog2(2112 + 1), 256);
        bits.set((x & 15) + ((z & 15) << 4), 252 + 64);
        var heightmaps = new net.minecraft.nbt.CompoundTag();
        heightmaps.putLongArray("MOTION_BLOCKING_NO_LEAVES", bits.getRaw());
        tag.put("Heightmaps", heightmaps);
        var snapshot = new net.shiroha233.roadweaver.pathlogic.construction.SavedRoadChunks.Snapshot(tag, -64, 2112);
        assertEquals(252, snapshot.ground(x, z), "高世界存档高度图须按实际位宽恢复塔顶高度");
        assertEquals(Blocks.CALCITE.defaultBlockState(), snapshot.state(x, 200, z),
                "原始噪声之上的实际塔基不能漏读");
        assertTrue(snapshot.state(x, 213, z).isAir(), "不能把塔顶和塔基之间的空隙填成连续山体");
        assertEquals(Blocks.WARPED_STAIRS, snapshot.state(x, 251, z).getBlock());
        assertTrue(snapshot.state(x, -64, z).isAir(), "缺少节不应访问实际世界");
    }

    private static void savedState(java.util.Map<Integer,
            net.minecraft.world.level.chunk.PalettedContainer<net.minecraft.world.level.block.state.BlockState>> sections,
            int x, int y, int z, net.minecraft.world.level.block.state.BlockState state) {
        sections.computeIfAbsent(y >> 4, ignored -> new net.minecraft.world.level.chunk.PalettedContainer<>(
                net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY, Blocks.AIR.defaultBlockState(),
                net.minecraft.world.level.chunk.PalettedContainer.Strategy.SECTION_STATES))
                .set(x & 15, y & 15, z & 15, state);
    }

    @Test void missingLowHeightmapChecksNearbyGroundButKeepsVoidAndFluidRefusals() {
        var reads = new ArrayList<BlockPos>();
        var world = (WorldGenLevel) Proxy.newProxyInstance(WorldGenLevel.class.getClassLoader(),
                new Class<?>[]{WorldGenLevel.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getHeight", "getMinBuildHeight" -> -64;
                    case "getMaxBuildHeight" -> 320;
                    case "getBlockState" -> {
                        var p = ((BlockPos) args[0]).immutable();
                        reads.add(p);
                        yield (p.getX() == 0 && p.getY() <= 111 || p.getX() == 3 && p.getY() >= 144
                                ? Blocks.STONE : p.getX() == 2 && p.getY() == 112 ? Blocks.WATER : Blocks.AIR)
                                .defaultBlockState();
                    }
                    default -> throw new AssertionError(method.getName());
                });
        var columns = List.of(new BlockPos(0, 0, 0), new BlockPos(1, 0, 0),
                new BlockPos(2, 0, 0), new BlockPos(3, 0, 0));
        assertArrayEquals(new int[]{112, -64, -64, -64},
                RoadConstructionSafety.sampleRoadbed(world, columns, new int[]{112, 112, 112, 112}),
                "缺省高度图不能掩盖已存在的路基，真实深空、流体和连续山体仍须拒建");
        assertTrue(reads.stream().allMatch(p -> p.getY() >= 103 && p.getY() <= 144),
                "异常高度复核只读取允许挖填附近的有限高度窗口");
    }

    @Test void leavesAtTheCutLimitDoNotTurnAnOpenLowerRoadIntoADeepCut() {
        var cap = List.of(Blocks.OAK_LEAVES.defaultBlockState(), Blocks.STONE.defaultBlockState(),
                Blocks.WATER.defaultBlockState(), Blocks.CHEST.defaultBlockState(),
                Blocks.OAK_LEAVES.defaultBlockState().setValue(
                        net.minecraft.world.level.block.state.properties.BlockStateProperties.WATERLOGGED, true));
        var world = (WorldGenLevel) Proxy.newProxyInstance(WorldGenLevel.class.getClassLoader(),
                new Class<?>[]{WorldGenLevel.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getHeight" -> 99;
                    case "getMinBuildHeight" -> -64;
                    case "getBlockState" -> {
                        var pos = (BlockPos) args[0];
                        if (pos.getY() == 82) yield cap.get(pos.getX());
                        yield (pos.getY() == 98 || pos.getY() <= 71 ? Blocks.STONE : Blocks.AIR).defaultBlockState();
                    }
                    default -> throw new AssertionError(method.getName());
                });
        var columns = java.util.stream.IntStream.range(0, cap.size()).mapToObj(x -> new BlockPos(x, 0, 0)).toList();
        assertArrayEquals(new int[]{72, 99, 99, 99, 99},
                RoadConstructionSafety.sampleRoadbed(world, columns, new int[]{72, 72, 72, 72, 72}),
                "只允许干树叶和空气下方的敞开路基回落，实岩、流体和方块实体仍受明挖上限约束");
    }
}
